package com.solarbiscuit.aegis.net.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.solarbiscuit.aegis.Features;
import com.solarbiscuit.aegis.config.AegisConfig;

import io.github.solarbiscuit.aegis.netty.guard.ConnectionGuard;
import io.github.solarbiscuit.aegis.netty.guard.EarlyRefusal;
import io.github.solarbiscuit.aegis.netty.guard.GuardSettings;
import io.github.solarbiscuit.aegis.netty.guard.Offence;
import io.github.solarbiscuit.aegis.netty.guard.OffenceListener;
import io.github.solarbiscuit.aegis.netty.guard.SecurityLog;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.PacketFlow;

/** Aegis's settings on aegis-netty's guard, with the default config. How the guard itself behaves is tested there. */
@Timeout(60)
class SecurityTest {
    private String trusted;

    @BeforeAll
    static void config() {
        AegisConfig.load();
        assertTrue(Features.CONNECTION_THROTTLE);
    }

    @BeforeEach
    void newServer() {
        this.trusted = AegisConfig.trustedAddresses;
        Security.serverStopped();
    }

    @AfterEach
    void restore() {
        AegisConfig.trustedAddresses = this.trusted;
        Security.serverStopped();
    }

    private static EmbeddedChannel from(String address) {
        SocketAddress remote = new InetSocketAddress(address, 50_000);
        return new EmbeddedChannel() {
            @Override
            protected SocketAddress remoteAddress0() {
                return remote;
            }

            @Override
            public SocketAddress remoteAddress() {
                return remote;
            }
        };
    }

    private static EmbeddedChannel connect(String address) {
        EmbeddedChannel ch = from(address);
        Security.onConnect(ch);
        return ch;
    }

