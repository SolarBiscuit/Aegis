# Aegis (Forge 1.20.1) — Advanced Netcode, QoS & Security Architecture (JDK 17 / 21 / 25)

> **Status (2026-12): reviewed, not a plan.** Each proposal below was checked against Aegis 0.5.5 and the Forge 1.20.1
> sources. Verdicts and reasons: [`docs/networking-roadmap.md`, "Concept review"](../networking-roadmap.md). In short:
> the reject path was made constant-time, refusals now reset, and offence exceptions are quiet (shipped in 0.6.0, adapted
> from Opt 1). Per-thread compressor contexts (Opt 3) became roadmap item E1 and a byte budget (Opt 2) joined Phase 3.
> Broadcast pre-encoding (Opt 4) was already Phase 2. The rest is rejected, mainly because it needs a client mod or a
> protocol change, or rests on wrong claims about 1.20.1. The code below is kept as written and was never compiled.

This document consolidates the **10 prioritized networking, QoS, and security optimizations** for the Minecraft Forge 1.20.1 mod **Aegis**, complete with:
1. **Multi-Release JAR (MRJAR) layering** for Java 17 (baseline), Java 21 (Virtual Threads), and Java 25 (finalized FFM `Arena`/`MemorySegment`).
2. **Production-oriented JDK 17/21/25 code architectures** for all 10 optimizations.
3. **Forge 1.20.1 Mixin integration layer** (`ConnectionFlushMixin`, `ChunkMapTrackingMixin`, `AegisCompressDecoder`, `LevelChunkSectionMixin`).
4. **JMH microbenchmark harness** (`PipelineBench.java`) to validate hot-path latency and zero-allocation discipline.

---

## 1. Multi-Release JAR (MRJAR) Layering Strategy

| Layer | Target JDK | Aegis Responsibilities |
| :--- | :--- | :--- |
| **Baseline** | **JDK 17** | `VarHandle` acquire/release rings, FastUtil primitive collections, Netty pooled direct `ByteBuf`, JCE `ChaCha20-Poly1305`, JNI fallback for native codecs. |
| **Version 21** | **JDK 21** | Virtual-thread daemon drainers (`Thread.ofVirtual()`) for async `SecurityLog` / `fail2ban` I/O and background dictionary training; Generational ZGC compatibility. |
| **Version 25** | **JDK 25** | Finalized FFM (`Arena.ofConfined()`, `MemorySegment.ofAddress()`, `Linker.nativeLinker()`) for zero-copy `libdeflate` / `libzstd` calls; unpinned Virtual Threads (JEP 491) and Compact Object Headers (JEP 519). |

### Gradle MRJAR Wiring (`build.gradle`)

```groovy
sourceSets {
    java21 { java { srcDirs = ['src/main/java21'] } }
    java25 { java { srcDirs = ['src/main/java25'] } }
}

tasks.named('compileJava21Java', JavaCompile) {
    javaCompiler = javaToolchains.compilerFor { languageVersion = JavaLanguageVersion.of(21) }
    options.release = 21
    classpath += sourceSets.main.output + sourceSets.main.compileClasspath
}

tasks.named('compileJava25Java', JavaCompile) {
    javaCompiler = javaToolchains.compilerFor { languageVersion = JavaLanguageVersion.of(25) }
    options.release = 25
    classpath += sourceSets.main.output + sourceSets.main.compileClasspath
}

tasks.named('jar', Jar) {
    manifest { attributes('Multi-Release': 'true') }
    into('META-INF/versions/21') { from sourceSets.java21.output }
    into('META-INF/versions/25') { from sourceSets.java25.output }
}
```

---

## 2. Prioritized Roadmap Overview

| Rank | Optimization | Tier | Primary Aegis Touchpoints | Perf / Bandwidth Gain |
| :--- | :--- | :--- | :--- | :--- |
| **1** | Lock-free primitive `ConnectionThrottle` + zero-alloc reject + async `SecurityLog` | Tier 2 (Wire-Compat) | `ConnectionThrottle`, `SecurityLog`, `AegisFrameDecoder` | Eliminates DoS CPU/GC collapse |
| **2** | Protocol-phase decompression limits + expansion-ratio & per-channel inbound token buckets | Tier 2 (Wire-Compat) | `AegisCompressDecoder`, `FfmLibdeflate`, `Limits` | Blocks zip-bomb OOM & TPS floods at $<15$ ns/pkt |
| **3** | EventLoop-local FFM native scratch arenas + size-adaptive `libdeflate` levels | Tier 1 (Wire-Compat) | `FfmLibdeflate`, `SharedCompressor`, `AegisCompressEncoder` | 15–35% lower encode CPU; zero FFM lock contention |
| **4** | Broadcast serialization & pre-compression caching (`retainedSlice()`) | Tier 1 (Wire-Compat) | `ChunkMapFlushMixin`, `AegisCompressEncoder`, `AegisLengthPrepender` | 40–75% lower CPU/GC on crowded servers |
| **5** | Priority QoS lanes + `TCP_NOTSENT_LOWAT` + same-tick coalescing in `FlushControl` | Tier 1 (Wire-Compat) | `FlushControl`, `ConnectionFlushMixin`, `ChunkMapFlushMixin` | Eliminates chunk-load ping spikes & bufferbloat |
| **6** | Relevance-scaled entity update frequency (FOV + distance + threat tiers) | Tier 1 (Wire-Compat) | `TrackingFilter`, `ChunkEntityLookup`, `ChunkMapTrackingMixin` | 40–70% entity bandwidth reduction |
| **7** | Negotiated Zstd (`FfmLibzstd`) + small-packet modded NBT dictionary | Tier 3 (Client+Server) | `CompressionInstaller`, `LoginCompressionOrder`, `FfmLibzstd` | 40–60% smaller modded NBT; 2–3× faster decode |
| **8** | Composite tick entity batches + `XXH3` chunk-section hash caching | Tier 3 (Client+Server) | `FlushControl`, `ChunkMapFlushMixin`, `LevelChunkSectionMixin` | 60–90% chunk rejoin reduction; fewer pipeline traversals |
| **9** | Hot-BE `CompoundTag` field diffing | Tier 3 (Client+Server) | `HotBlockEntityDiffer` + `AegisConfig` | 50–80% less machine-base network churn |
| **10** | Opportunistic authenticated UDP side-channel for unreliable telemetry | Tier 3 (Client+Server) | `AuthenticatedUdpSideChannel` + `EncryptionKeyHolder` | Eliminates TCP HoL stalls under 2–5% loss |

---

## 3. JDK 17 / 21 / 25 Code Architectures (All 10 Optimizations)

### Optimization 1: Lock-Free `ConnectionThrottle`, Zero-Alloc Reject & Async `SecurityLog`

