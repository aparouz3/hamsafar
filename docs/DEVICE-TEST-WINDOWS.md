# Shahrah for Windows — device test checklist (Stage 1)

Run on a **physical PC** (Windows 10 1809+ or 11, x64). Keep the machine
recoverable: before starting, note the output of `ipconfig /all` and
`route print -4`.

Before every test, save:
- `ipconfig /all > before.txt`
- `route print -4 > route-before.txt`

After disconnecting:
- `ipconfig /all > after.txt`
- `route print -4 > route-after.txt`
- `Shahrah.exe --selftest > selftest.txt`

## 0. Install
1. Install the MSI (or unzip the portable ZIP and run `Shahrah.exe`).
2. Launch. Expected: one SmartScreen warning ("More info → Run anyway"), window opens.
3. **Self-test** tab → Run. Every check prints PASS/FAIL. Save the text.
4. `Shahrah.exe --selftest` from a terminal: same output, exit code 0 when all pass.

## 1. System proxy mode (no admin)
1. Settings → capture mode `System proxy`, port default 10800.
2. Start a local SOCKS5/HTTP proxy (v2rayN/Hiddify/Clash in proxy-only mode), add it in Proxies, ping it.
3. Routes: add a route for a test domain to that proxy.
4. Connect. Expected status shows `system_proxy`, system Settings → Proxy shows `127.0.0.1:10800`.
5. Browser: open the routed domain, then an unrouted one (should go DIRECT).
6. Disconnect. System proxy must return to exactly what it was before.
7. Kill the app with Task Manager **while connected**, relaunch, run `--repair`.
   System proxy must be restored.

## 2. TUN mode
1. Settings → capture mode `TUN`, connect. Accept UAC. A `Shahrah` adapter appears
   (`Get-NetAdapter`), address `x.x.x.1/24` from the candidate list.
2. `route print -4`: two `/1` routes via the Shahrah interface, metric 5; the
   original default route still present.
3. Browser with a routed domain through a proxy; a direct rule still works.
4. A **non-proxy-aware** app (any raw-socket tool, e.g. `curl`): it must also be
   routed — this is what TUN mode adds over system-proxy mode.
5. Process rule: route `exe:chrome.exe` to proxy A, everything else DIRECT.
   `decide` log lines must show `app=exe:chrome.exe`.
6. Provider app: set v2rayN as the proxy's provider app; its own uplink must be
   `skipped=`/DIRECT (no `loop-suspect` storm).

## 3. DNS
1. With TUN connected, `nslookup example.com` → answer from the fake DNS address.
2. Visit a site by domain that has a domain rule — rule must match (fake-IP keeps the name).
3. DNS leak: https://dnsleaktest.com — no ISP resolver answers while connected.
4. IPv6: https://test-ipv6.com — IPv6 should fail under `DROP` policy.
5. Disconnect, `ipconfig /all`: DNS servers back to the previous values.

## 4. Lifecycle
1. Sleep/resume with the tunnel connected: traffic must resume (or the watchdog
   disconnects cleanly). Watch for `net-change` lines.
2. Switch Wi-Fi networks: same.
3. Kill the engine (Task Manager → end Shahrah) with kill switch OFF: routes must
   be cleaned on next start; with kill switch ON: traffic must be dead, not leaked,
   and `--repair` fixes it.
4. Crash test: end the process **while connected**, then run `Shahrah.exe --repair`.
   Expected: system proxy, DNS and routes all restored; `journal-recovered` logged.

## 5. Cleanliness checks (must all pass)
- `route-after.txt` has no `0.0.0.0/1`, `128.0.0.0/1` via a Shahrah interface.
- No `Shahrah` adapter with a static address left behind (it may remain as an
  adapter; it must have no static address and no DNS pin).
- `ipconfig /all` DNS servers identical before/after.
- System proxy identical before/after.
- Machine can browse immediately after disconnect.

## What to send back
1. The diagnostics ZIP (Logs → Export diagnostics ZIP) after a TUN session and
   after a `--repair`.
2. `selftest.txt`.
3. `before.txt`, `after.txt`, `route-before.txt`, `route-after.txt`,
   `route print -6` before/after.
4. Any log line containing `fail`, `protect`, `wintun`, `journal`, `loop-suspect`,
   `net-change`.
