package androidx.compose.runtime
import kotlin.reflect.KProperty
class State<T>(@Volatile var value:T)
fun <T> mutableStateOf(v:T)=State(v)
operator fun <T> State<T>.getValue(o:Any?,p:KProperty<*>)=value
operator fun <T> State<T>.setValue(o:Any?,p:KProperty<*>,v:T){value=v}
