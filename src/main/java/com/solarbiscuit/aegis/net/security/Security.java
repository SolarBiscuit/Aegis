package com.solarbiscuit.aegis.net.security;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.solarbiscuit.aegis.Features;
import com.solarbiscuit.aegis.config.AegisConfig;

import io.netty.channel.Channel;
import io.netty.channel.ChannelOption;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.ScheduledFuture;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;

/**
 * Server-side connection security: the pre-login throttle, bans for protocol offences, and the security log. Only real
 * server connections are looked at (never singleplayer's in-memory connection, never the client side).
 */
public final class Security {
    private static final Logger LOGGER = LogManager.getLogger("Aegis");
    /** Set on a connection that counts as pending in the throttle, until it reaches PLAY or closes. */
    private static final AttributeKey<ConnectionThrottle.Ticket> PENDING = AttributeKey.valueOf("aegis_pending");

    /**
     * Everything read from config, published once through this one volatile field, so every thread (Netty threads and the
     * server thread calling {@link #loggedIn}) sees all of it. Up to 0.5.5 these were plain static fields and loggedIn
     * read the throttle without going through the volatile flag, a data race.
     */
    private static volatile State state;

    /** {@code throttle} null = throttle off. */
    private record State(ConnectionThrottle throttle, List<ConnectionThrottle.Cidr> trusted, SecurityLog log) {
    }

    private Security() {
    }

    private static State state() {
        State s = state;
        return s != null ? s : init();
    }

    private static State init() {
        synchronized (Security.class) {
            if (state != null) {
                return state;
            }
            // Parsed even with the throttle off: the security log (and so fail2ban) must skip trusted addresses too.
            List<ConnectionThrottle.Cidr> parsed = new ArrayList<>();
            for (String part : AegisConfig.trustedAddresses.split(",")) {
                if (part.isBlank()) {
                    continue;
                }
                try {
                    parsed.add(ConnectionThrottle.Cidr.parse(part));
                } catch (IllegalArgumentException e) {
                    LOGGER.warn("security.trustedAddresses: ignoring '{}' ({})", part.trim(), e.getMessage());
                }
            }
            List<ConnectionThrottle.Cidr> trusted = List.copyOf(parsed);
            LongSupplier clock = ConnectionThrottle.clock();
            ConnectionThrottle throttle = null;
            if (Features.CONNECTION_THROTTLE) {
                throttle = new ConnectionThrottle(AegisConfig.throttleConnections, AegisConfig.throttleWindowSeconds * 1000L,
                        AegisConfig.maxPendingPerAddress, AegisConfig.offenceBanSeconds * 1000L, trusted, clock);
            }
            SecurityLog log = new SecurityLog(Features.BLOCK_LOG ? logsDir().resolve("aegis-security.log") : null, clock);
            State s = new State(throttle, trusted, log);
            state = s;
            return s;
        }
    }

    private static Path logsDir() {
        try {
            Path dir = net.minecraftforge.fml.loading.FMLPaths.GAMEDIR.get();
            if (dir != null) {
                return dir.resolve("logs");
            }
        } catch (Throwable ignored) {
            // outside of FML
        }
        return Paths.get("logs");
    }

    private static InetAddress address(Channel channel) {
        SocketAddress remote = channel.remoteAddress();
        return remote instanceof InetSocketAddress isa && isa.getAddress() != null ? isa.getAddress() : null;
    }

    /**
     * A server connection became active. Closes it right away if its address is over a limit or banned; otherwise it
     * counts as pending until {@link #loggedIn} or until it closes.
     */
    public static void onConnect(Channel channel) {
        State s = state();
        ConnectionThrottle t = s.throttle();
        InetAddress address = address(channel);
        if (t == null || address == null) {
            return;
        }
        ConnectionThrottle.Ticket ticket = t.tryAccept(address);
        switch (ticket.verdict()) {
            case ALLOW -> {
                channel.attr(PENDING).set(ticket);
                channel.closeFuture().addListener(f -> ticket.leftPending());
            }
            case RATE -> refuse(s, channel, address, ticket, Offence.THROTTLE_RATE);
            case PENDING -> refuse(s, channel, address, ticket, Offence.THROTTLE_PENDING);
            case BANNED -> refuse(s, channel, address, ticket, Offence.BANNED);
            case UNTRACKED -> {
            }
        }
    }

