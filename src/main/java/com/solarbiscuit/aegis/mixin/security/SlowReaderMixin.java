package com.solarbiscuit.aegis.mixin.security;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.solarbiscuit.aegis.net.security.SlowReaderGuard;

import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;

/** Looks at a real server connection's unsent data once per tick, whatever state it is in; see {@link SlowReaderGuard}. */
@Mixin(Connection.class)
public abstract class SlowReaderMixin {
    @Shadow
    private Channel channel;

    @Shadow
    @Final
    private PacketFlow receiving;

    @Shadow
    public abstract boolean isMemoryConnection();

    @Inject(method = "tick", at = @At("TAIL"))
    private void aegis$checkUnsentData(CallbackInfo ci) {
        if (this.channel != null && this.receiving == PacketFlow.SERVERBOUND && !this.isMemoryConnection()) {
            SlowReaderGuard.check(this.channel);
        }
    }
}