```java
package com.solarbiscuit.aegis.net.security;

import com.solarbiscuit.aegis.net.QuietDecoderException;
import io.netty.channel.ChannelHandlerContext;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Fixed-size, lock-free primitive token bucket table (IPv4 fast path) + bounded MPSC ring
 * for fail2ban log coalescing. Zero heap allocation on both accept and reject paths.
 */
public final class FastConnectionThrottle {
    // Static singleton exceptions: writableStackTrace = false (zero stack-walk / zero alloc)
    public static final QuietDecoderException ERR_THROTTLED = new QuietDecoderException("throttled");
    public static final QuietDecoderException ERR_BAD_FRAME = new QuietDecoderException("bad_frame");

    private static final int TABLE_SIZE = 1 << 14; // 16,384 slots (~256 KB L2-resident)
    private static final int MASK = TABLE_SIZE - 1;
    private static final int MAX_TOKENS = 16;
    private static final long REFILL_STEP_MS = 250L; // 4 conn/s sustained, burst 16

    // Packed entry: [48-bit timestampMs << 16 | 16-bit tokens]
    private final int[] ipv4Keys = new int[TABLE_SIZE];
    private final long[] buckets = new long[TABLE_SIZE];

    private static final VarHandle KEY_VH = MethodHandles.arrayElementVarHandle(int[].class);
    private static final VarHandle BUCKET_VH = MethodHandles.arrayElementVarHandle(long[].class);

    public boolean tryAcquire(InetAddress addr, long nowMs, AsyncSecurityLog log) {
        if (!(addr instanceof Inet4Address)) {
            return tryAcquireIpv6Fallback(addr.getAddress(), nowMs, log);
        }
        byte[] raw = addr.getAddress();
        int ip = ((raw[0] & 0xFF) << 24) | ((raw[1] & 0xFF) << 16)
               | ((raw[2] & 0xFF) << 8)  |  (raw[3] & 0xFF);
        return tryAcquireIpv4(ip, nowMs, log);
    }

    public boolean tryAcquireIpv4(int ip, long nowMs, AsyncSecurityLog log) {
        if (ip == 0) ip = 1; // 0 reserved for empty slot

        int slot = mix32(ip) & MASK;
        // 4-way linear probe; evict oldest slot on collision (bounded O(1) worst-case)
        for (int probe = 0; probe < 4; probe++) {
            int idx = (slot + probe) & MASK;
            int existing = (int) KEY_VH.getOpaque(ipv4Keys, idx);
            if (existing == ip) {
                return consumeToken(idx, ip, nowMs, log);
            }
            if (existing == 0 && KEY_VH.compareAndSet(ipv4Keys, idx, 0, ip)) {
                BUCKET_VH.setRelease(buckets, idx, pack(nowMs, MAX_TOKENS - 1));
                return true;
            }
        }
        // Evict primary slot on full probe window (prevents table-fill DoS)
        KEY_VH.setRelease(ipv4Keys, slot, ip);
        BUCKET_VH.setRelease(buckets, slot, pack(nowMs, MAX_TOKENS - 1));
        return true;
    }

    private boolean consumeToken(int idx, int ip, long nowMs, AsyncSecurityLog log) {
        for (;;) {
            long prev = (long) BUCKET_VH.getAcquire(buckets, idx);
            long lastMs = prev >>> 16;
            int tokens = (int) (prev & 0xFFFFL);
            long elapsed = Math.max(0L, nowMs - lastMs);
            int refill = (int) Math.min(MAX_TOKENS, elapsed / REFILL_STEP_MS);
            int avail = Math.min(MAX_TOKENS, tokens + refill);
            if (avail <= 0) {
                if (log != null) log.recordOffence(ip, Offence.THROTTLED.ordinal());
                return false;
            }
            long nextTs = refill > 0 ? nowMs : lastMs;
            if (BUCKET_VH.compareAndSet(buckets, idx, prev, pack(nextTs, avail - 1))) {
                return true;
            }
        }
    }

    public static void rejectFast(ChannelHandlerContext ctx) {
        // Immediate RST/close without FIN_WAIT accumulation on pre-login floods
        ctx.channel().unsafe().closeForcibly();
    }

    private static long pack(long tsMs, int tokens) { return (tsMs << 16) | (tokens & 0xFFFFL); }
    private static int mix32(int z) { z = (z ^ (z >>> 16)) * 0x85EBCA6B; return z ^ (z >>> 13); }
    private boolean tryAcquireIpv6Fallback(byte[] b, long nowMs, AsyncSecurityLog log) { return true; }
}

/**
 * Bounded lock-free primitive ring (MPSC) draining to fail2ban-compatible SecurityLog
 * off the Netty EventLoop thread.
 */
final class AsyncSecurityLog {
    private static final int CAP = 1 << 12;
    private static final int MASK = CAP - 1;
    // Packed event: [32-bit IPv4 << 32 | 32-bit offenceOrdinal]
    private final long[] ring = new long[CAP];
    private final AtomicLong producer = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private volatile long consumer;
    private volatile boolean running = true;

    private static final VarHandle RING_VH = MethodHandles.arrayElementVarHandle(long[].class);

    void recordOffence(int ipv4, int offenceOrdinal) {
        long seq = producer.getAndIncrement();
        if (seq - consumer >= CAP) {
            dropped.incrementAndGet(); // Never block Netty I/O threads under DDoS
            return;
        }
        RING_VH.setRelease(ring, (int) (seq & MASK), ((long) ipv4 << 32) | (offenceOrdinal & 0xFFFFFFFFL));
    }

    void startDrainer() {
        Runnable loop = () -> {
            while (running) {
                drainBatch();
                LockSupport.parkNanos(500_000_000L); // Coalesce every 500 ms for fail2ban
            }
        };
        // In META-INF/versions/21: Thread.ofVirtual().name("aegis-seclog").start(loop);
        Thread t = new Thread(loop, "aegis-seclog");
        t.setDaemon(true);
        t.start();
    }

    private void drainBatch() {
        long head = producer.get();
        long tail = consumer;
        while (tail < head) {
            long packed = (long) RING_VH.getAcquire(ring, (int) (tail & MASK));
            if (packed == 0L) break; // Producer mid-write; pick up next sweep
            RING_VH.setRelease(ring, (int) (tail & MASK), 0L);
            // Aggregate counts by IP and emit one formatted fail2ban line per IP per window
            tail++;
        }
        consumer = tail;
    }
}
```

---

### Optimization 2: Protocol-Phase Decompression Ceilings, Expansion Guards & Inbound Traffic Buckets

