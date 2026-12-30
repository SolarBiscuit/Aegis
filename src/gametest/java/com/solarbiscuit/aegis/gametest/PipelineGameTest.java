package com.solarbiscuit.aegis.gametest;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;

import com.solarbiscuit.aegis.Aegis;
import com.solarbiscuit.aegis.config.AegisConfig;

import io.github.solarbiscuit.aegis.deflate.Deflate;
import io.github.solarbiscuit.aegis.netty.guard.EarlyRefusal;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.network.ServerConnectionListener;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/** The mixins that put aegis-netty's parts in place. */
@GameTestHolder(Aegis.MOD_ID)
@PrefixGameTestTemplate(false)
public class PipelineGameTest {
    /** The throttle sits on the channel that Minecraft listens on, in front of what makes connections. */
    @GameTest(template = "empty")
    public static void theListeningChannelRefusesEarly(GameTestHelper helper) throws Exception {
        ServerConnectionListener listener = new ServerConnectionListener(helper.getLevel().getServer());
        try {
            listener.startTcpServerListener(InetAddress.getLoopbackAddress(), 0);
            var field = ServerConnectionListener.class.getDeclaredField("channels");
            field.setAccessible(true);
            Channel channel = ((ChannelFuture) ((List<?>) field.get(listener)).get(0)).channel();
            if (!(channel.pipeline().first() instanceof EarlyRefusal)) {
                helper.fail("handlers on the listening channel: " + channel.pipeline().names());
            }
        } finally {
            listener.stop();
        }
        helper.succeed();
    }

    /** pipeline.natives reaches the handlers: without native code the bytes are vanilla's. */
    @GameTest(template = "empty")
    public static void theSettingForNativeCodeIsUsed(GameTestHelper helper) throws Exception {
        byte[] packet = new byte[5000];
        for (int i = 0; i < packet.length; i++) {
            packet[i] = (byte) (i * i % 61);
        }
        EmbeddedChannel vanilla = new EmbeddedChannel(new CompressionEncoder(256));
        byte[] expected = sent(vanilla, packet);
        vanilla.finishAndReleaseAll();
        boolean configured = AegisConfig.natives;
        try {
            for (boolean natives : new boolean[] {false, true}) {
                AegisConfig.natives = natives;
                EmbeddedChannel ch = new EmbeddedChannel();
                ch.pipeline().addLast("decoder", new io.netty.channel.ChannelDuplexHandler()).addLast("encoder", new io.netty.channel.ChannelDuplexHandler());
                Connection connection = new Connection(PacketFlow.SERVERBOUND);
                ch.pipeline().addLast("packet_handler", connection);
                ch.attr(Connection.ATTRIBUTE_PROTOCOL).set(ConnectionProtocol.LOGIN);
                connection.channelActive(ch.pipeline().context("packet_handler"));
                connection.setupCompression(256, true);
                boolean asVanilla = Arrays.equals(expected, sent(ch, packet));
                ch.finishAndReleaseAll();
                if (asVanilla != (!natives || !Deflate.backend().isNative())) {
                    helper.fail("pipeline.natives=" + natives + ", vanilla's bytes: " + asVanilla);
                }
            }
        } finally {
            AegisConfig.natives = configured;
        }
        helper.succeed();
    }

    private static byte[] sent(EmbeddedChannel ch, byte[] packet) {
        ch.writeOutbound(Unpooled.copiedBuffer(packet));
        ByteBuf out = ch.readOutbound();
        byte[] bytes = ByteBufUtil.getBytes(out);
        out.release();
        return bytes;
    }
}
