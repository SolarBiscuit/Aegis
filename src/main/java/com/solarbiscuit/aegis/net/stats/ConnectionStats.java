package com.solarbiscuit.aegis.net.stats;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicLongArray;

import io.github.solarbiscuit.aegis.netty.codec.VarInts;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundBuffer;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;

/**
 * Counts the packets of one server connection. The handlers of its pipeline call it on the Netty thread, and {@code Connection.tick}
 * once per tick on the server thread.
 * <p>
 * A packet passes the encoder, the compression and the framing in one go, so what the encoder knows (the kind) and what the framing
 * knows (the bytes that are sent) belong together without being passed along. The time between the two is the time for compressing.
 */
public final class ConnectionStats {
    /** A handler that counts. */
    public interface User {
        void aegis$count(ConnectionStats stats);
    }

    /** Reading the clock twice costs about 50 ns, so of the smaller packets only one in {@link #SAMPLE} is timed and counts for all. */
    private static final int ALWAYS_TIMED = 8192;
    private static final int SOMETIMES_TIMED = 256;
    private static final int SAMPLE = 8;

    // Written by the Netty thread alone and read by the server thread; see ThreadStats.add.
    private static final VarHandle SENT_WIRE = field("sentWire");
    private static final VarHandle RECEIVED_PACKETS = field("receivedPackets");
    private static final VarHandle RECEIVED_RAW = field("receivedRaw");

    private static final int WINDOW_TICKS = 20;
    /** A server that catches up runs 20 ticks in less than a second. */
    private static final long WINDOW_NANOS = 950_000_000L;

    // The Netty thread's side.
    private final ThreadStats thread;
    private final AtomicLongArray packets;
    private long sentWire;
    private long receivedPackets;
    private long receivedRaw;
    private int slot = ThreadStats.UNKNOWN;
    private AtomicLongArray channel;
    private int untimed;
    private int weight;
    private long started;
    private int frame;

    // The server thread's side.
    private int generation = NetStats.generation();
    private long waiting;
    private long waitingPeak;
    private int ticks;
    private boolean measuring;
    private long windowStart;
    private long windowPackets;
    private long windowRaw;
    private long packetRatePeak;

