package com.solarbiscuit.aegis.mixin.stats;

import java.net.SocketAddress;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import com.solarbiscuit.aegis.net.stats.ConnectionStats;

import net.minecraft.network.PacketEncoder;

/**
 * Counts where vanilla reports a sent packet to the flight recorder: the kind and the size are known, and nothing can fail any more.
 * Changes no argument; {@code @ModifyArg} hands them over without allocating anything. require = 0: statistics must never keep the game
 * from starting.
 */
@Mixin(PacketEncoder.class)
public abstract class PacketEncoderStatsMixin implements ConnectionStats.User {
    @Unique
    private ConnectionStats aegis$stats;

    @Override
    public void aegis$count(ConnectionStats stats) {
        this.aegis$stats = stats;
    }

    @ModifyArg(method = "encode(Lio/netty/channel/ChannelHandlerContext;Lnet/minecraft/network/protocol/Packet;Lio/netty/buffer/ByteBuf;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/profiling/jfr/JvmProfiler;onPacketSent(IILjava/net/SocketAddress;I)V"), index = 1, require = 0)
    private int aegis$countPacket(int protocol, int id, SocketAddress address, int size) {
        ConnectionStats stats = this.aegis$stats;
        if (stats != null) {
            stats.encoded(protocol, id, size);
        }
        return id;
    }
}
