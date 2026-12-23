package com.solarbiscuit.aegis.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.solarbiscuit.aegis.config.AegisConfig;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.network.protocol.PacketFlow;

/** The 0.6.1 NBT quota for what clients send: which reads it applies to. The mixin itself is checked by NbtQuotaGameTest. */
class InboundScopeTest {
    private static final long VANILLA = 2097152L;

    @BeforeAll
    static void config() {
        AegisConfig.load();
    }

    /** Stands in for PacketDecoder and for Forge's packet handler: notes the quota in force for each frame. */
    private static final class QuotaProbe extends ChannelInboundHandlerAdapter {
        final List<Long> quotas = new ArrayList<>();

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ReferenceCountUtil.release(msg);
            this.quotas.add(Limits.nbtQuota(VANILLA));
        }
    }

    private static List<Long> quotasFor(PacketFlow receiving) {
        QuotaProbe probe = new QuotaProbe();
        EmbeddedChannel ch = new EmbeddedChannel(new AegisFrameDecoder(receiving), probe);
        ch.writeInbound(Unpooled.wrappedBuffer(new byte[] {1, 42, 1, 43}));
        ch.finishAndReleaseAll();
        return probe.quotas;
    }

    @Test
    void clientPacketsGetTheTighterQuotaAndServerPacketsDoNot() {
        assertEquals(List.of(8L << 20, 8L << 20), quotasFor(PacketFlow.SERVERBOUND));
        assertEquals(List.of(64L << 20, 64L << 20), quotasFor(PacketFlow.CLIENTBOUND));
        assertEquals(64L << 20, Limits.nbtQuota(VANILLA), "outside of a read (world loading, singleplayer): the general quota");
    }

    @Test
    void scopeEndsWhenAHandlerThrows() {
        EmbeddedChannel ch = new EmbeddedChannel(new AegisFrameDecoder(PacketFlow.SERVERBOUND));
        assertThrows(Exception.class, () -> ch.writeInbound(Unpooled.wrappedBuffer(new byte[] {-1, -1, -1, -1, -1, -1})));
        assertFalse(InboundScope.readingFromClient());
        ch.finishAndReleaseAll();
    }

    @Test
    void aLowerGeneralQuotaCapsBothAndVanillaIsTheFloor() {
        long general = AegisConfig.nbtQuota;
        try {
            AegisConfig.nbtQuota = 3L << 20;
            assertEquals(List.of(3L << 20, 3L << 20), quotasFor(PacketFlow.SERVERBOUND));
            AegisConfig.nbtQuota = 1;
            assertEquals(List.of(VANILLA, VANILLA), quotasFor(PacketFlow.SERVERBOUND));
        } finally {
            AegisConfig.nbtQuota = general;
        }
    }
}
