package app.mobile.auth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One local change of account at a time, shared with writes that must not land in the next account
 * (UL-779). Never hold it while a request to our server is out.
 */
internal object AccountLock {
    @PublishedApi
    internal val mutex = Mutex()

    suspend inline fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }
}
