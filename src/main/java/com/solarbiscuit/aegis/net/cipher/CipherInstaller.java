package com.solarbiscuit.aegis.net.cipher;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.velocitypowered.natives.encryption.VelocityCipher;

import io.netty.channel.Channel;
import io.netty.channel.ChannelPipeline;

/**
 * Puts Aegis's cipher handlers in a pipeline (Connection.setEncryptionKey). Each handler frees its native cipher when it
 * is removed, so a cipher must either end up in the pipeline or be closed here:
 * <ul>
 * <li>Nothing is installed on a closed or unregistered channel (its pipeline may already be torn down, and a handler
 * added now would never be removed).</li>
 * <li>If adding the second handler fails (another mod renamed "prepender"), the first one is taken out again, so the
 * connection never decrypts without encrypting.</li>
 * </ul>
 * In both cases the caller lets vanilla's code run, which behaves as it would without Aegis.
 */
public final class CipherInstaller {
    private static final Logger LOGGER = LogManager.getLogger("Aegis");

    private CipherInstaller() {
    }

    /** Returns true if both handlers were added; false if both ciphers were closed and vanilla should run instead. */
    public static boolean install(Channel channel, VelocityCipher decryption, VelocityCipher encryption) {
        if (!channel.isOpen() || !channel.isRegistered()) {
            decryption.close();
            encryption.close();
            return false;
        }
        ChannelPipeline pipeline = channel.pipeline();
        AegisCipherDecoder decoder = new AegisCipherDecoder(decryption);
        boolean decoderAdded = false;
        try {
            pipeline.addBefore("splitter", "decrypt", decoder);
            decoderAdded = true;
            pipeline.addBefore("prepender", "encrypt", new AegisCipherEncoder(encryption));
            return true;
        } catch (RuntimeException e) {
            if (decoderAdded) {
                // Removing it runs handlerRemoved, which closes the decryption cipher.
                try {
                    pipeline.remove(decoder);
                } catch (RuntimeException ignored) {
                    // Already gone (and closed) through a pipeline teardown.
                }
            } else {
                decryption.close();
            }
            encryption.close();
            LOGGER.warn("Falling back to vanilla encryption for {}: {}", channel.remoteAddress(), e.toString());
            return false;
        }
    }
}
