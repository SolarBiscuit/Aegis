package com.solarbiscuit.aegis.gametest;

import com.solarbiscuit.aegis.Aegis;
import io.github.solarbiscuit.aegis.netty.codec.Headroom;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundKeepAlivePacket;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/** The mixin on vanilla's PacketEncoder: packets start after the headroom, and are otherwise unchanged. */
@GameTestHolder(Aegis.MOD_ID)
@PrefixGameTestTemplate(false)
public class HeadroomGameTest {
    @GameTest(template = "empty")
    public static void packetsAreEncodedWithHeadroom(GameTestHelper helper) {
        EmbeddedChannel ch = new EmbeddedChannel(new PacketEncoder(PacketFlow.CLIENTBOUND));
        ch.attr(Connection.ATTRIBUTE_PROTOCOL).set(ConnectionProtocol.PLAY);
        ClientboundKeepAlivePacket packet = new ClientboundKeepAlivePacket(0x1122334455667788L);
        ch.writeOutbound(packet);
        ByteBuf out = ch.readOutbound();
        int start = out.readerIndex();
        FriendlyByteBuf in = new FriendlyByteBuf(out);
        int id = in.readVarInt();
        long value = in.readLong();
        int left = in.readableBytes();
        out.release();
        ch.finishAndReleaseAll();
        if (start != Headroom.BYTES) {
            helper.fail("packet starts at " + start + ", expected " + Headroom.BYTES);
        }
        if (id != ConnectionProtocol.PLAY.getPacketId(PacketFlow.CLIENTBOUND, packet) || value != 0x1122334455667788L || left != 0) {
            helper.fail("packet changed: id " + id + ", value " + Long.toHexString(value) + ", " + left + " bytes left");
        }
        helper.succeed();
    }
}
