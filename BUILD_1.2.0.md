# Build and acceptance - LinkHelm 1.2.0

## Windows x64

Use the original MinGW-w64 x64 toolchain (GCC, CMake, make/windres) as in the existing release workflow. Build on Windows, not on a Linux GCC host:

```powershell
cmake -S cpp -B cpp/build -G "MinGW Makefiles" -DCMAKE_CXX_COMPILER=g++
cmake --build cpp/build --parallel
$pkg = "dist/LinkHelm-1.2.0"
New-Item -ItemType Directory -Force "$pkg/engine", "$pkg/mihomo" | Out-Null
Copy-Item cpp/build/LinkHelmDesktop.exe $pkg/
Copy-Item cpp/dist/lang.txt $pkg/
Copy-Item cpp/build/linkhelm_ics.exe "$pkg/engine/"
Copy-Item cpp/runtime/engine/* "$pkg/engine/"
Copy-Item cpp/runtime/mihomo/* "$pkg/mihomo/"
```

Do not substitute the old 1.1.3 `linkhelm_ics.exe`. The shipped Hev/Wintun/MSYS and optional Mihomo binaries are the same as the baseline. Wintun still needs its normal system-driver setup and route/ICS operations may require elevation. There is no newly introduced driver.

## Android

JDK 17 and SDK 35. Keep original signing identity for upgrades. Gradle wrapper uses the existing dependency versions and bundled Hev AAR:

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
```

Sign the release APK using the maintainer's original release key. No private release key supplied. No root needed. Do not run the debug test stubs in Android production; they live outside `app/src`.

## Local reproducible tests (Linux/JDK/Kotlin/G++)

```
bash tests/host_jvm/run.sh
bash tests/file_jvm/run.sh
g++ -std=c++17 -Wall -Wextra -Werror -Icpp/src tests/ics_policy/main.cpp -o /tmp/lh_ics_test
/tmp/lh_ics_test
```

`test_logs/` contains the actual run output. The host tests use real loopback sockets and actual Kotlin production relay classes. File tests use a filesystem-backed test SAF resolver and simple checkpoint JSON stub, not Android system services. ICS C++ checks pure ownership and reply parsing, not COM or WinRT execution.

## Required real-device acceptance before publishing

1. Build Windows EXE and ICS helper; build Android APK; confirm both 1.2.0 and no stale helpers. Test 1.1.3 -> 1.2.0 Android data-preserving install with original signing key.
2. Connect PC to Android Wi-Fi Direct, run actual HTTP(S), TCP, UDP DNS, long-lived UDP voice/game sessions, primary 8080 then standby 8082. Confirm normal routes and phone uplink; test 15 minutes idle then UDP resume; inspect actual Hev timeout support.
3. Run 8080 + 8082 + HTTP 8081 concurrently; test mixed load, auth failures, HTTP CONNECT, large fixed-length POST and legacy device behavior. Test IPv4/IPv6 limits against the unchanged native engine.
4. Test live normal/turbo resize on a device; record FD count, CPU, RSS, temperature, P50/P95 RTT, single/multi-flow throughput and packet loss vs 1.1.3 on the same radio. Sweep 16/28 groups and Dial limits; configured 800/1400 is a ceiling, not a throughput promise. If actual device FD or thermal limits are lower, reduce caps.
5. Test Wi-Fi hotspot only, Ethernet ICS only, external hotspot already on, foreign ICS active, external VPN /1 routes, repeated click, disconnect/exit, cancellation and power loss. Verify no external routes/sharing are removed. Hotspot profile must actually use the intended upstream; system NAT alone is not proof of Internet access. Confirm fixed Wintun GUID on the actual Hev build. Test stale routes after hard kill. No changes to other adapter configuration should occur.
6. Test bidirectional file transfer PC<->Android, Unicode name, 0-byte/large file, 12 MiB interrupted resume, wrong SHA, transfer during mixed traffic, real SAF permissions and cancellation, verify hash. Local Kotlin receiver test does not substitute for these.
7. Test optional Store Boost both Mihomo kernels and network sharing, with an external VPN closed and then open; no additional network engine introduced.

This machine did not have Windows SDK/MinGW x64 or Android SDK/device. Windows route/COM/WinRT code and Android HostService/VpnService integration are source-reviewed but not executed or full-platform compiled. Do not treat local checks as a full release certification.
