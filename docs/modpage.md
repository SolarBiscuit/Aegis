# Aegis

Aegis is a network security and performance mod for Forge 1.20.1. It hardens the server against connection abuse and malformed packets, and makes the network pipeline faster on both sides. It does not change the protocol: Aegis registers no network channels, so it works with vanilla clients, with servers that don't have it, and on either side alone.

It started as a merge of **Krypton**, **Very Many Players (VMP)** and **Packet Fixer**, and it still replaces them. This page covers what Aegis does today, the security work and the speedups; the inherited features are listed briefly at the end.

Why it exists:

1.  **Security that vanilla doesn't have.** Vanilla 1.20.1 has no per-address connection limits, and the mods that raise packet limits (Packet Fixer) did it by removing the checks that protect the server. Aegis raises the limits and keeps the protection.

2.  **Speed where it can be measured.** Every change was benchmarked against vanilla's handlers first, and anything that didn't pay off was dropped. Rejected ideas and the reason for each are kept in the changelog.

3.  **Compatibility.** Aegis is built and tested to work next to heavy Forge packs (tested with All the Mods 9, Better MC 4, Valhelsia 6 and a 400+ mod pack), and turns off its own overlapping parts when another mod already patches the same code.

## Security (server)

All of this applies to real network connections only, never to singleplayer's in-memory connection.

### Connection throttle

Vanilla lets one address open sockets as fast as it likes and keep every one of them stuck at the handshake or login. Aegis limits each address:

*   a burst of **10 new connections**, refilled at 10 per 3 seconds;
*   at most **8 connections at once** that have not reached the game yet (server-list pings, logins in progress).

A connection over either limit is closed as soon as it opens, before anything is decoded. Loopback and the addresses you list in `security.trustedAddresses` are never limited, IPv6 is counted per /64, and the address table is capped so a flood can't grow it without bound.

### Offence bans

An address that sends something no real client sends is refused for 60 seconds (configurable):

*   a malformed or oversized frame length;
*   a compressed packet with an impossible header, a cut-off size field, or a size it cannot have (decompression bomb);
*   a zlib stream that asks for a preset dictionary.

### Block log for fail2ban / CrowdSec

With `security.blockLog` on, refused connections and offences are written to `logs/aegis-security.log` in a fixed format, at most one line per address (or IPv6 /64) and reason every 10 seconds, from a background thread. Example fail2ban and jail files are included, so an address that keeps attacking after Aegis's own ban is blocked in the firewall before it reaches Java. Console logging is rate limited the same way, so a flood can't fill the log.

### Rejecting invalid packets before allocating memory

Packet Fixer lets a connection that hasn't logged in announce a huge packet, and the server holds memory for it until the read timeout. Aegis:

*   applies the raised packet limits only once a player has logged in (before that, vanilla's 2 MiB frame limit applies);
*   rejects an oversized frame from its length header alone, before buffering any of it;
*   rejects any claimed decompressed size beyond what DEFLATE can produce from the data (about 1032x), before allocating;
*   caps decompression at the claimed size and requires an exact match;
*   rejects zlib streams with a preset dictionary. Left alone, one of these spins a Netty thread at 100% forever and stalls every connection on it, and any logged-in client could send one.

_(A 200 MiB frame announced before login is closed in milliseconds: about 3 ms in the benchmark, against a connection that stayed open for 15 s or more with Packet Fixer.)_

### Fixes to login and connection handling

*   **Login compression order.** Vanilla turns on compression only after the socket accepts the Set Compression packet, but writes Login Success right away. On a busy socket it went out uncompressed and the client disconnected with "Badly compressed packet". Aegis turns compression on in the same step as the write, so nothing is sent or read out of order.
*   **Memory leaks.** Forge never releases the buffers of login query packets, so every join leaked direct memory (megabytes in big packs). Aegis keeps that data in heap buffers the garbage collector reclaims, and frees native compression memory as soon as a connection closes.
*   **Non-blocking disconnect.** Kicking a player no longer stalls the server thread waiting for their socket to close.

## Performance

Figures are from the project's microbenchmark (20,000 packets, mixed small and chunk-sized, against vanilla's handlers). They measure handler cost, not server tick time or client frame rate.

