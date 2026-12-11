# Architecture — Hamsafar (working name)

Goal: one Android app owns the single `VpnService` slot, captures all traffic through a
TUN interface, and routes each **flow** through a user-selected SOCKS5 / HTTP CONNECT proxy,
DIRECT, or BLOCK — with per-app, per-domain, per-IP/CIDR and per-port rules.

Hamsafar is not a proxy client for exotic protocols. It speaks only SOCKS5 and HTTP CONNECT
to proxies that other apps expose on `127.0.0.1:PORT` (or any host). No VLESS/VMess/Trojan/SS.

This document records the M0 decision: what packet/TCP layer we build on, and why.

---

## 1. Requirements the data plane must satisfy

1. Read raw IP packets from TUN, reassemble TCP streams and UDP datagrams in userspace.
2. Expose the **5-tuple** (protocol, src IP/port, dst IP/port) of every new flow to our router.
3. Let the router **pick a different upstream proxy per flow** (or DIRECT / BLOCK).
4. Support **SOCKS5 (with username/password auth)** and **HTTP CONNECT (with Basic auth)** dialers
   written by us — no proxy core embedded.
5. Know which **app (UID)** owns a connection: `ConnectivityManager.getConnectionOwnerUid()`
   (Android 10+). On older Android per-app rules degrade to "unknown app" (documented).
6. Carry a **domain** to the proxy: fake-DNS (`198.18.0.0/15` pool, domain ↔ fake IP map) so
   SOCKS5 `ATYP_DOMAIN` / `CONNECT host:443` can be used instead of a leaked real IP.
7. Handle DNS **on the same route as the connection** (no DNS leak), QUIC/UDP policy,
   IPv6 policy (route-and-drop or off), kill-switch.
8. Be **permissively licensed** (MIT/Apache-2.0), small, with the **least native build complexity**.

## 2. Candidates evaluated (state of the art, checked against upstream repos)