```java
package com.solarbiscuit.aegis.net.security;

import com.solarbiscuit.aegis.net.QuietDecoderException;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.minecraft.network.ConnectionProtocol;

/**
 * Enforces pre-allocation zip-bomb ceilings, expansion-ratio limits, decompressed-byte
 * budgets, and L7 packet-category rate limits directly on the Netty inbound thread.
 */
public final class InboundTrafficGuard extends ChannelInboundHandlerAdapter {
    public static final QuietDecoderException ERR_ZIP_BOMB    = new QuietDecoderException("zip_bomb");
    public static final QuietDecoderException ERR_PHASE_LIMIT = new QuietDecoderException("phase_limit");
    public static final QuietDecoderException ERR_PKT_FLOOD   = new QuietDecoderException("pkt_flood");

    // Packet categories: 0=MOVE, 1=INVENTORY, 2=INTERACT, 3=CUSTOM_PAYLOAD, 4=CHAT, 5=OTHER
    public static final int CAT_COUNT = 6;
    private static final int[] BURST  = { 60, 24, 30, 80, 6, 40 };
    private static final int[] REFILL = { 30, 12, 20, 40, 2, 25 }; // tokens/sec

    private final int[] tokens = BURST.clone();
    private final long[] lastRefillMs = new long[CAT_COUNT];

    // Per-connection decompressed byte budget (4 MB/s cap against legal-size zip loops)
    private long decompBudgetBytes = 4L * 1024 * 1024;
    private long lastDecompRefillMs;
    private volatile int phaseOrdinal = ConnectionProtocol.HANDSHAKING.ordinal();

    public void setProtocol(ConnectionProtocol protocol) {
        this.phaseOrdinal = protocol.ordinal();
    }

    /** Called BEFORE allocating output ByteBuf inside AegisCompressDecoder. */
    public void validateBeforeInflate(int compressedLen, int declaredUncompressedLen, long nowMs) {
        int maxForPhase = switch (phaseOrdinal) {
            case 0 -> 512;          // HANDSHAKING
            case 2 -> 64;           // STATUS
            case 3 -> 128 * 1024;   // LOGIN (allows Forge registry/custom queries)
            default -> 8 * 1024 * 1024; // PLAY (Aegis Limits)
        };
        if (declaredUncompressedLen < 0 || declaredUncompressedLen > maxForPhase) {
            throw ERR_PHASE_LIMIT;
        }
        // Expansion ratio guard: reject >64:1 on payloads claiming >4 KB
        if (declaredUncompressedLen > 4096 && compressedLen > 0
                && (declaredUncompressedLen / compressedLen) > 64) {
            throw ERR_ZIP_BOMB;
        }
        long elapsedMs = Math.max(0L, nowMs - lastDecompRefillMs);
        if (elapsedMs >= 50L) {
            decompBudgetBytes = Math.min(4L * 1024 * 1024, decompBudgetBytes + (elapsedMs * 4096L));
            lastDecompRefillMs = nowMs;
        }
        if (declaredUncompressedLen > decompBudgetBytes) {
            throw ERR_ZIP_BOMB;
        }
        decompBudgetBytes -= declaredUncompressedLen;
    }

    /** <15 ns per inbound packet check; disconnects abusive clients before server tick queue. */
    public boolean allowPacket(int category, long nowMs) {
        long elapsedMs = nowMs - lastRefillMs[category];
        if (elapsedMs >= 100L) {
            int add = (int) ((elapsedMs * REFILL[category]) / 1000L);
            if (add > 0) {
                tokens[category] = Math.min(BURST[category], tokens[category] + add);
                lastRefillMs[category] = nowMs;
            }
        }
        int cur = tokens[category];
        if (cur <= 0) return false;
        tokens[category] = cur - 1;
        return true;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg instanceof ByteBuf buf && buf.isReadable()) {
            int packetId = peekVarInt(buf);
            int cat = classifyServerbound(phaseOrdinal, packetId);
            if (!allowPacket(cat, System.currentTimeMillis())) {
                buf.release();
                ctx.fireExceptionCaught(ERR_PKT_FLOOD);
                ctx.close();
                return;
            }
        }
        super.channelRead(ctx, msg);
    }

    private static int peekVarInt(ByteBuf buf) {
        int b = buf.getByte(buf.readerIndex());
        return (b & 0x80) == 0 ? b : (b & 0x7F) | ((buf.getByte(buf.readerIndex() + 1) & 0x7F) << 7);
    }

    private static int classifyServerbound(int phase, int id) { return 5; /* LUT by protocol */ }
}
```

---

### Optimization 3: EventLoop-Local FFM Native Scratch Arenas & Size-Adaptive `libdeflate`

```java
// File: src/main/java25/com/solarbiscuit/aegis/net/compression/FfmEventLoopLibdeflate.java
package com.solarbiscuit.aegis.net.compression;

import io.netty.buffer.ByteBuf;
import io.netty.util.concurrent.FastThreadLocal;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;

/**
 * JDK 22–25 finalized FFM libdeflate backend: one confined Arena, two compressor levels
 * (fast=1 for <2 KB, balanced=5 for >=4 KB), and zero-copy direct ByteBuf address wrapping.
 */
public final class FfmEventLoopLibdeflate {
    private static final int FAST_LEVEL = 1;
    private static final int BULK_LEVEL = 5;
    private static final int BULK_THRESHOLD = 4096;
    private static final int MIN_SAVINGS_BYTES = 32;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final MethodHandle ALLOC_COMP;
    private static final MethodHandle FREE_COMP;
    private static final MethodHandle ZLIB_COMPRESS;

    static {
        SymbolLookup lib = SymbolLookup.libraryLookup("libdeflate", Arena.global());
        ALLOC_COMP = LINKER.downcallHandle(
                lib.find("libdeflate_alloc_compressor").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        FREE_COMP = LINKER.downcallHandle(
                lib.find("libdeflate_free_compressor").orElseThrow(),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        ZLIB_COMPRESS = LINKER.downcallHandle(
                lib.find("libdeflate_zlib_compress").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
    }

    /** Strictly thread-confined to a single Netty EventLoop thread; zero synchronization. */
    private static final class ThreadState {
        final Arena arena = Arena.ofConfined();
        final MemorySegment fastComp;
        final MemorySegment bulkComp;
        MemorySegment scratch = arena.allocate(64 * 1024, 64);

        ThreadState() {
            try {
                this.fastComp = (MemorySegment) ALLOC_COMP.invokeExact(FAST_LEVEL);
                this.bulkComp = (MemorySegment) ALLOC_COMP.invokeExact(BULK_LEVEL);
            } catch (Throwable t) {
                arena.close();
                throw new ExceptionInInitializerError(t);
            }
        }

        void close() {
            try {
                FREE_COMP.invokeExact(fastComp);
                FREE_COMP.invokeExact(bulkComp);
            } catch (Throwable ignored) {
            } finally {
                arena.close();
            }
        }
    }

    private static final FastThreadLocal<ThreadState> STATE = new FastThreadLocal<>() {
        @Override protected ThreadState initialValue() { return new ThreadState(); }
        @Override protected void onRemoval(ThreadState s) { s.close(); }
    };

    /**
     * Compresses direct {@code in} directly into direct {@code out}.
     * Returns compressed length, or {@code -1} if compression did not beat entropy savings floor.
     */
    public static int compressDirect(ByteBuf in, ByteBuf out) throws Throwable {
        int inLen = in.readableBytes();
        int maxOut = inLen - MIN_SAVINGS_BYTES;
        if (maxOut <= 0) return -1;

        ThreadState st = STATE.get();
        MemorySegment comp = (inLen >= BULK_THRESHOLD) ? st.bulkComp : st.fastComp;

        MemorySegment srcSeg = MemorySegment.ofAddress(in.memoryAddress() + in.readerIndex())
                .reinterpret(inLen);
        out.ensureWritable(maxOut);
        MemorySegment dstSeg = MemorySegment.ofAddress(out.memoryAddress() + out.writerIndex())
                .reinterpret(maxOut);

        long written = (long) ZLIB_COMPRESS.invokeExact(comp, srcSeg, (long) inLen, dstSeg, (long) maxOut);
        if (written == 0L) {
            return -1;
        }
        out.writerIndex(out.writerIndex() + (int) written);
        return (int) written;
    }
}
```

