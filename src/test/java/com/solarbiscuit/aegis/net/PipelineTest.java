package com.solarbiscuit.aegis.net;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Random;

import org.junit.jupiter.api.Test;

import com.solarbiscuit.aegis.net.compression.AegisCompressDecoder;
import com.solarbiscuit.aegis.net.compression.AegisCompressEncoder;
import com.solarbiscuit.aegis.net.compression.SharedCompressor;

import io.github.solarbiscuit.aegis.deflate.Deflate;
import io.github.solarbiscuit.aegis.deflate.DeflateBackend;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.EncoderException;
import net.minecraft.network.protocol.PacketFlow;

/** Netty-level tests of the replacement handlers. Every test checks that no buffer is left unreleased. */
class PipelineTest {
    private static final Random RANDOM = new Random(1234);

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    private static byte[] compressible(int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) ((i / 64) % 7);
        }
        return b;
    }

    private static byte[] readAll(EmbeddedChannel ch, boolean inbound) {
        ByteBuf all = Unpooled.buffer();
        Object o;
        while ((o = inbound ? ch.readInbound() : ch.readOutbound()) != null) {
            ByteBuf b = (ByteBuf) o;
            all.writeBytes(b);
            b.release();
        }
        return ByteBufUtil.getBytes(all);
    }

    @Test
    void framesRoundTripInPiecesAndSkipNullRuns() {
        EmbeddedChannel out = new EmbeddedChannel(new AegisLengthPrepender(PacketFlow.CLIENTBOUND, true));
        byte[][] packets = {randomBytes(1), randomBytes(127), randomBytes(128), randomBytes(70_000), randomBytes(5)};
        for (byte[] p : packets) {
            assertTrue(out.writeOutbound(Unpooled.wrappedBuffer(p)));
        }
        byte[] wire = readAll(out, false);
        // A run of zero bytes (null frames / "nullping") in the middle of the stream must be skipped.
        byte[] withZeros = new byte[wire.length + 300];
        int split = 1 + packets[0].length; // right after the first frame
        System.arraycopy(wire, 0, withZeros, 0, split);
        System.arraycopy(wire, split, withZeros, split + 300, wire.length - split);

        EmbeddedChannel in = new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.CLIENTBOUND));
        int pos = 0;
        while (pos < withZeros.length) {
            int n = Math.min(withZeros.length - pos, 1 + RANDOM.nextInt(4000));
            in.writeInbound(Unpooled.wrappedBuffer(withZeros, pos, n));
            pos += n;
        }
        for (byte[] p : packets) {
            ByteBuf frame = in.readInbound();
            assertArrayEquals(p, ByteBufUtil.getBytes(frame));
            frame.release();
        }
        assertNull(in.readInbound());
        assertFalse(in.finish());
    }

    /**
     * Velocity reserves three bytes for the length of every compressed packet and fills them all (encode21BitVarInt), so
     * 5 arrives as 85 80 00. Vanilla accepts that. Treating it as malformed would ban everyone behind the proxy.
     */
    @Test
    void paddedLengthsFromVelocityAreAccepted() {
        for (int size : new int[] {1, 5, 127, 128, 300, 16_383, 16_384, 70_000}) {
            byte[] body = randomBytes(size);
            ByteBuf wire = Unpooled.buffer();
            wire.writeMedium((size & 0x7F | 0x80) << 16 | ((size >>> 7) & 0x7F | 0x80) << 8 | (size >>> 14));
            wire.writeBytes(body);
            EmbeddedChannel in = new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.SERVERBOUND));
            in.writeInbound(wire);
            ByteBuf frame = in.readInbound();
            assertArrayEquals(body, ByteBufUtil.getBytes(frame), size + " bytes");
            frame.release();
            assertTrue(in.isOpen());
            assertFalse(in.finish());
        }
    }

    @Test
    void largeFrameNeedsFourByteHeaderAndIsAcceptedClientbound() {
        byte[] big = randomBytes(3 * 1024 * 1024); // > 2^21 - 1: does not fit a vanilla 3 byte length
        EmbeddedChannel out = new EmbeddedChannel(new AegisLengthPrepender(PacketFlow.CLIENTBOUND, true));
        out.writeOutbound(Unpooled.wrappedBuffer(big));
        byte[] wire = readAll(out, false);
        assertEquals(4, wire.length - big.length);

        EmbeddedChannel in = new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.CLIENTBOUND));
        in.writeInbound(Unpooled.wrappedBuffer(wire));
        ByteBuf frame = in.readInbound();
        assertArrayEquals(big, ByteBufUtil.getBytes(frame));
        frame.release();
        assertFalse(in.finish());
    }

    @Test
    void oversizedFrameIsRejectedFromTheHeaderAlone() {
        // A 5 byte header claiming ~2 GiB, with no body: rejected immediately, nothing is buffered.
        ByteBuf header = Unpooled.buffer();
        VarInts.write(header, Integer.MAX_VALUE - 1);
        EmbeddedChannel in = new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.CLIENTBOUND));
        assertThrows(CorruptedFrameException.class, () -> in.writeInbound(header));
        assertNull(in.readInbound());
        in.finishAndReleaseAll();
    }

    @Test
    void varIntLongerThanFiveBytesIsRejected() {
        EmbeddedChannel in = new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.CLIENTBOUND));
        assertThrows(CorruptedFrameException.class,
                () -> in.writeInbound(Unpooled.wrappedBuffer(new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 1})));
        in.finishAndReleaseAll();
    }

    @Test
    void hostileFramesCostNoStackWalk() {
        ByteBuf header = Unpooled.buffer();
        VarInts.write(header, Integer.MAX_VALUE - 1);
        EmbeddedChannel in = new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.CLIENTBOUND));
        CorruptedFrameException frame = assertThrows(CorruptedFrameException.class, () -> in.writeInbound(header));
        assertEquals(0, frame.getStackTrace().length, "oversized frame");
        in.finishAndReleaseAll();

        EmbeddedChannel dec = compressionChannel(256, PacketFlow.CLIENTBOUND);
        DecoderException bomb = assertThrows(DecoderException.class, () -> dec.writeInbound(compressedPacket(100 * 1024 * 1024, new byte[300])));
        assertEquals(0, bomb.getStackTrace().length, "decompression bomb");
        dec.finishAndReleaseAll();
    }

    @Test
    void prependerReleasesThePacketWhenTheHeaderCannotBeAllocated() {
        // Netty fails the write's promise but does not release the message when write() throws.
        EmbeddedChannel out = new EmbeddedChannel(new AegisLengthPrepender(PacketFlow.CLIENTBOUND, true));
        out.config().setAllocator(new io.netty.buffer.AbstractByteBufAllocator(false) {
            @Override
            protected ByteBuf newHeapBuffer(int initialCapacity, int maxCapacity) {
                return Unpooled.buffer(initialCapacity, maxCapacity);
            }

            @Override
            protected ByteBuf newDirectBuffer(int initialCapacity, int maxCapacity) {
                throw new IllegalStateException("out of direct memory (test)");
            }

            @Override
            public ByteBuf ioBuffer(int initialCapacity) {
                throw new IllegalStateException("out of direct memory (test)");
            }

            @Override
            public boolean isDirectBufferPooled() {
                return false;
            }
        });
        ByteBuf packet = Unpooled.wrappedBuffer(randomBytes(100));
        assertThrows(IllegalStateException.class, () -> out.writeOutbound(packet));
        assertEquals(0, packet.refCnt(), "the packet must not leak");
        out.finishAndReleaseAll();
    }

    @Test
    void prependerRejectsFramesAboveTheLimitWithoutLeaking() {
        EmbeddedChannel out = new EmbeddedChannel(new AegisLengthPrepender(PacketFlow.CLIENTBOUND, true));
        ByteBuf huge = Unpooled.buffer(Limits.maxOutboundFrame(PacketFlow.CLIENTBOUND) + 1);
        huge.writerIndex(huge.capacity());
        assertThrows(EncoderException.class, () -> out.writeOutbound(huge));
        assertEquals(0, huge.refCnt());
        out.finishAndReleaseAll();
    }

    private static EmbeddedChannel compressionChannel(int threshold, PacketFlow receiving) {
        SharedCompressor shared = new SharedCompressor(Deflate.javaBackend(), 6, 2);
        return new EmbeddedChannel(new AegisCompressDecoder(shared, receiving, threshold, true), new AegisCompressEncoder(shared, threshold));
    }

    @Test
    void compressionRoundTrip() {
        byte[][] packets = {randomBytes(10), compressible(300), randomBytes(5000), compressible(1_000_000), new byte[256]};
        EmbeddedChannel enc = compressionChannel(256, PacketFlow.CLIENTBOUND);
        EmbeddedChannel dec = compressionChannel(256, PacketFlow.CLIENTBOUND);
        for (byte[] p : packets) {
            enc.writeOutbound(Unpooled.wrappedBuffer(p));
            ByteBuf wire = enc.readOutbound();
            if (p.length >= 256 && p == packets[3]) {
                assertTrue(wire.readableBytes() < p.length / 10, "compressible data must compress");
            }
            dec.writeInbound(wire);
            ByteBuf back = dec.readInbound();
            assertArrayEquals(p, ByteBufUtil.getBytes(back));
            back.release();
        }
        assertFalse(enc.finish());
        assertFalse(dec.finish());
    }

    /** A mix like real traffic: small packets under the threshold, compressible NBT-like data, incompressible data. */
    private static byte[][] corpus() {
        Random r = new Random(77);
        byte[][] packets = new byte[400][];
        for (int i = 0; i < packets.length; i++) {
            int size = switch (i % 5) {
                case 0 -> 1 + r.nextInt(255);
                case 1 -> 256 + r.nextInt(2000);
                case 2 -> 2000 + r.nextInt(30_000);
                case 3 -> 256;
                default -> 100_000 + r.nextInt(200_000);
            };
            byte[] b = new byte[size];
            if (i % 2 == 0) {
                r.nextBytes(b);
            } else {
                for (int j = 0; j < size; j++) {
                    b[j] = (byte) ((j / (1 + i % 50)) % (3 + i % 11));
                }
            }
            packets[i] = b;
        }
        return packets;
    }

    @Test
    void javaCompressionMatchesVanillaBytes() {
        // Determinism: with the Java backend, the bytes on the wire are exactly vanilla's (same zlib, same level).
        EmbeddedChannel vanilla = new EmbeddedChannel(new net.minecraft.network.CompressionEncoder(256));
        EmbeddedChannel ours = new EmbeddedChannel(new AegisCompressEncoder(new SharedCompressor(Deflate.javaBackend(), 6, 1), 256));
        for (byte[] p : corpus()) {
            vanilla.writeOutbound(Unpooled.wrappedBuffer(p));
            ours.writeOutbound(Unpooled.directBuffer(p.length).writeBytes(p));
            assertArrayEquals(readAll(vanilla, false), readAll(ours, false), p.length + " byte packet");
        }
        assertFalse(vanilla.finish());
        assertFalse(ours.finish());
    }

    @Test
    void everyBackendDecodesToTheSamePackets() {
        // Native libdeflate compresses to different bytes than zlib, but every backend must decode every other's output
        // to the original packet.
        for (DeflateBackend encoder : java.util.List.of(Deflate.javaBackend(), Deflate.backend())) {
            for (DeflateBackend decoder : java.util.List.of(Deflate.javaBackend(), Deflate.backend())) {
                EmbeddedChannel enc = new EmbeddedChannel(new AegisCompressEncoder(new SharedCompressor(encoder, 6, 1), 256));
                EmbeddedChannel dec = new EmbeddedChannel(new AegisCompressDecoder(new SharedCompressor(decoder, 6, 1), PacketFlow.CLIENTBOUND, 256, true));
                for (byte[] p : corpus()) {
                    enc.writeOutbound(Unpooled.directBuffer(p.length).writeBytes(p));
                    dec.writeInbound((ByteBuf) enc.readOutbound());
                    assertArrayEquals(p, readAll(dec, true));
                }
                assertFalse(enc.finish());
                assertFalse(dec.finish());
            }
        }
    }

    /** A compressed packet as vanilla would send it: VarInt claimed size + zlib stream. */
    private static ByteBuf compressedPacket(int claimed, byte[] data) {
        java.util.zip.Deflater d = new java.util.zip.Deflater();
        d.setInput(data);
        d.finish();
        byte[] out = new byte[data.length + 1024];
        int n = d.deflate(out);
        d.end();
        ByteBuf buf = Unpooled.buffer();
        VarInts.write(buf, claimed);
        buf.writeBytes(out, 0, n);
        return buf;
    }

    @Test
    void claimedSizeBeyondDeflateRatioIsRejectedBeforeAllocating() {
        EmbeddedChannel dec = compressionChannel(256, PacketFlow.CLIENTBOUND);
        // ~20 bytes of compressed data claiming 100 MiB: impossible for deflate, rejected up front.
        DecoderException e = assertThrows(DecoderException.class, () -> dec.writeInbound(compressedPacket(100 * 1024 * 1024, new byte[300])));
        assertTrue(e.getMessage().contains("cannot inflate"), e.getMessage());
        dec.finishAndReleaseAll();
    }

    @Test
    void streamLargerThanClaimedIsRejected() {
        // Decompression bomb: claims 300 bytes, inflates to 1 MiB.
        EmbeddedChannel dec = compressionChannel(256, PacketFlow.CLIENTBOUND);
        assertThrows(DecoderException.class, () -> dec.writeInbound(compressedPacket(300, new byte[1024 * 1024])));
        dec.finishAndReleaseAll();
    }

    @Test
    void streamShorterThanClaimedIsRejected() {
        EmbeddedChannel dec = compressionChannel(256, PacketFlow.CLIENTBOUND);
        assertThrows(DecoderException.class, () -> dec.writeInbound(compressedPacket(5000, compressible(4000))));
        dec.finishAndReleaseAll();
    }

    @Test
    void presetDictionaryStreamIsRejectedInsteadOfSpinning() {
        // A zlib stream that asks for a preset dictionary (FDICT): up to 0.1.1 it spun the Netty thread forever.
        java.util.zip.Deflater d = new java.util.zip.Deflater();
        d.setDictionary(compressible(64));
        d.setInput(compressible(4000));
        d.finish();
        byte[] out = new byte[8192];
        int n = d.deflate(out);
        d.end();
        ByteBuf packet = Unpooled.buffer();
        VarInts.write(packet, 4000);
        packet.writeBytes(out, 0, n);

        EmbeddedChannel dec = compressionChannel(256, PacketFlow.CLIENTBOUND);
        DecoderException e = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> assertThrows(DecoderException.class, () -> dec.writeInbound(packet)));
        assertTrue(e.getMessage().contains("preset dictionary"), e.getMessage());
        dec.finishAndReleaseAll();
    }

    @Test
    void truncatedOrOverlongSizeFieldIsABadCompressionHeader() {
        // A frame holding only an unfinished VarInt used to surface as an IndexOutOfBoundsException, and a size field
        // longer than 5 bytes as "VarInt too big": both closed the connection without counting as an offence.
        byte[][] frames = {{(byte) 0x80}, {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}};
        for (byte[] frame : frames) {
            EmbeddedChannel dec = compressionChannel(256, PacketFlow.CLIENTBOUND);
            DecoderException e = assertThrows(DecoderException.class, () -> dec.writeInbound(Unpooled.wrappedBuffer(frame)));
            assertTrue(e.getMessage() != null && e.getMessage().contains("bad size field"), String.valueOf(e));
            dec.finishAndReleaseAll();
        }
    }

    @Test
    void claimedSizeAboveTheLimitIsRejected() {
        EmbeddedChannel dec = compressionChannel(256, PacketFlow.CLIENTBOUND);
        DecoderException e = assertThrows(DecoderException.class,
                () -> dec.writeInbound(compressedPacket(Limits.clientbound() + 1, new byte[300])));
        assertTrue(e.getMessage().contains("larger than the maximum"), e.getMessage());
        dec.finishAndReleaseAll();
    }

    @Test
    void sharedCompressorIsFreedOnlyAfterBothHandlers() {
        SharedCompressor shared = new SharedCompressor(Deflate.javaBackend(), 6, 2);
        AegisCompressDecoder decoder = new AegisCompressDecoder(shared, PacketFlow.CLIENTBOUND, 256, true);
        AegisCompressEncoder encoder = new AegisCompressEncoder(shared, 256);
        EmbeddedChannel ch = new EmbeddedChannel(decoder, encoder);
        ch.pipeline().remove(encoder);
        // The decoder still works after the encoder was removed (Krypton freed the shared native contexts here).
        ch.writeInbound(compressedPacket(4000, compressible(4000)));
        ByteBuf back = ch.readInbound();
        assertEquals(4000, back.readableBytes());
        back.release();
        assertFalse(ch.finish());
    }

    /** Compressing reads the packet by address, which works on released memory too: nobody would notice the garbage. */
    @Test
    void aReleasedPacketIsRefusedInsteadOfSendingGarbage() {
        for (DeflateBackend backend : java.util.List.of(Deflate.javaBackend(), Deflate.backend())) {
            for (int size : new int[] {100, 5000}) {
                EmbeddedChannel ch = new EmbeddedChannel(new AegisCompressEncoder(new SharedCompressor(backend, 6, 1), 256));
                ch.config().setAllocator(io.netty.buffer.PooledByteBufAllocator.DEFAULT);
                ByteBuf packet = io.netty.buffer.PooledByteBufAllocator.DEFAULT.directBuffer(size).writeBytes(randomBytes(size));
                packet.release();
                assertThrows(io.netty.util.IllegalReferenceCountException.class, () -> ch.writeOutbound(packet), size + " bytes, " + backend.name());
                assertNull(ch.readOutbound());
                assertFalse(ch.finish());
            }
        }
    }

    /** Composite, read-only and heap buffers, and one that starts in the middle, all give the packet's bytes and stay as they are. */
    @Test
    void everyKindOfBufferIsCompressedAndDecompressed() {
        byte[] p = compressible(6000);
        for (DeflateBackend backend : java.util.List.of(Deflate.javaBackend(), Deflate.backend())) {
            java.util.function.UnaryOperator<ByteBuf> parts = b -> {
                int half = b.readableBytes() / 2;
                return Unpooled.wrappedBuffer(b.readRetainedSlice(half), b); // two parts
            };
            java.util.List<java.util.function.UnaryOperator<ByteBuf>> kinds = java.util.List.of(b -> b, ByteBuf::asReadOnly, parts,
                    b -> copy(b, Unpooled.buffer()), b -> copy(b, Unpooled.directBuffer().writeZero(7)).skipBytes(7));
            for (int kind = 0; kind < kinds.size(); kind++) {
                String what = "kind " + kind + ", " + backend.name();
                EmbeddedChannel enc = new EmbeddedChannel(new AegisCompressEncoder(new SharedCompressor(backend, 6, 1), 256));
                EmbeddedChannel dec = new EmbeddedChannel(new AegisCompressDecoder(new SharedCompressor(backend, 6, 1), PacketFlow.CLIENTBOUND, 256, true));
                ByteBuf packet = Unpooled.directBuffer(p.length).writeBytes(p);
                enc.writeOutbound(kinds.get(kind).apply(packet));
                assertEquals(0, packet.refCnt(), "the packet must not leak: " + what);
                ByteBuf wire = enc.readOutbound();
                dec.writeInbound(kinds.get(kind).apply(wire));
                assertArrayEquals(p, readAll(dec, true), what);
                assertEquals(0, wire.refCnt(), "the compressed packet must not leak: " + what);
                assertFalse(enc.finish());
                assertFalse(dec.finish());
            }
        }
    }

    private static ByteBuf copy(ByteBuf from, ByteBuf to) {
        to.writeBytes(from);
        from.release();
        return to;
    }

    private static EmbeddedChannel from(String address, io.netty.channel.ChannelHandler... handlers) {
        java.net.SocketAddress remote = new java.net.InetSocketAddress(address, 50_000);
        return new EmbeddedChannel(handlers) {
            @Override
            protected java.net.SocketAddress remoteAddress0() {
                return remote;
            }

            @Override
            public java.net.SocketAddress remoteAddress() {
                return remote;
            }
        };
    }

    private static boolean banned(String address) {
        EmbeddedChannel next = from(address);
        com.solarbiscuit.aegis.net.security.Security.onConnect(next);
        boolean refused = !next.isOpen();
        next.finishAndReleaseAll();
        return refused;
    }

    /** Up to 0.8.4 every error while decompressing was the client's offence, and banned it: also no memory left, or a mistake of ours. */
    @Test
    void onlyDamagedDataIsAnOffence() {
        SharedCompressor closed = new SharedCompressor(Deflate.backend(), 6, 1);
        closed.release();
        EmbeddedChannel ours = from("203.0.113.7", new AegisCompressDecoder(closed, PacketFlow.SERVERBOUND, 256, true));
        assertThrows(DecoderException.class, () -> ours.writeInbound(compressedPacket(4000, compressible(4000))));
        assertFalse(banned("203.0.113.7"), "our mistake");
        ours.finishAndReleaseAll();

        for (DeflateBackend backend : java.util.List.of(Deflate.javaBackend(), Deflate.backend())) {
            String address = backend == Deflate.javaBackend() ? "203.0.113.8" : "203.0.113.9";
            EmbeddedChannel theirs = from(address, new AegisCompressDecoder(new SharedCompressor(backend, 6, 1), PacketFlow.SERVERBOUND, 256, true));
            assertThrows(DecoderException.class, () -> theirs.writeInbound(compressedPacket(4001, compressible(4000))));
            assertTrue(banned(address), "damaged data, " + backend.name());
            theirs.finishAndReleaseAll();
        }
    }
}
