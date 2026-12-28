# Changelog

All notable changes to Hamsafar. Format loosely follows Keep a Changelog; versions are tagged
on GitHub and built/signed in CI.

## [0.7.19] — 2026-12-28

Disconnect from the notification/Quick Settings, a real launcher icon, and
proxy fallback no longer stalls the tunnel.

### Added
- **Disconnect from the top of the screen**: the ongoing VPN notification
  now has a «قطع اتصال» action, and a Quick Settings tile shows state and
  toggles the tunnel without opening the app.
- Launcher icon is the Shahrah fork-in-the-road mark (matches desktop),
  with a matching monochrome notification icon.

### Fixed
- **Slow/broken fallback when a proxy is down**: dialing used one shared
  24-thread pool for TCP dials, UDP sends and DNS forwarding, so a burst of
  flows waiting out a dead primary (7 s each) starved DNS and UDP and made
  the whole tunnel look cut. DNS/UDP now have their own pool, dial pool is
  48, and the local proxy listener (port 10800) now honours the same
  per-profile cooldown/fallback chain as tunnelled flows.
- Dead-profile cooldown backs off 30 s → 60 s → 120 s while it keeps
  failing; after the cooldown **one** flow re-probes it with a short 3 s
  timeout while all other flows keep using the fallback, instead of every
  concurrent flow retrying the dead primary at once every 30 s.

## [0.7.18] — 2026-12-13

Port 10800 now speaks both protocols everywhere, and LAN sharing
recovers from hotspot state changes.

### Fixed
- The local proxy listener (`127.0.0.1:<port>`) is dual-protocol like the
  LAN one: SOCKS5 **and** HTTP proxy (CONNECT and plain absolute-form)
  on the same port. Previously an HTTP client against the local port was
  dropped with no answer, and changing the local proxy port while the
  tunnel ran required a manual tunnel restart; the listener now follows
  the setting on its own. Also binds `[::1]` when available.
- LAN sharing rebinds when hotspot/tethering interfaces appear: the
  default-network callback never fires for tethering, so the listener is
  now also watched by a 5-second poll of bindable IPv4 addresses; the TUN
  interface address is excluded from the bind list.
- Windows: Settings gained the missing backup/export/import UI
  (same v3 file the Android app reads, optional passphrase).

## [0.7.17] — 2026-12-13

LAN sharing fixes. The separate LAN port is gone and sharing is
private-only.

### Changed
- LAN sharing answers on the same port as the local proxy
  (`localProxyPort`, default 10800): clients use
  `http://<phone-ip>:<port>` / `socks5://<phone-ip>:<port>`, apps on the
  phone keep using `127.0.0.1:<port>`. The LAN listener binds only
  non-loopback interfaces, so the shared number never collides. Settings
  no longer shows a LAN port field; changing the local port rebuilds the
  LAN listener too.
- Sharing is now private-only with no switch: the "accept only private
  sources" toggle and the extra-CIDR field are removed, and the server
  refuses any non-RFC1918/link-local/CGNAT source before the handshake.
  Old backups that still carry `lanPort`/`lanAllowPrivate`/`lanExtraCidrs`
  import cleanly; the values are ignored.

### Fixed
- Connection cap leaked: every rejected client decremented the active
  counter it never incremented, so after the first rejection the cap
  stopped biting and further flood clients were admitted. Slots are now
  released only for admitted connections, and the cap check is
  increment-then-compare (two simultaneous accepts can no longer both
  pass a full cap). Regression test: `rejectionsDoNotFreeSlots`.

## [win-0.1.0] — 2026-12-12

Windows preview (Stage 1). Separate tag series `win-v*`; Android versions are
untouched. x64, Windows 10 1809+ / 11. Built and packaged only in CI
(`windows-latest`); nothing here has been run on real Windows hardware yet —
`docs/DEVICE-TEST-WINDOWS.md` is the acceptance test.

### Added
- `:engine` module: `TunnelEngine` extracted from `:app` behind `PacketDevice`,
  `SocketProtector`, `FlowOwnerResolver`; Android behaviour unchanged.
- `:desktop` Compose app: Connect/Disconnect, Proxies, Routes, Global
  exclusions, Logs, Settings, Self-test, About; Persian (RTL) + English.
- System-proxy mode: loopback SOCKS5+HTTP listener, WinINet proxy set/restore,
  crash recovery, `--repair`.
