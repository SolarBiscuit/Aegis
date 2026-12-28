package com.solarbiscuit.aegis.net.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.time.Duration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.solarbiscuit.aegis.net.security.ConnectionThrottle.Cidr;
import com.solarbiscuit.aegis.net.security.ConnectionThrottle.Verdict;

class SecurityTest {
    private final AtomicLong now = new AtomicLong(1_000_000);

    private ConnectionThrottle throttle(List<Cidr> trusted) {
        // Defaults: 10 per 3 s, 8 pending, 60 s ban.
        return new ConnectionThrottle(10, 3000, 8, 60_000, trusted, this.now::get);
    }

    /** Tickets of allowed connections by address, newest first. */
    private final java.util.Map<InetAddress, java.util.Deque<ConnectionThrottle.Ticket>> tickets = new java.util.concurrent.ConcurrentHashMap<>();

    private Verdict accept(ConnectionThrottle t, InetAddress address) {
        ConnectionThrottle.Ticket ticket = t.tryAccept(address);
        if (ticket.verdict() == Verdict.ALLOW) {
            this.tickets.computeIfAbsent(address, a -> new java.util.concurrent.ConcurrentLinkedDeque<>()).push(ticket);
        }
        return ticket.verdict();
    }

    /** The newest connection from {@code address} logged in or closed. */
    private void left(InetAddress address) {
        this.tickets.get(address).pop().leftPending();
    }

    private static InetAddress ip(String s) throws Exception {
        return InetAddress.getByName(s);
    }

    @Test
    void burstThenRefillAtTheConfiguredRate() throws Exception {
        ConnectionThrottle t = throttle(List.of());
        InetAddress a = ip("203.0.113.7");
        for (int i = 0; i < 8; i++) {
            assertEquals(Verdict.ALLOW, accept(t, a));
            left(a); // a ping that finished right away
        }
        assertEquals(Verdict.ALLOW, accept(t, a));
        left(a);
        assertEquals(Verdict.ALLOW, accept(t, a));
        left(a);
        assertEquals(Verdict.RATE, accept(t, a), "11th connection inside the window");
        assertEquals(Verdict.ALLOW, accept(t, ip("203.0.113.8")), "other addresses are not affected");
        this.now.addAndGet(300); // 10 per 3000 ms = one token per 300 ms
        assertEquals(Verdict.ALLOW, accept(t, a));
        assertEquals(Verdict.RATE, accept(t, a));
    }

    @Test
    void pendingConnectionsAreCappedUntilTheyLogInOrClose() throws Exception {
        ConnectionThrottle t = throttle(List.of());
        InetAddress a = ip("198.51.100.1");
        for (int i = 0; i < 8; i++) {
            assertEquals(Verdict.ALLOW, accept(t, a));
        }
        assertEquals(Verdict.PENDING, accept(t, a));
        left(a);
        assertEquals(Verdict.ALLOW, accept(t, a));
    }

    @Test
    void offenceBansTheAddressForTheBanTime() throws Exception {
        ConnectionThrottle t = throttle(List.of());
        InetAddress a = ip("192.0.2.50");
        assertTrue(t.ban(a));
        assertEquals(Verdict.BANNED, accept(t, a));
        this.now.addAndGet(59_999);
        assertEquals(Verdict.BANNED, accept(t, a));
        this.now.addAndGet(1);
        assertEquals(Verdict.ALLOW, accept(t, a));

        ConnectionThrottle noBans = new ConnectionThrottle(10, 3000, 8, 0, List.of(), this.now::get);
        assertFalse(noBans.ban(a));
        assertEquals(Verdict.ALLOW, accept(noBans, a));
    }

    @Test
    void ipv6IsLimitedPerSlash64() throws Exception {
        ConnectionThrottle t = throttle(List.of());
        assertTrue(t.ban(ip("2001:db8:1:2::1")));
        assertEquals(Verdict.BANNED, accept(t, ip("2001:db8:1:2:ffff::9")), "same /64");
        assertEquals(Verdict.ALLOW, accept(t, ip("2001:db8:1:3::1")), "next /64");
    }

