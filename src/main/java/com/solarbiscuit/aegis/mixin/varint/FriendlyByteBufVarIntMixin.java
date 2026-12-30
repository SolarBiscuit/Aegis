package com.solarbiscuit.aegis.mixin.varint;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

import io.github.solarbiscuit.aegis.netty.codec.VarInts;
import net.minecraft.network.FriendlyByteBuf;

/**
 * VarInt size without a loop, from aegis-netty. Krypton also overwrote writeVarInt and writeUtf; measured on JDK 17+ those are not
 * faster (writeVarInt ~15% slower, writeUtf ~40% slower in exchange for one short-lived byte[]), so vanilla's are kept.
 */
@Mixin(FriendlyByteBuf.class)
public abstract class FriendlyByteBufVarIntMixin {
    /**
     * @author SolarBiscuit
     * @reason A calculation instead of a loop (about 4x faster); used for every packet and frame length.
     */
    @Overwrite
    public static int getVarIntSize(int value) {
        return VarInts.size(value);
    }
}
