package com.solarbiscuit.aegis.net.compression;

import java.util.function.Consumer;

import com.solarbiscuit.aegis.net.Limits;
import com.solarbiscuit.aegis.net.security.Security;

import io.github.solarbiscuit.aegis.netty.compression.CompressionDecoder;
import io.github.solarbiscuit.aegis.netty.compression.CompressionEncoder;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelPipeline;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Puts aegis-netty's compression handlers in a pipeline (Connection.setupCompression). Never casts whatever sits under
 * "compress"/"decompress": vanilla handlers are replaced, aegis-netty's handlers get the new threshold, and a handler from another
 * mod makes the caller fall back to vanilla's code.
 */
public final class CompressionInstaller {
    private CompressionInstaller() {
    }

    /**
     * Returns false if another mod's handler is in the way (the caller then lets vanilla's code run), true if handled.
     * {@code endVanilla} is called for every vanilla handler that was replaced, to free its zlib state right away.
     */
    public static boolean install(Channel channel, PacketFlow receiving, int threshold, boolean validate, boolean nativeCode, int level,
            Consumer<ChannelHandler> endVanilla) {
        ChannelPipeline pipeline = channel.pipeline();
        ChannelHandler decoder = pipeline.get("decompress");
        ChannelHandler encoder = pipeline.get("compress");
        if (!known(decoder) || !known(encoder)) {
            return false;
        }

        if (threshold < 0) {
            if (decoder != null) {
                pipeline.remove("decompress");
            }
            if (encoder != null) {
                pipeline.remove("compress");
            }
            return true;
        }
        if (!channel.isOpen() || !channel.isRegistered()) {
            return true; // vanilla's compression listener also runs when the write failed because the connection closed
        }

        if (decoder instanceof CompressionDecoder ours) {
            ours.setThreshold(threshold, validate);
        } else {
            put(pipeline, "decompress", "decoder", decoder,
                    new CompressionDecoder(Limits.inbound(receiving), Security.listener(receiving), threshold, validate, nativeCode), endVanilla);
        }
        if (encoder instanceof CompressionEncoder ours) {
            ours.setThreshold(threshold);
        } else {
            put(pipeline, "compress", "encoder", encoder, new CompressionEncoder(level, threshold, nativeCode), endVanilla);
        }
        return true;
    }

    private static void put(ChannelPipeline pipeline, String name, String before, ChannelHandler vanilla, ChannelHandler ours, Consumer<ChannelHandler> endVanilla) {
        if (vanilla == null) {
            pipeline.addBefore(before, name, ours);
        } else {
            pipeline.replace(name, name, ours);
            endVanilla.accept(vanilla);
        }
    }

    private static boolean known(ChannelHandler handler) {
        return handler == null || handler instanceof CompressionDecoder || handler instanceof CompressionEncoder
                || handler.getClass() == net.minecraft.network.CompressionDecoder.class
                || handler.getClass() == net.minecraft.network.CompressionEncoder.class;
    }
}
