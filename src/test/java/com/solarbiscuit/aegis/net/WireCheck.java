package com.solarbiscuit.aegis.net;

import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

import com.solarbiscuit.aegis.config.AegisConfig;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Prints what the pipeline makes of a fixed set of packets, as one checksum per group. The same class runs against the classes of an older Aegis, see
 * docs/Testing/Scripts/wire_check.py: every line has to be the same.
 * <ul>
 * <li>Sending: every size around the thresholds and the places where a header grows, in every kind of buffer.</li>
 * <li>Receiving: the same packets from vanilla's encoders in random pieces, with padded lengths and empty frames between them.</li>
 * <li>Wrong data: damaged and invented streams. Up to the first refusal the packets are the same, then the connection is refused for the same kind of reason.</li>
 * </ul>
 * Known differences of 0.10.0 to 0.9.1, all in how wrong numbers are read (2026-12-29, each of the 30 looked at): a number above 2^32 is BAD_FRAME or
 * BAD_COMPRESSION instead of being cut to 32 bits first, which made it look too large (OVERSIZED_FRAME, COMPRESSION_BOMB) and once acceptable; a claimed size
 * without any data is BAD_COMPRESSION instead of COMPRESSION_BOMB. All four ban. So the check only tells frames from compression.
 */
public final class WireCheck {
    private static final ByteBufAllocator ALLOC = PooledByteBufAllocator.DEFAULT;
    private static final int[] THRESHOLDS = {0, 1, 64, 256, 1024};
    private static final int WRONG = 6000; // below the number of addresses that the log tells apart
    /** Its frame length is 25771851774. Up to 0.9.1 only the lower 32 bits were read, and they are a small number. Vanilla refuses it. */
    private static final int CUT_TO_A_GOOD_LENGTH = 5597;
    private static final PrintStream OUT = System.out;

    private WireCheck() {
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void line(String what, int count, MessageDigest digest) {
        OUT.printf("%-60s %7d  %s%n", what, count, HexFormat.of().formatHex(digest.digest(), 0, 12));
    }

    private static byte[] bytes(ByteBuf buf) {
        byte[] b = new byte[buf.readableBytes()];
        buf.getBytes(buf.readerIndex(), b);
        return b;
    }

    /** With its length, so that moving a byte from one packet to the next is noticed. */
    private static void add(MessageDigest digest, byte[] data) {
        int n = data.length;
        digest.update(new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n});
        digest.update(data);
    }

    private static byte[] packet(Random random, int size, int kind) {
        byte[] p = new byte[size];
        if (kind == 0) {
            random.nextBytes(p);
        } else if (kind == 1) {
            for (int i = 0; i < size; i++) {
                p[i] = (byte) (random.nextInt(100) < 70 ? i / 16 % 5 : random.nextInt());
            }
        } // else zeros
        return p;
    }

    private static List<byte[]> packets() {
        Random random = new Random(3);
        List<byte[]> all = new ArrayList<>();
        for (int size = 1; size <= 1100; size++) {
            all.add(packet(random, size, size % 3));
        }
        for (int edge : new int[] {1 << 14, 1 << 21, (1 << 14) - 1 - 11, 65_536, 5000}) {
            for (int d = -3; d <= 3; d++) {
                all.add(packet(random, edge + d, 0));
                all.add(packet(random, edge + d, 1));
            }
        }
        for (int i = 0; i < 150; i++) {
            all.add(packet(random, 1100 + random.nextInt(i % 10 == 0 ? 400_000 : 20_000), i % 3));
        }
        all.add(packet(random, 5_000_000, 0));
        all.add(packet(random, 8_000_000, 2));
        return all;
    }

    private static ByteBuf buffer(byte[] p, int kind) {
        int half = p.length / 2;
        return switch (kind) {
            case 0 -> ALLOC.directBuffer(p.length + 6).setIndex(6, 6).writeBytes(p); // as Aegis's packet encoder makes them
            case 1 -> ALLOC.directBuffer(Math.max(1, p.length)).writeBytes(p);
            case 2 -> ALLOC.heapBuffer(p.length + 6).setIndex(6, 6).writeBytes(p);
            case 3 -> Unpooled.wrappedBuffer(p);
            case 4 -> Unpooled.wrappedBuffer(ALLOC.directBuffer(half + 1).writeBytes(p, 0, half), ALLOC.heapBuffer(half + 1).writeBytes(p, half, p.length - half));
            case 5 -> ALLOC.directBuffer(p.length + 9).writeZero(9).writeBytes(p).skipBytes(9).asReadOnly();
            default -> {
                ByteBuf shared = ALLOC.directBuffer(p.length + 9).writeZero(9).writeBytes(p);
                ByteBuf part = shared.retainedSlice(9, p.length);
                shared.release();
                yield part;
            }
        };
    }

