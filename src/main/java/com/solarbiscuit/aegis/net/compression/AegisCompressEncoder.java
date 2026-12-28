package com.solarbiscuit.aegis.net.compression;

import com.solarbiscuit.aegis.net.Headroom;
import com.solarbiscuit.aegis.net.VarInts;

import io.github.solarbiscuit.aegis.deflate.Deflate;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.MessageToByteEncoder;
import io.netty.util.IllegalReferenceCountException;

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
        if (msg instanceof ByteBuf released && released.refCnt() == 0) {
            // A bug of the sender. An address does not show it: the pool could hand out the same memory as the output, and garbage
            // would be sent.
            throw new IllegalReferenceCountException(0);
        }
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
        this.compressor.compress(msg, out);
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
        // Room for the size prefix and the worst case, so that nothing is ever compressed twice.
        return Headroom.reserve(ctx.alloc().directBuffer(Math.addExact(Headroom.BYTES + 5, Deflate.zlibBound(length))));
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
