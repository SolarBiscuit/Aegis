package com.solarbiscuit.aegis.net;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Random;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.solarbiscuit.aegis.net.compression.AegisCompressEncoder;
import com.solarbiscuit.aegis.net.compression.SharedCompressor;
import com.velocitypowered.natives.compression.JavaVelocityCompressor;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ResourceLeakDetector;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Headers written in place (0.7.1). Runs with the leak detector off: at paranoid level every buffer is a wrapper, which
 * takes the fallback path, so the other pipeline tests cover that one.
 */
class HeadroomTest {
    private static ResourceLeakDetector.Level level;

    @BeforeAll
    static void plainBuffers() {
        level = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.DISABLED);
    }

    @AfterAll
    static void restore() {
        ResourceLeakDetector.setLevel(level);
    }

    /** What PacketEncoder produces: with the mixin (headroom) or without. */
    private static ByteBuf packet(byte[] data, boolean headroom) {
        ByteBuf buf = PooledByteBufAllocator.DEFAULT.ioBuffer();
        if (headroom) {
            Headroom.reserve(buf);
        }
        return buf.writeBytes(data);
    }

    private static byte[] bytes(int n) {
        byte[] b = new byte[n];
        new Random(n).nextBytes(b);
        return b;
    }

    private static EmbeddedChannel aegis(int threshold) {
        return new EmbeddedChannel(new AegisLengthPrepender(PacketFlow.CLIENTBOUND, true),
                new AegisCompressEncoder(new SharedCompressor(JavaVelocityCompressor.FACTORY.create(6), 1), threshold));
    }

    private static byte[] wire(EmbeddedChannel ch) {
        ByteBuf all = Unpooled.buffer();
        ByteBuf b;
        while ((b = ch.readOutbound()) != null) {
            all.writeBytes(b);
            assertTrue(b.release(), "the last reference");
        }
        return ByteBufUtil.getBytes(all);
    }

    @Test
    void bytesOnTheWireAreVanillasWithAndWithoutHeadroom() {
        EmbeddedChannel vanilla = new EmbeddedChannel(new Varint21LengthFieldPrepender(), new CompressionEncoder(256));
        EmbeddedChannel aegis = aegis(256);
        // Around every place where a header grows by a byte, and around the threshold.
        for (int n : new int[] {0, 1, 126, 127, 128, 254, 255, 256, 257, 5000, 16382, 16383, 16384, 70_000, 2_000_000}) {
            vanilla.writeOutbound(Unpooled.wrappedBuffer(bytes(n)));
            byte[] expected = wire(vanilla);
            for (boolean headroom : new boolean[] {true, false}) {
                aegis.writeOutbound(packet(bytes(n), headroom));
                assertArrayEquals(expected, wire(aegis), n + " bytes, headroom " + headroom);
            }
        }
        assertFalse(vanilla.finish());
        assertFalse(aegis.finish());
    }

    @Test
    void smallPacketsAreFramedInTheirOwnBuffer() {
        EmbeddedChannel ch = aegis(256);
        for (int n : new int[] {1, 127, 255}) {
            ByteBuf packet = packet(bytes(n), true);
            ch.writeOutbound(packet);
            ByteBuf out = ch.readOutbound();
            assertSame(packet, out, "not copied");
            assertFalse(ch.outboundMessages().size() > 0, "one buffer, one write");
            out.release();
        }
        ch.writeOutbound(packet(bytes(5000), true)); // compressed: a new buffer, which has headroom of its own
        ((ByteBuf) ch.readOutbound()).release();
        assertEquals(0, ch.outboundMessages().size(), "one buffer, one write");
        assertFalse(ch.finish());
    }

    @Test
    void sharedMemoryIsNeverWrittenTo() {
        // A mod that encodes a packet once and sends it to many players as duplicates or slices.
        byte[] data = bytes(100);
        ByteBuf shared = PooledByteBufAllocator.DEFAULT.ioBuffer();
        shared.writeBytes(data);
        byte[] before = ByteBufUtil.getBytes(shared);
        EmbeddedChannel ch = aegis(256);
        ByteBuf duplicate = shared.retainedDuplicate();
        duplicate.skipBytes(10);
        assertEquals(1, duplicate.refCnt(), "a count of 1 although the memory is shared: why refCnt() alone is not enough");
        ByteBuf slice = shared.retainedSlice(10, 90);
        ByteBuf sliceTail = slice.retainedSlice();
        sliceTail.skipBytes(20);
        ByteBuf retained = shared.retain();
        retained.skipBytes(10);
        ByteBuf composite = Unpooled.compositeBuffer().addComponent(true, shared.retainedDuplicate());
        composite.skipBytes(10);
        for (ByteBuf buf : new ByteBuf[] {duplicate, slice, sliceTail, composite, retained}) {
            assertFalse(Headroom.usable(buf, 1), buf.toString());
            byte[] body = ByteBufUtil.getBytes(buf);
            ch.writeOutbound(buf);
            byte[] wire = wire2(ch);
            assertEquals(body.length + 2, wire.length, "length, 0, packet");
            assertEquals(body.length + 1, wire[0]);
            assertEquals(0, wire[1]);
            assertArrayEquals(body, java.util.Arrays.copyOfRange(wire, 2, wire.length));
        }
        shared.readerIndex(0);
        assertArrayEquals(before, ByteBufUtil.getBytes(shared), "the shared buffer is untouched");
        assertTrue(shared.release());
        assertFalse(Headroom.usable(Unpooled.wrappedBuffer(data).asReadOnly().skipBytes(5), 1), "read-only");
        assertFalse(ch.finish());
    }

    /** A14: a mod sends a buffer around its own array or ByteBuffer and has moved the reader index forward. */
    @Test
    void wrappedArraysAreNeverWrittenTo() {
        byte[] array = bytes(100);
        java.nio.ByteBuffer direct = java.nio.ByteBuffer.allocateDirect(100).put(0, array);
        EmbeddedChannel ch = aegis(256);
        for (ByteBuf buf : new ByteBuf[] {Unpooled.wrappedBuffer(array), Unpooled.wrappedBuffer(direct)}) {
            buf.skipBytes(10);
            assertFalse(Headroom.usable(buf, 1), buf.toString());
            ch.writeOutbound(buf);
            byte[] wire = wire2(ch);
            assertEquals(92, wire.length, "length, 0, packet");
            assertArrayEquals(java.util.Arrays.copyOfRange(bytes(100), 10, 100), java.util.Arrays.copyOfRange(wire, 2, 92));
        }
        assertArrayEquals(bytes(100), array, "the mod's array is untouched");
        assertEquals(java.nio.ByteBuffer.wrap(array), direct, "and its ByteBuffer");
        assertFalse(ch.finish());
    }

    /** Like {@link #wire}, for buffers that others still hold. */
    private static byte[] wire2(EmbeddedChannel ch) {
        ByteBuf all = Unpooled.buffer();
        ByteBuf b;
        while ((b = ch.readOutbound()) != null) {
            all.writeBytes(b);
            b.release();
        }
        return ByteBufUtil.getBytes(all);
    }

    @Test
    void incompressibleDataFitsTheFirstBuffer() {
        // The old size (n + n/4096 + 32) was too small from about 37 KB of random data on: libdeflate then failed and
        // compressed the whole packet again into a buffer of twice the size.
        for (boolean nativeBackend : new boolean[] {false, true}) {
            EmbeddedChannel ch = new EmbeddedChannel(new AegisCompressEncoder(new SharedCompressor(
                    nativeBackend ? NativeSupport.newCompressor() : JavaVelocityCompressor.FACTORY.create(6), 1), 0));
            for (int n : new int[] {1, 100, 4999, 5000, 5001, 65_536, 1 << 20, 5_000_000}) {
                ByteBuf in = PooledByteBufAllocator.DEFAULT.directBuffer(n).writeBytes(bytes(n));
                ch.writeOutbound(in);
                ByteBuf out = ch.readOutbound();
                long bound = n + 5L * Math.max((n + 4999L) / 5000, 1) + 6;
                assertTrue(out.readableBytes() - VarInts.size(n) <= bound, n + ": " + out.readableBytes());
                assertTrue(out.capacity() < bound + 32, n + " bytes: grew to " + out.capacity());
                out.release();
            }
            assertFalse(ch.finish());
        }
    }

    /**
     * What waits for a slow client is limited by what is in the buffers (SlowReaderGuard), so they must not hold much more
     * than that. Up to 0.8.3 a compressed packet kept its worst-case size until it was sent.
     */
    @Test
    void aPacketThatWaitsKeepsLittleUnusedMemory() {
        for (boolean nativeBackend : new boolean[] {false, true}) {
            UnpooledByteBufAllocator alloc = new UnpooledByteBufAllocator(true, true); // knows to the byte what is held
            EmbeddedChannel ch = new EmbeddedChannel();
            ch.config().setAllocator(alloc);
            ch.pipeline().addLast(new AegisLengthPrepender(PacketFlow.CLIENTBOUND, true), new AegisCompressEncoder(new SharedCompressor(
                    nativeBackend ? NativeSupport.newCompressor() : JavaVelocityCompressor.FACTORY.create(6), 1), 256));
            for (int length : new int[] {1000, 1100, 2000, 20_000, 1_000_000}) {
                byte[] half = bytes(length);
                Arrays.fill(half, length / 2, length, (byte) 0);
                for (byte[] data : new byte[][] {new byte[length], half, bytes(length)}) {
                    ch.writeOutbound(alloc.directBuffer(length).writeBytes(data));
                    ByteBuf out = ch.readOutbound();
                    long held = alloc.metric().usedDirectMemory() + alloc.metric().usedHeapMemory();
                    int used = out.writerIndex();
                    String what = (nativeBackend ? "native, " : "Java, ") + length + " bytes: " + used + " used, " + held + " held";
                    assertTrue(held < used + 1024 || held < 2L * used, what);
                    if (length == 1000 || 2 * used > length + 100) {
                        assertTrue(held > length, "not worth a copy: " + what);
                    }
                    assertNull(ch.readOutbound(), "the frame length still fits in front");
                    out.release();
                }
            }
            assertFalse(ch.finish());
            assertEquals(0, alloc.metric().usedDirectMemory() + alloc.metric().usedHeapMemory());
        }
    }
}