- TUN mode: Wintun adapter, journaled address/routes/DNS, `0.0.0.0/1` +
  `128.0.0.0/1` capture (default route untouched), IPv6 route-and-drop,
  configurable tunnel /24 chosen against the live route table, optional
  "force DNS on all adapters", kill switch.
- Process rules on Windows: `exe:<name>` identities coexisting with Android
  package names; provider-app field and suggestions.
- `--selftest`, `--repair`, diagnostics ZIP with logs/self-test/route table/
  adapter list/settings (secrets removed).
- GitHub workflow `windows.yml`: MSI + portable ZIP, SHA256SUMS, release on
  `win-v*`, non-blocking Wintun smoke job.
- Docs: `docs/WINDOWS.md` (architecture + verified API table),
  `docs/DEVICE-TEST-WINDOWS.md`; README en/fa Windows sections; NOTICE with the
  Wintun prebuilt license.

## [0.7.16] — 2026-12-12

- LAN proxy sharing (dual SOCKS5+HTTP listener, settings-driven), backup v3
  (full settings + provenance, PBKDF2 210k + AES-256-GCM, merge/replace plans,
  SAF export/import UI), rebrand to Shahrah (app name en/fa, teal palette,
  launcher icon). CI + signed release in Actions.

## [0.7.15] — 2026-12-12

### Added — route isolation (no app or address in two routes)
Routes were independent lists, so the same app/domain/target could sit in two
routes and evaluation order silently picked the winner. Two opt-in mechanisms
(both default OFF; a v0.7.14 profile loads unchanged):
- Per-route **Exclude routes…**: a route stops claiming anything the listed
  routes include. Live references (ids only), never copies — edit route B and
  route A's behaviour follows. Every skip prints `skipped=route:<name>:excluded-by-route:<owner>` in the `decide` line.
- **Auto-isolate** setting: a route excludes the includes of every route above
  it. Closes the full-include leak (an item carved out of route A by its own
  exclude no longer falls into a lower full-include route).
- The route detail screen names shared items (`route_shared_hint`) and mutual
  exclusions (`route_shared_cycle`: items in both reach neither).

### Fixed — Routes and Global exclusions pages froze on open
Root cause, in code: `appNameResolver(context)` ran a full
`getInstalledApplications` + per-package label walk inside composition on the
main thread (RoutesScreen ×2, GlobalExclusionsScreen ×2, HamsafarRoot).
0.7.11/0.7.12 had moved repository flows and router compilation off the main
thread but missed this call site.
- `appNameResolver` is now suspend: builds once on `Dispatchers.IO`, caches in
  an `AtomicReference`; call sites resolve from `LaunchedEffect` (package names
  until labels land). The proxy editor's provider label is one
  `getApplicationInfo` lookup instead of the whole-device walk.
- Entry rows keep stable `key(entry.id)` wrappers.
- New `UiWatchdog`: logs `ui-stall ms=<n> screen=<name> stack=<top frames>`
  when the UI thread misses a 250 ms token acknowledgement for 500 ms, and
  `screen-open name=<name> ms=<n>` after each screen's first frame — so the
  next freeze describes itself instead of being guessed at.

### Tests
- `RouteIsolationTest` (domain, pure JVM): off-by-default compatibility,
  explicit exclusion + skip labels, live-reference edits, full-include
  interplay, auto-isolate hole-leak stop, mutual-exclusion cycle termination,
  overlap reporting (app/domain/target), missing/disabled/pseudo-route guards.

## [0.7.14] — 2026-12-12

### Fixed — load no longer breaks flows (E1)
- Backpressure instead of drops: `TcpRelay` has a bounded per-flow send buffer plus a shared 4 MB `FlowBudget`; the engine reads the upstream socket only while `writableSpace()` allows it, so a full TUN queue stops the read instead of dropping packets.
- `WriteQueue` (depth 2048) replaces the lossy queue; `writeLoop` drains in batches with one flush; `emit=false` (queue full) keeps the segment queued and does **not** count as a retransmission.
- TCP window scaling (RFC 7323): the client's SYN options are passed into the relay at construction, the SYN-ACK carries the scale, and the advertised window grows from 64 KB to ≈8 MB when the client offers it.
- Retransmission rewritten: RFC 6298 RTO with exponential backoff, a time deadline instead of five quick retries, triple-duplicate-ACK fast retransmit.

