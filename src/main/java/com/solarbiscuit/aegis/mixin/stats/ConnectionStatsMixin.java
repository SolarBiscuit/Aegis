package com.solarbiscuit.aegis.mixin.stats;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.solarbiscuit.aegis.net.stats.ConnectionStats;
import com.solarbiscuit.aegis.net.stats.StatsReport;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Gives every real server connection its counters and hands them to the handlers that count. A client's connections and
 * singleplayer's in-memory connection have none, and their handlers only see a null.
 */
@Mixin(Connection.class)
public abstract class ConnectionStatsMixin implements StatsReport.Holder {
    @Shadow
    private Channel channel;

    @Shadow
    @Final
    private PacketFlow receiving;

    @Shadow
    public abstract boolean isMemoryConnection();

    /** Set on the Netty thread, read by the server thread. */
    @Unique
    private volatile ConnectionStats aegis$stats;

    @Override
    public ConnectionStats aegis$stats() {
        return this.aegis$stats;
    }

    @Inject(method = "channelActive", at = @At("TAIL"), remap = false)
    private void aegis$startCounting(ChannelHandlerContext ctx, CallbackInfo ci) {
        if (this.channel != null && this.receiving == PacketFlow.SERVERBOUND && !this.isMemoryConnection() && this.aegis$stats == null) {
            ConnectionStats stats = new ConnectionStats();
            for (var entry : this.channel.pipeline()) {
                ChannelHandler handler = entry.getValue();
                if (handler instanceof ConnectionStats.User user) {
                    user.aegis$count(stats);
                }
            }
            this.aegis$stats = stats;
        }
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void aegis$countTick(CallbackInfo ci) {
        ConnectionStats stats = this.aegis$stats;
        if (stats != null) {
            stats.tick(this.channel);
        }
    }
}