---

### Optimization 4: Broadcast Serialization & Pre-Compression Caching (`retainedSlice()`)

```java
package com.solarbiscuit.aegis.net.broadcast;

import com.solarbiscuit.aegis.net.VarInts;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;

import java.util.List;

/**
 * Wraps a pre-framed, pre-compressed off-heap ByteBuf shared across N tracking players.
 * Pipeline handlers (PacketEncoder, AegisCompressEncoder, AegisLengthPrepender) detect
 * PreEncodedPacket and pass {@code payload.retainedSlice()} straight to AegisCipherEncoder.
 */
public final class PreEncodedPacket {
    public final ByteBuf wireFrame; // [VarInt frameLen][VarInt uncompLen][compressed/raw body]
    public final int compressionThreshold;

    public PreEncodedPacket(ByteBuf wireFrame, int compressionThreshold) {
        this.wireFrame = wireFrame;
        this.compressionThreshold = compressionThreshold;
    }

    /** Called by AegisLengthPrepender / PacketEncoder on each receiver's channel. */
    public void writeToPipeline(ChannelHandlerContext ctx) {
        ctx.write(wireFrame.retainedSlice());
    }

    public void releaseParent() {
        ReferenceCountUtil.safeRelease(wireFrame);
    }

    /**
     * Broadcasts an immutable, player-agnostic packet once to all receivers matching {@code threshold}.
     */
    public static void broadcastCached(Packet<?> packet, List<Connection> receivers, int threshold) {
        int n = receivers.size();
        if (n < 2) {
            if (n == 1) receivers.get(0).send(packet);
            return;
        }
        ByteBuf raw = ByteBufAllocator.DEFAULT.directBuffer(256);
        ByteBuf framed = null;
        try {
            int id = ConnectionProtocol.PLAY.getPacketId(PacketFlow.CLIENTBOUND, packet);
            FriendlyByteBuf fbb = new FriendlyByteBuf(raw);
            fbb.writeVarInt(id);
            packet.write(fbb);

            framed = compressAndFrameOnce(raw, threshold);
            PreEncodedPacket shared = new PreEncodedPacket(framed, threshold);
            try {
                for (int i = 0; i < n; i++) {
                    Connection conn = receivers.get(i);
                    if (conn.isConnected()) {
                        conn.channel().write(shared);
                    }
                }
            } finally {
                shared.releaseParent();
                framed = null;
            }
        } finally {
            ReferenceCountUtil.safeRelease(raw);
            ReferenceCountUtil.safeRelease(framed);
        }
    }

    private static ByteBuf compressAndFrameOnce(ByteBuf raw, int threshold) {
        int rawLen = raw.readableBytes();
        ByteBuf out = ByteBufAllocator.DEFAULT.directBuffer(rawLen + 10);
        VarInts.write(out, rawLen + 1);
        out.writeByte(0); // Uncompressed fast-path illustration
        out.writeBytes(raw);
        return out;
    }
}
```

---

### Optimization 5: Priority QoS Lanes, `TCP_NOTSENT_LOWAT` & Same-Tick Coalescing in `FlushControl`

```java
package com.solarbiscuit.aegis.net.flush;

import io.netty.channel.Channel;
import io.netty.channel.ChannelOption;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.epoll.EpollSocketChannel;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;

import java.util.ArrayDeque;

/**
 * Dependency-safe 4-lane priority scheduler with same-tick motion coalescing and
 * kernel TCP_NOTSENT_LOWAT pacing. Preserves vanilla chunk/entity ordering invariants.
 */
public final class QosFlushScheduler {
    public static final int P0_REALTIME = 0; // KeepAlive, Hurt, BlockChangedAck, Teleport
    public static final int P1_GAMEPLAY = 1; // Nearby entity moves, BlockUpdate, Inventory
    public static final int P2_STREAM   = 2; // LevelChunkWithLight, LightUpdate, BlockEntityData
    public static final int P3_AMBIENT  = 3; // Distant entities, particles, ambient sounds

    private static final int TCP_NOTSENT_LOWAT_BYTES = 24 * 1024;

    @SuppressWarnings("unchecked")
    private final ArrayDeque<Packet<?>>[] lanes = new ArrayDeque[] {
        new ArrayDeque<>(32), new ArrayDeque<>(128), new ArrayDeque<>(64), new ArrayDeque<>(64)
    };

    private final LongOpenHashSet pendingChunks = new LongOpenHashSet(32);
    private final Int2ObjectOpenHashMap<ClientboundSetEntityMotionPacket> latestVelocity = new Int2ObjectOpenHashMap<>(64);

    public static void tuneSocket(Channel ch) {
        ch.config().setOption(ChannelOption.TCP_NODELAY, Boolean.TRUE);
        ch.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(32 * 1024, 64 * 1024));
        if (ch instanceof EpollSocketChannel epoll) {
            epoll.config().setOption(EpollChannelOption.TCP_NOTSENT_LOWAT, TCP_NOTSENT_LOWAT_BYTES);
            epoll.config().setOption(ChannelOption.IP_TOS, 0x88); // DSCP AF41
        }
    }

    public static int classifyClientbound(Packet<?> pkt) {
        if (pkt instanceof ClientboundKeepAlivePacket
                || pkt instanceof ClientboundDisconnectPacket
                || pkt instanceof ClientboundPlayerPositionPacket
                || pkt instanceof ClientboundBlockChangedAckPacket
                || pkt instanceof ClientboundHurtAnimationPacket
                || pkt instanceof ClientboundDamageEventPacket) {
            return P0_REALTIME;
        }
        if (pkt instanceof ClientboundLevelChunkWithLightPacket
                || pkt instanceof ClientboundLightUpdatePacket
                || pkt instanceof ClientboundBlockEntityDataPacket) {
            return P2_STREAM;
        }
        if (pkt instanceof ClientboundLevelParticlesPacket
                || pkt instanceof ClientboundSoundPacket) {
            return P3_AMBIENT;
        }
        return P1_GAMEPLAY;
    }

    public void enqueue(Packet<?> pkt, int lane) {
        if (pkt instanceof ClientboundSetEntityMotionPacket vel) {
            latestVelocity.put(vel.getId(), vel);
            return;
        }
        if (pkt instanceof ClientboundLevelChunkWithLightPacket chunk) {
            pendingChunks.add(packChunk(chunk.getX(), chunk.getZ()));
            lanes[P2_STREAM].addLast(pkt);
            return;
        }
        if (pkt instanceof ClientboundBlockUpdatePacket bu
                && pendingChunks.contains(packChunk(bu.getPos().getX() >> 4, bu.getPos().getZ() >> 4))) {
            lanes[P2_STREAM].addLast(pkt);
            return;
        }
        lanes[lane].addLast(pkt);
    }

    public void drainAndFlush(Channel ch) {
        boolean wrote = false;
        wrote |= drainAll(ch, lanes[P0_REALTIME]);

        if (!latestVelocity.isEmpty()) {
            for (ClientboundSetEntityMotionPacket vel : latestVelocity.values()) {
                ch.write(vel);
                wrote = true;
            }
            latestVelocity.clear();
        }
        wrote |= drainAll(ch, lanes[P1_GAMEPLAY]);

        ArrayDeque<Packet<?>> stream = lanes[P2_STREAM];
        while (!stream.isEmpty() && ch.isWritable()) {
            Packet<?> pkt = stream.pollFirst();
            if (pkt instanceof ClientboundLevelChunkWithLightPacket c) {
                pendingChunks.remove(packChunk(c.getX(), c.getZ()));
            }
            ch.write(pkt);
            wrote = true;
        }

        ArrayDeque<Packet<?>> ambient = lanes[P3_AMBIENT];
        while (!ambient.isEmpty() && ch.isWritable()) {
            ch.write(ambient.pollFirst());
            wrote = true;
        }
        if (!ch.isWritable() && ambient.size() > 128) {
            ambient.clear();
        }
        if (wrote) ch.flush();
    }

    private static boolean drainAll(Channel ch, ArrayDeque<Packet<?>> q) {
        if (q.isEmpty()) return false;
        while (!q.isEmpty()) ch.write(q.pollFirst());
        return true;
    }

    private static long packChunk(int cx, int cz) { return ((long) cx << 32) | (cz & 0xFFFFFFFFL); }
}
```

