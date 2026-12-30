package com.solarbiscuit.aegis.gametest;

import java.util.ArrayList;
import java.util.List;

import com.solarbiscuit.aegis.Aegis;
import com.solarbiscuit.aegis.net.stats.NetStats;
import com.solarbiscuit.aegis.net.stats.StatsReport;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.commands.CommandSource;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/** The mixins behind /aegis stats: real packets through the pipeline that Minecraft builds for a connection. */
@GameTestHolder(Aegis.MOD_ID)
@PrefixGameTestTemplate(false)
public class StatsGameTest {
    private static final ResourceLocation CHANNEL = new ResourceLocation("aegis", "stats_test");

    private static EmbeddedChannel connect(PacketFlow receiving, Connection connection) throws Exception {
        EmbeddedChannel ch = new EmbeddedChannel();
        Connection.configureSerialization(ch.pipeline(), receiving);
        ch.pipeline().addLast("packet_handler", connection);
        connection.channelActive(ch.pipeline().context("packet_handler"));
        connection.setProtocol(ConnectionProtocol.PLAY);
        connection.setupCompression(256, true);
        ch.runPendingTasks();
        return ch;
    }

    private static int bytesSent(EmbeddedChannel ch, Packet<?>... packets) {
        int bytes = 0;
        for (Packet<?> packet : packets) {
            ch.writeOutbound(packet);
            for (ByteBuf out; (out = ch.readOutbound()) != null; out.release()) {
                bytes += out.readableBytes();
            }
        }
        return bytes;
    }

    private static void expect(GameTestHelper helper, List<String> lines, String... parts) {
        if (lines.stream().noneMatch(l -> List.of(parts).stream().allMatch(l::contains))) {
            helper.fail("no line with " + List.of(parts) + " in " + String.join(" | ", lines));
        }
    }

    @GameTest(template = "empty")
    public static void packetsOfAServerConnectionAreCounted(GameTestHelper helper) throws Exception {
        helper.setBlock(new BlockPos(1, 2, 1), Blocks.OAK_SIGN);
        SignBlockEntity sign = (SignBlockEntity) helper.getBlockEntity(new BlockPos(1, 2, 1));
        sign.setText(new SignText().setMessage(0, Component.literal("a".repeat(300))), true);
        var chunk = helper.getLevel().getChunkAt(helper.absolutePos(new BlockPos(1, 2, 1)));
        NetStats.reset();

        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        EmbeddedChannel ch = connect(PacketFlow.SERVERBOUND, connection);
        ClientboundCustomPayloadPacket mod = new ClientboundCustomPayloadPacket(CHANNEL, new FriendlyByteBuf(Unpooled.buffer().writeZero(20_000)));
        int modBytes = bytesSent(ch, mod);
        int wire = modBytes + bytesSent(ch, new ClientboundKeepAlivePacket(1), new ClientboundKeepAlivePacket(2),
                new ClientboundLevelChunkWithLightPacket(chunk, helper.getLevel().getLightEngine(), null, null));

        // A packet from a client: id, channel, data; not compressed, so there is a 0 in front.
        FriendlyByteBuf packet = new FriendlyByteBuf(Unpooled.buffer());
        packet.writeVarInt(ConnectionProtocol.PLAY.getPacketId(PacketFlow.SERVERBOUND, new ServerboundCustomPayloadPacket(CHANNEL, new FriendlyByteBuf(Unpooled.EMPTY_BUFFER))));
        packet.writeResourceLocation(CHANNEL).writeZero(50);
        int raw = packet.readableBytes();
        ch.pipeline().remove("packet_handler"); // only the way there is tested, not what the packet does
        ch.writeInbound(Unpooled.buffer().writeByte(raw + 1).writeByte(0).writeBytes(packet));
        packet.release();
        ServerboundCustomPayloadPacket received = ch.readInbound();
        received.getData().release();

        connection.tick();
        ch.finishAndReleaseAll();

        List<String> sent = StatsReport.packets(true);
        expect(helper, sent, "  KeepAlive: 2 packets, 18 B, 22 B on the wire");
        expect(helper, sent, "  LevelChunkWithLight: 1 packets");
        expect(helper, sent, "  CustomPayload: 1 packets", modBytes + " B on the wire");
        expect(helper, StatsReport.overview(List.of()), "Sent: 4 packets", (wire < 1024 ? wire + " B" : String.format(java.util.Locale.ROOT, "%.1f KiB", wire / 1024.0)) + " on the wire");
        expect(helper, StatsReport.packets(false), "  CustomPayload: 1 packets, " + raw + " B, " + (raw + 2) + " B on the wire (100.0 % of all)");
        expect(helper, StatsReport.channels(), "  aegis:stats_test: 1 packets, 19.5 KiB", modBytes + " B on the wire");
        expect(helper, StatsReport.channels(), "  aegis:stats_test: 1 packets, " + raw + " B");
        expect(helper, StatsReport.blockEntities(), "  minecraft:sign: ", "sent, ", "the largest ");
        helper.setBlock(new BlockPos(1, 2, 1), Blocks.AIR);
        helper.succeed();
    }

    /** A client counts nothing, also in a game that is a client and a server in one. */
    @GameTest(template = "empty")
    public static void packetsOfAClientAreNot(GameTestHelper helper) throws Exception {
        NetStats.reset();
        Connection connection = new Connection(PacketFlow.CLIENTBOUND);
        EmbeddedChannel ch = connect(PacketFlow.CLIENTBOUND, connection);
        bytesSent(ch, new ServerboundCustomPayloadPacket(CHANNEL, new FriendlyByteBuf(Unpooled.buffer().writeZero(100))));
        connection.tick();
        ch.finishAndReleaseAll();
        if (((StatsReport.Holder) (Object) connection).aegis$stats() != null) {
            helper.fail("a client's connection has counters");
        }
        expect(helper, StatsReport.overview(List.of()), "Sent: 0 packets");
        expect(helper, StatsReport.channels(), "  none yet");
        helper.succeed();
    }

    @GameTest(template = "empty")
    public static void theCommandAnswers(GameTestHelper helper) {
        var server = helper.getLevel().getServer();
        for (String[] command : new String[][] {{"aegis stats", "Waiting to be sent: "}, {"aegis stats sent", "Sent packets"}, {"aegis stats received", "Received packets"},
                {"aegis stats channels", "Received on mods' channels"}, {"aegis stats blockentities", "Block entities in sent chunks"}, {"aegis stats players", "Players"},
                {"aegis stats reset", "start again"}, {"aegis", "stats=on"}}) {
            List<String> lines = new ArrayList<>();
            CommandSource console = new CommandSource() {
                @Override
                public void sendSystemMessage(Component message) {
                    lines.add(message.getString());
                }

                @Override
                public boolean acceptsSuccess() {
                    return true;
                }

                @Override
                public boolean acceptsFailure() {
                    return true;
                }

                @Override
                public boolean shouldInformAdmins() {
                    return false;
                }
            };
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSource(console), command[0]);
            expect(helper, lines, command[1]);
        }
        helper.succeed();
    }
}
