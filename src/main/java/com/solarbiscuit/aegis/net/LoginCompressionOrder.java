package com.solarbiscuit.aegis.net;

import io.netty.channel.Channel;

/**
 * Vanilla turns compression on in the write-completion listener of ClientboundLoginCompressionPacket and sends
 * ClientboundGameProfilePacket right after. When the socket cannot take the first packet at once (a full send buffer),
 * the profile packet is encoded before the listener runs, goes out uncompressed, and the client (which already switched
 * to compression) disconnects with "Badly compressed packet".
 * <p>
 * The compression packet has passed every encoder as soon as its write ran on the event loop, so compression can be
 * turned on right then. Sending it and turning compression on happen in one event loop task:
 * <ul>
 * <li>any packet the server sends afterwards is queued behind that task, so it is compressed;</li>
 * <li>nothing the client sends can be read in between, so its first compressed packet always meets the decompressor.
 * Up to 0.5.3 the switch was a second task queued by the server thread after the send; on the first login after a start,
 * loading classes on the server thread between the two left a window of milliseconds in which a client's reply was
 * read without decompression.</li>
 * </ul>
 */
public final class LoginCompressionOrder {
    private LoginCompressionOrder() {
    }

    /**
     * Runs {@code send} (which writes the compression packet) and then {@code enable} on the channel's event loop, as one
     * task. Called from the event loop itself, both run inline: Connection.send writes inline there.
     */
    public static void sendThenEnable(Channel channel, Runnable send, Runnable enable) {
        if (channel.eventLoop().inEventLoop()) {
            send.run();
            enable.run();
        } else {
            channel.eventLoop().execute(() -> {
                send.run();
                enable.run();
            });
        }
    }
}
