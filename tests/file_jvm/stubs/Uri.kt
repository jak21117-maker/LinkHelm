package android.net
data class Uri(val path:String){companion object{fun parse(s:String)=Uri(s)}}