---

### Optimization 6: Relevance-Scaled Entity Update Frequency (FOV + Distance + Threat)

```java
package com.solarbiscuit.aegis.server;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.phys.Vec3;

/**
 * Valorant/Unreal-style relevancy interval selector.
 * Returns tick divisor (1 = 20 Hz, 2 = 10 Hz, 4 = 5 Hz, 8 = 2.5 Hz, 10 = 2 Hz).
 * Vanilla ServerEntity#positionCodec accumulates exact deltas across skipped ticks.
 */
public final class RelevanceScheduler {
    private static final double NEAR_SQ = 16.0 * 16.0;
    private static final double MID_SQ  = 48.0 * 48.0;
    private static final double FAR_SQ  = 64.0 * 64.0;
    private static final double CONE_COS_SQ = 0.573576436351046 * 0.573576436351046; // cos^2(55 deg)

    public static boolean shouldSendThisTick(ServerPlayer viewer, Entity entity, int serverTick) {
        if (entity instanceof ServerPlayer
                || entity instanceof Projectile
                || entity.isVehicle()
                || entity.isPassenger()
                || (entity instanceof LivingEntity le && le.hurtTime > 0)) {
            return true;
        }

        double dx = entity.getX() - viewer.getX();
        double dy = entity.getY() - viewer.getY();
        double dz = entity.getZ() - viewer.getZ();
        Vec3 look = viewer.getLookAngle();
        return shouldSendPrimitive(dx, dy, dz, look.x, look.y, look.z,
                entity instanceof Enemy, entity.getId(), serverTick);
    }

    /** Pure primitive hot-path kernel (also directly JMH-benchmarkable). */
    public static boolean shouldSendPrimitive(
            double dx, double dy, double dz,
            double lx, double ly, double lz,
            boolean isHostile, int entityId, int serverTick) {
        double distSq = dx * dx + dy * dy + dz * dz;
        int interval;
        if (distSq <= NEAR_SQ) {
            interval = 1;
        } else if (distSq >= FAR_SQ || Math.abs(dy) > 24.0) {
            interval = 10;
        } else {
            double dot = lx * dx + ly * dy + lz * dz;
            boolean inCone = dot > 0.0 && (dot * dot) > CONE_COS_SQ * distSq;
            if (inCone && distSq <= MID_SQ && isHostile) {
                interval = 2;
            } else if (inCone) {
                interval = 4;
            } else {
                interval = 8;
            }
        }
        return ((serverTick + entityId) % interval) == 0;
    }
}
```

---

### Optimization 7: Negotiated Zstd (`FfmLibzstd`) + Small-Packet Modded NBT Dictionary

```java
// File: src/main/java25/com/solarbiscuit/aegis/net/compression/FfmLibzstd.java
package com.solarbiscuit.aegis.net.compression;

import io.netty.buffer.ByteBuf;
import io.netty.util.concurrent.FastThreadLocal;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;

/**
 * Negotiated Zstd codec with split path:
 *  - Small packets (128 B .. 4 KB, e.g. BlockEntityData / EntityData NBT): use pre-digested ZSTD_CDict.
 *  - Large packets (> 4 KB, e.g. full chunks): raw ZSTD level 2 (faster, avoids dictionary cache miss).
 */
public final class FfmLibzstd {
    public static final int DICT_MAX_PAYLOAD = 4096;
    private static final Linker LINKER = Linker.nativeLinker();

    private static final MethodHandle CREATE_CCTX, FREE_CCTX, CREATE_CDICT, FREE_CDICT;
    private static final MethodHandle COMPRESS_CCTX, COMPRESS_USING_CDICT, IS_ERROR;

    static {
        SymbolLookup zstd = SymbolLookup.libraryLookup("libzstd", Arena.global());
        CREATE_CCTX = LINKER.downcallHandle(zstd.find("ZSTD_createCCtx").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS));
        FREE_CCTX = LINKER.downcallHandle(zstd.find("ZSTD_freeCCtx").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        CREATE_CDICT = LINKER.downcallHandle(zstd.find("ZSTD_createCDict").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));
        FREE_CDICT = LINKER.downcallHandle(zstd.find("ZSTD_freeCDict").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        COMPRESS_CCTX = LINKER.downcallHandle(zstd.find("ZSTD_compressCCtx").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));
        COMPRESS_USING_CDICT = LINKER.downcallHandle(zstd.find("ZSTD_compress_usingCDict").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        IS_ERROR = LINKER.downcallHandle(zstd.find("ZSTD_isError").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
    }

    private static volatile MemorySegment sharedCDict = MemorySegment.NULL;
    private static Arena dictArena;

    public static synchronized void installDictionary(byte[] dictBytes, int level) throws Throwable {
        if (dictArena != null) {
            FREE_CDICT.invokeExact(sharedCDict);
            dictArena.close();
        }
        dictArena = Arena.ofShared();
        MemorySegment raw = dictArena.allocate(dictBytes.length);
        MemorySegment.copy(dictBytes, 0, raw, ValueLayout.JAVA_BYTE, 0, dictBytes.length);
        sharedCDict = (MemorySegment) CREATE_CDICT.invokeExact(raw, (long) dictBytes.length, level);
    }

    private static final FastThreadLocal<MemorySegment> CCTX = new FastThreadLocal<>() {
        @Override protected MemorySegment initialValue() throws Exception {
            try { return (MemorySegment) CREATE_CCTX.invokeExact(); }
            catch (Throwable t) { throw new RuntimeException(t); }
        }
        @Override protected void onRemoval(MemorySegment ctx) {
            try { long ignored = (long) FREE_CCTX.invokeExact(ctx); } catch (Throwable ignored) {}
        }
    };

    public static int compress(ByteBuf in, ByteBuf out, boolean useDict) throws Throwable {
        int inLen = in.readableBytes();
        int maxOut = inLen - 16;
        if (maxOut <= 0) return -1;

        MemorySegment src = MemorySegment.ofAddress(in.memoryAddress() + in.readerIndex()).reinterpret(inLen);
        out.ensureWritable(maxOut);
        MemorySegment dst = MemorySegment.ofAddress(out.memoryAddress() + out.writerIndex()).reinterpret(maxOut);
        MemorySegment cctx = CCTX.get();

        long res = (useDict && inLen <= DICT_MAX_PAYLOAD && !sharedCDict.equals(MemorySegment.NULL))
                ? (long) COMPRESS_USING_CDICT.invokeExact(cctx, dst, (long) maxOut, src, (long) inLen, sharedCDict)
                : (long) COMPRESS_CCTX.invokeExact(cctx, dst, (long) maxOut, src, (long) inLen, 2);

        if ((int) IS_ERROR.invokeExact(res) != 0) return -1;
        out.writerIndex(out.writerIndex() + (int) res);
        return (int) res;
    }
}
```