    @Test
    void loopbackAndTrustedAddressesAreNeverLimited() throws Exception {
        ConnectionThrottle t = throttle(List.of(Cidr.parse("10.0.0.0/8"), Cidr.parse("203.0.113.9")));
        for (String s : new String[] {"127.0.0.1", "::1", "10.20.30.40", "203.0.113.9"}) {
            InetAddress a = ip(s);
            for (int i = 0; i < 50; i++) {
                assertEquals(Verdict.UNTRACKED, accept(t, a), s);
            }
            assertFalse(t.ban(a), s);
        }
        assertEquals(0, t.tracked());
    }

    @Test
    void idleAddressesAreForgotten() throws Exception {
        ConnectionThrottle t = throttle(List.of());
        InetAddress a = ip("203.0.113.20");
        accept(t, a);
        left(a);
        accept(t, ip("203.0.113.21")); // still pending: kept
        assertEquals(2, t.tracked());
        this.now.addAndGet(3000);
        accept(t, ip("203.0.113.22")); // triggers the sweep
        assertEquals(2, t.tracked(), "the idle address was dropped, the pending one and the new one stay");
    }

    @Test
    void cidrParsing() throws Exception {
        assertTrue(Cidr.parse("10.0.0.0/8").contains(ip("10.255.0.1")));
        assertFalse(Cidr.parse("10.0.0.0/8").contains(ip("11.0.0.1")));
        assertTrue(Cidr.parse("192.168.1.128/25").contains(ip("192.168.1.200")));
        assertFalse(Cidr.parse("192.168.1.128/25").contains(ip("192.168.1.100")));
        assertTrue(Cidr.parse("2001:db8::/32").contains(ip("2001:db8:ffff::1")));
        assertFalse(Cidr.parse("2001:db8::/32").contains(ip("10.0.0.1")), "IPv4 never matches an IPv6 block");
        assertThrows(IllegalArgumentException.class, () -> Cidr.parse("example.com"), "never a DNS lookup");
        assertThrows(IllegalArgumentException.class, () -> Cidr.parse("cafe"), "hex word, not an address");
        assertThrows(IllegalArgumentException.class, () -> Cidr.parse("10.0.0.0/33"));
        assertThrows(IllegalArgumentException.class, () -> Cidr.parse("10.0.0.0/x"));
        assertTrue(Cidr.parse("::ffff:192.0.2.1").contains(ip("192.0.2.1")), "IPv4-mapped IPv6 is the IPv4 address");
    }

    @Test
    void malformedNumericAddressesAreRejectedWithoutDns() {
        // "10.1" used to be expanded to 10.0.0.1 by InetAddress, and "999.1.1.1" went to a DNS lookup (~100 ms on
        // Windows) before failing. The first call loads classes, which on a busy machine can take longer than the limit.
        assertThrows(IllegalArgumentException.class, () -> Cidr.parse("10.0.0.0/x"));
        assertTimeoutPreemptively(Duration.ofMillis(50), () -> {
            for (String s : new String[] {"999.1.1.1", "10.1", "10.0.0.256", "1.2.3.4.5", "2001:db8::g", "10.0.0.0/8/8"}) {
                assertThrows(IllegalArgumentException.class, () -> Cidr.parse(s), s);
            }
        });
    }

    @Test
    void trustedAddressesAreExemptWithoutAThrottle() throws Exception {
        List<Cidr> trusted = List.of(Cidr.parse("10.0.0.0/8"));
        assertTrue(ConnectionThrottle.isExempt(ip("10.1.2.3"), trusted));
        assertTrue(ConnectionThrottle.isExempt(ip("127.0.0.1"), List.of()));
        assertFalse(ConnectionThrottle.isExempt(ip("203.0.113.7"), trusted));
    }

    @Test
    void logIsRateLimitedPerSlash64() throws Exception {
        SecurityLog log = new SecurityLog(null, this.now::get, 100);
        for (int i = 1; i <= 10_000; i++) {
            log.record(ip("2001:db8:1:2:0:0:" + Integer.toHexString(i >>> 16) + ":" + Integer.toHexString(i & 0xFFFF)), Offence.BANNED, null);
        }
        assertEquals(1, log.consoleKeys(), "one /64, one reason: one limiter");
    }

    @Test
    void logMemoryIsBoundedDuringAFlood() throws Exception {
        SecurityLog log = new SecurityLog(null, this.now::get, 100);
        for (int i = 0; i < 2_000; i++) {
            log.record(ip("198.18." + (i >>> 8) + "." + (i & 0xFF)), Offence.THROTTLE_RATE, null);
        }
        assertTrue(log.consoleKeys() <= 100, "distinct addresses within one interval: " + log.consoleKeys());
    }

