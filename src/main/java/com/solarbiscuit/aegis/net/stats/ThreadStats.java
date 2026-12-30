package com.solarbiscuit.aegis.net.stats;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongArray;

import io.netty.util.concurrent.FastThreadLocal;
import net.minecraft.resources.ResourceLocation;

/**
 * The counters of one Netty thread. Only that thread writes them, so counting needs no atomic operation and touches no memory of
 * another thread. Other threads may read them at any time and see numbers that are a moment old.
 */
public final class ThreadStats {
    /** What is counted for a kind of packet: how many, bytes before compression, bytes sent or received, time from encoder to framing. */
    static final int COUNT = 0;
    static final int RAW = 1;
    static final int WIRE = 2;
    static final int NANOS = 3;
    static final int FIELDS = 4;
    /** For block entities, in the place of {@link #WIRE}: the largest one. */
    static final int MAX = 2;

    /** Vanilla has at most 111 kinds in one protocol and direction. Whatever a mod adds above this counts as the last one. */
    static final int IDS = 128;
    /** Four protocols, two directions. */
    static final int SLOTS = 8 * IDS;
    /** A frame that did not come from Minecraft's packet encoder. The handshake has no packets in this direction. */
    static final int UNKNOWN = slot(-1, true, IDS - 1);

    /** Clients choose the names of the channels they send on. */
    private static final int MAX_NAMES = 256;
    private static final int MAX_NAME_LENGTH = 128;
    static final String OTHER = "(others)";

    private static final FastThreadLocal<ThreadStats> CURRENT = new FastThreadLocal<>() {
        @Override
        protected ThreadStats initialValue() {
            return NetStats.register(new ThreadStats());
        }
    };

    final long threadId = Thread.currentThread().getId();
    final AtomicLongArray packets = new AtomicLongArray(SLOTS * FIELDS);
    final Map<Object, AtomicLongArray> sentChannels = new ConcurrentHashMap<>();
    final Map<Object, AtomicLongArray> receivedChannels = new ConcurrentHashMap<>();
    final Map<Object, AtomicLongArray> blockEntities = new ConcurrentHashMap<>();

    /** The channel of the mod packet that is being written or read; its packet is counted right after. */
    private ResourceLocation payload;
    private int blockEntityStart;

    private ThreadStats() {
    }

    static ThreadStats current() {
        return CURRENT.get();
    }

    /** A mod packet writes or reads itself on this thread. Does nothing on threads without a server connection. */
    public static void payload(ResourceLocation channel) {
        ThreadStats stats = CURRENT.getIfExists();
        if (stats != null) {
            stats.payload = channel;
        }
    }

    /** A block entity is about to be written into a chunk packet on this thread. */
    public static void beginBlockEntity(int writerIndex) {
        ThreadStats stats = CURRENT.getIfExists();
        if (stats != null) {
            stats.blockEntityStart = writerIndex;
        }
    }

    /** It has been written. */
    public static void endBlockEntity(Object type, int writerIndex) {
        ThreadStats stats = CURRENT.getIfExists();
        if (stats != null) {
            int bytes = writerIndex - stats.blockEntityStart;
            AtomicLongArray counts = counts(stats.blockEntities, type);
            add(counts, COUNT, 1);
            add(counts, RAW, bytes);
            if (bytes > counts.getPlain(MAX)) {
                counts.setOpaque(MAX, bytes);
            }
        }
    }

    /** The counters of the channel that {@link #payload} named, or null if this is not a mod packet. */
    AtomicLongArray takeChannel(boolean sent) {
        ResourceLocation name = this.payload;
        if (name == null) {
            return null;
        }
        this.payload = null;
        Map<Object, AtomicLongArray> channels = sent ? this.sentChannels : this.receivedChannels;
        AtomicLongArray counts = channels.get(name);
        if (counts != null) {
            return counts;
        }
        boolean room = channels.size() < MAX_NAMES && name.getNamespace().length() + name.getPath().length() <= MAX_NAME_LENGTH;
        return counts(channels, room ? name : OTHER);
    }

    private static AtomicLongArray counts(Map<Object, AtomicLongArray> map, Object key) {
        AtomicLongArray counts = map.get(key);
        if (counts == null) {
            counts = new AtomicLongArray(FIELDS);
            map.put(key, counts);
        }
        return counts;
    }

    /** Where the counters of a kind of packet start. */
    static int slot(int protocol, boolean sent, int id) {
        return ((protocol + 1 & 3) << 1 | (sent ? 1 : 0)) * IDS * FIELDS + Math.min(id & Integer.MAX_VALUE, IDS - 1) * FIELDS;
    }

    /** Only for the one thread that writes. */
    static void add(AtomicLongArray counts, int index, long amount) {
        counts.setOpaque(index, counts.getPlain(index) + amount);
    }
}
