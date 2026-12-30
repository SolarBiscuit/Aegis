package com.solarbiscuit.aegis.net.stats;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.solarbiscuit.aegis.net.AegisFrameDecoder;
import com.solarbiscuit.aegis.net.AegisLengthPrepender;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.CompressionDecoder;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.resources.ResourceLocation;

class StatsTest {
    private static final long SECOND = 1_000_000_000L;
    private static final int PLAY = ConnectionProtocol.PLAY.getId();

    @BeforeEach
    void reset() {
        NetStats.reset();
    }

    private static long[] sent(int id) {
        int slot = ThreadStats.slot(PLAY, true, id);
        return Arrays.copyOfRange(NetStats.sinceReset().packets(), slot, slot + ThreadStats.FIELDS);
    }

    /** The bytes that are counted are the bytes that arrive on the other side, with and without compression, in both directions. */
    @Test
    void countsTheBytesOnTheWire() {
        for (boolean zeroCopy : new boolean[] {true, false}) {
            reset();
            AegisLengthPrepender prepender = new AegisLengthPrepender(PacketFlow.CLIENTBOUND, zeroCopy);
            AegisFrameDecoder splitter = new AegisFrameDecoder(PacketFlow.SERVERBOUND);
            EmbeddedChannel ch = new EmbeddedChannel(splitter, new CompressionDecoder(256, false), prepender, new CompressionEncoder(256));
            ch.attr(Connection.ATTRIBUTE_PROTOCOL).set(ConnectionProtocol.PLAY);
            ConnectionStats stats = new ConnectionStats();
            prepender.aegis$count(stats);
            splitter.aegis$count(stats);
            long wire = 0;
            long raw = 0;
            Random random = new Random(3);
            int[] sizes = {1, 100, 127, 128, 255, 256, 300, 5_000, 20_000, 70_000};
            for (int size : sizes) {
                byte[] packet = new byte[size];
                random.nextBytes(packet);
                packet[0] = 7; // its id
                stats.encoded(PLAY, 7, size - 1);
                ch.writeOutbound(Unpooled.copiedBuffer(packet));
                ByteBuf all = Unpooled.buffer();
                for (ByteBuf out; (out = ch.readOutbound()) != null; out.release()) {
                    all.writeBytes(out);
                }
                wire += all.readableBytes();
                raw += size;
                // The same bytes come back in, as from a client.
                ch.writeInbound(all);
                ByteBuf in = ch.readInbound();
                assertEquals(size, in.readableBytes());
                in.release();
                stats.decoded(PLAY, 7, size);
            }
            NetStats.Snapshot s = NetStats.sinceReset();
            for (boolean sent : new boolean[] {true, false}) {
                assertEquals(sizes.length, s.total(sent, ThreadStats.COUNT));
                assertEquals(raw, s.total(sent, ThreadStats.RAW));
                assertEquals(wire, s.total(sent, ThreadStats.WIRE), "sent " + sent + ", zero copy " + zeroCopy);
            }
            assertEquals(sizes.length, sent(7)[ThreadStats.COUNT]);
            assertTrue(sent(7)[ThreadStats.NANOS] > 0);
            assertEquals(0, s.total(false, ThreadStats.NANOS));
            assertEquals(wire, stats.sentWire());
            assertEquals(sizes.length, stats.receivedPackets());
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void aFrameThatIsNotMinecraftsHasItsOwnLine() {
        ConnectionStats stats = new ConnectionStats();
        stats.encoded(PLAY, 7, 99);
        stats.framed(100);
        stats.framed(50);
        assertEquals(101, sent(7)[ThreadStats.WIRE]);
        assertTrue(StatsReport.packets(NetStats.sinceReset(), true, true).contains("  (not Minecraft's): 0 packets, 0 B, 51 B on the wire (33.6 % of all)"),
                () -> StatsReport.packets(NetStats.sinceReset(), true, true).toString());
    }

    @Test
    void smallPacketsAreTimedNowAndThen() {
        ConnectionStats stats = new ConnectionStats();
        for (int i = 0; i < 8; i++) {
            stats.encoded(PLAY, 3, 255);
            stats.framed(200);
            assertEquals(i == 7, sent(3)[ThreadStats.NANOS] > 0, "packet " + i);
        }
        stats.encoded(PLAY, 4, 254); // 255 with its id: below what is ever compressed by default
        stats.framed(256);
        assertEquals(0, sent(4)[ThreadStats.NANOS]);
        stats.encoded(PLAY, 5, 8191);
        stats.framed(100);
        assertTrue(sent(5)[ThreadStats.NANOS] > 0);
    }

    @Test
    void modPacketsAreCountedByChannel() {
        ConnectionStats stats = new ConnectionStats();
        ResourceLocation channel = new ResourceLocation("some", "mod");
        ThreadStats.payload(channel);
        stats.encoded(PLAY, 23, 9_999);
        stats.framed(3_000);
        stats.encoded(PLAY, 7, 10); // the next packet is not the mod's any more
        stats.framed(11);
        ThreadStats.payload(channel);
        stats.frameReceived(20);
        stats.decoded(PLAY, 13, 30);
        NetStats.Snapshot s = NetStats.sinceReset();
        long[] sent = s.sentChannels().get(channel);
        assertEquals(List.of(1L, 10_000L, 3_002L), List.of(sent[ThreadStats.COUNT], sent[ThreadStats.RAW], sent[ThreadStats.WIRE]));
        assertEquals(sent[ThreadStats.NANOS], sent(23)[ThreadStats.NANOS]);
        assertTrue(sent[ThreadStats.NANOS] > 0);
        assertEquals("[1, 30, 21, 0]", Arrays.toString(s.receivedChannels().get(channel)));
    }

    /** A client may send on any channel it likes. */
    @Test
    void aClientCannotFillTheMemoryWithNames() throws Exception {
        Thread t = new Thread(() -> { // a new thread has no names yet
            ConnectionStats stats = new ConnectionStats();
            for (int i = 0; i < 5_000; i++) {
                ThreadStats.payload(new ResourceLocation("a", i == 0 ? "x".repeat(30_000) : "n" + i));
                stats.decoded(PLAY, 13, 1);
            }
        });
        t.start();
        t.join();
        var names = NetStats.sinceReset().receivedChannels();
        assertTrue(names.size() <= 258, names.size() + " names");
        assertEquals(5_000, names.values().stream().mapToLong(c -> c[ThreadStats.COUNT]).sum());
        assertTrue(names.keySet().stream().noneMatch(n -> n.toString().length() > 200));
    }

    @Test
    void blockEntitiesKeepTheirLargest() {
        new ConnectionStats();
        for (int size : new int[] {10, 500, 20}) {
            ThreadStats.beginBlockEntity(1000);
            ThreadStats.endBlockEntity("chest", 1000 + size);
        }
        assertEquals("[3, 530, 500, 0]", Arrays.toString(NetStats.sinceReset().blockEntities().get("chest")));
        NetStats.reset();
        assertNull(NetStats.sinceReset().blockEntities().get("chest"));
        ThreadStats.beginBlockEntity(0);
        ThreadStats.endBlockEntity("chest", 30);
        assertEquals("[1, 30, 30, 0]", Arrays.toString(NetStats.sinceReset().blockEntities().get("chest")));
    }

    @Test
    void threadsWithoutAServerConnectionCountNothing() throws Exception {
        Thread t = new Thread(() -> {
            ThreadStats.payload(new ResourceLocation("some", "client"));
            ThreadStats.beginBlockEntity(0);
            ThreadStats.endBlockEntity("chest", 5);
        });
        t.start();
        t.join();
        assertTrue(NetStats.sinceReset().blockEntities().isEmpty());
    }

    /** Reading while another thread counts never stops it, never goes backwards, and misses nothing in the end. */
    @Test
    void countsAreExactWithAReaderAndAReset() throws Exception {
        int packets = 2_000_000;
        Thread netty = new Thread(() -> {
            ConnectionStats stats = new ConnectionStats();
            for (int i = 0; i < packets; i++) {
                stats.encoded(PLAY, 9, 9);
                stats.framed(10);
            }
        });
        netty.start();
        long before = 0;
        while (netty.isAlive()) {
            long now = sent(9)[ThreadStats.COUNT];
            assertTrue(now >= before);
            before = now;
        }
        netty.join();
        assertEquals("[" + packets + ", " + packets * 10L + ", " + packets * 11L + ", 0]", Arrays.toString(sent(9)));
        NetStats.reset();
        assertEquals("[0, 0, 0, 0]", Arrays.toString(sent(9)));
    }

    private static void receive(ConnectionStats stats, int packets, int bytes) {
        for (int i = 0; i < packets; i++) {
            stats.decoded(PLAY, 20, bytes);
        }
    }

    @Test
    void ratesArePerSecondOfPlay() {
        ConnectionStats stats = new ConnectionStats();
        receive(stats, 500, 10);
        stats.second(false, 0); // still logging in
        receive(stats, 500, 10);
        stats.second(true, SECOND); // the login ended somewhere in here
        assertEquals(0, NetStats.PACKET_RATES.total());
        receive(stats, 40, 10);
        stats.second(true, 2 * SECOND);
        assertEquals(40, NetStats.PACKET_RATES.max());
        assertEquals(400, NetStats.BYTE_RATES.max());
        receive(stats, 30, 10);
        stats.second(true, 2 * SECOND + SECOND / 10); // a server that catches up: not a second yet
        assertEquals(1, NetStats.PACKET_RATES.total());
        receive(stats, 30, 10);
        stats.second(true, 4 * SECOND);
        assertEquals(2, NetStats.PACKET_RATES.total());
        assertEquals(31, NetStats.PACKET_RATES.percentile(0.5)); // 60 in two seconds; 30 and 31 are one step
        assertEquals(40, stats.packetRatePeak());
    }

    @Test
    void waitingBytesAreSeen() {
        EmbeddedChannel ch = new EmbeddedChannel();
        ConnectionStats stats = new ConnectionStats();
        ch.attr(Connection.ATTRIBUTE_PROTOCOL).set(ConnectionProtocol.PLAY);
        ch.write(Unpooled.buffer().writeZero(5_000));
        stats.tick(ch);
        long waiting = stats.waiting();
        assertTrue(waiting >= 5_000 && waiting < 5_200, waiting + " bytes"); // Netty adds what the entry takes itself
        ch.flush();
        stats.tick(ch);
        assertEquals(0, stats.waiting());
        assertEquals(waiting, stats.waitingPeak());
        assertEquals(waiting, NetStats.waitingPeak());
        NetStats.reset();
        stats.tick(ch);
        assertEquals(0, stats.waitingPeak());
        ch.finishAndReleaseAll();
        stats.tick(ch); // closed: there is no buffer any more
        assertEquals(0, stats.waiting());
    }

    @Test
    void percentilesAreCloseAndNeverTooLow() {
        for (long v : new long[] {0, 1, 15, 16, 17, 18, 31, 32, 1000, 1L << 40, Long.MAX_VALUE}) {
            long top = RateHistogram.top(RateHistogram.bucket(v));
            assertTrue(top >= v && top - v <= v / 8, v + " became " + top);
        }
        Random random = new Random(5);
        RateHistogram rates = new RateHistogram();
        long[] values = new long[20_000];
        for (int i = 0; i < values.length; i++) {
            values[i] = (long) Math.exp(random.nextDouble() * 14);
            rates.add(values[i]);
        }
        Arrays.sort(values);
        for (double share : new double[] {0.5, 0.99, 0.9999, 1}) {
            long exact = values[(int) Math.ceil(values.length * share) - 1];
            long got = rates.percentile(share);
            assertTrue(got >= exact && got <= exact * 1.125, share + ": " + got + " instead of " + exact);
        }
        assertEquals(values[values.length - 1], rates.percentile(1));
        rates.clear();
        assertEquals("0 0 0", rates.percentile(0.5) + " " + rates.max() + " " + rates.total());
    }

    /** Every kind of packet has a place and a name of its own. */
    @Test
    void everyPacketHasAName() {
        for (boolean sent : new boolean[] {true, false}) {
            Set<String> names = new HashSet<>();
            Set<Integer> slots = new HashSet<>();
            int packets = 0;
            for (ConnectionProtocol protocol : ConnectionProtocol.values()) {
                for (var e : protocol.getPacketsByIds(sent ? PacketFlow.CLIENTBOUND : PacketFlow.SERVERBOUND).int2ObjectEntrySet()) {
                    packets++;
                    assertTrue(e.getIntKey() < ThreadStats.IDS - 1, "id " + e.getIntKey());
                    slots.add(ThreadStats.slot(protocol.getId(), sent, e.getIntKey()));
                    names.add(StatsReport.name(protocol, e.getIntKey(), e.getValue()));
                }
            }
            assertEquals(packets, slots.size());
            assertEquals(packets, names.size());
            assertTrue(names.contains(sent ? "MoveEntity.Pos" : "MovePlayer.Pos"), names.toString());
            assertTrue(names.contains("login Hello"), names.toString());
        }
        assertEquals(ThreadStats.slot(PLAY, true, 127), ThreadStats.slot(PLAY, true, 100_000));
    }

    @Test
    void theTableShowsTheLargestTen() {
        ConnectionStats stats = new ConnectionStats();
        for (int id = 0; id < 14; id++) {
            stats.encoded(PLAY, id, 199);
            stats.framed(100 + id);
        }
        List<String> lines = StatsReport.packets(NetStats.sinceReset(), true, true);
        assertEquals(12, lines.size());
        assertEquals("Sent packets, most bytes on the wire first:", lines.get(0));
        assertTrue(lines.get(1).endsWith(": 1 packets, 200 B, 114 B on the wire (7.6 % of all)"), lines.get(1));
        assertEquals("  and 4 more", lines.get(11));
        assertTrue(StatsReport.packets(NetStats.sinceReset(), true, false).get(1).contains("200 B (7.1 % of all)"));
    }

    @Test
    void numbersAreReadable() {
        assertEquals("1023 B, 1.0 KiB, 1.5 MiB, 2.0 GiB", String.join(", ", StatsReport.bytes(1023), StatsReport.bytes(1024), StatsReport.bytes(3 << 19), StatsReport.bytes(2L << 30)));
        assertEquals("59 s, 1 min 0 s, 2 h 5 min", String.join(", ", StatsReport.duration(59), StatsReport.duration(60), StatsReport.duration(7_530)));
        assertEquals("0.3 ms, 1.5 s", StatsReport.seconds(300_000) + ", " + StatsReport.seconds(1_500_000_000L));
        assertEquals("nothing measured yet", StatsReport.rates(new RateHistogram(), true));
        assertEquals("0 %", StatsReport.percent(5, 0));
    }
}
