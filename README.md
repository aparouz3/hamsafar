# Hamsafar (همسفر)

An Android VPN app that takes the single `VpnService` slot and routes **each flow** through a
user-defined SOCKS5 / HTTP CONNECT proxy, directly (`DIRECT`), or nowhere (`BLOCK`) — with the
rules living **inside each proxy**.

Hamsafar is not a proxy protocol client. It dials ordinary **SOCKS5** (with optional
username/password) and **HTTP CONNECT** (with optional Basic auth) proxies — including ones another
app exposes on `127.0.0.1:PORT`. No VLESS/VMess/Trojan/Shadowsocks, no NDK, no GPL engines.

فارسی: [`README.fa.md`](README.fa.md)

## Windows version (preview, Stage 1)

`desktop/` builds **Shahrah for Windows** (x64, Windows 10 1809+ / 11) from the same
`:domain` router and the same userspace engine (now in `:engine`). Two capture modes:
**system proxy** (no admin, proxy-aware apps only) and **TUN via Wintun** (admin, everything).
Rules are identical: a flow's "app" on Windows is `exe:<name>`, and Android package names
and Windows exe names coexist in the same rule lists. Windows-only features: provider-app
field, route/DNS journaling with `--repair`, `--selftest`, diagnostics ZIP.

Download: Releases tagged `win-v*` (`Shahrah-win-v0.1.0-x64.msi` / `-portable.zip`).

- Architecture and the verified Windows API table: [`docs/WINDOWS.md`](docs/WINDOWS.md)
- Test checklist: [`docs/DEVICE-TEST-WINDOWS.md`](docs/DEVICE-TEST-WINDOWS.md)

**Unsigned build.** Windows SmartScreen and Defender will warn ("Windows protected your PC",
possibly a "Trojan:Script/Wacatac" style heuristic on new unsigned binaries). Click *More info →
Run anyway* if you trust the source, or build from source.

**Verify the SHA-256** before running:

```powershell
Get-FileHash .\Shahrah-win-v0.1.0-x64.msi -Algorithm SHA256
# compare with SHA256SUMS in the same release
```

ARM64 is not supported in Stage 1. The bundled `wintun.dll` is the unmodified official
prebuilt, verified by SHA-256 in CI; see `NOTICE`.

## Features

