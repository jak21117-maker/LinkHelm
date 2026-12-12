package com.linkhelm.app
import android.content.Context
import android.net.Uri
import java.io.File
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import kotlin.io.path.createTempDirectory
private fun sha(b:ByteArray)=MessageDigest.getInstance("SHA-256").digest(b).joinToString(""){"%02x".format(it)}
private fun waitFor(f:()->Boolean){val end=System.nanoTime()+5_000_000_000;while(!f()){check(System.nanoTime()<end);Thread.sleep(20)}}
private fun conn()=Socket("127.0.0.1",8765).apply{soTimeout=5000}
private fun Socket.line(s:String){getOutputStream().write((s+"\n").toByteArray());getOutputStream().flush()}
private fun Socket.reply():String{val b=StringBuilder();while(true){val v=getInputStream().read();check(v>=0);if(v==10)return b.toString().trimEnd('\r');b.append(v.toChar())}}
private fun offer(s:Socket,name:String,data:ByteArray,hash:String=sha(data)):String{s.line("AUTH testuser01 testpass01");check(s.reply()=="OK");s.line("OFFER ${Base64.getEncoder().encodeToString(name.toByteArray())} ${data.size} $hash");return s.reply()}
fun main(){
 val root=createTempDirectory("lh-file-test").toFile();val cache=File(root,"cache").apply{mkdirs()};val out=File(root,"out").apply{mkdirs()};val ctx=Context(cache);FileTransferApp.context=ctx
 val server=FileTransferServer("testuser01","testpass01",ctx.contentResolver,Uri(out.path));server.start()
 try{
 waitFor{runCatching{conn().use{it.line("AUTH testuser01 badpass123");it.reply()=="ERR auth"}}.getOrDefault(false)};Thread.sleep(80);println("PASS file wrong credentials denied")
 conn().use{it.line("AUTH testuser01 testpass01");check(it.reply()=="ERR pair")};Thread.sleep(80)
 check(FileTransferClient.pair("127.0.0.1:8765","testuser01","testpass01")==null);Thread.sleep(80);check(FileTransferPairs.isPaired("127.0.0.1"));println("PASS file pair required and production client pairing succeeds")
 val small=ByteArray(512*1024){(it%251).toByte()};conn().use{check(offer(it,"small.bin",small)=="ACCEPT");it.getOutputStream().write(small);check(it.reply()=="DONE")};check(File(out,"small.bin").readBytes().contentEquals(small));Thread.sleep(80);println("PASS file receive 512 KiB exact payload and SHA256 publication")
 conn().use{check(offer(it,"bad.bin",small,"0".repeat(64))=="ACCEPT");it.getOutputStream().write(small);check(it.reply()=="FAIL sha256")};Thread.sleep(80);check(!File(out,"bad.bin").exists());check(!File(cache,"bad.bin.part").exists());println("PASS SHA256 mismatch discarded")
 val big=ByteArray(12*1024*1024){(it%241).toByte()};conn().use{check(offer(it,"resume.bin",big)=="ACCEPT");it.getOutputStream().write(big,0,9*1024*1024)};waitFor{File(cache,"resume.bin.part.meta").exists()&&!FileTransferBus.state.active};Thread.sleep(100)
 conn().use{val r=offer(it,"resume.bin",big);check(r.startsWith("RESUME ")){r};val n=r.substringAfter(' ').toInt();check(n in 8*1024*1024..9*1024*1024);it.getOutputStream().write(big,n,big.size-n);check(it.reply()=="DONE")};check(File(out,"resume.bin").readBytes().contentEquals(big));Thread.sleep(80);println("PASS interrupted 12 MiB transfer resumes at receiver checkpoint, final bytes exact")
 File(cache,"left.part").writeText("x");server.stop();check(!File(cache,"left.part").exists());waitFor{runCatching{conn().close();false}.getOrDefault(true)};println("PASS file receiver stop closes port and removes staged file")
 }finally{server.stop();root.deleteRecursively()}
}
