# Shahrah for Windows — architecture (Stage 1)

Status: **preview 0.1.0**, built and packaged in CI on `windows-latest`.
Nothing in this document has been executed on a real Windows machine: the
authoritative test is the checklist in `docs/DEVICE-TEST-WINDOWS.md`, run by a
human on a physical PC. Claims below are design facts; runtime facts are marked
*unverified on hardware*.

## Modules

| Module | Platform | Contents |
|---|---|---|
| `:domain` | pure JVM | rule model, `TunnelRouter`, `FakeDns`, DNS codec, `net/` (IpPacket, TcpRelay, Socks5, HttpConnect, TlsSni, HostResolver), `localsocks/`, `ExportImport`, `BackupCodec` |
| `:engine` | pure JVM | `TunnelEngine` (userspace TCP/UDP/ICMP, SNI wait, flow budget), `RoutingSnapshot`, `TunnelLog`, `PacketDevice`/`SocketProtector`/`FlowOwnerResolver` abstractions, `win/TunnelSubnet`, `win/RouteJournal`, `win/SystemProxySpec` |
| `:app` | Android | Compose UI, Room, `VpnService`, adapters: `FdPacketDevice`, `VpnServiceSocketProtector`, `AndroidFlowOwnerResolver` |
| `:desktop` | Windows | Compose Desktop UI, Win32 integration (`win/`), packaging |

The Android data plane was moved to `:engine` mechanically: `TunnelEngine`'s
constructor takes a `PacketDevice` instead of `FileInputStream`/`FileOutputStream`,
a `SocketProtector` instead of two lambdas, and a `FlowOwnerResolver` instead of
`uidLookup`/`packageLookup`. Android behaviour is unchanged; the same engine
bytes drive both platforms.

## Capture modes

### System proxy mode (no admin)
- One loopback listener serves **both** SOCKS5 and HTTP (CONNECT and plain):
  the first byte decides (`0x05` = SOCKS5, otherwise HTTP). One port is enough
  because WinINet accepts a single `host:port` string.
