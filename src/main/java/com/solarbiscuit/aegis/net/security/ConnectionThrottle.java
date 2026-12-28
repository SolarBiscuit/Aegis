package com.solarbiscuit.aegis.net.security;

import java.net.InetAddress;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import com.google.common.net.InetAddresses;

/**
 * Per-address limits for connections that have not logged in yet (handshake, server-list ping, login). Vanilla 1.20.1
 * has none, so one address can open sockets as fast as it likes and keep every one of them in the login phase.
 * <ul>
 * <li>New connections: a token bucket of {@code burst} connections, refilled at {@code burst} per {@code windowMillis}.</li>
 * <li>Pending connections: at most {@code maxPending} at once that have not reached PLAY.</li>
 * <li>Bans: an address that broke the protocol (see {@link Offence}) is refused for {@code banMillis}.</li>
 * </ul>
 * IPv6 addresses are grouped by /64, the block a single host or household usually gets. Hosting companies hand out whole
 * /48s, which are 65,536 of those, enough for one server to fill the table; so once {@link #MAX_PER_48} /64s of one /48
 * are tracked, the rest of that /48 shares a single entry. Loopback and trusted addresses are never limited.
 * Thread-safe: called from every Netty thread.
 */
public final class ConnectionThrottle {
    /** Above this many tracked addresses new addresses are let through untracked, so memory stays bounded in a flood. */
    static final int MAX_TRACKED = 65536;
    /** /64s of one /48 that get an entry of their own at the same time. */
    static final int MAX_PER_48 = 64;
    /** Entries one connection looks at for the sweep, instead of the whole table at once (measured: 0.03 ms, not 0.8). */
    static final int SWEEP_STEP = 1024;

    public enum Verdict {
        ALLOW, RATE, PENDING, BANNED, UNTRACKED
    }

    private final int burst;
    private final long windowMillis;
    private final int maxPending;
    private final long banMillis;
    private final List<Cidr> trusted;
    private final LongSupplier clock;
    private final ConcurrentHashMap<AddressKey, Entry> entries = new ConcurrentHashMap<>();
    /** /48 -> how many of its /64s are in {@link #entries}. */
    private final ConcurrentHashMap<AddressKey, Integer> per48 = new ConcurrentHashMap<>();
    private final AtomicLong sweeps = new AtomicLong();
    /** Taken by the one thread that sweeps; guards the two fields below. */
    private final AtomicBoolean sweeping = new AtomicBoolean();
    private Iterator<Map.Entry<AddressKey, Entry>> sweepPosition;
    private volatile long nextSweep;

    public ConnectionThrottle(int burst, long windowMillis, int maxPending, long banMillis, List<Cidr> trusted, LongSupplier clock) {
        this.burst = burst;
        this.windowMillis = windowMillis;
        this.maxPending = maxPending;
        this.banMillis = banMillis;
        this.trusted = List.copyOf(trusted);
        this.clock = clock;
        this.nextSweep = clock.getAsLong() + windowMillis;
    }

    /** Milliseconds from 0 up. Unlike the time of day, they do not jump when somebody sets the PC's clock (0.8.4). */
    static LongSupplier clock() {
        long start = System.nanoTime();
        return () -> (System.nanoTime() - start) / 1_000_000;
    }

    /**
     * The answer to a new connection. An allowed one counts as pending, on the entry it was counted on, until
     * {@link #leftPending} (its address may be counted on another entry by then).
     */
    public static final class Ticket {
        private static final Ticket UNTRACKED = new Ticket(Verdict.UNTRACKED, null, null);

        private final Verdict verdict;
        private final AddressKey key;
        private Entry pendingOn;

        private Ticket(Verdict verdict, AddressKey key, Entry pendingOn) {
            this.verdict = verdict;
            this.key = key;
            this.pendingOn = pendingOn;
        }

        public Verdict verdict() {
            return this.verdict;
        }

        /** What the connection was counted by. */
        AddressKey key() {
            return this.key;
        }

        /** The connection reached PLAY or closed. Only the first call counts. */
        public synchronized void leftPending() {
            Entry entry = this.pendingOn;
            this.pendingOn = null;
            if (entry != null) {
                synchronized (entry) {
                    entry.pending--;
                }
            }
        }
    }

    private static final class Entry {
        double tokens;
        long refilledAt;
        int pending;
        long bannedUntil;
        boolean removed; // dropped by the sweep; a caller still holding it looks the address up again

        Entry(double tokens, long now) {
            this.tokens = tokens;
            this.refilledAt = now;
        }
    }

    /** Whether {@code address} is never limited (loopback or trusted). */
    public boolean isExempt(InetAddress address) {
        return isExempt(address, this.trusted);
    }

