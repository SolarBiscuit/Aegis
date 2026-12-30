package com.solarbiscuit.aegis.gametest;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.solarbiscuit.aegis.Aegis;
import com.solarbiscuit.aegis.config.AegisConfig;
import com.solarbiscuit.aegis.net.Limits;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/** The mixin on Connection.tick, with the limits from the config: a real connection is closed above the hard cap, and not before. */
@GameTestHolder(Aegis.MOD_ID)
@PrefixGameTestTemplate(false)
public class SlowReaderGameTest {
    @GameTest(template = "empty")
    public static void tickClosesAConnectionThatFallsFarBehind(GameTestHelper helper) throws Exception {
        NioEventLoopGroup group = new NioEventLoopGroup(1);
        ByteBuf mib = Unpooled.directBuffer(1 << 20).writeZero(1 << 20);
        try (Socket client = new Socket()) {
            Connection connection = new Connection(PacketFlow.SERVERBOUND);
            CompletableFuture<Channel> accepted = new CompletableFuture<>();
            Channel listener = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast("packet_handler", connection);
                            accepted.complete(ch);
                        }
                    }).bind(InetAddress.getLoopbackAddress(), 0).sync().channel();
            client.connect((InetSocketAddress) listener.localAddress());
            Channel server = accepted.get(5, TimeUnit.SECONDS);
            server.eventLoop().submit(() -> {
            }).sync();

            connection.tick();
            // One buffer sent many times: this waits on the socket without taking the memory.
            long hardCap = Math.max(AegisConfig.slowReaderHardCap, AegisConfig.slowReaderSoftCap + Limits.clientbound());
            send(server, mib, hardCap - (16L << 20));
            connection.tick();
            send(server, mib, 0);
            boolean openBelow = server.isOpen();
            send(server, mib, 32L << 20);
            boolean openWithoutTick = server.isOpen();
            connection.tick();
            boolean closed = server.closeFuture().await(5, TimeUnit.SECONDS);
            server.close().sync();
            listener.close().sync();
            if (!openBelow || !openWithoutTick || !closed) {
                helper.fail("open below the hard cap: " + openBelow + "; above it before the tick: " + openWithoutTick + "; closed by the tick: " + closed);
            }
            if (mib.refCnt() != 1) {
                helper.fail("unsent packets not released: " + (mib.refCnt() - 1));
            }
        } finally {
            mib.release();
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
        helper.succeed();
    }

    /** Sends and waits until the Netty thread has done it. */
    private static void send(Channel channel, ByteBuf mib, long bytes) throws InterruptedException {
        for (long queued = 0; queued < bytes; queued += 1 << 20) {
            channel.write(mib.retainedDuplicate());
        }
        channel.flush();
        channel.eventLoop().submit(() -> {
        }).sync();
    }
}
