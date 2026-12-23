package com.solarbiscuit.aegis.mixin.flush;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.solarbiscuit.aegis.net.flush.FlushControl;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;

/**
 * One hold per level per tick around the chunk tick: it broadcasts every block change of the tick and then runs the
 * entity tracker (ChunkMap.tick), which together send most of a server's packets.
 */
@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheFlushMixin {
    @Shadow
    @Final
    ServerLevel level;

    @Unique
    private final FlushControl.Batch aegis$batch = new FlushControl.Batch();

    @Inject(method = "tickChunks", at = @At("HEAD"))
    private void aegis$holdFlushes(CallbackInfo ci) {
        this.aegis$batch.hold(this.level.players());
    }

    @Inject(method = "tickChunks", at = @At("RETURN"))
    private void aegis$releaseFlushes(CallbackInfo ci) {
        this.aegis$batch.release();
    }
}
