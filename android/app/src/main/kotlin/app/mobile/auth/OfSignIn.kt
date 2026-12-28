package app.mobile.auth

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow

/** What a screen shows, and the sign-in it was made for. */
data class OfSignIn<T>(val signIn: Int?, val value: T)

/**
 * The value while its sign-in is the one of now ([current]), else null. A state that nobody collects keeps its last value,
 * and a screen shows that in its first frame: so it is asked at every look, not only when something new comes.
 */
fun <T : Any> StateFlow<OfSignIn<T?>?>.onlyFor(current: () -> Int?): StateFlow<T?> = OnlyFor(this, current)

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class OnlyFor<T : Any>(private val all: StateFlow<OfSignIn<T?>?>, private val current: () -> Int?) : StateFlow<T?> {
    override val value: T? get() = shown(all.value)

    override val replayCache: List<T?> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<T?>): Nothing {
        var isFirst = true
        var last: T? = null
        all.collect {
            val next = shown(it)
            if (isFirst || next != last) {
                isFirst = false
                last = next
                collector.emit(next)
            }
        }
    }

    private fun shown(of: OfSignIn<T?>?): T? = of?.takeIf { it.signIn == current() }?.value
}
