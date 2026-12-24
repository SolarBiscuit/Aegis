package com.solarbiscuit.aegis.gametest;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.solarbiscuit.aegis.Aegis;
import com.solarbiscuit.aegis.net.AegisFrameDecoder;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * FriendlyByteBuf.readNbt with the limits mixin applied: the same NBT, read by a handler behind the frame decoder (where
 * Forge decodes modded payloads), is refused when a client sent it and accepted when a server did.
 */
@GameTestHolder(Aegis.MOD_ID)
@PrefixGameTestTemplate(false)
public class NbtQuotaGameTest {
    @GameTest(template = "empty")
    public static void clientNbtHasATighterQuota(GameTestHelper helper) {
        CompoundTag big = new CompoundTag();
        for (int i = 0; i < 12; i++) {
            big.putByteArray("part" + i, new byte[1 << 20]); // 12 MiB: over the client quota (8), under the general one (64)
        }
        String fromClient = read(PacketFlow.SERVERBOUND, big);
        String fromServer = read(PacketFlow.CLIENTBOUND, big);
        CompoundTag small = new CompoundTag();
        small.putByteArray("part", new byte[4 << 20]); // over vanilla's 2 MiB, under the client quota
        String smallFromClient = read(PacketFlow.SERVERBOUND, small);

        if (!fromClient.contains("too big")) {
            helper.fail("12 MiB NBT from a client: " + fromClient);
        }
        if (!fromServer.equals("read") || !smallFromClient.equals("read")) {
            helper.fail("12 MiB NBT from a server: " + fromServer + "; 4 MiB from a client: " + smallFromClient);
        }
        helper.succeed();
    }

    /**
     * 0.8.1: readAnySizeNbt has no quota in vanilla, where a client's payload ends at 32767 bytes. Aegis raises that to
     * megabytes, so what a client sends needs the quota here too.
     */
    @GameTest(template = "empty")
    public static void unlimitedNbtFromAClientHasAQuotaToo(GameTestHelper helper) {
        // 1 MiB on the wire, but every empty compound counts 52 bytes: about 52 MiB.
        CompoundTag many = emptyCompounds(1 << 20);
        String fromClient = read(PacketFlow.SERVERBOUND, many, FriendlyByteBuf::readAnySizeNbt);
        String direct = read(PacketFlow.SERVERBOUND, many, buf -> buf.readNbt(NbtAccounter.UNLIMITED));
        String fromServer = read(PacketFlow.CLIENTBOUND, many, FriendlyByteBuf::readAnySizeNbt);
        String ownQuota = read(PacketFlow.SERVERBOUND, many, buf -> buf.readNbt(new NbtAccounter(1L << 30)));
        // The most a vanilla-sized payload can count for is accepted, so nothing that works without Aegis breaks.
        String vanillaSized = read(PacketFlow.SERVERBOUND, emptyCompounds(32_700), FriendlyByteBuf::readAnySizeNbt);

        if (!fromClient.contains("too big") || !direct.contains("too big")) {
            helper.fail("unlimited NBT from a client: " + fromClient + "; read directly: " + direct);
        }
        if (!fromServer.equals("read") || !vanillaSized.equals("read") || !ownQuota.equals("read")) {
            helper.fail("from a server: " + fromServer + "; vanilla-sized from a client: " + vanillaSized
                    + "; with a quota the mod chose: " + ownQuota);
        }
        helper.succeed();
    }

    private static CompoundTag emptyCompounds(int count) {
        ListTag list = new ListTag();
        for (int i = 0; i < count; i++) {
            list.add(new CompoundTag());
        }
        CompoundTag tag = new CompoundTag();
        tag.put("l", list);
        return tag;
    }

    private static String read(PacketFlow receiving, CompoundTag tag) {
        return read(receiving, tag, FriendlyByteBuf::readNbt);
    }

    private static String read(PacketFlow receiving, CompoundTag tag, Consumer<FriendlyByteBuf> reader) {
        AtomicReference<String> result = new AtomicReference<>("nothing arrived");
        EmbeddedChannel ch = new EmbeddedChannel(new AegisFrameDecoder(receiving), new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                ByteBuf buf = (ByteBuf) msg;
                try {
                    reader.accept(new FriendlyByteBuf(buf));
                    result.set("read");
                } catch (RuntimeException e) {
                    result.set(e.toString());
                } finally {
                    buf.release();
                }
            }
        });
        // Serverbound frames above 2 MiB are only accepted in PLAY.
        ch.attr(net.minecraft.network.Connection.ATTRIBUTE_PROTOCOL).set(net.minecraft.network.ConnectionProtocol.PLAY);
        FriendlyByteBuf body = new FriendlyByteBuf(Unpooled.buffer());
        body.writeNbt(tag);
        FriendlyByteBuf frame = new FriendlyByteBuf(Unpooled.buffer());
        frame.writeVarInt(body.readableBytes());
        frame.writeBytes(body);
        ch.writeInbound(Unpooled.wrappedBuffer(frame));
        ch.finishAndReleaseAll();
        return result.get();
    }
}
