package com.solarbiscuit.aegis.net;

import com.solarbiscuit.aegis.net.stats.ConnectionStats;

import io.github.solarbiscuit.aegis.netty.codec.FrameWriter;
import io.github.solarbiscuit.aegis.netty.codec.SizeLimits;
import io.github.solarbiscuit.aegis.netty.codec.VarInts;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.EncoderException;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Puts the length in front of each packet: aegis-netty's {@link FrameWriter} inside Minecraft's class, so that {@code instanceof}
 * checks elsewhere keep working. With {@code pipeline.zeroCopyPrepender=false} it copies each packet like vanilla, but still
 * allows frames up to the limit of the direction (vanilla: "unable to fit X into 3").
 */
public class AegisLengthPrepender extends Varint21LengthFieldPrepender implements ConnectionStats.User {
    private final SizeLimits limits;
    /** Null: copy. */
    private final FrameWriter writer;
    /** Null if nothing is counted. */
    private ConnectionStats stats;

    public AegisLengthPrepender(PacketFlow sending, boolean zeroCopy) {
        this.limits = Limits.outbound(sending);
        this.writer = zeroCopy ? new FrameWriter(this.limits) : null;
    }

    @Override
    public void aegis$count(ConnectionStats stats) {
        this.stats = stats;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (this.stats != null && msg instanceof ByteBuf packet) {
            this.stats.framed(packet.readableBytes());
        }
        if (this.writer != null && msg instanceof ByteBuf packet) {
            this.writer.write(ctx, packet, promise);
        } else {
            super.write(ctx, msg, promise);
        }
    }

    @Override
    protected void encode(ChannelHandlerContext ctx, ByteBuf msg, ByteBuf out) {
        int length = msg.readableBytes();
        int max = this.limits.maxFrame(ctx.channel());
        if (length > max) {
            throw new EncoderException("Cannot send a frame of " + length + " bytes, the limit is " + max + this.limits.note(ctx.channel()));
        }
        out.ensureWritable(VarInts.size(length) + length);
        VarInts.write(out, length);
        out.writeBytes(msg, msg.readerIndex(), length);
    }
}
