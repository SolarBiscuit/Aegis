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
import java.util.function.Supplier;
import java.util.zip.DataFormatException;

import org.junit.jupiter.api.Test;

import com.solarbiscuit.aegis.net.cipher.AegisCipherDecoder;
import com.solarbiscuit.aegis.net.cipher.AegisCipherEncoder;
import com.solarbiscuit.aegis.net.cipher.CipherInstaller;
import com.solarbiscuit.aegis.net.compression.AegisCompressDecoder;
import com.solarbiscuit.aegis.net.compression.AegisCompressEncoder;
import com.solarbiscuit.aegis.net.compression.CompressionInstaller;
import com.solarbiscuit.aegis.net.flush.FlushControl;
import com.velocitypowered.natives.compression.JavaVelocityCompressor;
import com.velocitypowered.natives.compression.VelocityCompressor;
import com.velocitypowered.natives.encryption.VelocityCipher;
import com.velocitypowered.natives.util.BufferPreference;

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

    /** Java compressor that counts how often it is created and closed. */
    private static final class Counting implements Supplier<VelocityCompressor> {
        final AtomicInteger created = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();

        @Override
        public VelocityCompressor get() {
            this.created.incrementAndGet();
            VelocityCompressor delegate = JavaVelocityCompressor.FACTORY.create(6);
            return new VelocityCompressor() {
                @Override
                public void inflate(ByteBuf source, ByteBuf destination, int uncompressedSize) throws DataFormatException {
                    delegate.inflate(source, destination, uncompressedSize);
                }

                @Override
                public void deflate(ByteBuf source, ByteBuf destination) throws DataFormatException {
                    delegate.deflate(source, destination);
                }

                @Override
                public BufferPreference preferredBufferType() {
                    return delegate.preferredBufferType();
                }

                @Override
                public void close() {
                    Counting.this.closed.incrementAndGet();
                    delegate.close();
                }
            };
        }
    }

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
        Counting compressors = new Counting();
        EmbeddedChannel ch = connection(true);
        assertTrue(CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 256, true, compressors, h -> {
        }));
        assertInstanceOf(AegisCompressDecoder.class, ch.pipeline().get("decompress"));
        assertInstanceOf(AegisCompressEncoder.class, ch.pipeline().get("compress"));
        // A new threshold reuses the handlers.
        assertTrue(CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 512, true, compressors, h -> {
        }));
        assertEquals(1, compressors.created.get());
        ch.close();
        assertEquals(1, compressors.closed.get());
        assertFalse(ch.finish());
    }

    @Test
    void closedConnectionGetsNoCompressor() {
        Counting compressors = new Counting();
        EmbeddedChannel ch = connection(true);
        ch.close(); // the pipeline is torn down: a handler added now would never be removed
        assertTrue(CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 256, true, compressors, h -> {
        }));
        assertEquals(compressors.created.get(), compressors.closed.get());
        assertFalse(ch.finish());
    }

    @Test
    void failedInstallReleasesTheUnattachedHalf() {
        Counting compressors = new Counting();
        EmbeddedChannel ch = connection(false); // no "encoder": adding "compress" before it throws
        assertThrows(NoSuchElementException.class, () -> CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 256, true, compressors, h -> {
        }));
        assertEquals(1, compressors.created.get());
        assertEquals(0, compressors.closed.get(), "the decoder that did get added still uses it");
        ch.close();
        assertEquals(1, compressors.closed.get());
        assertFalse(ch.finish());
    }

    // ---- cipher install never leaks a native cipher (0.5.4) ----

    /** A cipher that does nothing but count close() calls, standing in for velocity-native's OpenSSL cipher. */
    private static final class CountingCipher implements VelocityCipher {
        final AtomicInteger closed = new AtomicInteger();

        @Override
        public void process(ByteBuf source) {
        }

        @Override
        public BufferPreference preferredBufferType() {
            return BufferPreference.DIRECT_PREFERRED;
        }

        @Override
        public void close() {
            this.closed.incrementAndGet();
        }
    }

    private static EmbeddedChannel framed(boolean withPrepender) {
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast("splitter", new ChannelDuplexHandler());
        if (withPrepender) {
            ch.pipeline().addLast("prepender", new ChannelDuplexHandler());
        }
        return ch;
    }

    @Test
    void ciphersAreInstalledAndFreedOnClose() {
        CountingCipher dec = new CountingCipher();
        CountingCipher enc = new CountingCipher();
        EmbeddedChannel ch = framed(true);
        assertTrue(CipherInstaller.install(ch, dec, enc));
        assertInstanceOf(AegisCipherDecoder.class, ch.pipeline().get("decrypt"));
        assertInstanceOf(AegisCipherEncoder.class, ch.pipeline().get("encrypt"));
        assertEquals(0, dec.closed.get() + enc.closed.get());
        ch.close();
        assertEquals(1, dec.closed.get());
        assertEquals(1, enc.closed.get());
        assertFalse(ch.finish());
    }

    @Test
    void failedCipherInstallClosesBothAndLeavesNoHalfPipeline() {
        CountingCipher dec = new CountingCipher();
        CountingCipher enc = new CountingCipher();
        EmbeddedChannel ch = framed(false); // no "prepender": adding "encrypt" throws after "decrypt" was added
        assertFalse(CipherInstaller.install(ch, dec, enc));
        assertNull(ch.pipeline().get("decrypt"), "never decrypt without encrypt");
        assertNull(ch.pipeline().get("encrypt"));
        assertEquals(1, dec.closed.get());
        assertEquals(1, enc.closed.get());
        ch.close();
        assertEquals(1, dec.closed.get(), "closed exactly once");
        assertFalse(ch.finish());
    }

    @Test
    void closedConnectionGetsNoCipher() {
        CountingCipher dec = new CountingCipher();
        CountingCipher enc = new CountingCipher();
        EmbeddedChannel ch = framed(true);
        ch.close();
        assertFalse(CipherInstaller.install(ch, dec, enc));
        assertEquals(1, dec.closed.get());
        assertEquals(1, enc.closed.get());
        assertFalse(ch.finish());
    }

    // ---- every native context is freed (0.6.0, roadmap H4) ----

    @Test
    void nativeCompressorCountsBalanceOnEveryPath() {
        long base = NativeCounters.liveCompressors();
        EmbeddedChannel ch = connection(true);
        assertTrue(CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 256, true, NativeSupport::newCompressor, h -> {
        }));
        assertTrue(CompressionInstaller.install(ch, PacketFlow.SERVERBOUND, 512, true, NativeSupport::newCompressor, h -> {
        }));
        assertEquals(base + 1, NativeCounters.liveCompressors(), "one context per connection, reused for a new threshold");
        ch.close();
        assertEquals(base, NativeCounters.liveCompressors(), "freed on close");
        assertFalse(ch.finish());

        EmbeddedChannel closed = connection(true);
        closed.close();
        assertTrue(CompressionInstaller.install(closed, PacketFlow.SERVERBOUND, 256, true, NativeSupport::newCompressor, h -> {
        }));
        assertEquals(base, NativeCounters.liveCompressors(), "closed connection");
        assertFalse(closed.finish());

        EmbeddedChannel half = connection(false);
        assertThrows(NoSuchElementException.class, () -> CompressionInstaller.install(half, PacketFlow.SERVERBOUND, 256, true,
                NativeSupport::newCompressor, h -> {
                }));
        half.close();
        assertEquals(base, NativeCounters.liveCompressors(), "half-finished install");
        assertFalse(half.finish());

        VelocityCompressor c = NativeSupport.newCompressor();
        c.close();
        c.close();
        assertEquals(base, NativeCounters.liveCompressors(), "a second close neither double-frees nor double-counts");
    }

    @Test
    void nativeCipherCountsBalanceOnEveryPath() throws Exception {
        javax.crypto.SecretKey key = new javax.crypto.spec.SecretKeySpec(new byte[16], "AES");
        long base = NativeCounters.liveCiphers();
        EmbeddedChannel ch = framed(true);
        assertTrue(CipherInstaller.install(ch, NativeSupport.newCipher(false, key), NativeSupport.newCipher(true, key)));
        assertEquals(base + 2, NativeCounters.liveCiphers());
        ch.close();
        assertEquals(base, NativeCounters.liveCiphers(), "freed on close");
        assertFalse(ch.finish());

        EmbeddedChannel half = framed(false);
        assertFalse(CipherInstaller.install(half, NativeSupport.newCipher(false, key), NativeSupport.newCipher(true, key)));
        half.close();
        assertEquals(base, NativeCounters.liveCiphers(), "failed install");
        assertFalse(half.finish());

        EmbeddedChannel closed = framed(true);
        closed.close();
        assertFalse(CipherInstaller.install(closed, NativeSupport.newCipher(false, key), NativeSupport.newCipher(true, key)));
        assertEquals(base, NativeCounters.liveCiphers(), "closed connection");
        assertFalse(closed.finish());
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

    // ---- per-tick flush of writes nobody flushed ----

    @Test
    void tickFlushesWritesThatWereNeverFlushed() {
        FlushControl.Handler handler = new FlushControl.Handler();
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addFirst(FlushControl.HANDLER_NAME, handler);

        FlushControl.onConnectionTick(ch);
        assertNull(ch.readOutbound(), "nothing written, nothing to flush");

        ch.write(Unpooled.wrappedBuffer(new byte[100])); // a mod writing without flushing
        assertNull(ch.readOutbound());
        assertTrue(handler.hasUnflushedWrites());
        FlushControl.onConnectionTick(ch);
        ByteBuf out = ch.readOutbound();
        assertEquals(100, out.readableBytes());
        out.release();
        assertFalse(handler.hasUnflushedWrites());

        ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[10]));
        assertFalse(handler.hasUnflushedWrites(), "vanilla's writeAndFlush leaves nothing for the tick");
        ((ByteBuf) ch.readOutbound()).release();
        assertFalse(ch.finish());
    }
}
