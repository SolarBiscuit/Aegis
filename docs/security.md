# Aegis server security

Everything here is server side and applies only to real network connections, never to singleplayer's in-memory
connection. Settings are in `config/aegis.properties` under `security.*`; a restart applies them.

## Connection throttle (on by default)

Vanilla 1.20.1 does not limit connections that have not logged in yet. One address can open sockets as fast as it
likes (server-list pings, half-finished logins) and keep all of them busy. Aegis limits each address:

| Setting | Default | What it does |
|---|---|---|
| `security.connectionsPerWindow` / `security.throttleWindowSeconds` | 10 per 3 s | New connections per address: a burst of 10, then one more every 0.3 s. |
| `security.maxPendingPerAddress` | 8 | Connections per address that have not reached the game yet (pings, logins in progress). |
| `security.handshakeTimeoutSeconds` | 30 | A connection that has not started logging in after this long is closed. 0 = off. Works with the throttle off too. |
| `security.offenceBanSeconds` | 60 | An address that sends something no real client sends is refused for this long. 0 = never ban. |
| `security.trustedAddresses` | empty | Addresses or CIDR blocks that are never limited, e.g. `203.0.113.7, 10.0.0.0/8, 2001:db8::/32`. |

- Over a limit, the connection is closed as soon as it opens, with a TCP reset rather than a normal close, so a flood
  of refused connections leaves no TIME_WAIT entries on the server. Nothing of it is decoded.
- The handshake timeout exists because vanilla's 30 s read timeout starts over with every byte: a client sending one byte
  every 25 s could otherwise hold a socket forever without logging in (Slowloris). It never bans, because a player on a
  very bad line can hit it. Logins have their own limit, `timeouts.loginTimeoutSeconds`.
- Loopback (`127.0.0.1`, `::1`) is never limited, so a proxy or a status bot on the same machine is never affected.
- IPv6 addresses count per /64, the block one host or household usually gets.
- Offences that ban: a malformed frame length, a frame above the limit (before login: vanilla's 2 MiB), a compressed
  packet with an impossible header or a size it cannot have (decompression bomb), and a zlib stream that asks for a
  preset dictionary.
- Each refusal is logged once a minute per address and reason, with a count. For logging, as for the limits, an
  IPv6 address counts as its /64, so cycling through addresses does not produce more lines. A flood cannot fill the
  console.
- The log remembers at most 16,384 address + reason pairs. A flood from more addresses than that within a minute is
  still counted, under one shared line, and costs the same small amount per connection however large it gets (before
  0.6.0 each new address scanned every remembered one).
- The throttle tracks at most 65,536 addresses (IPv4, or IPv6 /64) at once, so its memory stays bounded. Beyond that,
  new addresses are let in without a limit until older entries expire (a few seconds after their last connection, or
  when their ban ends). Nobody is locked out by this; it only means a flood that large is no longer throttled per
  address. Grouping IPv6 /64s by their /48 when one /48 holds many entries is on the roadmap (H5).
- Trusted addresses are never banned or logged, even with `security.connectionThrottle=false`.
- `security.trustedAddresses` takes full IP addresses only (`10.0.0.1`, not the shorthand `10.1`) and never looks
  anything up in DNS. Invalid entries are skipped with a warning at startup.

### Proxies, load balancers and NAT

If all players reach the server from one address (a BungeeCord or Velocity proxy on another machine, a load balancer,
a NAT in front of the server), they share that address's limits. Add the address to `security.trustedAddresses`, or set
`security.connectionThrottle=false`, and protect the proxy itself. When a proxy-forwarding mod is installed
(Proxy-Compatible-Forge, BungeeForge, FabricProxy-Lite through Connector), Aegis turns the throttle and the block log off
by itself. `/aegis` shows whether it did.

## Limits on what a client can send

- Before login, a frame can be at most 2 MiB and unpack to at most 8 MiB, as in vanilla. After login the limit is
  `limits.serverboundMaxPacketSize` (16 MiB).
- NBT read from a client's packets counts against `limits.serverboundNbtQuota` (8 MiB; vanilla 2 MiB), while NBT from a
  server gets `limits.nbtQuota` (64 MiB). A small packet of nested NBT turns into many objects in memory, so this limit
  matters more than the packet size. It covers vanilla and modded packets decoded on the network thread.
  It cannot cover a mod that decodes its packet later on the server thread, and it needs `pipeline.frameDecoder`.

## Block log for fail2ban / CrowdSec (off by default)

With `security.blockLog=true`, Aegis also writes refusals and offences to `logs/aegis-security.log`. It writes at most one
line per address and reason every 10 seconds, from a background thread. The format is fixed:

```
2026-11-05T14:01:00-0500 reason=OVERSIZED_FRAME ip=203.0.113.7 count=1 detail="3145728 bytes, limit 2097151"
```

The reasons are `THROTTLE_RATE`, `THROTTLE_PENDING`, `PRE_LOGIN_TIMEOUT`, `BANNED`, `BAD_FRAME`, `OVERSIZED_FRAME`,
`BAD_COMPRESSION`, `COMPRESSION_BOMB` and `PRESET_DICTIONARY`. `count` is how many events the line stands for.

Example fail2ban setup: [`fail2ban/filter.d/aegis.conf`](fail2ban/filter.d/aegis.conf) and
[`fail2ban/jail.d/aegis.conf`](fail2ban/jail.d/aegis.conf). The filter matches protocol offences and `BANNED`. It leaves out
the throttle reasons and `PRE_LOGIN_TIMEOUT`, because many players behind one NAT can hit them now and then. With it, an
address that keeps attacking after Aegis's own 60 s ban is blocked in the firewall, before it reaches Java. Run `fail2ban-regex` with your
log and the filter before enabling the jail.

Keep the block log off behind a proxy: every line would name the proxy.

## Linux host tuning (outside Aegis; not measured with it)

These are host settings, not part of the mod. Test them on your own server.

- **TCP BBR congestion control** can help players on long, lossy links (other continents), where the default congestion
  control slows down on single lost packets:
  `sysctl -w net.core.default_qdisc=fq` and `sysctl -w net.ipv4.tcp_congestion_control=bbr` (make them permanent in
  `/etc/sysctl.d/`). Needs kernel 4.9 or newer.
- **Kernel-level packet filtering** (XDP/eBPF filters for Minecraft, such as Minecraft-XDP-eBPF) drops floods before
  the kernel's TCP stack. It runs as its own root service next to the server; Aegis does not talk to it. The block log
  plus fail2ban is the simpler way to get Aegis's verdicts into the firewall.