### Fixed — DNS-time fake-IP rule (E2/E3)
- `TunnelRouter.needsFakeIp(name)` replaces the manual `isDirectName` probe: because a DNS query has no uid, any proxy entry that *could* claim the name (app-only, full-include, suffix/keyword) forces a fake answer; only a global domain exclusion or a setup with no proxy keeps the real answer. IP-target entries never force a fake IP (it would break them).

### Fixed — pointless SNI waits (E2)
- `needsSni()` returns false immediately when the matched route has no domain rule (an app-only include can no longer change), and `SNI_WAIT_MS` is 400 ms (was 1500). Flows with a known domain never wait.

### Fixed — tunnel's own addresses (E4)
- TUN moved to `192.0.2.1`, fake DNS to `192.0.2.2` (RFC 5737 TEST-NET-1): outside `172.16.0.0/12`, every LAN-bypass range and the fake pool. `TunnelRouter` takes `ownAddresses` and short-circuits them before any rule.
- `quic block` lines carry the uid/package when resolvable, else `uid=unknown`.

### Observability
- 30 s stats: `txq=<depth>/2048 txqHighWtr txqFull retx retxCloses budgetUsed=/4194304 kbpsDown kbpsUp`.
- `flow-close`: added `retransmits=` and `queueDrops=`.

### Tests
- New pure-JVM tests: 3 MB through a slow TUN writer without loss, a 10 s client stall then resume, a 60 s idle websocket then burst, window-scaling in-flight above 64 KB, no-scale when not offered (all in `TcpRelayFlowControlTest`); DNS-time fake-IP, SNI-skip and own-address rules in `FakeIpDecisionTest`.

## [0.7.13] — 2026-12-12

### Added — per-flow observability that can prove a dial worked
- `up-connect flow=<id> uid=<pkg> route=<profile> target=<host>:<port> stage=<...> socksReply=0xNN|http ms=<n> err=<Class: msg>` for every upstream attempt (direct and proxied); `socks-greeting`, `socks-auth`, `socks-connect`, `http-connect` stages.
- `flow-close flow=<id> reason=<client-fin|client-rst|upstream-fin|upstream-rst|timeout|error|blocked|...> up=<bytes> down=<bytes> durMs=<n> firstByteMs=<n|-> head=<16 hex bytes>`; success lines capped at 3 per (uid, host), failures always kept.
- `profile-health <name> alive|dead reason=<tcp-refused|timeout|socks-auth|socks-reply 0xNN>` with the 30 s cooldown start/end.
- `matched=` now prints `route:<name>:entry:<id>`, `route:<name>:full-include`, `global-exclude:<id>` or `default-action` instead of a contradictory label.
- In-app log ring buffer raised 800 → 20 000 lines.

### Added — "Test sites" per proxy (proves where the fault is)
- Each proxy card has **Test sites**: connects to the proxy with protected sockets (outside the TUN), runs TCP/socks-greeting/socks-auth/socks-connect twice (DOMAIN target and IP target), TLS handshake and a small HTTPS request for every URL in the editable list (default google generate_204, claude.ai, chatgpt.com, x.com).
- Per-stage timing, SOCKS reply code, HTTP status and a one-line verdict; copyable into the log.

### Changed — routing no longer depends on SNI sniffing
- **Fake-IP for every routed domain** (198.18.0.0/15): every A answer for a non-DIRECT name is rewritten to a fake IP and remembered (fake ↔ name, LRU), so the route is decided from DNS alone. DIRECT/global-excluded names keep real answers; poisoned handling unchanged.
- **AAAA always answered empty NOERROR** (data plane is IPv4-only), for every zone, including DIRECT names.
- SNI/Host sniffing stays only as the fallback for flows without a domain (hardcoded IPs, DoH, cached IPs): HTTP `Host:` header for port 80 (`HttpHost`), ClientHellos split over segments and >1.4 KB (post-quantum) parse correctly, and an ECH extension (`0xFE0D`) marks the outer SNI untrusted → `ech-detected` and the flow is routed by fake-map/IP rules.
- New advanced setting "Legacy SNI-wait mode" (default OFF) restores the old hold-until-SNI behaviour for comparison. The default path now waits at most 1.5 s (`SNI_WAIT_MS`) before dialing by IP.

### Fixed — the SNI-wait path that every failing flow used
- The relay (SYN-ACK) now exists **before** the upstream dial, with one relay and one ISN per flow for its whole life; previously a second relay with a different ISN was created after connect, so uploads worked while downloads stalled (out-of-window) and the SYN was retransmitted ~1/s.
- Buffered ClientHello bytes are fully replayed after connect, and client bytes arriving during connect are queued (64 KB cap) instead of lost.
- Sinkhole-looking destinations on 443/8443/80 are held for SNI instead of being RST.

