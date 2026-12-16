package com.solarbiscuit.aegis.net.compression;

import java.util.List;

import com.solarbiscuit.aegis.net.Limits;
import com.solarbiscuit.aegis.net.NativeSupport;
import com.solarbiscuit.aegis.net.QuietDecoderException;
import com.solarbiscuit.aegis.net.VarInts;
import com.solarbiscuit.aegis.net.security.Offence;
import com.solarbiscuit.aegis.net.security.Security;
import com.velocitypowered.natives.compression.VelocityCompressor;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.MessageToMessageDecoder;
import net.minecraft.network.protocol.PacketFlow;

/**
 * Decompression (Krypton/Velocity design) with the checks vanilla, Krypton and Packet Fixer were missing:
 * <ul>
 * <li>The claimed decompressed size is checked against the direction's limit before anything is allocated, on the
 * client too (vanilla and Krypton only check on the server; Packet Fixer turned the check into "unlimited", so one
 * small packet could make the receiver allocate up to 2 GiB).</li>
 * <li>A claimed size the compressed data cannot possibly produce (deflate expands at most ~1032x) is rejected.</li>
 * <li>Decompression never writes past the claimed size and must produce exactly that many bytes (Velocity's Java
 * fallback grew the output buffer without bound, vanilla left trailing zero bytes on short streams).</li>
 * <li>Uncompressed packets are passed on as a slice, not copied.</li>
 * </ul>
 */
public class AegisCompressDecoder extends MessageToMessageDecoder<ByteBuf> {
    private final SharedCompressor compressor;
    private final PacketFlow receiving;
    /**
     * Threshold and validate flag as one value, so a packet never sees the new threshold with the old flag: setupCompression
     * may change them from outside the event loop.
     */
    private volatile Settings settings;

    private record Settings(int threshold, boolean validate) {
    }

    public AegisCompressDecoder(SharedCompressor compressor, PacketFlow receiving, int threshold, boolean validate) {
        this.compressor = compressor;
        this.receiving = receiving;
        this.settings = new Settings(threshold, validate);
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
        if (!in.isReadable()) {
            return;
        }
        int claimed;
        try {
            claimed = VarInts.read(in);
        } catch (IndexOutOfBoundsException | DecoderException e) {
            // The frame ends inside the size VarInt, or the VarInt is longer than 5 bytes.
            throw reject(ctx, Offence.BAD_COMPRESSION, "Badly compressed packet - bad size field");
        }
        if (claimed == 0) {
            out.add(in.retainedSlice());
            return;
        }
        if (claimed < 0) {
            throw reject(ctx, Offence.BAD_COMPRESSION, "Badly compressed packet - negative size " + claimed);
        }
        Settings settings = this.settings;
        if (settings.validate() && claimed < settings.threshold()) {
            throw reject(ctx, Offence.BAD_COMPRESSION, "Badly compressed packet - size of " + claimed + " is below server threshold of " + settings.threshold());
        }
        int max = Limits.maxInboundUncompressed(this.receiving, ctx.channel());
        if (claimed > max) {
            throw reject(ctx, Offence.COMPRESSION_BOMB, "Badly compressed packet - size of " + claimed + " is larger than the maximum of " + max
                    + " (Aegis limits." + (this.receiving == PacketFlow.CLIENTBOUND ? "clientbound" : "serverbound") + "MaxPacketSize)");
        }
        int compressed = in.readableBytes();
        if (claimed > compressed * Limits.MAX_DEFLATE_RATIO + 64) {
            throw reject(ctx, Offence.COMPRESSION_BOMB, "Badly compressed packet - " + compressed + " compressed bytes cannot inflate to " + claimed);
        }
        // A zlib stream that asks for a preset dictionary (FLG bit 5) makes no progress in Velocity's Java inflate loop,
        // which then spins the Netty thread forever. Nothing legitimate (vanilla, Velocity, libdeflate) sends one.
        if (compressed < 2 || (in.getByte(in.readerIndex() + 1) & 0x20) != 0) {
            throw reject(ctx, compressed < 2 ? Offence.BAD_COMPRESSION : Offence.PRESET_DICTIONARY,
                    "Badly compressed packet - " + (compressed < 2 ? "truncated zlib header" : "preset dictionary"));
        }

        VelocityCompressor c = this.compressor.get();
        ByteBuf source = NativeSupport.ensureCompatible(ctx.alloc(), c, in, false);
        // One spare byte: java.util.zip may need a last call with free output space to read the stream trailer. A
        // stream that really produces more than the claimed size fails the size check below or hits the cap.
        ByteBuf uncompressed = NativeSupport.preferredBuffer(ctx.alloc(), c, claimed + 1, claimed + 1);
        try {
            c.inflate(source, uncompressed, claimed);
            if (uncompressed.readableBytes() != claimed) {
                throw reject(ctx, Offence.BAD_COMPRESSION, "Badly compressed packet - decompressed to " + uncompressed.readableBytes() + " bytes instead of " + claimed);
            }
            out.add(uncompressed);
        } catch (Throwable t) {
            uncompressed.release();
            if (t instanceof DecoderException de) {
                throw de;
            }
            if (this.receiving == PacketFlow.SERVERBOUND) {
                Security.offence(ctx.channel(), Offence.BAD_COMPRESSION, "invalid zlib stream: " + t);
            }
            throw new DecoderException("Badly compressed packet", t);
        } finally {
            source.release();
        }
    }

    /**
     * Reports an offence when this is a server receiving from a client, and returns the exception to throw (without a
     * stack trace: the message names the problem, and hostile input should not cost a stack walk).
     */
    private DecoderException reject(ChannelHandlerContext ctx, Offence offence, String message) {
        if (this.receiving == PacketFlow.SERVERBOUND) {
            Security.offence(ctx.channel(), offence, message);
        }
        return new QuietDecoderException(message);
    }

    public void setThreshold(int threshold, boolean validate) {
        this.settings = new Settings(threshold, validate);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        this.compressor.release();
    }
}
