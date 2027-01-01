# ClashTier

**One Android VPN carrying both Clash (mihomo) and a ZeroTier network with a custom PLANET.**

ClashTier merges the capabilities of a custom-PLANET ZeroTier Android client and the mihomo (Clash) proxy kernel into a single Android app: **one `VpnService`, one TUN**, giving the phone simultaneous access to both the Clash network and a ZeroTier network, with configurable priority when their address ranges overlap. When no ZeroTier network is enabled, ClashTier automatically runs in **Clash-only mode** (no libzt node, SOCKS5 bridge, or ZT outbound is started).

> Android allows only one active `VpnService` at a time, so running two VPN apps side by side is impossible. Instead, both networks are placed behind a single VPN data plane, and ClashTier controls which one wins for overlapping routes.

---

## How it works

```
                     ┌──────────── one VpnService / one TUN ────────────┐
                     │                                                  │
  Other apps ───────▶│ TUN ─▶ mihomo (libclash.so)                       │
                     │         │ rules (injected ZT rules first)         │
                     │         ├─ IP-CIDR,<zt-cidr>,ZT ─▶ 127.0.0.1:P ──┼─┐
                     │         └─ other rules / subscription nodes ─▶ ──┘ │
                     └───────────────────────────────────────────────────┘ │
                                                                          │
                     SOCKS5 bridge (host socket ◀──▶ libzt socket) ◀──────┘
                     libzt user-space ZeroTier (lwIP)
                       └─ UDP 9993 ─▶ custom PLANET / Moon / peers (physical network)
```

Key design points:

