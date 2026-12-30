package com.solarbiscuit.aegis.net;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.solarbiscuit.aegis.config.AegisConfig;

import io.github.solarbiscuit.aegis.deflate.Deflate;
import io.github.solarbiscuit.aegis.netty.codec.Headroom;
import io.github.solarbiscuit.aegis.netty.codec.RejectedDataException;
import io.github.solarbiscuit.aegis.netty.codec.VarInts;
import io.github.solarbiscuit.aegis.netty.guard.Offence;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.EncoderException;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Aegis's part of the pipeline: vanilla's bytes, Aegis's limits by direction and state, and the switch for native code. How the handlers behave
 * otherwise is tested in aegis-netty.
 */
class PipelineTest {
    private static final int MIB = 1 << 20;
    private static final Random RANDOM = new Random(1234);

    @BeforeAll
    static void config() {
        AegisConfig.load();
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    /** Around every place where a header grows by a byte, around the threshold, and data that does and does not compress. */
    private static byte[][] packets() {
        int[] sizes = {0, 1, 126, 127, 128, 254, 255, 256, 257, 300, 5000, 16382, 16383, 16384, 70_000, 2_000_000};
        byte[][] all = new byte[2 * sizes.length][];
        for (int i = 0; i < sizes.length; i++) {
            all[2 * i] = random(sizes[i]);
            all[2 * i + 1] = new byte[sizes[i]];
            for (int j = 0; j < sizes[i]; j++) {
                all[2 * i + 1][j] = (byte) (j / 7 % 13);
            }
        }
        return all;
    }

    private static byte[] all(EmbeddedChannel ch, boolean inbound) {
        ByteBuf all = Unpooled.buffer();
        ByteBuf b;
        while ((b = inbound ? ch.readInbound() : ch.readOutbound()) != null) {
            all.writeBytes(b);
            assertTrue(b.release() || inbound, "the last reference"); // a received packet can be part of a buffer that others still need
        }
        return ByteBufUtil.getBytes(all);
    }

    /** What PacketEncoder produces: with the mixin (headroom) or without. */
    private static ByteBuf packet(byte[] data, boolean headroom) {
        ByteBuf buf = PooledByteBufAllocator.DEFAULT.ioBuffer();
        return (headroom ? Headroom.reserve(buf) : buf).writeBytes(data);
    }

    /** With java.util.zip the bytes on the wire are exactly vanilla's, whichever way the length gets in front. */
    @Test
    void bytesOnTheWireAreVanillas() {
        EmbeddedChannel vanilla = new EmbeddedChannel(new Varint21LengthFieldPrepender(), new CompressionEncoder(256));
        for (boolean zeroCopy : new boolean[] {true, false}) {
            EmbeddedChannel aegis = new EmbeddedChannel(new AegisLengthPrepender(PacketFlow.CLIENTBOUND, zeroCopy), Handlers.encoder(false, 6, 256));
            for (byte[] p : packets()) {
                vanilla.writeOutbound(Unpooled.wrappedBuffer(p));
                byte[] expected = all(vanilla, false);
                for (boolean headroom : new boolean[] {true, false}) {
                    aegis.writeOutbound(packet(p, headroom));
                    assertArrayEquals(expected, all(aegis, false), p.length + " bytes, headroom " + headroom + ", zero copy " + zeroCopy);
                }
            }
            assertFalse(aegis.finish());
        }
        assertFalse(vanilla.finish());
    }

    /** libdeflate makes other bytes than zlib, but each has to read what the other wrote, and vanilla has to read both. */
    @Test
    void everybodyReadsWhatEverybodyWrites() {
        for (boolean sender : new boolean[] {false, true}) {
            EmbeddedChannel out = new EmbeddedChannel(new AegisLengthPrepender(PacketFlow.CLIENTBOUND, true), Handlers.encoder(sender, 6, 256));
            EmbeddedChannel vanilla = new EmbeddedChannel(new net.minecraft.network.Varint21FrameDecoder(), new net.minecraft.network.CompressionDecoder(256, true));
            EmbeddedChannel java = new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.CLIENTBOUND), Handlers.decoder(false, PacketFlow.CLIENTBOUND, 256, true));
            EmbeddedChannel best = new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.CLIENTBOUND), Handlers.decoder(true, PacketFlow.CLIENTBOUND, 256, true));
            for (byte[] p : packets()) {
                out.writeOutbound(packet(p, true));
                byte[] wire = all(out, false);
                for (EmbeddedChannel in : new EmbeddedChannel[] {vanilla, java, best}) {
                    in.writeInbound(Unpooled.copiedBuffer(wire));
                    assertArrayEquals(p, all(in, true), p.length + " bytes");
                }
            }
            for (EmbeddedChannel ch : new EmbeddedChannel[] {out, vanilla, java, best}) {
                assertFalse(ch.finish());
            }
        }
    }

    /** The fallback works everywhere, so without this check a build without native files would pass every test. */
    @Test
    void theNativeLibraryIsReallyInUse() {
        System.out.println("PipelineTest: " + NativeSupport.describe());
        boolean denied = java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().contains("--illegal-native-access=deny");
        assertEquals(!denied, Deflate.backend().isNative(), NativeSupport.describe());
        if (denied) {
            assertTrue(NativeSupport.describe().contains("--enable-native-access"), "names the option that allows it: " + NativeSupport.describe());
        }
        assertEquals("java.util.zip [pipeline.natives=false]", NativeSupport.describe(false));
    }

    private static EmbeddedChannel receiver(PacketFlow receiving, ConnectionProtocol state) {
        EmbeddedChannel ch = new EmbeddedChannel(new AegisFrameDecoder(receiving), Handlers.decoder(true, receiving, 256, true));
        ch.attr(Connection.ATTRIBUTE_PROTOCOL).set(state);
        return ch;
    }

    private static void accepts(PacketFlow receiving, ConnectionProtocol state, int frame, int packet) {
        for (int over = 0; over < 2; over++) {
            // Only the header: a frame above the limit must be refused from it alone.
            EmbeddedChannel ch = receiver(receiving, state);
            ByteBuf header = Unpooled.buffer();
            VarInts.write(header, frame + over);
            refuses(over == 1, ch, header, Offence.OVERSIZED_FRAME, receiving, state, "Bad frame: " + (frame + over) + " bytes, limit " + frame);

            byte[] stream = new byte[Deflate.zlibBound(packet + 1)];
            try (var context = Deflate.createContext(1)) {
                int n = context.zlibCompress(new byte[packet + over], 0, packet + over, stream, 0, stream.length);
                ByteBuf body = Unpooled.buffer();
                VarInts.write(body, packet + over);
                body.writeBytes(stream, 0, n);
                ByteBuf wire = Unpooled.buffer();
                VarInts.write(wire, body.readableBytes());
                refuses(over == 1, receiver(receiving, state), wire.writeBytes(body), Offence.COMPRESSION_BOMB, receiving, state,
                        "Bad compressed packet: a size of " + (packet + over) + " bytes, limit " + packet);
            }
        }
    }

    private static void refuses(boolean refuses, EmbeddedChannel ch, ByteBuf wire, Offence offence, PacketFlow receiving, ConnectionProtocol state, String message) {
        if (refuses) {
            RejectedDataException e = assertThrows(RejectedDataException.class, () -> ch.writeInbound(wire));
            assertEquals(offence, e.offence());
            String setting = receiving == PacketFlow.CLIENTBOUND ? " (Aegis limits.clientboundMaxPacketSize)"
                    : state == ConnectionProtocol.PLAY ? " (Aegis limits.serverboundMaxPacketSize)" : "";
            assertEquals(message + setting, e.getMessage());
        } else {
            ch.writeInbound(wire);
        }
        ch.finishAndReleaseAll();
    }

    /** What a client sends is only allowed to be large once it plays; what a server sends always is. The message names the setting, if there is one. */
    @Test
    void limitsDependOnDirectionAndState() {
        for (ConnectionProtocol state : new ConnectionProtocol[] {ConnectionProtocol.HANDSHAKING, ConnectionProtocol.STATUS, ConnectionProtocol.LOGIN}) {
            accepts(PacketFlow.SERVERBOUND, state, Limits.VANILLA_MAX_FRAME, 8 * MIB);
        }
        accepts(PacketFlow.SERVERBOUND, ConnectionProtocol.PLAY, 16 * MIB, 16 * MIB);
        accepts(PacketFlow.CLIENTBOUND, ConnectionProtocol.LOGIN, 128 * MIB, 128 * MIB);
    }

    @Test
    void largeFramesHaveAFourByteLength() {
        byte[] big = random(3 * MIB); // vanilla's three bytes end at 2^21 - 1
        for (boolean zeroCopy : new boolean[] {true, false}) {
            EmbeddedChannel out = new EmbeddedChannel(new AegisLengthPrepender(PacketFlow.CLIENTBOUND, zeroCopy));
            out.writeOutbound(Unpooled.wrappedBuffer(big));
            byte[] wire = all(out, false);
            assertEquals(4, wire.length - big.length);
            EmbeddedChannel in = new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.CLIENTBOUND));
            in.writeInbound(Unpooled.wrappedBuffer(wire));
            assertArrayEquals(big, all(in, true));
            assertFalse(in.finish());
            assertFalse(out.finish());
        }
    }

    @Test
    void sendingTooMuchNamesTheSettingAndDoesNotLeak() {
        for (boolean zeroCopy : new boolean[] {true, false}) {
            for (PacketFlow sending : PacketFlow.values()) {
                int max = sending == PacketFlow.CLIENTBOUND ? 128 * MIB : 16 * MIB;
                EmbeddedChannel out = new EmbeddedChannel(new AegisLengthPrepender(sending, zeroCopy));
                ByteBuf huge = Unpooled.buffer(max + 1).writerIndex(max + 1);
                EncoderException e = assertThrows(EncoderException.class, () -> out.writeOutbound(huge));
                assertEquals("Cannot send a frame of " + (max + 1) + " bytes, the limit is " + max + " (Aegis limits."
                        + (sending == PacketFlow.CLIENTBOUND ? "client" : "server") + "boundMaxPacketSize)", e.getMessage());
                assertEquals(0, huge.refCnt());
                assertNull(out.readOutbound());
                out.finishAndReleaseAll();
            }
        }
    }
}