### Added — proxy loop protection
- Optional **Provider app** on each profile (app picker). The app is added to the tunnel's global exclusions and to `disallowedPackages()`, so the proxy's own upstream traffic never re-enters Hamsafar.
- `loop-suspect` is logged and the flow goes DIRECT when a flow from the provider app is routed to its own proxy; local-host profiles without a provider app show a warning.
- "Only one VpnService" claim removed from docs: it does not explain a proxy-only client failing; the loop/exclusion explanation does.

### Added — Explain for a flow
- Tap any decide/up-connect line in the log viewer → full evaluation: every global/route/include/exclude entry with its reason, the selected route and the result label.

### Tests
- New unit tests: fake-IP for all domains, AAAA-empty behaviour, ECH/oversized/split ClientHellos, HTTP Host sniffing, relay before upstream connect, data before client ACK, loop/app exclusion, `matchedLabel`, `explainDetailed`, app-only rules matching without SNI.

## [0.7.12] — 2026-12-12

### Fixed — route detail and overview screens compiled the whole rule set on every frame
`RouteDetailScreen` and `OverviewScreen` built a `TunnelRouter` (parsing every
route entry: domains, CIDRs, ports, app lists) and ran `shadowedIncludeIds()`
directly inside composition. `RouteDetailScreen` recomposes on every keystroke
and every state change, so the UI thread recompiled all rules repeatedly —
the multi-second freeze.
- Both now compute the router and shadowed set once per data change inside
  `remember(routes, globals, lanBypass, defaultAction)`.

## [0.7.11] — 2026-12-12

### Reverted — automatic "healthy proxy" fallback from 0.7.10
A route whose own proxies are all down goes back to the previous behaviour: kill
switch if set, otherwise a direct connection. The engine no longer silently
rewrites the user's route to a different profile. The 30 s profile cooldown
(`profile parked for 30s`) from 0.7.9 stays.

### Fixed — Routes screen froze for a few seconds on every open
The repository flows ran their mapping and sorting on the collecting thread —
the UI thread in Compose. `RouteRepository`, `GlobalExclusionRepository` and
`ProxyRepository` now apply `flowOn(Dispatchers.IO)`, so Room rows are converted
and sorted off the main thread before the screen renders.
- The route list now uses `itemsIndexed` instead of an `indexOfFirst` scan per row.

## [0.7.10] — 2026-12-12

### Fixed — a route with dead proxies degraded to direct instead of a working proxy
**Reverted in 0.7.11.** Kept here for history: on chain exhaustion the engine
tried any other enabled profile before going direct.

## [0.7.9] — 2026-12-12

### Fixed — a dead proxy profile stalled every new flow for 7 s
Device log showed a route whose target profile was a local SOCKS that never
answered (`failed to connect to /127.0.0.1 (port 10807) ... after 7000ms`).
Every new flow re-tried it, so each connection (and each of the 24 dial threads)
paid the full dial timeout before falling back.
- A profile whose dial fails is now parked for 30 s (`profile parked for 30s`):
  other flows skip it instead of waiting, and a successful dial clears the park.
- `all proxies failed ... (skipped N cooling-down)` makes the skip visible in the log.

## [0.7.8] — 2026-12-11

### Added — dark mode
- Full Material 3 palette (`HamsafarTheme`): the UI now follows the system light/dark
  switch, with Android 12+ dynamic (wallpaper) colors and neutral defaults below that.
- Dark variants for the latency chips (green/yellow/red/gray were tuned for light
  surfaces only), so ping results stay readable on a dark background.

## [0.7.7] — 2026-12-11

### Fixed — domain-scoped routes never matched on real-IP destinations
Device log (v0.7.6) showed `claude.ai` resolving to its real IP (`160.79.104.10`), then
`decide ... domain=- src=none` and `Direct route=@default matched=full-include`: the SNI was
never read, so a second route keyed on `claude.ai` / `chatgpt.com` could not match and the
full-include route claimed the flow.
- The engine now sniffs the TLS ClientHello for **any** flow whose destination IP has no
  fake-map name, on ports 443/8443, when the router reports that a domain-scoped include
  could apply (`TunnelRouter.needsSni`). The route is then decided by the SNI host
  (`decide host ... src=sni`).
