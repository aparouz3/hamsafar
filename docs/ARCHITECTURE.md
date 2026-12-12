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

- TUN address `192.0.2.1/24`, fake DNS server `192.0.2.2` (RFC 5737 TEST-NET-1) — deliberately **outside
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

## 9. Domain knowledge without SNI (v0.7.13)

The v0.7.12 problem: only poisoned names got fake IPs, every other name was answered with its
real IP, so the route depended on parsing the ClientHello. That fails with ECH (outer SNI is a
public name), with fragmented or oversized (post-quantum, >1.4 KB) hellos, with plain HTTP on
port 80, and when the ISP poisons with a non-10.x address. v0.7.13 removes that dependency.

### Fake-IP for every routed domain (default)

- Every **A** answer to the fake resolver is rewritten to a fake IP from `198.18.0.0/15`
  (`FakeDns` keeps domain ↔ fake-IP, LRU-recycled, TTL 3600 s), except names whose decision
  is DIRECT because of a global exclusion with a domain list (`TunnelRouter.needsFakeIp`) — those keep
  real answers so direct traffic resolves by the system resolver as before.
- **AAAA is always answered empty NOERROR** (every zone, including DIRECT names): the data
  plane is IPv4-only, so apps must not see a real IPv6 answer and stall on `drop IPv6`.
- Poisoned answers keep the v0.7.5 handling (sinkhole detection, fallback, `poison-fb`).

Consequence: `flow.domain` comes from the fake-map on essentially every flow, so routing is
decided by uid + domain **before** any byte is sent, and the relay can be attached before the
dial.

### SNI / Host sniffing — fallback only

Flows that arrive with a real IP and no fake-map name (hardcoded IPs, DoH, apps with cached
IPs) still get sniffing:

- **TLS:** `TlsSni` parses extension-by-extension, so ClientHellos split over several segments
  (`Incomplete` until the last byte) and hellos larger than one MSS load (post-quantum key
  shares) parse correctly. If an **ECH** extension (`0xFE0D`) is present the outer SNI is
  untrusted; the flow is logged `ech-detected` and routed by fake-map/IP rules (by IP when
  no name is known).
- **HTTP/80:** `HttpHost` extracts the `Host:` header (8 KB cap) for unencrypted requests.

The engine holds such a flow at most `SNI_WAIT_MS = 1.5 s` before dialing by IP. The
"Legacy SNI-wait mode" advanced setting (default OFF) restores the old unbounded wait for
side-by-side comparison on the device.

### Relay before connect (mechanism fix)

`TcpRelay` is created when the SYN arrives (`ensureRelayLocked`), so the client gets its
SYN-ACK immediately with a single ISN that stays valid for the whole flow's life. Client bytes
that arrive while the upstream is still connecting are buffered (64 KB cap) and replayed in
order once the socket is attached. v0.7.12 created the relay only after connect and then a
second relay with a different ISN; the client ACKed the first one, so the second's sequence
numbers were out of window — uploads worked, downloads stalled, and the SYN was retransmitted
about once per second.

### Observability contract

Every flow carries a numeric id (`flow=<id>`) through all its lines:

- `decide flow=<id> ... matched=<route:<name>:entry:<id>|route:<name>:full-include|global-exclude:<id>|default-action>`
- `up-connect flow=<id> uid=<pkg> route=<profile|direct> target=<host>:<port> stage=<tcp|socks-greeting|socks-auth|socks-connect|http-connect|ok|fail> socksReply=<0xNN|http> ms=<n> [err=<Class: msg>]`
- `profile-health <name> alive|dead reason=<tcp-refused|timeout|socks-auth|socks-reply 0xNN>`
- `flow-close flow=<id> reason=<client-fin|client-rst|upstream-fin|upstream-rst|timeout|error|blocked|direct-fail|dial-rejected> up=<n> down=<n> durMs=<n> firstByteMs=<n|-> head=<16 hex>`

`up>0 down=0 firstByteMs=-` means "connected but the upstream never answered" — that plus
`head=` (first upstream bytes on early closes) is what distinguishes a dead proxy from a
broken relay. Success lines are capped at 3 per (uid, host); failures are always kept. The
ring buffer holds 20 000 lines, and tapping a log line opens **Explain**, the full per-entry
evaluation of that flow by `TunnelRouter.explainDetailed`.

### Test sites (proxy self-test)