    private static EmbeddedChannel channel(ChannelHandler... handlers) {
        EmbeddedChannel ch = new EmbeddedChannel(handlers);
        ch.config().setAllocator(ALLOC);
        return ch;
    }

    private static void sending(List<byte[]> packets) {
        for (int threshold : new int[] {-1, 0, 1, 64, 256, 1024}) {
            for (boolean nativeCode : new boolean[] {false, true}) {
                for (int level : new int[] {6, 1, 12}) {
                    if (threshold < 0 && (nativeCode || level != 6) || threshold != 256 && level != 6) {
                        continue;
                    }
                    for (boolean zeroCopy : new boolean[] {true, false}) {
                        AegisLengthPrepender prepender = Handlers.counting(new AegisLengthPrepender(PacketFlow.CLIENTBOUND, zeroCopy));
                        EmbeddedChannel ch = threshold < 0 ? channel(prepender) : channel(prepender, Handlers.encoder(nativeCode, level, threshold));
                        MessageDigest digest = digest();
                        int n = 0;
                        for (byte[] p : packets) {
                            for (int kind = 0; kind < (p.length <= 1100 ? 7 : 1); kind++) {
                                ch.writeOutbound(buffer(p, p.length <= 1100 ? kind : n % 7));
                                ByteBuf out;
                                while ((out = ch.readOutbound()) != null) {
                                    digest.update(bytes(out)); // the stream: how many buffers it takes is no matter
                                    out.release();
                                }
                                n++;
                            }
                        }
                        ch.finishAndReleaseAll();
                        line("send, threshold " + threshold + (threshold < 0 ? "" : ", level " + level + (nativeCode ? ", native" : ", java")) + (zeroCopy ? "" : ", copying"), n, digest);
                    }
                }
            }
        }
    }

    /** What the connection behind the pipeline sees, up to the first refusal: afterwards it closes. */
    private static final class Receiver extends ChannelInboundHandlerAdapter {
        final MessageDigest digest;
        int packets;
        boolean refused;

        Receiver(MessageDigest digest) {
            this.digest = digest;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ByteBuf packet = (ByteBuf) msg;
            if (!this.refused && packet.isReadable()) {
                add(this.digest, bytes(packet));
                this.packets++;
            }
            packet.release();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            this.refused = true;
        }
    }

    private static EmbeddedChannel receiver(Receiver receiver, String address, PacketFlow receiving, ConnectionProtocol state, int threshold, boolean nativeCode) {
        SocketAddress remote = new InetSocketAddress(address, 50_000);
        EmbeddedChannel ch = new EmbeddedChannel() {
            @Override
            protected SocketAddress remoteAddress0() {
                return remote;
            }

            @Override
            public SocketAddress remoteAddress() {
                return remote;
            }
        };
        ch.config().setAllocator(ALLOC);
        ch.attr(Connection.ATTRIBUTE_PROTOCOL).set(state);
        ch.pipeline().addLast(Handlers.counting(new AegisFrameDecoder(receiving)));
        if (threshold >= 0) {
            ch.pipeline().addLast(Handlers.decoder(nativeCode, receiving, threshold, receiving == PacketFlow.SERVERBOUND));
        }
        ch.pipeline().addLast(receiver);
        return ch;
    }

    /** Frames from vanilla's encoders, some with a padded length like Velocity's, with runs of empty frames between them. */
    private static ByteBuf stream(Random random, List<byte[]> packets, int threshold) {
        EmbeddedChannel vanilla = threshold < 0 ? channel() : channel(new CompressionEncoder(threshold));
        EmbeddedChannel framing = channel(new Varint21LengthFieldPrepender());
        ByteBuf all = ALLOC.directBuffer();
        for (byte[] p : packets) {
            vanilla.writeOutbound(Unpooled.wrappedBuffer(p));
            ByteBuf body = vanilla.readOutbound();
            int n = body.readableBytes();
            if (n < 1 << 21 && random.nextInt(3) == 0) {
                all.writeMedium((n & 0x7F | 0x80) << 16 | (n >>> 7 & 0x7F | 0x80) << 8 | n >>> 14).writeBytes(body);
                body.release();
            } else if (n < 1 << 21) {
                framing.writeOutbound(body);
                ByteBuf framed = framing.readOutbound();
                all.writeBytes(framed);
                framed.release();
            } else {
                new FriendlyByteBuf(all).writeVarInt(n);
                all.writeBytes(body);
                body.release();
            }
            if (random.nextInt(10) == 0) {
                all.writeZero(random.nextInt(200));
            }
        }
        vanilla.finishAndReleaseAll();
        framing.finishAndReleaseAll();
        return all;
    }