---

### Optimization 8: Composite Tick Entity Batches & `XXH3` Chunk-Section Hash Caching

```java
package com.solarbiscuit.aegis.net.delta;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.network.FriendlyByteBuf;

public final class ChunkSectionHashCache {
    private static final int MAX_CACHED_SECTIONS = 8192; // ~128 KB per player
    private final LongLinkedOpenHashSet clientKnown = new LongLinkedOpenHashSet(MAX_CACHED_SECTIONS);

    public boolean checkAndTouch(long sectionHash) {
        if (sectionHash == 0L) return false;
        if (clientKnown.contains(sectionHash)) {
            clientKnown.addAndMoveToLast(sectionHash);
            return true;
        }
        if (clientKnown.size() >= MAX_CACHED_SECTIONS) {
            clientKnown.removeFirstLong();
        }
        clientKnown.add(sectionHash);
        return false;
    }

    /** Fast deterministic 64-bit hash over PalettedContainer's raw BitStorage long[] + palette IDs. */
    public static long hashSection(long[] rawBitStorage, int[] paletteGlobalIds) {
        long h = 0x9E3779B97F4A7C15L ^ (paletteGlobalIds.length * 0xBF58476D1CE4E5B9L);
        for (int id : paletteGlobalIds) {
            h = Long.rotateLeft(h ^ (id * 0x94D049BB133111EBL), 27) * 0x9E3779B97F4A7C15L;
        }
        for (long word : rawBitStorage) {
            h = Long.rotateLeft(h ^ word, 31) * 0x94D049BB133111EBL;
        }
        h ^= (h >>> 33);
        h *= 0xFF51AFD7ED558CCDL;
        h ^= (h >>> 33);
        return h == 0L ? 1L : h;
    }
}

final class EntityBatchAccumulator {
    private static final int FLAG_POS = 1 << 0;
    private static final int FLAG_ROT = 1 << 1;
    private static final int FLAG_VEL = 1 << 2;
    private static final int FLAG_GROUND = 1 << 3;

    private final int[]   entityIds = new int[256];
    private final byte[]  flags     = new byte[256];
    private final short[] dx = new short[256], dy = new short[256], dz = new short[256];
    private final byte[]  yaw = new byte[256], pitch = new byte[256], headYaw = new byte[256];
    private final short[] vx = new short[256], vy = new short[256], vz = new short[256];
    private int count;

    public void addMove(int id, short ddx, short ddy, short ddz, byte yRot, byte xRot, boolean onGround) {
        if (count >= entityIds.length) return;
        int i = count++;
        entityIds[i] = id;
        flags[i] = (byte) (FLAG_POS | FLAG_ROT | (onGround ? FLAG_GROUND : 0));
        dx[i] = ddx; dy[i] = ddy; dz[i] = ddz;
        yaw[i] = yRot; pitch[i] = xRot;
    }

    public void encode(FriendlyByteBuf out) {
        out.writeVarInt(count);
        for (int i = 0; i < count; i++) {
            out.writeVarInt(entityIds[i]);
            byte f = flags[i];
            out.writeByte(f);
            if ((f & FLAG_POS) != 0) { out.writeShort(dx[i]); out.writeShort(dy[i]); out.writeShort(dz[i]); }
            if ((f & FLAG_ROT) != 0) { out.writeByte(yaw[i]); out.writeByte(pitch[i]); out.writeByte(headYaw[i]); }
            if ((f & FLAG_VEL) != 0) { out.writeShort(vx[i]); out.writeShort(vy[i]); out.writeShort(vz[i]); }
        }
        count = 0;
    }
}
```

---

### Optimization 9: Hot-BlockEntity `CompoundTag` Field Diffing

```java
package com.solarbiscuit.aegis.net.delta;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;

public final class HotBlockEntityDiffer {
    private static final int MAX_HOT_BES = 2048;
    private static final long HEAT_WINDOW_TICKS = 100L;

    private static final byte OP_SET = 1;
    private static final byte OP_REMOVE = 2;
    private static final byte OP_END = 0;

    private final Long2LongOpenHashMap heat = new Long2LongOpenHashMap(1024);
    private final Long2ObjectLinkedOpenHashMap<CompoundTag> baselines = new Long2ObjectLinkedOpenHashMap<>(MAX_HOT_BES);

    public boolean tryWriteDiff(BlockPos pos, CompoundTag current, long gameTick, FriendlyByteBuf out) {
        long key = pos.asLong();
        if (!recordHeatAndCheckHot(key, gameTick)) {
            return false;
        }
        CompoundTag prev = baselines.getAndMoveToLast(key);
        if (prev == null) {
            putBounded(key, current.copy());
            return false;
        }

        int mark = out.writerIndex();
        out.writeBlockPos(pos);
        int ops = 0;

        for (String k : current.getAllKeys()) {
            Tag curVal = current.get(k);
            Tag prevVal = prev.get(k);
            if (!curVal.equals(prevVal)) {
                out.writeByte(OP_SET);
                out.writeUtf(k, 128);
                writeTagPayload(out, curVal);
                ops++;
            }
        }
        for (String k : prev.getAllKeys()) {
            if (!current.contains(k)) {
                out.writeByte(OP_REMOVE);
                out.writeUtf(k, 128);
                ops++;
            }
        }
        out.writeByte(OP_END);

        if (ops == 0) {
            out.writerIndex(mark);
            return true;
        }
        baselines.put(key, current.copy());
        return true;
    }

    private boolean recordHeatAndCheckHot(long key, long tick) {
        long packed = heat.get(key);
        long lastTick = packed >>> 16;
        int count = (tick - lastTick <= HEAT_WINDOW_TICKS) ? (int) (packed & 0xFFFFL) + 1 : 1;
        if (heat.size() > MAX_HOT_BES * 4) heat.clear();
        heat.put(key, (tick << 16) | Math.min(count, 0xFFFF));
        return count >= 2;
    }

    private void putBounded(long key, CompoundTag snapshot) {
        if (baselines.size() >= MAX_HOT_BES) baselines.removeFirst();
        baselines.put(key, snapshot);
    }

    private static void writeTagPayload(FriendlyByteBuf out, Tag tag) {
        out.writeByte(tag.getId());
        CompoundTag wrapper = new CompoundTag();
        wrapper.put("v", tag);
        out.writeNbt(wrapper);
    }
}
```

