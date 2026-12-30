package com.solarbiscuit.aegis.mixin.stats;

import java.net.SocketAddress;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import com.solarbiscuit.aegis.net.stats.ConnectionStats;

import net.minecraft.network.PacketDecoder;

/**
 * Counts where vanilla reports a received packet to the flight recorder: the kind and the size are known, and nothing can fail any more.
 * Changes no argument; {@code @ModifyArg} hands them over without allocating anything. require = 0: statistics must never keep the game
 * from starting.
 */
@Mixin(PacketDecoder.class)
public abstract class PacketDecoderStatsMixin implements ConnectionStats.User {
    @Unique
    private ConnectionStats aegis$stats;

    @Override
    public void aegis$count(ConnectionStats stats) {
        this.aegis$stats = stats;
    }

    @ModifyArg(method = "decode(Lio/netty/channel/ChannelHandlerContext;Lio/netty/buffer/ByteBuf;Ljava/util/List;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/profiling/jfr/JvmProfiler;onPacketReceived(IILjava/net/SocketAddress;I)V"), index = 1, require = 0)
    private int aegis$countPacket(int protocol, int id, SocketAddress address, int size) {
        ConnectionStats stats = this.aegis$stats;
        if (stats != null) {
            stats.decoded(protocol, id, size);
        }
        return id;
    }
}
