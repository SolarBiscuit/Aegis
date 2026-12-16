package com.solarbiscuit.aegis.server;

import java.util.Arrays;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.solarbiscuit.aegis.mixin.access.EntitySectionAccessor;
import com.solarbiscuit.aegis.mixin.access.EntitySectionStorageAccessor;
import com.solarbiscuit.aegis.mixin.access.PersistentEntitySectionManagerAccessor;
import com.solarbiscuit.aegis.mixin.access.ServerLevelAccessor;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSortedSet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntitySection;

/**
 * Finds the tracked entities of one chunk through the level's entity sections (one lookup per section), in the order
 * vanilla's loop over the whole tracker map would meet them (see {@link VanillaOrder}), so the spawn, equipment and
 * metadata packets go out in vanilla's order as well as being the same packets. Up to 0.5.5 the result was a new hash
 * map of its own, whose order differed from vanilla's.
 */
public final class ChunkEntityLookup {
    private static final Logger LOGGER = LogManager.getLogger("Aegis");
    private static boolean failed; // server thread only

    private ChunkEntityLookup() {
    }

    /**
     * The tracked entities whose entity section is in {@code pos}, in {@code trackers}' iteration order, or null if the
     * lookup is not possible (the caller then uses the full tracker map, which is always correct).
     */
    public static Int2ObjectMap<ChunkMap.TrackedEntity> trackedInChunk(ServerLevel level, Int2ObjectMap<ChunkMap.TrackedEntity> trackers, ChunkPos pos) {
        if (failed || !VanillaOrder.available()) {
            return null;
        }
        try {
            EntitySectionStorageAccessor storage = (EntitySectionStorageAccessor)
                    ((PersistentEntitySectionManagerAccessor) ((ServerLevelAccessor) level).aegis$entityManager()).aegis$sectionStorage();
            LongSortedSet sectionKeys = storage.aegis$getChunkSections(pos.x, pos.z);
            if (sectionKeys.isEmpty()) {
                return Int2ObjectMaps.emptyMap();
            }
            Long2ObjectMap<EntitySection<?>> sections = storage.aegis$sections();
            int[] ids = new int[16];
            int count = 0;
            for (LongIterator it = sectionKeys.iterator(); it.hasNext(); ) {
                EntitySection<?> section = sections.get(it.nextLong());
                if (section == null) {
                    continue;
                }
                for (Object o : ((EntitySectionAccessor) section).aegis$storage()) {
                    if (o instanceof Entity entity) {
                        ChunkMap.TrackedEntity tracked = trackers.get(entity.getId());
                        if (tracked != null && tracked.entity == entity) {
                            if (count == ids.length) {
                                ids = Arrays.copyOf(ids, count * 2);
                            }
                            ids[count++] = entity.getId();
                        }
                    }
                }
            }
            if (count == 0) {
                return Int2ObjectMaps.emptyMap();
            }
            return VanillaOrder.subset(trackers, ids, count); // null for a tracker map another mod replaced
        } catch (RuntimeException e) {
            failed = true;
            LOGGER.warn("Chunk entity lookup failed, falling back to vanilla's full scan from now on", e);
            return null;
        }
    }
}
