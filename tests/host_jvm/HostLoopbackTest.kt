package com.linkhelm.app
import java.net.*
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private val ip = InetAddress.getByName("127.0.0.1")
private const val user = "testuser01"
private const val pass = "testpass01"
private fun waitFor(label: String, f: () -> Boolean) {
    val end = System.nanoTime() + 5_000_000_000L
    while (!f()) { check(System.nanoTime() < end) { "timeout: $label" }; Thread.sleep(20) }
}
private fun auth(port: Int, password: String = pass, selectable: Boolean = false): Socket {
    val s = (if (selectable) SocketChannel.open(InetSocketAddress(ip,port)).socket() else Socket(ip,port)).apply { soTimeout = 3000; tcpNoDelay = true }
    try {
        val out = s.getOutputStream(); val input = s.getInputStream()
        out.write(byteArrayOf(5,1,2)); out.flush()
        check(input.readNBytes(2).contentEquals(byteArrayOf(5,2)))
        val u = user.toByteArray(); val p = password.toByteArray()
        out.write(byteArrayOf(1,u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p); out.flush()
        val r = input.readNBytes(2)
        check(r.size == 2 && r[0] == 1.toByte() && (r[1] == 0.toByte()) == (password == pass))
        return s
    } catch(e: Throwable) { s.close(); throw e }
}
private fun request(s: Socket, cmd: Int, port: Int): Int {
    s.getOutputStream().apply {
        write(byteArrayOf(5,cmd.toByte(),0,1,127,0,0,1,(port shr 8).toByte(),port.toByte())); flush()
    }
    val r = s.getInputStream().readNBytes(10)
    check(r.size == 10 && r[0] == 5.toByte() && r[1] == 0.toByte() && r[3] == 1.toByte()) { "reply: ${r.joinToString()}" }
    return ((r[8].toInt() and 255) shl 8) or (r[9].toInt() and 255)
}
private fun tcpEcho(s: Socket, text: String) {
    val b = text.toByteArray(); s.getOutputStream().apply { write(b); flush() }
    check(s.getInputStream().readNBytes(b.size).contentEquals(b))
}
private fun udpEcho(relay: Int, target: Int, text: String) {
    DatagramSocket(0,ip).use { s ->
        s.soTimeout = 3000
        val b = text.toByteArray(); val d = Socks5Parser.buildUdpHeader(ip,target) + b
        s.send(DatagramPacket(d,d.size,ip,relay))
        val r = DatagramPacket(ByteArray(1024),1024); s.receive(r)
        val h = Socks5Parser.parseUdpHeader(r.data,r.length) ?: error("bad UDP reply")
        check(r.data.copyOfRange(h.headerLength,r.length).contentEquals(b))
    }
}
// A single selector services four independent SOCKS5 TCP streams. This
// is real local I/O multiplexing, NOT multiplexing over one wire connection.
private fun selectorExperiment(port: Int, target: Int) {
    val sockets = mutableListOf<Socket>()
    try {
        Selector.open().use { selector ->
            val expected = (0..3).map { n -> "selector-stream-$n".toByteArray() }
            val buffers = expected.map { ByteBuffer.allocate(it.size) }
            repeat(4) { n ->
                val s = auth(port, selectable=true); sockets += s
                request(s,1,target)
                s.getOutputStream().write(expected[n]); s.getOutputStream().flush()
                val ch = s.channel; ch.configureBlocking(false)
                ch.register(selector,SelectionKey.OP_READ,n)
            }
            var done = 0
            val end = System.nanoTime() + 5_000_000_000L
            while (done < 4) {
                check(System.nanoTime() < end) { "selector timeout" }
                selector.select(100)
                val it = selector.selectedKeys().iterator()
                while (it.hasNext()) {
                    val key = it.next(); it.remove()
                    val n = key.attachment() as Int
                    val read = (key.channel() as SocketChannel).read(buffers[n])
                    check(read >= 0)
                    if (!buffers[n].hasRemaining()) {
                        check(buffers[n].array().contentEquals(expected[n]))
                        key.cancel(); done++
                    }
                }
            }
        }
    } finally { sockets.forEach { runCatching { it.close() } } }
}
// Competing control admission and UDP reservations from both accept loops.
// Global cap 32 deliberately exceeds the per-device cap of 8.
private fun mixedQuotaStress(target: Int, udpTarget: Int) {
    val proxy = ProxyServer(ProxyServer.Config(port=0,secondaryPort=0,bindAddress="127.0.0.1",
        coreThreads=4,maxThreads=32,maxConnectionsPerClient=8,maxTcpSessions=32,
        maxTcpSessionsPerClient=8,maxUdpAssociations=32,maxUdpAssociationsPerClient=8,
        handshakeTimeoutMs=3000,connectTimeoutMs=3000,
        udpTargetTimeoutMs=1000,socksUser=user,socksPass=pass))
    val pool=Executors.newFixedThreadPool(12)
    try {
        proxy.start(); check(proxy.awaitStarted())
        val primary=ProxyServer::class.java.getDeclaredField("listeningPort").let { it.isAccessible=true; it.getInt(proxy) }
        waitFor("second listener") { proxy.secondaryListeningPort > 0 }
        val secondary=proxy.secondaryListeningPort
        var admitted=0; var rejected=0
        repeat(10) { round ->
            val controls=(0..3).map { auth(if(it%2==0) primary else secondary) }
            waitFor("four controls") { proxy.metrics().reservedSlots==4 }
            val start=CountDownLatch(1)
            val sample=AtomicBoolean(true); val fault=AtomicReference<Throwable?>(null)
            val monitor=thread(isDaemon=true) {
                while(sample.get()) {
                    try { val m=proxy.metrics(); check(m.reservedSlots<=8 && m.reservedSlots==m.activeConnections && m.udpReservedSlots<=m.activeConnections) }
                    catch(e: Throwable) { fault.compareAndSet(null,e) }
                    Thread.yield()
                }
            }
            val udpF=controls.map { s -> pool.submit<Int?> {
                start.await(); try { request(s,3,0) } catch(e: Exception) { s.close(); null }
            } }
            val tcpF=(0..7).map { n -> pool.submit<Socket?> {
                start.await(); var s: Socket?=null
                try { s=auth(if(n%2==0) primary else secondary); request(s,1,target); s }
                catch(e: Exception) { s?.close(); null }
            } }
            start.countDown()
            val us=udpF.map { it.get(10,TimeUnit.SECONDS) }
            val ts=tcpF.map { it.get(10,TimeUnit.SECONDS) }
            try {
                admitted+=us.count { it!=null }+ts.count { it!=null }
                rejected+=us.count { it==null }+ts.count { it==null }
                us.forEachIndexed { n,port -> if(port!=null) udpEcho(port,udpTarget,"mixed-udp-$round-$n") }
                ts.forEachIndexed { n,s -> if(s!=null) tcpEcho(s,"mixed-tcp-$round-$n") }
                check(us.any { it!=null } || ts.any { it!=null })
                val m=proxy.metrics(); check(m.reservedSlots<=8 && m.reservedSlots==m.activeConnections && m.udpReservedSlots<=m.activeConnections)
            } finally {
                sample.set(false); monitor.join(); controls.forEach { it.close() }; ts.forEach { it?.close() }
            }
            fault.get()?.let { throw it }
            waitFor("mixed release") { proxy.metrics().let { it.reservedSlots==0 && it.activeConnections==0 && it.udpReservedSlots==0 } }
        }
        check(admitted>0 && rejected>0)
        println("PASS 10 mixed TCP/UDP admission rounds (120 competing attempts, per-client cap 8; primary + secondary, all drain)")
        val s=auth(primary); request(s,1,target); proxy.stop(); s.close()
        waitFor("mixed host stopped") { proxy.metrics().reservedSlots==0 }
    } finally { proxy.stop(); pool.shutdownNow() }
}
// Injection only at the existing target-dial boundary; refusal and success use real TCP.
private fun targetFailureRegression(echoPort: Int) {
    val messages = java.util.concurrent.ConcurrentLinkedQueue<String>()
    val dialEntered = CountDownLatch(1)
    val timeoutPort = 1
    val unreachablePort = 3
    val stoppingPort = 5
    check(echoPort !in listOf(timeoutPort,unreachablePort,stoppingPort))
    val proxy=ProxyServer(ProxyServer.Config(port=0,bindAddress="127.0.0.1",
        coreThreads=2,maxThreads=8,maxConnectionsPerClient=8,maxTcpSessions=8,
        maxTcpSessionsPerClient=8,maxUdpAssociations=8,maxUdpAssociationsPerClient=8,
        handshakeTimeoutMs=3000,connectTimeoutMs=3000,
        socksUser=user,socksPass=pass), ProxyLogger { _, msg, _ -> messages.add(msg) }) { socket, address, timeout ->
        when(address.port) {
            timeoutPort -> throw SocketTimeoutException("injected target timeout")
            unreachablePort -> throw NoRouteToHostException("injected no route")
            stoppingPort -> {
                dialEntered.countDown()
                val deadline=System.nanoTime()+5_000_000_000L
                while(!socket.isClosed && System.nanoTime()<deadline) {
                    try { Thread.sleep(10) } catch(_:InterruptedException) { }
                }
                check(socket.isClosed) { "Stop did not close the registered dial socket" }
                throw SocketException("closed during stop")
            }
            else -> socket.connect(address,timeout)
        }
    }
    fun reply(s: Socket, port: Int): Int {
        s.getOutputStream().apply { write(byteArrayOf(5,1,0,1,127,0,0,1,(port shr 8).toByte(),port.toByte())); flush() }
        val r=s.getInputStream().readNBytes(10)
        check(r.size==10 && r[0]==5.toByte())
        return r[1].toInt() and 255
    }
    try {
        proxy.start(); check(proxy.awaitStarted())
        val port=ProxyServer::class.java.getDeclaredField("listeningPort").let{it.isAccessible=true;it.getInt(proxy)}
        val refusedPort=ServerSocket(0,1,ip).use { it.localPort }
        for ((target,expected) in listOf(0 to 1,timeoutPort to 6,unreachablePort to 3,refusedPort to 5)) {
            auth(port).use { check(reply(it,target)==expected) }
            waitFor("failed target lease released") { proxy.metrics().reservedSlots==0 }
            auth(port).use { request(it,1,echoPort); tcpEcho(it,"after-failure-$expected") }
            waitFor("successful target lease released") { proxy.metrics().reservedSlots==0 }
        }
        check(messages.any { "invalid-target-port=0 REP=1 sent=true" in it })
        check(messages.any { "end=target-failure" in it && "exception=SocketTimeoutException REP=6 sent=true" in it })
        check(messages.any { "exception=NoRouteToHostException REP=3 sent=true" in it })
        check(messages.any { "exception=ConnectException REP=5 sent=true" in it })
        auth(port).use { s ->
            s.getOutputStream().apply { write(byteArrayOf(5,1,0,1,127,0,0,1,0,stoppingPort.toByte())); flush() }
            check(dialEntered.await(3,TimeUnit.SECONDS))
            proxy.stop(); check(proxy.awaitStopped(8000)); check(proxy.metrics().reservedSlots==0)
        }
        check(messages.any { "end=cancelled" in it && "REP=null sent=false" in it })
        proxy.start(); check(!proxy.awaitStarted(100))
        println("PASS invalid port, injected timeout/no-route, real refusal, subsequent TCP recovery, cancelled target dial and one-shot generation")
    } finally { proxy.stop() }
}
private fun productionIoGroups(target: Int, udpTarget: Int) {
    val proxy=ProxyServer(ProxyServer.Config(port=0, bindAddress="127.0.0.1",
        coreThreads=4,maxThreads=64,maxConnectionsPerClient=160,maxTcpSessions=160,
        maxTcpSessionsPerClient=160,maxUdpAssociations=160,maxUdpAssociationsPerClient=160,
        udpIdleTimeoutMs=300L,udpCleanupIntervalMs=100L,udpTargetTimeoutMs=2000,
        socksUser=user,socksPass=pass))
    val normal=mutableListOf<Socket>();val strong=mutableListOf<Socket>()
    val ex=Executors.newFixedThreadPool(8)
    try {
        proxy.start();check(proxy.awaitStarted());check(proxy.ioWorkerCount()==16)
        val port=ProxyServer::class.java.getDeclaredField("listeningPort").let{it.isAccessible=true;it.getInt(proxy)}
        fun openMany(n:Int, list:MutableList<Socket>){
            val fs=(0 until n).map { ex.submit<Socket> { val socket=auth(port);try{request(socket,1,target);socket}catch(e:Throwable){socket.close();throw e} } }
            fs.forEach{list.add(it.get(15,TimeUnit.SECONDS))}
        }
        openMany(64,normal)
        waitFor("64 production IO") { proxy.ioCounts()==(16 to 64) && proxy.metrics().executorActiveThreads==0 }
        check(proxy.ioLoads().all{it>0});check(proxy.ioLoads().maxOrNull()!!-proxy.ioLoads().minOrNull()!!<=2)
        normal.forEachIndexed{i,socket->tcpEcho(socket,"normal-$i")}
        println("PASS production 16 IO groups: 64 SOCKS5 sessions, 0 persistent dial workers, balanced loads and exact payloads")
        // 1 MiB echoed with both backpressure and half-close, while other sessions stay live.
        val socket=normal.removeAt(0);val payload=ByteArray(1024*1024){(it%251).toByte()}
        socket.soTimeout=8000;socket.receiveBufferSize=16384
        val writer=ex.submit { socket.getOutputStream().write(payload);socket.shutdownOutput() }
        Thread.sleep(100)
        check(socket.getInputStream().readNBytes(payload.size).contentEquals(payload));check(socket.getInputStream().read()==-1);writer.get(10,TimeUnit.SECONDS);socket.close()
        waitFor("half close lease") { proxy.metrics().reservedSlots==63 }
        println("PASS production Selector 1 MiB echo, delayed read, partial writes and TCP half-close")
        // Two UDP source endpoints targeting the same address must each receive their own reply.
        val control=auth(port);val relay=request(control,3,0)
        DatagramSocket(0,ip).use{a->DatagramSocket(0,ip).use{b->
            a.soTimeout=3000;b.soTimeout=3000
            fun send(s:DatagramSocket,value:String){val data=Socks5Parser.buildUdpHeader(ip,udpTarget)+value.toByteArray();s.send(DatagramPacket(data,data.size,ip,relay))}
            fun receive(s:DatagramSocket,value:String){val pkt=DatagramPacket(ByteArray(1024),1024);s.receive(pkt);val h=Socks5Parser.parseUdpHeader(pkt.data,pkt.length)!!;check(String(pkt.data,h.headerLength,pkt.length-h.headerLength)==value)}
            send(a,"alpha");send(b,"beta");receive(a,"alpha");receive(b,"beta")
        }}
        control.soTimeout=4000;check(control.getInputStream().read()==-1);control.close()
        waitFor("UDP control lease released") { proxy.metrics().reservedSlots==63 && proxy.metrics().udpReservedSlots==0 }
        println("PASS UDP source-specific reply routing and idle control lease release")
        proxy.applyTurboMode(true);check(proxy.ioWorkerCount()==28)
        openMany(48,strong);waitFor("strong groups") { proxy.ioCounts()==(28 to 111) && proxy.metrics().executorActiveThreads==0 }
        check(proxy.ioLoads().all{it>0})
        println("PASS production strong mode: 28 actual IO groups and 111 live sessions")
        proxy.applyTurboMode(false);check(proxy.ioCounts().first==16)
        normal.forEachIndexed{i,s->tcpEcho(s,"still-normal-$i")};strong.forEachIndexed{i,s->tcpEcho(s,"still-strong-$i")}
        strong.forEach{it.close()};strong.clear()
        waitFor("retired groups drained") { proxy.ioWorkerCount()==16 && proxy.metrics().reservedSlots==63 }
        println("PASS live 28-to-16 resize: no established flow dropped; extra groups retire after drain")
        proxy.stop();check(proxy.awaitStopped());check(proxy.ioWorkerCount()==0&&proxy.metrics().reservedSlots==0)
        println("PASS 63 live production sessions cancel; all IO workers and leases drained")
    } finally { normal.forEach{runCatching{it.close()}};strong.forEach{runCatching{it.close()}};proxy.stop();proxy.awaitStopped();ex.shutdownNow() }
}

private fun laneReservationCap() {
    val pool=NioRelayPool()
    try {
        pool.resize(NioRelayPool.NORMAL)
        val normal=(1..800).map{pool.reserve()?:error("normal cap before 800")}
        check(pool.reserve()==null && pool.loads().all{it==50})
        pool.resize(NioRelayPool.STRONG)
        val strong=(1..600).map{pool.reserve()?:error("strong cap before 1400")}
        check(pool.reserve()==null && pool.loads().all{it==50})
        pool.resize(NioRelayPool.NORMAL);check(pool.reserve()==null)
        strong.forEach{it.close()};normal.forEach{it.close();it.close()}
        waitFor("reservation shrink drained"){pool.liveWorkers()==16 && pool.counts().second==0}
        check(pool.reserve()?.let{it.close();true}==true)
        println("PASS 800/1400 pre-dial reservations, 50 per lane, shrink without over-admission, idempotent release")
    } finally {pool.stop();check(pool.awaitStopped(5000))}
}
fun main() {
    laneReservationCap()
    val tcpServer = ServerSocket(0,32,ip); val udpServer = DatagramSocket(0,ip)
    thread(isDaemon=true) { try { while (!tcpServer.isClosed) {
        val s = tcpServer.accept()
        thread(isDaemon=true) { s.use { runCatching { it.getInputStream().copyTo(it.getOutputStream()) } } }
    } } catch (_: Exception) {} }
    thread(isDaemon=true) { try { while (!udpServer.isClosed) {
        val p = DatagramPacket(ByteArray(65507),65507); udpServer.receive(p); udpServer.send(p)
    } } catch (_: Exception) {} }
    val proxy = ProxyServer(ProxyServer.Config(port=0,bindAddress="127.0.0.1",
        coreThreads=4,maxThreads=24,maxConnectionsPerClient=8,maxTcpSessions=8,
        maxTcpSessionsPerClient=8,maxUdpAssociations=8,maxUdpAssociationsPerClient=8,
        handshakeTimeoutMs=3000,connectTimeoutMs=3000,
        udpTargetTimeoutMs=1000,socksUser=user,socksPass=pass))
    val tcp = mutableListOf<Socket>(); val udp = mutableListOf<Pair<Socket,Int>>()
    val executor = Executors.newFixedThreadPool(4)
    try {
        proxy.start(); check(proxy.awaitStarted())
        val port = ProxyServer::class.java.getDeclaredField("listeningPort").let { it.isAccessible=true; it.getInt(proxy) }
        auth(port,"badpass123").use { }
        waitFor("auth release") { proxy.metrics().reservedSlots == 0 }
        println("PASS auth rejection releases slot")
        val fs = (0..3).map { n -> executor.submit<Socket> {
            val s = auth(port)
            try { request(s,1,tcpServer.localPort); tcpEcho(s,"tcp-$n"); s }
            catch(e: Throwable) { s.close(); throw e }
        } }
        fs.forEach { tcp += it.get(10,TimeUnit.SECONDS) }
        waitFor("four TCP") { proxy.metrics().let { it.reservedSlots==4 && it.activeTcpSessions==4 } }
        println("PASS four concurrent SOCKS5 TCP echo sessions")
        repeat(2) { n ->
            val s = auth(port); val relay = try { request(s,3,0) } catch(e: Throwable) { s.close(); throw e }
            udp += s to relay; udpEcho(relay,udpServer.localPort,"udp-$n")
        }
        waitFor("shared cap") { proxy.metrics().let { it.reservedSlots==6 && it.activeConnections==6 && it.udpReservedSlots==2 && it.activeUdpAssociations==2 } }
        repeat(2) { val s=auth(port);try {request(s,1,tcpServer.localPort);tcp+=s}catch(e:Throwable){s.close();throw e} }
        waitFor("filled shared cap") { proxy.metrics().reservedSlots==8 }
        println("PASS two UDP associations each count once; 6 TCP + 2 UDP fill shared 8-slot accounting")
        Socket(ip,port).use { s ->
            s.soTimeout=3000
            val denied = try {
                s.getOutputStream().write(byteArrayOf(5,1,2))
                val r = s.getInputStream().readNBytes(2)
                r.isEmpty() || r.contentEquals(byteArrayOf(5,0xFF.toByte()))
            }
                catch (_: SocketException) { true }
            check(denied) { "cap did not reject ninth slot" }
        }
        tcp.forEachIndexed { n,s -> tcpEcho(s,"still-tcp-$n") }
        udp.forEachIndexed { n,p -> udpEcho(p.second,udpServer.localPort,"still-udp-$n") }
        println("PASS cap rejects new connection; existing TCP and UDP stay usable")
        udp.forEach { it.first.close() }; udp.clear(); tcp.forEach { it.close() }; tcp.clear()
        waitFor("drain") { proxy.metrics().let { it.reservedSlots==0 && it.activeConnections==0 && it.udpReservedSlots==0 && it.activeTcpSessions==0 && it.activeUdpAssociations==0 } }
        println("PASS TCP and UDP drain to zero")
        auth(port).use { request(it,1,tcpServer.localPort); tcpEcho(it,"after-drain") }
        waitFor("reuse release") { proxy.metrics().reservedSlots==0 }
        println("PASS fresh SOCKS5 connection after drain")
        selectorExperiment(port,tcpServer.localPort)
        waitFor("selector drain") { proxy.metrics().reservedSlots==0 }
        println("PASS local I/O multiplexing: one Selector, four independent SOCKS5 streams")
        val live = auth(port); tcp += live; request(live,1,tcpServer.localPort)
        proxy.stop(); waitFor("explicit stop") { proxy.metrics().reservedSlots==0 }
        check(proxy.awaitStopped(8_000L)) { "worker drain incomplete" }
        println("PASS explicit host stop releases live slot")
        productionIoGroups(tcpServer.localPort,udpServer.localPort)
        mixedQuotaStress(tcpServer.localPort,udpServer.localPort)
        targetFailureRegression(tcpServer.localPort)
        repeat(20) {
            val early = ProxyServer(ProxyServer.Config(port=0, secondaryPort=0, bindAddress="127.0.0.1",
                coreThreads=2,maxThreads=8,maxConnectionsPerClient=8,maxTcpSessions=8,
                maxTcpSessionsPerClient=8,maxUdpAssociations=8,maxUdpAssociationsPerClient=8))
            early.start(); early.stop()
            check(early.awaitStopped(8_000L)) { "early stop did not drain at $it" }
        }
        println("PASS 20 immediate start/stop rounds, primary+secondary listener and worker drain")
        LogCompat.jvmSink = { _, _, _, _ -> }
        val http = HttpProxyServer(port=0, bindAddress="127.0.0.1")
        http.start(); check(http.awaitStarted())
        Socket(ip,http.listeningPort).use { c ->
            c.soTimeout=3000
            c.getOutputStream().write("CONNECT 127.0.0.1:${tcpServer.localPort} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
            val input=c.getInputStream(); val reply=StringBuilder()
            while(!reply.endsWith("\r\n\r\n")) { val ch=input.read(); check(ch>=0); reply.append(ch.toChar()); check(reply.length<4096) }
            check(reply.startsWith("HTTP/1.1 200"))
            c.getOutputStream().write("http-tunnel".toByteArray())
            check(String(input.readNBytes(11))=="http-tunnel")
            http.stop(); check(http.awaitStopped())
            check(try { input.read()==-1 } catch (_: SocketException) { true })
        }
        repeat(20) {
            val h=HttpProxyServer(port=0, bindAddress="127.0.0.1"); h.start(); h.stop(); check(h.awaitStopped())
        }
        println("PASS active HTTP CONNECT stop and 20 immediate HTTP start/stop rounds")
        sharedHttpRegression(tcpServer.localPort)
        probeRegression()
    } finally {
        tcp.forEach { runCatching { it.close() } }; udp.forEach { runCatching { it.first.close() } }
        proxy.stop(); executor.shutdownNow(); tcpServer.close(); udpServer.close()
    }
}

private fun sharedHttpRegression(target:Int) {
    val proxy=ProxyServer(ProxyServer.Config(port=0,secondaryPort=0,bindAddress="127.0.0.1",coreThreads=2,maxThreads=16,maxConnectionsPerClient=2,maxTcpSessions=2,maxTcpSessionsPerClient=2,maxUdpAssociations=2,maxUdpAssociationsPerClient=2,handshakeTimeoutMs=3000,connectTimeoutMs=3000,socksUser=user,socksPass=pass))
    val origin=ServerSocket(0,8,ip)
    val body=ByteArray(2*1024*1024){(it%251).toByte()}
    val observed=AtomicReference<Throwable?>(null)
    val served=CountDownLatch(1)
    fun head(s:Socket):String { val v=StringBuilder();while(!v.endsWith("\r\n\r\n")){val b=s.getInputStream().read();check(b>=0);v.append(b.toChar());check(v.length<32768)};return v.toString() }
    thread(isDaemon=true){try{origin.accept().use{it.soTimeout=5000;val h=head(it);check(h.startsWith("POST /upload HTTP/1.1"));check(h.lowercase().contains("content-length: ${body.size}"));check(it.getInputStream().readNBytes(body.size).contentEquals(body));it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray());it.getOutputStream().flush()}}catch(e:Throwable){observed.set(e)}finally{served.countDown()}}
    val http=HttpProxyServer(port=0,bindAddress="127.0.0.1",sharedServer=proxy)
    try {
        proxy.start();check(proxy.awaitStarted());http.start();check(http.awaitStarted())
        val port=ProxyServer::class.java.getDeclaredField("listeningPort").let{it.isAccessible=true;it.getInt(proxy)}
        auth(port).use{a->request(a,1,target);Socket(ip,http.listeningPort).use{b->b.soTimeout=5000;b.getOutputStream().write("CONNECT 127.0.0.1:$target HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray());check(head(b).startsWith("HTTP/1.1 200"));waitFor("shared ingress cap"){proxy.metrics().reservedSlots==2};Socket(ip,port).use{c->c.soTimeout=3000;check(runCatching{c.getOutputStream().write(byteArrayOf(5,1,2));val r=c.getInputStream().readNBytes(2);r.isEmpty()||r.contentEquals(byteArrayOf(5,0xff.toByte()))}.getOrDefault(true))};tcpEcho(a,"socks");tcpEcho(b,"http")}}
        waitFor("HTTP shared leases released"){proxy.metrics().reservedSlots==0};println("PASS HTTP CONNECT and SOCKS share one admission ceiling and IO pool")
        Socket(ip,http.listeningPort).use{c->c.soTimeout=10000;c.getOutputStream().write("POST http://127.0.0.1:${origin.localPort}/upload HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray());c.getOutputStream().write(body);c.getOutputStream().flush();check(head(c).startsWith("HTTP/1.1 200"));check(String(c.getInputStream().readNBytes(2))=="OK")};check(served.await(5,TimeUnit.SECONDS));observed.get()?.let{throw it};waitFor("POST releases shared lease"){proxy.metrics().reservedSlots==0};println("PASS HTTP 2 MiB POST streams exact bytes through shared IO, response intact")
        Socket(ip,http.listeningPort).use{c->c.soTimeout=3000;c.getOutputStream().write("POST http://127.0.0.1:${origin.localPort}/upload HTTP/1.1\r\nContent-Length: 4\r\nContent-Length: 9\r\n\r\n".toByteArray());check(head(c).startsWith("HTTP/1.1 400"))};waitFor("invalid HTTP releases"){proxy.metrics().reservedSlots==0};println("PASS HTTP conflicting length rejected before target dial")
    }finally{http.stop();proxy.stop();check(http.awaitStopped());check(proxy.awaitStopped());origin.close()}
}

private fun probeRegression(){
    val p=ProxyServer(ProxyServer.Config(port=0,bindAddress="127.0.0.1",coreThreads=2,maxThreads=16,maxConnectionsPerClient=8,maxTcpSessions=8,maxTcpSessionsPerClient=8,maxUdpAssociations=8,maxUdpAssociationsPerClient=8,socksUser=user,socksPass=pass))
    val dns=DatagramSocket(0,ip)
    thread(isDaemon=true){try{while(!dns.isClosed){val packet=DatagramPacket(ByteArray(4096),4096);dns.receive(packet);packet.data[2]=(packet.data[2].toInt() or 0x80).toByte();dns.send(packet)}}catch(_:Exception){}}
    try{p.start();check(p.awaitStarted());val port=p.localPort();check(UpstreamNetworkManager.singleHandshake("127.0.0.1",port,user,pass));check(!UpstreamNetworkManager.singleHandshake("127.0.0.1",port,user,"badpass123"));check(UdpProbe.socks5UdpDnsProbe("127.0.0.1",port,"127.0.0.1",dns.localPort,3000,user,pass)==null);waitFor("probe lease cleanup"){p.metrics().reservedSlots==0};println("PASS unified client greeting, wrong credential rejection and DNS-over-UDP probe through actual shared relay (local DNS fixture)")}
    finally{p.stop();check(p.awaitStopped());dns.close()}
}
