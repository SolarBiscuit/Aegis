package com.solarbiscuit.aegis.net.stats;

import java.util.List;
import java.util.Random;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.solarbiscuit.aegis.net.AegisFrameDecoder;
import com.solarbiscuit.aegis.net.AegisLengthPrepender;
import com.solarbiscuit.aegis.net.Limits;

import io.github.solarbiscuit.aegis.netty.codec.Headroom;
import io.github.solarbiscuit.aegis.netty.compression.CompressionDecoder;
import io.github.solarbiscuit.aegis.netty.compression.CompressionEncoder;
import io.github.solarbiscuit.aegis.netty.flush.FlushHandler;
import io.github.solarbiscuit.aegis.netty.guard.OffenceListener;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.CipherEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketDecoder;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.resources.ResourceLocation;

/**
 * What the counters cost: real packets through the pipeline of a server connection, with {@code -Dstats=true} or false. One start measures one
 * of the two, as on a server. Mixins do not run here, so the encoder and decoder below make the calls of the stats mixins. See
 * docs/Testing/Runbooks/outbound-bench.md.
 */
public final class StatsBench {
    private static final boolean COUNT = Boolean.getBoolean("stats");
    private static final ResourceLocation CHANNEL = new ResourceLocation("some:channel");

    private StatsBench() {
    }

    private static final class Encoder extends PacketEncoder {
        ConnectionStats stats;

        Encoder() {
            super(PacketFlow.CLIENTBOUND);
        }

        @Override
        protected ByteBuf allocateBuffer(ChannelHandlerContext ctx, Packet<?> msg, boolean preferDirect) throws Exception {
            return Headroom.reserve(super.allocateBuffer(ctx, msg, preferDirect));
        }

        @Override
        protected void encode(ChannelHandlerContext ctx, Packet<?> packet, ByteBuf out) throws Exception {
            super.encode(ctx, packet, out);
            if (packet instanceof ClientboundCustomPayloadPacket) {
                ThreadStats.payload(CHANNEL); // without counters only looks whether the thread has any
            }
            if (this.stats != null) {
                this.stats.encoded(0, out.getByte(out.readerIndex()), out.readableBytes() - 1);
            }
        }
    }

    private static final class Decoder extends PacketDecoder {
        ConnectionStats stats;

        Decoder() {
            super(PacketFlow.SERVERBOUND);
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
            int size = in.readableBytes();
            int id = in.getByte(in.readerIndex());
            super.decode(ctx, in, out);
            if (this.stats != null) {
                this.stats.decoded(0, id, size);
            }
        }
    }

