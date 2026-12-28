package com.solarbiscuit.aegis.net;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Random;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.solarbiscuit.aegis.net.cipher.AegisCipherDecoder;
import com.solarbiscuit.aegis.net.cipher.AegisCipherEncoder;
import com.solarbiscuit.aegis.net.compression.AegisCompressEncoder;
import com.solarbiscuit.aegis.net.compression.SharedCompressor;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.CipherDecoder;
import net.minecraft.network.CipherEncoder;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Vanilla's cipher handlers (the JDK's AES/CFB8) against Aegis's with OpenSSL. One JVM start gives one value per cell;
 * cipher_bench.py starts several and compares them. See docs/Testing/Runbooks/cipher-bench.md.
 * <p>
 * Lines: "cell", what, size, lane, ns per packet, heap bytes per packet. Times include making the packet and the channel
 * around the handler; the lane "empty" shows how much that is.
 */
public final class CipherBench {
    private static final int[] SIZES = {64, 256, 1024, 4096, 16_384, 65_536, 262_144};
    private static final String[] LANES = {"empty", "vanilla", "openssl"};
    private static final com.sun.management.ThreadMXBean THREADS = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final PooledByteBufAllocator ALLOC = PooledByteBufAllocator.DEFAULT;
    private static final SecretKey KEY = new SecretKeySpec(new byte[] {7, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15}, "AES");

    /** A handler that does nothing. */
    private static final class Empty extends ChannelHandlerAdapter {
    }

    private CipherBench() {
    }

