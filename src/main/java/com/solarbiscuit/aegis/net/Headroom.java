package com.solarbiscuit.aegis.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;

/**
 * Spare bytes in front of an outgoing packet, so the handlers after the packet encoder can put their headers there
 * instead of copying the packet or sending the header as a buffer of its own. An outgoing packet gets at most two: the
 * uncompressed size (one zero byte if it is not compressed) and the frame length.
 */
public final class Headroom {
    /** A frame length of up to 5 bytes, plus the zero byte of a packet below the compression threshold. */
    public static final int BYTES = 6;

    private Headroom() {
    }

    /** Skips the headroom of a new, empty buffer. */
    public static ByteBuf reserve(ByteBuf fresh) {
        // Marked too, so a packet that calls resetReaderIndex() gets back to its own start.
        return fresh.setIndex(BYTES, BYTES).markReaderIndex().markWriterIndex();
    }

    /**
     * Whether the {@code n} bytes before {@code buf}'s reader index can be overwritten: they exist, and nobody else can
     * be reading them. A reference count of 1 is not enough for that. A pooled retainedDuplicate() or retainedSlice()
     * has a count of its own while it shares its parent's memory, so writing in front of it would corrupt the parent
     * (e.g. a mod that encodes a packet once and sends duplicates to many players). Those have an unwrap() parent;
     * buffers that own their memory have none. Composite buffers may be built from shared parts. A buffer wrapped around
     * a mod's own array or ByteBuffer has neither; it cannot grow, though, while the buffers packets are encoded into
     * come from an allocator without a maximum size (0.8.3).
     */
    public static boolean usable(ByteBuf buf, int n) {
        return buf.readerIndex() >= n && buf.unwrap() == null && buf.refCnt() == 1
                && buf.maxCapacity() == Integer.MAX_VALUE && !buf.isReadOnly() && !(buf instanceof CompositeByteBuf);
    }

    /** Puts {@code value} as a VarInt in front of the packet. Only after {@link #usable} said yes for its size. */
    public static void prependVarInt(ByteBuf buf, int value, int size) {
        int start = buf.readerIndex() - size;
        int end = buf.writerIndex();
        // Written with the writer index moved to the front; the bytes from the old reader index on are not touched.
        buf.setIndex(start, start);
        VarInts.write(buf, value);
        buf.writerIndex(end);
    }
}
