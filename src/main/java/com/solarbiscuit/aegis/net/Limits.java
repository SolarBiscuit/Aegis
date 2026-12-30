package com.solarbiscuit.aegis.net;

import com.solarbiscuit.aegis.Features;
import com.solarbiscuit.aegis.config.AegisConfig;

import io.github.solarbiscuit.aegis.netty.codec.SizeLimits;
import io.netty.channel.Channel;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Packet size limits, by direction. Packet Fixer raised every limit to "unlimited" for both directions, which let any
 * unauthenticated client make a server buffer up to 2 GiB per connection (frame length) or allocate the claimed
 * decompressed size of a tiny packet up front. Here:
 * <ul>
 * <li>Clientbound (what a server sends, what a client accepts) is raised to {@code clientboundMaxPacketSize} in every
 * protocol state, because Forge syncs registries during login.</li>
 * <li>Serverbound is only raised once the connection is in the PLAY state; handshake/status/login keep the vanilla
 * limits.</li>
 * </ul>
 */
public final class Limits {
    /** Vanilla frame length limit: a 3 byte VarInt. */
    public static final int VANILLA_MAX_FRAME = (1 << 21) - 1;
    /** Vanilla's quota in FriendlyByteBuf.readNbt(). */
    private static final long VANILLA_NBT_QUOTA = 2097152L;
    /** Vanilla CompressionDecoder.MAXIMUM_UNCOMPRESSED_LENGTH. */
    public static final int VANILLA_MAX_UNCOMPRESSED = 8 * 1024 * 1024;

    private Limits() {
    }

    public static int clientbound() {
        return Features.LIMITS ? AegisConfig.clientboundMaxPacket : VANILLA_MAX_UNCOMPRESSED;
    }

    public static int serverboundPlay() {
        return Features.LIMITS ? AegisConfig.serverboundMaxPacket : VANILLA_MAX_UNCOMPRESSED;
    }

    /**
     * Largest frame (compressed packet incl. its header) a pipeline that receives {@code receiving} packets accepts.
     */
    public static int maxInboundFrame(PacketFlow receiving, Channel channel) {
        if (!Features.LIMITS) {
            return VANILLA_MAX_FRAME;
        }
        if (receiving == PacketFlow.CLIENTBOUND) {
            return Math.max(VANILLA_MAX_FRAME, clientbound());
        }
        return isPlay(channel) ? Math.max(VANILLA_MAX_FRAME, serverboundPlay()) : VANILLA_MAX_FRAME;
    }

    /** Largest decompressed packet a pipeline that receives {@code receiving} packets accepts. */
    public static int maxInboundUncompressed(PacketFlow receiving, Channel channel) {
        if (!Features.LIMITS) {
            return VANILLA_MAX_UNCOMPRESSED;
        }
        if (receiving == PacketFlow.CLIENTBOUND) {
            return Math.max(VANILLA_MAX_UNCOMPRESSED, clientbound());
        }
        return isPlay(channel) ? Math.max(VANILLA_MAX_UNCOMPRESSED, serverboundPlay()) : VANILLA_MAX_UNCOMPRESSED;
    }

    /** The limits above for aegis-netty, for a pipeline that receives {@code receiving} packets. */
    public static SizeLimits inbound(PacketFlow receiving) {
        return new SizeLimits() {
            @Override
            public int maxFrame(Channel channel) {
                return maxInboundFrame(receiving, channel);
            }

            @Override
            public int maxPacket(Channel channel) {
                return maxInboundUncompressed(receiving, channel);
            }

            @Override
            public String note(Channel channel) {
                return receiving == PacketFlow.CLIENTBOUND || isPlay(channel) ? setting(receiving) : ""; // before login no setting changes it
            }
        };
    }

    /** The limits for what is sent in direction {@code sending}. */
    public static SizeLimits outbound(PacketFlow sending) {
        return new SizeLimits() {
            @Override
            public int maxFrame(Channel channel) {
                return maxOutboundFrame(sending);
            }

            @Override
            public int maxPacket(Channel channel) {
                return maxOutbound(sending);
            }

            @Override
            public String note(Channel channel) {
                return setting(sending);
            }
        };
    }

    private static String setting(PacketFlow direction) {
        return " (Aegis limits." + (!Features.LIMITS ? "enabled" : direction == PacketFlow.CLIENTBOUND ? "clientboundMaxPacketSize" : "serverboundMaxPacketSize") + ")";
    }

    /** Largest packet that may be sent in direction {@code sending}. */
    public static int maxOutbound(PacketFlow sending) {
        if (!Features.LIMITS) {
            return VANILLA_MAX_UNCOMPRESSED;
        }
        return sending == PacketFlow.CLIENTBOUND ? clientbound() : serverboundPlay();
    }

    /** Largest frame that may be sent in direction {@code sending}. */
    public static int maxOutboundFrame(PacketFlow sending) {
        if (!Features.LIMITS) {
            return VANILLA_MAX_FRAME;
        }
        return Math.max(VANILLA_MAX_FRAME, maxOutbound(sending));
    }

    /**
     * NBT size quota for the packet being read on this thread. NBT is the one place where a small packet turns into many
     * objects (an empty tag in a list costs a byte on the wire and 100 times that on the heap), so what a client sends
     * gets a tighter quota than what a server sends. A lower {@code limits.nbtQuota} still caps both.
     */
    public static long nbtQuota(long vanilla) {
        long quota = AegisConfig.nbtQuota;
        if (InboundScope.readingFromClient()) {
            quota = Math.min(quota, AegisConfig.serverboundNbtQuota);
        }
        return Math.max(vanilla, quota);
    }

    /**
     * "Unlimited" NBT gets the client quota when a client sent it. Vanilla needs no quota there because a client's
     * payload ends at 32767 bytes; these limits raise that to megabytes, and each byte can become a 52-byte object. The
     * quota (at least 2 MiB) stays above the 1.7 MB a vanilla-sized payload can count for. A quota that a mod chose
     * itself is left alone.
     */
    public static NbtAccounter clientNbtAccounter(NbtAccounter accounter) {
        return accounter == NbtAccounter.UNLIMITED && InboundScope.readingFromClient()
                ? new NbtAccounter(nbtQuota(VANILLA_NBT_QUOTA)) : accounter;
    }

    private static boolean isPlay(Channel channel) {
        return channel != null && channel.attr(Connection.ATTRIBUTE_PROTOCOL).get() == ConnectionProtocol.PLAY;
    }
}
