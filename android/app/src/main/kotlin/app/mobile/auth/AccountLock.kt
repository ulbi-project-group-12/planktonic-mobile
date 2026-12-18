package app.mobile.auth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One local change of account at a time: starting a session, ending one, and every write that must
 * not land in the next account. Never held while a request to our server is out. The push hook may
 * wait for FCM under it, for 5 seconds at most.
 */
@Singleton
class AccountLock @Inject constructor() {
    @PublishedApi
    internal val mutex = Mutex()

    suspend inline fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }
}