- Non-TLS traffic (or a ClientHello without SNI) is no longer RST on this path: it falls
  back to routing by destination IP (`decide by-ip ...`). Sinkhole flows keep the old
  behaviour.
- A fake-pool destination with no live map (map cleared by an engine restart) is reset
  at once (`stale fake ... (RST)`) instead of burning the 7 s dial timeout on 198.18.x.x.
- `write queue full, dropping packet` is rate-limited to one line per second; the flood
  buried the useful log lines.

## [0.7.6] — 2026-12-11

### Fixed — YouTube / x.com / WhatsApp still failed on ROUTED DNS mode
Device log (v0.7.5) showed `dnsMode=ROUTED`: every blocked name came back from the
upstream resolver as `10.10.34.36` (and as `2001:4188:2:600:10:10:34:36` for AAAA), so apps
connected to the sinkhole, the fake-IP map was never populated (`fake=0`), and each flow
depended on SNI recovery.
- ROUTED mode now rewrites **poisoned** answers instead of handing them to the app:
  A → fake IP from the 198.18.0.0/15 pool (domain known at connect time, logged as
  `[poisoned->fake]`), AAAA → empty NOERROR (`[poisoned->empty]`). Real answers pass
  through untouched.
- Poisons are also detected in IPv6 answers: an AAAA that embeds the sinkhole IPv4
  (as hex low-32 or as the ISP's decimal-group form `...:10:10:34:36`) counts as poisoned.
- `open TCP proxy` / `direct` log lines now include the dial **target**, and `matched=`
  shows `full-include` for full-include routes instead of `default`.

### Tests
- IPv6 sinkhole detection, embedded-IPv4 candidates, poisoned-AAAA classification.

## [0.7.5] — 2026-12-11

### Fixed — blocked domains (YouTube, x.com, WhatsApp, Facebook) could never load
- **Sinkhole IP was treated as a LAN address.** The ISP answers every blocked domain with
  `10.10.34.36`; the generated LAN bypass (10.0.0.0/8) matched that flow and sent it DIRECT
  before any domain logic, and the direct dial then re-resolved the name to the same dead IP.
  IP-based conditions (LAN bypass, per-IP rules) no longer apply to destinations inside the
  suspect sinkhole ranges; those flows are decided by app + domain only. The ranges are
  configurable (Settings, default `10.10.34.0/24`).
- **SNI-recovered hosts stayed DIRECT.** When the decision is DIRECT but the destination is a
  sinkhole, the flow is never dialed; with the new "Poisoned DNS: fall back to first proxy"
  setting (default ON) it goes through the first enabled proxy using the domain as the target.
- **Poisoned answers on direct dials** (a public name answered with a private address) trigger
  the same fallback and log `poison-fallback` instead of hanging 15 s.

### Changed
- TUN address moved to `172.19.0.1/24`, fake DNS to `172.19.0.2` — out of 10.0.0.0/8 (v0.7.14 moved them again to `192.0.2.1`/`192.0.2.2`, RFC 5737 TEST-NET-1, outside every LAN-bypass range), so the
  LAN bypass can never touch tunnel internals or the sinkhole again.
- Direct/proxy dial timeout 15 s → 7 s, with the target and reason in the log.
- **Block QUIC (UDP 443)** setting, default ON: QUIC is dropped so Chrome/YouTube fall back to
  TCP quickly (UDP-over-proxy is not implemented).

### Added — DNS
- Private DNS (DoT to the fake resolver, e.g. `:853`) is answered with an immediate RST so
  Android falls back to plain DNS without delay; DNS over TCP/53 to the fake resolver is
  answered in-process.
- AAAA queries get an empty NOERROR (IPv4-only data plane).
- Diagnostics: `dns-ans` for every query with a `[fake|real|poisoned|forwarded]` tag,
  `dns-fail` for malformed queries, enriched `decide` lines (domain, source, matched rule,
  poisoned flag), counters every 30 s, settings changes logged when they arrive, and a
  **DNS self-test** button (Settings → Diagnostics).

### Tests
- New pure-JVM tests: sinkhole detection, poisoned-answer rules, and routing precedence
  (sinkhole destination + known domain must not be Direct via LAN bypass; real LAN addresses
  still bypassed).

## [0.6.0] — 2026-12-11

### Added — full-include routes ("everything else")
- New `fullInclude` flag on routes (DB v5, `ALTER TABLE ... ADD COLUMN`, existing routes unchanged).
  A full-include route claims **every flow no other route claimed**, wherever it sits in the list —
  specific routes are always evaluated first, so a full-include route can never shadow a specific
  one. Its own include entries are ignored; its own excludes still carve flows out.
- A built-in **`@default` DIRECT route with full-include is created on first launch** of this
  version (same pattern as the existing DIRECT/BLOCK containers, and deletable like them).
  The "everything else" path is now a named route instead of falling through to the global
  default action in Settings.
- Togglable from the route detail screen ("Full include"); the route list shows the marker, and
  the routing overview lists full-include routes with their own scope.
- Priority is unchanged for specific routes: first match wins, disjoint routes still run in
  parallel.

## [0.5.0] — 2026-12-11

### Fixed — tunnel still carried no traffic ("you're offline")
- **Direct dials were poisoned by our own fake DNS.** While the VPN owns the default network the
  system resolver returns 198.18.x.x placeholders, so every hostname the engine dialed (DIRECT
  routes, proxy servers given by name, the UDP relay) landed on a placeholder that does not exist on
  the real network — connections hung or failed, apps reported offline. All lookups in the data
  plane now go through `HostResolver`: real DNS over protected UDP sockets (8.8.8.8, 1.1.1.1,
  9.9.9.9), 10-minute cache, fake-pool answers always rejected, system resolver only as a last
  resort and never for 198.18/15 answers.
- Proxy ping resolves through the same protected resolver instead of the fake system resolver.

### Added — local SOCKS5 proxy on 127.0.0.1:10800
- The app now also listens on loopback port **10800** (SOCKS5, no auth) whenever the VPN is
  running. Connections arriving there are routed through the same route table and proxies as
  tunnelled flows — useful for apps that bypass the TUN path or for adb-forwarded tooling.
  CONNECT only; BIND/UDP ASSOCIATE are refused per RFC 1928.

### Tests
- `HostResolverTest` (fake UDP DNS server: resolve, cache, A/AAAA parsing, fake-pool rejection)
  and `Socks5ServerTest` (byte relay, refused dial, bad command) — 102 domain tests.

## [0.4.1] — 2026-12-11

### Fixed — tunnel carried no traffic
- **Every packet the engine wrote back to the app had an invalid TCP/UDP checksum.** The
  pseudo-header was built by summing the IP address *bytes* instead of 16-bit words, so the kernel
  silently dropped every SYN-ACK, data and UDP datagram the tunnel produced: apps saw a dead
  connection while proxy ping stayed green. Fixed in `IpPacket.transportChecksum()`; the test helper
  duplicated the same bug and is now independent, plus fixed-value RFC 1071 vectors guard it.
- **Selected apps showed as a bare count** ("N apps") instead of their names. Entry summaries and
  the entry editor now resolve package names to app labels (falling back to the package name for
  uninstalled apps).

### Changed — rules are now called routes, everywhere
- UI text (en/fa), resource keys, Kotlin types (`RouteEntry`, `RoutesScreen`, `RouteDetailScreen`,
  `Screen.Routes`), DAO methods and the database tables (`routes`, `route_entries`).
- Database v4: `ALTER TABLE ... RENAME` — every existing proxy, route and entry is preserved.
- **Priority is still there** (drag to reorder): it only matters when one connection matches more
  than one route; disjoint routes run independently in parallel.

## [0.4.0] — 2026-12-11

### Changed — rules first
- **Routing is now rule-first, not proxy-first.** The old model hung include/exclude lists on each
  proxy, which made the lists impossible to reason about and made every proxy appear to own every
  rule (see Fixed). Now there is a **Rules** tab: each rule has a name, a list of addresses/apps it
  matches (include), exclusions, and the **proxy it sends traffic through** (or DIRECT/BLOCK).
  Rules are checked top to bottom; the first matching rule decides. Several rules may share one
  proxy. The **Proxies** tab only manages connections (add/edit/enable/ping).
- Database v3: routes become standalone rules (name + target proxy). Existing proxies, rules and
  every include/exclude entry are preserved; deleting a proxy deletes the rules that target it.

### Fixed
- **Every proxy showed the same rules.** `RouteEntity.toDomain()` filtered entries by list type
  only, never by route id, so each route displayed every other route's entries. Entries are now
  matched to their own rule.

## [0.3.1] — 2026-12-11

### Fixed
- **Tunnel carried no traffic in fake-IP mode.** DIRECT flows (and UDP datagrams) were dialed to
  the 198.18.x.x placeholder address instead of the real host, so every connection the engine did
  not send through a proxy was reset. Direct dialing and UDP now resolve the placeholder back to
  the domain first. This was why every site and app failed while ping stayed green.
- **Rules were unreachable from a proxy.** The proxy detail screen closed itself before Room's
  first emission (it read an empty route list and called `onBack()` immediately). It now shows a
  spinner until the list arrives; a proxy without a route row gets one created on the spot.
- Route rows are self-healed: every proxy gets its route, and the built-in DIRECT/BLOCK routes are
  always inserted, so an old or partially migrated database no longer hides rule lists.

### Added
- Back button: one press goes back one screen; on Home a second press within 2 s exits
  (first press only shows a hint).
- Hint on loopback proxies: exclude the app that provides the local proxy (e.g. V2rayNG), otherwise
  its own uplink traffic loops back into the proxy.

### Notes
- Upgrades install over the existing app: same `applicationId`, same release keystore, higher
  `versionCode`. No uninstall, no data loss.

## [0.3.0] — unreleased

### Changed — routing model
- Rules now live **inside each proxy**: every proxy has an Include list and an Exclude list.
  The separate "Routing rules" screen is gone; navigation is Proxies → Proxy detail.
- Built-in, non-deletable `DIRECT` and `BLOCK` pseudo-proxies with the same rule editor.
- Evaluation: global exclusions → proxies in priority order (first match wins) → default
  action. Include AND-matches inside an entry, OR across entries; **exclude always beats
  include**.
- Priority is the proxy list order; drag to reorder.
- Shadow warnings: include entries fully covered by a higher-priority proxy are marked in the
  UI and in the rule overview.
- Per-connection decision log line `decide <ip:port> -> <decision> route=<id> rule=<entryId>`.

### Added
- **Exclude entries** per proxy: IP with optional port, CIDR with optional port range, domains
  (exact / suffix / keyword), app packages, strict parsing with inline errors and multi-line
  paste (one entry per line), normalized display.
- **Global exclusions** screen, independent of proxies: apps (via `addDisallowedApplication`,
  unified with provider apps), IP/CIDR/domain with ports. **Bypass LAN / private ranges**
  toggle (default ON) with the exact generated ranges listed.
- **Ping / latency**: reachability (TCP connect, median of 3) and latency through the proxy
  (handshake + small HTTP request, median of 3), colored chips, per-proxy and "Ping all"
  (max 3 concurrent, 5 s timeout, cancelled with the screen), optional sort by latency and
  auto-ping on list open (default OFF). Works with the VPN on and off.
- **Rule overview** screen: every effective rule in evaluation order, with shadow marks.
- **App picker fix**: `QUERY_ALL_PACKAGES` in the manifest — Android 11+ package visibility was
  why only Samsung's own apps were listed. Full list with "show system apps" toggle, search,
  multi-select, selected-first, manual package entry, off-main-thread load with icon cache.
- **Permissions check** flow (first run and from settings): detects a truncated app list by
  comparing PackageManager query counts, requests the OEM installed-apps permission
  (`com.android.permission.GET_INSTALLED_APPS`) where it exists (MIUI/HyperOS), opens the app's
  system settings page with instructions, and covers VPN consent, Android 13+ notifications and
  optional battery-optimization exemption. Nothing is blocked when declined.
- Diagnostics log on picker load: total apps, counts after each filter, QUERY_ALL_PACKAGES state.
- JSON export/import: schema v2; v1 exports are still imported and run through the migration.

### Migration
- Existing profiles and rules are migrated on first launch and on import: "proxy X" rules move
  into proxy X's Include list preserving order, DIRECT/BLOCK rules move to the pseudo-proxies,
  provider apps move into the global app exclusions. The migration is a pure Kotlin function
  with unit tests. **Export a backup before upgrading.**

### Docs
- Architecture: new routing model, semantics, global-exclusions split (apps vs IP/domain),
  migration, ping design.
- README (en/fa) rewritten; device-test checklist extended with migration, include/exclude,
  global exclusions, ping and permission cases.

## [0.2.0] — 2026-12-11

- M0–M6: architecture, Gradle skeleton + CI, data layer + rule engine, VPN data plane,
  Compose UI, i18n/lint polish, docs + release tooling. First signed release.
