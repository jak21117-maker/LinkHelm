package com.linkhelm.app

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Compatibility HTTP ingress: production Host shares admission, Dial and IO with SOCKS5. */
internal class HttpProxyServer(
    private val port: Int = 8081,
    private val bindAddress: String = "0.0.0.0",
    private val allowedClientRanges: List<String> = emptyList(),
    private val blockedClients: Set<String> = emptySet(),
    private val connectTimeoutMs: Int = 15_000,
    private val handshakeTimeoutMs: Int = 15_000,
    private val sharedServer: ProxyServer? = null
) {
    private val running=AtomicBoolean(false)
    private val started=AtomicBoolean(false)
    private val lock=Any()
    private val ready=CountDownLatch(1)
    private val active=ConcurrentHashMap.newKeySet<Socket>()
    private val leases=ConcurrentHashMap<Socket,java.io.Closeable>()
    private val io=sharedServer?.ioPool ?: NioRelayPool()
    // Standalone construction remains available to the original JVM integration tests.
    private val standaloneDial=if(sharedServer==null) ThreadPoolExecutor(0,32,30L,TimeUnit.SECONDS,
        SynchronousQueue<Runnable>(),{r->Thread(r,"HttpProxy-Dial-test").apply{isDaemon=true}},ThreadPoolExecutor.AbortPolicy()) else null
    @Volatile private var listener:ServerSocket?=null
    @Volatile private var acceptThread:Thread?=null
    @Volatile var listeningPort=-1
        private set
    fun start()=synchronized(lock){
        if(!started.compareAndSet(false,true))return@synchronized
        running.set(true)
        try { if(sharedServer==null)io.resize(NioRelayPool.NORMAL)
            acceptThread=thread(name="HTTP-Accept",isDaemon=true){acceptLoop()}
        } catch(e:Exception){stop();ready.countDown()}
    }
    fun stop(){
        synchronized(lock){running.set(false);runCatching{listener?.close()};active.toList().forEach{runCatching{it.close()}}}
        standaloneDial?.shutdownNow()
        if(sharedServer==null)io.stop() else io.wakeAll()
    }
    fun awaitStarted(timeoutMs:Long=5_000L):Boolean=ready.await(timeoutMs,TimeUnit.MILLISECONDS)&&running.get()&&listeningPort>0
    internal fun awaitStopped(timeoutMs:Long=8_000L):Boolean{
        val end=elapsedRealtimeMs()+timeoutMs
        fun left()=(end-elapsedRealtimeMs()).coerceAtLeast(0)
        if(running.get())return false
        acceptThread?.let{if(it.isAlive)it.join(left().coerceAtLeast(1));if(it.isAlive)return false}
        if(standaloneDial?.awaitTermination(left(),TimeUnit.MILLISECONDS)==false)return false
        if(sharedServer==null&&!io.awaitStopped(left()))return false
        while(active.isNotEmpty()&&left()>0)Thread.sleep(minOf(20L,left()))
        return active.isEmpty()&&leases.isEmpty()
    }
    private fun track(s:Socket):Boolean=synchronized(lock){if(!running.get() || active.size>=4096)false else {active.add(s);true}}
    private fun release(s:Socket){runCatching{s.close()};leases.remove(s)?.close();active.remove(s)}
    private fun allowed(s:Socket):Boolean{
        val ip=s.inetAddress.hostAddress?:return false
        return ip !in blockedClients && (allowedClientRanges.isEmpty()||allowedClientRanges.any{parseCidr(it)?.let{c->ipMatchesCidr(ip,c)}==true})
    }
    private fun acceptLoop(){
        try{ServerSocketChannel.open().use{ch->
            val server=ch.socket();server.reuseAddress=true;server.bind(InetSocketAddress(bindAddress,port),128)
            synchronized(lock){if(!running.get())return;listener=server;listeningPort=server.localPort}
            ready.countDown()
            while(running.get()){
                val c=server.accept()
                if(!allowed(c)||!track(c)){c.close();continue}
                if(sharedServer!=null){
                    val lease=sharedServer.reserveHttp(c)
                    if(lease==null){release(c);continue}
                    leases[c]=lease
                }
                try{
                    val task=Runnable{var transferred=false;try{if(running.get())transferred=handle(c)}catch(_:Exception){}finally{if(!transferred)release(c)}}
                    if(sharedServer!=null)sharedServer.executeDial(task) else standaloneDial!!.execute(task)
                }catch(_:RejectedExecutionException){release(c)}
            }
        }}catch(e:Exception){if(running.get())LogCompat.e("HttpProxyServer","listener failed",e)}finally{ready.countDown();stop()}
    }
    private fun line(input:InputStream,deadline:Long):String?{
        val bytes=ByteArrayOutputStream(128)
        while(elapsedRealtimeMs()<deadline){
            val b=input.read();if(b<0)return null
            if(b==10){val s=bytes.toString("ISO-8859-1").removeSuffix("\r");if(s.any{it=='\r'||it=='\u0000'||(it.code<32&&it!='\t')})throw IOException("bad header");return s}
            if(bytes.size()>=8192)throw IOException("header too long")
            bytes.write(b)
        }
        throw SocketTimeoutException("HTTP header deadline")
    }
    private fun answer(c:Socket,status:String){runCatching{c.getOutputStream().write("HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))}}
    private fun authority(text:String,defaultPort:Int):Pair<String,Int>?=try{
        val u=java.net.URI("http://$text")
        val h=u.host;val port=if(u.port<0)defaultPort else u.port
        if(h.isNullOrBlank()||u.rawUserInfo!=null||u.rawPath.isNotEmpty()||u.rawQuery!=null||u.rawFragment!=null||port !in 1..65535)null else h.removePrefix("[").removeSuffix("]") to port
    }catch(_:Exception){null}
    private fun handle(c:Socket):Boolean{
        c.tcpNoDelay=true;c.soTimeout=handshakeTimeoutMs
        val input=c.getInputStream();val deadline=elapsedRealtimeMs()+handshakeTimeoutMs
        val req=line(input,deadline)?.split(' ')?:return false
        fun bad():Boolean{answer(c,"400 Bad Request");return false}
        if(req.size!=3||req[2] !in listOf("HTTP/1.0","HTTP/1.1"))return bad()
        val method=req[0];val headers=linkedMapOf<String,String>();var length:Long?=null;var total=0
        var ended=false
        repeat(101){
            if(!ended){
                val l=line(input,deadline)?:return bad();total+=l.length+2
                if(total>32768)return bad()
                if(l.isEmpty())ended=true else {
                    val i=l.indexOf(':');if(i<=0)return bad()
                    val name=l.substring(0,i).lowercase(Locale.US);val value=l.substring(i+1).trim()
                    if(!name.matches(Regex("[a-z0-9!#$%&'*+.^_`|~-]+")))return bad()
                    if(name=="content-length"){
                        val n=value.toLongOrNull()?:return bad();if(n<0||length!=null&&length!=n)return bad();length=n
                    }else if(name=="host"&&headers.containsKey(name))return bad()
                    headers[name]=value
                }
            }
        }
        if(!ended||headers.containsKey("transfer-encoding"))return bad()
        val connect=method=="CONNECT"
        val target:Pair<String,Int>;val path:String
        if(connect){target=authority(req[1],443)?:return bad();if((length?:0)>0)return bad();path=""}
        else{
            if(method !in setOf("GET","POST","PUT","DELETE","HEAD","OPTIONS","PATCH"))return bad()
            val u=runCatching{java.net.URI(req[1])}.getOrNull()?:return bad()
            if(u.isAbsolute){if(u.scheme!="http"||u.rawUserInfo!=null||u.rawFragment!=null)return bad();target=authority(u.rawAuthority?:return bad(),80)?:return bad();path=(u.rawPath.ifEmpty{"/"})+(u.rawQuery?.let{"?$it"}?:"")}
            else{if(!req[1].startsWith("/"))return bad();target=authority(headers["host"]?:return bad(),80)?:return bad();path=req[1]}
            if(headers.containsKey("expect")){answer(c,"417 Expectation Failed");return false}
        }
        val ticket=io.reserve()?:run{answer(c,"503 Service Unavailable");return false}
        var upstream:Socket?=null;var transferred=false
        try{
            val up=SocketChannel.open().socket();upstream=up
            if(!track(up))return false
            up.tcpNoDelay=true
            if(sharedServer!=null)sharedServer.dialSocket(up,InetSocketAddress(target.first,target.second),connectTimeoutMs)
            else up.connect(InetSocketAddress(target.first,target.second),connectTimeoutMs)
            if(!connect){
                val omitted=setOf("host","content-length","connection","proxy-connection","keep-alive","te","trailer","upgrade","transfer-encoding","proxy-authorization","proxy-authenticate") + (headers["connection"]?:"").split(',').map{it.trim().lowercase(Locale.US)}
                val host=if(target.first.contains(':'))"[${target.first}]" else target.first
                val head=buildString{append("$method $path HTTP/1.1\r\nHost: $host:${target.second}\r\n");headers.forEach{(n,v)->if(n !in omitted)append("$n: $v\r\n")};length?.let{append("Content-Length: $it\r\n")};append("Connection: close\r\n\r\n")}
                up.getOutputStream().write(head.toByteArray(Charsets.ISO_8859_1))
            }
            transferred=io.submitReserved(ticket,c.channel,up.channel,{if(connect)10_800_000L else 300_000L},
                initialReply=if(connect)"HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray() else byteArrayOf(),
                requestBytes=if(connect)Long.MAX_VALUE else length?:0L){_->release(up);release(c)}
            return transferred
        }catch(e:Exception){if(running.get())answer(c,"502 Bad Gateway");return false}
        finally{ticket.close();if(!transferred)upstream?.let{release(it)}}
    }
}

internal object LogCompat {
    @Volatile
    var jvmSink: ((level: Char, tag: String, msg: String, error: Throwable?) -> Unit)? = null

    private fun emit(level: Char, tag: String, msg: String, error: Throwable?) {
        val sink = jvmSink
        if (sink != null) {
            sink(level, tag, msg, error)
        } else {
            when (level) {
                'D' -> android.util.Log.d(tag, msg, error)
                'W' -> android.util.Log.w(tag, msg, error)
                else -> android.util.Log.e(tag, msg, error)
            }
        }
    }

    fun d(tag: String, msg: String) = emit('D', tag, msg, null)

    fun w(tag: String, msg: String) = emit('W', tag, msg, null)

    fun e(tag: String, msg: String, error: Throwable? = null) = emit('E', tag, msg, error)
}
