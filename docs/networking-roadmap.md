# Networking roadmap (post-0.5.3)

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
- **H4: Count live native contexts** (from the audit review, claim 2.1):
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
- Defaults come from Phase 0 data: a sustained and burst limit of at least 5× the p99.99 peak seen in normal ATM9 and RatPack play (inventory sorting, JEI, Create). Config `security.packetRateLimit`, `security.packetRateBurst`.
- The limiter is off when the Aegis frame decoder is not active (Packet Fixer or Krypton present).
- **Gate/tests:** `SecurityTest`-style unit tests for refill, burst and disconnect. A flood probe on the dev server is disconnected; a scripted normal-play session is never disconnected.

### Phase 4†: Per-entity far-viewer update interval (research, ships off, may be dropped)
- In `ServerEntity.sendChanges`, scale the `tickCount % updateInterval` check by 2× when the nearest `seenBy` player is beyond about 48 blocks.
- Applies only to non-player `LivingEntity`s with base interval 3, not ridden and not vehicles. `hasImpulse` and dirty metadata still send immediately, and the 400-tick resync is unchanged.
- **Gate:** at least 25 % fewer MoveEntity bytes in a mob-farm test world, and no visible stutter that a reviewer flags at that distance. Known downside: a 3-step client lerp combined with a 6-tick interval makes far mobs move, then pause.

### M1: Drop `.slice()` in the cipher decoder (micro-optimisation, may be dropped)
- `AegisCipherDecoder:25` allocates one `SlicedByteBuf` per socket read. Remove it and pass the retained buffer on.
- **Gate:** PipelineBench allocation per packet drops measurably, and the leak detector at paranoid stays clean. Otherwise record it under "Not adopted".

## Not adopted (to record in `changelog.txt` with the next release)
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
  - `aegis.mixins.json`
  - README Roadmap table
- Tests:
  - `src/test` (EmbeddedChannel units, PipelineBench cases)
  - `src/gametest` (pacing order, entity and Watch ordering)
  - Linux container + netem scenario next to `ContainerTestMain`


## Source references
Every "already vanilla" claim cites a line in the 1.20.1 sources: `SynchedEntityData:129`, `ServerEntity.sendChanges`, `EntityType.Builder` default `updateInterval = 3`, `ChunkHolder:150–218`, `ChunkMap:757, 885–905, 1259–1295, 1385–1401`, `Connection:354`, `ServerConnectionListener:102`, `ReceivingLevelScreen:47`, `ClientPacketListener:539` (lerp 3). They can be re-checked with `unzip -p` on `forge-1.20.1-47.4.16_mapped_official_1.20.1-sources.jar`.
