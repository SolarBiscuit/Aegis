package com.solarbiscuit.aegis.net.stats;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.solarbiscuit.aegis.Features;
import com.solarbiscuit.aegis.net.NativeSupport;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.entity.BlockEntityType;

/** The lines of {@code /aegis stats}. Server thread. */
public final class StatsReport {
    private static final int LINES = 10;

    /** Implemented by Connection through a mixin; null for connections that are not counted (a client's, and singleplayer's). */
    public interface Holder {
        ConnectionStats aegis$stats();
    }

    private StatsReport() {
    }

    public static List<String> overview(Collection<ServerPlayer> players) {
        NetStats.Snapshot s = NetStats.sinceReset();
        List<String> lines = new ArrayList<>();
        lines.add("Network statistics of the last " + duration(NetStats.seconds()));
        lines.add("Sent: " + totals(s, true, Features.framingIsOurs()));
        lines.add("Received: " + totals(s, false, Features.FRAME_DECODER));
        if (Features.framingIsOurs()) {
            long nanos = s.total(true, ThreadStats.NANOS);
            lines.add("Compressing: " + seconds(nanos) + (s.cpuNanos() > 0 ? ", " + percent(nanos, s.cpuNanos()) + " of the network threads' CPU time" : ""));
        } else {
            lines.add("Another mod does the framing, so the bytes on the wire and the time for compressing are not known.");
        }
        long waiting = players.stream().map(StatsReport::of).mapToLong(c -> c == null ? 0 : c.waiting()).sum();
        lines.add("Waiting to be sent: " + bytes(waiting) + " now, at most " + bytes(NetStats.waitingPeak()) + " for one connection");
        lines.add("Packets from one client per second: " + rates(NetStats.PACKET_RATES, false));
        lines.add("Bytes from one client per second: " + rates(NetStats.BYTE_RATES, true));
        if (Features.COMPRESSION) {
            lines.add("Native contexts: " + NativeSupport.describeContexts());
        }
        lines.add("More: /aegis stats sent, received, channels, blockentities, players, reset");
        return lines;
    }

    private static String totals(NetStats.Snapshot s, boolean sent, boolean wireKnown) {
        long raw = s.total(sent, ThreadStats.RAW);
        long wire = s.total(sent, ThreadStats.WIRE);
        return count(s.total(sent, ThreadStats.COUNT)) + " packets, " + bytes(raw)
                + (wireKnown ? ", " + bytes(wire) + " on the wire (" + percent(wire, raw) + ")" : "");
    }

    static String rates(RateHistogram rates, boolean bytes) {
        if (rates.total() == 0) {
            return "nothing measured yet";
        }
        return "half of the time up to " + rate(rates.percentile(0.5), bytes) + ", 99 % up to " + rate(rates.percentile(0.99), bytes) + ", 99.99 % up to "
                + rate(rates.percentile(0.9999), bytes) + ", at most " + rate(rates.max(), bytes) + " (" + count(rates.total()) + " seconds of play)";
    }

    private static String rate(long value, boolean bytes) {
        return bytes ? bytes(value) : count(value);
    }

    /** Kinds of packets, the most bytes on the wire first. */
    public static List<String> packets(boolean sent) {
        return packets(NetStats.sinceReset(), sent, sent ? Features.framingIsOurs() : Features.FRAME_DECODER);
    }

    static List<String> packets(NetStats.Snapshot s, boolean sent, boolean wireKnown) {
        Map<String, long[]> kinds = new HashMap<>();
        for (ConnectionProtocol protocol : ConnectionProtocol.values()) {
            var classes = protocol.getPacketsByIds(sent ? PacketFlow.CLIENTBOUND : PacketFlow.SERVERBOUND);
            for (int id = 0; id < ThreadStats.IDS; id++) {
                long[] counts = new long[ThreadStats.FIELDS];
                System.arraycopy(s.packets(), ThreadStats.slot(protocol.getId(), sent, id), counts, 0, counts.length);
                if (counts[ThreadStats.COUNT] > 0 || counts[ThreadStats.WIRE] > 0) {
                    kinds.put(name(protocol, id, classes.get(id)), counts);
                }
            }
        }
        return table((sent ? "Sent" : "Received") + " packets", kinds, wireKnown);
    }

    /** "MoveEntity.Pos" for ClientboundMoveEntityPacket.Pos, "login CustomQuery" outside of the game itself. */
    static String name(ConnectionProtocol protocol, int id, Class<? extends Packet<?>> type) {
        if (type == null) {
            return protocol == ConnectionProtocol.HANDSHAKING ? "(not Minecraft's)" : protocol.name().toLowerCase(Locale.ROOT) + " " + id;
        }
        String name = type.getName();
        name = name.substring(name.lastIndexOf('.') + 1).replaceFirst("^(Clientbound|Serverbound)", "").replaceFirst("Packet(?=\\$|$)", "").replace('$', '.');
        return protocol == ConnectionProtocol.PLAY ? name : protocol.name().toLowerCase(Locale.ROOT) + " " + name;
    }

