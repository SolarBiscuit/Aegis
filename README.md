<p align="center">
  <img src="docs/logo/aegis-banner.png" alt="Aegis logo, a server rack behind a purple shield with four arrows: faster, safer networking for Minecraft Forge 1.20.1" width="100%">
</p>

# Aegis

Network stack optimisations, defect fixes and server-side connection hardening for Minecraft 1.20.1 (Forge 47.x).

Aegis consolidates and corrects the networking changes in [Krypton](https://github.com/astei/krypton), [VMP](https://github.com/RelativityMC/VMP-fabric) and [Packet Fixer](https://github.com/TonimatasDEV/PacketFixer), and adds per-address connection limiting, which vanilla 1.20.1 does not have. It registers no network channels and does not change the protocol.

Formerly RatNetworking, then Axial (before 0.5.0).

## Deployment

Aegis is optional on each side and wire-compatible with vanilla and with Aegis-less peers.

| Side | Components that apply |
|---|---|
| Server | All components |
| Client | Frame decoder and length prepender, compression, packet limits, timeouts, buffer-leak fixes |

Server-only: flush consolidation, entity tracking changes, non-blocking disconnect, connection throttle, offence bans and the block log.

## Components

Items marked † are experimental. Each is benchmarked first, ships disabled, and is removed if it does not pay off.

### Framing and compression

- **Frame decoder.** Replaces `Varint21FrameDecoder`. Emits retained slices of the cumulation buffer instead of copying each frame. Consumes runs of zero-length frames ("nullping") in one pass. Rejects an oversized frame from its length prefix, before buffering the body.
- **Length prepender.** Packets are encoded with 6 bytes of room in front, and the length and size headers are written into that room, so a packet is neither copied nor split into two buffers. Buffers that may share memory with another one are left alone; they get the length as a separate buffer.
- **Compression.** libdeflate where available, `java.util.zip` otherwise. Level is configurable (default 6).

  | Platform | Backend |
  |---|---|
  | Linux (glibc and musl), Windows and macOS, on x86-64 and ARM64, Java 17+ | libdeflate 1.27 via [aegis-deflate](https://github.com/SolarBiscuit/aegis-deflate) |
  | Other | `java.util.zip` |

  If the native library cannot be loaded, `java.util.zip` takes over, and the log and `/aegis` say why. `pipeline.natives=false` disables native code.
- **One compressor per network thread**, shared by its connections and created on the first packet that needs it. Memory for compression no longer grows with the number of players beyond that.
- **VarInt size** without a loop. Per-packet allocation in the frame decoder and the compression handlers is 83-96 % lower than vanilla.

### Flushing and the server tick

- **Flush consolidation.** While a level ticks chunks and entity trackers, and during a player's chunk load, flushes on remote connections are held and issued once per connection. Writes are still queued immediately and in order, so only the socket write is batched. The start and end of a hold are queued in line with the packets, so batching also works while a connection's Netty thread is behind, and a connection that was sent nothing is not woken. A held flush is released early at 64 KiB pending. Writes made without a flush (some mods) are flushed on the next network tick.
- **Non-blocking disconnect.** `Connection.disconnect` no longer blocks the calling thread on `awaitUninterruptibly()` for remote server-side connections. Client and in-memory connections keep vanilla behaviour.
- **Entity tracker pre-check.** Skips `ChunkMap.TrackedEntity#updatePlayer` calls that can only be no-ops: the player is not in `seenBy` and, horizontally, both the player and its camera entity are beyond `viewDistance * 16`. Results are identical to vanilla. Measuring from the camera keeps SecurityCraft cameras, Ars Nouveau scrying and Steam 'n' Rails conductor possession working.
- **Chunk entity lookup.** On chunk send, collects the tracked entities for that chunk from the level's entity sections instead of iterating every tracked entity in the dimension. Vanilla's loop still builds the packets, and it gets the entities in the order its own full scan would have met them, so the packets and their order are vanilla's. Falls back to the full scan when called off the server thread, if another mod replaced the tracker map, or if the lookup fails.
- **Broadcast memoisation†.** Compresses a broadcast packet once for all recipients, for an allowlist of vanilla packet types. Ships disabled, and only proceeds if instrumentation shows redundant compression is a significant share of network CPU.

### Packet limits, timeouts, defect fixes

- **Packet size limits.** Packet Fixer removes the limits in both directions, which lets an unauthenticated client force the server to buffer up to 2 GiB per connection and to allocate a packet's claimed decompressed size up front. Aegis instead sets:

  | Direction | Limit | Applies |
  |---|---|---|
  | Clientbound | 128 MiB | All protocol states (Forge syncs registries during login) |
  | Serverbound | 16 MiB | PLAY only. HANDSHAKE, STATUS and LOGIN keep vanilla's 2 MiB frame / 8 MiB uncompressed |
  | NBT in one packet | 64 MiB clientbound, 8 MiB serverbound | Vanilla: 2 MiB. The serverbound quota covers what is decoded on the Netty thread, modded packets and "unlimited" NBT reads included |

- **Decompression.** Rejects a declared uncompressed length above what deflate can produce (compressed length x 1032) before allocating. Inflate output must equal the declared length. Streams with a preset dictionary (FDICT) are rejected.
- **Timeouts.** Read timeout and login timeout default to 120 s. The read timeout applies from LOGIN onward on both sides. HANDSHAKE and STATUS keep vanilla's 30 s, so a dead server in the server list still times out as before. The keep-alive timeout defaults to 60 s, with keep-alives still sent every 15 s.
- **Login compression ordering.** Vanilla enables compression only after the socket accepts the Set Compression packet, but writes Login Success immediately. On a busy socket Login Success could go out uncompressed, and the client disconnected with "Badly compressed packet". Compression is now enabled immediately after Set Compression is written.
- **Compressor lifetime.** A connection that closes during compression setup leaks nothing, and the native memory of replaced deflaters is freed immediately.
- **Offences.** A client is only blamed for damaged data. An error on the server's side while decompressing, such as no memory left, closes the connection without a ban. After the first offence, the rest of what the connection sent is dropped.
- **Buffer ownership.** Login queries and custom payloads are copied to heap buffers so the originals are released.

### Server security

All of this applies to real network connections only, never to singleplayer's in-memory connection.

- **Connection throttle.** Per source address: a token bucket of 10 new connections, refilled at 10 per 3 s, and at most 8 concurrent connections that have not reached PLAY. A connection over either limit is closed on accept, before it gets a pipeline or a network thread of its own. Loopback and `security.trustedAddresses` (addresses or CIDR) are exempt. IPv6 is keyed on /64; once 64 of them are tracked in one /48, the rest of that /48 shares one entry, so a single /48 cannot fill the table. The table is capped at 65,536 entries; beyond that new addresses pass unthrottled, which bounds memory during a flood.
- **Handshake timeout.** A connection that has not started logging in after 30 s (`security.handshakeTimeoutSeconds`) is closed. Vanilla's read timeout starts over with every byte, so a client sending one byte now and then could hold a socket forever. Works without the throttle, so also behind a proxy.
- **Slow-reader guard.** Unsent data has no limit in vanilla. A connection with more than 64 MiB waiting is closed when not a single byte has left for 30 s, or at 256 MiB even if the client still reads (`security.slowReader*`). Never a ban. Works without the throttle.
- **Offence bans.** A source address is refused for 60 s (`security.offenceBanSeconds`) after any of: malformed frame length, frame over the limit, impossible compressed header or declared size (decompression bomb), preset-dictionary stream. Conforming clients do not send these.
- **Log rate limiting.** One log line per address and reason per minute, with a repeat count.
- **Block log** (`security.blockLog`, off by default). Writes `logs/aegis-security.log` from a background thread, at most one line per address and reason every 10 s, in a fixed format. Example fail2ban filter and jail are in [`docs/fail2ban/`](docs/fail2ban/); the same file works with CrowdSec. Firewall changes stay outside the game process.
- **Proxy detection.** The throttle and block log disable themselves when Proxy-Compatible-Forge, BungeeForge or FabricProxy-Lite is present, since every player then shares the proxy's address. For other proxies, load balancers or NAT, add the address to `security.trustedAddresses`.

### Compatibility

- **Statistics.** `/aegis stats` (op) shows what the server sends and receives: which kinds of packets, mod channels and block entities take the most bytes, how long compressing takes, how much is waiting for each player and how much each client sends. On by default, `diagnostics.stats=false` turns it off. Nothing is written to disk or sent anywhere.
- Modules that overlap with Krypton Reforged / Reno, Packet Fixer, Connectivity, VMP or Immersive Portals disable themselves when those mods are present. `/aegis` (op) lists active modules, the compression backend, live compressors (these should fall back once players disconnect), limits and notes.
- Tested on the All the Mods 9, Better MC 4 and Valhelsia 6 server packs and the RatPack 2.9 server, on Java 17 and 25.

## Performance

A change ships only if a benchmark or an in-game test shows it is faster. Rejected candidates and the reason for each are recorded under "Not adopted" in [`CHANGELOG.md`](CHANGELOG.md).

<p align="center">
  <img src="docs/img/aegis-cost.png" alt="Measured cost of Aegis's packet handlers against vanilla's" width="90%">
</p>

Figures are from PipelineBench, the project's microbenchmark: 20,000 packets, mixed small and chunk-sized, run against vanilla's handlers on Windows with Temurin 25 unless noted. They measure handler cost, not server tick time or client frame rate.

| Area | Result |
|---|---|
| Compression | libdeflate vs vanilla, Linux, Java 17 and 25: encoder 4.9x, decoder 2.0x. Windows, Java 17 and 25 (0.10.0): 5.4x and 2.1x. Output is 0.4 % smaller than `java.util.zip` at level 6 |
| Framing | Frame decoder 4.2x (Java 25) and 1.7x (Java 17). Length prepender 1.8-2x (Windows, Java 17). VarInt size about 4x (Linux, 0.10.0) |
| Flushing | One flush per connection per tick instead of one per packet. Cost: one volatile read per connection per tick |
| Statistics | `/aegis stats` costs 3 ns per sent packet and 2 to 5 ns per received one: 0.1 to 0.7 % with this mix, 1 to 3.5 % for the smallest packets alone (Linux, 0.11.0) |
| Overhead | `VarInts.write` is about 1 ns per packet slower than vanilla's; it is used only for Aegis's own length prefix |
| Server tick | No improvement measured. All the Mods 9, single one-minute run per setup: median 14.7 ms (shipped, with Packet Fixer) vs 14.9 ms (Aegis in its place); p95 32.1 ms vs 38.0 ms. With one run each, treat these as noise |
| Pre-auth frame limit | A STATUS connection announcing a 200 MiB frame stayed open 15 s or longer under Packet Fixer. Aegis closes it in about 3 ms |

## Roadmap

| Release | Scope |
|---|---|
| 0.1.x | Krypton, VMP and Packet Fixer merged and corrected. Compatibility fixes for large packs |
| 0.2.x | Login compression ordering, compressor leak, read timeout scope, flush safety net, chunk lookup guard |
| 0.3.0 | Connection throttle, offence bans, block log, fail2ban files |
| 0.4.0 | Java 25 audit, libdeflate on Windows via FFM |
| 0.5.x | Rename from Axial, rack + shield logo. 0.5.4: security log and trusted-address fixes, cipher install guards, concurrent libdeflate extraction, truncated-VarInt offence. 0.5.5: banner, icons and mod-list icon redrawn around the rack + shield mark; RatPack 2.9 re-vetted |
| 0.6.x | 0.6.0: audit fixes: chunk entity packets in vanilla order, native context counters in `/aegis`, constant-time security log and throttle sweep under floods, RST for refused connections, leak and race fixes; tested on Java 17, 21 and 25. 0.6.1: handshake timeout, separate NBT quota for client packets |
| 0.7.x | 0.7.0: flush batching that keeps working while a Netty thread is behind. 0.7.1: packet headers written in place, no copy |
| 0.8.x | 0.8.0: throttle under large floods: one IPv6 /48 cannot fill the table, cleanup in small steps. 0.8.1: a quota for "unlimited" NBT from clients. 0.8.2: slow-reader guard. 0.8.3: packet headers are never written into a mod's own array. 0.8.4: waiting packets give unused memory back; bans and limits no longer follow the PC's clock |
| 0.9.x | [aegis-deflate](https://github.com/SolarBiscuit/aegis-deflate), a library of its own, replaces velocity-native: the same native compression on every platform, Windows on Java 17 and 21 included. The optional OpenSSL cipher is gone: 0.93 to 1.04 times the speed of vanilla's. 0.9.1: aegis-deflate 0.1.0-dev.8 |
| 0.10.0 | [aegis-netty](https://github.com/SolarBiscuit/aegis-netty), a second library of its own, holds the parts of the pipeline and connection hardening that do not depend on Minecraft. Same bytes on the wire, one compressor per network thread, and floods are refused earlier |
| 0.11.0 (current) | `/aegis stats`: bytes and compression time per kind of packet, mod channel and block entity, data waiting to be sent, and what each client sends per second. The later phases need these numbers |
| Next: phase 1 | Backpressure-aware chunk pacing (nearest first, 3×3 never deferred)† |
| Next: phase 2 | Compress repeated content once: broadcast and shared chunk packets, identical join payloads (recipes, tags, registries)† |
| Next: phase 3 | Serverbound packet-rate limiter, with limits set from phase 0 data |
| Next: phase 4 | Far-viewer entity update interval† (research) |
| Next: R1† | Vanilla-ordered spatial index for the entity tracker† (research) |

Each release has a measure-first gate. An item that fails it is dropped and recorded in the changelog. No dates are committed.

Not planned:

- **io_uring transport.** Minecraft 1.20.1 ships Netty 4.1.82, shared by every mod; the io_uring transport needs Netty 4.2. Research only.
- **TCP_QUICKACK.** Linux clears it after the next ACK, so setting it once per socket has little effect.

## Requirements

- Minecraft 1.20.1, Forge 47.x
- Java 17 or newer. Java 24+ prints a native-access warning; `--illegal-native-access=allow` suppresses it.
- Incompatible with the old Axial and RatNetworking jars, which patch the same code. Forge stops at load with a message naming the conflicting mod.

## Installation

1. Remove Axial / RatNetworking, and optionally Packet Fixer and Krypton Reforged / Krypton Reno. If one of those stays, Aegis disables its overlapping modules.
2. Put `aegis-1.20.1-<version>.jar` in `mods` on the server, the clients, or both.
3. Configuration is `config/aegis.properties`. On first start it is seeded from `axial.properties` or `ratnetworking.properties` if either exists. Every module has an on/off switch.

## Building

```bash
./gradlew build
```

Requires JDK 17, and [aegis-deflate](https://github.com/SolarBiscuit/aegis-deflate) and [aegis-netty](https://github.com/SolarBiscuit/aegis-netty) cloned next to this folder. aegis-deflate needs its native files built (`native/build.py`); without them the jar works, but only with `java.util.zip`. Output: `build/libs/aegis-1.20.1-<version>.jar`. `./gradlew test` runs the unit tests with Netty's leak detector at `paranoid`.

## Licence and attribution

Aegis is GPL-3.0-or-later ([`LICENSE`](LICENSE)). Copyright (C) 2026 SolarBiscuit.

Derived or bundled components. Licence texts are in [`licenses/`](licenses/) and the jar; [`NOTICE`](NOTICE) lists what is used from each.

| Component | Author | Licence | Use |
|---|---|---|---|
| Krypton | Andrew Steinborn and contributors | LGPL-3.0 | Derived code |
| VMP | ishland | MIT | Derived code |
| Packet Fixer | TonimatasDEV | MIT | Derived code |
| aegis-deflate 0.1.0-dev.8 | SolarBiscuit | MIT | Bundled unmodified (jar-in-jar) |
| aegis-netty 0.1.0-dev.8 | SolarBiscuit | MIT | Bundled unmodified (jar-in-jar) |
| libdeflate 1.27 | Eric Biggers, Google LLC | MIT | Compiled into aegis-deflate's native files |

Aegis is an independent project, not affiliated with or endorsed by Mojang Studios, Microsoft, Minecraft Forge, or the authors above.

## Issues

[Aegis issue tracker](https://github.com/SolarBiscuit/AegisNetworking/issues). Include the Aegis and Java versions, the other networking mods installed, `latest.log` and the output of `/aegis`. For lag or high traffic, also `/aegis stats` and `/aegis stats sent`.