    private static void feed(Random random, EmbeddedChannel ch, ByteBuf stream, int largest) {
        while (stream.isReadable()) {
            int n = Math.min(stream.readableBytes(), 1 + random.nextInt(random.nextInt(4) == 0 ? 7 : largest));
            ch.writeInbound(ALLOC.directBuffer(n).writeBytes(stream, n));
        }
        stream.release();
    }

    private static void receiving(List<byte[]> packets) {
        for (int threshold : new int[] {-1, 0, 1, 64, 256, 1024}) {
            for (boolean nativeCode : new boolean[] {false, true}) {
                if (threshold < 0 && nativeCode) {
                    continue;
                }
                for (PacketFlow receiving : PacketFlow.values()) {
                    Random random = new Random(11);
                    Receiver receiver = new Receiver(digest());
                    EmbeddedChannel ch = receiver(receiver, "198.51.100.1", receiving, ConnectionProtocol.PLAY, threshold, nativeCode);
                    feed(random, ch, stream(random, packets, threshold), 40_000);
                    ch.finishAndReleaseAll();
                    if (receiver.refused || receiver.packets != packets.size()) {
                        throw new AssertionError(receiver.packets + " of " + packets.size() + " packets, refused: " + receiver.refused);
                    }
                    line("receive " + receiving.name().toLowerCase(java.util.Locale.ROOT) + ", threshold " + threshold + (threshold < 0 ? "" : nativeCode ? ", native" : ", java"), receiver.packets, receiver.digest);
                }
            }
        }
    }

    /** One stream with something wrong in it, or with something that only looks wrong. */
    private static ByteBuf wrong(Random random, int threshold) {
        List<byte[]> good = new ArrayList<>();
        for (int i = random.nextInt(4); i >= 0; i--) {
            good.add(packet(random, 1 + random.nextInt(3000), random.nextInt(3)));
        }
        ByteBuf stream = stream(random, good, threshold);
        FriendlyByteBuf out = new FriendlyByteBuf(stream);
        switch (random.nextInt(12)) {
            case 0, 1, 2 -> { // damaged on the way
                for (int i = 1 + random.nextInt(3); i > 0; i--) {
                    int at = random.nextInt(stream.readableBytes());
                    stream.setByte(at, random.nextInt(256));
                }
            }
            case 3 -> out.writeVarInt(random.nextInt()); // any length, and nothing behind it
            case 4 -> out.writeVarInt((1 << 21) - 2 + random.nextInt(4));
            case 5 -> stream.writeBytes(packet(random, 5 + random.nextInt(10), 0)); // garbage
            case 6 -> { // any size in front of good data
                ByteBuf body = zlib(random, 1 + random.nextInt(4000), false);
                frame(out, random.nextInt(3) == 0 ? random.nextInt() : random.nextInt(8000), body);
            }
            case 7 -> { // a size at the limits
                int[] sizes = {8 << 20, 16 << 20, 128 << 20, threshold, 1};
                frame(out, sizes[random.nextInt(sizes.length)] - 1 + random.nextInt(3), zlib(random, 100, false));
            }
            case 8 -> { // a preset dictionary
                int size = 1000 + random.nextInt(1000);
                frame(out, size, zlib(random, size, true));
            }
            case 9 -> { // bytes behind the stream: ignored
                int size = Math.max(threshold, 1) + random.nextInt(1000);
                ByteBuf body = zlib(random, size, false);
                frame(out, size, body.writeZero(1 + random.nextInt(20)));
            }
            case 10 -> { // a size without an end, or nothing behind it
                byte[] body = new byte[1 + random.nextInt(7)];
                Arrays.fill(body, (byte) 0x80);
                out.writeVarInt(body.length);
                out.writeBytes(body);
            }
            default -> { // a zlib header and little else
                byte[] body = Arrays.copyOf(new byte[] {0x78, (byte) 0x9C, 1, 2, 3}, random.nextInt(6));
                frame(out, Math.max(threshold, 1), Unpooled.wrappedBuffer(body));
            }
        }
        // A good packet at the end: it must never arrive after a refusal, and has to if nothing was wrong.
        ByteBuf rest = stream(random, List.of(packet(random, 50, 1)), threshold);
        stream.writeBytes(rest);
        rest.release();
        return stream;
    }

