package com.solarbiscuit.aegis.net.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.timeout.ReadTimeoutHandler;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;

/**
 * The 0.6.1 handshake timeout. Vanilla's only limit before login is the read timeout, which starts over with every byte.
 */
class HandshakeTimeoutTest {
    private static final long TIMEOUT = 300;

    private static EmbeddedChannel connection(ConnectionProtocol protocol) {
        EmbeddedChannel ch = new EmbeddedChannel(new ReadTimeoutHandler(30));
        ch.attr(Connection.ATTRIBUTE_PROTOCOL).set(protocol);
        return ch;
    }

    /** Sends one byte every 20 ms, like a Slowloris client, for {@code millis}. */
    private static void trickle(EmbeddedChannel ch, long millis) throws InterruptedException {
        long end = System.nanoTime() + millis * 1_000_000;
        while (System.nanoTime() < end && ch.isOpen()) {
            ch.writeInbound(Unpooled.wrappedBuffer(new byte[1]));
            Thread.sleep(20);
            ch.runPendingTasks();
        }
    }

    @Test
    void tricklingClientIsClosedAtTheDeadline() throws Exception {
        for (ConnectionProtocol protocol : new ConnectionProtocol[] {ConnectionProtocol.HANDSHAKING, ConnectionProtocol.STATUS}) {
            AtomicInteger timeouts = new AtomicInteger();
            EmbeddedChannel ch = connection(protocol);
            Security.armHandshakeTimeout(ch, TIMEOUT, timeouts::incrementAndGet);
            trickle(ch, TIMEOUT / 3);
            assertTrue(ch.isOpen(), "not before the deadline");
            trickle(ch, 5_000);
            assertFalse(ch.isOpen(), protocol + ": bytes arriving do not extend it");
            assertEquals(1, timeouts.get());
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void clientThatStartedLoggingInIsLeftToTheLoginLimit() throws Exception {
        for (ConnectionProtocol protocol : new ConnectionProtocol[] {ConnectionProtocol.LOGIN, ConnectionProtocol.PLAY}) {
            AtomicInteger timeouts = new AtomicInteger();
            EmbeddedChannel ch = connection(ConnectionProtocol.HANDSHAKING);
            Security.armHandshakeTimeout(ch, TIMEOUT, timeouts::incrementAndGet);
            ch.attr(Connection.ATTRIBUTE_PROTOCOL).set(protocol);
            trickle(ch, TIMEOUT * 2);
            assertTrue(ch.isOpen(), protocol.name());
            assertEquals(0, timeouts.get());
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void closedConnectionLeavesNoTimerBehind() {
        EmbeddedChannel ch = connection(ConnectionProtocol.STATUS);
        Security.armHandshakeTimeout(ch, 60_000, () -> {
        });
        ch.pipeline().remove(ReadTimeoutHandler.class); // the only other timer
        assertTrue(ch.runScheduledPendingTasks() > 0, "armed");
        ch.close();
        assertEquals(-1, ch.runScheduledPendingTasks(), "cancelled on close: a flood of pings leaves no timers behind");

        // Refused by the throttle before the timeout was armed: nothing to schedule.
        Security.armHandshakeTimeout(ch, 60_000, () -> {
        });
        assertEquals(-1, ch.runScheduledPendingTasks());
        ch.finishAndReleaseAll();
    }

    @Test
    void timeoutIsNotABanReason() {
        assertFalse(Offence.PRE_LOGIN_TIMEOUT.bans);
    }
}
