package com.solarbiscuit.aegis.mixin.flush;

import java.util.ArrayDeque;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.solarbiscuit.aegis.net.flush.FlushControl;

import io.github.solarbiscuit.aegis.netty.flush.FlushHandler;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;

/**
 * Holds a player's flushes while their chunks are (re)sent: on joining or changing dimension (updatePlayerStatus) and
 * when moving into another chunk (move). Krypton did this by @Overwrite-ing both methods with its own chunk sending;
 * here vanilla's (or Lithium's, or C2ME's) chunk sending runs unchanged. Priority 1100 so this also wraps Radium's
 * overwritten move().
 */
@Mixin(value = ChunkMap.class, priority = 1100)
public abstract class ChunkMapFlushMixin {
    @Unique
    private final ArrayDeque<FlushHandler> aegis$held = new ArrayDeque<>();

    @Unique
    private boolean aegis$releaseLast() {
        FlushHandler handler = this.aegis$held.poll();
        if (handler != null) {
            handler.release();
        }
        return handler != null;
    }

    @Inject(method = "updatePlayerStatus", at = @At("HEAD"))
    private void aegis$holdOnStatus(ServerPlayer player, boolean added, CallbackInfo ci) {
        this.aegis$held.push(FlushControl.hold(player));
    }

    @Inject(method = "updatePlayerStatus", at = @At("RETURN"))
    private void aegis$releaseOnStatus(ServerPlayer player, boolean added, CallbackInfo ci) {
        aegis$releaseLast();
    }

    @Inject(method = "move", at = @At("HEAD"))
    private void aegis$holdOnMove(ServerPlayer player, CallbackInfo ci) {
        // Only a chunk change sends chunks.
        SectionPos last = player.getLastSectionPos();
        boolean crossesChunk = last.x() != SectionPos.blockToSectionCoord(player.getBlockX())
                || last.z() != SectionPos.blockToSectionCoord(player.getBlockZ());
        this.aegis$held.push(crossesChunk ? FlushControl.hold(player) : FlushControl.NOT_HELD);
    }

    @Inject(method = "move", at = @At("RETURN"))
    private void aegis$releaseOnMove(ServerPlayer player, CallbackInfo ci) {
        aegis$releaseLast();
    }

    /**
     * A movement packet whose handling threw (logged and skipped by the server) never reached RETURN; release whatever
     * it left behind once per tick, so no hold (and the connection it references) is kept.
     */
    @Inject(method = "tick()V", at = @At("HEAD"))
    private void aegis$releaseLeftovers(CallbackInfo ci) {
        while (aegis$releaseLast()) {
            // keep going until nothing is held
        }
    }
}
