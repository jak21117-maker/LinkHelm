package com.linkhelm.app

import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.DatagramChannel
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Post-handshake SOCKS5 sockets, one owner per pair, no stream framing. */
internal class NioRelayPool {
    companion object { const val NORMAL = 16; const val STRONG = 28; const val CAP = 50; private const val BUFFER = 16 * 1024 }
    private val lock = Any()
    private val lanes = arrayOfNulls<Lane>(STRONG)
    private val retired = mutableListOf<Lane>()
    private var closed = false
    private var groups = 0
    internal inner class Ticket : java.io.Closeable { override fun close() { release(this) } }
    private val tickets = HashMap<Ticket,Lane>()
    interface DatagramHandler : java.io.Closeable {
        fun bindWake(wake: () -> Unit) {}
        fun register(selector: Selector, attach: (DatagramChannel, (ByteBuffer)->Unit)->SelectionKey)
        fun maintain(now: Long)
    }
    fun reserve(): Ticket? = synchronized(lock) {
        if(closed || (lanes.filterNotNull()+retired).sumOf{it.active.get()}>=groups*CAP) return@synchronized null
        val lane=lanes.take(groups).filterNotNull().filter{it.canReserve()}.minByOrNull{it.active.get()} ?: return@synchronized null
        if(!lane.reserve()) return@synchronized null
        Ticket().also{tickets[it]=lane}
    }
    private fun release(ticket: Ticket) = synchronized(lock) { tickets.remove(ticket)?.returnReservation(); Unit }
    private fun handoff(ticket: Ticket, flow: Flow): Boolean = synchronized(lock) {
        val lane=tickets.remove(ticket) ?: return@synchronized false
        if(!closed) {
            flow.datagrams?.bindWake(lane::wake)
            if(lane.offerReserved(flow)) return@synchronized true
        }
        lane.returnReservation(); false
    }
    fun submitReserved(ticket: Ticket, a: SocketChannel, b: SocketChannel, idle: ()->Long,
                       initialReply: ByteArray = byteArrayOf(), requestBytes: Long = Long.MAX_VALUE,
                       done: (Throwable?)->Unit): Boolean =
        handoff(ticket,Flow(arrayOf(a,b),idle,done,initialReply=initialReply,requestBytes=requestBytes))
    fun submitDatagrams(ticket: Ticket, control: SocketChannel, handler: DatagramHandler,
                        initialReply: ByteArray = byteArrayOf(), done: (Throwable?)->Unit): Boolean =
        handoff(ticket,Flow(arrayOf(control),{Long.MAX_VALUE},done,handler,initialReply))