    private static VarHandle field(String name) {
        try {
            return MethodHandles.lookup().findVarHandle(ConnectionStats.class, name, long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** To be called on the connection's Netty thread. */
    public ConnectionStats() {
        this.thread = ThreadStats.current();
        this.packets = this.thread.packets;
    }

    /** Minecraft has encoded a packet, and it goes on to the compression. */
    public void encoded(int protocol, int id, int size) {
        int slot = ThreadStats.slot(protocol, true, id);
        int raw = size + VarInts.size(id);
        this.slot = slot;
        ThreadStats.add(this.packets, slot + ThreadStats.COUNT, 1);
        ThreadStats.add(this.packets, slot + ThreadStats.RAW, raw);
        AtomicLongArray channel = this.channel = this.thread.takeChannel(true);
        if (channel != null) {
            ThreadStats.add(channel, ThreadStats.COUNT, 1);
            ThreadStats.add(channel, ThreadStats.RAW, raw);
        }
        if (raw >= SOMETIMES_TIMED) {
            startTimer(raw);
        } else {
            this.weight = 0;
        }
    }

    private void startTimer(int raw) {
        if (raw >= ALWAYS_TIMED) {
            this.weight = 1;
        } else if (++this.untimed == SAMPLE) {
            this.untimed = 0;
            this.weight = SAMPLE;
        } else {
            this.weight = 0;
            return;
        }
        this.started = System.nanoTime();
    }

    /** The packet arrives at the framing. */
    public void framed(int length) {
        int slot = this.slot;
        AtomicLongArray channel = this.channel;
        int wire = length + VarInts.size(length);
        ThreadStats.add(this.packets, slot + ThreadStats.WIRE, wire);
        SENT_WIRE.setOpaque(this, this.sentWire + wire);
        if (channel != null) {
            ThreadStats.add(channel, ThreadStats.WIRE, wire);
        }
        if (this.weight != 0) {
            long nanos = (System.nanoTime() - this.started) * this.weight;
            this.weight = 0;
            ThreadStats.add(this.packets, slot + ThreadStats.NANOS, nanos);
            if (channel != null) {
                ThreadStats.add(channel, ThreadStats.NANOS, nanos);
            }
        }
        this.slot = ThreadStats.UNKNOWN;
        this.channel = null;
    }

    /** A frame has arrived and goes on to decompression. */
    public void frameReceived(int length) {
        this.frame = length + VarInts.size(length);
    }

    /** Minecraft has decoded the packet in it. */
    public void decoded(int protocol, int id, int raw) {
        int slot = ThreadStats.slot(protocol, false, id);
        int wire = this.frame;
        this.frame = 0;
        ThreadStats.add(this.packets, slot + ThreadStats.COUNT, 1);
        ThreadStats.add(this.packets, slot + ThreadStats.RAW, raw);
        ThreadStats.add(this.packets, slot + ThreadStats.WIRE, wire);
        RECEIVED_PACKETS.setOpaque(this, this.receivedPackets + 1);
        RECEIVED_RAW.setOpaque(this, this.receivedRaw + raw);
        AtomicLongArray channel = this.thread.takeChannel(false);
        if (channel != null) {
            ThreadStats.add(channel, ThreadStats.COUNT, 1);
            ThreadStats.add(channel, ThreadStats.RAW, raw);
            ThreadStats.add(channel, ThreadStats.WIRE, wire);
        }
    }

    /** Server thread, once per tick: what waits to be sent, and once per second what the client has sent. */
    public void tick(Channel channel) {
        if (this.generation != NetStats.generation()) {
            this.generation = NetStats.generation();
            this.waitingPeak = this.packetRatePeak = 0;
        }
        ChannelOutboundBuffer buffer = channel.unsafe().outboundBuffer(); // null once it is closed
        this.waiting = buffer == null ? 0 : buffer.totalPendingWriteBytes();
        if (this.waiting > this.waitingPeak) {
            this.waitingPeak = this.waiting;
            NetStats.waiting(this.waiting);
        }
        if (++this.ticks >= WINDOW_TICKS) {
            second(channel.attr(Connection.ATTRIBUTE_PROTOCOL).get() == ConnectionProtocol.PLAY, System.nanoTime());
        }
    }

    /** Only while playing, and from the second look on: what a client sends during the login says nothing about play. */
    void second(boolean playing, long now) {
        long nanos = now - this.windowStart;
        if (this.measuring && playing && nanos < WINDOW_NANOS) {
            return;
        }
        long packets = receivedPackets();
        long raw = (long) RECEIVED_RAW.getOpaque(this);
        if (this.measuring && playing) {
            long rate = perSecond(packets - this.windowPackets, nanos);
            this.packetRatePeak = Math.max(this.packetRatePeak, rate);
            NetStats.PACKET_RATES.add(rate);
            NetStats.BYTE_RATES.add(perSecond(raw - this.windowRaw, nanos));
        }
        this.measuring = playing;
        this.windowStart = now;
        this.windowPackets = packets;
        this.windowRaw = raw;
        this.ticks = 0;
    }

    private static long perSecond(long amount, long nanos) {
        return Math.round(amount * 1e9 / nanos);
    }

    /** Bytes sent since the connection was opened. */
    public long sentWire() {
        return (long) SENT_WIRE.getOpaque(this);
    }

    /** Packets received since the connection was opened. */
    public long receivedPackets() {
        return (long) RECEIVED_PACKETS.getOpaque(this);
    }

    /** Bytes that wait to be sent, as of the last tick. Server thread. */
    public long waiting() {
        return this.waiting;
    }

    /** The most bytes that were waiting at the end of a tick. Server thread. */
    public long waitingPeak() {
        return this.waitingPeak;
    }

    /** The most packets that the client has sent in a second. Server thread. */
    public long packetRatePeak() {
        return this.packetRatePeak;
    }
}