    private static EmbeddedChannel channel(boolean aes) throws Exception {
        AegisLengthPrepender prepender = new AegisLengthPrepender(PacketFlow.CLIENTBOUND, true);
        AegisFrameDecoder splitter = new AegisFrameDecoder(PacketFlow.SERVERBOUND);
        Encoder encoder = new Encoder();
        Decoder decoder = new Decoder();
        EmbeddedChannel ch = new EmbeddedChannel(new FlushHandler());
        if (aes) {
            Cipher c = Cipher.getInstance("AES/CFB8/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(new byte[16], "AES"), new IvParameterSpec(new byte[16]));
            ch.pipeline().addLast(new CipherEncoder(c));
        }
        ch.pipeline().addLast(splitter, new CompressionDecoder(Limits.inbound(PacketFlow.SERVERBOUND), OffenceListener.NONE, 256, true), decoder, prepender,
                new CompressionEncoder(6, 256), encoder);
        ch.config().setAllocator(PooledByteBufAllocator.DEFAULT);
        ch.attr(Connection.ATTRIBUTE_PROTOCOL).set(ConnectionProtocol.PLAY);
        if (COUNT) {
            ConnectionStats stats = new ConnectionStats();
            prepender.aegis$count(stats);
            splitter.aegis$count(stats);
            encoder.stats = stats;
            decoder.stats = stats;
        }
        return ch;
    }

    private static void send(String what, boolean aes, Packet<?>[] packets) throws Exception {
        EmbeddedChannel ch = channel(aes);
        double best = Double.MAX_VALUE;
        for (long end = System.nanoTime() + 1_500_000_000L; System.nanoTime() < end;) {
            long t0 = System.nanoTime();
            for (Packet<?> packet : packets) {
                ch.writeOutbound(packet);
                for (ByteBuf out; (out = ch.readOutbound()) != null;) {
                    out.release();
                }
            }
            best = Math.min(best, (System.nanoTime() - t0) / (double) packets.length);
        }
        ch.finishAndReleaseAll();
        System.out.printf("%-36s %8.1f ns %6d B%n", what, best, 0);
    }

    private static void receive(String what, Packet<?>[] packets) throws Exception {
        ByteBuf wire = Unpooled.directBuffer();
        for (Packet<?> packet : packets) {
            FriendlyByteBuf one = new FriendlyByteBuf(Unpooled.buffer());
            one.writeVarInt(ConnectionProtocol.PLAY.getPacketId(PacketFlow.SERVERBOUND, packet));
            packet.write(one);
            wire.writeByte(one.readableBytes() + 1).writeByte(0).writeBytes(one);
        }
        EmbeddedChannel ch = channel(false);
        double best = Double.MAX_VALUE;
        for (long end = System.nanoTime() + 1_500_000_000L; System.nanoTime() < end;) {
            long t0 = System.nanoTime();
            int count = 0;
            for (int at = 0; at < wire.readableBytes(); at += 512) { // about 20 packets at once
                int n = Math.min(512, wire.readableBytes() - at);
                ch.writeInbound(PooledByteBufAllocator.DEFAULT.directBuffer(512).writeBytes(wire, at, n));
                while (ch.readInbound() != null) {
                    count++;
                }
            }
            if (count != packets.length) {
                throw new IllegalStateException(count + " packets");
            }
            best = Math.min(best, (System.nanoTime() - t0) / (double) packets.length);
        }
        ch.finishAndReleaseAll();
        System.out.printf("%-36s %8.1f ns %6d B%n", what, best, 0);
    }

    /** Without a pipeline around them. The time for a packet of 9 bytes, sent and received. */
    private static void callsAlone() {
        ConnectionStats stats = new ConnectionStats();
        double best = Double.MAX_VALUE;
        for (int round = 0; round < 300; round++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < 100_000; i++) {
                stats.encoded(0, i & 63, 8);
                stats.framed(10);
            }
            best = Math.min(best, (System.nanoTime() - t0) / 1e5);
        }
        System.out.printf("%-36s %8.2f ns %6d B%n", "the calls alone, sent", best, 0);
        best = Double.MAX_VALUE;
        for (int round = 0; round < 300; round++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < 100_000; i++) {
                stats.frameReceived(10);
                stats.decoded(0, i & 63, 9);
            }
            best = Math.min(best, (System.nanoTime() - t0) / 1e5);
        }
        System.out.printf("%-36s %8.2f ns %6d B%n", "the calls alone, received", best, 0);
    }

    private static Packet<?>[] payloads(int count, int min, int max) {
        Random random = new Random(7);
        Packet<?>[] packets = new Packet<?>[count];
        for (int i = 0; i < count; i++) {
            ByteBuf data = Unpooled.buffer();
            for (int n = min + random.nextInt(max - min); n > 0; n--) {
                data.writeByte(random.nextInt(100) < 90 ? n / 16 % 5 : random.nextInt());
            }
            packets[i] = new ClientboundCustomPayloadPacket(CHANNEL, new FriendlyByteBuf(data));
        }
        return packets;
    }

    public static void main(String[] args) throws Exception {
        Packet<?>[] small = new Packet<?>[10_000];
        Packet<?>[] fromClient = new Packet<?>[10_000];
        for (int i = 0; i < small.length; i++) {
            small[i] = i % 10 == 0 ? new ClientboundKeepAlivePacket(i) : i % 2 == 0 ? new ClientboundMoveEntityPacket.Pos(i, (short) i, (short) 2, (short) 3, true)
                    : new ClientboundMoveEntityPacket.PosRot(i, (short) i, (short) 2, (short) 3, (byte) 4, (byte) 5, true);
            fromClient[i] = i % 10 == 0 ? new ServerboundKeepAlivePacket(i) : i % 2 == 0 ? new ServerboundMovePlayerPacket.Pos(i, 64, 3, true)
                    : new ServerboundMovePlayerPacket.PosRot(i, 64, 3, 4, 5, true);
        }
        Packet<?>[] large = payloads(200, 8_000, 32_000);
        Packet<?>[] mix = small.clone();
        for (int i = 0; i < mix.length; i += 50) {
            mix[i] = large[i / 50];
        }
        if (COUNT) {
            callsAlone();
        }
        send("PipelineBench's mix", false, mix); // the gate: under 1 %
        if (args.length > 0) {
            return;
        }
        send("small", false, small);
        send("small, encrypted", true, small);
        send("mod channel, 300 to 1000 B", false, payloads(4_000, 300, 1_000));
        send("mod channel, 8 to 32 kB", false, large);
        receive("in: small", fromClient);
    }
}
