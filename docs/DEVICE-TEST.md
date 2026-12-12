# Device test checklist

CI proves the app compiles, passes lint and unit tests. It does not prove the tunnel works.
Run this list on a physical device before calling a build usable. Record Android version, device
model, and proxy type (SOCKS5 / HTTP CONNECT) for each run.

**Before anything: export a backup from the currently installed version** (Settings → Export).
The v0.2.x → v0.3.0 migration is unit-tested but has never run on a device.

## 0. Setup

- [ ] Install the APK (`adb install -r hamsafar-debug.apk`) **over** the existing v0.2.x install
      (do not uninstall — migration must be tested on real data).
- [ ] Have a reachable proxy: `ssh -D 1080 -N user@host` (SOCKS5) or an HTTP CONNECT proxy.
- [ ] For SOCKS5 from the phone itself, a reachable LAN IP works; `127.0.0.1` refers to the phone.

## 1. Migration from v0.2.x

- [ ] Open the app: all old proxy profiles are present with host/port/credentials intact.
- [ ] Every old "proxy X" rule is now an include entry of proxy X, in the same relative order.
- [ ] Old DIRECT rules are on the DIRECT pseudo-proxy; old BLOCK rules on BLOCK.
- [ ] Provider apps appear under Global exclusions → apps.
- [ ] Export again, uninstall, reinstall, import the **old v0.2 export**: same result (v1 import).
- [ ] Import a v0.3 export: round-trips without loss.

## 2. Connect / disconnect

- [ ] First connect shows the system VPN permission dialog; deny → app shows the permission message
      and stays idle.
- [ ] Grant → notification appears (foreground service), state becomes "connected", flow count moves.
- [ ] Disconnect → state idle, notification gone, `adb shell dumpsys connectivity | grep VPN` shows
      nothing owned by `hamsafar.app`.

## 2b. Back button

- [ ] On any inner screen (Proxies, Proxy detail, Settings, …) one back press returns to the
      previous screen — the app stays open.
- [ ] On Home the first back press shows "Press back again to exit"; a second press within two
      seconds closes the app. Waiting longer than two seconds resets the warning.

## 2c. Local proxy provider (V2rayNG in "only proxy" mode)

Setup: V2rayNG connected to a working config with the local SOCKS port listening (default
`127.0.0.1:10808`); Hamsafar connects to that local SOCKS5 port.

- [ ] Add V2rayNG (`com.v2ray.ang`) to **Global exclusions**. Without it the provider's own
      uplink traffic is pulled back into the tunnel and loops.
- [ ] Default action DIRECT: browsing works even with no include rules (direct dial resolves the
      fake-IP placeholder back to the domain — this was the 0.3.0 "tunnel opens nothing" bug).
- [ ] In the local proxy's Include list, add an entry with no conditions (a catch-all): with
      V2rayNG excluded, sites open through the proxy and `curl ifconfig.me` shows the proxy's
      exit IP. The rule row is labelled as catch-all.
- [ ] `adb logcat | grep decide` shows `route=<proxy id>` for browser flows and `route=@lan`/
      exclusions for V2rayNG's own flows.

## 3. Permissions check + app picker (Samsung)

- [ ] Permissions screen reports the full app list is visible; count roughly matches
      `adb shell pm list packages | wc -l`.
- [ ] App picker lists **all** apps (not just Samsung ones), sorted, with icons; "show system
      apps" adds the rest; search matches name and package; multi-select works; selected shown
      first; scrolling is smooth.
- [ ] Manual package entry accepts a valid package and rejects a fake one with an error.
- [ ] Picker diagnostics line appears in logcat: number of apps before/after filters and the
      QUERY_ALL_PACKAGES state.
- [ ] On a Xiaomi/HyperOS device (if available): empty/short list triggers the OEM-permission
      help card; granting `GET_INSTALLED_APPS` fixes it; declining leaves manual entry usable.
- [ ] Work-profile / Secure Folder apps do not crash the picker.

## 4. Per-proxy include / exclude

