package app.mobile.chats

import javax.inject.Inject
import javax.inject.Singleton

/** Until when the server takes no message and no reply of the user (a 429), on `Clock.elapsedRealtime` (UL-1046). In memory. */
@Singleton
class SendLimit @Inject constructor() {
    private var until = 0L

    /** [named]: what the server said; null when it did not. A shorter limit does not end a longer one. */
    @Synchronized
    fun note(named: Long?, now: Long) {
        until = maxOf(until, now + (named ?: UNNAMED_MS))
    }

    /** Milliseconds from [now] on, 0 without a limit. */
    @Synchronized
    fun left(now: Long): Long = (until - now).coerceAtLeast(0)

    @Synchronized
    fun clear() {
        until = 0
    }

    companion object {
        const val UNNAMED_MS = 10_000L

        /** A reply waits so long, and says "not sent" when it would be longer. */
        const val SHORT_MS = 10_000L
    }
}