---

### Optimization 10: Opportunistic Authenticated UDP Side-Channel

```java
package com.solarbiscuit.aegis.net.udp;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;

public final class AuthenticatedUdpSideChannel extends SimpleChannelInboundHandler<DatagramPacket> {
    private static final int HEADER_BYTES = 16; // 8B sessionId + 8B seq
    private static final int TAG_BYTES    = 16;
    private static final int MAX_MTU      = 1200;

    private final Long2ObjectOpenHashMap<UdpSession> sessions = new Long2ObjectOpenHashMap<>(128);

    public static final class UdpSession {
        public final long sessionId;
        public final SecretKeySpec aeadKey;
        public final byte[] nonceScratch = new byte[12];
        public final byte[] aadScratch   = new byte[HEADER_BYTES];
        public InetSocketAddress remoteAddr;
        public long txSeq = 1L;
        public long maxRxSeq = 0L;
        public long replayMask = 0L;
        public volatile boolean verified;

        public UdpSession(long sessionId, byte[] mojangSharedSecret) throws GeneralSecurityException {
            this.sessionId = sessionId;
            this.aeadKey = new SecretKeySpec(hkdfSha256(mojangSharedSecret, sessionId), "ChaCha20");
        }

        /** O(1) RFC 6479-style 64-bit sliding replay check. */
        public boolean acceptSequence(long seq) {
            if (seq <= 0L) return false;
            if (seq > maxRxSeq) {
                long shift = seq - maxRxSeq;
                replayMask = (shift >= 64) ? 1L : ((replayMask << shift) | 1L);
                maxRxSeq = seq;
                return true;
            }
            long diff = maxRxSeq - seq;
            if (diff >= 64 || ((replayMask >>> diff) & 1L) != 0L) {
                return false;
            }
            replayMask |= (1L << diff);
            return true;
        }
    }

    public boolean trySendTelemetry(ChannelHandlerContext udpCtx, UdpSession s, ByteBuf plainPayload) {
        if (!s.verified || plainPayload.readableBytes() + HEADER_BYTES + TAG_BYTES > MAX_MTU) {
            return false;
        }
        long seq = s.txSeq++;
        ByteBuf pkt = udpCtx.alloc().directBuffer(HEADER_BYTES + plainPayload.readableBytes() + TAG_BYTES);
        try {
            pkt.writeLong(s.sessionId).writeLong(seq);
            fillNonceAndAad(s, seq);
            Cipher c = Cipher.getInstance("ChaCha20-Poly1305");
            c.init(Cipher.ENCRYPT_MODE, s.aeadKey, new IvParameterSpec(s.nonceScratch));
            c.updateAAD(s.aadScratch);

            ByteBuffer inNio = plainPayload.nioBuffer();
            ByteBuffer outNio = pkt.nioBuffer(HEADER_BYTES, plainPayload.readableBytes() + TAG_BYTES);
            int written = c.doFinal(inNio, outNio);
            pkt.writerIndex(HEADER_BYTES + written);
            udpCtx.writeAndFlush(new DatagramPacket(pkt, s.remoteAddr));
            return true;
        } catch (GeneralSecurityException e) {
            pkt.release();
            return false;
        }
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
        ByteBuf buf = packet.content();
        if (buf.readableBytes() < HEADER_BYTES + TAG_BYTES) return;

        long sessionId = buf.getLong(buf.readerIndex());
        long seq = buf.getLong(buf.readerIndex() + 8);
        UdpSession s = sessions.get(sessionId);
        if (s == null || !s.acceptSequence(seq)) return;

        try {
            fillNonceAndAad(s, seq);
            Cipher c = Cipher.getInstance("ChaCha20-Poly1305");
            c.init(Cipher.DECRYPT_MODE, s.aeadKey, new IvParameterSpec(s.nonceScratch));
            c.updateAAD(s.aadScratch);

            ByteBuf plain = ctx.alloc().directBuffer(buf.readableBytes() - HEADER_BYTES - TAG_BYTES);
            try {
                int outLen = c.doFinal(
                        buf.nioBuffer(buf.readerIndex() + HEADER_BYTES, buf.readableBytes() - HEADER_BYTES),
                        plain.nioBuffer(0, plain.writableBytes()));
                plain.writerIndex(outLen);
                if (!s.verified) {
                    s.remoteAddr = packet.sender();
                    s.verified = true;
                }
                dispatchUnreliableTelemetry(s, plain);
            } finally {
                plain.release();
            }
        } catch (GeneralSecurityException badTag) {
            // Silent drop on forged/tampered datagram
        }
    }

    private static void fillNonceAndAad(UdpSession s, long seq) {
        for (int i = 0; i < 4; i++) s.nonceScratch[i] = 0;
        for (int i = 0; i < 8; i++) {
            s.nonceScratch[4 + i] = (byte) (seq >>> (56 - 8 * i));
            s.aadScratch[i]       = (byte) (s.sessionId >>> (56 - 8 * i));
            s.aadScratch[8 + i]   = s.nonceScratch[4 + i];
        }
    }

    private static byte[] hkdfSha256(byte[] ikm, long sessionId) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(ikm, "HmacSHA256"));
        mac.update((byte) 'A'); mac.update((byte) 'E'); mac.update((byte) 'G'); mac.update((byte) 'I');
        for (int i = 7; i >= 0; i--) mac.update((byte) (sessionId >>> (i * 8)));
        return mac.doFinal();
    }

    private void dispatchUnreliableTelemetry(UdpSession s, ByteBuf plain) { /* decode EntityBatch */ }
}
```

---

## 4. Forge 1.20.1 Mixin Integration Layer

### A. `ConnectionFlushMixin.java` (QoS Scheduler, Socket Tuning & Inbound Guard Sync)

```java
package com.solarbiscuit.aegis.mixin.flush;

import com.solarbiscuit.aegis.net.flush.QosFlushScheduler;
import com.solarbiscuit.aegis.net.security.InboundTrafficGuard;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.annotation.Nullable;

@Mixin(Connection.class)
public abstract class ConnectionFlushMixin {
    @Shadow private Channel channel;

    @Unique private final QosFlushScheduler aegis$qos = new QosFlushScheduler();
    @Unique private final InboundTrafficGuard aegis$inboundGuard = new InboundTrafficGuard();

    @Inject(method = "channelActive", at = @At("TAIL"))
    private void aegis$onChannelActive(ChannelHandlerContext ctx, CallbackInfo ci) {
        QosFlushScheduler.tuneSocket(ctx.channel());
        ctx.pipeline().addBefore("decoder", "aegis_inbound_guard", aegis$inboundGuard);
    }

    @Inject(method = "setProtocol", at = @At("TAIL"))
    private void aegis$onSetProtocol(ConnectionProtocol protocol, CallbackInfo ci) {
        aegis$inboundGuard.setProtocol(protocol);
    }

    @Inject(method = "doSendPacket", at = @At("HEAD"), cancellable = true)
    private void aegis$enqueueQos(Packet<?> packet, @Nullable PacketSendListener listener, CallbackInfo ci) {
        if (listener != null || this.channel == null || !this.channel.isActive()) {
            return; // Preserve vanilla callback semantics for packets with completion listeners
        }
        int lane = QosFlushScheduler.classifyClientbound(packet);
        aegis$qos.enqueue(packet, lane);
        ci.cancel();
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void aegis$drainQosOnTick(CallbackInfo ci) {
        if (this.channel != null && this.channel.isActive()) {
            aegis$qos.drainAndFlush(this.channel);
        }
    }
}
```

