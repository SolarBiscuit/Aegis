package com.solarbiscuit.aegis.net.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;

/** The 0.8.2 slow-reader guard on real loopback sockets, with a sample every 20 ms instead of every second. */
@Timeout(20)
class SlowReaderGuardTest {
    private static final int MIB = 1 << 20;
    private static final int SAMPLES = 15;
    private static final long SAMPLE_MILLIS = 20;

    private final AtomicReference<String> closed = new AtomicReference<>();
    private NioEventLoopGroup group;
    private Channel listener;
    private Socket client;
    private Channel server;

    @BeforeEach
    void connect() throws Exception {
        this.group = new NioEventLoopGroup(1);
        CompletableFuture<Channel> accepted = new CompletableFuture<>();
        this.listener = new ServerBootstrap().group(this.group).channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.SO_SNDBUF, 16 * 1024)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        accepted.complete(ch);
                    }
                }).bind(InetAddress.getLoopbackAddress(), 0).sync().channel();
        this.client = new Socket();
        this.client.setReceiveBufferSize(16 * 1024); // before connecting, so the window is small from the start
        this.client.connect(this.listener.localAddress() instanceof InetSocketAddress a ? a : null);
        this.server = accepted.get(5, TimeUnit.SECONDS);
        this.server.eventLoop().submit(() -> {
        }).sync(); // registered
    }

    @AfterEach
    void disconnect() throws Exception {
        this.client.close();
        this.server.close().sync();
        this.listener.close().sync();
        this.group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }

    private ByteBuf send(int packets, int bytes) throws Exception {
        ByteBuf data = Unpooled.directBuffer(bytes).writeZero(bytes);
        for (int i = 0; i < packets; i++) {
            this.server.write(data.retainedDuplicate());
        }
        this.server.flush();
        this.server.eventLoop().submit(() -> {
        }).sync();
        return data;
    }

    private void watch(long softCap, long hardCap) {
        SlowReaderGuard.watch(this.server, softCap, hardCap, SAMPLES, SAMPLE_MILLIS, this.closed::set);
    }

    private void read(long bytes, long pauseMillis) throws Exception {
        InputStream in = this.client.getInputStream();
        byte[] chunk = new byte[32 * 1024];
        for (long left = bytes; left > 0; ) {
            int n = in.read(chunk, 0, (int) Math.min(chunk.length, left));
            assertTrue(n > 0, "connection ended with " + left + " bytes to go: " + this.closed.get());
            left -= n;
            if (pauseMillis > 0) {
                Thread.sleep(pauseMillis);
            }
        }
    }

    @Test
    void clientThatStopsReadingIsClosedAndItsPacketsAreReleased() throws Exception {
        ByteBuf data = send(8, MIB);
        watch(MIB, 64 * MIB);
        assertTrue(SlowReaderGuard.isWatching(this.server));
        assertTrue(this.server.closeFuture().await(10, TimeUnit.SECONDS), "closed");
        this.server.eventLoop().submit(() -> {
        }).sync();
        assertTrue(this.closed.get().startsWith("nothing taken for"), this.closed.get());
        assertFalse(SlowReaderGuard.isWatching(this.server));
        assertEquals(1, data.refCnt(), "every unsent packet was released");
        data.release();
    }

    @Test
    void slowClientThatKeepsReadingStays() throws Exception {
        ByteBuf data = send(8, MIB);
        watch(MIB, 64 * MIB);
        // Far more samples than a stall needs, all of them above the soft cap.
        read(4L * MIB, 5);
        assertTrue(SlowReaderGuard.isWatching(this.server), "still behind");
        assertNull(this.closed.get());
        read(4L * MIB, 0);
        for (int i = 0; i < 200 && SlowReaderGuard.isWatching(this.server); i++) {
            Thread.sleep(10);
        }
        assertFalse(SlowReaderGuard.isWatching(this.server), "caught up: no longer watched");
        assertTrue(this.server.isOpen());
        assertEquals(1, data.refCnt());
        data.release();
    }

    /** A Netty thread that is stuck sends nothing either; that is not the client's fault. */
    @Test
    void busyNettyThreadIsNotAStalledClient() throws Exception {
        ByteBuf data = send(8, MIB);
        watch(MIB, 64 * MIB);
        this.server.eventLoop().execute(() -> {
            try {
                Thread.sleep(SAMPLES * SAMPLE_MILLIS * 3);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        read(8L * MIB, 0);
        assertNull(this.closed.get());
        assertTrue(this.server.isOpen());
        data.release();
    }

    @Test
    void hardCapClosesAClientThatStillReads() throws Exception {
        ByteBuf data = send(8, MIB);
        watch(MIB, 4 * MIB);
        assertTrue(this.server.closeFuture().await(10, TimeUnit.SECONDS), "closed");
        this.server.eventLoop().submit(() -> {
        }).sync();
        assertTrue(this.closed.get().endsWith("limit " + 4 * MIB), this.closed.get());
        assertEquals(1, data.refCnt());
        data.release();
    }

    @Test
    void largestAllowedPacketFitsUnderTheHardCap() {
        assertEquals(256L * MIB, SlowReaderGuard.hardCap(256L * MIB, 64L * MIB, 128L * MIB));
        assertEquals(1088L * MIB, SlowReaderGuard.hardCap(256L * MIB, 64L * MIB, 1024L * MIB));
    }

    @Test
    void slowLinesAreNeverBanned() {
        assertFalse(Offence.SLOW_READER.bans);
    }
}
