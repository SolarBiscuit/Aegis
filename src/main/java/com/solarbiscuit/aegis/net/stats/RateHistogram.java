package com.solarbiscuit.aegis.net.stats;

import java.util.Arrays;

/**
 * How often which rate was seen, in steps of an eighth of a power of two: 16, 18, 20, ... 32, 36. A rate that is read back is at most
 * 12.5 % too high, and exact below 16. The largest one is always exact. For one thread.
 */
final class RateHistogram {
    private static final int EXACT = 16;

    private final long[] counts = new long[EXACT + (63 - 4) * 8];
    private long total;
    private long max;

    void add(long value) {
        long v = Math.max(0, value);
        this.counts[bucket(v)]++;
        this.total++;
        this.max = Math.max(this.max, v);
    }

    static int bucket(long v) {
        if (v < EXACT) {
            return (int) v;
        }
        int power = 63 - Long.numberOfLeadingZeros(v);
        return EXACT + (power - 4) * 8 + (int) (v >>> power - 3 & 7);
    }

    /** The largest value that falls into a bucket. */
    static long top(int bucket) {
        if (bucket < EXACT) {
            return bucket;
        }
        int power = (bucket - EXACT) / 8 + 4;
        long width = 1L << power - 3;
        return (1L << power) + ((bucket - EXACT) % 8 + 1) * width - 1;
    }

    /** The rate that {@code share} of all measurements do not exceed. */
    long percentile(double share) {
        long wanted = (long) Math.ceil(this.total * share);
        long seen = 0;
        for (int i = 0; i < this.counts.length; i++) {
            seen += this.counts[i];
            if (seen >= wanted && seen > 0) {
                return Math.min(top(i), this.max);
            }
        }
        return 0;
    }

    long total() {
        return this.total;
    }

    long max() {
        return this.max;
    }

    void clear() {
        Arrays.fill(this.counts, 0);
        this.total = this.max = 0;
    }
}
