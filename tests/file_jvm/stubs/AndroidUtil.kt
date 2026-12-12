package android.util
object Log{fun i(t:String,s:String)=0;fun d(t:String,s:String,e:Throwable?=null)=0;fun w(t:String,s:String,e:Throwable?=null)=0;fun e(t:String,s:String,e:Throwable?=null)=0}
object Base64{const val NO_WRAP=2;fun decode(s:String,f:Int)=java.util.Base64.getDecoder().decode(s);fun encodeToString(b:ByteArray,f:Int)=java.util.Base64.getEncoder().encodeToString(b)}