    /** Whether {@code address} is loopback or inside one of {@code trusted}. Also used with the throttle off. */
    public static boolean isExempt(InetAddress address, List<Cidr> trusted) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress()) {
            return true;
        }
        for (Cidr c : trusted) {
            if (c.contains(address)) {
                return true;
            }
        }
        return false;
    }

    /** Decides about a new connection from {@code address}. */
    public Ticket tryAccept(InetAddress address) {
        if (isExempt(address)) {
            return Ticket.UNTRACKED;
        }
        long now = this.clock.getAsLong();
        sweepIfDue(now);
        while (true) {
            AddressKey key = countedBy(address);
            Entry entry = entry(key, now);
            if (entry == null) {
                return Ticket.UNTRACKED;
            }
            synchronized (entry) {
                if (!entry.removed) {
                    Verdict verdict = decide(entry, now);
                    return new Ticket(verdict, key, verdict == Verdict.ALLOW ? entry : null);
                }
            }
            forget(key, entry);
        }
    }

    /** The address or /64 itself, or its /48 if that already has {@link #MAX_PER_48} others in the table. */
    AddressKey countedBy(InetAddress address) {
        AddressKey key = AddressKey.of(address);
        AddressKey slash48 = key.slash48();
        if (slash48 != null && !this.entries.containsKey(key) && this.per48.getOrDefault(slash48, 0) >= MAX_PER_48) {
            return slash48;
        }
        return key;
    }

    /** Called with the entry's lock held. */
    private Verdict decide(Entry entry, long now) {
        if (now < entry.bannedUntil) {
            return Verdict.BANNED;
        }
        refill(entry, now);
        if (entry.tokens < 1) {
            return Verdict.RATE;
        }
        if (entry.pending >= this.maxPending) {
            return Verdict.PENDING;
        }
        entry.tokens -= 1;
        entry.pending++;
        return Verdict.ALLOW;
    }

    /** Refuses every connection counted like {@code address} for the ban time. Returns whether it banned. */
    public boolean ban(InetAddress address) {
        if (this.banMillis <= 0 || isExempt(address)) {
            return false;
        }
        long now = this.clock.getAsLong();
        while (true) {
            AddressKey key = countedBy(address);
            Entry entry = entry(key, now);
            if (entry == null) {
                return false;
            }
            synchronized (entry) {
                if (!entry.removed) {
                    entry.bannedUntil = Math.max(entry.bannedUntil, now + this.banMillis);
                    return true;
                }
            }
            forget(key, entry);
        }
    }

    /** The entry for {@code key}, created if needed; null when too many addresses are tracked already. */
    private Entry entry(AddressKey key, long now) {
        Entry entry = this.entries.get(key);
        if (entry == null) {
            if (this.entries.size() >= MAX_TRACKED) {
                return null;
            }
            entry = this.entries.computeIfAbsent(key, k -> {
                AddressKey slash48 = k.slash48();
                if (slash48 != null) {
                    this.per48.merge(slash48, 1, Integer::sum);
                }
                return new Entry(this.burst, now);
            });
        }
        return entry;
    }

    /** Takes an entry marked as removed out of the table (whoever sees it first; the rest find it gone). */
    private void forget(AddressKey key, Entry entry) {
        if (this.entries.remove(key, entry)) {
            AddressKey slash48 = key.slash48();
            if (slash48 != null) {
                this.per48.computeIfPresent(slash48, (k, n) -> n == 1 ? null : n - 1);
            }
        }
    }

    private void refill(Entry entry, long now) {
        long elapsed = now - entry.refilledAt;
        if (elapsed > 0) {
            entry.tokens = Math.min(this.burst, entry.tokens + elapsed * (double) this.burst / this.windowMillis);
            entry.refilledAt = now;
        }
    }

    /**
     * Drops addresses that have nothing left to remember. A sweep starts at most once per window, and each new connection
     * does {@link #SWEEP_STEP} entries of it, on one thread at a time (up to 0.7.1 one connection did all 65,536, while the
     * players on its Netty thread waited).
     */
    private void sweepIfDue(long now) {
        if (now < this.nextSweep || !this.sweeping.compareAndSet(false, true)) {
            return;
        }
        try {
            if (now < this.nextSweep) {
                return; // another thread finished the sweep in between
            }
            if (this.sweepPosition == null) {
                this.sweeps.incrementAndGet();
                this.sweepPosition = this.entries.entrySet().iterator();
            }
            for (int i = 0; i < SWEEP_STEP && this.sweepPosition.hasNext(); i++) {
                Map.Entry<AddressKey, Entry> e = this.sweepPosition.next();
                Entry entry = e.getValue();
                boolean idle;
                synchronized (entry) {
                    refill(entry, now);
                    idle = entry.pending == 0 && entry.tokens >= this.burst && now >= entry.bannedUntil;
                    entry.removed |= idle;
                }
                if (idle) {
                    forget(e.getKey(), entry);
                }
            }
            if (!this.sweepPosition.hasNext()) {
                this.sweepPosition = null;
                this.nextSweep = now + this.windowMillis;
            }
        } finally {
            this.sweeping.set(false);
        }
    }

    int tracked() {
        return this.entries.size();
    }

    long sweeps() {
        return this.sweeps.get();
    }

    /** An address block, "203.0.113.7", "10.0.0.0/8" or "2001:db8::/32". */
    public record Cidr(byte[] network, int prefix) {
        public static Cidr parse(String text) {
            String t = text.trim();
            int slash = t.indexOf('/');
            String host = slash < 0 ? t : t.substring(0, slash);
            if (!InetAddresses.isInetAddress(host)) {
                // Strict literal check: InetAddress.getByName expands shorthand ("10.1" = 10.0.0.1) and sends anything it
                // cannot parse ("999.1.1.1") to DNS.
                throw new IllegalArgumentException("not an IP address: " + text);
            }
            byte[] addr = InetAddresses.forString(host).getAddress();
            int bits = addr.length * 8;
            int prefix = slash < 0 ? bits : Integer.parseInt(t.substring(slash + 1).trim());
            if (prefix < 0 || prefix > bits) {
                throw new IllegalArgumentException("bad prefix length: " + text);
            }
            return new Cidr(addr, prefix);
        }

        public boolean contains(InetAddress address) {
            byte[] a = address.getAddress();
            if (a.length != this.network.length) {
                return false;
            }
            int full = this.prefix / 8;
            for (int i = 0; i < full; i++) {
                if (a[i] != this.network[i]) {
                    return false;
                }
            }
            int rest = this.prefix % 8;
            if (rest == 0) {
                return true;
            }
            int mask = (0xFF << (8 - rest)) & 0xFF;
            return (a[full] & mask) == (this.network[full] & mask);
        }
    }
}
