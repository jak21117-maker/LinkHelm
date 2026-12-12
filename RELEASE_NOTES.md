# LinkHelm 1.2.0 - release

Based on the original LinkHelm 1.1.3 source, the 1.1.3 IO/Dial review and exp v0.8.1. Android applicationId remains `com.linkhelm.app`, versionCode 66, versionName 1.2.0. Windows CMake project, UI title, About page and PE version resource are 1.2.0. The experimental WFP kernel-callout prototype line (beta0.2.x tools) is discontinued; no kernel driver ships in 1.2.0.

## Android build fix (2026-12-12)

- Removed a duplicate `@Volatile` annotation on `httpProxyServer` in `HostService.kt` that blocked `:app:compileReleaseKotlin` (Kotlin: "This annotation is not repeatable"). No behavior change.

## Windows build and local verification (2026-12-12)

- Toolchain: MinGW-w64 x86_64 GCC 16.2.0 (winlibs, UCRT) + CMake 4.4 (MinGW Makefiles), following `BUILD_1.2.0.md`.
- Built from this exact source tree: `LinkHelmDesktop.exe` (1.28 MB, GUI subsystem, static libgcc/libstdc++, no non-system DLL dependencies) and `linkhelm_ics.exe` (262 KB, static).
- Product smoke test: the GUI process launched, the window title read `LinkHelm Desktop 1.2.0 (pure C++)`, it stayed alive and was stopped cleanly.
- ICS policy regression: `tests/ics_policy/main.cpp` compiled with `-Wall -Wextra -Werror` and passed 7/7 on Windows. Test-only adaptation for GCC 16's `-Wdangling-pointer` diagnostics: unnamed brace temporaries bound to const-ref parameters were replaced with named locals; assertions and expected outcomes are unchanged.
- JVM regressions (23 host + 6 file checks) were executed on Linux as recorded in `TEST_RESULTS.txt`; kotlinc is not available on the Windows build machine, so they were not re-run here.
- Android release APK is built by the tag-triggered GitHub Actions workflow. Still pending: the real-device acceptance checklist in `BUILD_1.2.0.md` (Wi-Fi Direct, hotspot/ICS upstream verification, throughput, real file transfer).

## Active architecture

- Windows: retain HevSocks5Tunnel 2.19.1, lwIP and Wintun. No new packet capture, injection, VPN plug-in or custom driver. Windows orchestration remains C++; the Hev binary is unchanged. No additional Windows TCP relay is linked. Android client keeps the existing Hev AAR and VpnService integration. No root requirement added.
- Android host: one admission ledger, one Dial executor, and one NIO Selector pool across SOCKS5 primary 8080, standby 8082 and HTTP compatibility 8081. Port 8082 is a fallback ingress, not a second budget. Dial performs short-lived handshake, resolution and target connect; established TCP and UDP control/data flows belong to the IO workers. HTTP/CONNECT and ordinary requests now share the same host scheduler. The optional standalone constructor exists only for existing isolated HTTP tests; HostService always passes the shared server.
- Standard: 16 IO groups x 50 = 800 total session budget; Dial maximum 64. Turbo: 28 x 50 = 1400; Dial maximum 128. These are configured ceilings, not measured device throughput or guaranteed supported FD counts. Live shrink drains existing lanes. Both modes use 900 s UDP association idle timeout; Windows Hev UDP config also uses 900000 ms (requires Windows build and live test). TCP IO buffer 16 KiB each direction with bounded pending data. UDP target budget remains bounded independently.
- HTTP parser: bounded headers, conflicting Content-Length rejected, fixed-length body streamed instead of allocated whole, only CONNECT switches to unrestricted tunnel semantics. Ordinary requests use Connection: close. Transfer-Encoding/chunked requests and Expect: 100-continue are intentionally not implemented in this candidate; this limitation must be verified for third-party clients. HTTP and SOCKS framing are not interchanged.
- Shared SOCKS5 client greeting parser now used by host self-test, upstream keepalive and UDP diagnostic. Strict host authentication and legacy external host compatibility remain separate policies. Authentication failures release leases; cooldown no longer permanently blocks an IP. IO registration precedes success reply.
- Host lifecycle: epoch check, single pending owner, shared HTTP startup and stop ordering. File-transfer receiver remains independent of host sharing.

## ICS / routing

Ported exp v0.8.1 explicit WinRT hotspot start/stop and ownership confirmation. Wi-Fi hotspot uses the system sharing path only; Ethernet uses the C++ ICS helper only. No startup mutation or duplicate legacy ICS command. Preserve actual helper rollback JSON; no external pair is claimed as owned; foreign sharing is refused instead of disabled. Ambiguous results are not retried automatically. Native route table and fixed LinkHelm GUID replace localized route-print / adapter-name matching. Other VPN /1 routes cause explicit failure rather than false success; return route is chosen from the actual route to the phone; cleanup scopes route deletion to the recorded interface. System-dependent behavior, including hot spot using the intended upstream interface, remains a Windows hardware acceptance item.

## Source cleanup

One active C++ desktop build and one active Kotlin gateway. Retired Python GUI, unused C++ relay and obsolete helper source are isolated under `legacy/` for reference, not built/shipped. Runtime assets moved to `cpp/runtime/`. Duplicate identical bundled Wintun copy removed. Old ICS helper binary removed; new `linkhelm_ics.exe` is built from `cpp/src/ics_control.cpp`. Obsolete unreferenced netops/supervisor executables are not packaged. Both original Mihomo kernels retained so optional Store Boost behavior is not silently removed. Existing third-party notices and dependency lock remain.

## File transfer

Port 8765, PAIR/AUTH/OFFER/ACCEPT/RESUME/DONE wire protocol, SHA-256 verification, checkpoint format, file naming and SAF publication unchanged. `FileTransfer.kt`, `cpp/src/file_transfer.cpp`, `cpp/src/ft_receiver.cpp` are byte-identical to 1.1.3. Local tests exercise real Kotlin receiver and production pairing logic with test-only Android/SAF/Compose/JSON substitutes; these do not validate real SAF or Windows-to-Android interoperability.

See BUILD_1.2.0.md, TEST_RESULTS.txt, SOURCE_CHANGES.tsv and test_logs/ for reproducible checks and outstanding work.
