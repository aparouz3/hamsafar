# Device test checklist

CI proves the app compiles, passes lint and unit tests. It does not prove the tunnel works.
Run this list on a physical device before calling a build usable. Record Android version, device
model, and proxy type (SOCKS5 / HTTP CONNECT) for each run.

## 0. Setup

- [ ] Install the APK (`adb install hamsafar-debug.apk`).
- [ ] Have a reachable proxy: `ssh -D 1080 -N user@host` (SOCKS5) or an HTTP CONNECT proxy.
- [ ] For SOCKS5 from the phone itself, a reachable LAN IP works; `127.0.0.1` refers to the phone.

## 1. Connect / disconnect

- [ ] First connect shows the system VPN permission dialog; deny → app shows the permission message
      and stays idle.
- [ ] Grant → notification appears (foreground service), state becomes "connected", flow count moves.
- [ ] Disconnect → state idle, notification gone, `adb shell dumpsys connectivity | grep VPN` shows
      nothing owned by `hamsafar.app`.

## 2. Proxy routing

- [ ] Add SOCKS5 proxy (host/port), default route = Proxy → open `https://ipinfo.io` in a browser:
      the IP is the proxy's, not the carrier's.
- [ ] Add HTTP CONNECT proxy with Basic auth → same check; wrong password → flows fail, app must not
      leak (no direct fallback when kill-switch is on).
- [ ] Proxy host down: with kill-switch ON traffic stops; with it OFF traffic follows the default
      route — verify no leak by observing the IP.

## 3. DNS (no leak)

- [ ] `https://dnsleaktest.com` extended test while connected: only the proxy's resolver (or none)
      appears; never the mobile-carrier resolver.
- [ ] Open a fresh domain not previously visited: it resolves and the SOCKS5 server log shows
      `ATYP_DOMAIN` with the hostname (not an IP).
- [ ] With default route = DIRECT, DNS follows the system path and the fake-IP pool is bypassed.

## 4. Rules

- [ ] Domain rule `*.example.com` → Proxy, everything else DIRECT: only that traffic goes through
      the proxy (check the proxy server's connection log).
- [ ] IP/CIDR rule `203.0.113.0/24` → BLOCK: `curl` to that range times out; other traffic unaffected.
- [ ] Port rule `:443` → Proxy, default DIRECT: HTTPS goes via proxy, plain HTTP does not.
- [ ] Per-app rule for a browser → Proxy while default = DIRECT: only that browser's traffic is
      proxied. Repeat on Android 10+ only (older = UID unknown, rule should not match).
- [ ] Rule priority: two overlapping rules — the higher one wins consistently.
- [ ] Deleting an in-use proxy is refused with a message; after removing the rule it deletes.

## 5. Stability

- [ ] Leave it connected 30+ minutes with background apps; flow count returns to ~0, memory stable
      in `adb shell dumpsys meminfo hamsafar.app` (no growth trend).
- [ ] Toggle Wi-Fi ↔ mobile data while connected: engine recovers, new flows succeed (old ones may
      fail — note it).
- [ ] Screen off / Doze: tunnel survives (foreground service), notification persists.
- [ ] Force-stop the app: VPN disconnects, no orphaned notification.

## 6. Localization

- [ ] System language = فارسی: every screen is Persian and RTL, no clipped labels.
- [ ] System language = English: same screens in English, LTR.
- [ ] Validation errors (empty name/host, bad port) appear in the system language after a language
      switch + app restart.
