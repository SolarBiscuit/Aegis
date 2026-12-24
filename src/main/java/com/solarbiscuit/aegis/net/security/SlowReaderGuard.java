package com.solarbiscuit.aegis.net.security;

import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.solarbiscuit.aegis.config.AegisConfig;
import com.solarbiscuit.aegis.net.Limits;

import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.util.AttributeKey;

/**
 * Closes a connection whose client no longer takes what the server sends. Netty keeps unsent data in memory without a
 * limit, and vanilla never looks at how much there is: until the keep-alive gave up (a minute with the default
 * settings), every chunk and entity packet for such a client piled up.
 * <p>
 * {@link #check} costs one volatile read per connection and tick. Only a connection with more than the soft cap waiting
 * is watched, once a second on its Netty thread, and closed when
 * <ul>
 * <li>not a single byte has left for {@code security.slowReaderStallSeconds}, or</li>
 * <li>more than the hard cap is waiting, even if the client still reads.</li>
 * </ul>
 * A slow client that keeps reading stays connected below the hard cap. Never a ban: slow lines are legitimate.
 */
public final class SlowReaderGuard implements Runnable {
    private static final AttributeKey<SlowReaderGuard> WATCHER = AttributeKey.valueOf("aegis_slow_reader");
    private static final long SAMPLE_MILLIS = 1000;

    private final Channel channel;
    private final long softCap;
    private final long hardCap;
    private final int stalledSamples;
    private final long sampleMillis;
    private final Consumer<String> onClose;

    // Netty thread only.
    private int head;
    private long progress;
    private int unchanged;

    private SlowReaderGuard(Channel channel, long softCap, long hardCap, int stalledSamples, long sampleMillis, Consumer<String> onClose) {
        this.channel = channel;
        this.softCap = softCap;
        this.hardCap = hardCap;
        this.stalledSamples = stalledSamples;
        this.sampleMillis = sampleMillis;
        this.onClose = onClose;
    }

    /** Server thread, once per connection and tick. */
    public static void check(Channel channel) {
        if (pendingBytes(channel) > AegisConfig.slowReaderSoftCap) {
            watch(channel, AegisConfig.slowReaderSoftCap,
                    hardCap(AegisConfig.slowReaderHardCap, AegisConfig.slowReaderSoftCap, Limits.clientbound()),
                    AegisConfig.slowReaderStallSeconds, SAMPLE_MILLIS, detail -> Security.slowReader(channel, detail));
        }
    }

    /** One packet of the largest allowed size must fit on top of the soft cap, or sending it would end the connection. */
    static long hardCap(long configured, long softCap, long largestPacket) {
        return Math.max(configured, softCap + largestPacket);
    }

    /** Bytes written to this connection that the socket has not taken yet. Both fields behind it are volatile: any thread. */
    public static long pendingBytes(Channel channel) {
        ChannelOutboundBuffer out = channel.unsafe().outboundBuffer();
        return out == null ? 0 : out.totalPendingWriteBytes(); // null once closed
    }

    public static boolean isWatching(Channel channel) {
        return channel.attr(WATCHER).get() != null;
    }

    static void watch(Channel channel, long softCap, long hardCap, int stalledSamples, long sampleMillis, Consumer<String> onClose) {
        if (isWatching(channel)) {
            return;
        }
        SlowReaderGuard guard = new SlowReaderGuard(channel, softCap, hardCap, stalledSamples, sampleMillis, onClose);
        if (channel.attr(WATCHER).compareAndSet(null, guard)) {
            channel.eventLoop().execute(guard);
        }
    }

    /** One sample. Schedules the next one itself, so a connection never has more than one waiting. */
    @Override
    public void run() {
        ChannelOutboundBuffer out = this.channel.unsafe().outboundBuffer();
        long pending = out == null ? 0 : out.totalPendingWriteBytes();
        if (pending <= this.softCap) {
            this.channel.attr(WATCHER).set(null); // caught up, or closed
            return;
        }
        if (pending > this.hardCap) {
            close(pending + " bytes waiting, limit " + this.hardCap);
            return;
        }
        // The packet the socket is working on, and how much of it is out. Only its identity is kept, not the packet.
        Object current = out.current();
        int head = System.identityHashCode(current);
        long progress = out.currentProgress();
        if (current == null || head != this.head || progress != this.progress) {
            this.head = head;
            this.progress = progress;
            this.unchanged = 0;
        } else if (++this.unchanged >= this.stalledSamples) {
            // Samples, not elapsed time: a Netty thread that was stuck itself could not have sent anything either.
            close("nothing taken for " + this.stalledSamples * this.sampleMillis / 1000 + " s, " + pending + " bytes waiting");
            return;
        }
        this.channel.eventLoop().schedule(this, this.sampleMillis, TimeUnit.MILLISECONDS);
    }

    private void close(String detail) {
        try {
            this.onClose.accept(detail);
        } finally {
            Security.abort(this.channel);
            this.channel.attr(WATCHER).set(null);
        }
    }
}