- The listener routes through `TunnelEngine.openUpstream(host, port, owner)`, so
  the same `TunnelRouter` decides DIRECT / proxy / BLOCK. The owner comes from
  `WindowsFlowOwnerResolver` (loopback TCP row of the client's local port).
- The system proxy is written to
  `HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings`
  (`ProxyEnable`, `ProxyServer`, `ProxyOverride`, `AutoConfigURL`) with `reg.exe`,
  then broadcast with `InternetSetOptionW(NULL, INTERNET_OPTION_SETTINGS_CHANGED)`
  and `INTERNET_OPTION_REFRESH`.
- Only proxy-aware apps (WinINet/WinHTTP clients) are captured. That is a
  documented limitation of the mode, not a bug.

### TUN mode (admin)
Connect order — every mutation is journaled *before* it is applied:

1. Journal recovery of a previous crashed run.
2. Remove stale `Shahrah` adapter leftovers (DNS pin, static address).
3. Pick a free `/24` for the tunnel (`TunnelSubnet`, see below).
4. `WintunCreateAdapter("Shahrah", "Shahrah", <fixed GUID>)`, start a
   `0x400000`-byte session, register the read-wait event.
5. Assign the tunnel address (`x.x.x.1/<prefix>`), interface metric 5.
6. Add `0.0.0.0/1` and `128.0.0.0/1` via the adapter, metric 5. The original
   default route and all on-link LAN subnets stay intact — no default route is
   replaced.
7. IPv6 policy `DROP` (default): add `fd00:1::1/64`, then `::/1` and `8000::/1`
   via the adapter; the engine discards IPv6 packets and answers AAAA empty.
8. Pin the adapter's DNS to the fake-DNS address, flush the resolver cache.
9. Start the engine, health-check, watchdog thread.
10. Optionally ("force DNS everywhere") set the fake DNS on all other active
    adapters, saving their previous servers in the journal.

Disconnect runs the journal backwards (DNS → routes → address → adapter →
engine), each step logged; failures stay in the journal for `--repair`.

## Tunnel subnet selection

`172.19.0.0/x` is not used. Candidates are probed against the live route table
first-fit: `100.64.0.0/24`, `100.65.0.0/24`, `100.66.0.0/24`, `100.67.0.0/24`,
`198.19.255.0/24`, `192.0.2.0/24`, `192.0.2.64/24`, `203.0.113.0/24`.
Host = `.1`, fake DNS = `.2`. Both addresses are passed as `ownAddresses` to
`RoutingSnapshot`, so a LAN-bypass rule can never capture the tunnel's own
addresses (the Android overlap bug, guarded by a unit test that rejects
`172.16.0.0/12`). A manual override exists in Settings. The fake-IP pool stays
`198.18.0.0/15`.

## IPv6

Default `DROP`: IPv6 traffic is routed into the tunnel and dropped, AAAA
answers are empty. `ROUTE` policy leaves IPv6 to the host (leak by design,
documented). Limits: a host app that answers AAAA from its own cache before
connect keeps the address; we cannot purge per-process DNS caches.

## DNS

- The engine answers A/AAAA from `FakeDns` on the tunnel DNS address, so
  domains survive to rule matching ("domain rules work without SNI").
- Fake-DNS TTL is configurable, default 60 s on desktop, and assignment is
  deterministic per hostname, so reconnects do not strand cached addresses.
- Windows resolves multi-homed: a query can leave through another adapter and
  return a poisoned answer. Mitigations implemented: adapter DNS pin + low
  interface metric (preferred path) and the optional, journaled
  "force DNS on all active adapters" mode. The engine also keeps its existing
  sinkhole detection (`10.10.34.0/24` style answers are re-resolved over
  protected DNS) and SNI fallback.
- Resolver cache flushed on connect and disconnect (`ipconfig /flushdns`).

## Socket protection (bypassing the tunnel for our own sockets)

Chosen: **`setsockopt(IP_UNICAST_IF=31, IPPROTO_IP)`** on the native handle of
the JVM's own `java.net.Socket`/`DatagramSocket`, read reflectively. The walk
is `Socket.impl` → `DelegatingSocketImpl.delegate` → `SocketImpl.fd`, because a
plain `new Socket()` is a `SocksSocketImpl` whose own inherited `fd` is null;
the handle itself is `FileDescriptor.fd` (an `int` holding the SOCKET) — on
Windows JDK 17 `FileDescriptor.handle` stays `-1`. Verified by a CI-only
`--probe-socket` dump on the windows-latest JDK, not from memory. Required
`--add-opens`: `java.base/java.net`, `java.base/sun.nio.ch`,
`java.base/java.io`. Value = interface index in **network byte order**
(documented; matches clash/mihomo `bind_windows.go`).

Why not create sockets with ws2_32 through JNA: every dial path (DIRECT,
SOCKS5 handshake, HTTP CONNECT, UDP DNS) would have to be rewritten on raw
handles, and JNA would own blocking semantics. Why not route metrics: a metric
cannot keep one process's socket out of a `/1` route — routing is per
destination, not per process. `IP_UNICAST_IF` is the option Windows itself
documents for binding the source interface without touching the route table.

Failure behaviour: `protect()` returns `false`, the dialer aborts and logs
`protect fail` once. It never retries in a loop, never silently dials
unprotected.

Status on real Windows (GitHub runner, Windows Server 2025, JDK 17):
`PASS protected-socket if=14 ok=true protect ok kind=tcp if=14`. That proves
the reflective handle extraction and the `setsockopt` call succeed. It does
*not* prove the source interface is pinned while the tunnel is up — that needs
the device test with routes installed (`docs/DEVICE-TEST-WINDOWS.md`).

## Process lookup

`FlowOwnerResolver` = `GetExtendedTcpTable(…OWNER_PID_ALL)` /
`GetExtendedUdpTable` snapshot matched on the local (source) address+port, then
`OpenProcess` + `QueryFullProcessImageNameW` → `exe:<lowercase name>`
(`PackageName.WINDOWS_EXE_PREFIX`). Snapshots are cached with a TTL and
refreshed on a miss with rate limiting; PID→path entries are cached separately
and invalidated on miss. Unknown owner is a legal value (`appId=null`); rules
fall through to domain/IP/port. A flow whose owner is Shahrah itself in TUN mode
is logged `loop-suspect` and dropped.

Provider apps (v2rayN, Hiddify, Clash/Mihomo, sing-box, xray): listed in the
process picker suggestions; a matching flow is sent DIRECT through protected
sockets. Their UDP upstream is relayed by our UDP path — a documented
performance trade-off.

## Journal and crash safety

`%LOCALAPPDATA%\Shahrah\journal.json` holds one entry per change
(`ROUTE`, `ADDRESS`, `DNS`, `PROXY`, `KILL_SWITCH`) with the exact undo command
as data. The journal is written and flushed **before** the change is applied.
Recovery runs at every start and on `--repair`, executing undos in reverse
order; an undo that fails stays for the next attempt. That is the guarantee
that a crash never leaves the machine without routes or DNS.

## Elevation

The launcher manifest stays `asInvoker`. Choosing TUN and pressing Connect
calls `ShellExecuteW(…, "runas", …)` on the packaged `Shahrah.exe` with
`--autoconnect`; the elevated instance connects and the original instance
exits. Status: *unverified on hardware* (in particular the jpackage dev-run
fallback path). A privileged helper service is Stage 2.

## Windows API table

Every symbol was read in the official header or on Microsoft Learn before use;
the header/URL and minimum OS are recorded here. Calls go through
`win/NativeBindings.kt` (JNA) or `win/WinNetwork.kt` (`netsh` subprocess).

| API / symbol | Source verified | Min OS | Failure behaviour |
|---|---|---|---|
| `WintunCreateAdapter` | `wintun.h` 0.14.1 (`include/wintun.h`) | Win7 (driver: Win7+, Wintun 0.14.1) | throws `WinApiException` with GetLastError; connect aborts, journal undone |
| `WintunOpenAdapter` | same | same | returns null → falls through to Create |
| `WintunCloseAdapter` | same | same | logged, non-fatal on close |
| `WintunStartSession` | same | same | throws; adapter closed |
| `WintunEndSession` | same | same | runCatching on close |
| `WintunGetReadWaitEvent` | same | same | throws; session+adapter closed |
| `WintunReceivePacket` / `WintunReleaseReceivePacket` | same | same | `ERROR_NO_MORE_ITEMS (259)` = empty ring, wait on event |
| `WintunAllocateSendPacket` / `WintunSendPacket` | same | same | null = ring full, bounded backoff then drop with log |
| `WintunGetAdapterLUID` | same | same | value logged; used for display |
| `WintunGetRunningDriverVersion` | same | same | 0 → "unknown" |
| `GetExtendedTcpTable` / `GetExtendedUdpTable` | MS Learn (iphlpapi) | Vista | miss → `unknown`, rate-limited refresh |
| `OpenProcess` / `QueryFullProcessImageNameW` | MS Learn (processthreadsapi / psapi) | Vista | miss → `unknown` |
| `shell32!IsUserAnAdmin` | MS Learn (deprecated but documented) | 2000 | non-zero = elevated |
| `shell32!ShellExecuteW` with `runas` | MS Learn (shellapi) | 2000 | return ≤ 32 = error, no elevation |
| `wininet!InternetSetOptionW` `INTERNET_OPTION_SETTINGS_CHANGED` (39) / `INTERNET_OPTION_REFRESH` (37) | MS Learn (wininet.h) | 2000 | logged; registry write already done, so state is still correct on next refresh |
| `kernel32!WaitForSingleObject` / `CreateEventW` / `SetEvent` | MS Learn (synchapi) | 2000 | timeout = 0x102 treated as "no packet" |
| `ws2_32!setsockopt` `IP_UNICAST_IF` = 31, `IPPROTO_IP` | MS Learn + clash/mihomo reference | Vista | false → dial fails closed, `protect fail` log |
| `netsh interface ipv4 set address … source=static/store=active` | MS Learn netsh syntax | 2000 | CmdResult exit code, logged verbatim |
| `netsh interface ipv4 set dnsservers name=… source=static/dhcp` | same | Vista | same |
| `netsh interface ipv4 set interface … metric=…` | same | Vista | same |
| `netsh interface ipv4/ipv6 add|delete route` (`store=active`) | same | Vista | same |
| `reg.exe query/add HKCU\…\Internet Settings` | MS Learn registry path | 2000 | non-zero exit → logged, proxy state unchanged |
| `ipconfig /flushdns` | MS Learn | 2000 | logged |

Deliberately **not** used: `CreateIpForwardEntry2`/`MIB_IPFORWARD_ROW2` via JNA
(a wrong struct layout writes garbage into the forwarding table; `netsh` is
the documented, journalable path), `SetInterfaceDnsSettings` (build-dependent;
`netsh` works everywhere from Vista), `IPV6_UNICAST_IF` (Stage 2, IPv6 is
dropped by default).

## Limits

- Windows 10 1809+ / 11, **x64 only**. ARM64 is out of scope for Stage 1.
- Unsigned build: SmartScreen/Defender warnings are expected and documented in
  the README.
- No tray, no autostart, no LAN sharing UI, no updater: Stage 2.
- `--selftest`, `--repair`, diagnostics ZIP are the bug-reporting surface.
