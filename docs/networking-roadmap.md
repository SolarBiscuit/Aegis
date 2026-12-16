# Networking roadmap (post-0.5.3, updated for 0.6.0)

## Context

Two AI-written documents (`networkingpossibilities.txt`, `networkingpossibilities2.txt`) propose 11 "AAA" techniques for Aegis. The aim here is to check each one against Aegis's code and the decompiled 1.20.1 sources (forge 47.4.16, official mappings), then turn the parts that hold up into a measure-first roadmap that keeps Aegis's rules: wire-compatible, no network channels, results identical to vanilla unless marked experimental (†, ships off), and every change justified by a benchmark.

Overall: about half of the proposals rest on claims about vanilla that are wrong. Three ideas hold up after adaptation: backpressure-aware chunk pacing, compressing repeated content once, and an outbound buffer guard. A serverbound rate limiter is a fourth, adapted from the documents' token-bucket idea.

## Verdicts (verified against 1.20.1 sources)

| # | Proposal | Verdict | Why |
|---|---|---|---|
| D1-1 | QoS lanes and packet reordering | **Adapt → Phase 1** | Reordering is unsafe. The protocol is order-dependent (AddEntity before MoveEntity, chunk before its block updates), and Aegis encodes on the event loop, so bytes already in the `ChannelOutboundBuffer` cannot be reordered (CFB8 is a stream cipher). The real problem is bufferbloat, so the fix is to stop producing bulk data faster than the socket drains. That becomes chunk pacing plus a slow-reader guard. |
| D1-2 | Per-viewer distance update frequency (DNUF) | **Reject per-viewer; adapt per-entity → Phase 4†** | The document says entities update "every tick". In fact vanilla already uses `updateInterval` (default 3, players 2, items/arrows 20) and a 7.6e-6 movement epsilon (`ServerEntity.sendChanges`). `ServerEntity` keeps one relative-move baseline (`positionCodec`) shared by every viewer, so skipping a delta for one viewer desyncs that viewer's client. Scaling the interval of the whole entity based on its nearest viewer is safe, because deltas accumulate. |
| D1-3 | Concentric chunk pacing | **Adopt (merged with D1-1) → Phase 1** | `playerLoadedChunk` sends chunks immediately, in no distance order (ChunkMap:1259). The loading screen waits for the chunk at the player's position to compile (`ReceivingLevelScreen:47`), so sending nearest-first shortens join time. |
| D1-4 | Pre-compressed chunk frame LRU | **Adapt → Phase 2** | A content cache keyed by chunk position goes stale: block-entity changes do not notify the chunk, and `getUpdateTag` reads live state. One safe form remains: memoising by packet instance. `prepareTickingChunk` already shares one packet object among all players via `MutableObject` (ChunkMap:757). |
| D1-5 | Singleplayer zero-serialization | **Already vanilla** | The memory pipeline is only `packet_handler`, with no encoder or decoder (`Connection.connectToLocalServer`:354, `ServerConnectionListener.startMemoryChannel`:102). Only mod payloads serialize, and skipping those was already rejected in 0.2.1. |
| D1-6 | zstd dictionary handshake | **Reject; adapt → Phase 2** | It needs a channel and a protocol change (against Aegis's identity), a second native library, and a dictionary locked to both sides. The underlying goal, cheaper join payloads, is met wire-compatibly by compressing identical recipe, tag and registry packets once, optionally at a higher libdeflate level. |
| D2-1 | Entity metadata delta stripping | **Already vanilla** | `SynchedEntityData.set` only marks an entry dirty if `ObjectUtils.notEqual(new, old)` (line 129). The leftover cases (A→B→A within a tick, float noise) are rare, and stripping them changes semantics. |
| D2-2 | Vertical / frustum occlusion culling | **Reject** | Frustum culling is per-viewer, which hits the shared-baseline desync above. Players also turn instantly, so a 2 Hz rear hemisphere looks wrong. Heightmap de-tracking is visible in gameplay (minimaps, ravines, cave mouths), the de-track/re-track churn (AddEntity, metadata, equipment) can cost more than it saves, and vanilla's range check is deliberately 2D. Valorant's fog of war exists for anti-cheat, not bandwidth. |
| D2-3 | Intra-tick block delta coalescing | **Already vanilla (mostly); reject the rest** | `ChunkHolder` stores changed *positions* (`ShortSet`) and reads the current state at broadcast (line 213), so intermediate states are never sent. Dropping net no-ops (A→B→A) risks ghost blocks when the client predicted a change. 1.20.1 has no clientbound packet-rate kick. |
| D2-4 | Clientbound NBT pruning | **Reject; adapt to diagnostics → Phase 0** | `getUpdateTag` is each mod's contract with its own renderer, and stripping keys breaks display blocks and similar (Create, drawers). Vanilla block entities do not send `LootTable` anyway. What survives is a report of which block-entity types inflate chunk packets, so pack makers can act on it. |
| D2-5 | Client adaptive jitter buffer | **Defer (out of scope)** | This is rendering, not the network stack. It adds visual latency, which hurts PvP aim because hits use client-side positions. The document's description is also wrong: lerp is per client tick (3 steps), not per frame. |

## Audit review: `aegispossiblebugs.pdf` (2026-11-13)

An AI-written audit (Gemini) claimed 13 bugs, leaks and slow spots. Each claim was checked against the source, and the cipher claim against velocity-native 3.4.0's bytecode (`javap -c NativeVelocityCipher`). None holds as written. Two are partly right and become small items (H2, M1). Checking them turned up two real gaps the report did not name (H1, H3), plus a leak detector to settle 2.1 (H4).

| # | Claim | Verdict | Evidence |
|---|---|---|---|
| 1.1 | Cipher encoder race from off-loop writes | **Invalid** | Netty's `AbstractChannelHandlerContext.write` already hands off-loop writes to the channel's event loop. The handlers are added without an `EventExecutorGroup` (`ConnectionEncryptionMixin:68-69`), so `encode` always runs on the event loop. The proposed fix repeats what Netty already does. |
| 1.2 | Encoder encrypts from `memoryAddress()` without `readerIndex()` | **Invalid** | `NativeVelocityCipher.process` computes `memoryAddress() + readerIndex()`. Slicing and not slicing are equivalent. |
| 1.3 | Windows DLL lock crashes restarts | **Partly valid → H2** | Restarts are already handled: the file name contains a hash, and an existing copy with identical bytes is reused (`FfmLibdeflate:204-206`; Windows allows reading a loaded DLL). What remains is a race when two JVMs extract at the same moment: the second `REPLACE_EXISTING` move fails, and that JVM falls back to Java compression (no crash). The report's fix (load the tmp file) would leave one DLL behind per launch. |
| 1.4 | Out-of-bounds read on the zlib FLG byte | **Invalid; adjacent gap → H3** | `||` short-circuits, so `getByte` only runs when `compressed >= 2` (`AegisCompressDecoder:70`). The proposed fix behaves the same as the current code. The real gap is a truncated size VarInt. |
| 2.1 | libdeflate contexts leak when `handlerRemoved` is not called | **Not reproduced → H1, H4** | Pipeline teardown calls `handlerRemoved` on every handler that was added. `CompressionInstaller` skips closed channels, and `SharedCompressor` releases uses that were never attached. A Cleaner would also not cover velocity-native's JNI compressor and cipher (Linux/macOS). The cipher install path does lack these guards. |
| 2.2 | Unbounded throttle map, OOM | **Invalid** | The map is capped at `MAX_TRACKED = 65536` and swept every window (`ConnectionThrottle:24,153,170-183`). The `ConnectionStats` type the report names does not exist. |
| 2.3 | `TrackingFilter` / `ChunkEntityLookup` keep entity references | **Invalid** | Both classes are stateless: no fields, no lookup table. |
| 3.1 | `.slice()` allocates per packet in `AegisCipherDecoder` | **Overstated → M1** | The decoder sits before `splitter`, so there is one small wrapper per socket read, not per packet. Velocity and Krypton do the same. |
| 3.2 | `claimed + 1` cap blocks pooling / throws on overrun | **Invalid** | Netty sizes pooled buffers from `initialCapacity`, not `maxCapacity`. The cap is the deliberate decompression-bomb bound (`AegisCompressDecoder:77-79`); removing it lets Velocity's Java fallback grow without bound. `Limits.MAX_UNCOMPRESSED_SIZE` does not exist. |
| 3.3 | `writeBytes(buf, idx, len)` copies byte by byte | **Invalid** | Both overloads do a bulk memory copy. Leaving `readerIndex` unchanged matches the `retain()` path. |
| 3.4 | Compression output buffer pins 4 MiB per client | **Invalid** | `MessageToByteEncoder` releases the buffer right after the write, and allocations larger than a Netty chunk are unpooled and freed on release. A smaller first guess means a full recompression whenever it misses (`FfmLibdeflate:112-125`). |
| 4.1 | Strict payload limits kick big modpacks | **Invalid** | Aegis *raises* the limits: clientbound defaults to 128 MiB, serverbound to 16 MiB in PLAY, and both are configurable (`AegisConfig:145-147`). 1.20.1 has no CONFIGURATION state (that arrived in 1.20.2). |

## Audit review: performance, determinism, native lifecycles, concurrency (2026-12, shipped in 0.6.0)

A full pass over the main code (about 4,300 lines) for hot paths and algorithmic cost, byte-identical output, off-heap and
native lifecycles on Java 17, 21 and 25, GC pressure, SIMD options and races.

**Determinism rule used here:** a default-on change must send vanilla's packets, with vanilla's uncompressed bytes, in
vanilla's order. Anything that reorders packets ships off (†). Compressed bytes depend on the codec. The Java backend
is byte-identical to vanilla's zlib output (tested). libdeflate produces different, equally valid zlib streams, and
its output also differs between versions (velocity-native's JNI build on Linux/macOS, 1.26 through FFM on Windows).
Every backend decodes every other backend's output to the same packets (tested).

| # | Severity | Finding | Fix (0.6.0) | Test |
|---|---|---|---|---|
| F1 | High (determinism) | The chunk entity lookup handed vanilla's `playerLoadedChunk` loop a new hash map of the chunk's entities. That map iterates in its own slot order, so the spawn, equipment and metadata packets were vanilla's but not in vanilla's order. | `VanillaOrder` finds each entity's slot in the tracker map (fastutil's own probe) and orders by slot, descending, which is fastutil's iteration order. O(k log k) for k entities in the chunk. A tracker map of another type, or an unreadable table, means vanilla's full scan. | `VanillaOrderTest` (randomised; also shows that a rebuilt map changes the order), `ChunkEntityLookupGameTest` |
| F2 | Medium (CPU under flood) | `SecurityLog`: with a full limiter map and nothing idle, every event with a new address scanned all 16,384 entries, taking a lock on each, on a Netty thread. This happened in both maps. | A full map is scanned at most once per interval, by one thread (CAS). Until the next scan, new addresses share the overflow limiter. | `floodBeyondTheKeyCapScansAtMostOncePerInterval` |
| F3 | Medium (verifiability) | Nothing counted live native contexts, so lifecycles could not be checked per Java version (H4). | `NativeCounters`: idempotent counting decorators around every compressor and cipher `NativeSupport` creates, shown in `/aegis`. | `nativeCompressorCountsBalanceOnEveryPath`, `nativeCipherCountsBalanceOnEveryPath` |
| F4 | Low-Medium | `ConnectionThrottle.sweepIfDue` was check-then-act on a volatile, so several Netty threads could sweep the up to 65,536 entries at once. | `AtomicLong` + CAS: one sweeper per window. | `onlyOneThreadSweepsPerWindow` |
| F5 | Low (JMM) | `Security`'s throttle, trusted list and log were plain statics published by a volatile flag, which `loggedIn` (server thread) never read. A stale null left a player counted as pending. | One immutable `State` record behind one volatile field; every entry point reads it. | (data race; reviewed) |
| F6 | Low (off-heap leak) | `AegisLengthPrepender`: if allocating the header failed (out of direct memory), the packet buffer leaked. Netty fails the promise but does not release a message whose `write` threw. | Release the packet on any failure before it is passed on. | `prependerReleasesThePacketWhenTheHeaderCannotBeAllocated` |
| F7 | Low (race) | Compression thresholds were plain fields that `setupCompression` may set from outside the event loop. The decoder's threshold and validate flag could be read torn. | Encoder threshold `volatile`; the decoder's pair is one volatile immutable record. | (data race; reviewed) |
| F8 | Low | Refused pre-login connections closed with FIN, so the server kept a TIME_WAIT entry per refused socket during a flood. | `SO_LINGER 0` before a normal close: RST, no TIME_WAIT. Pipeline and Connection still see the close. | `refusedConnectionsAreResetNotClosedGracefully` |
| F9 | Low | Every hostile frame built a stack trace. | `QuietCorruptedFrameException` (same Netty type) and `QuietDecoderException` with the message. | `hostileFramesCostNoStackWalk` |
| F10 | Low (documented) | At 65,536 tracked addresses the throttle lets new addresses through untracked. An IPv6 /48 earning bans at about 1,100 connections/s can keep it full. Nobody is locked out, but throttling stops for new addresses. | Documented in docs/security.md; H5 below. | n/a |
| F11 | Info | `ConnectionFlushMixin.aegis$flushHandled`: plain field written on the event loop, read on the server thread. Benign. | `volatile`. | n/a |

Reviewed, no change:
- **Flush handler lookup.** `pipeline.get("aegis_flush")` matches on the first node, because the handler is added with `addFirst`. `hold()` only runs on the server thread.
- **FFM libdeflate.**
  - Both contexts are confined to the channel's event loop, so there are no locks.
  - Calls go through static-final method handles on plain longs, with no per-call allocation.
  - The library stays in the global arena for the life of the JVM, which is right for a DLL that cannot be unloaded.
  - `Linker.Option.critical` is not adopted. It would save tens of ns on calls that take 1-5 µs, but it blocks safepoints for the whole compression of a multi-millisecond chunk packet.
- **velocity-native under `--sun-misc-unsafe-memory-access=deny`.** Its `NativeConstraints` checks `hasMemoryAddress()` (checked in the 3.4.0 bytecode), so the JNI natives turn themselves off. Aegis checks the same for FFM. Moot on 1.20.1 in practice: the 0.6.0 test matrix on Java 25 shows Minecraft's Netty 4.1.82 cannot initialise at all under that flag (`objectFieldOffset` throws in `PlatformDependent`), so the game does not start; docs/java.md says not to set it.
- **Zero-copy prepender with vanilla AES.** The header runs through the cipher on its own. This was measured equal to the copying mode in 0.1.x and is still a PipelineBench line.
- **`VarInts.size`.** The 33-entry table lives in L1. An arithmetic form would only be adopted with a benchmark win.
- **Per-packet allocation.** Close to zero: slices and out-lists are recycled, buffers are pooled. PipelineBench reports B/op.
- **`TrackingFilter`.** Allocation-free, and its range is never smaller than vanilla's, so it gives identical results.
- **Config reload.** There is none at runtime. Every static is written during mixin bootstrap, before any Netty thread starts, and `Thread.start` orders those writes before the threads' reads. A future reload must publish an immutable snapshot, as `Security` now does.
- **SIMD and byte swizzling.**
  - Rejected:
    - **Vector API.** It is still incubating on 17, 21 and 25 and needs `--add-modules` at JVM launch, which a mod cannot set.
    - **Parallel CFB8 decryption** (ECB over sliding windows). It would only speed up the small serverbound direction. CFB8 encryption is serial by design.
  - Already in place:
    - Bulk copies use HotSpot's vectorised `copyMemory`/`arraycopy`.
    - VarInt writes already pack bytes into a single `writeShort`/`writeMedium`/`writeInt`.
    - libdeflate vectorises internally.
  - Not adopted: a SWAR nullping scan, which would only speed up an attack path that is already bounded.
- **The remaining O(entities × players) path.** `ChunkMap.move` calls `updatePlayer` for every tracked entity on each player movement. TrackingFilter makes each call a few ns. A spatial index would cut the work but reorders packets, so it is R1† below.

## Concept review: `docs/concepts/aegis_netcode_qos_security_architecture_jdk_17_21_25.md` (2026-12)

An AI-written design with 10 optimizations, an MRJAR layout, a mixin layer and a JMH harness. Read objectively against Aegis 0.5.5 and the 1.20.1 sources: a few ideas survive in adapted form, a few are already done or planned, and the rest need a client mod or rest on wrong claims. Its 6 "wire-compatible" items (Tiers 1-2) mostly hold up, adapted. Its 4 Tier 3 items (7-10) need a client mod and network channels, which Aegis does not have.

| Item | Verdict | Why |
|---|---|---|
| MRJAR (java21/java25 source sets) | **Reject** | ForgeGradle's reobf does not remap classes under `META-INF/versions`, so any of them that touched Minecraft would break in production. FFM is already reached from Java 17 bytecode through reflection (0.4.0), and nothing on 21 or 25 needs its own class files. |
| 1. Lock-free IPv4 throttle table, MPSC log ring | **Reject as written; adapted parts shipped in 0.6.0** | Rejected: the IPv6 path is a stub that always allows, which is a bypass. Overwriting the primary slot lets an attacker evict a victim's bucket or ban. The acceptor bounds the connection rate, so the map is not a bottleneck. The fail2ban aggregation exists only as a comment. Kept: constant-time work on the reject path (F2, F4), no stack traces (F9), and a reset close via `SO_LINGER 0` (F8) instead of `closeForcibly()`, which skips the pipeline's close events and with them Aegis's pending-connection accounting. The virtual-thread drainer is rejected: it is one long-lived blocking thread, Java 21+ only, and gains nothing. |
| 2. Inbound guard (phase ceilings, 64:1 ratio, byte budget, per-category buckets) | **Mostly done or rejected; byte budget → Phase 3** | Before login the vanilla frame (2 MiB) and decompression (8 MiB) limits already apply, and handshake/status packets are never compressed. A LOGIN ceiling of 128 KiB would break Forge's login traffic in big packs. A 64:1 ratio would kick legitimate books, signs and NBT, so Aegis keeps deflate's physical bound (1032:1). The packet classifier is a stub, and fixed per-category rates would fight vanilla's own chat-spam handling and mods. A decompressed-bytes-per-second budget is useful: added to Phase 3, with defaults taken from Phase 0 data. |
| 3. Per-event-loop FFM arenas, adaptive level 1/5 | **Adapt → E1** | The "lock contention" premise is wrong: contexts are per connection and confined to one thread. An adaptive level changes the bytes away from the configured level, so it is rejected. Sharing contexts per event-loop thread is sound, because every libdeflate or zlib call is one-shot. |
| 4. Broadcast pre-encoding | **Already planned (Phase 2)** | Same idea as the identity memo, with the cipher still per connection. The doc's version only handles uncompressed packets. |
| 5. QoS lanes, `TCP_NOTSENT_LOWAT`, DSCP | **Reject** | Reordering, coalescing and dropping packets change the wire (D1-1). Sending from `Connection.tick` adds up to 50 ms of latency. The `doSendPacket` signature does not match 1.20.1. TCP_NODELAY is already set by vanilla. With a stream cipher there is nothing left to prioritise once bytes are encoded, so NOTSENT_LOWAT gains nothing. Watermarks feed Phase 1's gauge. |
| 6. Per-viewer relevance scheduling | **Reject** | The claim that `positionCodec` accumulates deltas per viewer is false: the baseline is shared, so skipping one viewer desyncs that client (D1-2). Phase 4† (per entity) stays. |
| 7. Negotiated zstd with dictionaries | **Reject** | Needs a channel, a client mod and a second native library (D1-6). Phase 2 covers the goal wire-compatibly. |
| 8. Chunk-section hash cache, entity batches | **Reject** | Custom protocol and a client mod. The "XXH3" is a different hash, and invalidating only on `setBlockState` misses other ways a section changes, so sections would go stale. |
| 9. Block-entity NBT diffing | **Reject** | Custom wire format and a client mod, and it breaks `getUpdateTag` contracts (D2-4). |
| 10. Authenticated UDP side channel | **Reject** | Client mod, an extra port, NAT and firewall problems, and no shared secret in offline mode. Out of scope. |
| §4 mixin layer | **n/a** | It targets code 1.20.1 does not have: `TrackedEntity.broadcast` uses a for-each loop, not `Set.forEach`, and `FfmLibdeflate.decompressDirect` does not exist. Covered by the rows above. |
| §5 JMH harness | **Adapt** | PipelineBench already measures ns/op and B/op. 0.6.0 adds throttle and ordered-lookup lines. The harness's `-XX:+ZGenerational` fork flag stops Java 17 from starting and is obsolete from Java 24. |

## Roadmap

Each phase is its own release with its own measurement gate. A phase that fails its gate is dropped and recorded under "Not adopted" in `changelog.txt`. Version bumps follow the global rule (+0.0.1 per change, +0.1.0 for a change of 500+ lines).

### Hardening H1–H3 and B1–B3: shipped in 0.5.4
Implemented as planned below. A further pass over the security code while preparing the release found three more bugs, fixed in the same release:
- **B1:** `security.trustedAddresses` was only parsed when the connection throttle was on, so with `connectionThrottle=false` and `blockLog=true`, offences from trusted addresses reached the block log (and fail2ban).
- **B2:** `SecurityLog` rate-limited by full IP, while the throttle counts IPv6 per /64. Rotating through a /64 got one console line per connection, and the limiter maps could grow without bound within an interval. It now keys by IPv4 address or IPv6 /64, with a hard cap.
- **B3:** `Cidr.parse` sent malformed numeric entries (`999.1.1.1`) to DNS and expanded shorthand (`10.1` → `10.0.0.1`). It now uses Guava's strict `InetAddresses`.
- **B4** (found by the dev-server probe): the 0.2.1 login compression order queued the Set Compression write and the switch to compression as two event loop tasks. On the first login after a start, class loading on the server thread between them let a client packet be read before the decompressor existed. Both now run as one task (`LoginCompressionOrder.sendThenEnable`).
- **0.5.5 follow-up:** the "Not tested: a real client joining" gap is closed. RatPack 2.9 with a real online-mode client passed client + server (twice), client only and singleplayer; server only cannot work in that pack because its registry sync is over vanilla's 1 MiB login limit (same result without Aegis). See changelog.txt and COMPATIBILITY.md.
- **Build:** velocity-native's transitive Netty 4.2.7 had replaced Minecraft's 4.1.82 in the tests and dev runs. The dependency is now non-transitive.

Original plan:
- **H1: Guards when installing the cipher.** In `ConnectionEncryptionMixin.aegis$setupEncryption` (`:52-70`), mirroring `CompressionInstaller`:
  - Return early (vanilla path) if the channel is not open or not registered.
  - If either `addBefore` throws (for example, a mod renamed `splitter`/`prepender`), remove any handler already added, close both `VelocityCipher`s, and fall back to vanilla with a warning.
  - Today that case leaks the native OpenSSL contexts and can leave the pipeline encrypting in one direction only.
  - Test: an EmbeddedChannel without `prepender` shows both ciphers closed and no `decrypt` handler.
- **H2: Race between two JVMs extracting the DLL.** In `FfmLibdeflate.Lib.extract` (`:208-214`):
  - If `Files.move` throws an `IOException`, check whether `target` now exists with identical bytes, and use it if so.
  - Only rethrow when it does not match.
  - Test: pre-create the target with the right bytes and make the move fail; the existing file is used.
- **H3: Truncated size VarInt.** In `AegisCompressDecoder.decode` (`:48`), a frame such as the single byte `0x80` throws a generic `IndexOutOfBoundsException`. That closes the connection but records no offence. Fix:
  - Catch it around `VarInts.read`.
  - Reject the packet with `Offence.BAD_COMPRESSION`.
  - Add a matching case in `ConnectionFixesTest` or `SecurityTest`.
- **Gate:** the new tests fail without the fixes and pass with them; PipelineBench unchanged.

### Phase 0: Instrumentation (prerequisite for every gate; roughly 0.5.4 or 0.6.0)
Nothing below can pass its gate without data. This also unblocks the existing "Broadcast memoisation†" item, which is already gated on instrumentation.
- `net/stats/NetStats`: `LongAdder` counters per connection and per packet class. Counts: packets, encoded bytes, compressed bytes, compression time (sampled), outbound queue high-water, and serverbound frames/s (peak and p99).
- Hooks to reuse: the `aegis_flush` handler (`FlushControl.Handler.write`, which already sees final bytes); `AegisCompressEncoder` (bytes in/out); `AegisFrameDecoder` (serverbound frame rate).
- New subcommands under the existing `/aegis` command in `Aegis.java`:
  - `/aegis stats [reset]`: the counters above.
  - `/aegis stats chunkdata <seconds>`: a time-boxed sampler of `getUpdateTag` sizes per block-entity type in `ClientboundLevelChunkPacketData.extractChunkData`, i.e. the diagnostic left from D2-4.
- **H4: Count live native contexts** (from the audit review, claim 2.1). **Shipped in 0.6.0** as `NativeCounters` (live and created counts in `/aegis`, balance tests on Java 17, 21 and 25); Phase 0 only has to add it to `/aegis stats`. Original plan:
  - `NetStats` counters for compressors and ciphers allocated and freed, shown in `/aegis stats`.
  - A unit test asserting they balance after the channel closes.
  - This detects the hypothesised leak instead of hiding it behind a Cleaner. A Cleaner fallback is considered only if the counter ever shows a drift.
- Config: `diagnostics.stats` (default on, if the gate passes).
- **Gate:** PipelineBench overhead < 1 % per packet. The leak detector at paranoid stays clean.

### Phase 1: Outbound backpressure, chunk pacing, slow-reader guard (likely 0.6.0)
This merges D1-1 and D1-3 into one wire-compatible server-side mechanism (the server-side counterpart of 1.20.2's chunk batching).
- **Pacing gauge.** Count chunks in flight per connection: increment when the chunk packet is sent (redirect `connection.send` in `ServerPlayer.trackChunk` and attach a `PacketSendListener`), decrement on write completion. Add the connection's pending bytes from `ChannelOutboundBuffer.totalPendingWriteBytes()` as a byte gauge.
- **Defer whole calls.** New `ChunkMapPacingMixin` with a cancellable HEAD inject on `ChunkMap.playerLoadedChunk`. When the window is full, it puts the `ChunkPos` into a per-player pending set and cancels the call. Deferring the entire call keeps `trackChunk`, entity pairing, leash/passenger packets and Forge `ChunkWatchEvent.Watch` together and in order.
- **Drain.** Each tick, from the existing `ChunkMap.tick` HEAD hook in `ChunkMapFlushMixin` or a sibling, drain nearest-first by the player's *current* position. Re-check that the chunk is still in view and still a ticking chunk. Call vanilla `playerLoadedChunk` inside `FlushControl.hold(player)`, with a per-tick `ChunkPos → packet` cache so several players share one packet instance (feeds Phase 2).
- **Bubble.** The player's own chunk and the surrounding 3×3 are never deferred.
- **Unwatch.** In `updateChunkTracking` with unload, a chunk that is still pending is removed from the queue, and its `untrackChunk` and `UnWatch` are skipped (it was never watched). Clear the queue on `updatePlayerStatus(removed)`, on dimension change and on disconnect.
- **Exemptions.** Memory connections are never paced.
- **Config.** `server.chunkPacing` (†, default off for the first release), `server.chunkPacingMaxInFlight`, `server.chunkPacingMaxQueuedBytes`. `ModCompat` disables it if a mod overwrites `playerLoadedChunk` or `updateChunkTracking`; to be confirmed by a mixin audit on ATM9 and RatPack.
- **Slow-reader guard (security, independent of pacing).** Hard cap on pending outbound bytes per remote connection (default around 64 MiB). If the cap is exceeded continuously for N seconds (default 30), disconnect with a clear reason and one security log line. Today a client that stops reading makes the server buffer chunk data without bound until the timeout. This is not an offence ban, since slow links are legitimate.
- **Gate:** on a Linux container with `tc netem` (for example 4 Mbit/s, 80 ms delay), radius 12–16, compared with vanilla and with Aegis 0.5.x:
  - time from join to loading screen closed
  - keep-alive RTT p95 during a chunk burst or elytra flight
  - outbound queue high-water

  Pass only if time to interactive and RTT p95 improve and total chunk delivery time does not get materially worse.
- **Correctness tests:**
  - GameTests: chunks arrive nearest-first; entities and leash/passengers in deferred chunks appear when the chunk does; moving out of range drops pending chunks without `UnWatch`; dimension change clears the queue.
  - Unit test (EmbeddedChannel): the guard trips on a non-reading peer and not on a slow-reading one.
  - Pack boots: ATM9 and RatPack, with mixin export checked.

### Phase 2: Compress repeated content once (the existing Broadcast memoisation† item, extended)
Gated on Phase 0 showing that join-time or broadcast compression is a significant share of Netty CPU.
- **Pass-through format.** New `aegis_memo` outbound handler placed before `encoder`. On a hit it emits a `PrecompressedFrame` message. `PacketEncoder` passes non-`Packet` messages through. `AegisCompressEncoder` and `AegisLengthPrepender` gain a pass-through path for the wrapper. Valid only while Aegis compression is active, with the server-wide threshold and level.
- **Identity memo** (D1-4 adapted). Covers broadcasts (the existing allowlist) and shared chunk packet instances, from `prepareTickingChunk` and the Phase 1 per-tick cache. Uses a weak identity map; entries are released after the tick.
- **Content memo** (D1-6 adapted). Covers large join packets that are identical for every player: `ClientboundUpdateRecipesPacket`, `ClientboundUpdateTagsPacket`, and Forge login registry/config payloads above around 64 KiB.
  - Key: class + length + 128-bit hash of the encoded bytes.
  - Bounded LRU (around 32 MiB of compressed data); refcounted `ByteBuf`s, `retain()` per send.
  - Optional `pipeline.memoCompressionLevel` (libdeflate 9–12): the cost is paid once and every join receives fewer bytes.
- **Gate:**
  - CPU: N simultaneous joins on ATM9 (dev server plus headless 1.20.1 bots, which can join because Aegis registers no channels; or real clients) must show lower Netty CPU per join.
  - Correctness: bytes on the wire decompress byte-for-byte identical (unit test against vanilla's encoder).
  - Leaks: none, with the leak detector at paranoid.

### Phase 3: Serverbound packet-rate limiter (security, adapted from the token bucket idea)
- A per-connection token bucket in `AegisFrameDecoder`, PLAY state only. Over the limit, the connection is disconnected and an `Offence.PACKET_FLOOD` is recorded through the existing `Security` and `SecurityLog` (respecting `offenceBanSeconds` and the block log). The cost is one counter per frame.
- Next to it, a decompressed-bytes-per-second budget per connection in `AegisCompressDecoder` (adapted from the concept doc's Opt 2). Legal-size packets that inflate to a lot of data can still keep a Netty thread busy. It uses the same offence path and takes its defaults from Phase 0 data, not from fixed constants.
- Defaults come from Phase 0 data: a sustained and burst limit of at least 5× the p99.99 peak seen in normal ATM9 and RatPack play (inventory sorting, JEI, Create). Config `security.packetRateLimit`, `security.packetRateBurst`.
- The limiter is off when the Aegis frame decoder is not active (Packet Fixer or Krypton present).
- **Gate/tests:** `SecurityTest`-style unit tests for refill, burst and disconnect. A flood probe on the dev server is disconnected; a scripted normal-play session is never disconnected.

### Phase 4†: Per-entity far-viewer update interval (research, ships off, may be dropped)
- In `ServerEntity.sendChanges`, scale the `tickCount % updateInterval` check by 2× when the nearest `seenBy` player is beyond about 48 blocks.
- Applies only to non-player `LivingEntity`s with base interval 3, not ridden and not vehicles. `hasImpulse` and dirty metadata still send immediately, and the 400-tick resync is unchanged.
- **Gate:** at least 25 % fewer MoveEntity bytes in a mob-farm test world, and no visible stutter that a reviewer flags at that distance. Known downside: a 3-step client lerp combined with a 6-tick interval makes far mobs move, then pause.

### H5: IPv6 /48 aggregation in the throttle (security, from F10)
- When one /48 holds more than a set number of tracked /64 entries (default about 64), map further /64s of that /48 to one shared /48 entry with the same limits and ban.
- A /48 can then no longer fill the 65,536-entry table, and so cannot switch throttling off for everyone else.
- Keep a per-/48 count in a second map, decremented by the sweep.
- **Gate/tests:** a `SecurityTest` flood from 70,000 /64s of one /48 keeps `tracked()` small; different /48s stay independent; a ban on the shared entry applies to the whole /48.

### E1: Compressor contexts per Netty thread (memory, adapted from the concept doc's Opt 3)
- **Today:** every connection owns one compressor/decompressor pair. A libdeflate compressor at level 6-12 holds hundreds of KB to over 1 MB of native memory, and java.util.zip's Deflater about 256 KB.
- **Change:** every call is one-shot (libdeflate) or reset after each packet (Velocity's Java compressor), so one context per event-loop thread can serve all its connections. That gives the same bytes at the configured level, and memory per thread instead of per connection.
- **Lifecycle:**
  - Held in a `FastThreadLocal` and freed in `onRemoval` when the thread ends.
  - Only used on `FastThreadLocalThread`s. Other threads (tests, foreign event loops) keep per-connection contexts.
  - `NativeCounters` must show live contexts bounded by the thread count.
- **Gate:**
  - Native memory per 100 connections, measured through `NativeCounters` plus RSS.
  - PipelineBench unchanged.
  - Compressed bytes identical to per-connection contexts (unit test).

### R1†: Vanilla-ordered spatial index for the entity tracker (research, ships off)
- `ChunkMap.move` is O(tracked entities) for every player movement packet.
- **Proposal:** iterate only:
  - the tracked entities in the chunks within view distance of the player, plus
  - the entities currently paired with the player, so they can be removed.

  Then put them back into the tracker map's own order with `VanillaOrder`, so `updatePlayer` sees them in vanilla's order.
- **Needs:**
  - a per-player set of paired entities, kept up to date from `addPairing`/`removePairing`;
  - a cost model: up to (2·view+1)² section lookups versus a cheap full scan.
- **Gate:**
  - Byte-identical packet traces against vanilla on a scripted session (GameTest).
  - A tick-time win on an entity-heavy world (for example 10,000 entities, 100 bots).
  - Off by default until both hold.

### M1: Drop `.slice()` in the cipher decoder (micro-optimisation, may be dropped)
- `AegisCipherDecoder:25` allocates one `SlicedByteBuf` per socket read. Remove it and pass the retained buffer on.
- **Gate:** PipelineBench allocation per packet drops measurably, and the leak detector at paranoid stays clean. Otherwise record it under "Not adopted".

## Not adopted (to record in `changelog.txt` with the next release)
- From the concept doc review (2026-12, details in "Concept review" above):
  - MRJAR source sets (reobf does not remap versioned classes; nothing needs them).
  - Lock-free IPv4-only throttle table and MPSC log ring (IPv6 bypass, slot eviction; adapted parts shipped as F2, F4, F8, F9).
  - `closeForcibly()` for refused connections (skips close events; `SO_LINGER 0` instead).
  - Virtual-thread log drainer (one blocking thread; no gain).
  - LOGIN-phase 128 KiB decompression ceiling, 64:1 ratio limit, fixed per-category packet buckets.
  - Adaptive compression level 1/5 (changes the bytes).
  - QoS lanes, velocity coalescing, ambient-packet dropping, `TCP_NOTSENT_LOWAT`, DSCP marking.
  - Per-viewer relevance scheduling (shared `positionCodec` baseline).
  - zstd + dictionary, chunk-section hash cache, entity batch packets, block-entity NBT diffs, UDP side channel (client mod, protocol change).
  - JMH plugin (PipelineBench extended instead).
- From the 2026-12 audit: the Vector API (incubating, needs a launch flag), parallel CFB8 decryption, a SWAR nullping scan, `Linker.Option.critical`.
- Per-viewer replication rate and frustum or vertical culling (shared relative-move baseline; gameplay-visible).
- Entity metadata delta stripping (vanilla already equality-checks).
- Block delta coalescing (vanilla already sends final states; ghost-block risk).
- NBT pruning (breaks mod renderers; only a diagnostic is kept).
- Singleplayer zero-serialization (vanilla already skips it in memory).
- zstd dictionaries (protocol change; replaced by Phase 2).
- QoS packet reordering (ordering semantics; replaced by Phase 1).
- Client jitter buffer (out of scope, adds latency).
- From the `aegispossiblebugs.pdf` audit (details in "Audit review" above):
  - Event-loop dispatch in the cipher encoder (1.1: Netty already dispatches off-loop writes).
  - Slicing in the cipher encoder (1.2: velocity-native already adds `readerIndex`).
  - Loading the libdeflate tmp file directly (1.3: leaves one DLL per launch; H2 instead).
  - Splitting the zlib header check (1.4: identical behaviour; H3 covers the real gap).
  - `Cleaner` on `FfmLibdeflate` (2.1: no leak path found, does not cover JNI natives; H4 detects instead).
  - Caffeine for the throttle map (2.2: already bounded and swept).
  - Entity-removal hooks for `ChunkEntityLookup` (2.3: it holds no state).
  - Removing the `claimed + 1` cap (3.2: it is the decompression-bomb bound).
  - `writeBytes(buf)` in `ensureCompatible` (3.3: no speed difference).
  - Smaller compression output guess (3.4: nothing is pinned; a miss recompresses).
  - Forge-channel payload exemption (4.1: limits are already raised and configurable).

## Files touched (as phases are implemented)
- New:
  - `net/stats/NetStats.java`
  - `server/ChunkPacer.java`
  - `mixin/pacing/ChunkMapPacingMixin.java`
  - `mixin/pacing/ServerPlayerTrackChunkMixin.java`
  - `net/flush/OutboundGuard.java`
  - `net/memo/*`
  - `mixin/tracking/ServerEntityIntervalMixin.java`
- Extended:
  - `FlushControl.java` (byte gauge)
  - `AegisCompressEncoder` / `AegisLengthPrepender` (pass-through)
  - `AegisFrameDecoder` (rate bucket)
  - `Features` / `AegisConfig` / `ModCompat` (switches)
  - `Aegis.java` (`/aegis stats`)
  - `ConnectionEncryptionMixin` (H1), `FfmLibdeflate` (H2), `AegisCompressDecoder` (H3), `AegisCipherDecoder` (M1)
  - `ConnectionThrottle` (H5), `NativeSupport` / `SharedCompressor` (E1), `ChunkMapTrackingMixin` (R1†)
  - `aegis.mixins.json`
  - README Roadmap table
- Tests:
  - `src/test` (EmbeddedChannel units, PipelineBench cases)
  - `src/gametest` (pacing order, entity and Watch ordering)
  - Linux container + netem scenario next to `ContainerTestMain`


## Source references
Every "already vanilla" claim cites a line in the 1.20.1 sources: `SynchedEntityData:129`, `ServerEntity.sendChanges`, `EntityType.Builder` default `updateInterval = 3`, `ChunkHolder:150–218`, `ChunkMap:757, 885–905, 1259–1295, 1385–1401`, `Connection:354`, `ServerConnectionListener:102`, `ReceivingLevelScreen:47`, `ClientPacketListener:539` (lerp 3). They can be re-checked with `unzip -p` on `forge-1.20.1-47.4.16_mapped_official_1.20.1-sources.jar`.