- [ ] Proxy A with include domain `.example.com`, default DIRECT: only that domain goes through A.
- [ ] Same proxy, exclude `example.com` — the flow skips A and follows the default route.
- [ ] Exclude an IP with port `1.2.3.4:443` → that connection bypasses the proxy; other ports to
      the same IP do not.
- [ ] Exclude a CIDR port range `10.0.0.0/8:1-1024`.
- [ ] Two proxies, A above B: overlapping include is won by A; B's fully-shadowed include shows the
      shadow warning; removing A's entry makes B win.
- [ ] Drag to reorder changes which proxy wins immediately.
- [ ] DIRECT pseudo-proxy include for a browser package → that browser bypasses all proxies.
- [ ] BLOCK pseudo-proxy include for a domain → connections to it time out.
- [ ] Pasting 5 domains in one field creates 5 entries; invalid line shows an inline error and
      nothing is saved.

## 5. Global exclusions

- [ ] Add an app to Global exclusions → its traffic bypasses the tunnel entirely (check
      `dumpsys connectivity` / effective UID list) and the app asks for a reconnect.
- [ ] Add IP `1.2.3.4:443` globally → direct while everything else is proxied.
- [ ] Add a domain globally → direct, including when the domain was learned via fake-DNS.
- [ ] LAN bypass ON: `curl http://192.168.1.1` (router) works while the default action is a proxy;
      turn it OFF → the same request goes through the proxy and fails.
- [ ] Global exclusion beats a proxy include for the same target.

## 6. DNS (no leak)

- [ ] `https://dnsleaktest.com` extended test while connected: only the proxy's resolver (or none)
      appears; never the mobile-carrier resolver.
- [ ] Open a fresh domain not previously visited: it resolves and the SOCKS5 server log shows
      `ATYP_DOMAIN` with the hostname (not an IP).
- [ ] With default route = DIRECT, DNS follows the system path and the fake-IP pool is bypassed.

## 7. Ping / latency

- [ ] Per-proxy Ping shows a colored chip with a millisecond value; "Ping all" runs several at once
      (max 3 concurrently, noticeably).
- [ ] Wrong password → chip is red and says auth failed; closed port → "refused"; unroutable host →
      "timeout" after ~5 s.
- [ ] With VPN connected, pings still work and do not loop through the tunnel (proxy log shows no
      connection from the phone to itself).
- [ ] `127.0.0.1` proxy: reachability ~0 ms with the localhost note visible.
- [ ] Sort by latency reorders cards; auto-ping setting (default OFF) triggers on list open.
- [ ] Closing the list cancels in-flight pings.

## 8. Logs: "why did this connection go there?"

- [ ] `adb logcat | grep decide` shows one line per new flow with decision, route id and rule id.
- [ ] Rule overview screen lists the rules in the same order the router applied them.

## 9. Stability

- [ ] Leave it connected 30+ minutes with background apps; flow count returns to ~0, memory stable
      in `adb shell dumpsys meminfo hamsafar.app` (no growth trend).
- [ ] Toggle Wi-Fi ↔ mobile data while connected: engine recovers, new flows succeed (old ones may
      fail — note it).
- [ ] Screen off / Doze: tunnel survives (foreground service), notification persists.
- [ ] Force-stop the app: VPN disconnects, no orphaned notification.

## 10. Localization

- [ ] System language = فارسی: every screen is Persian and RTL, no clipped labels.
- [ ] System language = English: same screens in English, LTR.
- [ ] Validation errors (empty name/host, bad port, bad CIDR) appear in the system language after a
      language switch + app restart.


## 11. v0.7.5 — blocked sites on a filtered network

Preconditions: Private DNS = Automatic, system resolver = the ISP router, log cleared while
connected, Settings → Diagnostics → DNS self-test available.

- [ ] Tunnel up log shows `tunnel up: 192.0.2.1, fake dns 192.0.2.2` and
      `sinkhole=10.10.34.0/24 blockQuic=true`.
