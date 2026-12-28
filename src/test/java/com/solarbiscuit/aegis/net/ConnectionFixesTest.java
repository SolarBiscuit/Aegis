package com.solarbiscuit.aegis.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.solarbiscuit.aegis.net.compression.AegisCompressDecoder;
import com.solarbiscuit.aegis.net.compression.AegisCompressEncoder;
import com.solarbiscuit.aegis.net.compression.CompressionInstaller;

import io.github.solarbiscuit.aegis.deflate.Deflate;
import io.github.solarbiscuit.aegis.deflate.NativeCounters;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.network.protocol.PacketFlow;

/** Tests for the 0.2.1 connection fixes. Each one failed (or could not be written) before its fix. */
class ConnectionFixesTest {

    // ---- login compression order ----

    /** Swallows writes and keeps their promises open, like a socket whose send buffer is full. */
    private static final class StalledSocket extends ChannelOutboundHandlerAdapter {
        final List<ChannelPromise> promises = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            ReferenceCountUtil.release(msg);
            this.promises.add(promise);
        }

        @Override
        public void flush(ChannelHandlerContext ctx) {
        }
    }

    /** Stands in for the compression encoder: records each packet together with whether compression was on. */
    private static final class Recorder extends ChannelOutboundHandlerAdapter {
        final AtomicBoolean compressionOn = new AtomicBoolean();
        final List<String> written = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            this.written.add(msg + (this.compressionOn.get() ? ":compressed" : ":plain"));
            ctx.write(msg, promise);
        }
    }

    private static List<String> login(boolean fixed) throws Exception {
        DefaultEventLoopGroup group = new DefaultEventLoopGroup(1);
        try {
            Channel ch = new LocalChannel();
            StalledSocket socket = new StalledSocket();
            Recorder recorder = new Recorder();
            ch.pipeline().addLast(socket, recorder);
            group.register(ch).sync();

            // What ServerLoginPacketListenerImpl.handleAcceptedLogin does from the server thread: each Connection.send
            // becomes one event loop task.
            if (fixed) {
                LoginCompressionOrder.sendThenEnable(ch, () -> ch.writeAndFlush("compression"), () -> recorder.compressionOn.set(true));
            } else {
                ch.eventLoop().execute(() -> ch.writeAndFlush("compression").addListener(f -> recorder.compressionOn.set(true)));
            }
            ch.eventLoop().execute(() -> ch.writeAndFlush("profile"));
            ch.eventLoop().submit(() -> {
            }).sync();
            ch.eventLoop().submit(() -> socket.promises.forEach(ChannelPromise::setSuccess)).sync();
            ch.close().sync();
            return new ArrayList<>(recorder.written);
        } finally {
            group.shutdownGracefully().sync();
        }
    }

    @Test
    void vanillaOrderSendsTheProfileUncompressedWhenTheSocketIsBusy() throws Exception {
        assertEquals(List.of("compression:plain", "profile:plain"), login(false));
    }

    @Test
    void compressionIsOnBeforeTheProfilePacket() throws Exception {
        assertEquals(List.of("compression:plain", "profile:compressed"), login(true));
    }

    /**
     * A client that answers the moment Set Compression reaches it: the earliest its reply can be read is the next event
     * loop task after the write.
     */
    private static final class ReplyingSocket extends ChannelOutboundHandlerAdapter {
        final AtomicBoolean compressionOn = new AtomicBoolean();
        final CompletableFuture<Boolean> replyReadWithCompression = new CompletableFuture<>();

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if ("compression".equals(msg)) {
                ctx.executor().execute(() -> this.replyReadWithCompression.complete(this.compressionOn.get()));
            }
            ReferenceCountUtil.release(msg);
            promise.setSuccess();
        }
    }

    @Test
    void clientReplyRightAfterSetCompressionIsDecompressed() throws Exception {
        DefaultEventLoopGroup group = new DefaultEventLoopGroup(1);
        try {
            Channel ch = new LocalChannel();
            ReplyingSocket socket = new ReplyingSocket();
            ch.pipeline().addLast(socket);
            group.register(ch).sync();
            // From the server thread, as handleAcceptedLogin does. Up to 0.5.3 the write and the compression switch were
            // two tasks, and on the first login the server thread was slow between queueing them (class loading): the
            // reply was read in between. Now the switch is part of the write's task, however slow the caller is.
            LoginCompressionOrder.sendThenEnable(ch, () -> ch.writeAndFlush("compression"), () -> {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20)); // slow first-use class loading
                socket.compressionOn.set(true);
            });
            assertTrue(socket.replyReadWithCompression.get(5, TimeUnit.SECONDS), "the reply was read before decompression was on");
            ch.close().sync();
        } finally {
            group.shutdownGracefully().sync();
        }
    }

    @Test
    void onTheEventLoopCompressionIsTurnedOnInline() {
        EmbeddedChannel ch = new EmbeddedChannel();
        AtomicBoolean on = new AtomicBoolean();
        AtomicBoolean sent = new AtomicBoolean();
        LoginCompressionOrder.sendThenEnable(ch, () -> sent.set(true), () -> on.set(sent.get()));
        assertTrue(on.get(), "both ran inline, send first");
        assertFalse(ch.finish());
    }

    // ---- compressor never leaked by setupCompression ----

    private static EmbeddedChannel connection(boolean withEncoder) {
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast("decoder", new ChannelDuplexHandler());
        if (withEncoder) {
            ch.pipeline().addLast("encoder", new ChannelDuplexHandler());
        }
        return ch;
    }

    @Test
    void compressionIsInstalledAndFreedOnClose() {
        long created = NativeCounters.created();
        long closed = NativeCounters.closed();
        EmbeddedChannel ch = connection(true);
        assertTrue(CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 256, true, Deflate.javaBackend(), 6, h -> {
        }));
        assertInstanceOf(AegisCompressDecoder.class, ch.pipeline().get("decompress"));
        assertInstanceOf(AegisCompressEncoder.class, ch.pipeline().get("compress"));
        // A new threshold reuses the handlers.
        assertTrue(CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 512, true, Deflate.javaBackend(), 6, h -> {
        }));
        assertEquals(1, NativeCounters.created() - created);
        ch.close();
        assertEquals(1, NativeCounters.closed() - closed);
        assertFalse(ch.finish());
    }

    @Test
    void closedConnectionGetsNoCompressor() {
        long created = NativeCounters.created();
        long closed = NativeCounters.closed();
        EmbeddedChannel ch = connection(true);
        ch.close(); // the pipeline is torn down: a handler added now would never be removed
        assertTrue(CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 256, true, Deflate.javaBackend(), 6, h -> {
        }));
        assertEquals(NativeCounters.created() - created, NativeCounters.closed() - closed);
        assertFalse(ch.finish());
    }

    @Test
    void failedInstallReleasesTheUnattachedHalf() {
        long created = NativeCounters.created();
        long closed = NativeCounters.closed();
        EmbeddedChannel ch = connection(false); // no "encoder": adding "compress" before it throws
        assertThrows(NoSuchElementException.class, () -> CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 256, true, Deflate.javaBackend(), 6, h -> {
        }));
        assertEquals(1, NativeCounters.created() - created);
        assertEquals(0, NativeCounters.closed() - closed, "the decoder that did get added still uses it");
        ch.close();
        assertEquals(1, NativeCounters.closed() - closed);
        assertFalse(ch.finish());
    }

    // ---- every native context is freed (0.6.0, roadmap H4) ----

    @Test
    void nativeCompressorCountsBalanceOnEveryPath() {
        long base = NativeCounters.live();
        EmbeddedChannel ch = connection(true);
        assertTrue(CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 256, true, NativeSupport.backend(), 6, h -> {
        }));
        assertTrue(CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 512, true, NativeSupport.backend(), 6, h -> {
        }));
        assertEquals(base + 1, NativeCounters.live(), "one context per connection, reused for a new threshold");
        ch.close();
        assertEquals(base, NativeCounters.live(), "freed on close");
        assertFalse(ch.finish());

        EmbeddedChannel closed = connection(true);
        closed.close();
        assertTrue(CompressionInstaller.install(closed, PacketFlow.SERVERBOUND, 256, true, NativeSupport.backend(), 6, h -> {
        }));
        assertEquals(base, NativeCounters.live(), "closed connection");
        assertFalse(closed.finish());

        EmbeddedChannel half = connection(false);
        assertThrows(NoSuchElementException.class, () -> CompressionInstaller.install(half, PacketFlow.SERVERBOUND, 256, true,
                NativeSupport.backend(), 6, h -> {
                }));
        half.close();
        assertEquals(base, NativeCounters.live(), "half-finished install");
        assertFalse(half.finish());
    }

    // ---- read timeout only raised for logins ----

    @Test
    void readTimeoutIsRaisedOnceAndForeignHandlersAreKept() {
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast("timeout", new ReadTimeoutHandler(30));
        assertTrue(ReadTimeouts.raise(ch, 120));
        ReadTimeoutHandler raised = (ReadTimeoutHandler) ch.pipeline().get("timeout");
        assertInstanceOf(ReadTimeouts.Raised.class, raised);
        assertEquals(120_000L, raised.getReaderIdleTimeInMillis());
        assertFalse(ReadTimeouts.raise(ch, 120), "already raised");
        assertSame(raised, ch.pipeline().get("timeout"));
        ch.finishAndReleaseAll();

        EmbeddedChannel other = new EmbeddedChannel();
        ReadTimeoutHandler foreign = new ReadTimeoutHandler(45) {
        };
        other.pipeline().addLast("timeout", foreign);
        assertFalse(ReadTimeouts.raise(other, 120));
        assertSame(foreign, other.pipeline().get("timeout"));
        other.finishAndReleaseAll();
    }
}