    fun resize(count: Int) = synchronized(lock) {
        require(count == NORMAL || count == STRONG)
        if (closed) return@synchronized
        retired.removeAll { !it.worker.isAlive }
        try { for (i in 0 until count) {
            val old = lanes[i]
            if (old == null || !old.enable()) {
                if (old != null) retired.add(old)
                lanes[i] = Lane(i)
            }
        } } catch(e: Exception) {
            for(i in groups until STRONG)lanes[i]?.retire()
            throw e
        }
        groups = count
        for (i in count until STRONG) lanes[i]?.retire()
    }
    fun submit(a: SocketChannel, b: SocketChannel, idle: () -> Long, done: (Throwable?) -> Unit): Boolean {
        val ticket=reserve() ?: return false
        return submitReserved(ticket,a,b,idle,done=done)
    }
    fun wakeAll() = synchronized(lock) { (lanes.filterNotNull()+retired).forEach { it.wake() } }
    fun counts(): Pair<Int, Int> = synchronized(lock) { groups to (lanes.filterNotNull()+retired).sumOf { it.active.get() } }
    fun loads(): List<Int> = synchronized(lock) { lanes.take(groups).map { it?.active?.get() ?: 0 } }
    fun liveWorkers(): Int = synchronized(lock) { (lanes.filterNotNull()+retired).count { it.worker.isAlive } }
    fun stop() = synchronized(lock) {
        closed = true; groups = 0
        tickets.values.forEach { it.returnReservation() };tickets.clear()
        (lanes.filterNotNull()+retired).forEach { it.stop() }
    }
    fun awaitStopped(timeoutMs: Long): Boolean {
        val workers = synchronized(lock) { (lanes.filterNotNull()+retired).map { it.worker } }
        val end = elapsedRealtimeMs()+timeoutMs.coerceAtLeast(0L)
        for (w in workers) {
            if (w === Thread.currentThread()) return false
            if (w.isAlive) w.join((end-elapsedRealtimeMs()).coerceAtLeast(1L))
            if (w.isAlive) return false
        }
        return true
    }
    private class Direction {
        val buffer = ByteBuffer.allocate(BUFFER).apply { limit(0) }
        var eof = false; var fin = false
    }
    private class Flow(val channels: Array<SocketChannel>, val idle: () -> Long, val done: (Throwable?) -> Unit, val datagrams: DatagramHandler? = null, initialReply: ByteArray = byteArrayOf(),
                       var requestBytes: Long = Long.MAX_VALUE) {
        // Allocate TCP buffers only for TCP sessions; control channels discard incoming bytes.
        val dirs = if (channels.size == 2) arrayOf(Direction(),Direction()) else emptyArray()
        val controlReply = ByteBuffer.wrap(initialReply)
        init {
            if(channels.size==2) {
                require(initialReply.size<=BUFFER)
                dirs[1].buffer.clear();dirs[1].buffer.put(initialReply);dirs[1].buffer.flip()
                if(requestBytes==0L)dirs[0].eof=true
            }
        }
        val keys = arrayOfNulls<SelectionKey>(channels.size)
        var last = elapsedRealtimeMs(); var finished = false
    }
    private data class Side(val flow: Flow, val index: Int)
    private data class DatagramSide(val flow: Flow, val ready: (ByteBuffer)->Unit)
    private class Lane(index: Int) {
        private val selector = Selector.open()
        private val gate = Any()
        private val pending = ArrayDeque<Flow>()
        private val live = HashSet<Flow>() // selector thread only
        val active = AtomicInteger(0)
        private var accepting = true
        private var exiting = false
        @Volatile private var stopping = false
        private val controlBuffer = ByteBuffer.allocate(256)
        private val datagramBuffer by lazy { ByteBuffer.allocate(65535) }
        private val maintenanceRequested=AtomicBoolean(false)
        val worker = thread(name="Proxy-IO-$index", isDaemon=true) { run() }
        fun enable(): Boolean = synchronized(gate) { if (exiting || stopping) false else { accepting=true;true } }
        fun retire() { synchronized(gate) { accepting=false }; wake() }
        fun stop() { synchronized(gate) { accepting=false;stopping=true };wake() }
        fun wake() { maintenanceRequested.set(true);runCatching { selector.wakeup() } }
        fun canReserve(): Boolean = synchronized(gate) { accepting && !exiting && !stopping && active.get()<CAP }
        fun reserve(): Boolean = synchronized(gate) {
            if(!accepting || exiting || stopping || active.get()>=CAP) return@synchronized false
            active.incrementAndGet();true
        }
        fun returnReservation() { active.decrementAndGet();wake() }
        fun offerReserved(f: Flow): Boolean = synchronized(gate) {
            if(exiting || stopping) return@synchronized false
            pending.add(f);wake();true
        }
        private fun finish(f: Flow, failure: Throwable? = null) {
            if(f.finished) return
            f.finished=true;live.remove(f)
            runCatching { f.datagrams?.close() }
            f.keys.forEach { it?.cancel() }
            f.channels.forEach { runCatching { it.close() } }
            try { runCatching { f.done(failure) } } finally { active.decrementAndGet() }
        }
        private fun register(f: Flow) {
            live.add(f)
            try {
                f.channels.forEachIndexed { i,ch -> ch.configureBlocking(false); f.keys[i]=ch.register(selector,0,Side(f,i)) }
                f.datagrams?.register(selector) { ch, ready ->
                    ch.configureBlocking(false); ch.register(selector,SelectionKey.OP_READ,DatagramSide(f,ready))
                }
                update(f)
            } catch(e: Exception) { finish(f,e) }
        }
        private fun update(f: Flow) {
            if(f.channels.size==1){f.keys[0]!!.interestOps(if(f.controlReply.hasRemaining()) SelectionKey.OP_WRITE else SelectionKey.OP_READ);return}
            for(i in 0..1){
                val out=f.dirs[i];val incoming=f.dirs[1-i]
                if(incoming.eof && !incoming.buffer.hasRemaining() && !incoming.fin){
                    f.channels[i].socket().shutdownOutput();incoming.fin=true
                }
                f.keys[i]!!.interestOps((if(!out.eof && !out.buffer.hasRemaining()) SelectionKey.OP_READ else 0) or
                    (if(incoming.buffer.hasRemaining()) SelectionKey.OP_WRITE else 0))
            }
            if(f.dirs.all { it.fin }) finish(f)
        }
        private fun process(key: SelectionKey) {
            val attached=key.attachment()
            if(attached is DatagramSide) {
                if(!attached.flow.finished && key.isValid) try { if(key.isReadable)attached.ready(datagramBuffer) }
                catch(e: Exception){finish(attached.flow,e)}
                return
            }
            val side=attached as Side;val f=side.flow;val i=side.index
            if(f.finished) return
            try {
                if(!key.isValid){finish(f);return}
                if(f.channels.size==1){
                    if(key.isWritable && f.controlReply.hasRemaining()) { f.channels[0].write(f.controlReply);update(f) }
                    if(key.isReadable && !f.controlReply.hasRemaining()){controlBuffer.clear();if(f.channels[0].read(controlBuffer)<0)finish(f)}
                    return
                }
                val out=f.dirs[i];val incoming=f.dirs[1-i]
                if(key.isWritable && incoming.buffer.hasRemaining()) if(f.channels[i].write(incoming.buffer)>0)f.last=elapsedRealtimeMs()
                if(key.isReadable && !out.eof && !out.buffer.hasRemaining()){
                    out.buffer.clear()
                    if(i==0 && f.requestBytes!=Long.MAX_VALUE)out.buffer.limit(minOf(out.buffer.capacity().toLong(),f.requestBytes).toInt())
                    val n=f.channels[i].read(out.buffer);out.buffer.flip()
                    if(n<0)out.eof=true else if(n>0){
                        f.last=elapsedRealtimeMs()
                        if(i==0 && f.requestBytes!=Long.MAX_VALUE){ f.requestBytes-=n; if(f.requestBytes==0L)out.eof=true }
                    }
                }
                update(f)
            } catch(e: Exception){finish(f,e)}
        }
        private fun run(){
            var fault: Throwable?=null
            var nextMaintenance=0L
            try {
                while(!stopping){
                    val batch=synchronized(gate){
                        if(!accepting && pending.isEmpty() && live.isEmpty() && active.get()==0){exiting=true;null}
                        else ArrayList<Flow>(pending.size).also { while(pending.isNotEmpty())it.add(pending.removeFirst()) }
                    } ?: break
                    batch.forEach { register(it) }
                    if(stopping)break
                    // Idle lanes do not poll. Active lanes periodically reap invalid/idle channels.
                    if(live.isEmpty())selector.select() else selector.select(1_000)
                    if(stopping)break
                    val it=selector.selectedKeys().iterator()
                    while(it.hasNext()){val key=it.next();it.remove();if(!stopping)process(key)}
                    val now=elapsedRealtimeMs()
                    if(maintenanceRequested.getAndSet(false) || now>=nextMaintenance){
                        nextMaintenance=now+1_000L
                        live.toList().forEach { f ->
                            if(f.channels.any{!it.isOpen} || now-f.last>=f.idle())finish(f)
                            else try { f.datagrams?.maintain(now) } catch(e:Exception){finish(f,e)}
                        }
                    }
                }
            } catch(e: Exception){fault=e}
            finally {
                val rest=synchronized(gate){accepting=false;exiting=true;ArrayList<Flow>(pending.size).also { while(pending.isNotEmpty())it.add(pending.removeFirst()) }}
                (live.toList()+rest).forEach { f -> runCatching { finish(f,fault) } }
                runCatching{selector.close()}
            }
        }
    }
}
