package android.content
import java.io.File
import android.net.Uri
class SharedPreferences {
 private val map=java.util.concurrent.ConcurrentHashMap<String,Any>()
 fun getStringSet(k:String,d:Set<String>)=(map[k] as? Set<String>)?:d
 fun getString(k:String,d:String?)=(map[k] as? String)?:d
 fun edit()=Editor()
 inner class Editor {fun putStringSet(k:String,v:Set<String>)=apply{map[k]=v};fun apply(){}}
}
class Context(val cacheDir:File){
 val applicationContext get()=this
 val contentResolver=ContentResolver()
 private val prefs=SharedPreferences()
 fun getSharedPreferences(n:String,m:Int)=prefs
 fun getSystemService(s:String)=android.os.PowerManager()
 companion object{const val MODE_PRIVATE=0;const val POWER_SERVICE="power"}
}
class ContentResolver{fun openInputStream(u:Uri)=File(u.path).inputStream();fun openOutputStream(u:Uri)=File(u.path).outputStream();fun query(u:Uri,a:Any?,b:Any?,c:Any?,d:Any?)=Cursor(File(u.path))}
class Cursor(val f:File):java.io.Closeable{fun getColumnIndex(s:String)=if(s=="_display_name")0 else 1;fun moveToFirst()=true;fun isNull(i:Int)=false;fun getString(i:Int)=f.name;fun getLong(i:Int)=f.length();override fun close(){}}
