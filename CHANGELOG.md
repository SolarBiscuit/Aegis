## Before each jar rebuild: bump mod_version in gradle.properties (+0.0.1 per change, +0.1.0 when a change adds/removes 500+ lines, +1.0.0 only on request) and prepend an entry here.

Aegis 1.20.1-0.11.0
2026-12-30

New: /aegis stats, for operators. It shows what a server sends and receives, which nobody could see before. Over 500 new lines, hence 0.11.0. What is sent does not change.
- /aegis stats: packets and bytes in both directions, before and after compression, the time for compressing, how much is waiting to be sent, and how much one client sends per second.
- /aegis stats sent, received: the ten kinds of packets with the most bytes. channels: the same for mods' packets, by channel. blockentities: the block entities in sent chunks, with the largest of each kind. players: waiting data, traffic and ping of each player. reset: start again at 0.
- On by default; diagnostics.stats=false turns it off. Nothing is written to disk or sent anywhere. A client counts nothing, and neither does singleplayer without LAN guests.
- Cost, on a Ryzen 5 5600X: 3 ns for a sent packet and 2 to 5 ns for a received one. With a mix of small and chunk-sized packets that is 0.1 to 0.2 % (Java 17) and 0.5 to 0.7 % (Java 25) of the time in the packet handlers. For the smallest packets alone it is 1 to 3.5 %.
- Checked with 46 logins against a client that counts by itself: the packets and bytes that it sent agree. The server counts up to 1 % more packets than arrive, because some are still on their way when a client leaves.
- Next to Krypton or Packet Fixer the bytes on the wire and the time for compressing are not known, because their handlers do that part. Everything else is counted.
- The time for compressing is time on the clock. If there are more busy threads than processor cores, it looks longer than the work was.
- The comment of pipeline.fastVarInt in the config said that sizes come from a table and are 10x faster. Since 0.10.0 they are calculated, about 4x faster than vanilla.

Aegis 1.20.1-0.10.0
2026-12-29

