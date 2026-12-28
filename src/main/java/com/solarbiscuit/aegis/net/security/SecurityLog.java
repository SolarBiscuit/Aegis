package com.solarbiscuit.aegis.net.security;

import java.io.BufferedWriter;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Records refused connections and protocol offences, rate limited so a flood cannot fill the console or the disk:
 * <ul>
 * <li>Console: one WARN line per address and reason per minute, with the number of repeats since the last line.</li>
 * <li>File (optional, {@code security.blockLog}): one line per address and reason per 10 seconds in
 * {@code logs/aegis-security.log}, written by a background thread (never by a Netty thread). The format is fixed so
 * fail2ban or CrowdSec can act on it:
 * {@code 2026-11-05T13:40:00+0100 reason=OVERSIZED_FRAME ip=203.0.113.7 count=1 detail="..."}</li>
 * </ul>
 * "Address" means what the throttle counts: an IPv4 address, an IPv6 /64 or (in a flood) a /48, so cycling through the
 * addresses of one block does not get a line each. The line still names the address of the event that wrote it. At most {@code maxKeys}
 * address + reason pairs are remembered per map; beyond that (a flood from more addresses than that inside one
 * interval) the rest share one limiter, so memory stays bounded and those events are still counted. A full map is
 * scanned for idle entries at most once per interval, so during such a flood each event costs O(1) on its Netty thread
 * (up to 0.5.5 every event with a new address scanned all {@code maxKeys} entries).
 */
public final class SecurityLog {
    private static final Logger LOGGER = LogManager.getLogger("Aegis");
    static final long CONSOLE_INTERVAL_MILLIS = 60_000;
    static final long FILE_INTERVAL_MILLIS = 10_000;
    private static final int MAX_KEYS = 16384;
    /** ISO 8601 with a "+hhmm" offset, which fail2ban's %z parses. */
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxx");

    private final LongSupplier clock;
    private final Path file;
    private final int maxKeys;
    private final ConcurrentHashMap<AddressKey, Limiter> console = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<AddressKey, Limiter> fileLimits = new ConcurrentHashMap<>();
    private final Limiter consoleOverflow = new Limiter();
    private final Limiter fileOverflow = new Limiter();
    private final AtomicLong consoleEvicted = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong fileEvicted = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong scans = new AtomicLong();
    private final BlockingQueue<String> queue = new LinkedBlockingQueue<>(4096);
    private volatile Thread writer;
    private volatile boolean hintShown;

    /** {@code file} null = console only. {@code clock}: only for the rate limit; the lines carry the time of day. */
    public SecurityLog(Path file, LongSupplier clock) {
        this(file, clock, MAX_KEYS);
    }

    /** {@code maxKeys}: addresses + reasons remembered per limiter map (tests use a small value). */
    SecurityLog(Path file, LongSupplier clock, int maxKeys) {
        this.file = file;
        this.clock = clock;
        this.maxKeys = maxKeys;
    }

    int consoleKeys() {
        return this.console.size();
    }

    /** How often a full limiter map was scanned for idle entries (tests). */
    long scans() {
        return this.scans.get();
    }

    /** Counts repeats of one address + reason and says when the next line is due. */
    static final class Limiter {
        private long lastWritten = Long.MIN_VALUE;
        private int count;

        /** Returns the number of events this line stands for, or 0 if no line is due yet. */
        synchronized int hit(long now, long interval) {
            this.count++;
            if (this.lastWritten != Long.MIN_VALUE && now - this.lastWritten < interval) {
                return 0;
            }
            this.lastWritten = now;
            int n = this.count;
            this.count = 0;
            return n;
        }

        synchronized boolean idle(long now, long interval) {
            return now - this.lastWritten >= interval;
        }
    }

    public void record(InetAddress address, Offence reason, String detail) {
        record(address, AddressKey.of(address), reason, detail);
    }