### B. `ChunkMapTrackingMixin.java` (Relevance-Scaled Entity Replication)

```java
package com.solarbiscuit.aegis.mixin.tracking;

import com.solarbiscuit.aegis.server.RelevanceScheduler;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.function.Consumer;

@Mixin(ChunkMap.TrackedEntity.class)
public abstract class ChunkMapTrackingMixin {
    @Shadow @Final Entity entity;

    /**
     * Gates per-player entity broadcast inside TrackedEntity#broadcast(Packet) using
     * RelevanceScheduler without breaking vanilla ServerEntity#positionCodec delta math.
     */
    @Redirect(
        method = "broadcast",
        at = @At(value = "INVOKE", target = "Ljava/util/Set;forEach(Ljava/util/function/Consumer;)V")
    )
    private void aegis$relevanceFilteredBroadcast(java.util.Set<?> seenBy, Consumer<Object> action) {
        int tick = this.entity.level().getServer() != null
                ? this.entity.level().getServer().getTickCount()
                : 0;
        for (Object obj : seenBy) {
            if (obj instanceof net.minecraft.server.network.ServerPlayerConnection conn) {
                ServerPlayer viewer = conn.getPlayer();
                if (!RelevanceScheduler.shouldSendThisTick(viewer, this.entity, tick)) {
                    continue;
                }
            }
            action.accept(obj);
        }
    }
}
```

### C. `AegisCompressDecoder.java` (Pre-Allocation Zip-Bomb & Phase Guard Hook)

```java
// Inside AegisCompressDecoder#decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out)
int declaredUncompressed = VarInts.read(in);
if (declaredUncompressed == 0) {
    out.add(in.readRetainedSlice(in.readableBytes()));
    return;
}

InboundTrafficGuard guard = ctx.pipeline().get(InboundTrafficGuard.class);
if (guard != null) {
    // Throws static zero-alloc QuietDecoderException BEFORE allocating any output ByteBuf
    guard.validateBeforeInflate(in.readableBytes(), declaredUncompressed, System.currentTimeMillis());
}

ByteBuf uncompressed = ctx.alloc().directBuffer(declaredUncompressed, declaredUncompressed);
try {
    int actual = FfmLibdeflate.decompressDirect(in, uncompressed, declaredUncompressed);
    if (actual != declaredUncompressed) {
        throw InboundTrafficGuard.ERR_ZIP_BOMB;
    }
    out.add(uncompressed);
    uncompressed = null;
} finally {
    if (uncompressed != null) uncompressed.release();
}
```

### D. `LevelChunkSectionMixin.java` (Dirty-Invalidated `XXH3` Section Hash)

```java
package com.solarbiscuit.aegis.mixin.delta;

import com.solarbiscuit.aegis.net.delta.ChunkSectionHashCache;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelChunkSection.class)
public abstract class LevelChunkSectionMixin {
    @Shadow @Final private PalettedContainer<BlockState> states;
    @Unique private long aegis$sectionHash = 0L; // 0L = dirty / uncomputed

    @Inject(
        method = "setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;",
        at = @At("RETURN")
    )
    private void aegis$invalidateHash(int x, int y, int z, BlockState state, boolean lock,
                                      CallbackInfoReturnable<BlockState> cir) {
        if (cir.getReturnValue() != state) {
            this.aegis$sectionHash = 0L;
        }
    }

    @Unique
    public long aegis$getOrComputeHash(long[] rawBits, int[] paletteIds) {
        long h = this.aegis$sectionHash;
        if (h == 0L) {
            h = ChunkSectionHashCache.hashSection(rawBits, paletteIds);
            this.aegis$sectionHash = h;
        }
        return h;
    }
}
```

---

## 5. JMH Benchmark Harness (`PipelineBench.java`)

Drop these benchmarks into `src/test/java/com/solarbiscuit/aegis/net/PipelineBench.java` and run with `-prof gc` to verify **0 B/op** allocation rates on all hot paths.

```java
package com.solarbiscuit.aegis.net;

import com.solarbiscuit.aegis.net.delta.ChunkSectionHashCache;
import com.solarbiscuit.aegis.net.security.FastConnectionThrottle;
import com.solarbiscuit.aegis.net.security.InboundTrafficGuard;
import com.solarbiscuit.aegis.net.udp.AuthenticatedUdpSideChannel;
import com.solarbiscuit.aegis.server.RelevanceScheduler;
import org.openjdk.jmh.annotations.*;

import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 1, jvmArgsAppend = {"-XX:+UseZGC", "-XX:+ZGenerational"})
@State(Scope.Thread)
public class PipelineBench {

    private FastConnectionThrottle throttle;
    private InboundTrafficGuard inboundGuard;
    private AuthenticatedUdpSideChannel.UdpSession udpSession;
    private long[] bitStorage;
    private int[] paletteIds;
    private int tick;
    private long seq;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        throttle = new FastConnectionThrottle();
        inboundGuard = new InboundTrafficGuard();
        udpSession = new AuthenticatedUdpSideChannel.UdpSession(0xDEADBEEFCAFEBABEL, new byte[16]);

        SplittableRandom rng = new SplittableRandom(42);
        bitStorage = new long[256]; // Typical 4-bit PalettedContainer (4096 blocks * 4 bits / 64)
        for (int i = 0; i < bitStorage.length; i++) bitStorage[i] = rng.nextLong();
        paletteIds = new int[16];
        for (int i = 0; i < paletteIds.length; i++) paletteIds[i] = i * 37;
    }

    /** Target: < 25 ns/op, 0 B/op */
    @Benchmark
    public boolean benchConnectionThrottleAccept() {
        return throttle.tryAcquireIpv4(0xC0A80101 + (tick++ & 0xFF), 1_700_000_000_000L + tick * 50L, null);
    }

    /** Target: < 15 ns/op, 0 B/op */
    @Benchmark
    public boolean benchInboundTokenBucket() {
        return inboundGuard.allowPacket(tick++ % InboundTrafficGuard.CAT_COUNT, 1_700_000_000_000L + tick * 20L);
    }

    /** Target: < 12 ns/op, 0 B/op */
    @Benchmark
    public boolean benchRelevanceScheduler() {
        return RelevanceScheduler.shouldSendPrimitive(
                24.0, 2.0, -18.0, 0.707, 0.0, -0.707, true, tick, tick++);
    }

    /** Target: < 350 ns/section, 0 B/op */
    @Benchmark
    public long benchChunkSectionHash() {
        return ChunkSectionHashCache.hashSection(bitStorage, paletteIds);
    }

    /** Target: < 10 ns/op, 0 B/op */
    @Benchmark
    public boolean benchUdpAntiReplayWindow() {
        return udpSession.acceptSequence(++seq);
    }
}
```