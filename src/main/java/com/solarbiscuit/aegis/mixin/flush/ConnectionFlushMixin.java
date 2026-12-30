package com.solarbiscuit.aegis.mixin.flush;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.solarbiscuit.aegis.net.flush.FlushControl;

import io.github.solarbiscuit.aegis.netty.flush.FlushHandler;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Installs the flush handler on real server connections, and replaces the unconditional per-tick flush (VMP's
 * no_flush): every send already flushes, held sends are flushed when their hold ends, so the tick flush only woke the
 * Netty thread of every connection once per tick for nothing. It is kept as the safety net that releases a leaked hold.
 */
@Mixin(Connection.class)
public abstract class ConnectionFlushMixin implements FlushControl.Holder {
    @Shadow
    private Channel channel;

    @Shadow
    @Final
    private PacketFlow receiving;

    @Shadow
    public abstract boolean isMemoryConnection();

    /** Set on the event loop (channelActive) once the handler is in the pipeline, read by the server thread. */
    @Unique
    private volatile FlushHandler aegis$flushHandler;

    @Override
    public FlushHandler aegis$flushHandler() {
        return this.aegis$flushHandler;
    }

    @Inject(method = "channelActive", at = @At("TAIL"), remap = false)
    private void aegis$addFlushHandler(ChannelHandlerContext ctx, CallbackInfo ci) {
        if (this.channel != null && this.receiving == PacketFlow.SERVERBOUND && !this.isMemoryConnection()
                && this.channel.pipeline().get(FlushControl.HANDLER_NAME) == null) {
            FlushHandler handler = new FlushHandler();
            this.channel.pipeline().addFirst(FlushControl.HANDLER_NAME, handler);
            this.aegis$flushHandler = handler;
        }
    }

    /** Before the packet's own task is queued, so a hold's begin is in the queue ahead of its first packet. */
    @Inject(method = "sendPacket", at = @At("HEAD"))
    private void aegis$beforeSend(Packet<?> packet, PacketSendListener listener, CallbackInfo ci) {
        FlushHandler handler = this.aegis$flushHandler;
        if (handler != null) {
            handler.beforeSend();
        }
    }

    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lio/netty/channel/Channel;flush()Lio/netty/channel/Channel;", remap = false))
    private Channel aegis$tickFlush(Channel channel) {
        FlushHandler handler = this.aegis$flushHandler;
        if (handler != null) {
            handler.tick();
            return channel;
        }
        return channel.flush();
    }
}
