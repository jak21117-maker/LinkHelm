package org.json
// Test-only flat JSON subset used by the checkpoint sidecar.
class JSONObject(s:String="{}") {
 private val m=linkedMapOf<String,String>()
 init{Regex("\"([^\"]+)\"\\s*:\\s*(\"[^\"]*\"|-?[0-9]+)").findAll(s).forEach{m[it.groupValues[1]]=it.groupValues[2].trim('"')}}
 fun put(k:String,v:Any)=apply{m[k]=v.toString()}
 fun optString(k:String)=m[k]?:""
 fun optLong(k:String,d:Long=0)=m[k]?.toLongOrNull()?:d
 override fun toString()=m.entries.joinToString(",","{","}"){(k,v)->"\"$k\":"+if(k=="size"||k=="part_size")v else "\"$v\""}
}
