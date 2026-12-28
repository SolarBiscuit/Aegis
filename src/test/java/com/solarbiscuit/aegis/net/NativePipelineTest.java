package com.solarbiscuit.aegis.net;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import java.util.zip.Deflater;

import org.junit.jupiter.api.Test;

import com.solarbiscuit.aegis.net.compression.AegisCompressDecoder;
import com.solarbiscuit.aegis.net.compression.AegisCompressEncoder;
import com.solarbiscuit.aegis.net.compression.SharedCompressor;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.protocol.PacketFlow;

/**
 * The same checks as PipelineTest, but with the backend the game would use: libdeflate on every supported system, unless the
 * run denies native access on purpose ({@code --illegal-native-access=deny}).
 */
class NativePipelineTest {
    private static final Random RANDOM = new Random(99);

    private static EmbeddedChannel pooled(io.netty.channel.ChannelHandler... handlers) {
        EmbeddedChannel ch = new EmbeddedChannel(handlers);
        ch.config().setAllocator(PooledByteBufAllocator.DEFAULT);
        return ch;
    }

    private static ByteBuf direct(byte[] data) {
        ByteBuf b = PooledByteBufAllocator.DEFAULT.directBuffer(data.length);
        b.writeBytes(data);
        return b;
    }

    /** The fallback works everywhere, so without this check a build without native files would pass every test. */
    @Test
    void theNativeLibraryIsReallyInUse() {
        System.out.println("NativePipelineTest: " + NativeSupport.describe());
        boolean denied = java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().contains("--illegal-native-access=deny");
        assertEquals(!denied, NativeSupport.backend().isNative(), NativeSupport.describe());
        if (denied) {
            assertTrue(NativeSupport.describe().contains("--enable-native-access"), "names the option that allows it: " + NativeSupport.describe());
        }
    }

    @Test
    void nativesCanBeTurnedOff() {
        assertFalse(NativeSupport.backend(false).isNative());
        assertEquals("java.util.zip [pipeline.natives=false]", NativeSupport.describe(false));
    }

    @Test
    void compressionRoundTripAndBombs() {
        SharedCompressor shared = new SharedCompressor(NativeSupport.backend(), 6, 2);
        EmbeddedChannel ch = pooled(new AegisCompressDecoder(shared, PacketFlow.CLIENTBOUND, 256, true), new AegisCompressEncoder(shared, 256));
        for (int i = 0; i < 300; i++) {
            int size = i % 10 == 0 ? 100_000 + RANDOM.nextInt(400_000) : 1 + RANDOM.nextInt(4000);
            byte[] data = new byte[size];
            for (int j = 0; j < size; j++) {
                data[j] = (byte) (RANDOM.nextInt(4) == 0 ? RANDOM.nextInt() : j % 11);
            }
            ch.writeOutbound(direct(data));
            ByteBuf wire = ch.readOutbound();
            ch.writeInbound(wire);
            ByteBuf back = ch.readInbound();
            assertArrayEquals(data, ByteBufUtil.getBytes(back));
            back.release();
        }
        // incompressible data larger than the initial output estimate (libdeflate has to grow the buffer)
        byte[] noise = new byte[300_000];
        RANDOM.nextBytes(noise);
        ch.writeOutbound(direct(noise));
        ch.writeInbound((ByteBuf) ch.readOutbound());
        ByteBuf back = ch.readInbound();
        assertArrayEquals(noise, ByteBufUtil.getBytes(back));
        back.release();

        assertThrows(DecoderException.class, () -> ch.writeInbound(packet(300, new byte[1 << 20])), "stream larger than claimed");
        assertThrows(DecoderException.class, () -> ch.writeInbound(packet(9000, new byte[4000])), "stream shorter than claimed");
        assertThrows(DecoderException.class, () -> ch.writeInbound(packet(64 * 1024 * 1024, new byte[300])), "impossible ratio");
        assertFalse(ch.finishAndReleaseAll());
    }

    private static ByteBuf packet(int claimed, byte[] data) {
        Deflater d = new Deflater();
        d.setInput(data);
        d.finish();
        byte[] out = new byte[data.length + 1024];
        int n = d.deflate(out);
        d.end();
        ByteBuf buf = PooledByteBufAllocator.DEFAULT.directBuffer();
        VarInts.write(buf, claimed);
        buf.writeBytes(out, 0, n);
        return buf;
    }
}
