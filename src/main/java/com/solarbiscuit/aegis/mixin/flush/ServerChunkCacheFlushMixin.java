package com.solarbiscuit.aegis.mixin.flush;

import java.util.List;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.solarbiscuit.aegis.net.flush.FlushControl;

import io.github.solarbiscuit.aegis.netty.flush.FlushBatch;
import io.github.solarbiscuit.aegis.netty.flush.FlushHandler;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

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
    private final FlushBatch aegis$batch = new FlushBatch();

    @Inject(method = "tickChunks", at = @At("HEAD"))
    private void aegis$holdFlushes(CallbackInfo ci) {
        this.aegis$batch.release(); // in case the last tick ended with an exception
        List<ServerPlayer> players = this.level.players();
        for (int i = 0, n = players.size(); i < n; i++) {
            FlushHandler handler = FlushControl.handler(players.get(i));
            if (handler != null) {
                this.aegis$batch.hold(handler);
            }
        }
    }

    @Inject(method = "tickChunks", at = @At("RETURN"))
    private void aegis$releaseFlushes(CallbackInfo ci) {
        this.aegis$batch.release();
    }
}
