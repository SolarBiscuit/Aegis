package com.solarbiscuit.aegis.server;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

/**
 * Picks a few entries out of a fastutil {@code Int2ObjectOpenHashMap} in the order the map itself would iterate them,
 * without iterating the whole map.
 * <p>
 * Vanilla code that loops over a hash map (ChunkMap's tracked entities) sends packets in the map's iteration order. A
 * shortcut that only looks at some of the entries must keep that order, or the packets still match vanilla's but go out
 * in a different order. fastutil's iterator walks the table from the last slot down to the first, after the null key
 * (stored past the end, in slot {@code n}). So the entries are sorted by their slot, which is found the same way the map
 * finds a key: start at {@code mix(key) & mask} and probe linearly. O(k log k) for k keys, independent of the map size.
 * <p>
 * Reads the map's table through VarHandles (fastutil is an automatic module, so its packages are open). If that is not
 * possible, or the map is not exactly an {@code Int2ObjectOpenHashMap}, {@link #subset} returns null and the caller uses
 * the whole map.
 */
public final class VanillaOrder {
    private static final Logger LOGGER = LogManager.getLogger("Aegis");
    private static final VarHandle KEY;
    private static final VarHandle VALUE;
    private static final VarHandle MASK;
    private static final VarHandle N;
    private static final VarHandle CONTAINS_NULL_KEY;
    private static final boolean AVAILABLE;

    static {
        VarHandle key = null;
        VarHandle value = null;
        VarHandle mask = null;
        VarHandle n = null;
        VarHandle containsNull = null;
        boolean ok = false;
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(Int2ObjectOpenHashMap.class, MethodHandles.lookup());
            key = lookup.findVarHandle(Int2ObjectOpenHashMap.class, "key", int[].class);
            value = lookup.findVarHandle(Int2ObjectOpenHashMap.class, "value", Object[].class);
            mask = lookup.findVarHandle(Int2ObjectOpenHashMap.class, "mask", int.class);
            n = lookup.findVarHandle(Int2ObjectOpenHashMap.class, "n", int.class);
            containsNull = lookup.findVarHandle(Int2ObjectOpenHashMap.class, "containsNullKey", boolean.class);
            ok = true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.warn("Cannot read fastutil's hash table ({}); the chunk entity lookup falls back to vanilla's full scan", e.toString());
        }
        KEY = key;
        VALUE = value;
        MASK = mask;
        N = n;
        CONTAINS_NULL_KEY = containsNull;
        AVAILABLE = ok;
    }

    private VanillaOrder() {
    }

    public static boolean available() {
        return AVAILABLE;
    }

    /**
     * The entries of {@code map} whose keys are among the first {@code count} of {@code keys}, in a map that iterates them
     * in exactly the order {@code map} would. Keys that are not in {@code map} are left out; duplicates count once.
     * Returns null if the order cannot be determined (not a plain {@code Int2ObjectOpenHashMap}, or its table is not
     * readable): the caller then has to iterate {@code map} itself.
     */
    @SuppressWarnings("unchecked")
    public static <V> Int2ObjectMap<V> subset(Int2ObjectMap<V> map, int[] keys, int count) {
        if (!AVAILABLE || map.getClass() != Int2ObjectOpenHashMap.class) {
            return null;
        }
        int[] table = (int[]) KEY.get(map);
        Object[] values = (Object[]) VALUE.get(map);
        int mask = (int) MASK.get(map);
        int n = (int) N.get(map);
        boolean containsNullKey = (boolean) CONTAINS_NULL_KEY.get(map);

        // slot << 32 | index into keys: sorting the longs sorts by slot without boxing.
        long[] order = new long[count];
        int found = 0;
        for (int i = 0; i < count; i++) {
            int k = keys[i];
            int slot = slotOf(table, mask, n, containsNullKey, k);
            if (slot >= 0) {
                order[found++] = ((long) slot << 32) | i;
            }
        }
        Arrays.sort(order, 0, found);
        Int2ObjectLinkedOpenHashMap<V> result = new Int2ObjectLinkedOpenHashMap<>(Math.max(found, 2));
        for (int j = found - 1; j >= 0; j--) { // descending slot = fastutil's iteration order
            int slot = (int) (order[j] >>> 32);
            int k = keys[(int) order[j]];
            if (!result.containsKey(k)) {
                result.put(k, (V) values[slot]);
            }
        }
        return result;
    }

    /** The table slot of {@code k}, {@code n} for the null key, or -1 if absent (fastutil's own probe). */
    static int slotOf(int[] table, int mask, int n, boolean containsNullKey, int k) {
        if (k == 0) {
            return containsNullKey ? n : -1;
        }
        int pos = HashCommon.mix(k) & mask;
        while (true) {
            int cur = table[pos];
            if (cur == 0) {
                return -1;
            }
            if (cur == k) {
                return pos;
            }
            pos = (pos + 1) & mask;
        }
    }
}
