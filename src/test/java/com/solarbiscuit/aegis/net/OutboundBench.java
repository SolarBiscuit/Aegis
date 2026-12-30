package com.solarbiscuit.aegis.net;

import java.lang.management.ManagementFactory;
import java.util.Random;
import java.util.function.Supplier;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import io.github.solarbiscuit.aegis.deflate.Deflate;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.CipherEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.PacketFlow;

/**
 * The whole way out of a packet: encoder buffer, compression, framing, encryption. And the way in: framing and decompression. A main class that uses only what every
 * version has, so the same class can run against the classes of an older build (put them first on the classpath, with
 * {@code -Dheadroom=0} for builds before 0.7.1). See docs/Testing/Runbooks/outbound-bench.md.
 */
public final class OutboundBench {
    private static final int HEADROOM = Integer.getInteger("headroom", 6);
    private static final com.sun.management.ThreadMXBean THREADS = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    private OutboundBench() {
    }

    /** @param pattern percent of the bytes that repeat; the rest is random and does not compress */
    private static byte[][] packets(int count, int min, int max, int pattern) {
        Random random = new Random(7);
        byte[][] out = new byte[count][];
        for (int i = 0; i < count; i++) {
            byte[] p = new byte[min + random.nextInt(max - min)];
            for (int j = 0; j < p.length; j++) {
                p[j] = (byte) (random.nextInt(100) < pattern ? (j / 16) % 5 : random.nextInt());
            }
            out[i] = p;
        }
        return out;
    }

    private static void run(String what, Supplier<ChannelHandler[]> handlers, byte[][] packets) {
        EmbeddedChannel ch = new EmbeddedChannel(handlers.get());
        ch.config().setAllocator(PooledByteBufAllocator.DEFAULT);
        double best = Double.MAX_VALUE;
        long alloc = 0;
        long buffers = 0;
        long bytes = 0;
        long held = 0;
        long end = System.nanoTime() + 1_500_000_000L;
        while (System.nanoTime() < end) {
            long a0 = THREADS.getThreadAllocatedBytes(Thread.currentThread().getId());
            long t0 = System.nanoTime();
            buffers = 0;
            bytes = 0;
            held = 0;
            for (byte[] p : packets) {
                ByteBuf b = PooledByteBufAllocator.DEFAULT.ioBuffer();
                b.setIndex(HEADROOM, HEADROOM).writeBytes(p);
                ch.writeOutbound(b);
                ByteBuf o;
                while ((o = ch.readOutbound()) != null) {
                    buffers++;
                    bytes += o.readableBytes();
                    held += o.capacity();
                    o.release();
                }
            }
            best = Math.min(best, (System.nanoTime() - t0) / (double) packets.length);
            alloc = THREADS.getThreadAllocatedBytes(Thread.currentThread().getId()) - a0;
        }
        ch.finishAndReleaseAll();
        System.out.printf("%-36s %8.1f ns %6d B %5.2f buffers %8d wire bytes %6d B held%n", what, best, alloc / packets.length,
                buffers / (double) packets.length, bytes, held / packets.length);
    }

    /** The same packets from vanilla's encoders, in reads of 32 KiB as from a socket. */
    private static void receive(String what, int threshold, byte[][] packets) {
        EmbeddedChannel out = threshold < 0 ? new EmbeddedChannel(new Varint21LengthFieldPrepender())
                : new EmbeddedChannel(new Varint21LengthFieldPrepender(), new net.minecraft.network.CompressionEncoder(threshold));
        ByteBuf wire = Unpooled.directBuffer();
        for (byte[] p : packets) {
            out.writeOutbound(Unpooled.wrappedBuffer(p));
            ByteBuf o;
            while ((o = out.readOutbound()) != null) {
                wire.writeBytes(o);
                o.release();
            }
        }
        out.finishAndReleaseAll();
        EmbeddedChannel ch = threshold < 0 ? new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.SERVERBOUND))
                : new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.SERVERBOUND), Handlers.decoder(true, PacketFlow.SERVERBOUND, threshold, true));
        ch.config().setAllocator(PooledByteBufAllocator.DEFAULT);
        ch.attr(Connection.ATTRIBUTE_PROTOCOL).set(ConnectionProtocol.PLAY);
        double best = Double.MAX_VALUE;
        long alloc = 0;
        long bytes = 0;
        int count = 0;
        long end = System.nanoTime() + 1_500_000_000L;
        while (System.nanoTime() < end) {
            long a0 = THREADS.getThreadAllocatedBytes(Thread.currentThread().getId());
            long t0 = System.nanoTime();
            bytes = 0;
            count = 0;
            for (int at = 0; at < wire.readableBytes(); at += 32_768) {
                int n = Math.min(32_768, wire.readableBytes() - at);
                ch.writeInbound(PooledByteBufAllocator.DEFAULT.directBuffer(32_768).writeBytes(wire, at, n));
                ByteBuf o;
                while ((o = ch.readInbound()) != null) {
                    count++;
                    bytes += o.readableBytes();
                    o.release();
                }
            }
            best = Math.min(best, (System.nanoTime() - t0) / (double) packets.length);
            alloc = THREADS.getThreadAllocatedBytes(Thread.currentThread().getId()) - a0;
        }
        if (count != packets.length) {
            throw new IllegalStateException(count + " packets instead of " + packets.length);
        }
        ch.finishAndReleaseAll();
        wire.release();
        System.out.printf("%-36s %8.1f ns %6d B %d bytes%n", what, best, alloc / packets.length, bytes);
    }

    private static ChannelHandler aes() {
        try {
            Cipher c = Cipher.getInstance("AES/CFB8/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(new byte[16], "AES"), new IvParameterSpec(new byte[16]));
            return new CipherEncoder(c);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ChannelHandler framing() {
        return new AegisLengthPrepender(PacketFlow.CLIENTBOUND, true);
    }

    private static ChannelHandler compression() {
        return Handlers.encoder(true, 6, 256);
    }

    public static void main(String[] args) {
        byte[][] small = packets(10_000, 8, 128, 70);
        byte[][] large = packets(200, 8_000, 32_000, 70);
        // These shrink to less than half, so the encoder gives the unused part of the buffer back (since 0.8.4).
        byte[][] mediumPattern = packets(2_000, 1_500, 4_000, 95);
        byte[][] largePattern = packets(200, 8_000, 32_000, 95);
        System.out.println("compression: " + Deflate.backend().name() + ", " + Handlers.version());
        run("small, no compression", () -> new ChannelHandler[] {framing()}, small);
        run("small, below the threshold", () -> new ChannelHandler[] {framing(), compression()}, small);
        run("small, below the threshold, AES", () -> new ChannelHandler[] {aes(), framing(), compression()}, small);
        run("chunk-sized, compressed", () -> new ChannelHandler[] {framing(), compression()}, large);
        run("1.5 to 4 kB, compresses well", () -> new ChannelHandler[] {framing(), compression()}, mediumPattern);
        run("chunk-sized, compresses well", () -> new ChannelHandler[] {framing(), compression()}, largePattern);
        receive("in: small, no compression", -1, small);
        receive("in: small, below the threshold", 256, small);
        receive("in: 1.5 to 4 kB, compresses well", 256, mediumPattern);
        receive("in: chunk-sized, compressed", 256, large);
    }
}
