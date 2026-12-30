package com.solarbiscuit.aegis.net;

import java.lang.reflect.Constructor;

import com.solarbiscuit.aegis.net.security.Security;
import com.solarbiscuit.aegis.net.stats.ConnectionStats;

import io.github.solarbiscuit.aegis.deflate.Deflate;
import io.github.solarbiscuit.aegis.deflate.DeflateBackend;
import io.netty.channel.ChannelHandler;
import net.minecraft.network.protocol.PacketFlow;

/**
 * The compression handlers of whichever Aegis is on the class path, so that WireCheck and the benchmarks can run against an older build:
 * its classes come first, these test classes stay. Up to 0.9.1 Aegis had handlers of its own. The framing classes have the same names and constructors.
 */
final class Handlers {
    private static final Constructor<?> SHARED = old("SharedCompressor", DeflateBackend.class, int.class, int.class);
    private static final Constructor<?> ENCODER = SHARED == null ? null : old("AegisCompressEncoder", SHARED.getDeclaringClass(), int.class);
    private static final Constructor<?> DECODER = SHARED == null ? null : old("AegisCompressDecoder", SHARED.getDeclaringClass(), PacketFlow.class, int.class, boolean.class);

    private static final boolean COUNTS = present("com.solarbiscuit.aegis.net.stats.ConnectionStats"); // since 0.11.0

    private Handlers() {
    }

    private static Constructor<?> old(String name, Class<?>... parameters) {
        try {
            return Class.forName("com.solarbiscuit.aegis.net.compression." + name).getConstructor(parameters);
        } catch (ClassNotFoundException e) {
            return null;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    static String version() {
        return COUNTS ? "aegis-netty, with counters" : SHARED == null ? "aegis-netty" : "Aegis's own handlers (up to 0.9.1)";
    }

    private static boolean present(String name) {
        try {
            return Class.forName(name) != null;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    /** Lets a framing handler count, as on a server, if this Aegis can. */
    static <T extends ChannelHandler> T counting(T framing) {
        if (COUNTS) {
            Counting.start(framing);
        }
        return framing;
    }

    private static final class Counting {
        static void start(ChannelHandler framing) {
            ((ConnectionStats.User) framing).aegis$count(new ConnectionStats());
        }
    }

    private static Object shared(boolean nativeCode, int level) throws ReflectiveOperationException {
        return SHARED.newInstance(nativeCode ? Deflate.backend() : Deflate.javaBackend(), level, 1);
    }

    static ChannelHandler encoder(boolean nativeCode, int level, int threshold) {
        if (SHARED == null) {
            return New.encoder(nativeCode, level, threshold);
        }
        return make(() -> ENCODER.newInstance(shared(nativeCode, level), threshold));
    }

    static ChannelHandler decoder(boolean nativeCode, PacketFlow receiving, int threshold, boolean validate) {
        if (SHARED == null) {
            return New.decoder(nativeCode, receiving, threshold, validate);
        }
        return make(() -> DECODER.newInstance(shared(nativeCode, 6), receiving, threshold, validate));
    }

    private interface Maker {
        Object make() throws ReflectiveOperationException;
    }

    private static ChannelHandler make(Maker maker) {
        try {
            return (ChannelHandler) maker.make();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Apart, because the old classes lack {@code Limits.inbound} and {@code Security.listener}. The same calls as in CompressionInstaller. */
    private static final class New {
        static ChannelHandler encoder(boolean nativeCode, int level, int threshold) {
            return new io.github.solarbiscuit.aegis.netty.compression.CompressionEncoder(level, threshold, nativeCode);
        }

        static ChannelHandler decoder(boolean nativeCode, PacketFlow receiving, int threshold, boolean validate) {
            return new io.github.solarbiscuit.aegis.netty.compression.CompressionDecoder(Limits.inbound(receiving), Security.listener(receiving), threshold, validate, nativeCode);
        }
    }
}
