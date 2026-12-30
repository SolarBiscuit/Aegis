package com.solarbiscuit.aegis.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;

import com.solarbiscuit.aegis.net.compression.CompressionInstaller;

import io.github.solarbiscuit.aegis.deflate.Deflate;
import io.github.solarbiscuit.aegis.deflate.NativeCounters;
import io.github.solarbiscuit.aegis.netty.compression.CompressionDecoder;
import io.github.solarbiscuit.aegis.netty.compression.CompressionEncoder;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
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

    // ---- compression handlers (setupCompression) ----

    private static EmbeddedChannel connection(boolean withEncoder) {
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast("decoder", new ChannelDuplexHandler());
        if (withEncoder) {
            ch.pipeline().addLast("encoder", new ChannelDuplexHandler());
        }
        return ch;
    }

    private static boolean install(EmbeddedChannel ch, int threshold, boolean nativeCode, List<Object> ended) {
        return CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, threshold, true, nativeCode, 6, ended::add);
    }

    private static byte[] sent(EmbeddedChannel ch, byte[] packet) {
        ch.writeOutbound(Unpooled.copiedBuffer(packet));
        ByteBuf out = ch.readOutbound();
        byte[] bytes = ByteBufUtil.getBytes(out);
        out.release();
        return bytes;
    }

    @Test
    void compressionIsInstalledChangedAndTakenAway() {
        long before = NativeCounters.live();
        List<Object> ended = new ArrayList<>();
        EmbeddedChannel ch = connection(true);
        assertTrue(install(ch, 256, true, ended));
        assertInstanceOf(CompressionDecoder.class, ch.pipeline().get("decompress"));
        CompressionEncoder encoder = assertInstanceOf(CompressionEncoder.class, ch.pipeline().get("compress"));
        assertEquals(List.of("decompress", "decoder", "compress", "encoder"), ch.pipeline().names().subList(0, 4));
        assertEquals(before, NativeCounters.live(), "nothing is taken before a packet needs it");
        assertNotEquals(0, sent(ch, new byte[300])[0]);
        assertEquals(before + 1, NativeCounters.live());

        assertTrue(install(ch, 512, true, ended));
        assertSame(encoder, ch.pipeline().get("compress"), "a new threshold keeps the handlers");
        assertEquals(0, sent(ch, new byte[300])[0], "below the new threshold");

        assertTrue(install(ch, -1, true, ended));
        assertNull(ch.pipeline().get("compress"));
        assertNull(ch.pipeline().get("decompress"));
        assertEquals(before, NativeCounters.live(), "given back");
        assertEquals(List.of(), ended);
        assertFalse(ch.finish());
    }

    @Test
    void vanillasHandlersAreReplacedAndOtherModsAreNot() {
        List<Object> ended = new ArrayList<>();
        EmbeddedChannel ch = connection(true);
        var decoder = new net.minecraft.network.CompressionDecoder(256, true);
        var encoder = new net.minecraft.network.CompressionEncoder(256);
        ch.pipeline().addBefore("decoder", "decompress", decoder).addBefore("encoder", "compress", encoder);
        assertTrue(install(ch, 256, true, ended));
        assertEquals(List.of(decoder, encoder), ended, "their zlib memory is freed");
        assertInstanceOf(CompressionEncoder.class, ch.pipeline().get("compress"));
        assertFalse(ch.finish());

        for (String name : new String[] {"compress", "decompress"}) {
            EmbeddedChannel other = connection(true);
            ChannelDuplexHandler foreign = new ChannelDuplexHandler();
            other.pipeline().addBefore("decoder", name, foreign);
            assertFalse(install(other, 256, true, ended), "vanilla's code has to run");
            assertSame(foreign, other.pipeline().get(name));
            assertFalse(other.finish());
        }
        assertEquals(2, ended.size());
    }

    /** pipeline.natives=false: the bytes are vanilla's, which libdeflate's are not. */
    @Test
    void withoutNativeCodeItIsJava() {
        byte[] packet = new byte[5000];
        for (int i = 0; i < packet.length; i++) {
            packet[i] = (byte) (i * i % 61);
        }
        EmbeddedChannel vanilla = new EmbeddedChannel(new net.minecraft.network.CompressionEncoder(256));
        byte[] expected = sent(vanilla, packet);
        vanilla.finish();
        for (boolean nativeCode : new boolean[] {false, true}) {
            EmbeddedChannel ch = connection(true);
            assertTrue(install(ch, 256, nativeCode, new ArrayList<>()));
            assertEquals(!nativeCode || !Deflate.backend().isNative(), Arrays.equals(expected, sent(ch, packet)), "native code: " + nativeCode);
            assertFalse(ch.finish());
        }
    }

    @Test
    void closedConnectionGetsNoHandlers() {
        long before = NativeCounters.live();
        EmbeddedChannel ch = connection(true);
        ch.close(); // the pipeline is torn down: a handler added now would never be removed
        assertTrue(install(ch, 256, true, new ArrayList<>()));
        assertNull(ch.pipeline().get("compress"));
        assertEquals(before, NativeCounters.live());
        assertFalse(ch.finish());

        EmbeddedChannel half = connection(false); // no "encoder": adding "compress" before it throws
        assertThrows(NoSuchElementException.class, () -> install(half, 256, true, new ArrayList<>()));
        half.close();
        assertEquals(before, NativeCounters.live());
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
