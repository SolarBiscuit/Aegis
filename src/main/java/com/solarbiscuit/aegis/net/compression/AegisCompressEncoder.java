package com.solarbiscuit.aegis.net.compression;

import com.solarbiscuit.aegis.net.Headroom;
import com.solarbiscuit.aegis.net.NativeSupport;
import com.solarbiscuit.aegis.net.VarInts;
import com.velocitypowered.natives.compression.VelocityCompressor;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.MessageToByteEncoder;

/**
 * Compression (Krypton/Velocity design): compresses straight from the packet buffer into the output buffer. Vanilla
 * copies every compressed packet into a fresh byte[] of its full size first, then deflates through an 8 KiB array,
 * and its Deflater (~256 KiB of native memory) is only freed when the garbage collector finds the handler.
 * <p>
 * Most packets are below the threshold and only get a zero byte in front. That byte goes into the packet's own
 * {@link Headroom}, so they are not copied at all.
 */
public class AegisCompressEncoder extends MessageToByteEncoder<ByteBuf> {
    /** Less than this is not worth a copy. */
    private static final int MIN_UNUSED = 1024;

    private final SharedCompressor compressor;
    /** Volatile: setupCompression may change it from outside the event loop. */
    private volatile int threshold;

    public AegisCompressEncoder(SharedCompressor compressor, int threshold) {
        this.compressor = compressor;
        this.threshold = threshold;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (msg instanceof ByteBuf buf && buf.readableBytes() < this.threshold && Headroom.usable(buf, 1)) {
            Headroom.prependVarInt(buf, 0, 1);
            ctx.write(buf, promise);
            return;
        }
        super.write(ctx, msg, promise);
    }

    @Override
    protected void encode(ChannelHandlerContext ctx, ByteBuf msg, ByteBuf out) throws Exception {
        int length = msg.readableBytes();
        if (length < this.threshold) {
            out.writeByte(0);
            out.writeBytes(msg);
            return;
        }
        VarInts.write(out, length);
        VelocityCompressor c = this.compressor.get();
        ByteBuf source = NativeSupport.ensureCompatible(ctx.alloc(), c, msg, false);
        try {
            c.deflate(source, out);
        } finally {
            source.release();
        }
        // It may wait a long time for a slow client, and SlowReaderGuard counts what is in a buffer, not how large it is.
        int unused = out.writableBytes();
        if (unused >= MIN_UNUSED && unused >= out.writerIndex()) {
            out.capacity(out.writerIndex());
        }
    }

    @Override
    protected ByteBuf allocateBuffer(ChannelHandlerContext ctx, ByteBuf msg, boolean preferDirect) {
        int length = msg.readableBytes();
        if (length < this.threshold) {
            return Headroom.reserve(ctx.alloc().ioBuffer(Headroom.BYTES + 1 + length));
        }
        // Room for the size prefix and the worst case, so libdeflate never has to start over with a doubled buffer.
        int initial = (int) Math.min(Headroom.BYTES + 5 + zlibBound(length), Integer.MAX_VALUE);
        return Headroom.reserve(NativeSupport.preferredBuffer(ctx.alloc(), this.compressor.get(), initial, Integer.MAX_VALUE));
    }

    /**
     * The most bytes a zlib stream of {@code length} incompressible bytes takes: libdeflate_zlib_compress_bound, which is
     * 5 bytes per stored block of at least 5,000 bytes, and 6 for the zlib header and checksum. java.util.zip stays below.
     */
    static long zlibBound(int length) {
        return length + 5L * Math.max((length + 4999L) / 5000, 1) + 6;
    }

    public int getThreshold() {
        return this.threshold;
    }

    public void setThreshold(int threshold) {
        this.threshold = threshold;
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        this.compressor.release();
    }
}
