package com.solarbiscuit.aegis.mixin.security;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.solarbiscuit.aegis.net.security.Security;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Starts the handshake timeout of a real server connection. Separate from the throttle mixin, because the throttle is
 * turned off behind a proxy and this is not.
 */
@Mixin(Connection.class)
public abstract class HandshakeTimeoutMixin {
    @Shadow
    private Channel channel;

    @Shadow
    @Final
    private PacketFlow receiving;

    @Shadow
    public abstract boolean isMemoryConnection();

    @Inject(method = "channelActive", at = @At("TAIL"), remap = false)
    private void aegis$armHandshakeTimeout(ChannelHandlerContext ctx, CallbackInfo ci) {
        if (this.channel != null && this.receiving == PacketFlow.SERVERBOUND && !this.isMemoryConnection()) {
            Security.armHandshakeTimeout(this.channel);
        }
    }
}
