package com.solarbiscuit.aegis.gametest;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import com.solarbiscuit.aegis.Aegis;
import com.solarbiscuit.aegis.server.ChunkEntityLookup;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * The chunk entity lookup must hand vanilla's playerLoadedChunk loop the chunk's entities in the order the full tracker
 * map iterates them, so the entity packets go out in vanilla's order.
 */
@GameTestHolder(Aegis.MOD_ID)
@PrefixGameTestTemplate(false)
public class ChunkEntityLookupGameTest {
    @GameTest(template = "empty")
    public static void entitiesComeInVanillaOrder(GameTestHelper helper) throws ReflectiveOperationException {
        ServerLevel level = helper.getLevel();
        // Many entities in the test's chunk, so their order inside the full map is not trivially the same. All in one block:
        // where the test stands depends on how many tests there are, and a wider group can end up across a chunk border.
        List<Entity> spawned = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            spawned.add(helper.spawn(EntityType.ARMOR_STAND, new Vec3(0.5, 1, 0.5)));
        }
        helper.runAfterDelay(2, () -> {
            try {
                Field field = ChunkMap.class.getDeclaredField("entityMap");
                field.setAccessible(true);
                @SuppressWarnings("unchecked")
                Int2ObjectMap<ChunkMap.TrackedEntity> trackers = (Int2ObjectMap<ChunkMap.TrackedEntity>) field.get(level.getChunkSource().chunkMap);
                ChunkPos pos = spawned.get(0).chunkPosition();

                List<Integer> vanilla = new ArrayList<>();
                for (ChunkMap.TrackedEntity tracked : trackers.values()) {
                    if (tracked.entity.chunkPosition().equals(pos)) {
                        vanilla.add(tracked.entity.getId());
                    }
                }
                Int2ObjectMap<ChunkMap.TrackedEntity> inChunk = ChunkEntityLookup.trackedInChunk(level, trackers, pos);
                if (inChunk == null) {
                    helper.fail("lookup unavailable");
                    return;
                }
                List<Integer> ours = new ArrayList<>();
                for (ChunkMap.TrackedEntity tracked : inChunk.values()) {
                    if (tracked.entity.chunkPosition().equals(pos)) { // vanilla's own check inside the loop
                        ours.add(tracked.entity.getId());
                    }
                }
                if (vanilla.size() < spawned.size()) {
                    helper.fail("only " + vanilla.size() + " of " + spawned.size() + " entities are tracked");
                } else if (!vanilla.equals(ours)) {
                    helper.fail("order differs: vanilla " + vanilla + ", lookup " + ours);
                } else {
                    helper.succeed();
                }
            } catch (ReflectiveOperationException e) {
                helper.fail(e.toString());
            }
        });
    }
}
