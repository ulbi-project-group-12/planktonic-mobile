package app.mobile.auth

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** What a screen shows, and the sign-in it was made for. */
data class OfSignIn<T>(val signIn: Int?, val value: T)

/**
 * The value while its sign-in is the one of now ([current]), else null. A state that nobody collects keeps its last value,
 * and a screen shows that in its first frame: so it is asked at every look, not only when something new comes. Whoever
 * collects hears of the next sign-in by [changes]. The same goes for whatever else the last value may have outlived: [asOfNow]
 * puts it right, and [changes] tells of that too.
 */
fun <T : Any> StateFlow<OfSignIn<T?>?>.onlyFor(changes: Flow<*>, asOfNow: (T) -> T = { it }, current: () -> Int?): StateFlow<T?> = OnlyFor(this, changes, current, asOfNow)

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class OnlyFor<T : Any>(private val all: StateFlow<OfSignIn<T?>?>, private val changes: Flow<*>, private val current: () -> Int?, private val asOfNow: (T) -> T) :
    StateFlow<T?> {
    override val value: T? get() = shown(all.value)

    override val replayCache: List<T?> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<T?>): Nothing {
        // Neither of the two ends.
        combine(all, changes) { of, _ -> shown(of) }.distinctUntilChanged().collect(collector)
        awaitCancellation()
    }

    private fun shown(of: OfSignIn<T?>?): T? = of?.takeIf { it.signIn == current() }?.value?.let(asOfNow)
}
