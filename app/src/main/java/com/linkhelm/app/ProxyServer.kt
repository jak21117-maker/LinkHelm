package com.linkhelm.app

import android.util.Log
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

internal enum class ProxyLogLevel { DEBUG, WARN, ERROR }

internal fun interface ProxyLogger {
    fun log(level: ProxyLogLevel, message: String, error: Throwable?)
}

internal object AndroidProxyLogger : ProxyLogger {
    override fun log(level: ProxyLogLevel, message: String, error: Throwable?) {
        when (level) {
            ProxyLogLevel.DEBUG -> if(message.contains("target-failure") || message.contains("cancelled") || message.contains("Server stop")) Log.d("ProxyServer", message) else Unit
            ProxyLogLevel.WARN -> Log.w("ProxyServer", message, error)
            ProxyLogLevel.ERROR -> Log.e("ProxyServer", message, error)
        }
    }
}

/**
 * Parses a dotted-quad CIDR range such as "192.168.49.0/24".
 * Returns (networkAddress, prefixLength) or null when malformed.
 */
internal fun parseCidr(cidr: String): Pair<Long, Int>? {
    val parts = cidr.split("/")
    if (parts.size != 2) return null
    val prefix = parts[1].toIntOrNull() ?: return null
    if (prefix < 0 || prefix > 32) return null
    val octets = parts[0].split(".")
    if (octets.size != 4) return null
    var addr = 0L
    for (octet in octets) {
        val value = octet.toIntOrNull() ?: return null
        if (value < 0 || value > 255) return null
        addr = (addr shl 8) or value.toLong()
    }
    return addr to prefix
}

internal fun ipMatchesCidr(ip: String, cidr: Pair<Long, Int>): Boolean {
    val octets = ip.split(".")
    if (octets.size != 4) return false
    var addr = 0L
    for (octet in octets) {
        val value = octet.toIntOrNull() ?: return false
        if (value < 0 || value > 255) return false
        addr = (addr shl 8) or value.toLong()
    }
    val prefix = cidr.second
    if (prefix == 0) return true
    val mask = (-1L shl (32 - prefix)) and 0xFFFFFFFFL
    return (addr and mask) == (cidr.first and mask)
}

/**
 * v1.4.8 (R3 timing fix): monotonic interval clock for idle/activity accounting.
 * Wall-clock (System.currentTimeMillis) jumps on NTP sync or manual time change,
 * which instantly aged out or froze every idle timer at once. Interval math only
 * — UI-facing timestamps deliberately keep wall-clock. Mirrors the Word plan's
 * `SystemClock.elapsedRealtime()` guidance and Python `time.monotonic()`.
 */
internal fun elapsedRealtimeMs(): Long = try {
    android.os.SystemClock.elapsedRealtime()
} catch (_: Throwable) {
    // JVM unit tests: android.jar is a stub. System.nanoTime is monotonic and
    // equally valid for interval math; both never jump with wall-clock.
    System.nanoTime() / 1_000_000L
}

/**
 * v1.4.4 — one row of the host-side "connected devices" roster: a downstream device
 * seen by the SOCKS5 server, how many connections it holds right now, when it
 * was last seen, and whether the host has blocked (kicked) it.
 */
data class ClientSnapshot(
    val ip: String,
    val activeConnections: Int,
    val lastSeenMs: Long,
    val blocked: Boolean
)

