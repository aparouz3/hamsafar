# Hamsafar (همسفر)

An Android VPN app that takes the single `VpnService` slot and routes **each flow** through a
user-defined SOCKS5 / HTTP CONNECT proxy, directly (`DIRECT`), or nowhere (`BLOCK`) — chosen by
per-app, per-domain, per-IP/CIDR and per-port rules.

Hamsafar is not a proxy protocol client. It dials ordinary **SOCKS5** (with optional
username/password) and **HTTP CONNECT** (with optional Basic auth) proxies — including ones another
app exposes on `127.0.0.1:PORT`. No VLESS/VMess/Trojan/Shadowsocks, no NDK, no GPL engines.

## Features

- One `VpnService`, full-tunnel TUN capture, pure-Kotlin userspace TCP/IP stack (no native code).
- Rule engine with priority order, matching on:
  - app (Android package, resolved to UID via `getConnectionOwnerUid`, API 29+),
  - domain (`example.com`, `*.example.com`, `.example.com`),
  - IP / CIDR (IPv4 and IPv6),
  - ports and TCP/UDP protocol.
- Actions per rule: `DIRECT`, `BLOCK`, or `Proxy(profileId)`.
- Multiple proxy profiles (SOCKS5 / HTTP CONNECT, auth optional); a proxy in use by a rule cannot
  be deleted.
- No DNS leak: fake-DNS pool `198.18.0.0/15` keeps the domain and hands it to the proxy via
  `ATYP_DOMAIN` / `CONNECT host:port`; DNS on :53 follows the same rules, with DNS-over-TCP fallback.
- Default route for unmatched traffic, kill-switch (block instead of leak when a proxy is down),
  UDP-over-proxy toggle, DNS mode selector.
- Persian (فارسی) and English UI, RTL-aware.
- No analytics, no telemetry, no network permission except the tunnel itself.

## How it works

```
app traffic ──► TUN ──► TunnelEngine ──► RuleEngine ──► DIRECT  ──► protected socket
                                        (FlowInfo)  ├── Proxy(id) ──► SOCKS5 / HTTP CONNECT
                                                    └── BLOCK   ──► drop + RST
```

`domain/` is a pure-JVM module (rule engine, CIDR/domain/port matchers, IP packet codec, SOCKS5 and
HTTP CONNECT dialers, TCP relay, fake-DNS) with no Android imports, unit-tested on the JVM.
`app/` contains the `VpnService`, the TUN engine, Room/DataStore persistence and the Compose UI.
Design rationale and rejected alternatives: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md).

## Build & CI

Everything (APK, lint, tests) builds in GitHub Actions — see `.github/workflows/ci.yml`.
Locally you can run the pure-JVM test suite without the Android SDK:

```
./gradlew :domain:test -Phamsafar.skipApp=true
```

CI on every push to `main`: domain tests → app unit tests → Android Lint (`abortOnError`,
`MissingTranslation` promoted to error) → `assembleDebug` → artifact `hamsafar-debug-apk`.
Releases are built and signed on git tags — see [`docs/RELEASE.md`](docs/RELEASE.md).

Install the debug build: download the artifact, `adb install hamsafar-debug.apk`, grant the VPN
permission prompt, add a proxy, add rules, connect.

## Status

Milestones M0–M5 are done and green in CI: architecture, Gradle skeleton + CI, data layer + rule
engine, VPN data plane, Compose UI, i18n/lint polish (v0.2.0). M6 = docs + release tooling (this
tree). What has **not** been verified: runtime behavior on a physical device — CI proves build,
lint, and unit tests only. Use [`docs/DEVICE-TEST.md`](docs/DEVICE-TEST.md) before trusting it.

## Known limitations

- Per-app rules need Android 10+ (`getConnectionOwnerUid`); on older versions the UID is unknown
  and app rules do not match.
- ~64 KB TCP receive window (no window scaling in the relay) — throughput on far/high-latency
  proxies is capped.
- Fragmented IP packets are dropped (TUN MTU keeps normal traffic from fragmenting).
- IPv6 is routed into the TUN and dropped unless a proxy route can carry it; QUIC (UDP 443) is
  tunnelled only with UDP-over-proxy enabled, otherwise blocked and the client falls back to TCP.
- Exactly one VPN at a time — Android allows a single `VpnService`.

## License

Apache License 2.0 — see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). The userspace TCP/IP stack is
adapted from [xVanTuring/free-proxy](https://github.com/xVanTuring/free-proxy) (Apache-2.0).
