# Commit log

Commit messages per built version, newest first. Since 2026-12-23 releases are committed locally as they are finished and
pushed when they are tested.

## 0.11.0 (2026-12-30)

```
0.11.0: /aegis stats

- Counts packets, bytes before and after compression, and compression time
  per kind of packet, mod channel and block entity; also the data that waits
  to be sent and what each client sends per second.
- Each Netty thread writes counters of its own, so counting takes 2 to 5 ns
  per packet. On by default, diagnostics.stats=false turns it off.
- The bytes sent are the same as in 0.10.0.
```

## 0.10.0 (2026-12-29)

```
0.10.0: the network pipeline comes from aegis-netty

- Framing, compression, flush batching and the protection of connections are
  aegis-netty's (0.1.0-dev.8), nested in the jar next to aegis-deflate. The
  bytes sent are the same as in 0.9.1 (new test class WireCheck).
- One compressor per Netty thread instead of one per player.
- Refused connections are closed on the listening channel, before they get a
  pipeline and a thread.
- Most of the code derived from Krypton and Velocity is gone; see NOTICE.
```

## 0.9.1 (2026-12-29)

```
0.9.1: aegis-deflate 0.1.0-dev.8

Refuses overlapping input and output, and only loads its library on Windows
from a folder that other users cannot write to. Aegis's own code is unchanged.
```

## 0.9.0 (2026-12-28)

```
0.9.0: native compression from aegis-deflate on every system

Replaces velocity-native and the bundled Windows libdeflate. Krypton forks no
longer stop the game from starting next to Aegis. Drops the OpenSSL cipher.
```

## 0.8.4 (2026-12-27)

```
0.8.4: waiting packets give unused memory back; limits ignore clock changes

Benchmark for the OpenSSL cipher against vanilla's (CipherBench)
```

## 0.8.3 (2026-12-24)

```
0.8.3: never write packet headers into a mod's own array
```

## 0.8.2 (2026-12-23)

```
0.8.2: close connections that stop taking data
```

## 0.8.1 (2026-12-23)

```
0.8.1: a quota for unlimited NBT that clients send
```

## 0.8.0 (2026-12-23)

```
0.8.0: one IPv6 /48 cannot fill the connection throttle

README: describe 0.6.1 to 0.8.0 and the planned libraries
```

## 0.7.1 (2026-12-23)

```
0.7.1: write packet headers in place instead of copying
```

## 0.7.0 (2026-12-23)

```
Drop the chunk reference when playerLoadedChunk returns

0.7.0: flush holds that work while packets are still queued
```

## 0.6.1 (2026-12-23)

```
Separate NBT quota for what clients send

0.6.1: close connections that never start logging in
```

## 2026-12-23

```
Stop tracking three written docs

- docs/security.md, docs/java.md, docs/networking-roadmap.md: local only
- README: links to them removed
```

## 2026-12-22

```
Add CHANGELOG and commit log; stop tracking local concept notes and logo drafts

README wording fix.
```

## History (from git log when this file was started)

- 2026-12-16 `b816dc8` 0.6.0: Major fixes from a code audit.
- 2026-11-15 `9d329d9` 0.5.5: Security additions (fail2ban block logs, packet checks for oversized frames, preset-dictionary streams, decompression DoS payloads, etc.)FInally updated mod icon various other bug fixes (libdeflate on Win11 JDK25
- 2026-11-07 `a64f80a` README.md update
- 2026-11-07 `7858737` README in the Atmosphera style: banner, features, performance, licence; new node-shield logo art
- 2026-10-31 `a69d656` Fixed a bug that could hang network thread ( A zlib stream with the FDICT flag makes Inflater.inflate return 0 forever without consuming input, so the loop spins at 100% forever.)
- 2026-10-29 `e6d1e6c` First public commit :D
