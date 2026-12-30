package com.solarbiscuit.aegis.mixin.stats;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.solarbiscuit.aegis.net.stats.ThreadStats;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.resources.ResourceLocation;

/** Tells the packet's channel to the counters; the encoder counts it right after. */
@Mixin(ClientboundCustomPayloadPacket.class)
public abstract class ClientboundCustomPayloadPacketStatsMixin {
    @Shadow
    @Final
    private ResourceLocation identifier;

    @Inject(method = "write", at = @At("RETURN"), require = 0)
    private void aegis$nameChannel(FriendlyByteBuf buf, CallbackInfo ci) {
        ThreadStats.payload(this.identifier);
    }
}