- [ ] **DNS self-test** lists youtube.com / x.com / whatsapp.com / google.com / telegram.org
      with a label each; on this network the blocked names should show `suspect sinkhole` or
      `fake-IP`, and the HTTPS line reports HTTP 204.
- [ ] Log has `dns-ans <name> ... [fake]` for every name an app asks for (no silent gaps).
- [ ] YouTube app opens, plays a video; log shows `decide ... domain=www.youtube.com
      src=fake-map ... -> Proxy`, no `direct dial failed` to 10.10.34.x.
- [ ] YouTube in Chrome plays.
- [ ] x.com loads in Chrome and in the app.
- [ ] WhatsApp messages send/receive; Facebook app loads the feed.
- [ ] A direct-only site (e.g. a local news site) still opens without the proxy.
- [ ] Telegram still works (regression).
- [ ] Private DNS tab: no repeated `drop non-dns traffic to fake dns`; a `dns-fastfail` line
      at most.
- [ ] A LAN device (router admin page, NAS) is still reachable **outside** the tunnel
      (LAN bypass works for real 10.x/192.168.x addresses).
- [ ] After ~5 minutes, `stats ...` lines appear every 30 s with plausible counters.

## 12. v0.7.13 — routing mechanism, proxy self-test, loop check

Preconditions: tunnel up, **Legacy SNI-wait mode = OFF** (Settings). Copy the tunnel log
before and after each site; the new lines are what matter.

- [ ] **AAAA behaviour:** log shows `dns-ans <name> t=28 -> - [aaaa->empty]` for AAAA
      queries and **no** `-> 2600:... [real]` lines. Browser loads without IPv6 stall.
- [ ] **google.com / pornhub.com** (Route 1, MahsaNG): log shows `decide ... domain=... src=fake-map`
      → `up-connect flow=<id> ... stage=ok`, then traffic; `flow-close ... up>0 down>0`.
      If `up>0 down=0 firstByteMs=-` recurs, capture the `head=` bytes.
- [ ] **claude.ai / chatgpt.com** (Route 2, V2rayNG): `decide host claude.ai ... -> Proxy(V2rayNG)
      matched=route:Route2:entry:<id>` followed by `up-connect ... stage=ok` for that flow id.
- [ ] **x.com, YouTube, Instagram, Telegram:** still open (regression); matched labels name
      the entry, and Direct lines read `matched=default-action` (never `full-include`).
- [ ] **Test sites per proxy:** Proxies → each proxy → **Test sites**. Record per-site verdict,
      SOCKS reply code and HTTP status. Pass = TLS handshake + HTTPS request through the proxy
      with protected sockets (outside the TUN).
- [ ] **Separating the fault:** if Test sites passes but the TUN traffic above fails, the bug
      is in Hamsafar's TUN/SNI/relay path — send both outputs. If Test sites fails, the proxy
      or its config is the cause.
- [ ] **Loop check:** set the proxy's **Provider app** (v2rayNG + MahsaNG apps) on its profile.
      The provider app restarts/connects normally; log shows its flows as
      `app-excluded ... -> direct`, never `loop-suspect`, and no repeated
      `open TCP proxy <same profile> target=<its own uplink IP>`.
- [ ] **Explain:** in the log viewer, tap a `decide`/`up-connect` line for
      `com.openai.chatgpt` → evaluation lists every route entry with its reason and the
      selected route. If no entry names the app or its domains, ChatGPT correctly goes
      `default-action` until a rule is added.
- [ ] **ECH note:** known limitation — with ECH the outer SNI is a public name and routing
      falls back to fake-map/IP rules; watch for `ech-detected` lines.
- [ ] Log lines to send back: `up-connect`, `flow-close`, `profile-health`, `ech-detected`,
      `loop-suspect`, `decide ... matched=...`, and the Test sites report.

## 13. v0.7.14 — load, streaming, window scaling

