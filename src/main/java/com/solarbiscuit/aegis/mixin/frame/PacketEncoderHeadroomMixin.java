package com.solarbiscuit.aegis.mixin.frame;

import org.spongepowered.asm.mixin.Mixin;

import io.github.solarbiscuit.aegis.netty.codec.Headroom;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToByteEncoder;
import net.minecraft.network.PacketEncoder;

/**
 * Encodes every packet a few bytes into its buffer, see {@link Headroom}. Adds an override of Netty's allocateBuffer
 * (PacketEncoder has none) and leaves encode alone. Handlers that do not know about it just see a buffer whose reader
 * index is not 0.
 * <p>
 * The superclass is raw on purpose. With {@code <Packet<?>>} the compiler adds a bridge method for the erased signature
 * Netty calls, and Mixin renames synthetic methods, so the override would be there and never run (HeadroomGameTest).
 */
@Mixin(PacketEncoder.class)
@SuppressWarnings({"rawtypes", "unchecked"})
public abstract class PacketEncoderHeadroomMixin extends MessageToByteEncoder {
    @Override
    protected ByteBuf allocateBuffer(ChannelHandlerContext ctx, Object msg, boolean preferDirect) throws Exception {
        return Headroom.reserve(super.allocateBuffer(ctx, msg, preferDirect));
    }
}
