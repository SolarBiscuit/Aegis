package com.solarbiscuit.aegis.net;

import java.util.List;

import com.solarbiscuit.aegis.net.security.Security;
import com.solarbiscuit.aegis.net.stats.ConnectionStats;

import io.github.solarbiscuit.aegis.netty.codec.FrameReader;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Varint21FrameDecoder;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Packet splitter: aegis-netty's {@link FrameReader} with the limits of the direction, inside Minecraft's class, so that
 * {@code instanceof Varint21FrameDecoder} checks elsewhere keep working.
 */
public class AegisFrameDecoder extends Varint21FrameDecoder implements ConnectionStats.User {
    private final boolean fromClient;
    private final FrameReader reader;
    /** Null if nothing is counted. */
    private ConnectionStats stats;

    public AegisFrameDecoder(PacketFlow receiving) {
        this.fromClient = receiving == PacketFlow.SERVERBOUND;
        this.reader = new FrameReader(Limits.inbound(receiving), Security.listener(receiving));
    }

    @Override
    public void aegis$count(ConnectionStats stats) {
        this.stats = stats;
    }

    /** Everything that handles a client's packet on this thread runs inside this call; see {@link InboundScope}. */
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (!this.fromClient) {
            super.channelRead(ctx, msg);
            return;
        }
        boolean[] fromClient = InboundScope.cell();
        boolean before = fromClient[0];
        fromClient[0] = true;
        try {
            super.channelRead(ctx, msg);
        } finally {
            fromClient[0] = before;
        }
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        ByteBuf frame = this.reader.read(ctx.channel(), in);
        if (frame != null) {
            if (this.stats != null) {
                this.stats.frameReceived(frame.readableBytes()); // Netty passes each frame on before the next one is read
            }
            out.add(frame);
        }
    }
}