    /** Mods' packets by channel, both directions. */
    public static List<String> channels() {
        NetStats.Snapshot s = NetStats.sinceReset();
        List<String> lines = new ArrayList<>(table("Sent on mods' channels", names(s.sentChannels()), Features.framingIsOurs()));
        lines.addAll(table("Received on mods' channels", names(s.receivedChannels()), Features.FRAME_DECODER));
        return lines;
    }

    private static Map<String, long[]> names(Map<Object, long[]> counts) {
        Map<String, long[]> named = new HashMap<>();
        counts.forEach((key, value) -> named.put(key.toString(), value));
        return named;
    }

    private static List<String> table(String title, Map<String, long[]> kinds, boolean wireKnown) {
        int order = wireKnown ? ThreadStats.WIRE : ThreadStats.RAW;
        long all = kinds.values().stream().mapToLong(c -> c[order]).sum();
        return list(title + (wireKnown ? ", most bytes on the wire first:" : ", most bytes first:"), kinds, order, c -> count(c[ThreadStats.COUNT]) + " packets, "
                + bytes(c[ThreadStats.RAW]) + (wireKnown ? ", " + bytes(c[ThreadStats.WIRE]) + " on the wire" : "") + " (" + percent(c[order], all) + " of all)"
                + (c[ThreadStats.NANOS] >= 100_000 ? ", compressing " + seconds(c[ThreadStats.NANOS]) : ""));
    }

    /** Block entities in the chunks that were sent. */
    public static List<String> blockEntities() {
        Map<String, long[]> named = new HashMap<>();
        NetStats.sinceReset().blockEntities().forEach((key, value) -> {
            var id = key instanceof BlockEntityType<?> type ? BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type) : null;
            named.put(id == null ? key.toString() : id.toString(), value);
        });
        return list("Block entities in sent chunks, most bytes first (before compression):", named, ThreadStats.RAW,
                c -> count(c[ThreadStats.COUNT]) + " sent, " + bytes(c[ThreadStats.RAW]) + ", the largest " + bytes(c[ThreadStats.MAX]));
    }

    private static List<String> list(String title, Map<String, long[]> kinds, int order, java.util.function.Function<long[], String> text) {
        List<String> lines = new ArrayList<>();
        lines.add(title);
        kinds.entrySet().stream().sorted(Comparator.comparingLong((Map.Entry<String, long[]> e) -> -e.getValue()[order]).thenComparing(Map.Entry::getKey)).limit(LINES)
                .forEach(e -> lines.add("  " + e.getKey() + ": " + text.apply(e.getValue())));
        if (kinds.isEmpty()) {
            lines.add("  none yet");
        } else if (kinds.size() > LINES) {
            lines.add("  and " + (kinds.size() - LINES) + " more");
        }
        return lines;
    }

    /** The players' connections, the most waiting data first. */
    public static List<String> players(Collection<ServerPlayer> players) {
        List<String> lines = new ArrayList<>();
        lines.add("Players, the most waiting data first:");
        players.stream().filter(p -> of(p) != null).sorted(Comparator.comparingLong(p -> -of(p).waitingPeak())).limit(LINES).forEach(p -> {
            ConnectionStats c = of(p);
            lines.add("  " + p.getGameProfile().getName() + ": " + bytes(c.waiting()) + " waiting, at most " + bytes(c.waitingPeak()) + "; sent " + bytes(c.sentWire())
                    + "; received " + count(c.receivedPackets()) + " packets, at most " + count(c.packetRatePeak()) + " per second; ping " + p.latency + " ms");
        });
        if (lines.size() == 1) {
            lines.add("  none");
        } else if (players.size() > LINES) {
            lines.add("  and " + (players.size() - LINES) + " more");
        }
        return lines;
    }

    private static ConnectionStats of(ServerPlayer player) {
        return player.connection != null && (Object) player.connection.connection instanceof Holder holder ? holder.aegis$stats() : null;
    }

    static String count(long n) {
        return String.format(Locale.ROOT, "%,d", n);
    }

    static String bytes(long n) {
        if (n < 1024) {
            return n + " B";
        }
        double value = n;
        String unit = "";
        for (String next : new String[] {"KiB", "MiB", "GiB", "TiB"}) {
            if (value < 1024) {
                break;
            }
            value /= 1024;
            unit = next;
        }
        return String.format(Locale.ROOT, "%.1f %s", value, unit);
    }

    static String seconds(long nanos) {
        return nanos < 1_000_000_000L ? String.format(Locale.ROOT, "%.1f ms", nanos / 1e6) : String.format(Locale.ROOT, "%.1f s", nanos / 1e9);
    }

    static String percent(long part, long whole) {
        return whole <= 0 ? "0 %" : String.format(Locale.ROOT, "%.1f %%", 100.0 * part / whole);
    }

    static String duration(long seconds) {
        long minutes = seconds / 60;
        return minutes == 0 ? seconds + " s" : minutes < 60 ? minutes + " min " + seconds % 60 + " s" : minutes / 60 + " h " + minutes % 60 + " min";
    }
}
