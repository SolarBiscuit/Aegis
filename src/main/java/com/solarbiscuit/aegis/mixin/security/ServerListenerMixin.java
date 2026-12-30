package com.solarbiscuit.aegis.mixin.security;

import java.net.InetAddress;
import java.util.List;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.solarbiscuit.aegis.net.security.Security;

import io.netty.channel.ChannelFuture;
import net.minecraft.server.network.ServerConnectionListener;

/**
 * Lets the throttle refuse connections on the channel that listens (server start, "Open to LAN"). Vanilla adds that channel to its
 * list last, so at RETURN it is the last entry. A connection that slips in before that is only not counted.
 */
@Mixin(ServerConnectionListener.class)
public abstract class ServerListenerMixin {
    @Shadow
    @Final
    private List<ChannelFuture> channels;

    @Inject(method = "startTcpServerListener", at = @At("RETURN"))
    private void aegis$refuseEarly(InetAddress address, int port, CallbackInfo ci) {
        if (!this.channels.isEmpty()) {
            Security.protectListener(this.channels.get(this.channels.size() - 1).channel());
        }
    }
}
