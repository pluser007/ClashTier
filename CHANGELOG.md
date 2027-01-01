# Changelog

All notable changes to ClashTier are documented in this file.

## 1.0.6

- **Fixed UDP on the experimental ZeroTier backend**: `ProfileComposer.compose` now sets `ztSocksUdp = true` for both ZT backends (previously only the libzt/socks5 branch did), so the mihomo built-in `zerotier` outbound is generated with `udp: true`. Without this, mihomo skipped the outbound for UDP traffic (falling through to `MATCH,DIRECT`), breaking UDP-based apps inside the ZeroTier network (e.g. Moonlight stuck at "control stream establishment (error 11) / UDP 47999") while TCP worked. Added assertions in `ProfileComposerTest`.
- **Tests**: Kotlin 61/61 and Go 7/7 passing.

## 1.0.5

- **Multi-client automatic WebDAV sync**: added auto-sync toggle and interval (1–1440 min, default 15), content fingerprints and chunked three-way merge (`SyncMerge`) so multiple devices sharing the same WebDAV file and sync password stay in sync automatically; local changes are pushed, remote updates pulled, and simultaneous edits merged block by block (local wins on conflicts). `SettingsSync.tick` is called from the foreground UI and the VPN auto-update loop; manual upload/restore are retained.

## 1.0.4

- **WebDAV encrypted cloud sync**: settings can be encrypted client-side (`SyncCrypto`: PBKDF2-HMAC-SHA256 with random salt, AES-256-GCM with random IV, AAD-bound header) and uploaded/restored via WebDAV (`WebDavClient` with Basic auth and automatic MKCOL). `WebDavConfig` (URL, username, password, sync password) is stored locally only and excluded from exports.
- **UI**: swapped the home-screen order of "Route Priority" and "Logs & Settings"; unified sub-page headers with a larger back button.

## 1.0.3

- **Settings export/import includes the per-app proxy list**: `apps.bypassPackages` is exported (trimmed, deduplicated; empty = all apps) and restored on import; missing `apps` section preserves the local list.

## 1.0.2

- **Clash-only mode**: when no ZeroTier network is enabled, `VpnService` skips PLANET/libzt/SOCKS5 bridge and the experimental ZT outbound, clears the ZT status card, and composes a Clash-only profile (`ztSocksPort=0`, `ztMihomo=null`); `ProfileComposer` filters manual policies targeting ZeroTier, and the Go `core/profile` override allows `ztSocksPort==0` without adding a socks5 outbound.
- **Settings import/export**: new `SettingsTransfer` (export as JSON to `Downloads/ClashTier/ClashTier-settings-<time>.json`, excluding profile YAML; ZT custom PLANET carried as Base64; import preserves local YAML for matching profiles and uses a default YAML for new ones). Shared `LogFiles.writeDownload` helper; the "Logs" page is renamed "Logs & Settings" with export/import buttons.
- **Experimental backend merged into the main release**: the built-in `zerotier` outbound is now part of the standard `ClashTier-1.0.2-release-arm64-v8a.apk`; no separate `-zt-mihomo-experimental` package is published.
- **Tests**: Kotlin 39/39 and Go 7/7 passing (added Clash-only profile composition and `SettingsTransfer` tests).

## 1.0.1

- **SOCKS5 UDP ASSOCIATE**: UDP relay added to the bridge (TCP control connection + local loopback relay); mihomo's injected ZT socks5 outbound sets `udp: true`, so UDP traffic inside the ZT network (including UDP DNS) passes through. `BIND` and ICMP/ARP traffic remain unsupported.
- **Automatic parsing of controller-distributed config**: reads `files/clashtier/zt/networks.d/<16hex>.conf` (ZeroTier dictionary + binary values) to obtain DNS servers, domain suffixes and managed route prefixes, merging them into ZT routes/DNS injection; manual values take precedence.
- **Log level & log management**: dropdown with 4 levels (Info / Warning / Debug / Off), plus log export (merges `app.log` and `mihomo.log` into Downloads/ClashTier) and clear (truncates internal logs only).
- **Single-threaded epoll bridge + event-driven refresh**: replaces 1.5s polling with libzt event callbacks (eventfd → JNI → Channel), keeping a 20s fallback heartbeat; two blocking dialer workers handle dns resolution / `zts_connect` without stalling the event loop.
- **Config injection moved to Go**: `ProfileComposer` emits an injection spec JSON; `core/profile` minimally rewrites the user's YAML via yaml.v3 node tree, preserving comments, anchors/aliases and key order.
- **Size optimization**: release build enables R8 (minify + shrinkResources), dex 7.7 MB → 1.8 MB; trimmed mihomo build tags (`no_easytier,no_tailscale,no_naive`) shrink `libclash.so` 80.6 MB → 53.4 MB; arm64 APK 96.97 MB → 62.36 MB.
- **UI**: per-app proxy selection page (whitelist: only selected apps use ClashTier), independent Clash IPv6 / ZeroTier IPv6 toggles, dedicated YAML view/edit page with draggable scrollbar, refactored home screen with status panel and grouped entry points.
- **Multiple Clash profiles + scheduled auto-update**: save/switch/delete/create profiles, subscription fetch, custom update interval in minutes (0 = off), "update all now", automatic migration of legacy single-profile state.
- **Experimental ZeroTier backend**: optional switch to mihomo's built-in `zerotier` outbound (per-network state-dir, identity migration, custom planet/Moon support).

## 1.0.0

- Initial release: single `VpnService` / TUN carrying Clash (mihomo) and user-space ZeroTier (libzt) connected via a localhost SOCKS5 bridge, with custom PLANET/Moon support, CIDR conflict detection and route priority policies.