- [ ] Large download through the tunnel (e.g. a 50-100 MB file or a Play Store app update): it completes, and the 30 s stats lines show `txqFull=0` (or near zero) and no `reason=retransmit-limit` lines. Some `retx=` is normal on a lossy path.
- [ ] ChatGPT streaming reply for 60 s: the reply streams to the end; no `ws.chatgpt.com ... reason=retransmit-limit` in the log.
- [ ] Claude chat: `dns-ans claude.ai ... [fake]` (not `[real]`), the flow dials without `sni wait timeout`, and the proxy receives the **domain** target (`open TCP ... wnd=... scale=...`, `up-connect ... target=claude.ai:443`).
- [ ] WhatsApp media (photo/video) uploads and downloads: `flow-close` for the media flow ends with `client-fin`/`upstream-fin`, not `retransmit-limit`.
- [ ] Speed test of a big file: reported throughput is in the same class as v0.7.13 or better; `kbpsDown` in the stats line roughly matches.
- [ ] No `172.19.0.x` in `decide`/`matched=` lines: the tunnel's own addresses are `192.0.2.1`/`192.0.2.2` and unspecified flows show `tunnel-own-address` when they hit them.
- [ ] `quic block` lines show `uid=<n> (<package>)` when the uid is resolvable.

Send back: the 30 s stats lines, every `reason=retransmit-limit` or queue-full line, and one `open TCP ... wnd scale` line per proxy.

## 14. v0.7.15 — route isolation, freeze fix, ui-stall

### Freeze re-test (the point of the watchdog)
- [ ] Open **Routes**, open any route's page, open **Global exclusions**, and open the **app picker** repeatedly, including while the tunnel is running. All should open without a visible multi-second freeze.
- [ ] In the log: every open shows `screen-open name=routes|route|globals ms=<n>`. Any freeze shows `ui-stall ms=<n> screen=<name> stack=<top frames>` — send those lines back verbatim; the stack names the culprit.
- [ ] Entry lists show package names briefly, then readable app labels (labels resolve off the main thread). Entries in the two lists keep showing the same enabled/disabled state across recomposition (stable keys).

### Isolation off (default) = v0.7.14 behaviour
- [ ] With **Auto-isolate** OFF and no "Exclude routes…" selections: routing is identical to v0.7.14. A profile saved by v0.7.14 loads unchanged (DB migration 7→8 only adds the empty `excludedRouteIds` column).
- [ ] `decide` lines have **no** `skipped=` marker.

### Isolation on
- [ ] On a route page, **Exclude routes…** lists the other routes (not DIRECT/BLOCK); the counter shows the selected count and the names line under it.
- [ ] With route W (higher priority) excluding route X, and an app/domain included by both W and X: the flow's `decide` line shows `skipped=route:X:excluded-by-route:W` and the flow goes to the next matching route (or DIRECT/default) — never to X from W's claim. Check the same for a domain (owned by both) and an app.
- [ ] Edit route X (add a domain) **without touching W**: that domain is now also carved out of W (live reference, not a copy). Revert the edit and confirm W claims it again.
- [ ] **Auto-isolate ON**: the same app/domain in two routes goes only to the higher route; a second test with routes swapped reverses the winner. Turn it OFF and confirm first-match-wins order is back.
- [ ] Full-include leak: route A includes `leak.example` and also *excludes* it; route B is full-include. Flow to `leak.example` must end up DIRECT/default (not B), with `skipped=route:B:excluded-by-route:A` in the `decide` line.
- [ ] Mutual exclusion: A excludes B, B excludes A; an item included by both matches neither (falls through), and A's page shows the cycle hint (`route_shared_cycle`). No hang — the app stays responsive.
- [ ] A route page with items shared with another route shows the shared-items hint with the right count; a route with no shared items shows nothing.

### Regression spot-checks
- [ ] Screening/connection behaviour unchanged with isolation off: Claude/ChatGPT via proxy, WhatsApp media, large download (`txqFull=0`, no `reason=retransmit-limit`).
- [ ] Export/import (if present) round-trips `excludedRouteIds` and the Auto-isolate setting; importing a v0.7.14 export into this build does not crash and leaves both off.

Send back: any `ui-stall`/`screen-open` lines, the `decide … skipped=…` lines, and one screenshot of a route page showing the shared-items hint.
