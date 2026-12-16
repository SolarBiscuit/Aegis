package com.solarbiscuit.aegis.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import org.junit.jupiter.api.Test;

import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;

/**
 * The chunk entity lookup hands vanilla's loop a few entries of ChunkMap's tracker map; they must come out in the order
 * the full map iterates them, or the entity packets go out in a different order than vanilla's.
 */
class VanillaOrderTest {
    /** The keys of {@code full} that are in {@code wanted}, in {@code full}'s own iteration order (vanilla's loop). */
    private static List<Integer> filteredOrder(Int2ObjectMap<String> full, IntOpenHashSet wanted) {
        List<Integer> keys = new ArrayList<>();
        for (Int2ObjectMap.Entry<String> e : full.int2ObjectEntrySet()) {
            if (wanted.contains(e.getIntKey())) {
                keys.add(e.getIntKey());
            }
        }
        return keys;
    }

    private static List<Integer> order(Int2ObjectMap<String> map) {
        List<Integer> keys = new ArrayList<>();
        for (Int2ObjectMap.Entry<String> e : map.int2ObjectEntrySet()) {
            keys.add(e.getIntKey());
        }
        return keys;
    }

    @Test
    void subsetIteratesInTheFullMapsOrder() {
        assertTrue(VanillaOrder.available(), "fastutil's table must be readable in tests");
        SplittableRandom random = new SplittableRandom(42);
        int naiveDiffered = 0;
        for (int round = 0; round < 500; round++) {
            Int2ObjectOpenHashMap<String> full = new Int2ObjectOpenHashMap<>();
            // Entity ids are mostly increasing with gaps; removals and growth reshuffle the table like a real tracker map.
            int next = random.nextInt(1, 1000);
            int size = random.nextInt(1, 3000);
            for (int i = 0; i < size; i++) {
                next += random.nextInt(1, 4);
                full.put(next, "e" + next);
                if (random.nextInt(4) == 0 && !full.isEmpty()) {
                    full.remove(next - random.nextInt(0, 50));
                }
            }
            if (random.nextInt(20) == 0) {
                full.put(0, "null key"); // fastutil keeps key 0 outside the table and returns it first
            }
            int[] all = full.keySet().toIntArray();
            int k = Math.min(all.length, random.nextInt(1, 200));
            IntOpenHashSet wanted = new IntOpenHashSet();
            int[] keys = new int[k + 2];
            for (int i = 0; i < k; i++) {
                keys[i] = all[random.nextInt(all.length)];
                wanted.add(keys[i]);
            }
            keys[k] = keys[0]; // a duplicate
            keys[k + 1] = -7; // not in the map
            Int2ObjectMap<String> subset = VanillaOrder.subset(full, keys, k + 2);
            assertNotNull(subset);
            List<Integer> expected = filteredOrder(full, wanted);
            assertEquals(expected, order(subset), "round " + round);
            for (int key : expected) {
                assertEquals(full.get(key), subset.get(key));
            }

            // What 0.5.5 did: a new hash map of just those entries. Same keys, but its own order.
            Int2ObjectOpenHashMap<String> naive = new Int2ObjectOpenHashMap<>();
            for (int key : expected) {
                naive.put(key, full.get(key));
            }
            if (!order(naive).equals(expected)) {
                naiveDiffered++;
            }
        }
        assertTrue(naiveDiffered > 0, "a rebuilt map should not keep vanilla's order (else this test proves nothing)");
    }

    @Test
    void otherMapTypesAreNotGuessed() {
        Int2ObjectLinkedOpenHashMap<String> linked = new Int2ObjectLinkedOpenHashMap<>();
        linked.put(1, "a");
        assertNull(VanillaOrder.subset(linked, new int[] {1}, 1), "only a plain Int2ObjectOpenHashMap's order is known");
    }
}