- One `VpnService`, full-tunnel TUN capture, pure-Kotlin userspace TCP/IP stack (no native code).
- **Proxies own their rules.** Each proxy has connection settings, an **Include** list ("send
  this traffic through me") and an **Exclude** list ("never send this through me"). Built-in
  `DIRECT` and `BLOCK` pseudo-proxies use the same editor; a configurable default action handles
  everything that matches nothing.
- Rule conditions: app package(s), domain / suffix / keyword, IP or CIDR (with optional port or
  port range), port, TCP/UDP. Paste several lines at once to create one entry per line.
- **Priority = list order** (drag to reorder). A proxy matches when at least one include entry
  matches and no exclude entry matches; exclude always beats include. Shadowed includes are
  flagged in the UI.
- **Global exclusions** (independent of any proxy): apps, IP/CIDR with optional ports, domains.
  Excluded apps never enter the TUN (`addDisallowedApplication`, also used for provider apps);
  IP/domain exclusions are sent DIRECT by the router. **Bypass LAN / private ranges** toggle
  (default ON) shows exactly which ranges are bypassed.
- **Ping**: per-proxy reachability (TCP connect, median of 3) and real latency through the proxy
  (handshake + small HTTP request, median of 3), colored chips, "Ping all", optional sort by
  latency and auto-ping on list open (default OFF).
- **Test sites** per proxy: runs TCP → SOCKS5 → CONNECT (by domain and by IP) → TLS → HTTPS GET
  for every URL in an editable list, through the proxy with protected sockets outside the TUN,
  and reports each stage, the SOCKS reply code, the HTTP status and a verdict — this separates
  "proxy problem" from "tunnel problem".
- **Provider app** per proxy: the app that provides the local proxy (e.g. v2rayNG) is excluded
  from the tunnel, so its own uplink never loops back through Hamsafar.
- **App picker that lists all installed apps**: `QUERY_ALL_PACKAGES`, full list with a "show
  system apps" toggle, search, multi-select, manual package entry, and a first-run **Permissions
  check** (package visibility, MIUI-style OEM installed-apps permission, VPN consent,
  notifications, battery optimization).
- Rule overview screen (all effective rules in evaluation order) and per-connection decision logs
  (`decide <ip:port> -> <decision> route=<id> rule=<entryId>`).
- No DNS leak: fake-DNS pool `198.18.0.0/15` keeps the domain and hands it to the proxy via
  `ATYP_DOMAIN` / `CONNECT host:port`; DNS on :53 follows the same routing. Since v0.7.13
  **every routed domain** gets a fake IP (AAAA is answered empty), so routing does not depend
  on reading the TLS ClientHello.
- Default action, kill-switch, UDP-over-proxy toggle, DNS mode selector.
- Persian (فارسی) and English UI, RTL-aware.
- No analytics, no telemetry.

## How rules are evaluated

1. **Global exclusions** (including LAN bypass ranges when ON) — match goes `DIRECT`, no proxy
   is consulted.
2. Proxies in **list order**: first proxy with a matching include entry and no matching exclude
   entry wins.
3. Nothing matches → the **default action** (DIRECT or BLOCK).

Exclude entries support `1.2.3.4`, `1.2.3.4:443`, `[2001:db8::1]:443`, CIDR with optional port
or port range, and domains (`example.com` exact, `.example.com` suffix, plain keyword). All input
is validated with inline errors and shown in normalized form.

## Build & CI

Everything (APK, lint, tests) builds in GitHub Actions — see `.github/workflows/ci.yml`.
Locally you can run the pure-JVM test suite without the Android SDK:

```
./gradlew :domain:test -Phamsafar.skipApp=true
```

CI on every push to `main`: domain tests → app unit tests → Android Lint (`abortOnError`,
`MissingTranslation` promoted to error) → `assembleDebug` → artifact `hamsafar-debug-apk`.
Releases are built and signed on git tags — see [`docs/RELEASE.md`](docs/RELEASE.md).

Install the debug build: download the artifact, `adb install hamsafar-debug.apk`, run the
permissions check, add a proxy, add include/exclude rules, connect.

## Upgrading from v0.2.x

Existing profiles and rules are migrated on first launch / JSON import: old "proxy X" rules move
into proxy X's include list (order preserved), DIRECT/BLOCK rules move to the pseudo-proxies,
provider apps move into the global app exclusions. **Export a backup before upgrading** (Settings
→ Export) — the migration is unit-tested but cannot be device-tested.

## Known limitations

- **Poisoned DNS on filtered networks.** Blocked domains are answered with the ISP sinkhole
  (e.g. `10.10.34.36`). Hamsafar detects the sinkhole ranges (configurable) and sends those
  flows through the proxy by domain; the generic rule "public domain + private answer =
  poisoned" covers other sinkholes. Direct-only domains on such networks still fail — that is
  the network, not the app.
- **Private DNS (DoT)**: the tunnel refuses it with an RST at once so plain DNS is used;
  Android may show DNS as unavailable while DoT is enforced by a work profile.
- **QUIC (UDP 443)** is blocked by default (setting); apps fall back to TCP. Real UDP relay
  through proxies is not implemented.
- **<｜place▁holder▁no▁682｜>s** pointing at 10.x still work; the tunnel's own addresses are 192.0.2.x (RFC 5737 TEST-NET-1), outside every LAN-bypass range, so they can
  never be confused with the ISP sinkhole or a LAN peer.

## Known limitations

- Per-app rules need Android 10+ (`getConnectionOwnerUid`); on older versions the UID is unknown
  and app rules do not match.
- Work-profile, Samsung Secure Folder and Dual Messenger apps run under other user IDs; they are
  listed when visible but per-app selection for them is not guaranteed.
- ~64 KB TCP receive window (no window scaling in the relay) — throughput on far/high-latency
  proxies is capped.
- Fragmented IP packets are dropped; no ICMP.
- IPv6 is answered with empty NOERROR and dropped if routed into the TUN; QUIC (UDP 443) is
  tunnelled only with UDP-over-proxy enabled, otherwise blocked and the client falls back to TCP.
- **ECH**: with TLS Encrypted ClientHello the visible (outer) SNI is a public name (e.g.
  `cloudflare-ech.com`), so flows without a fake-IP name are routed by IP rules instead of by
  domain (`ech-detected` in the log). Domains resolved inside the tunnel are unaffected.
- Android allows only one active `VpnService`. A proxy-only client such as v2rayNG is unaffected,
  but set its **Provider app** on the proxy profile so its uplink is excluded from the tunnel.

## License

Apache License 2.0 — see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). The userspace TCP/IP stack is
adapted from [xVanTuring/free-proxy](https://github.com/xVanTuring/free-proxy) (Apache-2.0).