### Native compression on every platform

libdeflate does the compressing and decompressing on Linux and macOS (arm64) through velocity-native, and on **Windows x64 with Java 22+** through Java's Foreign Function API, where there was no native compression before. It uses vanilla's compression level by default, and its output is 0.4% smaller than `java.util.zip` at the same level, so the speed doesn't cost bandwidth.

| | Compression | Decompression |
|---|---|---|
| Windows, Java 25 (FFM) | **4.96x faster** | **2.09x faster** |
| Linux (JNI) | **4.4x faster** | **1.9x faster** |

Everything falls back to Java's own zlib if the native library can't load.

### Zero-copy framing

Vanilla copies every incoming packet out of the receive buffer and every outgoing packet into a new buffer just to put a length in front of it. Aegis hands out slices of the receive buffer and writes the length as its own small buffer. The frame splitter is **4.2x faster** on Java 25 (1.7x on Java 17), the length prepender is about 2x faster on Windows, and allocation per packet in the framing and compression handlers is **83-96% lower** than vanilla. Floods of empty "nullping" packets are skipped in one step.

### Flush batching across the tick

In vanilla, every packet triggers its own socket flush. Aegis holds flushes while a dimension runs its chunk tick (block changes and entity tracking) and while a player's chunks load, then flushes each connection once. A flush still goes out every 64 KiB, so large bursts aren't delayed.

### Entity tracking pre-check

For every player movement, vanilla checks the moving player against every tracked entity in the dimension. Aegis skips the calls that can only end in "not visible", with results identical to vanilla, and when a chunk is sent it looks only at that chunk's entities instead of the whole dimension. The pre-check measures from the player's camera too, so cameras and scrying mods still work.

_(Honest numbers: these reduce work per tick, but no change in server tick time was measurable in a single-run comparison on All the Mods 9, so Aegis doesn't claim one.)_

## Included from the original mods

*   Raised packet limits and timeouts (from Packet Fixer), with the server read timeout and keep-alive interval bugs fixed. Fixes errors like `Payload may not be larger than 1048576 bytes`, `length wider than 21-bit` and `Tried to read NBT tag that was too big`.
*   Krypton's zero-copy pipeline and VMP's flush and tracking ideas, rebuilt without their use-after-free, leak and invisible-entity bugs.

## Installation

*   **Optional on both sides.** It works on the server only, the client only, or both. Packets larger than vanilla's limits (some big modpacks' login registry sync) need Aegis, or Packet Fixer, on the receiving side.
*   Recommended: install on both the server and the client.
*   Requires Java 17 or newer. Native compression on Windows needs Java 22+. Java 24+ prints a native-access warning, which `--illegal-native-access=allow` silences.
*   Everything can be toggled in `config/aegis.properties`. Operators can run `/aegis` to see active modules and limits.
*   Behind a proxy or load balancer, add its address to `security.trustedAddresses`. Aegis turns the throttle and block log off by itself when it detects a proxy-forwarding mod.

## Compatibility

| Mod                                         | Status                                                                                                                                                   |
| ------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Krypton Reforged / Krypton Reno             | **Incompatible.** The game won't start with both installed.                                                                                              |
| Krypton (Fabric, through Sinytra Connector) | Detected; Aegis turns off its overlapping parts. Not needed alongside Aegis.                                                                             |
| Very Many Players                           | Not supported. If detected, Aegis turns off its overlapping parts.                                                                                       |
| Packet Fixer                                | **Compatible.** Aegis turns off its packet limits, timeouts, splitter/prepender and compression, so Packet Fixer's apply. Removing Packet Fixer is recommended. |
| Connectivity                                | **Compatible.** Aegis turns off its timeouts, outgoing packet size limit and non-blocking disconnect, so Connectivity's settings apply.                  |
| Axial / RatNetworking (old jars)            | **Incompatible.** Aegis is the same mod under a new name; delete the old jar. Your old config is migrated on first start.                                 |

## License

GPL-3.0-or-later. Based on Krypton (LGPL-3.0), VMP (MIT) and Packet Fixer (MIT), and bundles velocity-native (GPL-3.0) and libdeflate (MIT) for native compression.