    /**
     * Gives a server connection {@code security.handshakeTimeoutSeconds} to start logging in. One scheduled task per
     * connection, cancelled when it closes; nothing is added to the pipeline. A login has its own limit
     * (timeouts.loginTimeoutSeconds, counted in ticks by vanilla), so the task does nothing once LOGIN is reached.
     */
    public static void armHandshakeTimeout(Channel channel) {
        InetAddress address = address(channel);
        if (address == null || ConnectionThrottle.isExempt(address, state().trusted())) {
            return;
        }
        armHandshakeTimeout(channel, AegisConfig.handshakeTimeoutSeconds * 1000L,
                () -> offence(channel, Offence.PRE_LOGIN_TIMEOUT, "no login after " + AegisConfig.handshakeTimeoutSeconds + " s"));
    }

    static void armHandshakeTimeout(Channel channel, long millis, Runnable onTimeout) {
        if (!channel.isOpen()) {
            return; // the throttle just refused it
        }
        ScheduledFuture<?> timeout = channel.eventLoop().schedule(() -> {
            ConnectionProtocol protocol = channel.attr(Connection.ATTRIBUTE_PROTOCOL).get();
            if (channel.isOpen() && (protocol == ConnectionProtocol.HANDSHAKING || protocol == ConnectionProtocol.STATUS)) {
                abort(channel);
                onTimeout.run();
            }
        }, millis, TimeUnit.MILLISECONDS);
        channel.closeFuture().addListener(f -> timeout.cancel(false));
    }

    private static void refuse(State s, Channel channel, InetAddress address, ConnectionThrottle.Ticket ticket, Offence reason) {
        abort(channel);
        s.log().record(address, ticket.key(), reason, null);
    }

    /**
     * Closes a refused connection with a TCP reset (SO_LINGER 0) instead of FIN, so the server keeps no TIME_WAIT entry
     * per refused socket during a connection flood. Still a normal Netty close: the pipeline and Connection see it.
     */
    static void abort(Channel channel) {
        try {
            channel.config().setOption(ChannelOption.SO_LINGER, 0);
        } catch (RuntimeException ignored) {
            // A transport without SO_LINGER (in-memory, embedded): a plain close is fine.
        }
        channel.close();
    }

    /** A server connection reached PLAY: it no longer counts against its address's pending limit. */
    public static void loggedIn(Channel channel) {
        ConnectionThrottle.Ticket ticket = channel.attr(PENDING).get();
        if (ticket != null) {
            ticket.leftPending();
        }
    }

    /**
     * The slow-reader guard is about to close a connection. Always leaves a line in the console, also where offences are
     * not logged (loopback, trusted addresses, throttle off): the player would otherwise vanish without a reason.
     */
    static void slowReader(Channel channel, String detail) {
        State s = state();
        InetAddress address = address(channel);
        if (address == null || ConnectionThrottle.isExempt(address, s.trusted())) {
            LOGGER.warn("Connection from {} closed: {} - {}", channel.remoteAddress(), Offence.SLOW_READER, detail);
        } else {
            s.log().record(address, Offence.SLOW_READER, detail);
        }
    }

    /**
     * The decoder of a server connection rejected what the client sent. Logs it and, for offences no real client
     * commits, bans the address for security.offenceBanSeconds. The caller still throws, which closes the connection.
     */
    public static void offence(Channel channel, Offence reason, String detail) {
        if (!Features.SECURITY_LOG_ANY) {
            return;
        }
        State s = state();
        InetAddress address = address(channel);
        if (address == null) {
            return;
        }
        if (ConnectionThrottle.isExempt(address, s.trusted())) {
            return; // loopback / trusted: neither banned nor logged (behind a proxy this would be the proxy)
        }
        ConnectionThrottle t = s.throttle();
        if (reason.bans && t != null) {
            t.ban(address);
        }
        s.log().record(address, t != null ? t.countedBy(address) : AddressKey.of(address), reason, detail);
    }
}
