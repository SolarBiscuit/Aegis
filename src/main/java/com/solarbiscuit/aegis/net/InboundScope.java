package com.solarbiscuit.aegis.net;

/**
 * Marks the current thread as "handling bytes a client sent to this server". {@link AegisFrameDecoder} opens the scope
 * around every socket read, and everything that decodes the packet on the Netty thread runs inside that call: vanilla's
 * PacketDecoder, and also Forge's SimpleChannel messages, which are decoded later, from the packet handler. (A scope
 * around PacketDecoder.decode alone would miss every modded payload.)
 * <p>
 * Not covered: a mod that keeps the buffer and decodes it on the server thread, and connections whose frame decoder is
 * not Aegis's. Those get the general quota.
 */
public final class InboundScope {
    /** A mutable cell, so opening and closing the scope is one thread-local lookup per socket read. */
    private static final ThreadLocal<boolean[]> FROM_CLIENT = ThreadLocal.withInitial(() -> new boolean[1]);

    private InboundScope() {
    }

    /** This thread's flag. The caller sets it, and puts the previous value back in a finally block. */
    static boolean[] cell() {
        return FROM_CLIENT.get();
    }

    public static boolean readingFromClient() {
        return FROM_CLIENT.get()[0];
    }
}
