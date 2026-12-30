package com.solarbiscuit.aegis.net.stats;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Function;

/**
 * What {@code /aegis stats} shows: the counters of all Netty threads together, and what the server thread measures once per second.
 * <p>
 * Nobody but its own thread may write a counter, so a reset only remembers how far the counters were. All methods except
 * {@link #register} are for the server thread.
 */
public final class NetStats {
    static final RateHistogram PACKET_RATES = new RateHistogram();
    static final RateHistogram BYTE_RATES = new RateHistogram();
    /** Netty's threads live as long as the game, and so do their counters (33 KB each). */
    private static final List<ThreadStats> THREADS = new CopyOnWriteArrayList<>();

    private static Snapshot start = Snapshot.EMPTY;
    private static long startNanos = System.nanoTime();
    private static long waitingPeak;
    private static int generation;

    private NetStats() {
    }

    static ThreadStats register(ThreadStats stats) {
        THREADS.add(stats);
        return stats;
    }

    static int generation() {
        return generation;
    }

    static void waiting(long bytes) {
        waitingPeak = Math.max(waitingPeak, bytes);
    }

    static long waitingPeak() {
        return waitingPeak;
    }

    static long seconds() {
        return (System.nanoTime() - startNanos) / 1_000_000_000L;
    }

    /** Starts to count again at 0. */
    public static void reset() {
        start = Snapshot.take();
        startNanos = System.nanoTime();
        waitingPeak = 0;
        generation++;
        PACKET_RATES.clear();
        BYTE_RATES.clear();
        for (ThreadStats thread : THREADS) {
            // The one thing that cannot be subtracted. If its thread writes at this very moment, a maximum may stay.
            thread.blockEntities.values().forEach(counts -> counts.setOpaque(ThreadStats.MAX, 0));
        }
    }

    /** Everything counted since the last reset. */
    static Snapshot sinceReset() {
        return Snapshot.take().minus(start);
    }

    /** The sum over all threads at one moment. */
    record Snapshot(long[] packets, Map<Object, long[]> sentChannels, Map<Object, long[]> receivedChannels, Map<Object, long[]> blockEntities, long cpuNanos) {
        static final Snapshot EMPTY = new Snapshot(new long[ThreadStats.SLOTS * ThreadStats.FIELDS], Map.of(), Map.of(), Map.of(), 0);

        static Snapshot take() {
            long[] packets = new long[ThreadStats.SLOTS * ThreadStats.FIELDS];
            for (ThreadStats thread : THREADS) {
                for (int i = 0; i < packets.length; i++) {
                    packets[i] += thread.packets.getOpaque(i);
                }
            }
            return new Snapshot(packets, sum(t -> t.sentChannels, false), sum(t -> t.receivedChannels, false), sum(t -> t.blockEntities, true), cpuTime());
        }

        private static Map<Object, long[]> sum(Function<ThreadStats, Map<Object, AtomicLongArray>> which, boolean hasMax) {
            Map<Object, long[]> sums = new HashMap<>();
            for (ThreadStats thread : THREADS) {
                which.apply(thread).forEach((key, counts) -> {
                    long[] sum = sums.computeIfAbsent(key, k -> new long[ThreadStats.FIELDS]);
                    for (int i = 0; i < sum.length; i++) {
                        long value = counts.getOpaque(i);
                        sum[i] = hasMax && i == ThreadStats.MAX ? Math.max(sum[i], value) : sum[i] + value;
                    }
                });
            }
            return sums;
        }

        /** What the Netty threads have used, or -1 if this Java does not tell. */
        private static long cpuTime() {
            ThreadMXBean threads = ManagementFactory.getThreadMXBean();
            if (!threads.isThreadCpuTimeSupported() || !threads.isThreadCpuTimeEnabled()) {
                return -1;
            }
            long sum = 0;
            for (ThreadStats thread : THREADS) {
                sum += Math.max(0, threads.getThreadCpuTime(thread.threadId)); // -1 for a thread that has ended
            }
            return sum;
        }

        Snapshot minus(Snapshot earlier) {
            long[] packets = this.packets.clone();
            for (int i = 0; i < packets.length; i++) {
                packets[i] -= earlier.packets[i];
            }
            return new Snapshot(packets, minus(this.sentChannels, earlier.sentChannels, false), minus(this.receivedChannels, earlier.receivedChannels, false),
                    minus(this.blockEntities, earlier.blockEntities, true), this.cpuNanos < 0 ? -1 : Math.max(0, this.cpuNanos - earlier.cpuNanos));
        }

        private static Map<Object, long[]> minus(Map<Object, long[]> now, Map<Object, long[]> earlier, boolean hasMax) {
            Map<Object, long[]> left = new HashMap<>();
            now.forEach((key, counts) -> {
                long[] before = earlier.get(key);
                long[] difference = counts.clone();
                for (int i = 0; before != null && i < difference.length; i++) {
                    difference[i] -= hasMax && i == ThreadStats.MAX ? 0 : before[i];
                }
                if (difference[ThreadStats.COUNT] > 0) {
                    left.put(key, difference);
                }
            });
            return left;
        }

        long total(boolean sent, int field) {
            long sum = 0;
            for (int protocol = -1; protocol < 3; protocol++) {
                for (int id = 0; id < ThreadStats.IDS; id++) {
                    sum += this.packets[ThreadStats.slot(protocol, sent, id) + field];
                }
            }
            return sum;
        }
    }
}