    @Test
    void theThrottleHasTheConfiguredNumbers() {
        List<EmbeddedChannel> open = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            open.add(connect("203.0.113.1"));
            assertTrue(open.get(i).isOpen());
        }
        assertFalse(connect("203.0.113.1").isOpen(), "security.maxPendingPerAddress = 8");
        assertTrue(connect("203.0.113.2").isOpen(), "another address");
        Security.loggedIn(open.get(0));
        assertTrue(connect("203.0.113.1").isOpen(), "one place is free");
        Security.loggedIn(open.get(1));
        assertTrue(connect("203.0.113.1").isOpen());
        Security.loggedIn(open.get(2));
        assertFalse(connect("203.0.113.1").isOpen(), "security.connectionsPerWindow = 10");
    }

    @Test
    void wrongDataBansUntilTheServerStops() {
        OffenceListener listener = Security.listener(PacketFlow.SERVERBOUND);
        for (Offence offence : Offence.values()) {
            String address = "203.0.113." + (10 + offence.ordinal());
            listener.offence(from(address), offence, "test");
            assertEquals(!offence.bans(), connect(address).isOpen(), offence.name());
        }
        assertSame(OffenceListener.NONE, Security.listener(PacketFlow.CLIENTBOUND), "a client has nobody to ban");
        Security.serverStopped();
        assertTrue(connect("203.0.113." + (10 + Offence.BAD_FRAME.ordinal())).isOpen(), "a new server starts afresh, with the listener of the old one");
    }

    @Test
    void trustedAddressesAreReadAndMistakesAreSkipped() {
        AegisConfig.trustedAddresses = " 203.0.113.7 , nonsense, 10.1, ,2001:db8::/32";
        assertEquals(2, Security.trusted(AegisConfig.trustedAddresses).size());
        for (String address : new String[] {"203.0.113.7", "2001:db8:1::1", "127.0.0.1"}) {
            Security.listener(PacketFlow.SERVERBOUND).offence(from(address), Offence.BAD_FRAME, "test");
            for (int i = 0; i < 50; i++) {
                assertTrue(connect(address).isOpen(), address);
            }
        }
        assertEquals(List.of(), Security.trusted(""));
    }

    @Test
    void largestAllowedPacketFitsUnderTheHardCap() {
        long mib = 1 << 20;
        assertEquals(256 * mib, Security.hardCap(256 * mib, 64 * mib, 128 * mib), "configured value");
        assertEquals(1088 * mib, Security.hardCap(256 * mib, 64 * mib, 1024 * mib), "raised for limits.clientboundMaxPacketSize");
    }

    @Test
    void onlyConnectionsThatHaveNotStartedToLogInTimeOut() {
        for (ConnectionProtocol protocol : ConnectionProtocol.values()) {
            EmbeddedChannel ch = from("203.0.113.30");
            ch.attr(Connection.ATTRIBUTE_PROTOCOL).set(protocol);
            assertEquals(protocol == ConnectionProtocol.HANDSHAKING || protocol == ConnectionProtocol.STATUS, Security.beforeLogin(ch), protocol.name());
        }
    }

    // ---- real sockets, not from loopback, which is never limited ----

    private static InetAddress ownAddress() throws IOException {
        for (NetworkInterface n : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (n.isUp() && !n.isLoopback()) {
                for (InetAddress a : java.util.Collections.list(n.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLinkLocalAddress()) {
                        return a;
                    }
                }
            }
        }
        return null;
    }

    /** What Connection does through the mixins, and a count of the connections that got a pipeline. */
    private static final class Child extends ChannelInboundHandlerAdapter {
        final AtomicInteger pipelines;

        Child(AtomicInteger pipelines) {
            this.pipelines = pipelines;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            this.pipelines.incrementAndGet();
            Security.onConnect(ctx.channel());
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }

    private static void floodOf12(EventLoopGroup group, Class<? extends ServerChannel> type, boolean early) throws Exception {
        String what = type.getSimpleName() + ", early " + early;
        InetAddress own = ownAddress();
        assumeTrue(own != null, "no network");
        AtomicInteger pipelines = new AtomicInteger();
        List<Socket> clients = new ArrayList<>();
        try {
            Channel listener = new ServerBootstrap().group(group).channel(type).childHandler(new io.netty.channel.ChannelInitializer<>() {
                @Override
                protected void initChannel(Channel ch) {
                    ch.pipeline().addLast(new Child(pipelines));
                }
            }).bind(own, 0).sync().channel();
            if (early) {
                Security.protectListener(listener);
                Security.protectListener(listener); // must not be counted twice
                assertEquals(1, listener.pipeline().toMap().values().stream().filter(h -> h instanceof EarlyRefusal).count());
                assertTrue(listener.pipeline().first() instanceof EarlyRefusal);
                listener.eventLoop().submit(() -> { }).sync(); // until then Netty leaves it out
            }
            int refused = 0;
            int open = 0;
            for (int i = 0; i < 12; i++) {
                Socket client = new Socket();
                client.connect(listener.localAddress());
                clients.add(client);
            }
            // The last four are refused. Patient with them, because the PC can be busy, and then a look at the others.
            for (int i = clients.size() - 1; i >= 0; i--) {
                clients.get(i).setSoTimeout(i >= 8 ? 10_000 : 50);
                try {
                    assertEquals(-1, clients.get(i).getInputStream().read());
                    throw new AssertionError(what + ": closed, but not reset");
                } catch (SocketTimeoutException e) {
                    open++;
                } catch (IOException e) {
                    refused++;
                }
            }
            assertEquals(4, refused, what + ": 8 of 12 may stay, whoever counts them");
            assertEquals(8, open, what);
            assertEquals(early ? 8 : 12, pipelines.get(), what + ": connections with a pipeline");
            for (Socket client : clients) {
                client.close();
            }
            listener.close().sync();
        } finally {
            for (Socket client : clients) {
                client.close();
            }
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    void aFloodIsRefusedEarlyAndCountedOnce() throws Exception {
        floodOf12(new NioEventLoopGroup(2), NioServerSocketChannel.class, true);
    }

    /** Netty has not set the handler up yet, or skipped it: the listener has one, but this connection did not come through it (NTY-004). */
    @Test
    void aConnectionThatEarlyRefusalMissedIsCounted() {
        EmbeddedChannel listener = new EmbeddedChannel();
        Security.protectListener(listener);
        int open = 0;
        for (int i = 0; i < 12; i++) {
            SocketAddress remote = new InetSocketAddress("203.0.113.40", 50_000 + i);
            EmbeddedChannel ch = new EmbeddedChannel() {
                @Override
                public Channel parent() {
                    return listener;
                }

                @Override
                protected SocketAddress remoteAddress0() {
                    return remote;
                }
            };
            Security.onConnect(ch);
            open += ch.isOpen() ? 1 : 0;
        }
        assertEquals(8, open, "as many as the config allows");
    }

    /** What Minecraft uses on Linux. */
    @Test
    void aFloodIsRefusedEarlyWithEpollToo() throws Exception {
        assumeTrue(Epoll.isAvailable(), "not on Linux");
        floodOf12(new EpollEventLoopGroup(2), EpollServerSocketChannel.class, true);
    }

    /** Another mod has opened the listening channel, so Aegis did not see it. */
    @Test
    void withoutEarlyRefusalTheConnectionItselfIsCounted() throws Exception {
        floodOf12(new NioEventLoopGroup(2), NioServerSocketChannel.class, false);
    }

    // ---- the log and fail2ban ----

    /** Real lines of the log against the filter that Aegis ships. */
    @Test
    void fail2banFindsWhoBrokeTheProtocolAndNobodyElse(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("aegis-security.log");
        try (SecurityLog log = new SecurityLog(line -> { }, file)) {
            ConnectionGuard guard = new ConnectionGuard(GuardSettings.builder().banTime(Duration.ZERO).build(), log);
            for (Offence offence : Offence.values()) {
                for (String address : new String[] {"203.0.113.7", "2001:db8::1"}) {
                    guard.offence(from(address), offence, "a \"quoted\" reason=BANNED ip=192.0.2.1 line");
                }
            }
        }
        Pattern failregex = Pattern.compile(shippedFailregex().replace("<HOST>", "(\\S+)"));
        List<String> lines = Files.readAllLines(file);
        assertEquals(2 * Offence.values().length, lines.size());
        for (String line : lines) {
            assertTrue(line.matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d[+-]\\d{4} reason=[A-Z_]+ ip=[0-9a-f.:]+ count=1 detail=\"[^\"=]*\""), line);
            Offence offence = Offence.valueOf(line.replaceAll(".* reason=([A-Z_]+) ip.*", "$1"));
            Matcher m = failregex.matcher(line);
            assertEquals(offence.bans() || offence == Offence.BANNED, m.find(), "a bad line or a shared address is no reason: " + line);
            if (offence.bans()) {
                assertTrue(InetAddress.getByName(m.group(1)).equals(InetAddress.getByName("203.0.113.7"))
                        || InetAddress.getByName(m.group(1)).equals(InetAddress.getByName("2001:db8::1")), line);
                assertFalse(m.find(), "only one address: " + line);
            }
        }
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
}
