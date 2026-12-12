package android.provider
import android.net.Uri
import android.content.ContentResolver
import java.io.File
object DocumentsContract{fun getTreeDocumentId(u:Uri)=u.path;fun buildDocumentUriUsingTree(u:Uri,id:String)=Uri(id);fun createDocument(r:ContentResolver,u:Uri,m:String,n:String)=Uri(File(u.path,n).path);fun deleteDocument(r:ContentResolver,u:Uri)=File(u.path).delete()}
object OpenableColumns{const val DISPLAY_NAME="_display_name";const val SIZE="_size"}