    @Test
    void floodBeyondTheKeyCapScansAtMostOncePerInterval() throws Exception {
        // Up to 0.5.5 every event with a new address scanned the whole full map (16,384 entries in production) on its
        // Netty thread: O(maxKeys) per refused connection during a distributed flood.
        SecurityLog log = new SecurityLog(null, this.now::get, 100);
        for (int i = 0; i < 5_000; i++) {
            log.record(ip("198.18." + (i >>> 8) + "." + (i & 0xFF)), Offence.THROTTLE_RATE, null);
        }
        assertTrue(log.consoleKeys() <= 100);
        assertEquals(1, log.scans(), "one scan for the whole flood inside one interval");
        this.now.addAndGet(SecurityLog.CONSOLE_INTERVAL_MILLIS);
        log.record(ip("198.19.0.1"), Offence.THROTTLE_RATE, null);
        assertEquals(2, log.scans(), "a new interval may scan again, and then finds idle entries");
        assertTrue(log.consoleKeys() <= 100);
    }

    // ---- 0.8.0: one IPv6 /48 cannot fill the table, and the sweep is spread out ----

    /** The {@code n}th /64 of 2001:db8:1::/48. */
    private static InetAddress slash64(int n) throws Exception {
        return ip("2001:db8:1:" + Integer.toHexString(n) + "::1");
    }

    @Test
    void oneSlash48CannotFillTheTable() throws Exception {
        // Up to 0.7.1 each of the 65,536 /64s got an entry: the table was full and everyone else went unlimited.
        ConnectionThrottle t = throttle(List.of());
        int allowed = 0;
        for (int i = 0; i < 65_536; i++) {
            if (accept(t, slash64(i)) == Verdict.ALLOW) {
                allowed++;
            }
        }
        assertEquals(ConnectionThrottle.MAX_PER_48 + 1, t.tracked(), "64 /64s and one entry for the rest");
        assertEquals(ConnectionThrottle.MAX_PER_48 + 8, allowed, "the rest shares one pending limit");
        assertEquals(Verdict.ALLOW, accept(t, slash64(3)), "a /64 with an entry keeps it");
        assertEquals(Verdict.ALLOW, accept(t, ip("2001:db8:2::1")), "another /48 is not affected");
        assertEquals(Verdict.ALLOW, accept(t, ip("203.0.113.7")), "nor is IPv4");
    }

    @Test
    void pendingIsTakenOffTheEntryItWasCountedOn() throws Exception {
        ConnectionThrottle t = throttle(List.of());
        for (int i = 0; i < ConnectionThrottle.MAX_PER_48; i++) {
            accept(t, slash64(i));
        }
        InetAddress late = slash64(1000);
        assertEquals(Verdict.ALLOW, accept(t, late), "counted on the shared entry");
        for (int i = 0; i < ConnectionThrottle.MAX_PER_48; i++) {
            left(slash64(i));
        }
        this.now.addAndGet(3000);
        accept(t, ip("203.0.113.1")); // sweeps the 64 away
        assertEquals(2, t.tracked(), "the shared entry, still pending, and the new address");
        assertEquals(Verdict.ALLOW, accept(t, late), "there is room again: an entry of its own this time");
        left(late); // the second connection
        left(late); // the first one, counted on the shared entry
        left(ip("203.0.113.1"));
        this.now.addAndGet(3000);
        accept(t, ip("203.0.113.2"));
        assertEquals(1, t.tracked(), "nothing is left counted as pending on the wrong entry");
    }

    @Test
    void ticketCountsOnlyOnce() throws Exception {
        ConnectionThrottle t = throttle(List.of());
        InetAddress a = ip("203.0.113.7");
        ConnectionThrottle.Ticket first = t.tryAccept(a);
        for (int i = 0; i < 7; i++) {
            accept(t, a);
        }
        first.leftPending();
        first.leftPending(); // logged in, then closed
        assertEquals(Verdict.ALLOW, accept(t, a));
        assertEquals(Verdict.PENDING, accept(t, a));
    }

    @Test
    void banFromTheSharedEntryDoesNotTouchTheOthers() throws Exception {
        ConnectionThrottle t = throttle(List.of());
        for (int i = 0; i < ConnectionThrottle.MAX_PER_48; i++) {
            accept(t, slash64(i));
        }
        assertTrue(t.ban(slash64(500)));
        assertEquals(Verdict.BANNED, accept(t, slash64(501)), "same shared entry");
        assertEquals(Verdict.ALLOW, accept(t, slash64(0)), "has its own");
    }

