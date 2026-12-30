package com.solarbiscuit.aegis.net.flush;

import io.github.solarbiscuit.aegis.netty.flush.FlushHandler;
import net.minecraft.server.level.ServerPlayer;

/**
 * Connects players to aegis-netty's {@link FlushHandler}, which every real (non in-memory) server connection has at the head of its
 * pipeline.
 */
public final class FlushControl {
    public static final String HANDLER_NAME = "aegis_flush";
    /** Stands for "nothing to release": it is in no pipeline and nobody holds it. */
    public static final FlushHandler NOT_HELD = new FlushHandler();

    private FlushControl() {
    }

    /** Implemented by Connection through a mixin; null on client, in-memory and not yet active connections. */
    public interface Holder {
        FlushHandler aegis$flushHandler();
    }

    /** The handler of a player's connection, or null. */
    public static FlushHandler handler(ServerPlayer player) {
        return player.connection != null && (Object) player.connection.connection instanceof Holder holder ? holder.aegis$flushHandler() : null;
    }

    /** Holds one player's connection. Returns what to release, {@link #NOT_HELD} if nothing (never null). */
    public static FlushHandler hold(ServerPlayer player) {
        FlushHandler handler = handler(player);
        return handler != null && handler.hold() ? handler : NOT_HELD;
    }
}
