package com.solarbiscuit.aegis.net;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.DataFormatException;

import com.velocitypowered.natives.compression.VelocityCompressor;
import com.velocitypowered.natives.encryption.VelocityCipher;
import com.velocitypowered.natives.util.BufferPreference;

import io.netty.buffer.ByteBuf;

/**
 * Counts the compressor and cipher contexts Aegis creates and frees (libdeflate through JNI or FFM, OpenSSL, or
 * java.util.zip's native zlib). Every one of them holds memory outside the Java heap that only {@code close()} gives
 * back, so "live" should return to its earlier value once connections close. Shown by {@code /aegis}; the tests check
 * that every install, close and failure path balances (roadmap item H4).
 * <p>
 * The decorators add one interface call per packet. Their close is idempotent, so a second close neither double-frees
 * the native context nor double-counts.
 */
public final class NativeCounters {
    private static final AtomicLong COMPRESSORS_CREATED = new AtomicLong();
    private static final AtomicLong COMPRESSORS_FREED = new AtomicLong();
    private static final AtomicLong CIPHERS_CREATED = new AtomicLong();
    private static final AtomicLong CIPHERS_FREED = new AtomicLong();

    private NativeCounters() {
    }

    public static long liveCompressors() {
        return COMPRESSORS_CREATED.get() - COMPRESSORS_FREED.get();
    }

    public static long liveCiphers() {
        return CIPHERS_CREATED.get() - CIPHERS_FREED.get();
    }

    public static String describe() {
        return "compressors " + liveCompressors() + " live (" + COMPRESSORS_CREATED.get() + " created), ciphers "
                + liveCiphers() + " live (" + CIPHERS_CREATED.get() + " created)";
    }

    static VelocityCompressor counted(VelocityCompressor compressor) {
        COMPRESSORS_CREATED.incrementAndGet();
        return new CountedCompressor(compressor);
    }

    static VelocityCipher counted(VelocityCipher cipher) {
        CIPHERS_CREATED.incrementAndGet();
        return new CountedCipher(cipher);
    }

    private static final class CountedCompressor implements VelocityCompressor {
        private final VelocityCompressor delegate;
        private final AtomicBoolean closed = new AtomicBoolean();

        CountedCompressor(VelocityCompressor delegate) {
            this.delegate = delegate;
        }

        @Override
        public void inflate(ByteBuf source, ByteBuf destination, int uncompressedSize) throws DataFormatException {
            this.delegate.inflate(source, destination, uncompressedSize);
        }

        @Override
        public void deflate(ByteBuf source, ByteBuf destination) throws DataFormatException {
            this.delegate.deflate(source, destination);
        }

        @Override
        public BufferPreference preferredBufferType() {
            return this.delegate.preferredBufferType();
        }

        @Override
        public void close() {
            if (this.closed.compareAndSet(false, true)) {
                try {
                    this.delegate.close();
                } finally {
                    COMPRESSORS_FREED.incrementAndGet();
                }
            }
        }
    }

    private static final class CountedCipher implements VelocityCipher {
        private final VelocityCipher delegate;
        private final AtomicBoolean closed = new AtomicBoolean();

        CountedCipher(VelocityCipher delegate) {
            this.delegate = delegate;
        }

        @Override
        public void process(ByteBuf source) {
            this.delegate.process(source);
        }

        @Override
        public BufferPreference preferredBufferType() {
            return this.delegate.preferredBufferType();
        }

        @Override
        public void close() {
            if (this.closed.compareAndSet(false, true)) {
                try {
                    this.delegate.close();
                } finally {
                    CIPHERS_FREED.incrementAndGet();
                }
            }
        }
    }
}