`ProxySelfTest` (domain module) dials the proxy with **protected** sockets — bound with
`Network.bindSocket` + `VpnService.protect`, so the probe never enters the TUN — and runs, per
URL: TCP connect, SOCKS5 greeting/auth, CONNECT with the **domain** as target and again with
the resolved **IP**, TLS handshake with SNI = domain, and a small HTTPS GET. Each step reports
ok/fail, ms, SOCKS reply code and HTTP status; a verdict line separates "proxy cannot reach
this site" from "proxy ok". `SiteTest` (app module) runs it from the proxy card and appends
the report to the tunnel log.

Interpretation: **Test sites passes + TUN traffic fails → the bug is in Hamsafar's
TUN/SNI/relay path. Test sites fails → the proxy or its upstream is the cause.**

### Provider apps and loops

A proxy provided by another app on the phone (v2rayNG in proxy-only mode, MahsaNG) has its own
uplink. If that uplink is captured by Hamsafar and routed back into the same local proxy, it
loops. Each profile can name a **Provider app**: the package is added to `VpnService`'s
`addDisallowedApplication` list and to `RoutingSnapshot.disallowedPackages()`, and the engine
refuses to route that app's flows to its own proxy (`loop-suspect` → DIRECT). Profiles with
`127.0.0.1`/`localhost` hosts and no provider app show a warning in the editor.

The earlier claim "the proxy is dead because Android allows only one VpnService" is wrong for a
proxy-only client (it never uses VpnService); it was removed from the docs.

## 10. Route isolation (v0.7.15)

Routes are independent lists; nothing stopped the same app, domain or target
from being included by two routes, so evaluation order silently decided who
got the traffic. v0.7.15 adds two opt-in mechanisms; both default OFF, so a
v0.7.14 profile loads unchanged and routing semantics are identical until the
user turns one on.

**Per-route exclusion.** Each route carries `excludedRouteIds` — ids of other
routes whose *include* entries this route must not claim. The reference is
live: entries are read from the excluded route at evaluation time, never
copied, so editing route B changes what route A excludes. When the top
matching route would claim a flow but the flow matches an include of a route
it excludes, the claim is skipped and evaluation continues at the next route.
Every skip is reported as `skippedLabels` (`route:<skipped>:excluded-by-route:<owner>`)
in `RouteExplanation` and printed in the engine's `decide` line as `skipped=…`.
Exclusions are checked against includes only — a route's exclude entries never
carve anything out of another route. DIRECT/BLOCK pseudo-routes cannot be
selected and disabled routes are not compiled, so they carve nothing.

**Global auto-isolate.** `AppSettings.autoIsolate` (default false, DataStore
`auto_isolate`) turns route order into an implicit exclusion set: a route
excludes the includes of every route above it. This matches "first matching
route wins, and only that route" without hand-picking pairs, and it closes the
full-include leak: an item in route A's includes is no longer also claimed by
a lower full-include route, even when A's own exclude entry carved it out of A.

**Cycles and overlaps.** Mutual exclusion (A excludes B and B excludes A) is
legal and terminates: items included by both match neither route and fall
through; `TunnelRouter.exclusionCycles()` reports the pairs. `overlaps()`
reports every app/domain/target included by ≥2 routes (or included by a route
and globally excluded) and drives the shared-items hint on the route detail
screen. Neither changes routing; they only name the ambiguity.

**Persistence.** `routes.excludedRouteIds TEXT NOT NULL DEFAULT ''` (DB v8,
newline-joined ids, same convention as `apps`); `MIGRATION_7_8` adds the
column with default `''` = off. Room entity + mappers updated both ways.

## 11. UI freeze (v0.7.15)

Root cause found in code, not guessed: `appNameResolver(context)` walked
`packageManager.getInstalledApplications(0)` and called `getApplicationLabel`
per package, and it was invoked inside `remember(context) { appNameResolver(context) }`
in composition — on the main thread — in `RoutesScreen` (twice),
`GlobalExclusionsScreen` (twice) and `HamsafarRoot`. Opening a route page or
the Global exclusions page therefore ran a full PackageManager pass on the
UI thread before the first frame. (0.7.11/0.7.12 moved repository flows and
router compilation off the main thread; this call site was missed.)

Fix: `appNameResolver` is now `suspend`, builds the map once on
`Dispatchers.IO` and caches it in an `AtomicReference`; call sites hold the
lambda in state seeded with the identity function and resolve it from
`LaunchedEffect` (package names show until labels arrive). The single-package
provider label in the proxy editor uses one `getApplicationInfo` call off the
main thread instead of the whole-device walk. Entry lists keep stable
`key(entry.id)` wrappers so toggles do not re-key rows by position.