    private static ChannelHandler handler(String lane, boolean encrypt) throws Exception {
        switch (lane) {
            case "empty":
                return new Empty();
            case "vanilla":
                Cipher c = Cipher.getInstance("AES/CFB8/NoPadding");
                c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, KEY, new IvParameterSpec(KEY.getEncoded()));
                return encrypt ? new CipherEncoder(c) : new CipherDecoder(c);
            case "openssl":
                return encrypt ? new AegisCipherEncoder(NativeSupport.newCipher(true, KEY)) : new AegisCipherDecoder(NativeSupport.newCipher(false, KEY));
            default:
                throw new IllegalArgumentException(lane);
        }
    }

    private static EmbeddedChannel channel(ChannelHandler... handlers) {
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.config().setAllocator(ALLOC);
        ch.pipeline().addLast(handlers);
        return ch;
    }

    /** One packet through the channel: a fresh copy, because OpenSSL works in the packet's own memory. */
    private static ByteBuf send(EmbeddedChannel ch, boolean outbound, byte[] packet, int headroom) {
        ByteBuf b = ALLOC.directBuffer(headroom + packet.length);
        b.setIndex(headroom, headroom).writeBytes(packet);
        if (outbound) {
            ch.writeOutbound(b);
            return ch.readOutbound();
        }
        ch.writeInbound(b);
        return ch.readInbound();
    }

    private static byte[][] packets(int size) {
        byte[][] out = new byte[Math.max(4, Math.min(64, (1 << 20) / size))][size];
        Random random = new Random(size);
        for (byte[] p : out) {
            random.nextBytes(p);
        }
        return out;
    }

    private static byte[] through(EmbeddedChannel ch, boolean outbound, byte[] packet) {
        ByteBuf b = send(ch, outbound, packet, 0);
        byte[] bytes = ByteBufUtil.getBytes(b);
        b.release();
        return bytes;
    }

    /** Both lanes write the same bytes, and each reads what the other one wrote. The streams go on from packet to packet. */
    private static void check() throws Exception {
        if (!NativeSupport.nativeCipher()) {
            throw new IllegalStateException("the native cipher did not load, this would compare Java with itself");
        }
        ByteBuf probe = ALLOC.directBuffer(1);
        boolean address = probe.hasMemoryAddress();
        probe.release();
        if (!address) {
            throw new IllegalStateException("Netty gives no addresses, so every packet would be copied for OpenSSL");
        }
        EmbeddedChannel vanillaOut = channel(handler("vanilla", true));
        EmbeddedChannel opensslOut = channel(handler("openssl", true));
        EmbeddedChannel vanillaIn = channel(handler("vanilla", false));
        EmbeddedChannel opensslIn = channel(handler("openssl", false));
        int count = 0;
        for (int size : SIZES) {
            for (byte[] p : packets(size)) {
                byte[] vanilla = through(vanillaOut, true, p);
                byte[] openssl = through(opensslOut, true, p);
                if (Arrays.equals(vanilla, p) || !Arrays.equals(vanilla, openssl)) {
                    throw new IllegalStateException("different bytes at " + size);
                }
                if (!Arrays.equals(through(vanillaIn, false, openssl), p) || !Arrays.equals(through(opensslIn, false, vanilla), p)) {
                    throw new IllegalStateException("not decrypted at " + size);
                }
                count++;
            }
        }
        for (EmbeddedChannel ch : new EmbeddedChannel[] {vanillaOut, opensslOut, vanillaIn, opensslIn}) {
            ch.finishAndReleaseAll();
        }
        System.out.println("same bytes\t" + count + " packets");
    }

    private static void pass(EmbeddedChannel ch, boolean outbound, byte[][] packets, int headroom) {
        for (byte[] p : packets) {
            send(ch, outbound, p, headroom).release();
        }
    }

    /** All lanes in turns, so the PC's noise hits all of them; the median of the rounds counts. */
    private static void measure(String what, int size, boolean outbound, byte[][] packets, int headroom, String[] lanes, EmbeddedChannel[] channels, double ms) {
        int n = lanes.length;
        int[] passes = new int[n];
        for (int i = 0; i < n; i++) { // warm-up, and how many passes take about a millisecond
            long start = System.nanoTime();
            long time;
            int done = 0;
            do {
                pass(channels[i], outbound, packets, headroom);
                done++;
                time = System.nanoTime() - start;
            } while (time < ms * 1e6);
            passes[i] = Math.max(1, (int) (1e6 * done / time));
        }
        int rounds = (int) Math.max(15, ms) | 1;
        double[][] times = new double[n][rounds];
        long[] heap = new long[n];
        long thread = Thread.currentThread().getId();
        for (int r = 0; r < rounds; r++) {
            for (int turn = 0; turn < n; turn++) {
                int i = (turn + r) % n;
                long a = THREADS.getThreadAllocatedBytes(thread);
                long start = System.nanoTime();
                for (int k = 0; k < passes[i]; k++) {
                    pass(channels[i], outbound, packets, headroom);
                }
                times[i][r] = (System.nanoTime() - start) / (double) (passes[i] * packets.length);
                heap[i] = (THREADS.getThreadAllocatedBytes(thread) - a) / ((long) passes[i] * packets.length);
            }
        }
        for (int i = 0; i < n; i++) {
            Arrays.sort(times[i]);
            System.out.printf(java.util.Locale.ROOT, "cell\t%s\t%d\t%s\t%.1f\t%d%n", what, size, lanes[i], times[i][rounds / 2], heap[i]);
            channels[i].finishAndReleaseAll();
        }
    }

    private static void cipher(boolean encrypt, int size, double ms) throws Exception {
        EmbeddedChannel[] channels = new EmbeddedChannel[LANES.length];
        for (int i = 0; i < LANES.length; i++) {
            channels[i] = channel(handler(LANES[i], encrypt));
        }
        measure(encrypt ? "encrypt" : "decrypt", size, encrypt, packets(size), 0, LANES, channels, ms);
    }

    /** The whole way out of a small packet: compression (below the threshold), framing and the cipher. "empty" is without a cipher. */
    private static void wayOut(double ms) throws Exception {
        Random random = new Random(7);
        byte[][] small = new byte[1000][];
        for (int i = 0; i < small.length; i++) {
            random.nextBytes(small[i] = new byte[8 + random.nextInt(120)]);
        }
        EmbeddedChannel[] channels = new EmbeddedChannel[LANES.length];
        for (int i = 0; i < LANES.length; i++) {
            channels[i] = channel(handler(LANES[i], true), new AegisLengthPrepender(PacketFlow.CLIENTBOUND, true),
                    new AegisCompressEncoder(new SharedCompressor(NativeSupport.newCompressor(), 1), 256));
        }
        measure("way out", 0, true, small, Headroom.BYTES, LANES, channels, ms);
    }

    /** Argument: milliseconds of warm-up per lane and cell, and about as many rounds of 1 ms. */
    public static void main(String[] args) throws Exception {
        double ms = args.length > 0 ? Double.parseDouble(args[0]) : 100;
        check();
        System.out.println("cipher\t" + NativeSupport.encryptionName());
        System.out.println("java\t" + System.getProperty("java.vm.version") + " " + System.getProperty("java.vendor"));
        for (int i = 0; i < 2; i++) { // everything compiled before the first cell counts
            cipher(true, 256, ms);
            cipher(false, 256, ms);
        }
        System.out.println("warm");
        for (int size : SIZES) {
            cipher(true, size, ms);
            cipher(false, size, ms);
        }
        wayOut(ms);
        System.out.println("done\t" + NativeCounters.liveCiphers() + " ciphers live");
    }
}
