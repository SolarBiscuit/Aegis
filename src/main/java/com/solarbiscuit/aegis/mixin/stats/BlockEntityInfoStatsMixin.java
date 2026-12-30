package com.solarbiscuit.aegis.mixin.stats;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.solarbiscuit.aegis.net.stats.ThreadStats;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.entity.BlockEntityType;

/** Measures the data of each block entity while a chunk packet is written. */
@Mixin(targets = "net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData$BlockEntityInfo")
public abstract class BlockEntityInfoStatsMixin {
    @Shadow
    @Final
    BlockEntityType<?> type;

    @Inject(method = "write", at = @At("HEAD"), require = 0)
    private void aegis$begin(FriendlyByteBuf buf, CallbackInfo ci) {
        ThreadStats.beginBlockEntity(buf.writerIndex());
    }

    @Inject(method = "write", at = @At("RETURN"), require = 0)
    private void aegis$end(FriendlyByteBuf buf, CallbackInfo ci) {
        ThreadStats.endBlockEntity(this.type, buf.writerIndex());
    }
}