    @Test
    void sweepIsSpreadOverConnections() throws Exception {
        ConnectionThrottle t = throttle(List.of());
        int n = 10_000;
        for (int i = 0; i < n; i++) {
            t.tryAccept(ip("198.18." + (i >>> 8) + "." + (i & 0xFF))).leftPending();
        }
        assertEquals(n, t.tracked());
        this.now.addAndGet(3000);
        InetAddress a = ip("203.0.113.7");
        t.tryAccept(a).leftPending();
        assertEquals(n + 1 - ConnectionThrottle.SWEEP_STEP, t.tracked(), "one connection does one step");
        for (int i = 0; i < n / ConnectionThrottle.SWEEP_STEP; i++) {
            t.tryAccept(a).leftPending();
        }
        assertEquals(1, t.tracked(), "and a few connections finish it");
        assertEquals(1, t.sweeps());
    }

    @Test
    void entryRemovedByTheSweepIsNotUsedAgain() throws Exception {
        // Connections and sweeps from many threads: every allowed connection must be counted on an entry in the table.
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
        ConnectionThrottle t = new ConnectionThrottle(1000, 1, 1000, 1000, List.of(), clock::incrementAndGet);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Future<?>> done = new java.util.ArrayList<>();
            for (int thread = 0; thread < 4; thread++) {
                done.add(pool.submit(() -> {
                    for (int i = 0; i < 50_000; i++) {
                        t.tryAccept(slash64(i % 100)).leftPending();
                    }
                    return null;
                }));
            }
            for (java.util.concurrent.Future<?> f : done) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        clock.addAndGet(1_000_000);
        t.tryAccept(ip("203.0.113.1"));
        assertEquals(1, t.tracked(), "everything else was idle and could be dropped");
        for (int i = 0; i < ConnectionThrottle.MAX_PER_48; i++) {
            assertEquals(Verdict.ALLOW, accept(t, slash64(200 + i)));
        }
        assertEquals(1 + ConnectionThrottle.MAX_PER_48, t.tracked(), "the /48 count went back to zero");
    }

    @Test
    void floodFromOneSlash48IsOneLogKey() throws Exception {
        ConnectionThrottle t = throttle(List.of());
        SecurityLog log = new SecurityLog(null, this.now::get, 100);
        int refused = 0;
        for (int i = 0; i < 5_000; i++) {
            ConnectionThrottle.Ticket ticket = t.tryAccept(slash64(i));
            if (ticket.verdict() != Verdict.ALLOW) {
                log.record(slash64(i), ticket.key(), Offence.THROTTLE_PENDING, null);
                refused++;
            }
        }
        assertTrue(refused > 4_900);
        assertEquals(1, log.consoleKeys());
    }