| Candidate | License | Lang / build | Per-flow 5-tuple hook | HTTP CONNECT | Per-flow proxy choice | Verdict |
|---|---|---|---|---|---|---|
| [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) | MIT | C + NDK | No public per-flow callback; one upstream SOCKS5 per instance | **No** (SOCKS5 only) | No — config file fixed at start | Rejected: cannot express rule routing; adding HTTP means wrapping SOCKS5 anyway |
| [tun2proxy](https://github.com/tun2proxy/tun2proxy) | MIT | Rust (`tun2proxy-core`) + JNI | No callback API; "session info" is a username-embedding trick for the *proxy* to reverse-lookup, not a router hook | Yes | No — one proxy per instance | Rejected: Rust + NDK in CI, and routing would need one instance per proxy plus manual route tables — not possible inside Android's VpnService model |
| [xjasonlyu/tun2socks](https://github.com/xjasonlyu/tun2socks) | MIT | Go + gVisor netstack + gomobile | Engine owns dialing; events are limited | Yes | Partial via its own engine config | Rejected: full engine with its own outbounds/DNS; Go toolchain + gomobile in CI; we'd wrap, not own, the router. Size/binary bloat |
| gVisor netstack direct (Go) | Apache-2.0 | Go | Yes (in Go) | we write | yes (in Go) | Rejected: same Go/gomobile complexity; moving router logic to Go contradicts "router logic in Kotlin" |
| [compscidr/knet](https://github.com/compscidr/knet) | Apache-2.0 | Kotlin/JVM | n/a | n/a | n/a | Rejected: TCP/UDP **not implemented** (README: TCP `[ ]`), IPv6 WiP — not usable as engine |
| [xVanTuring/free-proxy](https://github.com/xVanTuring/free-proxy) | Apache-2.0 | **Pure Kotlin**, no NDK | Yes — `SessionKey(srcIp, srcPort, dstIp, dstPort)` at dispatch, plus `getConnectionOwnerUid` UID resolution (`AppResolver`) | Yes (`ProxyClient.httpConnect`, Basic auth) | No (single profile) — **we adapt this** | **Selected as base**, see §3 |
| Custom TCP/IP stack from scratch | — | Kotlin | Yes by design | Yes | Yes | Rejected: free-proxy already proves the design and is Apache-2.0; a from-scratch stack is weeks of risk for no gain |
| sing-box (libbox) | GPL-3.0 derivatives vary | Go + gomobile | Yes | Yes | Yes | Rejected: GPL, huge core, contradicts "small and simple"; only fallback if pure-Kotlin stack fails device testing — it will not be used |

### Why a userspace TCP/IP stack at all?

Android has no public API to hand a TUN packet stream to the kernel stack of a chosen proxy.
The standard approach for any tun2socks-style app is a userspace TCP/IP stack. free-proxy's
insight (documented upstream) makes a minimal stack viable:

> packets written to the TUN device are handed to the local kernel and never cross a lossy link,
> so congestion control is unnecessary. Respecting the peer's receive window is enough;
> retransmission is only a backstop.

That removes congestion control, RTT estimation, etc. — the stack stays small.

## 3. Decision: adapt free-proxy's pure-Kotlin userspace stack (Apache-2.0)

We vendor and adapt (not submodule) the following, keeping the Apache-2.0 headers and adding
our own attribution in `NOTICE`:

- `net/` — `Ipv4Header`, `TcpHeader`, `UdpHeader`, `PacketBuilder`, `SessionKey`, DNS message
  parsing/building (`DnsMessage`, `DnsResponse`). **Pure Kotlin, no Android imports → lives in a
  JVM module (`domain`), unit-testable locally without the Android SDK.**
- `TcpSession` / `UdpSession` / `TunnelEngine` — adapted to Android module `vpn`:
  - `TunnelEngine.dispatch()` gets a **Router** instead of a single `ProxyClient`;
    per new flow it calls `router.route(FlowInfo) -> Route`. `FlowInfo` carries protocol,
    5-tuple, UID/package (via `AppResolver` on API 29+), and domain (via fake-DNS lookup).
  - `ProxyClient` becomes stateless per profile: `TcpDialer`/`Socks5Dialer`/`HttpConnectDialer`
    with destination **either address or domain** (SOCKS5 `ATYP_DOMAIN`, HTTP `CONNECT host:port`).
- `AppResolver` — `getConnectionOwnerUid` with UID→package cache (as upstream does).

What we write ourselves (per the brief): the rule engine (pure JVM `domain` module), fake-DNS
allocator + resolver, the per-flow router, proxy dialers' domain path, UDP/QUIC policy,
kill-switch, reconnect, all UI.

### Verified feasibility of the hard requirements

- **5-tuple**: available in `TunnelEngine.dispatch` before any session is created (`SessionKey`).
- **UID**: `getConnectionOwnerUid(protocol, local, remote)` on API 29+; on API 26–28 the app
  column is empty — per-app rules apply only where UID is known, else fall through to
  domain/IP/port rules. Documented in README/limitations.
- **Domain to proxy**: DNS queries inside the tunnel are parsed (`DnsMessage.readQuestion`).
  Fake-DNS allocates `198.18.0.1–198.19.255.254`, remembers domain, synthesizes A/AAAA answers.
  When a flow targets a fake IP, the router resolves it back to the domain before dialing.
  SOCKS5 then uses `ATYP_DOMAIN`; HTTP uses `CONNECT domain:port` — **no DNS leak**, and the
  proxy resolves the name on its side.
- **DNS routing**: DNS UDP:53 flows are ordinary flows and go through the same rule engine;
  when the chosen route cannot carry UDP (HTTP proxy, or SOCKS5 without UDP ASSOCIATE) DNS
  falls back to DNS-over-TCP through the same proxy (RFC 7766), as upstream does.
- **Loop prevention**: provider apps are `addDisallowedApplication`-ed; our own sockets are
  `protect()`-ed; the proxy endpoint host is resolved **before** `establish()` and pinned.
- **UDP/QUIC**: "Block UDP 443" toggle; other UDP → per-route policy (block / direct /
  SOCKS5 UDP ASSOCIATE if the proxy supports it).
- **IPv6**: default = IPv6 routed into TUN and dropped (no leak around the proxy);
  optional setting to disable the v6 address on the TUN entirely.

### License compatibility

Apache-2.0 (free-proxy) → our repo will be **Apache-2.0**, NOTICE lists the adaptation,
Compose/Kotlin/Room/DataStore/kotlinx are Apache-2.0. No GPL anywhere.

### Known limitations carried over (to document, not hide)

- No TCP window scaling in the adapted stack → per-connection throughput capped by the 64 KB
  window (acceptable for MVP; extension point documented in code).
- Fragmented IP packets dropped (TUN MTU set by us; normal traffic never fragments).
- No ICMP (proxies cannot carry it).
- minSdk 26; per-app attribution requires Android 10+.

## 4. Data flow

```
app → Android routing → TUN (VpnService) → TunnelEngine (pure-Kotlin stack)
   → FlowInfo (5-tuple + UID + domain via fake-DNS)
   → RuleEngine (pure JVM, first match wins)
        ├── BLOCK   → RST/drop
        ├── DIRECT  → protect()-ed socket to real endpoint
        └── PROXY_X → SOCKS5 ATYP_DOMAIN / HTTP CONNECT through profile X
   → response packets re-encapsulated → written back to TUN
```

## 5. Module layout (final)

```
:domain   pure Kotlin/JVM — rule engine, fake-DNS allocator, IP CIDR/domain matching,
          packet header parse/build (vendored net/), unit tests run locally
:app      Android — Compose UI, Room/DataStore, VpnService, TunnelEngine, dialers, tile,
          notification, onboarding, logs
```

`:domain` has no Android dependencies so `./gradlew :domain:test` works on this VPS under the
memory limits; everything Android-only is verified through GitHub Actions builds.

## 6. Rejected fallback

If the adapted stack fails real-device checks (to be verified by the user, checklist provided),
the fallback order is: (1) extend the stack (window scaling, retransmission timers),
(2) gVisor-netstack Kotlin bindings — rejected today for build complexity, (3) sing-box libbox
restricted to socks/http outbounds — GPL, last resort, requires explicit approval.


## 7. Routing model (v0.3) — proxies own their rules

The v0.2 model had a separate rule list with an action per rule. Device testing showed the
model was backwards: rules belong to a proxy. v0.3 replaces it.

### Data model

- `TunnelRoute(id, kind, includes, excludes, enabled)`. `kind ∈ {PROXY, DIRECT, BLOCK}`.
  The `PROXY` route id equals the `ProxyProfile.id`; `DIRECT`/`BLOCK` are built-in,
  non-deletable pseudo-routes with the same entry editor.
- A `RuleEntry` is one rule: optional `apps`, `domains`, `targets` (IP/CIDR with optional
  port), `ports`, `protocols`. Conditions inside one entry are AND-combined; entries are
  OR-combined; an entry also carries its own `enabled` flag.
- List order of routes is priority order (drag to reorder).

### Evaluation semantics

1. **Global exclusions first** (`GlobalExclusions`, plus generated LAN bypass ranges when the
   setting is ON). A match → DIRECT, no route is consulted.
2. Routes are evaluated in list order. A route matches iff **≥1 include entry matches AND no
   exclude entry matches**. Exclude beats include regardless of order.
3. An exclude match skips that route and evaluation continues; the excluded flow never uses
   that proxy.
4. No route matches → `settings.defaultAction()` (DIRECT or BLOCK).

`TunnelRouter.explain(flow)` returns the decision plus the matching route id and entry id;
`TunnelEngine` logs one `decide <ip>:<port> -> <decision> route=<id> rule=<entryId>` line per
new flow — the "why did this connection go there" aid.

**Shadow warnings:** an include entry of a lower-priority route that is fully covered by a
higher-priority route's include list will never be reached. `shadowedIncludeIds()` computes
these heuristically (target-set / domain-set containment on evaluated routes only) and the
UI marks them.

### Why global exclusions are split two ways

- **Apps:** `Builder.addDisallowedApplication(pkg)` — their traffic never enters the TUN, so
  the code path, the CPU cost and any leak risk vanish. Provider apps (apps that must keep
  working outside the tunnel, e.g. the proxy app itself) are the same list.
  Changing this list requires re-establishing the VPN; the UI reconnects or prompts.
- **IP/CIDR/domain (with ports):** handled by the router, sending the flow DIRECT.
  Android's excluded-routes API (`Builder.addRoute`/exclusion, API 33+) works on prefixes
  only — it cannot express ports or domains — and on older releases there is no per-prefix
  exclusion at all, so a router-side DIRECT keeps one code path for every API level and is
  exact for ports and fake-DNS-learned domains.

**LAN bypass** is *generated*, never stored: `LanBypass.RANGES` (10/8, 172.16/12, 192.168/16,
169.254/16, fc00::/7, fe80::/10) are appended to the effective global exclusions while the
setting is ON. Storage stays untouched, migration stays trivial, and the UI lists exactly
what is bypassed.

### Migration

`LegacyMigration.migrate()` is a pure function (unit-tested): old `RoutingRule`s with action
"proxy X" become include entries of route X, DIRECT/BLOCK rules move to the pseudo-routes,
and relative order inside each list is preserved. JSON export/import bumps to schema v2 and
still imports v1 exports (v1 is migrated on import through the same function).

### Ping

`PingClient` measures two legs per proxy: TCP connect to `host:port` (reachability, median of
3) and a full SOCKS5/HTTP handshake plus a small HTTP GET through the proxy (latency, median
of 3, setup and response times kept apart). Max 3 concurrent, 5 s timeout, cancelled with
the screen. Sockets are `protect()`-ed so a ping never loops through our own tunnel and works
with the VPN on or off. For `127.0.0.1` proxies reachability is always ~0 ms and only proves
the local port is open — the UI says so.


## 8. DNS design and sinkhole handling (v0.7.5)

### Address plan

- TUN address `172.19.0.1/24`, fake DNS server `172.19.0.2` — deliberately **outside
  10.0.0.0/8**. v0.7.4 used `10.10.0.1`/`10.10.0.2`, and the Iranian ISP sinkhole
  (`10.10.34.36`) shares that range, which made one bug look like two.
- Fake pool stays `198.18.0.0/15` (benchmark space): no overlap with the ISP's 10.x
  sinkhole, no overlap with real LANs, and `HostResolver` refuses fake-pool addresses
  as resolvers.

### Fake-IP mode (default)

Every A query to the fake resolver gets a fake IP (domain ↔ IP remembered in `FakeDns`),
so the domain is known when the app connects and the route is decided with **uid + domain**.
AAAA gets an empty NOERROR (the data plane is IPv4-only) so apps fall back to IPv4 at once.
DNS over TCP/53 to the fake resolver is answered in-process (length-prefixed framing).
Plain TCP to the fake resolver on any other port (Private DNS/DoT 853) is answered with an
immediate RST so Android falls back to plain DNS without waiting.

### Sinkhole / poisoned-DNS handling

- `Sinkhole` (domain module) holds the suspect ranges — default `10.10.34.0/24`, editable in
  Settings — plus the generic rule: *a public domain answered with an RFC1918/CGNAT/loopback
  address is poisoned*.
- Flows whose destination is a suspect sinkhole are decided by **app + domain only**:
  IP-based conditions (LAN bypass, per-IP include/exclude) never match them.
- If the SNI-recovered decision is DIRECT while the destination is a sinkhole, the flow is
  not dialed; with "poisoned DNS fallback" ON it goes through the first enabled proxy with
  the **domain** as target (SOCKS5 ATYP domain / HTTP CONNECT host:port).
- Direct dials resolve names through `HostResolver`; a sinkhole answer there triggers the
  same fallback instead of burning the connect timeout.

### Decision precedence (final)

1. Global exclusions **by app** (and generated LAN bypass for non-sinkhole destinations).
2. Domain known (fake-IP map or SNI)? → domain-aware global exclusions, then routes by
   uid + domain.
3. No known domain → IP-based global exclusions / LAN bypass, then IP rules.
4. Nothing matched → default action (DIRECT/BLOCK).

### QUIC

"Block QUIC (UDP 443)" (default ON) drops QUIC datagrams so Chrome/YouTube fall back to
TCP quickly; real UDP-over-proxy does not exist yet.

### Diagnostics

- `dns-ans <name> t=<type> -> <answer> [fake|nxdomain|empty|real|poisoned]`
- `dns-fail malformed ...`, `dns-tcp ...`, `dns-fastfail ...`
- `decide <ip>:<port> domain=<name|-> src=<fake-map|sni|none> uid=<pkg> -> <decision>
  route=<id> matched=<entry|global-exclusion|default> [poisoned-dest]`
- `stats dns=… fake=… real=… poisoned=… sni=… poison-fb=… direct-fail=… quic-block=… flows=… dnsMode=…`
  every 30 s
- Settings → Diagnostics → **DNS self-test**: resolves the blocked names through the system
  resolver and labels each answer (fake-IP / real / suspect sinkhole / private), then fetches
  one HTTPS URL.