The network pipeline now comes from aegis-netty, a library of our own (https://github.com/SolarBiscuit/aegis-netty), which is inside the jar like aegis-deflate. It replaces about 2,000 lines of the mod, hence 0.10.0. The bytes that are sent are the same as in 0.9.1, and so are the settings and the format of the security log.
- One compressor for each network thread, not for each player. That saves memory when there are more players than network threads: 500 connections took 0.4 MiB on one thread in the library's test, and 114 MiB with one compressor each.
- On a server, connections that the throttle refuses are closed before they get a network thread of their own. The setting is still security.connectionThrottle. If another mod opens the port in its own way, the connection is refused a moment later, as before.
- Small packets below the compression threshold are read about 30 % faster than in 0.9.1 (62 instead of 88 ns on a Ryzen 5 5600X). Everything else is as fast as before.
- Most of the code that came from Krypton and Velocity is gone. NOTICE says what is left.

What looks different:
- After the first wrong packet, everything else from that connection is dropped. The security log has one offence per connection, not one for each packet that was still waiting.
- Three kinds of wrong numbers get another reason in the log. A length or size above 32 bits is BAD_FRAME or BAD_COMPRESSION, and so is a size without any data behind it (BAD_COMPRESSION). They were OVERSIZED_FRAME and COMPRESSION_BOMB. All of them ban, as before. A length above 32 bits could also be cut to a small one and be accepted; it is now refused, as in vanilla.
- The messages are worded differently, such as "Bad compressed packet: ..." and "Bad frame: ...". The reasons and fields that fail2ban reads are the same. An = in the details becomes a :, so that a client cannot fake an entry.
- A client that takes too long to log in leaves a line on the console even if the throttle and the log of refused connections are off.
- /aegis counts compressors per network thread.
- For other mods: a refused packet is a RejectedDataException, which is a DecoderException, but no longer a CorruptedFrameException.

Aegis 1.20.1-0.9.1
2026-12-29

Takes aegis-deflate 0.1.0-dev.8, in place of dev.6. Aegis's own code is unchanged, and so are the config and the packets on the wire.
- A packet can no longer be compressed into its own memory without anyone noticing: the library refuses input and output that overlap.
- On Windows, a folder set with -Daegis.deflate.dir is only used if other users of the PC cannot write to it, as on Linux and macOS before. If it is not used, /aegis and the start log say why.
- On Windows systems without the LOCALAPPDATA variable, as for some services, every start left one more copy of the library in the temporary folder. It now goes to the user's own folder.

Aegis 1.20.1-0.9.0
2026-12-28

Native compression now comes from aegis-deflate, a small library of our own (https://github.com/SolarBiscuit/aegis-deflate), instead of velocity-native. Over 500 changed lines, hence 0.9.0.
- libdeflate 1.27 on Linux (glibc and musl), Windows and macOS, on x86-64 and ARM64, from Java 17 on. Before, Windows had it only on x86-64 from Java 22, and Intel Macs not at all (architecture A9). Aegis itself was tested on Linux x86-64 only; the library alone is tested by its CI on all these systems.
- Krypton Reforged and Krypton Reno no longer stop the game from starting next to Aegis (A10). Both contain velocity-native, and Java refuses two copies of it. Checked on the Better MC 4 server with Krypton Reno 26.1.1 and Krypton Reforged 0.2.3; not yet with a real client. Aegis turns its overlapping parts off next to them, so remove the fork to get everything.
- One library instead of three ways to reach libdeflate (A11). The packets on the wire stay valid for every client.
- The start log and /aegis say which compression is used and, if it is Java's, why.
- Speed on Linux (Ryzen 5 5600X, Java 17 and 25) against 0.8.4: compressing is 4 to 5 % faster, decompressing and small packets are the same within the spread. The number of compressed bytes is the same. Not measured on Windows.

The OpenSSL cipher is gone, and with it pipeline.encryption (off by default).
- Measured in 0.8.4: 0.93 to 1.04 times the speed of vanilla's, clearly faster in 1 of 9 cases. Connections in online mode are encrypted as before, by vanilla's own cipher. If the setting was on, one line in the log says so.

Also:
- A client is only blamed for damaged data. Before, any error while decompressing counted as an offence, a server without memory included, and could ban the client for a minute. Test: onlyDamagedDataIsAnOffence.
- A mod that sends a packet it has already freed still gets an error. That check was part of velocity-native, so Aegis now has its own. Test: aReleasedPacketIsRefusedInsteadOfSendingGarbage.

Aegis 1.20.1-0.8.4
2026-12-27

Two gaps in the connection protection, both found while writing aegis-netty. No config changes.
- Compressed packets that wait for a slow client no longer hold more memory than the slow-reader guard counts (architecture A15). The buffer for a compressed packet starts large enough for the worst case and kept that size until it was sent: 20 kB of test data became 6.0 kB and held 20.0 kB. A client that counted as 64 MiB could hold about 220 MiB. The unused part is now given back when it is at least 1,024 bytes and at least half of the buffer. The bytes on the wire are the same. Test: aPacketThatWaitsKeepsLittleUnusedMemory (failed before the fix).
- Setting the PC's clock no longer changes bans, connection limits or the security log (architecture A16). They counted with the time of day: set back an hour, a ban lasted an hour longer, and the log said nothing about an address for that hour. They now use a clock that only runs forward. The time printed in log lines is still the time of day, so fail2ban sees no difference. Test: nothingIsCountedWithTheTimeOfDay (failed before the fix).

Cost: a compressed packet that gives memory back is copied once more into a smaller buffer. On a Ryzen 5 5600X with Java 17 and 25 that adds about 0.1 µs to a packet of 1.5 to 4 kB and 0.3 µs to one of 8 to 32 kB, which is 0.2 to 0.3 % of its way out. The larger packets then hold 3.3 kB instead of 19.8 kB on average. Packets that don't shrink to less than half are not copied. OutboundBench has two new cases for this.

For developers: CipherBench compares the OpenSSL cipher (pipeline.encryption, off by default) with vanilla's. On a Ryzen 5 5600X with Java 17, 21 and 25 the two are equally fast: OpenSSL is 0.93 to 1.04 times as fast. Nothing about the setting has changed.

Aegis 1.20.1-0.8.3
2026-12-24

Packet headers are no longer written into memory that belongs to a mod (architecture A14).
- Since 0.7.1, Aegis writes a packet's size and length headers into spare bytes in front of the packet, if nothing else can see that memory. The check missed one case: a buffer that a mod wrapped around its own array or ByteBuffer and then moved forward. Aegis overwrote up to 6 bytes in front of the packet, in the mod's array. The packet itself was sent correctly.
- Only a mod that sends such a buffer itself could be affected; packets from vanilla and Forge are written into buffers of their own. Found while writing aegis-netty, not in a game.
- Such buffers now get their headers in a small buffer in front, as before 0.7.1. Nothing changes for other packets. Test: wrappedArraysAreNeverWrittenTo (failed before the fix).

Aegis 1.20.1-0.8.2
2026-12-23

Slow-reader guard (architecture A12): a client that stops taking data can no longer fill the server's memory.
- Netty keeps everything a client has not taken yet, without a limit, and vanilla never looks at how much that is. Until the keep-alive gave up (60 to 75 s with the default settings), every chunk and entity packet for such a client piled up.
- A connection with more than 64 MiB waiting is now checked once a second. It is closed when not a single byte has left for 30 s, or when more than 256 MiB is waiting. A slow client that keeps reading stays connected below 256 MiB; above that it is closed too.
- Never a ban, because a slow line is not an attack. Always one line in the console with the reason. Works with the throttle off and behind a proxy. Not for singleplayer.
- New settings: security.slowReaderGuard (on), slowReaderSoftCapBytes, slowReaderHardCapBytes, slowReaderStallSeconds. The hard cap is raised by itself if limits.clientboundMaxPacketSize needs more room. New reason in the block log: SLOW_READER; the fail2ban filter leaves it out.
- For a connection that keeps up, the cost is one look at a counter per tick.

Aegis 1.20.1-0.8.1
2026-12-23

A client could still send NBT without any size limit (architecture A13).
- Vanilla has two ways to read NBT from a packet. The normal one has a quota, which 0.6.1 set to 8 MiB for clients. The other (readAnySizeNbt, readWithCodec) has none. That is harmless in vanilla, where a mod packet from a client ends at 32,767 bytes, but Aegis raises that limit to 16 MiB. One such packet of empty tags counts for 52 times its size by vanilla's own measure, if an installed mod reads it that way. NBT from a client now always gets limits.serverboundNbtQuota. What servers send to clients is unchanged, and so is a quota that a mod chose itself. A payload of vanilla's size can never reach the quota. Test: unlimitedNbtFromAClientHasAQuotaToo (1 MiB of them from a client was accepted before).
- New test for packet lengths as Velocity writes them (always three bytes, padded). Aegis has always accepted them; the test keeps it that way, because refusing them would ban everyone behind the proxy.

Aegis 1.20.1-0.8.0
2026-12-23

The connection throttle under a large flood (roadmap H5). Over 500 changed lines with the tests, hence 0.8.0. No config changes.
- One IPv6 /48 can no longer switch the throttle off for everyone. Addresses are limited per /64, but hosting companies hand out whole /48s, which are 65,536 of those: exactly as many as the throttle tracks. One rented server could fill the table, and every new address after that was let in without a limit. Now 64 /64s of a /48 get an entry of their own at the same time, and the rest of that /48 shares one. Test: oneSlash48CannotFillTheTable. A flood from very many different /48s or IPv4 addresses can still fill the table, as before; nobody is locked out by that.
- A flood from one /48 is also one line in the log instead of one per /64.
- Cleaning up the table is spread over the connections that come in, 1,024 entries at a time, instead of one connection doing all 65,536 while the players on its Netty thread wait. Slowest connection with a full table (Windows, Temurin 17): 0.77 ms before, 0.03 ms now. Test: sweepIsSpreadOverConnections.
- Refusing a connection builds no text any more unless a log line is actually written.
- A connection that logs in or closes is always taken off the entry it was counted on. Tests: pendingIsTakenOffTheEntryItWasCountedOn, ticketCountsOnlyOnce, entryRemovedByTheSweepIsNotUsedAgain (four threads).

Aegis 1.20.1-0.7.1
2026-12-23

Outgoing packets are no longer copied to put headers in front of them. The bytes on the wire are exactly the same as before, and with Java compression the same as vanilla's.
- Every packet is now encoded 6 bytes into its buffer, and the size and length headers are written into that gap. Before, a packet below the compression threshold (most of them) was copied once to put a zero byte in front, and its length went out as a second small buffer, which with encryption on also meant a second cipher call. Follows pipeline.zeroCopyPrepender. Buffers that may share memory with another one (duplicates, slices, composites, anything still referenced elsewhere) are never written to; they take the old path. Tests: HeadroomTest (byte-identical to vanilla at every header size, and shared memory stays untouched), gametest HeadroomGameTest.
- The buffer for a compressed packet is now sized with libdeflate's real worst case. The old estimate was too small for large packets that do not compress (from about 37 KB of random data), and libdeflate then had to compress the whole packet a second time. Test: incompressibleDataFitsTheFirstBuffer.

Measured (OutboundBench, Windows, Temurin 17, 0.7.0 -> 0.7.1, 8-128 byte packets):
- compression on, below the threshold: 400-419 -> 237-239 ns per packet; no compression: 333 -> 226-229 ns.
- the same with vanilla's AES: 1,957-1,976 -> 1,668-1,694 ns.
- 8-32 KB packets that are compressed: no difference (the time is all compression). Every packet leaves as one buffer instead of two.

Aegis 1.20.1-0.7.0
2026-12-23

Flush batching reworked. Over 500 changed lines with the tests, hence 0.7.0. No config changes.
- Flush batching (flush.consolidate) stopped working when it was needed most. The server thread marked a connection as held, sent its packets, and cleared the mark again, but those packets are tasks that the connection's Netty thread runs later. If that thread was still busy when the mark was cleared, every packet left in its queue was flushed to the socket by itself, as in vanilla. In the test that reproduces it, 100 packets sent during one hold caused 101 flushes; now it is 1. The start and end of a hold are now queued in line with the packets, and only the Netty thread decides whether to flush. Test: FlushHoldTest.packetsStillQueuedWhenTheHoldEndsGoOutInOneFlush.
- Players who were sent nothing are no longer flushed. Every hold used to end with a flush for every player in the level, 20 times a second, which woke each connection's Netty thread for nothing (the very wake-up this module says it removes). A hold now queues nothing until the first packet is sent. Test: holdWithNothingSentQueuesNothing.
- Holding connections no longer allocates: the lists built for every level tick are reused, and the flush handler is a field on the connection instead of a pipeline lookup by name.
- Unchanged: packet order, the early flush once 64 KiB are waiting, the flush before closing, and the per-tick safety net for a hold that was never released.
- Chunk entity lookup (server.chunkEntityLookup): the reference to the chunk being sent is always dropped when the method returns. It could only stay behind if another mod prevented one of the two injections from applying.

Aegis 1.20.1-0.6.1
2026-12-23

Two gaps an unauthenticated or hostile client could use. Both came out of a review of the network code in December 2026.
- Handshake timeout (security.handshakeTimeoutSeconds, default 30, 0 = off): a connection that has not started logging in after 30 s is closed. Vanilla's only limit before login is the 30 s read timeout, and that starts over with every byte, so a client sending one byte every 25 s could keep a socket open forever. Logins already have their own limit. It has its own switch, so it also works with the throttle off (behind a proxy). Loopback and security.trustedAddresses are exempt. Logged as PRE_LOGIN_TIMEOUT, which never bans, and the shipped fail2ban filter does not match it. Tests: HandshakeTimeoutTest.
- NBT from clients has its own quota (limits.serverboundNbtQuota, default 8 MiB). limits.nbtQuota (64 MiB) used to apply in both directions, so a logged-in client could make the server build far more NBT objects than vanilla's 2 MiB allows. Server to client is unchanged. The quota covers everything decoded on the Netty thread, including Forge's modded packets, which are decoded after vanilla's packet decoder has returned. Not covered: a mod that decodes its packet later on the server thread, and connections where pipeline.frameDecoder is off or replaced by another mod; those keep limits.nbtQuota. Tests: InboundScopeTest, gametest NbtQuotaGameTest.

Aegis 1.20.1-0.6.0
2026-12-07

Fixes from a full audit of the code (performance, byte-identical output, native memory on Java 17/21/25, races); see docs/networking-roadmap.md, "Audit review: performance, determinism, native lifecycles, concurrency". No new mixins and no new config keys. Over 500 changed lines with the tests, hence 0.6.0. Every fix that can be tested has a test that fails without it.
- Chunk entity lookup (server.chunkEntityLookup, on by default) sent the same entity packets as vanilla but not in vanilla's order. When a player loaded a chunk, it handed vanilla's loop a new hash map of that chunk's entities, which iterates in its own order, so their spawn, equipment and metadata packets went out in a different order than vanilla's. It now hands them over in the exact order the full tracker map iterates them (each entity's slot in fastutil's table, found with fastutil's own probe; O(k log k) for k entities in the chunk). If the map is not a plain fastutil Int2ObjectOpenHashMap or its table cannot be read, vanilla's full scan is used. Tests: VanillaOrderTest (500 randomised maps, including the null key, rehashes and removals), gametest ChunkEntityLookupGameTest.
- Native memory is now counted: every compressor and cipher context (libdeflate through JNI or FFM, OpenSSL, java.util.zip) counts when created and when freed, and /aegis shows "Native contexts: compressors N live (M created), ciphers ...". Live counts should return to their earlier value after players leave. Freeing twice frees and counts once. This is roadmap item H4, from Phase 0. Tests: nativeCompressorCountsBalanceOnEveryPath, nativeCipherCountsBalanceOnEveryPath.
- Security log under a flood from more than 16,384 addresses a minute: once its memory cap was reached, every refused connection from a new address scanned all remembered addresses on a Netty thread. A full map is now scanned at most once per rate-limit interval (a minute for the console, 10 s for the block log), by one thread; until then new addresses share the overflow line. Test: floodBeyondTheKeyCapScansAtMostOncePerInterval.
- Connection throttle: several Netty threads could sweep its table (up to 65,536 addresses) at the same moment. Exactly one thread sweeps per window now. Test: onlyOneThreadSweepsPerWindow.
- Refused connections (throttled, banned, offences before login) are now reset (RST) instead of closed gracefully, so a connection flood leaves no TIME_WAIT socket behind for each one. Pipeline and connection cleanup still run. Test: refusedConnectionsAreResetNotClosedGracefully.
- Malformed frames and bad compression headers no longer build a stack trace each time one is rejected. The exception types and messages are unchanged. Test: hostileFramesCostNoStackWalk.
- Off-heap leak: if the length prepender could not allocate a frame header (out of direct memory), the packet's buffer was never released. Test: prependerReleasesThePacketWhenTheHeaderCannotBeAllocated.
- Data races, no observed effect: the security settings are now published as one immutable snapshot (loggedIn on the server thread could in theory see a stale throttle and leave a player counted as pending); the compression threshold fields and the flush mixin's flag are volatile, and the decoder's threshold and validation flag are read as one pair.
- New determinism tests: with the Java backend, Aegis's compressed packets are byte-identical to vanilla's (javaCompressionMatchesVanillaBytes), and every compression backend decodes to the same packets (everyBackendDecodesToTheSamePackets). libdeflate's compressed bytes legitimately differ from zlib's and between libdeflate versions.
- PipelineBench: new lines for the throttle (65,536 addresses) and for the ordered chunk lookup at 10, 100 and 1,000 entities per chunk. Its frame decoder line failed on Minecraft's Netty 4.1.82 ("length wider than 21-bit"; every earlier benchmark ran on Netty 4.2.7, see 0.5.4): each run reused the same pooled reads, which Netty 4.1's decoder may compact in place. Each read is now a fresh buffer, like a socket read.

Measured (PipelineBench, Linux x86_64, Temurin 17 / 25):
- Chunk entity lookup against a 10,000-entity tracker map: full scan (what vanilla does) about 85-109 us; ordered lookup 1.1 / 0.9 us for 10 entities in the chunk, 3.2 / 3.1 us for 100, 24 / 20 us for 1,000.
- Throttle tryAccept + leftPending over 65,536 addresses: 58 / 57 ns.
- Unchanged lines within noise of earlier releases (Aegis vs vanilla, Java 17): frame decoder 123 vs 252 ns, length prepender 449 vs 838 ns, native compression 4.9 vs 23.0 us, native decompression 0.86 vs 1.71 us, Java compression equal speed with 84% less allocation.
- Seen, not changed in this release: writeUtf on Java 25 is 105 ns against vanilla's 63 (57 vs 63 on Java 17), and Aegis's Java AES path allocates 707 B per packet against vanilla's 235 at the same speed. Both are untouched code; to look at with a benchmark.
- Docs: docs/java.md compares Java 17, 21 and 25 (Windows FFM only from 22, ZGC and compact-header flags per version, native memory per backend, why no multi-release jar, Vector API or virtual threads) and warns that --sun-misc-unsafe-memory-access=deny stops Minecraft's Netty from starting. docs/security.md covers RST refusals, the log's flood behaviour and the throttle's limit of 65,536 addresses (beyond it new addresses are let through untracked; roadmap H5).

Reviewed: docs/concepts/aegis_netcode_qos_security_architecture_jdk_17_21_25.md, verdicts in docs/networking-roadmap.md ("Concept review"). Adapted into this release: the constant-time reject path, quiet exceptions, and RST on refusal (through SO_LINGER 0 rather than closeForcibly, which skips cleanup). Queued as roadmap items: H5 (IPv6 /48 aggregation in the throttle), E1 (compressor contexts shared per Netty thread, same bytes), R1† (vanilla-ordered spatial index for entity tracking, off by default), and a decompressed-bytes budget in Phase 3.
Not adopted: multi-release jar, lock-free IPv4 throttle table, 64:1 decompression ratio limit, adaptive compression level, QoS lanes/NOTSENT_LOWAT/DSCP, per-viewer relevance scheduling, zstd, section hash cache, NBT diffing, UDP side channel, Vector API, parallel CFB8 decryption, Linker.Option.critical (reasons in the roadmap).

Tested: 63 unit tests on Temurin 17, 21 and 25 (5 FFM tests skipped on Linux, plus the benchmark), Netty leak detector paranoid, no leak reports, native context counts back to their starting values; on 25 also with --illegal-native-access=deny (Java backends, all pass). With --sun-misc-unsafe-memory-access=deny, Minecraft's Netty 4.1.82 cannot initialise (PlatformDependent fails on Unsafe.objectFieldOffset), so most tests fail in Netty's setup, as the game would; docs/java.md now says so. Gametests pass (TrackingFilterGameTest, ChunkEntityLookupGameTest); with 0.5.5's lookup put back, ChunkEntityLookupGameTest fails with "order differs". The new tests for the prepender leak, quiet exceptions, log flood scan and RST refusal fail with their fix reverted; the sweep test is a race, so without the fix it fails only sometimes. Release jar builds (velocity-native nested). Not tested: a real client joining (no client run in this session), native encryption with a real client, Windows FFM (covered by its unit tests on Windows only).

Aegis 1.20.1-0.5.5
2026-11-14

Art and verification only: no code changes, nothing changes on the wire.
- Mod list icon (aegis_logo.png): rendered fresh from docs/logo/aegis-logo.svg, the rack + arrow shield that is also the CurseForge avatar, at 256x256 with a transparent background (0.5.3-0.5.4 showed the lighter dark-background variant).
- New banner (docs/logo/aegis-banner.png, 2560x640, source aegis-banner.svg) built around the rack + arrow shield, with the same title, tagline and colours as before; the background ghosts are now a rack and a shield outline. aegis-icon and aegis-listing-icon (PNG + SVG) use the rack + shield too.
- The node-shield art from 0.5.x's README is kept in docs/logo/legacy/ (aegis-node-banner.png, aegis-node-icon.*, aegis-node-listing-icon.*).

Verified for 0.5.4's fixes and this build (same code):
- 52 unit tests on Java 17 (6 FFM tests skipped) and Java 25 (1 skipped: the benchmark), Netty leak detector paranoid, no leaks; gametest (TrackingFilterGameTest) passes.
- RatPack 2.9 (Forge 47.4.23, Temurin 25, 426 server / 500 client mods, sandbox refreshed from the current client), real client in online mode (encryption on), libdeflate 1.26 (FFM) on both sides. Each run: join, 10 teleports up to 12,000 blocks out, 200 entities spawned, out of range and back, killed.
  - Client + server: pass, twice (20 TPS, mean tick 5.4 / 7.3 ms, no network errors).
  - Client only: pass (20 TPS, mean tick 7.1 ms).
  - Server only: fails at Forge's registry sync, exactly like a run with Aegis on neither side. RatPack's login registry payload is over vanilla's 1 MiB limit, which the client checks when reading, so RatPack clients need Aegis (or Packet Fixer). Not an Aegis regression.
  - Singleplayer: pass (in-memory connection, Aegis stays out of the way).
  - Probes over the LAN address: server-list ping answered; 200 KB of zero bytes skipped, connection left to the read timeout; a 200 MiB frame announced in STATUS closed after 8 ms (OVERSIZED_FRAME) and the next connection refused (BANNED).
  - The same frame from 127.0.0.1 was refused too, but not logged or banned (loopback is exempt): the next ping was answered. The 0.5.4 truncated-VarInt probe needs a vanilla offline login, which this Forge pack refuses before Set Compression, so it stays covered by its unit test and 0.5.4's dev-server probe.

Aegis 1.20.1-0.5.4
2026-11-13

Bug fixes only, from the review of an outside audit (docs/networking-roadmap.md, "Audit review") plus a pass over the security code. Nothing changes on the wire, and no new mixins. Every fix has a test that failed before it (or, for H1 and H2, tests of the newly extracted install step).
- Security log rate limiting was per full IP address, while the throttle and bans count IPv6 per /64. An address cycling through its /64 got one console line per refused connection, so the console could be flooded after all, and within a minute the log's memory could grow without bound (also with a large IPv4 botnet). Lines are now rate limited per IPv4 address or IPv6 /64 (the line still names the actual address, so the block log format and the fail2ban filter are unchanged), and the number of remembered addresses is hard-capped: beyond it, events share one counter. Tests: logIsRateLimitedPerSlash64, logMemoryIsBoundedDuringAFlood.
- security.trustedAddresses was ignored by the security log when security.connectionThrottle=false: with the block log on, offences from a trusted proxy or LAN address were written to logs/aegis-security.log, where fail2ban could block them. Trusted addresses are now exempt from logging and bans regardless of the throttle setting.
- security.trustedAddresses could trigger a DNS lookup: a malformed numeric entry such as 999.1.1.1 was passed to the resolver (about 100 ms on Windows) before being ignored, and shorthand such as 10.1 was silently read as 10.0.0.1. Entries are now parsed strictly without DNS; shorthand is ignored with a warning, so write full addresses. Test: malformedNumericAddressesAreRejectedWithoutDns.
- A compressed packet whose size field was cut off (a frame of just 0x80) or longer than 5 bytes closed the connection without counting as an offence, unlike every other malformed compression header. Both are now BAD_COMPRESSION offences (ban and log, as configured). Test: truncatedOrOverlongSizeFieldIsABadCompressionHeader.
- Native encryption (pipeline.encryption=true, Linux/macOS, off by default): if adding the cipher handlers failed (a connection closed during login, or a mod that renamed the pipeline's handlers), both native OpenSSL contexts leaked, and a failure on the second handler left the connection decrypting without encrypting. The install moved into CipherInstaller (like CompressionInstaller): nothing is installed on a closed connection, a half-finished install is undone, the ciphers are freed, and vanilla's encryption takes over. Tests: ciphersAreInstalledAndFreedOnClose, failedCipherInstallClosesBothAndLeavesNoHalfPipeline, closedConnectionGetsNoCipher.
- Windows, Java 22+: when two game instances extracted libdeflate at the same moment for the first time, the second one could not replace the DLL the first had just loaded, and used Java compression until restarted. It now uses the identical copy that is already there. Tests: LibraryPlacementTest.

- Login compression order (0.2.1 fix, server.loginCompressionOrder): the server thread queued the Set Compression write and the switch to compression as two separate event loop tasks. On the first login after a start, loading classes on the server thread between the two left a window of milliseconds in which a client's packet could be read without the decompressor (found by probing the dev server: the first login's packet was rejected by vanilla's decoder, later ones by Aegis's). Vanilla, which switches inside the write's completion listener, has no such window. Both now run in one event loop task, so nothing is read in between and later server packets are still compressed. Vanilla clients send nothing in that window, so players were not affected. Test: clientReplyRightAfterSetCompressionIsDecompressed.
- Build: the unit tests and the dev client/server ran on Netty 4.2.7 instead of Minecraft's 4.1.82. velocity-native 3.4.0 asks for Netty 4.2.7, and its dependency in build.gradle was transitive, so Gradle upgraded Minecraft's Netty for compiling, tests and dev runs (every earlier test result was on 4.2.7). The dependency is now non-transitive, like its jarJar and minecraftLibrary entries; in the game, Netty and Guava come from Minecraft anyway. The release jar is unchanged (it nests only velocity-native).

Not in this release (see docs/networking-roadmap.md): Phases 0-4, H4 (native context counters, part of Phase 0) and M1 (cipher decoder slice, needs a benchmark).

Tested: 52 unit tests on Java 17 (6 FFM tests skipped) and on Java 25 (libdeflate 1.26 through FFM), Netty leak detector paranoid, no leak reports; run on both Netty 4.2.7 (before the build fix) and 4.1.82 (after). Dev server on Java 25 (Compression: libdeflate 1.26 (FFM), all mixins applied), probed over the LAN address with a scripted offline login: a server-list ping is answered; a frame holding only 0x80 after login compression is logged as "BAD_COMPRESSION - Badly compressed packet - bad size field", closes the connection, and the next connection from that address is refused (BANNED). Before the login order fix, the first login after a start got vanilla's decoder for that frame (twice, on Netty 4.2.7 and 4.1.82), while a warm server took Aegis's path for every attempt over LAN and loopback with 0-200 ms delays. Not tested: a real client joining, and native OpenSSL encryption (Linux/macOS only; covered by the unit tests with stand-in ciphers).

Aegis 1.20.1-0.5.3
2026-11-06

- New logo (concept 47a): a black server rack behind the purple shield, which carries four router-style arrows (two in, two out) in white with a black outline. The Forge mod list shows the dark-background variant (aegis_logo.png, 256x256, transparent); docs/logo has the SVGs and PNGs of both variants, and the shield colours match 0.5.2.

Aegis 1.20.1-0.5.2
2026-11-05

- Logo refresh: both shields are 10% smaller inside the same frame, the colours are darker, and each shield has a border in a darker shade of its own colour (the back shield's border also runs along the cut around the front one). Mod list variant: grey #A1A1AA with border #5F5F68, purple #8B5CF6 with border #5B21B6. Light-background variant in docs/logo: #222328 / #0D0E10 and #6441D9 / #3E2494.

Aegis 1.20.1-0.5.1
2026-11-05

- Mod logo: two overlapping shields (concept 25 of the grey/purple set). The Forge mod list shows aegis_logo.png, the variant for dark backgrounds (light grey #E4E4E7 and purple #A78BFA, 256x256, transparent). docs/logo has the source SVGs and PNGs of both variants; the light-background one (#2B2C31 and #7B5CF0) is for mod pages.

Aegis 1.20.1-0.5.0
2026-11-05

Axial is now called Aegis. Nothing else changes in this release, so anything different in behaviour is a bug. The rename touches far more than 500 lines, hence 0.5.0.
- Mod id aegis (was axial), jar aegis-1.20.1-<version>.jar, package com.solarbiscuit.aegis, mixin config aegis.mixins.json, command /aegis, Netty handler aegis_flush, Windows native library cache %TEMP%/aegis-natives/.
- Config: config/aegis.properties. On the first start without it, the settings in config/axial.properties (or, if that is missing too, config/ratnetworking.properties) are copied over (same keys); the old file is left in place and no longer read.
- Server admins using the block log: the file is now logs/aegis-security.log and the example fail2ban files are docs/fail2ban/filter.d/aegis.conf and jail.d/aegis.conf. Point an existing jail's logpath at the new file.
- An old Axial or RatNetworking jar left next to Aegis makes Forge stop at loading with an error naming axial or ratnetworking. Delete the old jar.
- Protocol unchanged: Aegis registers no network channels, so clients with Axial 0.2-0.4 or RatNetworking 0.1 can still join an Aegis server and the other way round.
- Name check: the only other "aegis" mod id found (Modrinth) is a Fabric library for 1.16.5-1.17.1, so nothing on 1.20.1 (Forge or Fabric through Connector) shares the id.

Axial 1.20.1-0.4.0
2026-11-05

Java 22+ and native compression on Windows (Phase 3 of the roadmap). About 520 new lines (the backend and its tests), hence 0.4.0.
- Native compression on Windows x64 with Java 22+ (new): libdeflate 1.26 through Java's Foreign Function & Memory API. Windows had no native compression before (velocity-native ships none), so it used java.util.zip. It is used automatically when pipeline.natives=true (the default); Java 17-21 and other platforms are unchanged. The official libdeflate 1.26 Windows build (MIT, GitHub release asset, sha256 checked) is bundled as natives/axial/windows_x86_64/libdeflate.dll. It needs only Windows itself (KERNEL32 and the Universal C Runtime). On first use it is copied to %TEMP%/axial-natives/ under a name that includes its hash and reused on later starts; a copy whose bytes differ from the bundled one is replaced.
- The mod still compiles for Java 17 and contains no Java 22 class files. FFM is only touched by reflection while the library loads; the per-packet calls are method handles on plain longs (pointers passed as 64-bit integers), so nothing is allocated per call. This avoids the extra source set, toolchain and reobf work that Java 22 class files would need.
- Same rules as velocity-native's libdeflate: inflate must produce exactly the claimed size, preset dictionaries and corrupt streams are rejected, the native contexts are freed when the connection's handlers are removed. Use after close throws instead of touching freed memory.
- If the library cannot load (Java 24+ with --illegal-native-access=deny, Netty without Unsafe, a broken temp directory), Axial logs one line and uses Java. On Linux, velocity-native falls back to Java silently under deny; Axial now logs that natives are blocked by the flag.
- Fixed before release: the platform check touched the class that loads the library, so under --illegal-native-access=deny the load error escaped NativeSupport and broke compression setup instead of falling back (found by the new deny-mode test run).

Measured (PipelineBench, Windows, Temurin 25.0.1, same 20k-packet mix as before)
  compression encoder   Axial Java 26609 ns/op -> libdeflate (FFM) 5409 ns/op   4.92x faster (4.96x vs vanilla)
  compression decoder   Axial Java  1696 ns/op -> libdeflate (FFM)  924 ns/op   1.84x faster (2.09x vs vanilla)
  bytes on the wire at level 6: Java 6,064,031, libdeflate 6,040,375 (0.4% smaller, so the speed is not bought with a worse ratio)
  For comparison, velocity-native's libdeflate over JNI on Linux measured 4.4x / 1.9x. The gate (clearly faster than java.util.zip on both) is met.
  Other lines on Java 25 vs 17: frame decoder 4.2x vs vanilla (1.7x on 17), compression decoder (Java) 1.08x (1.14x). VarInts.write is about 1 ns slower than vanilla's writeVarInt through FriendlyByteBuf on both 17 and 25 (0.84x / 0.79x); it is only used for Axial's own length prefix, about 1 ns per packet. Left as is.

Java 25 audit (RatPack 2.9 server, 408 mods, Temurin 25.0.1, flight recording over the whole boot)
- jdk.DeprecatedInvocation: 231 calls to for-removal JDK methods, none from Axial or velocity-native (no Axial frame in any stack). The networking-related ones come from Minecraft's Netty 4.1.82 (PlatformDependent0 via sun.misc.Unsafe), which every mod shares and Axial cannot change.
- Native access: with Java 25's default (warn), Axial prints one 4-line "restricted method" warning when libdeflate loads, like JNA and other native mods. --enable-native-access=axial does NOT work for Forge mods: Java answers "Unknown module: axial", because the flag only covers modules in the JVM's boot layer and Forge loads mods into a layer of its own. --enable-native-access=ALL-UNNAMED (in RatPack's user_jvm_args.txt) does not cover mods either. --illegal-native-access=allow removes all of these warnings (0 left in the boot log) and libdeflate still loads. Details in docs/java.md.
- Linux x86_64 container, Temurin 25.0.5: velocity-native's libdeflate and OpenSSL load in warn mode (one JVM warning) and all 17 container tests pass; with --illegal-native-access=deny both fall back to Java and all 17 still pass.
- Boot time with 0.4.0: 83-84 s ("Dedicated server took"), 86 s with 0.3.0 on the same machine.

Tested
- 5 new unit tests (FfmLibdeflateTest: NativeSupport picks it; round trips with java.util.zip in both directions at levels 1-12 and sizes 1 B-1 MiB, with an output buffer that has to grow; wrong claimed sizes, corrupt and truncated streams, preset dictionary; close twice and use after close; the Axial handlers with the decompression-bomb checks). Netty leak detector paranoid.
- All tests on Java 17 (FFM tests skipped, compression = Java), on Java 25 (compression = libdeflate 1.26 (FFM)), and on Java 25 with --illegal-native-access=deny (falls back to Java, FFM tests skipped).
- RatPack 2.9 server on Java 25 with 0.4.0: boots with "Compression: libdeflate 1.26 (FFM)" with the default, allow and enable-native-access flags.
- Dev server and dev client both on Java 25 (gradlew runServer/runClient -PdevJava=25): the client joins, both sides compress with libdeflate through FFM, about a minute of chunk streaming without network errors.
- Not tested: the RatPack client (Prism) on Java 25 with 0.4.0, Windows on ARM (no library bundled, uses Java).

Build: gradlew test -PtestJava=25 runs the tests on Java 25, -PtestJvmArgs="..." adds JVM flags, gradlew runServer/runClient -PdevJava=25 runs the dev game on Java 25.

Axial 1.20.1-0.3.0
2026-11-05

Server security (Phase 2 of the roadmap). About 850 new lines, hence 0.3.0. Details and settings: docs/security.md.
- Connection throttle (new, security.connectionThrottle, default on): per address, at most 10 new connections per 3 s and 8 connections at once that have not reached the game yet (pings, logins in progress). Over a limit the connection is closed as soon as it opens. Loopback and security.trustedAddresses are never limited; IPv6 counts per /64. Vanilla 1.20.1 has no such limit.
- Offence bans (security.offenceBanSeconds, default 60): an address that sends a malformed frame length, a frame above the limit, a decompression bomb, an impossible compressed header or a preset-dictionary zlib stream is refused for 60 s. No real client sends any of these.
- Security log: refusals and offences are logged once a minute per address and reason, with a repeat count; a flood cannot fill the console. Optional block log (security.blockLog, default off): logs/axial-security.log in a fixed format, at most one line per address and reason every 10 s, written by a background thread. Example fail2ban filter and jail in docs/fail2ban/; a test checks the filter's regex against the real line format.
- Proxies: with Proxy-Compatible-Forge, BungeeForge or FabricProxy-Lite installed, the throttle and the block log turn themselves off, because every player would share the proxy's address. Other proxies or a NAT in front of the server: list the address in security.trustedAddresses. The first throttle warning says so.
- Status response cache: not needed. Forge 1.20.1 already caches the server-list status JSON (ServerStatusPacketListenerImpl writes a pre-built string), so a ping flood does not re-serialize the mod list.
- Tested: 9 new unit tests (rate and refill, pending cap, ban expiry, IPv6 /64, loopback/trusted exemption, sweep of idle addresses, CIDR parsing without DNS lookups, log line format, log rate limit). On a dev server through the LAN address: 20 loopback pings all answered; 12 rapid LAN pings: 10 answered, 2 refused (THROTTLE_RATE); 9 idle sockets: the 9th refused (THROTTLE_PENDING); a 3 MiB frame before login got the vanilla disconnect and a 60 s ban (BANNED for the next connection); after the ban the same probe was handled normally again. Offline login still works with the throttle on. Console and block log each showed one line per event as designed. Not tested with real fail2ban.

Axial 1.20.1-0.2.1
2026-11-05

Connection fixes (Phase 1 of the roadmap). Every fix has a test in ConnectionFixesTest; the compressor tests were checked to fail with the fix removed.
- Login compression order (new, server.loginCompressionOrder, default on): vanilla turns compression on only once the socket has taken the login compression packet, but sends the login success packet right away. With a busy socket, login success went out uncompressed and the client disconnected with "Badly compressed packet". Compression is now turned on right after the compression packet is written, before the next packet. Applies with or without Axial's compression handlers. Checked on a dev server: Set Compression arrives uncompressed and Login Success compressed, as in vanilla.
- Native compressor leak: setupCompression on a connection that had just closed (vanilla's listener also runs when the write failed) created a native compressor that was never freed (Linux / macOS arm64). Nothing is installed on a closed connection now, and a half-finished install frees its unused share. The install logic moved from the mixin to CompressionInstaller.
- Read timeout: the 120 s timeout now only applies once a connection logs in (LOGIN/PLAY), on both sides. Handshakes and server-list pings keep vanilla's 30 s, so the server list gives up on a dead server as fast as vanilla, and an unauthenticated connection cannot hold a server socket open for 120 s. A -Dforge.readTimeout flag set by the user still applies on the server. Axial no longer sets forge.readTimeout itself and no longer changes the client constant.
- Flush consolidation: a mod that writes to a connection without flushing is flushed at the next network tick again (it used to wait for the next flushed packet, since the per-tick flush is removed). Costs one volatile read per connection per tick.
- Chunk entity lookup: only used on the server thread; a call from another thread uses vanilla's full scan.
- Removed pipeline.nettyAllocatorMaxOrder: it did nothing (Netty 4.1.82 already defaults to 9). The line drops out of axial.properties on the next start; -Dio.netty.allocator.maxOrder still works.

Roadmap evaluation (Docs&Planning audit), not adopted, with reasons:
- TCP_QUICKACK: Linux resets it after the next ACK, so setting it once on a socket does almost nothing; holding flushes does not delay kernel ACKs, and Nagle is already off.
- Skipping SimpleChannel encoding on memory connections: client and server threads would share mutable message objects, and some mods rely on encode/decode making a copy.
- Apache Fory / Protobuf mod-channel codecs: mods would have to opt in, the dependency is large and Unsafe-heavy, and deserializing object graphs sent by clients is a remote-code-execution risk.
- DFU BaseMapCodec / LazyDFU: not networking; ModernFix already covers lazy DFU.
- Netty 4.2 PlatformDependent0 backport, io_uring transport: Minecraft's Netty 4.1.82 is shared by every mod and cannot be swapped; the 4.2 io_uring artifact needs Netty 4.2. io_uring stays a research item.
- Replacing velocity-native's JNI with FFM: JNI and Unsafe only warn on Java 24/25. FFM is planned instead for libdeflate on Windows, which has no native compression today.
- eBPF/XDP blocklist bridge from the JVM: the game process would need root/CAP_BPF. Planned instead: a block log that fail2ban/CrowdSec can read.

Axial 1.20.1-0.2.0
2026-11-05

RatNetworking is now called Axial. Nothing else changes in this release, so anything different in behaviour is a bug.
- Mod id axial (was ratnetworking), jar axial-1.20.1-<version>.jar, package com.solarbiscuit.axial, mixin config axial.mixins.json, command /axial, Netty handler axial_flush.
- Config: config/axial.properties. On the first start without it, the settings in config/ratnetworking.properties are copied over (same keys); the old file is left in place and no longer read.
- An old RatNetworking jar left next to Axial makes Forge stop at loading with an error naming ratnetworking (both would patch the same code). Delete the old jar.
- Protocol unchanged: Axial registers no network channels, so a client with RatNetworking 0.1.x can still join an Axial server and the other way round.

RatNetworking 1.20.1-0.1.2
2026-10-30

Fixes from a full code review (every confirmed issue has a test that failed before the fix).
- A compressed packet whose zlib stream asks for a preset dictionary hung a Netty IO thread at 100% CPU forever, and with it every connection on that thread. Velocity's Java inflate loop (used on Windows and macOS x86_64, where libdeflate is not available) makes no progress on such a stream. Any logged-in client could send one (anyone on an offline-mode server); a malicious server could do the same to a client. Such packets are now rejected before inflating. Vanilla, Velocity and libdeflate never send them. Test: presetDictionaryStreamIsRejectedInsteadOfSpinning (timed out at 5 s before the fix).
- Entity tracker pre-check: entities near a remote camera were never sent when the camera was farther than the view distance from the player (SecurityCraft security cameras, Ars Nouveau scrying, Steam 'n' Rails conductor possession; these mods make updatePlayer measure from player.getCamera()). The check now only skips an entity that is out of range of both the player and the camera; vanilla behaviour is unchanged. GameTest: cameraKeepsEntitiesTracked (failed before the fix).
- mods.toml comment about the Krypton conflict corrected (left over from 0.1.1).

Measured, no change: the zero-copy length prepender with vanilla AES encryption (online mode, RatNetworking's cipher off) is the same speed as vanilla's prepender and the copying mode (about 9.8-10.1 us per packet on the PipelineBench mix, identical allocation); the extra header message costs nothing measurable.

Reviewed, not changed (see COMPATIBILITY.md / for later consideration): the Netty allocator maxOrder setting is a no-op on 1.20.1 (Netty 4.1.82 already defaults to 9); chunk entity lookup assumes playerLoadedChunk runs on the server thread; mods that write to a connection without flushing wait for the next flushed packet now that the per-tick flush is gone; serverbound limits (16 MiB frames/payloads, 64 MiB NBT) are larger than vanilla; the 120 s client read timeout also applies to server-list pings; a native compressor can leak if a connection closes exactly while compression is installed (Linux only).

RatNetworking 1.20.1-0.1.1
2026-10-29

Compatibility fixes from testing with All the Mods 9, Better MC 4 and Valhelsia 6.
- Connectivity (in all three packs) crashed the game on start: both mods modify the keep-alive constant, and Mixin skipped RatNetworking's required injection. With Connectivity installed, RatNetworking now turns off its timeouts, outgoing packet size limit and non-blocking disconnect (Connectivity patches the same code); everything else stays on.
- Timeout, outgoing packet limit and disconnect injections no longer stop the game if another mod already claimed the same constant or call (require = 0; Mixin logs the skipped injection).
- Krypton Reno (mod id kreno) is now detected as a Krypton fork.
- Krypton forks with bundled velocity-native (Krypton Reforged, Krypton Reno) cannot run next to RatNetworking: Java refuses to start with two modules exporting com.velocitypowered.natives ("ResolutionException ... velocity._native"), an error that names neither mod. Both are redundant with RatNetworking; listed as incompatible. mods.toml now declares them as unsupported optional dependencies, so the log names the conflicting mod ("Unsupported installed optional dependencies: Mod ID 'kreno', Requested by 'ratnetworking'") right before the crash. The crash itself still happens: FML builds the module layer before it acts on dependency errors.

RatNetworking 1.20.1-0.1.0
2026-10-27

First release. A Forge 1.20.1 networking mod combining (and fixing) Krypton 0.2.3, VMP (1.20.1 branch) and Packet Fixer 3.3.2.
License GPL-3.0-or-later (bundles velocity-native 3.4.0 via Jar-in-Jar; Krypton is LGPL-3.0, VMP and Packet Fixer MIT). LICENSE, NOTICE and the upstream licenses (licenses/) are included in the jar.
Config: config/ratnetworking.properties (every module can be turned off). /ratnetworking (op) shows modules, natives and limits.
Optional on either side; vanilla-compatible on the wire.

Pipeline (Krypton)
- Zero-copy frame splitter; skips "nullping" zero runs; oversized frames rejected from the header alone.
- Zero-copy length prepender (header written as its own buffer).
- Compression handlers on velocity-native (libdeflate on Linux/macOS arm64, java.util.zip otherwise), level configurable (default 6).
- Native OpenSSL encryption is available but OFF by default (pipeline.encryption): measured on JDK 17 it is no faster than vanilla (0.94x on Linux; CFB8 is one AES operation per byte and the JDK's AES intrinsics match OpenSSL). Velocity's Java cipher is never used (same speed as vanilla, 3x the allocation).
- VarInt size lookup table. Krypton's writeVarInt/writeUtf overwrites were measured and NOT adopted (slower on JDK 17+).
- Netty allocator maxOrder 9 (4 MiB chunks) unless set by a JVM flag.

Flush consolidation (Krypton + VMP), server only
- A Netty handler holds flushes while a level ticks chunks + entity trackers, and while a player's chunks are sent; one flush per connection afterwards (still flushes every 64 KiB). Removes the per-tick flush. Works with Forgified Fabric API (no rewrite of Connection's send methods). Leaked holds are released every tick.

Server (VMP + Krypton)
- Non-blocking disconnect for remote server connections (client/singleplayer keep waiting).
- Entity tracker pre-check: skips updatePlayer calls that can only be a no-op (exactly vanilla's result). Applied after Radium's overwritten ChunkMap.move.
- Chunk entity lookup: sending a chunk only looks at that chunk's entities; vanilla's loop still builds the packets.

Limits and timeouts (Packet Fixer, fixed)
- Clientbound limit 128 MiB (frames, decompressed size, payloads, chunk data, login queries); serverbound 16 MiB only in PLAY, vanilla limits before login. NBT quota 64 MiB.
- Read timeout 120 s (server + client), login timeout 120 s, keep-alive answer timeout 60 s with the 15 s send interval kept.

Bugs fixed in the original mods
- Packet Fixer: "unlimited" limits let unauthenticated clients make the server buffer huge frames. Measured on the RatPack server: a STATUS connection announcing a 200 MiB frame stays open (15 s+) with Packet Fixer; RatNetworking closes it in ~3 ms.
- Packet Fixer: claimed decompressed size allocated up front with no cap (decompression bomb); now capped by direction plus a deflate-ratio check, and decompression must produce exactly the claimed size.
- Packet Fixer: frame decoder allocated a byte[] as large as all buffered data on every decode call.
- Packet Fixer: server read timeout never applied (System.getProperty instead of setProperty).
- Packet Fixer: keep-alive constant raised as both interval and timeout, so tab-list ping updated only every 2 minutes.
- Packet Fixer: login query mixin targeted the dev lambda name only, so it never applied in production (silently, defaultRequire 0). Here both names are targeted.
- Packet Fixer: config file streams were never closed.
- Krypton: shared compressor closed by whichever handler was removed first (use-after-free); now reference counted.
- Krypton: setCompressionThreshold cast any "compress"/"decompress" handler to its own class; foreign handlers now fall back to vanilla.
- Krypton: client accepted any claimed decompressed size; LegacyQueryHandler fix leaked the dropped buffer; chunk "avoid work" could send no entities if only one of its two injections applied.
- Velocity Java fallback: inflate grew the output buffer without bound (decompression bomb on Windows servers).
- VMP: per-tick flush removal + Krypton's flush redirect conflicted; replaced by one handler.
- Forge/vanilla memory leaks: login query and custom payload data now copied to GC-managed heap buffers (Forge never released login query buffers); vanilla Deflater/Inflater native memory freed immediately when replaced.

Not adopted
- VMP separate login/play event loops: re-registering a live channel while the server thread still queues writes to the old loop can run two threads through one pipeline (cipher stream corruption at join).
- VMP chunk sending / async chunk loading / general optimizations: overlap C2ME, Radium, ServerCore in RatPack.
- Krypton leak-detector mixin: Forge already respects -Dio.netty.leakDetection.level.

Measured (PipelineBench, 20k packets of a mixed small/chunk-sized workload, vs vanilla handlers)
                          Windows, JDK 17 (Java fallbacks)        Linux x86_64 container, JDK 17 (natives)
  frame decoder           2.5-3.5x faster, 94% less allocation     4.1x faster, 94% less allocation
  length prepender        1.8-2x faster                            same speed
  compression encoder     same speed, 83% less allocation          4.4x faster (libdeflate), 85% less allocation
  compression decoder     1.09x faster, 95% less allocation        1.9x faster (libdeflate), 96% less allocation
  VarInt size             ~10x faster                              ~10x faster

Tested
- 17 unit tests (frames, nullping, oversized frames, compression bombs, cipher vs vanilla AES/CFB8, flush holding), Netty leak detector paranoid, no leaks. Also run in a Linux x86_64 container (Ubuntu, glibc, OpenSSL 3) where libdeflate and OpenSSL load: round trips and all decompression-bomb checks pass on the native path too.
- Fixed during testing: NativeSupport read the config before it was loaded outside the game (always picked Java in tests; in-game the mixin plugin loads it first).
- Dev dedicated server + dev client: join, play ~1 min, disconnect; all injections verified in exported classes.
- RatPack 2.9 dedicated server (405 mods, Java 25) with RatNetworking instead of Packet Fixer: boots, no mixin conflicts; status/legacy ping, nullping flood, oversized frame probes pass. With both installed RatNetworking disables its overlapping modules and the server boots.

RatPack: remove Packet Fixer from server and clients and add RatNetworking to both.