    @Test
    void onlyOneThreadSweepsPerWindow() throws Exception {
        ConnectionThrottle t = throttle(List.of());
        this.now.addAndGet(3000); // a sweep is due
        int threads = 8;
        java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(threads);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            List<java.util.concurrent.Future<?>> done = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int n = i;
                done.add(pool.submit(() -> {
                    start.await();
                    for (int j = 0; j < 100; j++) {
                        accept(t, ip("203.0.113." + n));
                    }
                    return null;
                }));
            }
            for (java.util.concurrent.Future<?> f : done) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, t.sweeps(), "the clock did not move: exactly one sweep");
    }

    @Test
    void refusedConnectionsAreResetNotClosedGracefully() throws Exception {
        // FIN leaves the server a TIME_WAIT entry per refused socket; RST does not. The client sees "Connection reset".
        io.netty.channel.nio.NioEventLoopGroup group = new io.netty.channel.nio.NioEventLoopGroup(1);
        try {
            io.netty.channel.Channel server = new io.netty.bootstrap.ServerBootstrap().group(group)
                    .channel(io.netty.channel.socket.nio.NioServerSocketChannel.class)
                    .childHandler(new io.netty.channel.ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelActive(io.netty.channel.ChannelHandlerContext ctx) {
                            Security.abort(ctx.channel());
                        }
                    })
                    .bind(InetAddress.getLoopbackAddress(), 0).sync().channel();
            int port = ((java.net.InetSocketAddress) server.localAddress()).getPort();
            try (java.net.Socket client = new java.net.Socket(InetAddress.getLoopbackAddress(), port)) {
                client.setSoTimeout(5000);
                assertThrows(java.net.SocketException.class, () -> client.getInputStream().read(), "reset, not end of stream");
            }
            server.close().sync();
        } finally {
            group.shutdownGracefully().sync();
        }
    }

    @Test
    void logLineFormatMatchesTheFail2banFilter() throws Exception {
        String line = SecurityLog.line(OffsetDateTime.of(2026, 11, 5, 13, 40, 0, 0, ZoneOffset.ofHours(1)),
                Offence.OVERSIZED_FRAME, "203.0.113.7", 3, "a \"quoted\"\nline");
        assertEquals("2026-11-05T13:40:00+0100 reason=OVERSIZED_FRAME ip=203.0.113.7 count=3 detail=\"a 'quoted' line\"", line);

        // The failregex shipped in docs/fail2ban/filter.d/aegis.conf, with fail2ban's <HOST> as a plain group.
        Pattern failregex = Pattern.compile(shippedFailregex().replace("<HOST>", "(\\S+)"));
        var m = failregex.matcher(line);
        assertTrue(m.find());
        assertEquals("203.0.113.7", m.group(1));
        String v6 = SecurityLog.line(OffsetDateTime.of(2026, 11, 5, 13, 40, 0, 0, ZoneOffset.UTC), Offence.BANNED, "2001:db8::1", 1, null);
        assertEquals("2026-11-05T13:40:00+0000 reason=BANNED ip=2001:db8::1 count=1", v6);
        m = failregex.matcher(v6);
        assertTrue(m.find());
        assertEquals("2001:db8::1", m.group(1));
        String throttle = SecurityLog.line(OffsetDateTime.now(), Offence.THROTTLE_RATE, "203.0.113.7", 1, null);
        assertFalse(failregex.matcher(throttle).find(), "busy NATs hit the throttle: not a fail2ban reason by default");
    }

    private static String shippedFailregex() throws Exception {
        // Tests run in build/test-run.
        Path filter = Paths.get("").toAbsolutePath().getParent().getParent().resolve("docs/fail2ban/filter.d/aegis.conf");
        for (String l : Files.readAllLines(filter)) {
            if (l.startsWith("failregex = ")) {
                return l.substring("failregex = ".length());
            }
        }
        throw new AssertionError("no failregex in " + filter);
    }

    @Test
    void logLimiterCountsRepeatsBetweenLines() {
        SecurityLog.Limiter l = new SecurityLog.Limiter();
        assertEquals(1, l.hit(0, 10_000));
        assertEquals(0, l.hit(1_000, 10_000));
        assertEquals(0, l.hit(9_999, 10_000));
        assertEquals(3, l.hit(10_000, 10_000), "the two suppressed events plus this one");
    }

    /**
     * Bans, limits and the rate of log lines must not follow the PC's clock: up to 0.8.3, setting it back an hour made a ban last
     * an hour longer and kept the log silent about an address for that hour.
     */
    @Test
    void nothingIsCountedWithTheTimeOfDay() throws Exception {
        com.solarbiscuit.aegis.config.AegisConfig.load();
        java.lang.reflect.Method state = Security.class.getDeclaredMethod("state");
        state.setAccessible(true);
        Object s = state.invoke(null);
        for (String part : new String[] {"throttle", "log"}) {
            java.lang.reflect.Method get = s.getClass().getDeclaredMethod(part);
            get.setAccessible(true);
            Object user = get.invoke(s);
            java.lang.reflect.Field clock = user.getClass().getDeclaredField("clock");
            clock.setAccessible(true);
            long now = ((java.util.function.LongSupplier) clock.get(user)).getAsLong();
            assertTrue(now >= 0 && now < Duration.ofDays(1).toMillis(), part + " counts from " + now);
        }
    }

    @Test
    void clockStartsAtZeroAndNeverRunsBackwards() throws Exception {
        java.util.function.LongSupplier clock = ConnectionThrottle.clock();
        long last = clock.getAsLong();
        assertTrue(last >= 0 && last < 60_000, "starts at " + last);
        long end = System.nanoTime() + 30_000_000;
        while (System.nanoTime() < end) {
            long now = clock.getAsLong();
            assertTrue(now >= last, last + " -> " + now);
            last = now;
        }
        assertTrue(last >= 29, "and it does count: " + last);
    }
}
