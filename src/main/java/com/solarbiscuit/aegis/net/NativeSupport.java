package com.solarbiscuit.aegis.net;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.solarbiscuit.aegis.config.AegisConfig;

import io.github.solarbiscuit.aegis.deflate.Deflate;
import io.github.solarbiscuit.aegis.deflate.DeflateBackend;
import io.github.solarbiscuit.aegis.deflate.NativeCounters;

/**
 * The compression backend: whatever aegis-deflate picked for this system (libdeflate, or java.util.zip where that cannot run),
 * or java.util.zip if {@code pipeline.natives} is off. Every context holds memory outside the Java heap that only
 * {@code close()} gives back, so the number of live ones should return to its earlier value once connections close.
 */
public final class NativeSupport {
    private static final Logger LOGGER = LogManager.getLogger("Aegis");

    static {
        AegisConfig.load(); // normally already loaded by the mixin plugin; idempotent
    }

    private NativeSupport() {
    }

    /** Loads the library on a background thread, so the first player to join does not pay for it on a Netty thread. */
    public static void warmUpAsync() {
        Thread t = new Thread(() -> {
            try {
                LOGGER.info("Compression: {}", describe());
            } catch (Throwable e) {
                LOGGER.warn("Loading the compression library failed: {}", e.toString());
            }
        }, "Aegis native loader");
        t.setDaemon(true);
        t.start();
    }

    public static DeflateBackend backend() {
        return backend(AegisConfig.natives);
    }

    static DeflateBackend backend(boolean natives) {
        return natives ? Deflate.backend() : Deflate.javaBackend();
    }

    /** The backend, and what aegis-deflate reports about its choice: the system, and why a faster backend is not used. */
    public static String describe() {
        return describe(AegisConfig.natives);
    }

    static String describe(boolean natives) {
        return backend(natives).name() + (natives ? " [" + Deflate.loadReport() + "]" : " [pipeline.natives=false]");
    }

    /** The test scripts read "compressors N live". */
    public static String describeContexts() {
        return "compressors " + NativeCounters.live() + " live (" + NativeCounters.created() + " created)";
    }
}
