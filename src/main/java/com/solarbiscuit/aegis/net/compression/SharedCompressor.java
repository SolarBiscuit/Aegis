package com.solarbiscuit.aegis.net.compression;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.DataFormatException;

import io.github.solarbiscuit.aegis.deflate.Deflate;
import io.github.solarbiscuit.aegis.deflate.DeflateBackend;
import io.github.solarbiscuit.aegis.deflate.DeflateContext;
import io.netty.buffer.ByteBuf;

/**
 * One aegis-deflate context (it both compresses and decompresses) shared by a connection's encoder and decoder, freed when
 * the last of the two is removed. Krypton gave both handlers the same compressor and let each one close it: removing only one
 * of them (e.g. a mod replacing "compress") freed the native contexts the other was still using.
 * <p>
 * Netty's buffers go to the library by address if both sides know how, otherwise as {@code ByteBuffer}s (Netty without Unsafe,
 * java.util.zip). The inputs can be any buffer and stay as they are, because other threads may be sending the same one. The
 * outputs are new buffers from an allocator.
 */
public final class SharedCompressor {
    private final DeflateContext context;
    private final boolean rawAddresses;
    private final AtomicInteger users;

    public SharedCompressor(DeflateBackend backend, int level, int users) {
        this.context = backend.createContext(level);
        this.rawAddresses = backend.supportsRawAddresses();
        this.users = new AtomicInteger(users);
    }

    /** Appends the compressed input to the output, which has to have room for {@link Deflate#zlibBound}. */
    void compress(ByteBuf in, ByteBuf out) {
        int length = in.readableBytes();
        int at = out.writerIndex();
        int room = out.writableBytes();
        int written = byAddress(in, out)
                ? this.context.zlibCompressAddress(in.memoryAddress() + in.readerIndex(), length, out.memoryAddress() + at, room)
                : this.context.zlibCompress(view(in), out.internalNioBuffer(at, room));
        if (written == 0) {
            throw new IllegalStateException(length + " bytes did not fit into " + room);
        }
        out.writerIndex(at + written);
    }

    /** Fills an empty output with the decompressed input, which must give exactly {@code size} bytes. */
    void decompress(ByteBuf in, ByteBuf out, int size) throws DataFormatException {
        if (byAddress(in, out)) {
            this.context.zlibDecompressAddress(in.memoryAddress() + in.readerIndex(), in.readableBytes(), out.memoryAddress(), size);
        } else {
            this.context.zlibDecompress(view(in), out.internalNioBuffer(0, size), size);
        }
        out.setIndex(0, size);
    }

    private boolean byAddress(ByteBuf in, ByteBuf out) {
        return this.rawAddresses && in.hasMemoryAddress() && out.hasMemoryAddress();
    }

    /** With a position of its own, which internalNioBuffer() would not have. Netty makes a copy if the buffer has several parts. */
    private static ByteBuffer view(ByteBuf in) {
        return in.nioBuffer(in.readerIndex(), in.readableBytes());
    }

    public void release() {
        int left = this.users.decrementAndGet();
        if (left == 0) {
            this.context.close();
        }
    }
}