Observability: `UiWatchdog` (started in `HamsafarApp.onCreate`) posts a token
to the main handler every 250 ms and waits 500 ms for its acknowledgement; a
miss logs `ui-stall ms=<n> screen=<name> stack=<top frames>`. Navigation logs
`screen-open name=<name> ms=<n>` after the first frame (via `withFrameNanos`
in `HamsafarRoot`). Any future freeze is self-describing in the log.

## 12. Flow control, window scaling and load behaviour (v0.7.14)

Load used to break flows: a large download filled the TUN write queue, packets were dropped,
and the relay then killed the flow with `retransmit-limit` (E1 in the v0.7.13 log).

**Backpressure instead of drops.** `TcpRelay` owns a bounded per-flow send buffer
(`MAX_BUFFERED_BYTES`) and reserves from a shared `FlowBudget` (4 MB for all flows together).
The engine asks `relay.writableSpace()` before reading the upstream socket and reads at most
that much, so a fast download simply stops being read; nothing is dropped. `emit()` returning
false (TUN queue full, `WriteQueue` depth 2048) leaves the segment queued for a later try and
is **not** counted against the retransmit limit.

**TCP window scaling (RFC 7323).** The relay answers the client's SYN (relay-before-connect),
so the SYN options are passed into the constructor: when the client offers a window-scale
option, the SYN-ACK carries the same (shift `WS_SHIFT`), the client's window field is scaled on
receive, and our advertised window becomes `WINDOW << WS_SHIFT` (64240 × 128 ≈ 8 MB) instead of
a fixed 64 KB. A scale option seen on a retransmitted SYN is ignored (RFC 7323 §2.2).

**Retransmission.** RTO per RFC 6298 with exponential backoff and a time deadline (seconds,
not "five quick retries"), plus triple-duplicate-ACK fast retransmit. A flow is closed only when
the deadline passes with unacknowledged data.

**Observability.** The 30 s stats line gained `txq=<depth>/2048 txqHighWtr txqFull retx
retxCloses budgetUsed/4194304 kbpsDown kbpsUp`; `flow-close` gained `retransmits=` and
`queueDrops=`.

**DNS-time decision (E2/E3).** `TunnelRouter.needsFakeIp(name)` decides the fake answer: a name
gets a fake IP when any **proxy** entry *could* claim it for some app (DNS has no uid, so app and
port conditions are wildcards; IP-target entries are excluded because a fake IP would break
them) or when the default action is Proxy; a global domain exclusion or an all-DIRECT setup keeps
the real answer.

**SNI wait (E2).** `needsSni()` is false as soon as the matched route has no domain rule (an
app-only include is final), and `SNI_WAIT_MS` dropped to 400 ms; a flow with a known domain never
waits.

**Own addresses (E4).** TUN `192.0.2.1`, fake DNS `192.0.2.2` — TEST-NET-1, outside every
LAN-bypass range and outside the fake pool `198.18.0.0/15` — and `TunnelRouter` takes
`ownAddresses` so no rule (LAN-bypass included) can ever match them.

---

## 11. Windows data plane (:engine + :desktop)

The Android packet path was split into three seams so the same engine runs on
Windows:

- `PacketDevice` — `read(buf): Int`, `write(buf)`, `close()`; the Android
  adapter wraps the TUN `FileInputStream`/`FileOutputStream`, the Windows
  adapter wraps a Wintun session (read-wait event handled inside the device).
- `SocketProtector` — `protect(Socket)`, `protect(DatagramSocket)`; Android
  forwards to `VpnService.protect`, Windows sets the unicast-interface option
  (see `docs/WINDOWS.md`).
- `FlowOwnerResolver` — 5-tuple → app identity; Android uses
  `ConnectivityManager.getConnectionOwnerUid`, Windows the owner-PID tables.

`:desktop` owns everything Windows-specific: `win/WintunDevice` (JNA over
`wintun.dll` loaded from the app directory), `win/WinNetwork` (`netsh`-backed
addressing/routes/DNS), `win/WindowsFlowOwnerResolver` (IP Helper tables),
`win/SystemProxy` (registry + `InternetSetOptionW`), `win/TunnelRuntime`
(connect/disconnect ordering, journal, recovery, watchdog) and the Compose UI.

Rules are platform-agnostic: the router sees an app identity that is a package
name on Android and `exe:<lowercase exe>` on Windows, so one exported settings
file serves both, with the other platform's entries kept and shown as
"not on this system".
