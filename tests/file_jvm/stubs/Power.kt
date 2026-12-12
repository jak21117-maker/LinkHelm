package android.os
class PowerManager{companion object{const val PARTIAL_WAKE_LOCK=1};fun newWakeLock(level:Int,tag:String)=WakeLock();class WakeLock{var isHeld=false;fun setReferenceCounted(v:Boolean){};fun acquire(ms:Long){isHeld=true};fun release(){isHeld=false}}}
