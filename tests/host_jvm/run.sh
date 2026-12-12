#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# Test-only shims, outside the Android source set.
cat > "$tmp/Log.kt" <<'KOTLIN'
package android.util
@Suppress("UNUSED_PARAMETER")
object Log {
    fun i(tag: String, msg: String): Int = 0
    fun d(tag: String, msg: String, err: Throwable? = null): Int = 0
    fun w(tag: String, msg: String, err: Throwable?): Int = 0
    fun e(tag: String, msg: String, err: Throwable?): Int = 0
}
KOTLIN
cat > "$tmp/SystemClock.kt" <<'KOTLIN'
package android.os
object SystemClock { fun elapsedRealtime(): Long = System.nanoTime() / 1_000_000L }
KOTLIN
cat > "$tmp/L10n.kt" <<'KOTLIN'
package com.linkhelm.app
object L10n { fun tr(en:String,zh:String):String=en }
KOTLIN
src=app/src/main/java/com/linkhelm/app
kotlinc "$tmp/Log.kt" "$tmp/SystemClock.kt" "$tmp/L10n.kt" "$src/ProxyServer.kt" "$src/NioRelayPool.kt" "$src/Socks5Parser.kt" "$src/HttpProxyServer.kt" "$src/UdpProbe.kt" "$src/UpstreamNetworkManager.kt" \
    tests/host_jvm/HostLoopbackTest.kt -include-runtime -d "$tmp/host-test.jar"
java -jar "$tmp/host-test.jar"
