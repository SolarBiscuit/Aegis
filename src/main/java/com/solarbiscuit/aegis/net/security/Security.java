package com.solarbiscuit.aegis.net.security;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.solarbiscuit.aegis.Features;
import com.solarbiscuit.aegis.config.AegisConfig;
import com.solarbiscuit.aegis.net.Limits;

import io.github.solarbiscuit.aegis.netty.guard.AddressBlock;
import io.github.solarbiscuit.aegis.netty.guard.ConnectionGuard;
import io.github.solarbiscuit.aegis.netty.guard.EarlyRefusal;
import io.github.solarbiscuit.aegis.netty.guard.GuardSettings;
import io.github.solarbiscuit.aegis.netty.guard.OffenceListener;
import io.github.solarbiscuit.aegis.netty.guard.SecurityLog;
import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Aegis's settings for aegis-netty's {@link ConnectionGuard}: the throttle before login, bans for wrong data, the time to log in, slow
 * readers and the security log. Only for real server connections (never singleplayer's in-memory connection, never the client side).
 */
public final class Security {
    private static final Logger LOGGER = LogManager.getLogger("Aegis");
    private static final String PROXY_HINT = "If all your players come from one address (a proxy, load balancer or NAT), add it to "
            + "security.trustedAddresses in config/aegis.properties, or set security.connectionThrottle=false.";

    /** Of the running server. Made when it is first needed, dropped when the server stops: a game can start several in a row. */
    private static volatile State state;

    private record State(ConnectionGuard guard, SecurityLog log) {
    }

    private Security() {
    }

    private static ConnectionGuard guard() {
        State s = state;
        return s != null ? s.guard() : create();
    }

    private static synchronized ConnectionGuard create() {
        if (state == null) {
            SecurityLog log = new SecurityLog(LOGGER::warn, Features.BLOCK_LOG ? logsDir().resolve("aegis-security.log") : null, PROXY_HINT);
            state = new State(new ConnectionGuard(settings(), log), log);
        }
        return state.guard();
    }

    /** The server has stopped: writes what is left of the log and ends its thread. */
    public static synchronized void serverStopped() {
        State s = state;
        state = null;
        if (s != null) {
            s.log().close();
        }
    }

    /** What the config says, for the modules that are on. */
    static GuardSettings settings() {
        // Trusted addresses also with the throttle off: the security log (and so fail2ban) must skip them too.
        GuardSettings.Builder settings = GuardSettings.builder().trusted(trusted(AegisConfig.trustedAddresses))
                .banTime(Duration.ofSeconds(AegisConfig.offenceBanSeconds));
        if (Features.CONNECTION_THROTTLE) {
            settings.throttle(AegisConfig.throttleConnections, Duration.ofSeconds(AegisConfig.throttleWindowSeconds), AegisConfig.maxPendingPerAddress);
        } else {
            settings.noThrottle();
        }
        if (Features.SLOW_READER_GUARD) {
            settings.slowReaders(AegisConfig.slowReaderSoftCap, hardCap(AegisConfig.slowReaderHardCap, AegisConfig.slowReaderSoftCap, Limits.clientbound()),
                    Duration.ofSeconds(AegisConfig.slowReaderStallSeconds));
        } else {
            settings.noSlowReaders();
        }
        return settings.build();
    }

    /** One packet of the largest allowed size must fit on top of the soft cap, or sending it would end the connection. */
    static long hardCap(long configured, long softCap, long largestPacket) {
        return Math.max(configured, softCap + largestPacket);
    }

    static List<AddressBlock> trusted(String list) {
        List<AddressBlock> blocks = new ArrayList<>();
        for (String part : list.split(",")) {
            if (part.isBlank()) {
                continue;
            }
            try {
                blocks.add(AddressBlock.parse(part.trim()));
            } catch (IllegalArgumentException e) {
                LOGGER.warn("security.trustedAddresses: ignoring '{}' ({})", part.trim(), e.getMessage());
            }
        }
        return blocks;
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

    /**
     * Refuses connections where the server accepts them, before they get a pipeline and a Netty thread.
     *
     * @param listener the channel that listens
     */
    public static void protectListener(Channel listener) {
        if (listener.pipeline().get(EarlyRefusal.class) == null) { // it is there already if another mod kept vanilla from opening a new one
            listener.pipeline().addFirst("aegis_early_refusal", new EarlyRefusal(guard()));
        }
    }

    /**
     * A server connection became active. Counts it if {@link #protectListener} has not done so: another mod can open a listening channel of its
     * own, and Netty leaves a new handler out for a moment. The guard counts each connection once.
     */
    public static void onConnect(Channel channel) {
        guard().connected(channel);
    }

    /** A server connection reached PLAY: it no longer counts against its address's pending limit. */
    public static void loggedIn(Channel channel) {
        guard().loggedIn(channel);
    }

    /**
     * Gives a server connection {@code security.handshakeTimeoutSeconds} to start logging in. A login has its own limit
     * (timeouts.loginTimeoutSeconds, counted in ticks by vanilla), so nothing happens once LOGIN is reached.
     */
    public static void armHandshakeTimeout(Channel channel) {
        guard().limitLogin(channel, Duration.ofSeconds(AegisConfig.handshakeTimeoutSeconds), () -> beforeLogin(channel));
    }

    static boolean beforeLogin(Channel channel) {
        ConnectionProtocol protocol = channel.attr(Connection.ATTRIBUTE_PROTOCOL).get();
        return protocol == ConnectionProtocol.HANDSHAKING || protocol == ConnectionProtocol.STATUS;
    }

    /** Server thread, once per connection and tick. Costs one volatile read while little is waiting. */
    public static void checkUnsent(Channel channel) {
        guard().checkUnsent(channel);
    }

    /**
     * Who is told about wrong data on a connection that receives {@code receiving} packets. Nobody on a client, and nobody with both the
     * throttle and the log off (also behind a proxy, whose address it would be).
     */
    public static OffenceListener listener(PacketFlow receiving) {
        return receiving == PacketFlow.SERVERBOUND && Features.SECURITY_LOG_ANY
                ? (channel, offence, detail) -> guard().offence(channel, offence, detail) : OffenceListener.NONE;
    }
}
