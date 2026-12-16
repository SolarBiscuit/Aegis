# Aegis on newer Java versions

Aegis runs on Java 17 and later. Newer Java versions add one thing: native compression on Windows.

| Platform | Java 17-21 | Java 22+ |
|---|---|---|
| Linux x86_64 / aarch64, macOS arm64 | libdeflate (velocity-native, JNI) | same |
| Windows x64 | java.util.zip | libdeflate 1.26 (bundled, through Java's FFM API) |
| Anything else | java.util.zip | java.util.zip |

On Windows with Java 22+, compression is about 4.9x faster and decompression about 1.8x faster than Java's zlib, with
slightly smaller output (PipelineBench, Temurin 25). The startup log shows which one is used:
`Compression: libdeflate 1.26 (FFM)` or `Compression: Java`. `pipeline.natives=false` in `config/aegis.properties`
turns all native code off.

The Windows library is copied to `%TEMP%\aegis-natives\` on first use and reused after that.

## Native access warnings (Java 24+)

Java 24 and later print a warning the first time a mod loads native code:

```
WARNING: A restricted method in java.lang.foreign.SymbolLookup has been called
WARNING: java.lang.foreign.SymbolLookup::libraryLookup has been called by ... in module aegis (...)
WARNING: Use --enable-native-access=aegis to avoid a warning for callers in this module
WARNING: Restricted methods will be blocked in a future release unless native access is enabled
```

The warning is harmless. The flag it suggests does not work for Forge mods: Java answers
`Unknown module: aegis specified to --enable-native-access`, because Forge loads mods into a module layer of its own and
the flag only reaches modules Java itself started with. `--enable-native-access=ALL-UNNAMED` does not cover mods either.

To silence these warnings for every mod, add this to `user_jvm_args.txt`:

```
--illegal-native-access=allow
```

`--illegal-native-access=deny` blocks native code. Aegis then uses its Java implementations and logs one line saying so.
Other mods that need native code may not cope as well.

Java 24+ also warns about `sun.misc.Unsafe`. Minecraft's Netty and several mods use it, but Aegis does not.
`--sun-misc-unsafe-memory-access=allow` silences those warnings. Do not set it to `deny`: Minecraft 1.20.1's Netty
(4.1.82) then cannot start at all (`PlatformDependent` fails to initialise because `Unsafe.objectFieldOffset` throws),
so neither the game nor Aegis runs. Aegis's own test run under that flag fails in Netty's setup in the same way. This is
not something Aegis can work around.

## Java 17, 21 and 25 compared

Aegis is compiled for Java 17 and is the same jar on every version. The table shows what changes per version and what
was checked for 0.6.0. The unit tests ran on Temurin 17, 21 and 25 with Netty's leak detector at paranoid, and the
native context counters returned to their starting values after every test.

| | Java 17 | Java 21 | Java 25 |
|---|---|---|---|
| Linux / macOS compression and encryption | libdeflate + OpenSSL (JNI) | same | same |
| Windows compression | java.util.zip | java.util.zip (FFM is still a preview API on 21, so Aegis does not use it) | libdeflate 1.26 (FFM, final since 22) |
| `--illegal-native-access=deny` | (flag does not exist) | (flag does not exist) | Java backends; tests pass |
| `--sun-misc-unsafe-memory-access=deny` | (flag does not exist) | (flag does not exist) | Netty 4.1.82 does not start (see above) |
| Generational ZGC | not available (`-XX:+ZGenerational` is an unknown option and stops the JVM) | opt-in: `-XX:+UseZGC -XX:+ZGenerational` | `-XX:+UseZGC` is generational; `-XX:+ZGenerational` is obsolete (warning) |
| Compact object headers | not available | not available | opt-in, `-XX:+UseCompactObjectHeaders`; works with Aegis (no code depends on object layout) |

Native memory, per backend. Every one is freed by `close()`, which Aegis calls when the connection closes, when an
install fails halfway, or when a backend falls back. `/aegis` shows the live counts (`Native contexts: compressors N
live ...`); they should drop back after players leave.
- libdeflate through JNI (velocity-native): one compressor and one decompressor context per connection, `malloc`ed by
  the library.
- libdeflate through FFM (Windows, Java 22+): the same two contexts, created through method handles. The library itself
  stays loaded in the global arena for the life of the game, since a loaded DLL cannot be unloaded safely.
- OpenSSL (JNI, `pipeline.encryption=true`): one `EVP_CIPHER_CTX` per direction per connection.
- java.util.zip: a `Deflater` and an `Inflater` per connection, backed by native zlib; `close()` calls `end()` instead of
  waiting for the GC's cleaner.

What the bytes look like on each version. With the Java backend, Aegis's compressed packets are byte-identical to
vanilla's (test `javaCompressionMatchesVanillaBytes`). libdeflate produces different, usually smaller, compressed bytes
than zlib, so a server on JNI libdeflate, one on FFM libdeflate 1.26 and one on Java zlib send different compressed
bytes for the same packet. They all decode to exactly the same packet (test `everyBackendDecodesToTheSamePackets`), and
the uncompressed packets and their order are vanilla's on every version.

Newer Java features Aegis deliberately does not use:
- **Multi-release jar** (separate classes for 21 or 25): ForgeGradle's reobfuscation does not remap classes under
  `META-INF/versions`, so any of them touching Minecraft would break. FFM is already reached from Java 17 bytecode
  through method handles, and nothing in 21 or 25 needs more.
- **Vector API (SIMD)**: still incubating on 25 and only usable with `--add-modules jdk.incubator.vector` on the
  command line, which a mod cannot add. The hot copies already use HotSpot's vectorised `arraycopy`/`copyMemory`, and
  libdeflate uses SIMD internally.
- **Virtual threads**: every Aegis task either runs on Netty's event loop or is a short non-blocking step on the server
  thread. A virtual-thread log writer would only add a JDK 21+ code path with nothing to gain.