class ProxyServer internal constructor(
    config: Config,
    private val logger: ProxyLogger,
    private val targetDial: (Socket, InetSocketAddress, Int) -> Unit = { socket, address, timeout -> socket.connect(address, timeout) }
) {
    constructor() : this(Config(), AndroidProxyLogger)

    internal constructor(config: Config) : this(config, ProxyLogger { _, _, _ -> })

    // restart. Reference swap is atomic; single-writer (UI main thread).
    // the settings page; without it handshake threads could keep seeing a
    @Volatile
    internal var config: Config = config
        private set

    internal data class Config(
        val port: Int = 8080,
        // Minimal hardening: by default still bind to all interfaces for
        // backwards compatibility, but HostService must pass the P2P group owner address.
        val bindAddress: String = "0.0.0.0",
        // CIDR ranges allowed to connect (e.g. "192.168.49.0/24"). Empty list = allow all
        // (kept for unit tests / legacy behaviour). HostService restricts this to the
        // Wi-Fi Direct /24 so devices on other networks cannot use the open proxy.
        val allowedClientRanges: List<String> = emptyList(),
        val coreThreads: Int = 8,
        val maxThreads: Int = 64,
        val maxConnectionsPerClient: Int = 375,
        // Global session budget = TCP sessions + UDP-association control
        // connections. Admission ceiling sized below the thread pool
        // (threads stay the reserve for accept/UDP-cleanup).
        val maxTcpSessions: Int = 800,
        val maxTcpSessionsPerClient: Int = 375,
        // UDP ceilings equal the TCP budget (the old ~sessions/3 3:1 ration
        // is gone). The per-device UDP ceiling follows the same dynamic
        // per-device quota as TCP (see udpPerDeviceCap).
        val maxUdpAssociations: Int = 800,
        val maxUdpAssociationsPerClient: Int = 400,
        // v1.5.45: accept backlog = admit queue limit.
        val maxAdmitQueue: Int = 256,
        val workerKeepAliveMs: Long = 60_000L,
        val connectTimeoutMs: Int = 15_000,
        val handshakeTimeoutMs: Int = 15_000,
        // send/receive refreshes the timer). Active sessions are NEVER
        // reaped; this only bounds socket/FD waste from long-dead lobbies.
        val tcpIdleTimeoutMs: Long = 10_800_000L,
        // Compatibility for callers; NIO does not poll per socket.
        val socketPollIntervalMs: Int = 30_000,
        val udpTargetTimeoutMs: Int = 30_000,
        // beta1.0.3: UDP target-endpoint idle reclamation. Field guidance:
        // start measuring at 300s; interactive/video UDP flows tolerate 600-900s.
        // v0.8.1: 300s -> 900s. The idle close tore the UDP association's
        // control TCP after five quiet minutes, which the Windows field log
        // showed as "end=control-closed" churn ("IO 半关闭") before every
        // cold datagram; 900s matches the upper guidance and stops the
        // five-minute reconnect storm.
        val udpIdleTimeoutMs: Long = 900_000L,
        // exits). User contract: 拥堵时 300 — and never below the
        // usage never touches this; it only applies when the shared budget
        val congestionQuotaPerClient: Int = 300,
        // global/per-IP admission budget — the standby port is never a second
        // quota. Its accept loop is degradable: a failure there only closes
        val secondaryPort: Int = -1,
        val udpCleanupIntervalMs: Long = 120_000L,
        // worker thread; the accept loop never blocks.
        val quotaWaitMs: Long = 0L,
        // v1.5.43: SOCKS5 credentials (RFC 1929) — the handshake must provide and pass them.
        // Built-in fixed values by default; editable in settings (8-13 alphanumeric), effective immediately.
        val socksUser: String = DEFAULT_SOCKS_USER,
        val socksPass: String = DEFAULT_SOCKS_PASS
    ) {
        init {
            require(port in 0..65535)
            require(bindAddress.isNotBlank())
            allowedClientRanges.forEach { require(parseCidr(it) != null) { "invalid CIDR range: $it" } }
            require(SOCKS_CREDENTIAL_REGEX.matches(socksUser)) { "socksUser must be 8-13 alnum" }
            require(SOCKS_CREDENTIAL_REGEX.matches(socksPass)) { "socksPass must be 8-13 alnum" }
            require(coreThreads > 0)
            require(maxThreads >= coreThreads)
            require(maxConnectionsPerClient > 0)
            require(maxTcpSessions > 0)
            require(maxTcpSessionsPerClient in 1..maxTcpSessions)
            require(maxUdpAssociations > 0)
            require(maxUdpAssociationsPerClient > 0)
            require(maxAdmitQueue > 0)
            require(workerKeepAliveMs > 0)
            require(connectTimeoutMs > 0)
            require(handshakeTimeoutMs > 0)
            require(tcpIdleTimeoutMs > 0)
            require(udpTargetTimeoutMs > 0)
            require(udpIdleTimeoutMs > 0)
            // Only positivity is required: the overlay applies via
            // minOf(base, congestionQuotaPerClient), so it can never RAISE a
            // smaller configured base (small test configs rely on this).
            require(congestionQuotaPerClient > 0)
            require(secondaryPort >= -1 && secondaryPort <= 65535 && (secondaryPort !in 1..65535 || secondaryPort != port))
            require(udpCleanupIntervalMs > 0)
            require(quotaWaitMs >= 0)
        }
    }

    internal data class Metrics(
        val activeConnections: Int,
        val reservedSlots: Int,
        val udpReservedSlots: Int,
        val slotLimit: Int,
        val rejectedConnections: Int,
        val activeTcpSessions: Int,
        val activeUdpAssociations: Int,
        // beta1.0.51: TCP + UDP together — the number the shared session
        // budget and the PROTECT detector actually see.
        val activeByClient: Map<String, Int>,
        val executorActiveThreads: Int,
        val executorPoolSize: Int,
        val totalConnections: Int
    ) { val activeSessions: Int get() = reservedSlots }

    private val running = AtomicBoolean(false)
    private val startLatch = CountDownLatch(1)
    private val connectionSequence = AtomicLong(0)
    // v0.8.1: consecutive RFC1929 failures per source IP (brute-force guard).
    private data class AuthFailure(val count: Int, val last: Long)
    private val authFailureStreaks = ConcurrentHashMap<String, AuthFailure>()
    private val pendingAdmission = ConcurrentHashMap.newKeySet<Socket>()
    private val acceptedTotal = AtomicInteger(0)
    @Volatile internal var compatMode = false
        private set
    // UDP compatibility is unconditional; this legacy UI flag selects no second engine.
    internal fun applyCompatMode(enabled: Boolean) { compatMode = enabled }
    fun unblockClient(ip: String): Boolean = blockedClients.remove(ip)
    internal fun dialSocket(socket: Socket, address: InetSocketAddress, timeout: Int) = targetDial(socket,address,timeout)
    internal fun executeDial(task: Runnable) {
        val pool = clientPool ?: throw RejectedExecutionException("Dial not running")
        if (!running.get()) throw RejectedExecutionException("Host stopping")
        pool.execute(task)
    }
    // HTTP and SOCKS use the same session admission, dial executor and IO owner.
    internal fun reserveHttp(client: Socket): Closeable? {
        val ip=client.inetAddress.hostAddress ?: return null
        if(ip in blockedClients || reserveConnection(ip)!=null) return null
        val lease=SessionLease(ip,false)
        if(!trackReservedClient(client,lease))return null
        return Closeable { finishClient(client,lease) }
    }
    private val udpAssociationSequence = AtomicLong(0)
    private val workerSequence = AtomicInteger(0)
    internal val ioPool = NioRelayPool()
    @Volatile private var ioGroups = NioRelayPool.NORMAL
    internal fun localPort(): Int = listeningPort
    internal fun activeProfile(): SessionProfile = if(ioGroups == NioRelayPool.STRONG) SessionProfile.TURBO else SessionProfile.STANDARD
    internal fun ioWorkerCount() = ioPool.liveWorkers()
    internal fun ioCounts() = ioPool.counts()
    internal fun ioLoads() = ioPool.loads()
    private fun dialLimit() = minOf(config.maxThreads, if(ioGroups == NioRelayPool.STRONG) 128 else 64)

    // Admission/release transaction shared by control connections and UDP associations.
    // Never held during socket I/O, authentication or payload forwarding.
    private val sessionQuotaLock = java.lang.Object()
    // One token per successfully reserved control connection or UDP association.
    // The existing quota transaction is unchanged; only the token can release it.
    private val leaseSequence = AtomicLong(0)
    private inner class SessionLease(val clientIp: String, private val udp: Boolean) : Closeable {
        val id = leaseSequence.incrementAndGet()
        private val returned = AtomicBoolean(false)
        override fun close() {
            if (!returned.compareAndSet(false, true)) return
            if (udp) releaseUdp(clientIp) else releaseConnection(clientIp)
        }
    }
    // A ProxyServer instance belongs to one HostService generation; a new
    // start must allocate a fresh instance (startLatch is likewise one-shot).
    private val startedOnce = AtomicBoolean(false)
    private val activeConnections = AtomicInteger(0)
    private val rejectedConnections = AtomicInteger(0)

    private val activeByClient = ConcurrentHashMap<String, AtomicInteger>()

    private val activeUdpGlobal = AtomicInteger(0)
    private val activeUdpByClient = ConcurrentHashMap<String, AtomicInteger>()


    /**
     * beta1.0.51: ONE shared per-device NEW-session quota for BOTH modes
     * (TCP + UDP associations together — no ratio). Floats 350-400, stepped
     * by ±5 every 30s from measured TOTAL session utilization — deliberately
     * slow and non-random (no jitter), so devices never see flapping ceilings.
     * Small explicit test configs (per-device cap < PER_DEVICE_MIN) bypass
     * this and stay authoritative at their configured value.
     */
    @Volatile internal var dynamicPerDeviceQuota: Int = PER_DEVICE_START

    // only after sessions stay ≥95% of the shared budget for 15s (filters
    // short CPU spikes), and relaxes only after <95% holds for 5min (user
    private val highPressureSinceMs = AtomicLong(0L)
    private val lowPressureSinceMs = AtomicLong(0L)

    // detector read THIS counter, so the two types can never starve each
    // other; the per-type counters remain for metrics/reporting only.
    private val activeSessions = AtomicInteger(0)

    private val rejectedGlobalLimit = AtomicLong(0)
    private val rejectedPerClientLimit = AtomicLong(0)
    /** v0.6.6: non-terminal quota attempts (wait loop) — never a reject. */
    private val quotaWaitAttempts = AtomicLong(0)
    private val rejectedPoolSaturated = AtomicLong(0)
    private val replyWriteFailures = AtomicLong(0)

    // "only under extreme congestion; never in normal operation"). When the
    // 拥堵时 300, never below the 200 floor); it relaxes after <95% holds
    internal val congestionActive = AtomicBoolean(false)

    companion object {

        // v0.8.1: consecutive RFC1929 auth failures from one source IP
        // before that IP is dropped before negotiation (brute-force guard).
        private const val kAuthFailureLimit = 10
        const val NORMAL_MAX_THREADS = 64
        const val TURBO_MAX_THREADS = 128
        private const val AUTH_COOLDOWN_MS = 30_000L

        const val PER_DEVICE_MIN = 350
        const val PER_DEVICE_MAX = 400
        const val PER_DEVICE_START = 375
        const val PER_DEVICE_STEP = 5
        const val QUOTA_SAMPLE_INTERVAL_MS = 30_000L

        const val PROTECT_ENTER_SUSTAIN_MS = 15_000L
        const val PROTECT_EXIT_SUSTAIN_MS = 300_000L

        // beta1.0.51: congestion-time per-device quota (user contract:
        // 拥堵时 300) and the full-pressure floor (资源占满时最少两百).
        const val CONGESTION_QUOTA_PER_DEVICE = 300
        const val PRESSURE_MIN_QUOTA_PER_DEVICE = 200

        // Multi-target UDP associations are always enabled.
        internal enum class SessionProfile(
            val maxThreads: Int,
            val maxTcpSessions: Int,
            val maxTcpSessionsPerClient: Int,
            val maxUdpAssociations: Int,
            val maxUdpAssociationsPerClient: Int,
            val maxAdmitQueue: Int,
            val udpIdleTimeoutMs: Long,
            val udpCleanupIntervalMs: Long,
            val tcpIdleTimeoutMs: Long
        ) {
            STANDARD(64, 800, 375, 800, 400, 256, 900_000L, 60_000L, 10_800_000L),
            TURBO(128, 1400, 375, 1400, 400, 256, 900_000L, 90_000L, 21_600_000L)
        }

        // never randomized — both ends (APK/EXE) hardcode the same values, interoperable out of the box;
        // users may manually change them in settings to 8-13 alphanumeric characters (manual only, no refresh entry).
        const val DEFAULT_SOCKS_USER = "linkhelm01"
        const val DEFAULT_SOCKS_PASS = "k7h2m9x4qa"

        /** v1.5.43: custom credential validation — 8-13 chars, letters and digits only. */
        val SOCKS_CREDENTIAL_REGEX = Regex("^[A-Za-z0-9]{8,13}$")
    }

    /**
     * v1.5.45 (beta1.0.1): apply a full resource profile in one atomic config
     * swap (threads, session caps, per-device quotas, queue, UDP idle/cleanup)
     * and resize the RUNNING pool. Effective immediately — established
     * sessions are never touched; only NEW admission follows the new caps.
     */
    internal fun applySessionProfile(profile: SessionProfile) {
        config = config.copy(
            maxThreads = profile.maxThreads,
            maxTcpSessions = profile.maxTcpSessions,
            maxTcpSessionsPerClient = profile.maxTcpSessionsPerClient,
            maxUdpAssociations = profile.maxUdpAssociations,
            maxUdpAssociationsPerClient = profile.maxUdpAssociationsPerClient,
            maxAdmitQueue = profile.maxAdmitQueue,
            udpIdleTimeoutMs = profile.udpIdleTimeoutMs,
            udpCleanupIntervalMs = profile.udpCleanupIntervalMs,
            tcpIdleTimeoutMs = profile.tcpIdleTimeoutMs
        )
        clientPool?.let { pool ->
            pool.corePoolSize = minOf(config.coreThreads, dialLimit())
            pool.maximumPoolSize = dialLimit()
        }
        log(
            ProxyLogLevel.WARN,
            "Session profile ${profile.name}: IO groups $ioGroups, dial limit ${dialLimit()}, " +
                "SHARED session budget ${profile.maxTcpSessions} (TCP+UDP together, no ratio; " +
                "per-device floats ${PER_DEVICE_MIN}-${PER_DEVICE_MAX}), " +
                "queue ${profile.maxAdmitQueue}, UDP idle ${profile.udpIdleTimeoutMs / 1000}s"
        )
    }

    /**
     * beta1.0.51: live turbo-mode resize — swap the whole TURBO profile on
     * the RUNNING pool. 1000 shared sessions target MULTI-device total
     * capacity; it is not a single-device accelerator. The per-device
     * ceiling is the shared dynamic quota (see dynamicPerDeviceQuota and the
     * 30s sampler). Takes effect IMMEDIATELY; no share stop/start.
     */
    internal fun applyTurboMode(enabled: Boolean) {
        val groups = if(enabled) NioRelayPool.STRONG else NioRelayPool.NORMAL
        if(ioGroups == groups) return
        if(running.get()) try { ioPool.resize(groups) } catch(e: Exception) {
            log(ProxyLogLevel.ERROR,"IO group resize failed; keeping existing groups",e);return
        }
        ioGroups=groups
        applySessionProfile(if (enabled) SessionProfile.TURBO else SessionProfile.STANDARD)
    }

    /**
     * v1.5.43: update the SOCKS5 credentials (8-13 alphanumeric), effective immediately — every new
     * handshake reads the live value from config; established sessions are unaffected. Returns false without changes on validation failure.
     * Manual changes only through this entry; there is no random/auto-refresh path.
     */
    internal fun applySocksCredentials(user: String, pass: String): Boolean {
        if (!SOCKS_CREDENTIAL_REGEX.matches(user) || !SOCKS_CREDENTIAL_REGEX.matches(pass)) {
            log(ProxyLogLevel.WARN, "Invalid SOCKS5 account/password format (8-13 alphanumeric required); not changed.")
            return false
        }
        if (config.socksUser == user && config.socksPass == pass) return true
        authFailureStreaks.clear()
        config = config.copy(socksUser = user, socksPass = pass)
        log(ProxyLogLevel.WARN, "SOCKS5 credentials updated (immediate; new connections must use the new credentials).")
        return true
    }

    private val lastMetricsLogAt = AtomicLong(0L)
    private val ioFailures=AtomicInteger(0)
    private val lastIoFailureLog=AtomicLong(0L)
    private fun noteIoFailure(failure: Throwable){
        val n=ioFailures.incrementAndGet();val now=elapsedRealtimeMs();val last=lastIoFailureLog.get()
        if((last==0L || now-last>=8_000L) && lastIoFailureLog.compareAndSet(last,now))
            log(ProxyLogLevel.WARN,"IO failures total=$n last=${failure.javaClass.simpleName}")
    }

    private fun isLoopbackIp(ip: String): Boolean =
        ip.startsWith("127.") || ip == "::1" || ip == "localhost"
    // v1.4.4: roster of every downstream IP seen this session (never removed on
    // disconnect so the host UI can show devices that come and go) + kick blocklist.
    private val seenClients = ConcurrentHashMap<String, AtomicLong>()
    private val blockedClients: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val activeClientSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeTargetSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeTcpSessions = ConcurrentHashMap.newKeySet<TcpSession>()
    private val udpAssociations = ConcurrentHashMap<Long, UdpAssociation>()

    @Volatile private var serverSocket: ServerSocket? = null

    // v1.5.0: internal (private set) — tests verify applyTurboMode resizes
    // the LIVE executor's maximumPoolSize, not just the config copy.
    @Volatile internal var clientPool: ThreadPoolExecutor? = null
        private set

    // its accept loop closes ONLY itself on failure; the primary service and
    // the shared executor keep running (single-quota contract preserved).
    @Volatile private var secondaryServerSocket: ServerSocket? = null

    /** v1.5.2: bound standby port, or -1 (degraded single-port mode). Test-visible. */
    internal var secondaryListeningPort: Int = -1
        private set
    @Volatile private var serverThread: Thread? = null
    @Volatile private var secondaryThread: Thread? = null

    @Volatile private var quotaSamplerThread: Thread? = null
    @Volatile private var startFailure: Throwable? = null
    @Volatile private var listeningPort = -1

    fun start() {
        if (!startedOnce.compareAndSet(false, true) || !running.compareAndSet(false, true)) {
            log(ProxyLogLevel.WARN, "Server already started; create a new instance after drain")
            return
        }

        try { ioPool.resize(ioGroups) } catch(e: Exception) {
            startFailure=e;startLatch.countDown();stop();return
        }
        val executor = ThreadPoolExecutor(
            minOf(config.coreThreads,dialLimit()),
            dialLimit(),
            config.workerKeepAliveMs,
            TimeUnit.MILLISECONDS,
            SynchronousQueue(true),
            ThreadFactory { runnable ->
                Thread(runnable, "Proxy-Dial-${workerSequence.incrementAndGet()}")
            },
            ThreadPoolExecutor.AbortPolicy()
        ).apply {
            allowCoreThreadTimeOut(true)
        }
        clientPool = executor

        serverThread = thread(name = "ProxyServer-Main", isDaemon = true) {
            runAcceptLoop(executor)
        }
        // bind or accept here degrades to single-port mode; it NEVER tears
        if (config.secondaryPort >= 0) {
            secondaryThread = thread(name = "ProxyServer-Standby", isDaemon = true) {
                runSecondaryAcceptLoop(executor)
            }
        }
        
        // devices never see flapping ceilings.
        quotaSamplerThread = thread(name = "Proxy-Quota-Sampler", isDaemon = true) {
            while (running.get()) {
                try {
                    Thread.sleep(QUOTA_SAMPLE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get()) break
                val now=elapsedRealtimeMs()
                authFailureStreaks.entries.removeAll { now-it.value.last>=AUTH_COOLDOWN_MS }
                // Small explicit test configs keep their own static ceiling.
                if (config.maxTcpSessionsPerClient < PER_DEVICE_MIN) continue
                val sessions = activeSessions.get()
                val cap = config.maxTcpSessions
                if (cap <= 0) continue
                val utilPct = sessions * 100 / cap
                val old = dynamicPerDeviceQuota
                val next = when {
                    utilPct >= 85 -> maxOf(PER_DEVICE_MIN, old - PER_DEVICE_STEP)
                    utilPct <= 70 -> minOf(PER_DEVICE_MAX, old + PER_DEVICE_STEP)
                    else -> old
                }
                if (next != old) {
                    dynamicPerDeviceQuota = next
                    log(
                        ProxyLogLevel.WARN,
                        "Per-device quota stepped $old -> $next (sessions $sessions/$cap, 30s sampler)"
                    )
                }
            }
        }
    }

    fun stop() {
        val wasRunning = synchronized(sessionQuotaLock) { running.getAndSet(false) }
        if (wasRunning) log(ProxyLogLevel.DEBUG, "Stopping server...")

        tryClose(serverSocket)
        tryClose(secondaryServerSocket)
        secondaryServerSocket = null
        quotaSamplerThread?.interrupt()

        ioPool.stop()
        udpAssociations.values.toTypedArray().forEach { it.close() }
        pendingAdmission.toTypedArray().forEach { tryClose(it) }
        activeClientSockets.toTypedArray().forEach { tryClose(it) }
        activeTargetSockets.toTypedArray().forEach { tryClose(it) }

        clientPool?.shutdownNow()
        if(wasRunning) log(ProxyLogLevel.DEBUG,"Server stop requested; IO errors=${ioFailures.get()}")
    }

    internal fun awaitStarted(timeoutMs: Long = 5_000L): Boolean =
        startLatch.await(timeoutMs, TimeUnit.MILLISECONDS) && running.get() && startFailure == null && listeningPort >= 0

    // Worker-side drain confirmation; never block the Android main looper.
    internal fun awaitStopped(timeoutMs: Long = 8_000L): Boolean {
        val deadline = elapsedRealtimeMs() + timeoutMs.coerceAtLeast(0L)
        fun left() = (deadline - elapsedRealtimeMs()).coerceAtLeast(0L)
        fun join(t: Thread?): Boolean {
            if (t == null || !t.isAlive) return true
            if (t === Thread.currentThread() || left() == 0L) return false
            t.join(left().coerceAtLeast(1L))
            return !t.isAlive
        }
        if (running.get()) return false
        return try {
            if (!listOf(serverThread, secondaryThread, quotaSamplerThread).all { join(it) }) return false
            if (clientPool?.awaitTermination(left(), TimeUnit.MILLISECONDS) == false) return false
            if (!ioPool.awaitStopped(left())) return false
            val m = metrics()
            m.reservedSlots == 0 && m.activeConnections == 0 && m.udpReservedSlots == 0 &&
                activeTcpSessions.isEmpty() && udpAssociations.isEmpty() &&
                pendingAdmission.isEmpty() && activeClientSockets.isEmpty() && activeTargetSockets.isEmpty() && udpTargetCount.get()==0
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
    }


    /** v1.4.4: current downstream-device roster for the host UI. */
    fun clientSnapshot(): List<ClientSnapshot> {
        val ips = (seenClients.keys + activeByClient.keys).toSortedSet()
        return ips.map { ip ->
            ClientSnapshot(
                ip = ip,
                activeConnections = activeByClient[ip]?.get() ?: 0,
                lastSeenMs = seenClients[ip]?.get() ?: 0L,
                blocked = ip in blockedClients
            )
        }
    }

    /**
     * v1.4.4: kick a downstream device — immediately close every socket and UDP
     * association it holds, and block it from reconnecting until the host shares
     * again (stop/start resets the blocklist). Returns how many live sockets closed.
     */
    fun kickClient(ip: String): Int {
        blockedClients.add(ip)
        seenClients.putIfAbsent(ip, AtomicLong(System.currentTimeMillis()))?.set(System.currentTimeMillis())
        var closed = 0
        activeClientSockets.toTypedArray().forEach { socket ->
            if (socket.inetAddress?.hostAddress == ip) {
                tryClose(socket)
                closed++
            }
        }
        udpAssociations.values.toTypedArray().forEach { association ->
            if (association.clientIp == ip) association.close()
        }
        ioPool.wakeAll()
        log(ProxyLogLevel.WARN, "Kicked client $ip (closed $closed sockets, blocked until restart)")
        return closed
    }


    /** v1.4.4: LIVE read-only view for the HTTP proxy module to enforce the same blocklist. */
    fun blockedClientsView(): Set<String> = java.util.Collections.unmodifiableSet(blockedClients)

    internal fun metrics(): Metrics {
        val executor = clientPool
        return synchronized(sessionQuotaLock) { Metrics(
            activeConnections = activeConnections.get(),
            reservedSlots = activeSessions.get(),
            udpReservedSlots = activeUdpGlobal.get(),
            slotLimit = config.maxTcpSessions,
            rejectedConnections = rejectedConnections.get(),
            activeTcpSessions = activeTcpSessions.size,
            activeUdpAssociations = udpAssociations.size,
            activeByClient = activeByClient.mapValues { it.value.get() },
            executorActiveThreads = executor?.activeCount ?: 0,
            executorPoolSize = executor?.poolSize ?: 0,
            totalConnections = acceptedTotal.get()
        ) }
    }

    private fun runAcceptLoop(executor: ThreadPoolExecutor) {
        var localSocket: ServerSocket? = null
        try {
            val socket = ServerSocketChannel.open().socket().also { localSocket = it }.apply {
                reuseAddress = true
                receiveBufferSize = 256 * 1024
                // Minimal hardening: bind to the configured address (HostService passes the
                // Wi-Fi Direct group owner IP) instead of always exposing 0.0.0.0.
                bind(InetSocketAddress(config.bindAddress, config.port), config.maxAdmitQueue)
            }
            val published = synchronized(sessionQuotaLock) {
                if (!running.get()) false else { serverSocket = socket; listeningPort = socket.localPort; true }
            }
            startLatch.countDown()

            if (!published) {
                tryClose(socket)
                return
            }

            log(
                ProxyLogLevel.DEBUG,
                "Proxy server started on port $listeningPort " +
                    "(IO groups=$ioGroups, dial limit=${dialLimit()}, perClient=${config.maxConnectionsPerClient})"
            )

            while (running.get() && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    try {
                        configureAcceptedSocket(client)
                    } catch (error: Exception) {
                        tryClose(client)
                        throw error
                    }
                    dispatchClient(executor, client)
                } catch (error: SocketException) {
                    if (running.get()) log(ProxyLogLevel.ERROR, "Accept failed", error)
                } catch (error: IOException) {
                    if (running.get()) log(ProxyLogLevel.ERROR, "Accept failed", error)
                }
            }
        } catch (error: Throwable) {
            val failedWhileRunning = running.get()
            startFailure = error
            running.set(false)
            startLatch.countDown()
            executor.shutdownNow()
            stop()
            if (failedWhileRunning) log(ProxyLogLevel.ERROR, "Proxy server failed to start", error)
        } finally {
            tryClose(localSocket)
            if (running.get()) {
                log(ProxyLogLevel.ERROR, "Accept loop exited while the proxy was still marked running")
                stop()
            }
        }
    }

    /**
     * v1.5.2 (LinkHelm dual-lane): standby accept loop on config.secondaryPort.
     * Accepts into the SAME executor and admission budget as the primary —
     * the standby port is a second door into one house, never a second house.
     * Any failure here (bind conflict, accept error) closes ONLY this socket
     * and degrades to single-port mode; stop() and the primary loop are the
     * only paths that may take the whole service down.
     */
    private fun runSecondaryAcceptLoop(executor: ThreadPoolExecutor) {
        var localSocket: ServerSocket? = null
        val socket: ServerSocket = try {
            ServerSocketChannel.open().socket().also { localSocket = it }.apply {
                // No reuseAddress on the standby: a LISTEN socket has no
                // TIME_WAIT of its own, and on Windows SO_REUSEADDR would let
                // this bind succeed even over an active port (hijack), which
                // would silently defeat the degrade-on-conflict contract.
                receiveBufferSize = 256 * 1024
                bind(InetSocketAddress(config.bindAddress, config.secondaryPort), config.maxAdmitQueue)
            }
        } catch (error: Exception) {
            tryClose(localSocket)
            if (running.get()) log(
                ProxyLogLevel.WARN,
                "Secondary channel :${config.secondaryPort} bind failed; degraded to single channel (primary unaffected)",
                error
            )
            return
        }
        val published = synchronized(sessionQuotaLock) {
            if (!running.get()) false else { secondaryServerSocket = socket; secondaryListeningPort = socket.localPort; true }
        }
        if (!published) {
            tryClose(socket)
            return
        }
        log(ProxyLogLevel.DEBUG, "Secondary channel ready :$secondaryListeningPort (shares the thread pool and connection quota with the primary)")

        while (running.get() && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (error: IOException) {
                if (running.get() && !socket.isClosed) {
                    log(ProxyLogLevel.WARN, "Secondary channel accept error; closing the secondary entry (primary unaffected)", error)
                }
                break
            }
            try {
                configureAcceptedSocket(client)
            } catch (error: Exception) {
                tryClose(client)
                log(ProxyLogLevel.WARN, "Secondary channel socket configuration failed; connection closed", error)
                continue
            }
            dispatchClient(executor, client, laneTag = "B")
        }
        tryClose(socket)
        if (secondaryServerSocket === socket) {
            secondaryServerSocket = null
            secondaryListeningPort = -1
        }
        log(ProxyLogLevel.DEBUG, "Secondary channel exited (single-channel mode continues serving)")
    }

    private fun configureAcceptedSocket(client: Socket) {
        client.tcpNoDelay = true
        client.keepAlive = true
        client.soTimeout = config.handshakeTimeoutMs
    }

    private fun dispatchClient(executor: ThreadPoolExecutor, client: Socket, laneTag: String = "A") {
        val clientIp = client.inetAddress.hostAddress ?: "unknown"
        seenClients.computeIfAbsent(clientIp) { AtomicLong(0) }.set(System.currentTimeMillis())
        // v1.4.4: host-issued kick — silently drop before any handshake work.
        if (clientIp in blockedClients) {
            rejectClient(client, clientIp, "blocked by host (kicked)")
            return
        }
        // Minimal hardening: reject clients outside the configured source ranges before the
        // SOCKS5 handshake. Empty ranges = allow all (legacy/test behaviour).
        if (config.allowedClientRanges.isNotEmpty()) {
            val allowed = config.allowedClientRanges.any { range ->
                parseCidr(range)?.let { ipMatchesCidr(clientIp, it) } == true
            }
            if (!allowed) {
                rejectClient(client, clientIp, "source not allowed (outside P2P range)")
                return
            }
        }
        val rejectReason = reserveConnection(clientIp)
        if (rejectReason != null) {
            if (config.quotaWaitMs > 0 && pendingAdmission.size < config.maxAdmitQueue) {
                synchronized(sessionQuotaLock) {
                    if (!running.get()) { tryClose(client); return }
                    pendingAdmission.add(client)
                }
                // Wait for quota off-thread so the accept loop never blocks.
                try {
                    executor.execute {
                        try {
                        val waited = awaitQuotaSlot(clientIp, config.quotaWaitMs)
                        if (waited == null) {
                            // Already reserved by awaitQuotaSlot: take
                            // ownership in THIS worker, no second submit.
                            val lease = SessionLease(clientIp, false)
                            if (trackReservedClient(client, lease))
                                handleClient(client, lease, laneTag)
                        } else {
                            rejectClient(client, clientIp, waited)
                        }
                        } finally { pendingAdmission.remove(client) }
                    }
                } catch (error: RejectedExecutionException) {
                    pendingAdmission.remove(client)
                    rejectPoolSaturated(client, clientIp, error)
                }
            } else {
                rejectClient(client, clientIp, rejectReason)
            }
            return
        }
        admitClient(executor, client, clientIp, laneTag)
    }

    // Serialize registration against Stop closing admission. If Stop wins,
    // release the reservation and close outside the quota lock.
    private fun trackReservedClient(client: Socket, lease: SessionLease): Boolean {
        val tracked = synchronized(sessionQuotaLock) {
            if (!running.get()) false else { activeClientSockets.add(client); acceptedTotal.incrementAndGet(); true }
        }
        if (!tracked) { tryClose(client); lease.close() }
        return tracked
    }

    private fun admitClient(executor: ThreadPoolExecutor, client: Socket, clientIp: String, laneTag: String) {
        val lease = SessionLease(clientIp, false)
        if (!trackReservedClient(client, lease)) return
        try {
            executor.execute { handleClient(client, lease, laneTag) }
            logMetrics("Accepted client $clientIp (lane $laneTag)")
        } catch (error: RejectedExecutionException) {
            activeClientSockets.remove(client)
            tryClose(client)
            lease.close()
            rejectPoolSaturated(client, clientIp, error)
        }
    }

    private fun rejectPoolSaturated(
        client: Socket, clientIp: String, error: RejectedExecutionException
    ) {
        rejectedPoolSaturated.incrementAndGet()
        rejectClient(client, clientIp, "worker pool saturated", error)
    }

    /**
     * v0.5.9: map a connect failure to the closest RFC 1928 reply code.
     * "All failures are refusals" misreported timeouts and DNS misses.
     */
    private fun mapConnectErrorToReply(error: Exception): Int = when (error) {
        is java.net.NoRouteToHostException -> Socks5Parser.REPLY_NETWORK_UNREACHABLE
        is java.net.ConnectException -> Socks5Parser.REPLY_CONNECTION_REFUSED
        is java.net.SocketTimeoutException -> Socks5Parser.REPLY_TTL_EXPIRED
        is java.net.UnknownHostException -> Socks5Parser.REPLY_HOST_UNREACHABLE
        else -> Socks5Parser.REPLY_GENERAL_FAILURE
    }

    /** A failed *target* is normal traffic; a broken proxy service is not.
     *  Derived from the REP mapping so the two can never drift apart. */
    private fun isOrdinaryTargetFailure(error: Exception): Boolean =
        mapConnectErrorToReply(error) != Socks5Parser.REPLY_GENERAL_FAILURE

    private fun awaitQuotaSlot(clientIp: String, waitMs: Long): String? {
        val deadline = elapsedRealtimeMs() + waitMs
        while (true) {
            val reason = reserveConnection(clientIp)
            if (reason == null) return null
            if (!running.get()) return "server stopping"
            if (elapsedRealtimeMs() >= deadline) return reason
            try {
                synchronized(sessionQuotaLock) { sessionQuotaLock.wait(minOf(100L, (deadline-elapsedRealtimeMs()).coerceAtLeast(1L))) }
            } catch (_: InterruptedException) {
                return reason
            }
        }
    }

    /**
     * beta1.0.51: dynamic per-device NEW-session quota (TCP + UDP share it —
     * no ratio), evaluated inside the reserve critical section so admission
     * decisions are consistent.
     *
     *  - ≤2 devices → the shared dynamic quota (floats 350-400; small
     *    explicit test configs keep their own static ceiling);
     *  - ≥3 devices → fair share of the shared session budget
     *    (maxTcpSessions / N), floored at PRESSURE_MIN_QUOTA_PER_DEVICE (200)
     *    — "资源占满时最少两百" — and the global cap binds first;
     *  - congestion (PROTECT) overlays CONGESTION_QUOTA_PER_DEVICE (300) —
     *    "拥堵时 300".
     *
     * Only NEW sessions are gated; a session that outlives a quota cut is
     * never closed by this mechanism. Loopback self-test IPs never count
     * toward N.
     */
    internal fun perClientQuotaFor(deviceCountIncludingNew: Int): Int {
        // beta1.0.51: big profiles float on the shared dynamic quota; small
        // explicit configs (unit tests) stay authoritative at their own value.
        val cap = if (config.maxTcpSessionsPerClient >= PER_DEVICE_MIN) {
            dynamicPerDeviceQuota
        } else {
            config.maxTcpSessionsPerClient
        }
        val base = if (deviceCountIncludingNew <= 2) {
            cap
        } else {
            minOf(
                cap,
                maxOf(PRESSURE_MIN_QUOTA_PER_DEVICE, config.maxTcpSessions / deviceCountIncludingNew)
            )
        }
        // congestion overlay — tightens NEW-session admission only; existing
        // sessions and the exit path are untouched. For real (big) profiles
        // the result never drops below the full-pressure floor of 200: the
        // overlay is 300 and the fair-share floor is 200.
        return if (congestionActive.get()) minOf(base, CONGESTION_QUOTA_PER_DEVICE) else base
    }

    /** v1.4.9: real downstream devices counted for the quota tier (loopback excluded). */
    internal fun quotaDeviceCount(clientIp: String, isNewSource: Boolean): Int {
        var count = 0
        for (ip in activeByClient.keys) {
            if (!isLoopbackIp(ip)) count++
        }
        if (isNewSource && !isLoopbackIp(clientIp)) count++
        return count
    }

    // Both entry points share the existing global CAS budget. Per-client
    // quotas, pressure policy, UDP control-slot accounting and wire behavior stay intact.
    private fun tryReserveSessionSlot(): Boolean {
        while (true) {
            val current = activeSessions.get()
            if (current >= minOf(config.maxTcpSessions,ioGroups*NioRelayPool.CAP)) return false
            if (activeSessions.compareAndSet(current, current + 1)) return true
        }
    }

    /** Returns the rejection reason, or null when the connection is admitted. */
    private fun reserveConnection(clientIp: String): String? {
        var pressureLog: String? = null
        val reason = synchronized(sessionQuotaLock) {
            if (!running.get()) return@synchronized "server stopping"
            if (!tryReserveSessionSlot()) {
                quotaWaitAttempts.incrementAndGet()
                return@synchronized "global session limit reached"
            }
            activeConnections.incrementAndGet()

            // enters only after sessions hold ≥95% of the shared budget for 15s
            // (filters short CPU spikes), leaves only after <95% holds for 5min
            val poolLevel = activeSessions.get()
            val now = elapsedRealtimeMs()
            if (poolLevel * 100 >= config.maxTcpSessions * 95) {
                lowPressureSinceMs.set(0L)
                if (highPressureSinceMs.get() == 0L) highPressureSinceMs.set(now)
                if (!congestionActive.get() &&
                    now - highPressureSinceMs.get() >= PROTECT_ENTER_SUSTAIN_MS &&
                    congestionActive.compareAndSet(false, true)
                ) {
                    pressureLog = "Extreme pressure PROTECT engaged (sessions $poolLevel/${config.maxTcpSessions} >= 95% for 15s): " +
                        "per-device NEW-session admission tightened to ${config.congestionQuotaPerClient}; established connections are unaffected"
                }
            } else {
                highPressureSinceMs.set(0L)
                if (poolLevel * 100 < config.maxTcpSessions * 95) {
                    if (lowPressureSinceMs.get() == 0L) lowPressureSinceMs.set(now)
                    if (congestionActive.get() &&
                        now - lowPressureSinceMs.get() >= PROTECT_EXIT_SUSTAIN_MS &&
                        congestionActive.compareAndSet(true, false)
                    ) {
                        pressureLog = "Pressure eased RECOVER (sessions <95% for 5min): normal per-device admission restored"
                    }
                } else {
                    lowPressureSinceMs.set(0L)
                }
            }

            var reserved = false
            activeByClient.compute(clientIp) { _, existing ->
                val counter = existing ?: AtomicInteger(0)
                // A brand-new IP is not in activeByClient yet — count it; the
                // loopback self-test never inflates the device count.
                val deviceCount = quotaDeviceCount(clientIp, existing == null)
                // activeByClient already includes UDP control connections.
                if (counter.get() < perClientQuotaFor(deviceCount)) {
                    counter.incrementAndGet()
                    reserved = true
                }
                if (counter.get() == 0) null else counter
            }
            if (!reserved) {
                activeSessions.decrementAndGet()
                activeConnections.decrementAndGet()
                quotaWaitAttempts.incrementAndGet()
                return@synchronized "per-client connection limit reached"
            }
            null
        }

        // External logger may call back into UI; never hold the quota lock.
        pressureLog?.let { log(ProxyLogLevel.WARN, it) }
        return reason
    }

    private fun releaseConnection(clientIp: String) = synchronized(sessionQuotaLock) {
        activeSessions.decrementAndGet()
        activeConnections.decrementAndGet()
        activeByClient.computeIfPresent(clientIp) { _, counter ->
            if (counter.decrementAndGet() <= 0) null else counter
        }
        sessionQuotaLock.notifyAll()
        Unit
    }

    /**
     * beta1.0.51: per-device UDP ceiling = that device's live SHARED session
     * quota — NO TCP:UDP ratio (user contract: TCP 和 UDP 不设比例), clamped by
     * the profile's per-device UDP cap. Field data: a PC game holds 30-50 UDP
     * endpoints, a phone/tablet game 20-30 — the old sessions/3 ration (46-53)
     * starved exactly those apps while the single-packet probe still passed.
     */
    private fun udpPerDeviceCap(clientIp: String): Int {
        val sessionCap = perClientQuotaFor(quotaDeviceCount(clientIp, false))
        return minOf(config.maxUdpAssociationsPerClient, sessionCap)
    }

    /**
     * v1.5.45 (beta1.0.1): UDP admission budget. Returns the rejection reason,
     * or null when the association may start. Rejections are surfaced to the
     * client as a SOCKS5 general failure (see handleUdpAssociate), never as a
     * silent hang — third-party clients retry blindly on timeouts.
     */
    // UDP control already owns the logical session slot. This counts only
    // the independent UDP subset, not a second logical session.
    private fun reserveUdp(clientIp: String): String? = synchronized(sessionQuotaLock) {
        if (!running.get()) return@synchronized "server stopping"
        if (activeUdpGlobal.get()>=config.maxUdpAssociations ||
            (activeUdpByClient[clientIp]?.get() ?: 0)>=udpPerDeviceCap(clientIp)) return@synchronized "UDP association limit reached"
        activeUdpGlobal.incrementAndGet()
        activeUdpByClient.computeIfAbsent(clientIp){AtomicInteger(0)}.incrementAndGet()
        null
    }
    private fun releaseUdp(clientIp: String) = synchronized(sessionQuotaLock) {
        activeUdpGlobal.decrementAndGet()
        activeUdpByClient.computeIfPresent(clientIp) { _, counter -> if(counter.decrementAndGet()<=0)null else counter }
        Unit
    }

    private fun rejectClient(client: Socket, clientIp: String, reason: String, error: Throwable? = null) {
        // v0.6.6: one terminal reason per connection. Retrying reserveConnection
        // inside awaitQuotaSlot only increments quotaWaitAttempts; a connection
        // that eventually succeeds is never counted as a rejection.
        when (reason) {
            "global session limit reached" -> rejectedGlobalLimit.incrementAndGet()
            "per-client connection limit reached" -> rejectedPerClientLimit.incrementAndGet()
        }
        rejectedConnections.incrementAndGet()
        // forced RST to tun2socks ("connection was forcibly closed by the
        // be gone — never let this throw.
        try {
            client.getOutputStream().write(byteArrayOf(0x05, (0xFF).toByte()))
            client.getOutputStream().flush()
        } catch (_: Exception) {
        }
        tryClose(client)
        // Read only the three values the log needs. A full metrics() copy of
        // the whole activeByClient map per rejected handshake is pure
        // allocation churn under a reject storm.
        log(
            ProxyLogLevel.WARN,
            "Rejected client $clientIp: $reason " +
                "(sessions=${activeSessions.get()}/${config.maxTcpSessions} shared TCP+UDP, " +
                "client=${activeByClient[clientIp]?.get() ?: 0}/${config.maxTcpSessionsPerClient}, " +
                "executor=${clientPool?.activeCount ?: 0}/${config.maxThreads})",
            error
        )
    }

    private fun handleClient(client: Socket, lease: SessionLease, laneTag: String = "A") {
        val clientIp = lease.clientIp
        val clientId = "$clientIp:${client.port}#${connectionSequence.incrementAndGet()}(lane $laneTag lease=${lease.id})"
        // v0.8.1: brute-force guard. RFC 1929 has no failure limit of its
        // own; an in-subnet host (or a local app via 127.0.0.1) could guess
        // credentials forever. After 10 consecutive failures from one IP the
        // connection is dropped at the greeting stage until a success resets
        // the streak. No sleeps — the worker pool is never held hostage.
        var handedOff=false
        var ticket: NioRelayPool.Ticket?=null
        try {
        val failure=authFailureStreaks[clientIp]
        if(failure!=null && elapsedRealtimeMs()-failure.last>=AUTH_COOLDOWN_MS) authFailureStreaks.remove(clientIp,failure)
        if ((authFailureStreaks[clientIp]?.count ?: 0) >= kAuthFailureLimit) {
            log(ProxyLogLevel.WARN, "[$clientId] auth failure limit reached; dropping before negotiation")
            return
        }
            val input = client.getInputStream()
            val output = client.getOutputStream()
            val greeting = Socks5Parser.readGreeting(input)
            // must offer the 0x02 method; offering nothing is rejected (no no-auth fallback — an open
            if (!greeting.supportsUserPass) {
                output.write(Socks5Parser.buildMethodSelection(Socks5Parser.METHOD_NOT_ACCEPTABLE))
                output.flush()
                log(ProxyLogLevel.WARN, "[$clientId] Client did not offer username/password authentication")
                return
            }

            output.write(Socks5Parser.buildMethodSelection(Socks5Parser.METHOD_USERPASS))
            output.flush()
            val (givenUser, givenPass) = Socks5Parser.readUserPass(input)
            val credentials = config
            val authOk = givenUser == credentials.socksUser && givenPass == credentials.socksPass
            output.write(Socks5Parser.buildUserPassReply(success = authOk))
            output.flush()
            if (!authOk) {
                // v1.5.43: don't leak which side mismatched in the log.
                authFailureStreaks.compute(clientIp) { _, old -> AuthFailure((old?.count ?: 0)+1, elapsedRealtimeMs()) }
                log(ProxyLogLevel.WARN, "[$clientId] Incorrect SOCKS5 account or password; connection rejected.")
                return
            }
            authFailureStreaks.remove(clientIp)
            log(ProxyLogLevel.DEBUG, "[$clientId] SOCKS5 authentication passed.")

            val request = try {
                Socks5Parser.readRequest(input)
            } catch (error: Socks5Parser.ProtocolException) {
                sendReply(output, error.replyCode)
                throw error
            }

            if(request.command==Socks5Parser.COMMAND_CONNECT || request.command==Socks5Parser.COMMAND_UDP_ASSOCIATE) {
                ticket=ioPool.reserve()
                if(ticket==null){sendReply(output,Socks5Parser.REPLY_GENERAL_FAILURE);return}
            }
            when (request.command) {
                Socks5Parser.COMMAND_CONNECT -> {
                    if (request.targetPort == 0) {
                        val sent = sendReply(output, Socks5Parser.REPLY_GENERAL_FAILURE)
                        log(ProxyLogLevel.DEBUG, "[$clientId] invalid-target-port=0 REP=1 sent=$sent")
                        return
                    }
                    handedOff=handleTcpConnect(client, output, request, clientId, lease,ticket!!)
                }
                Socks5Parser.COMMAND_UDP_ASSOCIATE ->
                    handedOff=handleUdpAssociate(client, output, clientIp, clientId, lease,ticket!!)
                else -> {
                    sendReply(output, Socks5Parser.REPLY_COMMAND_NOT_SUPPORTED)
                    log(ProxyLogLevel.WARN, "[$clientId] Unsupported command: ${request.command}")
                }
            }
        } catch (error: EOFException) {
            log(ProxyLogLevel.DEBUG, "[$clientId] Client closed during SOCKS negotiation")
        } catch (error: SocketTimeoutException) {
            log(ProxyLogLevel.WARN, "[$clientId] SOCKS negotiation timed out")
        } catch (error: Socks5Parser.ProtocolException) {
            log(ProxyLogLevel.WARN, "[$clientId] Invalid SOCKS request: ${error.message}")
        } catch (error: Exception) {
            if (running.get()) log(ProxyLogLevel.ERROR, "[$clientId] Client error", error)
        } finally {
            ticket?.close()
            if(!handedOff) finishClient(client,lease)
        }
    }

    private fun handleTcpConnect(
        client: Socket,
        output: OutputStream,
        request: Socks5Parser.Request,
        clientId: String,
        lease: SessionLease, ticket: NioRelayPool.Ticket
    ): Boolean {
        var target: Socket? = null
        var session: TcpSession? = null
        var handedOff=false
        var stage = "PRE_CONNECT"
        val started = elapsedRealtimeMs()
        var connectStart: Long? = null
        try {
            val socket = SocketChannel.open().socket()
            target = socket
            socket.tcpNoDelay = true
            socket.keepAlive = true
            val tracked = synchronized(sessionQuotaLock) {
                if (!running.get()) false else { activeTargetSockets.add(socket); true }
            }
            if (!tracked) {
                log(ProxyLogLevel.DEBUG, "[$clientId] target-dial cancelled before connect")
                return false
            }
            stage = "TARGET_CONNECT"
            connectStart = elapsedRealtimeMs()
            dialSocket(socket, InetSocketAddress(request.targetHost, request.targetPort), config.connectTimeoutMs)
            val connectMs = elapsedRealtimeMs() - connectStart
            stage = "SESSION_SETUP"
            val connected = TcpSession(client, socket, lease)
            val published = synchronized(sessionQuotaLock) {
                if (!running.get()) false else { activeTcpSessions.add(connected); true }
            }
            if (!published) {
                log(ProxyLogLevel.DEBUG, "[$clientId] target-dial cancelled after connect elapsed=${connectMs}ms")
                return false
            }
            session = connected
            stage = "REPLY"
            log(ProxyLogLevel.DEBUG, "[$clientId] TCP connected to ${request.targetHost}:${request.targetPort} in ${connectMs}ms")
            stage = "STREAM"
            val a=client.channel ?: throw IOException("client has no SocketChannel")
            val b=socket.channel ?: throw IOException("target has no SocketChannel")
            handedOff=ioPool.submitReserved(ticket,a,b,{config.tcpIdleTimeoutMs},initialReply=Socks5Parser.buildReply(Socks5Parser.REPLY_SUCCEEDED)) { failure ->
                if(failure!=null && running.get()) noteIoFailure(failure)
                connected.close()
            }
            if(!handedOff && running.get()) log(ProxyLogLevel.WARN,"[$clientId] IO admission unavailable")
            return handedOff
        } catch (error: Exception) {
            val cancelled = !running.get()
            val targetFailure = stage == "TARGET_CONNECT" && !cancelled
            val reply = if (!cancelled && session == null) {
                if (targetFailure) mapConnectErrorToReply(error) else Socks5Parser.REPLY_GENERAL_FAILURE
            } else null
            val sent = reply?.let { sendReply(output, it) } ?: false
            val elapsed = elapsedRealtimeMs() - (connectStart ?: started)
            val level = if (cancelled || (targetFailure && isOrdinaryTargetFailure(error)))
                ProxyLogLevel.DEBUG else ProxyLogLevel.ERROR
            log(level, "[$clientId] TCP $stage to ${request.targetHost}:${request.targetPort} " +
                "end=${if (cancelled) "cancelled" else if (targetFailure) "target-failure" else "local-failure"} " +
                "elapsed=${elapsed}ms exception=${error.javaClass.simpleName} REP=$reply sent=$sent", error)
            return false
        } finally {
            if(!handedOff){session?.close() ?: tryClose(target);target?.let{activeTargetSockets.remove(it)}}
        }
    }

    private fun handleUdpAssociate(
        client: Socket,
        output: OutputStream,
        clientIp: String,
        clientId: String,
        controlLease: SessionLease, ticket: NioRelayPool.Ticket
    ): Boolean {
        var association: UdpAssociation? = null
        var handedOff=false
        val udpReject = reserveUdp(clientIp)
        if (udpReject != null) {
            rejectedConnections.incrementAndGet()
            sendReply(output, Socks5Parser.REPLY_GENERAL_FAILURE)
            log(ProxyLogLevel.WARN, "[$clientId] UDP ASSOCIATE refused: $udpReject")
            return false
        }
        val lease = SessionLease(clientIp, true)
        try {
            val controlLocal = runCatching { client.localAddress }.getOrNull()
            fun bindRelay(address: InetAddress?): DatagramChannel {
                val ch=DatagramChannel.open()
                try {
                    if(address!=null)ch.socket().reuseAddress=true
                    ch.socket().bind(if(address!=null) InetSocketAddress(address,0) else InetSocketAddress(0))
                    return ch
                } catch(e:Exception){ch.close();throw e}
            }
            val relaySocket=if(controlLocal is java.net.Inet4Address && !controlLocal.isAnyLocalAddress)
                runCatching{bindRelay(controlLocal)}.getOrElse{bindRelay(null)} else bindRelay(null)
            val bndAddr = if (controlLocal is java.net.Inet4Address &&
                !controlLocal.isAnyLocalAddress
            ) controlLocal.address else null
            val associationId = udpAssociationSequence.incrementAndGet()
            val created = try { UdpAssociation(associationId, relaySocket, clientIp, lease, client) }
            catch (error: Exception) { relaySocket.close(); throw error }
            association = created
            udpAssociations[associationId] = created
            if (!running.get()) return false // finally releases the late association

            log(
                ProxyLogLevel.DEBUG,
                "[$clientId] [compat] UDP ASSOCIATE reply port ${relaySocket.socket().localPort}" +
                    (if (bndAddr != null)
                        ", BND.ADDR=${controlLocal?.hostAddress} (local address facing this client)"
                    else "(bind failed or not IPv4, falling back to 0.0.0.0)")
            )
            log(
                ProxyLogLevel.DEBUG,
                "[$clientId] UDP association #$associationId listening on port ${relaySocket.socket().localPort}"
            )
            val channel=client.channel ?: throw IOException("UDP control has no channel")
            handedOff=ioPool.submitDatagrams(ticket,channel,created,initialReply=Socks5Parser.buildReply(Socks5Parser.REPLY_SUCCEEDED, relaySocket.socket().localPort, bndAddr)){ failure ->
                if(failure!=null && running.get()) log(ProxyLogLevel.DEBUG,"[$clientId] UDP control ended: ${failure.javaClass.simpleName}")
                created.close();finishClient(client,controlLease)
            }
            return handedOff
        } catch (error: Exception) {
            if (association == null && running.get()) sendReply(output, Socks5Parser.REPLY_GENERAL_FAILURE)
            if (running.get()) log(ProxyLogLevel.ERROR, "[$clientId] UDP association failed", error)
            return false
        } finally {
            if (!handedOff && association == null) {
                // v1.5.45: the UDP slot was reserved but the association never
                // started (socket creation threw) — hand the slot back.
                lease.close()
            } else if(!handedOff) {
                association?.close()
            }
        }
    }

    private fun finishClient(client: Socket, lease: SessionLease) {
        activeClientSockets.remove(client);tryClose(client);lease.close()
    }
    private inner class TcpSession(private val client: Socket, private val target: Socket, private val lease: SessionLease) {
        private val closed=AtomicBoolean(false)
        fun close(){
            if(!closed.compareAndSet(false,true))return
            activeTcpSessions.remove(this);activeTargetSockets.remove(target);tryClose(target)
            finishClient(client,lease)
        }
    }

    private data class UdpTargetKey(val source: InetSocketAddress, val address: InetAddress, val port: Int)
    // Independent FD budget: 32 targets per association, 512 per host.
    private val udpTargetCount=AtomicInteger(0)
    private val udpDrops=AtomicLong(0)
    private fun reserveTarget(): Boolean {
        while(true){val n=udpTargetCount.get();if(n>=2048)return false;if(udpTargetCount.compareAndSet(n,n+1))return true}
    }
    private data class UdpTarget(val channel: DatagramChannel, val key: SelectionKey, var last: Long)
    private data class ResolvedUdp(val key: UdpTargetKey,val payload: ByteArray)
    private inner class UdpAssociation(
        private val associationId: Long,
        private val relaySocket: DatagramChannel,
        internal val clientIp: String,
        private val lease: SessionLease,
        private val control: Socket
    ): NioRelayPool.DatagramHandler {
        private val open=AtomicBoolean(true)
        @Volatile private var wakeOwner: () -> Unit = {}
        override fun bindWake(wake: () -> Unit) { wakeOwner=wake }
        private val targetSockets=HashMap<UdpTargetKey,UdpTarget>()
        private val resolved=java.util.ArrayDeque<ResolvedUdp>()
        private var resolving=0
        private lateinit var attach: (DatagramChannel,(ByteBuffer)->Unit)->SelectionKey
        @Volatile var lastActivity=elapsedRealtimeMs()
            private set
        init { relaySocket.socket().receiveBufferSize=128*1024;relaySocket.socket().sendBufferSize=128*1024 }
        @Synchronized override fun register(selector: Selector, attach: (DatagramChannel,(ByteBuffer)->Unit)->SelectionKey) {
            if(!open.get())throw IOException("UDP association closed")
            this.attach=attach;attach(relaySocket){buffer->readRelay(buffer)}
        }
        @Synchronized private fun readRelay(buffer: ByteBuffer) {
            if(!open.get())return
            repeat(8) {
                buffer.clear();val source=relaySocket.receive(buffer) as? InetSocketAddress ?: return
                if(source.address.hostAddress!=clientIp){udpDrops.incrementAndGet();return@repeat}
                val n=buffer.position();val data=buffer.array()
                val header=Socks5Parser.parseUdpHeader(data,n)
                if(header==null || header.headerLength>=n){udpDrops.incrementAndGet();return@repeat}
                val payload=data.copyOfRange(header.headerLength,n)
                lastActivity=elapsedRealtimeMs()
                if(header.addressType==3) {
                    // DNS can block: reuse the bounded Dial executor, never
                    // resolve domain names on the shared Selector worker.
                    if(resolving+resolved.size>=8){udpDrops.incrementAndGet();return@repeat}
                    val executor=clientPool ?: return@repeat
                    resolving++
                    try { executor.execute {
                        val address=runCatching{InetAddress.getByName(header.targetHost)}.getOrNull()
                        synchronized(this) {
                            resolving--
                            if(open.get() && address!=null)resolved.add(ResolvedUdp(UdpTargetKey(source,address,header.targetPort),payload))
                            else if(open.get())udpDrops.incrementAndGet()
                            Unit
                        }
                        wakeOwner()
                    } } catch(_:RejectedExecutionException){resolving--;udpDrops.incrementAndGet()}
                } else {
                    val address=runCatching{InetAddress.getByName(header.targetHost)}.getOrNull()
                    if(address==null)udpDrops.incrementAndGet() else sendTarget(UdpTargetKey(source,address,header.targetPort),payload)
                }
            }
        }
        private fun removeTarget(key:UdpTargetKey) {
            val old=targetSockets.remove(key)?:return
            old.key.cancel();runCatching{old.channel.close()};udpTargetCount.decrementAndGet()
        }
        private fun sendTarget(key:UdpTargetKey,payload:ByteArray) {
            if(!open.get())return
            var target=targetSockets[key]
            if(target==null) {
                if(targetSockets.size>=32 || !reserveTarget()){udpDrops.incrementAndGet();return}
                var ch:DatagramChannel?=null
                try {
                    val created=DatagramChannel.open();ch=created
                    created.socket().receiveBufferSize=128*1024;created.socket().sendBufferSize=128*1024
                    created.configureBlocking(false);created.connect(InetSocketAddress(key.address,key.port))
                    val sk=attach(created){buffer->readTarget(key,buffer)}
                    target=UdpTarget(created,sk,elapsedRealtimeMs());targetSockets[key]=target
                } catch(_:Exception){runCatching{ch?.close()};udpTargetCount.decrementAndGet();udpDrops.incrementAndGet();return}
            }
            try {
                if(target.channel.write(ByteBuffer.wrap(payload))==payload.size){target.last=elapsedRealtimeMs();lastActivity=target.last}
                else udpDrops.incrementAndGet()
            } catch(_:Exception){removeTarget(key);udpDrops.incrementAndGet()}
        }
        @Synchronized private fun readTarget(key:UdpTargetKey,buffer:ByteBuffer) {
            val target=targetSockets[key]?:return
            if(!open.get())return
            try { repeat(8) {
                buffer.clear();val from=target.channel.receive(buffer) as? InetSocketAddress ?: return
                val n=buffer.position();val header=Socks5Parser.buildUdpHeader(from.address,from.port)
                if(n+header.size>65507){udpDrops.incrementAndGet();return@repeat}
                val out=ByteArray(n+header.size);header.copyInto(out);buffer.array().copyInto(out,header.size,0,n)
                target.last=elapsedRealtimeMs();lastActivity=target.last
                if(relaySocket.send(ByteBuffer.wrap(out),key.source)!=out.size)udpDrops.incrementAndGet()
            } } catch(_:Exception){removeTarget(key);udpDrops.incrementAndGet()}
        }
        @Synchronized override fun maintain(now:Long) {
            if(!open.get())return
            if(now-lastActivity>=config.udpIdleTimeoutMs){close();return}
            while(resolved.isNotEmpty()){val p=resolved.removeFirst();sendTarget(p.key,p.payload)}
            targetSockets.entries.filter{now-it.value.last>=2L*config.udpTargetTimeoutMs}.map{it.key}.forEach{removeTarget(it)}
        }
        @Synchronized override fun close() {
            if(!open.compareAndSet(true,false))return
            try {
                udpAssociations.remove(associationId,this)
                targetSockets.keys.toList().forEach{removeTarget(it)};resolved.clear()
                runCatching{relaySocket.close()};tryClose(control)
                wakeOwner()
            } finally {lease.close()}
        }
    }

    private fun sendReply(
        output: OutputStream,
        replyCode: Int,
        bindPort: Int = 0,
        bindAddress: ByteArray? = null
    ): Boolean {
        return try {
            output.write(Socks5Parser.buildReply(replyCode, bindPort, bindAddress))
            output.flush()
            true
        } catch (_: Exception) {
            replyWriteFailures.incrementAndGet()
            false
        }
    }

    private fun logMetrics(prefix: String) {
        // under short-connection bursts; counters below stay lock-free.
        val now = elapsedRealtimeMs()
        val last = lastMetricsLogAt.get()
        if (last != 0L && now - last < 15_000L) return
        if (!lastMetricsLogAt.compareAndSet(last, now)) return
        val snapshot = metrics()
        log(
            ProxyLogLevel.DEBUG,
            "$prefix (active=${snapshot.activeConnections}, clients=${snapshot.activeByClient}, " +
                "tcp=${snapshot.activeTcpSessions}, udp=${snapshot.activeUdpAssociations}, " +
                "coord slots=${snapshot.reservedSlots}/${snapshot.slotLimit}, " +
                "control-reserved=${snapshot.activeConnections}, udp-subset=${snapshot.udpReservedSlots}, udp-targets=${udpTargetCount.get()}, udp-drops=${udpDrops.get()}, " +
                "quota-balance=${snapshot.reservedSlots - snapshot.activeConnections}, " +
                "workers=${snapshot.executorActiveThreads}/${snapshot.executorPoolSize}, " +
                "rejected=${snapshot.rejectedConnections}" +
                " [global=${rejectedGlobalLimit.get()}, perClient=${rejectedPerClientLimit.get()}, " +
                "pool=${rejectedPoolSaturated.get()}, " +
                "quota-wait-attempts=${quotaWaitAttempts.get()}, " +
                "reply-write-fail=${replyWriteFailures.get()}])"
        )
    }

    private fun log(level: ProxyLogLevel, message: String, error: Throwable? = null) {
        logger.log(level, message, error)
    }

    private fun tryClose(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
    }

}