    /** {@code countedBy}: what the throttle counted the address by, so a flood from one /48 is one line too. */
    void record(InetAddress address, AddressKey countedBy, Offence reason, String detail) {
        long now = this.clock.getAsLong();
        AddressKey key = countedBy.tagged(reason.ordinal());
        int n = limiter(this.console, this.consoleOverflow, this.consoleEvicted, key, now, CONSOLE_INTERVAL_MILLIS).hit(now, CONSOLE_INTERVAL_MILLIS);
        if (n > 0) {
            LOGGER.warn("Connection from {} refused/closed: {}{}{}", address.getHostAddress(), reason, n > 1 ? " (" + n + " times since the last message)" : "",
                    detail == null || detail.isEmpty() ? "" : " - " + detail);
            if ((reason == Offence.THROTTLE_RATE || reason == Offence.THROTTLE_PENDING) && !this.hintShown) {
                this.hintShown = true;
                LOGGER.warn("If all your players come from one address (a proxy, load balancer or NAT), add it to "
                        + "security.trustedAddresses in config/aegis.properties, or set security.connectionThrottle=false.");
            }
        }
        if (this.file != null) {
            int m = limiter(this.fileLimits, this.fileOverflow, this.fileEvicted, key, now, FILE_INTERVAL_MILLIS).hit(now, FILE_INTERVAL_MILLIS);
            if (m > 0) {
                enqueue(line(OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS), reason, address.getHostAddress(), m, detail));
            }
        }
    }

    private Limiter limiter(ConcurrentHashMap<AddressKey, Limiter> map, Limiter overflow, AtomicLong lastEvict, AddressKey key, long now, long interval) {
        Limiter l = map.get(key);
        if (l == null) {
            if (map.size() >= this.maxKeys) {
                // Scan at most once per interval, on one thread at a time. Until the next scan, new addresses share the
                // overflow limiter: their events are still counted, under one line.
                long last = lastEvict.get();
                if ((last == Long.MIN_VALUE || now - last >= interval) && lastEvict.compareAndSet(last, now)) {
                    this.scans.incrementAndGet();
                    map.entrySet().removeIf(e -> e.getValue().idle(now, interval));
                }
                if (map.size() >= this.maxKeys) {
                    return overflow; // nothing idle to drop: do not grow during a flood
                }
            }
            l = map.computeIfAbsent(key, k -> new Limiter());
        }
        return l;
    }

    /** One line of the file format. */
    static String line(OffsetDateTime time, Offence reason, String ip, int count, String detail) {
        StringBuilder sb = new StringBuilder(128);
        sb.append(TIME.format(time)).append(" reason=").append(reason.name()).append(" ip=").append(ip).append(" count=").append(count);
        if (detail != null && !detail.isEmpty()) {
            sb.append(" detail=\"");
            for (int i = 0, n = Math.min(detail.length(), 200); i < n; i++) {
                char c = detail.charAt(i);
                sb.append(c == '"' ? '\'' : c < 0x20 ? ' ' : c);
            }
            sb.append('"');
        }
        return sb.toString();
    }

    private void enqueue(String line) {
        if (!this.queue.offer(line)) {
            return; // the writer is behind; the rate limit means the same addresses will show up again
        }
        if (this.writer == null) {
            startWriter();
        }
    }

    private synchronized void startWriter() {
        if (this.writer != null) {
            return;
        }
        Thread t = new Thread(this::writeLoop, "Aegis security log");
        t.setDaemon(true);
        this.writer = t;
        t.start();
    }

    private void writeLoop() {
        List<String> batch = new ArrayList<>();
        try {
            Files.createDirectories(this.file.getParent());
        } catch (IOException e) {
            LOGGER.warn("Could not create {}: {}", this.file.getParent(), e.toString());
        }
        while (true) {
            try {
                String first = this.queue.poll(60, TimeUnit.SECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                this.queue.drainTo(batch);
                try (BufferedWriter w = Files.newBufferedWriter(this.file, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND, StandardOpenOption.WRITE)) {
                    for (String line : batch) {
                        w.write(line);
                        w.write('\n');
                    }
                } catch (IOException e) {
                    LOGGER.warn("Could not write {}: {}", this.file, e.toString());
                }
                batch.clear();
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