1. **Single `VpnService`**: the TUN belongs to mihomo. ZeroTier uses **libzt** (ZeroTier's user-space SDK: core + lwIP + socket API) instead of the official Android TUN-based SDK, so it needs no `VpnService` of its own.
2. **Localhost SOCKS5 bridge**: the listener side uses a host kernel socket, the dial side uses libzt's `zts_bsd_*` / `zts_connect`. mihomo gets an injected `socks5` outbound pointing at the bridge.
3. **Custom PLANET** via `zts_init_set_roots(planetBytes)` before `zts_node_start()`; Moons via `zts_moon_orbit(worldId, seed)`.
4. **App self-exclusion** via `VpnService.Builder.addDisallowedApplication(packageName)`, so mihomo's upstream connections, libzt's UDP to the PLANET, and the bridge's loopback listener all use the physical network — no routing loop.

## Route priority

- **Automatic conflict detection** between ZeroTier assigned/managed route CIDRs and all `IP-CIDR` / `IP-CIDR6` rules in the Clash profile.
- **Default winner**: prefer ZeroTier, or prefer Clash.
- **Manual policies** (ordered): `CIDR / domain suffix / exact domain` × `via ZeroTier / via Clash` (optionally picking a specific Clash policy).
- **Subnet-exact splitting**: if a conflict occurs, the ZT auto CIDR is split into disjoint CIDRs excluding the part won by Clash; the excluded range is handed back untouched to the user's own Clash rules.

Algorithm details and test vectors live in `tools/reference_check.py`.

## Features

- **Per-app proxy**: whitelist mode — only selected apps go through ClashTier (`addAllowedApplication`); none selected = all apps.
- **Multiple Clash profiles** with switching, creation, deletion, subscription fetch, and scheduled auto-update (custom interval in minutes, 0 = off).
- **Full YAML editor** with a dedicated scrollbar.
- **Clash IPv6 and ZeroTier IPv6** independent toggles.
- **Logging & settings transfer**: 4 levels (Info / Warning / Debug / Off), log export (merges `app.log` + `mihomo.log` into Downloads) and clear; settings export/import as JSON (profile metadata without YAML, ZT networks, PLANET/Moon, log level, route priority, per-app proxy list) under the same `Downloads/ClashTier/` folder.
- **WebDAV encrypted cloud sync**: settings can be encrypted client-side (PBKDF2-HMAC-SHA256 + AES-256-GCM) and uploaded to / restored from a WebDAV file. Optional automatic sync (toggle + interval 1–1440 min) keeps multiple clients in sync via chunked three-way merge; manual upload/restore are also available. WebDAV URL, credentials and sync password are stored locally only and never included in exports.
- **Bundled GEO data** (`geoip.metadb`, `geosite.dat`) with version-based upgrade override and periodic background auto-update.
- **Experimental ZeroTier backend**: route ZT through mihomo's built-in `zerotier` outbound instead of libzt (toggle in the ZeroTier settings; reconnect required). This backend is built into the main release and is no longer shipped as a separate experimental APK. Both ZT backends set `udp: true` on their outbound (fixed in 1.0.6).

## Build

Requirements: Android Studio / JDK 17, Android SDK (API 34), Android NDK r26+, Go 1.23+, CMake 3.22+, network access to GitHub and the Go module proxy.

Third-party sources are fetched by the build scripts into `clashtier/third_party/` (gitignored):

```bash
git clone --depth 1 -b Alpha https://github.com/MetaCubeX/mihomo.git clashtier/third_party/mihomo
git clone --recursive https://github.com/zerotier/libzt.git clashtier/third_party/libzt
```

Then:

```bash
# 1) libzt.so (user-space ZeroTier + C API)
./clashtier/scripts/build-libzt.sh
# 2) libclash.so (mihomo kernel)
(cd clashtier/core && ./build.sh)
# 3) APK (libztbridge.so built by Gradle externalNativeBuild)
cd clashtier && ./gradlew :app:testArm64DebugUnitTest :app:assembleArm64Release
```

The default build targets `arm64-v8a`; Gradle flavors for `armeabi-v7a` and `x86` are retained in the sources if needed. Release builds use R8 and are signed with the Android debug certificate — suitable for personal use / debugging only, not for app-store distribution.

## Usage

1. Install the APK from Releases on an `arm64-v8a` Android 8.0+ device.
2. In the app, add a Clash profile (subscription URL or YAML) and a ZeroTier network; configure a custom PLANET / Moon if your network requires one.
3. Tap **Connect** and grant the VPN permission. The home screen shows connection status, node ID, injected conflict/rule panel, and entry points for per-app proxy, Clash profiles, ZeroTier networks, log options, and route priority.

See `install-arm64-v8a.sh` for a helper that installs the APK over adb (`./install-arm64-v8a.sh -h`).

## Known limitations

- **TUN stack**: `gvisor` only. Android apps lack `CAP_NET_RAW`, so the `system`/`mixed` stack can create a TUN but will not forward traffic.
- **SOCKS5 bridge**: implements `CONNECT` (TCP) and `UDP ASSOCIATE` (UDP, including UDP DNS); **`BIND`, ICMP (ping), broadcast/multicast and ARP/mDNS are not supported**. UDP is best-effort with no retransmission.
- **DNS**: ZT DNS / domain suffixes are read automatically from `networks.d/<id>.conf` when left blank, or can be overridden manually.
- **PLANET switch**: switching from a custom PLANET back to the official one requires restarting the app process.
- **Performance**: traffic crosses App → TUN → mihomo → loopback SOCKS → host socket → libzt lwIP → ZeroTier UDP, so throughput is lower than native.
- **Stability**: libzt and mihomo share one process; a native crash takes down both.

## License

The ClashTier source code is released under **GPL-3.0** (see [LICENSE](LICENSE)). Bundled/upstream components retain their own licenses: mihomo is GPL-3.0; ZeroTierOne / libzt is BSL 1.1 (each source file carries its Change Date, after which it converts to Apache-2.0). Please verify BSL/GPL compatibility and commercial-use terms before redistributing a combined binary. This project is provided as a personal learning / self-use scaffold, without warranty.