    private static ByteBuf zlib(Random random, int size, boolean dictionary) {
        java.util.zip.Deflater deflater = new java.util.zip.Deflater();
        if (dictionary) {
            deflater.setDictionary(packet(random, 64, 1));
        }
        deflater.setInput(packet(random, size, random.nextInt(3)));
        deflater.finish();
        byte[] out = new byte[size + 100];
        int n = deflater.deflate(out);
        deflater.end();
        return Unpooled.buffer().writeBytes(out, 0, n);
    }

    private static void frame(FriendlyByteBuf out, int size, ByteBuf body) {
        FriendlyByteBuf packet = new FriendlyByteBuf(Unpooled.buffer());
        packet.writeVarInt(size);
        packet.writeBytes(body);
        out.writeVarInt(packet.readableBytes());
        out.writeBytes(packet);
    }

    /** Collects the reasons from the console lines of the security log, which are the same in all versions. */
    private static final class Reasons extends AbstractAppender {
        private static final Pattern LINE = Pattern.compile("Connection from (\\S+) refused/closed: ([A-Z_]+)(.*)");
        final Map<String, List<String>> byAddress = new TreeMap<>();
        final Map<String, String> firstDetail = new TreeMap<>();

        Reasons() {
            super("reasons", null, null, false, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            Matcher m = LINE.matcher(event.getMessage().getFormattedMessage());
            if (m.find()) {
                this.byAddress.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(m.group(2));
                this.firstDetail.putIfAbsent(m.group(1), m.group(3));
            }
        }
    }

    private static void wrongData() {
        Reasons reasons = new Reasons();
        reasons.start();
        Logger logger = (Logger) LogManager.getLogger("Aegis");
        logger.setAdditive(false);
        logger.addAppender(reasons);
        MessageDigest digest = digest();
        Map<String, Integer> counts = new TreeMap<>();
        for (int i = 0; i < WRONG; i++) {
            if (i == CUT_TO_A_GOOD_LENGTH && !Boolean.getBoolean("wire.each")) {
                continue;
            }
            Random random = new Random(i);
            int threshold = THRESHOLDS[random.nextInt(THRESHOLDS.length)];
            boolean server = random.nextInt(4) != 0;
            ConnectionProtocol state = random.nextBoolean() ? ConnectionProtocol.PLAY : ConnectionProtocol.LOGIN;
            String address = "198.18." + (i >> 8) + "." + (i & 0xFF);
            Receiver receiver = new Receiver(digest);
            EmbeddedChannel ch = receiver(receiver, address, server ? PacketFlow.SERVERBOUND : PacketFlow.CLIENTBOUND, state, threshold, random.nextBoolean());
            // In one piece, so that nothing arrives after the refusal that a real connection would no longer read.
            ch.writeInbound(wrong(random, threshold));
            boolean refused = receiver.refused;
            ch.finishAndReleaseAll();
            List<String> why = reasons.byAddress.getOrDefault(address, List.of());
            // Up to 0.9.1 one connection could have several offences. The first is the one that closes it.
            String result = !refused ? "accepted" : why.isEmpty() ? server ? "refused without a reason" : "refused (client)" : why.get(0);
            String kind = switch (result) {
                case "BAD_FRAME", "OVERSIZED_FRAME" -> "refused and banned, wrong frame";
                case "BAD_COMPRESSION", "COMPRESSION_BOMB" -> "refused and banned, wrong compression";
                default -> result;
            };
            counts.merge(kind, 1, Integer::sum);
            add(digest, (receiver.packets + " " + kind).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (Boolean.getBoolean("wire.each")) {
                OUT.println("  " + i + " " + receiver.packets + " " + result + reasons.firstDetail.getOrDefault(address, ""));
            }
        }
        counts.forEach((what, n) -> OUT.printf("wrong data: %-48s %7d%n", what, n));
        line("wrong data, all together", counts.values().stream().mapToInt(Integer::intValue).sum(), digest);
    }

    public static void main(String[] args) {
        AegisConfig.load();
        OUT.println("handlers: " + Handlers.version());
        List<byte[]> packets = packets();
        Thread wrong = new Thread(WireCheck::wrongData);
        Thread[] parts = Boolean.getBoolean("wire.each") ? new Thread[] {wrong} : new Thread[] {new Thread(() -> sending(packets)), new Thread(() -> receiving(packets)), wrong};
        for (Thread t : parts) {
            t.setUncaughtExceptionHandler((thread, e) -> {
                e.printStackTrace();
                Runtime.getRuntime().halt(1);
            });
            t.start();
        }
        for (Thread t : parts) {
            try {
                t.join();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        OUT.println("done");
    }
}
