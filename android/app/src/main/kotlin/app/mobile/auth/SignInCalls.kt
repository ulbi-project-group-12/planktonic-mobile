package app.mobile.auth

import app.mobile.BuildConfig
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import retrofit2.Retrofit

/**
 * The sign-in a request was started in; [BearerTokenInterceptor] sends it in no other. [mayLeave] is asked last of
 * all, by [LeavingInterceptor].
 */
class AskedSignIn(val signIn: Int, val mayLeave: suspend () -> Boolean = { true }) {
    suspend fun ensureMayLeave() {
        if (!mayLeave()) throw NotSentException()
    }
}

/** What the request was to send may not leave any more ([leaving]): nothing of this attempt went out. */
class NotSentException : IOException("Not sent")

/** The work's sign-in is over: its request was not sent, or its answer is nobody's any more. */
class SignInChangedException : IOException("The sign-in changed meanwhile")

private val askedSignIn = ThreadLocal<AskedSignIn?>()

/**
 * Which sign-in a piece of work belongs to (UL-783). Everything asked of the server with a session runs
 * in [bound]: a [SessionApi] cannot be called anywhere else, and an answer reaches what is stored on
 * the device through [SignedIn.write]. When another sign-in begins or this one ends, the work stops
 * with a [SignInChangedException]; a token refresh keeps the sign-in.
 *
 * [bound] belongs around the whole action or job, since the sign-in is the one of the moment it starts.
 * Inside another [bound] it goes on with that one's.
 */
@Singleton
class SignIns @Inject constructor(private val store: TokenStore) {
    /**
     * One change of account, or write of an answer, at a time. Never held while a request to our
     * server is out, and always taken before a repository's own lock, as the sign-out hooks do. The
     * push hook may wait for FCM under it, for 5 seconds at most.
     */
    private val lock = Mutex()

    /** The sign-in of this moment; null when signed out. */
    val current: Int? get() = store.session.value?.signIn

    /** See [TokenStore.last]. */
    val last: LastSignIn? get() = store.last

    /** The id of the sign-in of this moment, see [StoredSession.signInId]. */
    val currentId: String? get() = store.session.value?.signInId

    /** See [TokenStore.user]. */
    val user: StateFlow<String?> get() = store.user

    /** See [TokenStore.mayLeave]. */
    fun mayLeave(authorId: String, signInId: String?): Boolean = store.mayLeave(authorId, signInId)

    /** See [TokenStore.signedOut]. */
    val signedOut: Set<SignOutNote> get() = store.signedOut

    /** The person signed out after this was written: it is not stored, sent or given back. */
    fun isSignedOut(authorId: String, signInId: String?): Boolean = store.signedOut.any { it.covers(authorId, signInId) }

    fun forgetEarlierSignOuts() = store.forgetEarlierSignOuts()

    /** The device's sign-in as it changes; a token refresh keeps it. */
    val changes: Flow<Int?> = store.session.map { it?.signIn }.distinctUntilChanged()

    private val unfinished = MutableStateFlow(0)

    /** Grows when the server has dropped sign-ins that still waited for their second factor (UL-723). */
    val unfinishedEnded: StateFlow<Int> = unfinished.asStateFlow()

    /** A password reset went through. The app cannot tell whose it was: an unfinished sign-in here may be its account's. */
    fun endUnfinished() = unfinished.update { it + 1 }

    /** The sign-in of the caller's work, else the one of this moment. */
    private suspend fun inherited(): Int? = currentCoroutineContext()[SignedIn]?.signIn ?: current

    /** Runs [block] for [signIn]; throws [SignInChangedException] when that is not the sign-in to its end. */
    suspend fun <T> bound(signIn: Int? = null, block: suspend SignedIn.() -> T): T {
        val work = SignedIn(signIn ?: inherited() ?: throw SignInChangedException(), store, lock)
        return withContext(work + askedSignIn.asContextElement(AskedSignIn(work.signIn))) { work.whileCurrent { work.block() } }
    }

    /** [bound], with [ended] as the result when the sign-in is over. */
    suspend fun <T> boundOr(ended: T, signIn: Int? = null, block: suspend SignedIn.() -> T): T =
        try {
            bound(signIn, block)
        } catch (_: SignInChangedException) {
            ended
        }

    /**
     * Starts or ends a session: no answer is written meanwhile, and none of the last session's after.
     * A cancelled caller leaves no account half purged. [block] holds no other [change] and no [SignedIn.write].
     */
    suspend fun <T> change(block: suspend () -> T): T = lock.alone(block = block)
}

/** In the context of what runs in [alone] with [lock]; [holds] until that is over. */
private class Alone(val lock: Mutex) : AbstractCoroutineContextElement(Alone) {
    @Volatile
    var holds = true

    companion object Key : CoroutineContext.Key<Alone>
}

/**
 * The caller's context, its sign-in included, for work that goes on beside the caller. Make a scope of its own from
 * this and not from the context itself: work started in a [SignedIn.write] is not in it, and takes the lock in turn.
 */
internal suspend fun contextOfOwnWork(): CoroutineContext = currentCoroutineContext().minusKey(Job).minusKey(Alone)

/**
 * Runs [block] to its end with the lock, which does not let its holder in twice: a [block] in a [block] would wait
 * for itself for ever, with every other answer and the sign-out behind it. With [failsNested] that fails at once,
 * as an [Error], since many callers take an exception for a failed request. In a release build it runs under the
 * lock that is held already (UL-1017).
 */
internal suspend fun <T> Mutex.alone(failsNested: Boolean = BuildConfig.DEBUG, block: suspend () -> T): T {
    val around = currentCoroutineContext()[Alone]
    if (around?.lock === this && around.holds) {
        if (failsNested) throw AssertionError("A SignIns.change or SignedIn.write inside another one: it would wait for itself")
        return block()
    }
    return withLock {
        val alone = Alone(this)
        try {
            withContext(NonCancellable + alone) { block() }
        } finally {
            alone.holds = false
        }
    }
}

/**
 * The requests of [block] go out only while [mayLeave] says so. It is asked when they are made, and again after
 * every wait for a place in the queue, a connection or a new token; then a [NotSentException] ends them.
 */
suspend fun <T> SignedIn.leaving(mayLeave: suspend () -> Boolean, block: suspend () -> T): T =
    withContext(askedSignIn.asContextElement(AskedSignIn(signIn, mayLeave))) { block() }

/** Work of one sign-in, see [SignIns.bound]. */
class SignedIn internal constructor(val signIn: Int, private val store: TokenStore, private val lock: Mutex) :
    AbstractCoroutineContextElement(SignedIn) {
    internal companion object Key : CoroutineContext.Key<SignedIn>

    fun ensureCurrent() {
        if (store.session.value?.signIn != signIn) throw SignInChangedException()
    }

    /** Neither a result nor a failure of [block] comes back once the sign-in is over. */
    internal suspend fun <T> whileCurrent(block: suspend () -> T): T {
        ensureCurrent()
        val result = try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ensureCurrent()
            throw failure
        }
        ensureCurrent()
        return result
    }

    /** Calls the api; neither an answer nor a failure comes back once the sign-in is over. */
    suspend operator fun <A, T> SessionApi<A>.invoke(call: suspend A.() -> T): T = send(this@SignedIn, call)

    /**
     * Writes what came of an answer, unless the sign-in is over. An account change waits for [block],
     * and so does a cancellation: it must hold only local work, and no other [write].
     */
    suspend fun <T> write(block: suspend () -> T): T = lock.alone {
        ensureCurrent()
        block()
    }
}

/** Routes that need a session. They can be called only in [SignIns.bound]. */
class SessionApi<A>(private val api: A) {
    internal suspend fun <T> send(work: SignedIn, call: suspend A.() -> T): T = work.whileCurrent {
        askedSignIn.get()?.ensureMayLeave()
        api.call()
    }
}

/** Makes [SessionApi]s only, so no route can be reached with the session's token but outside a sign-in. */
class SessionRetrofit(private val retrofit: Retrofit) {
    fun <A> create(api: Class<A>): SessionApi<A> = SessionApi(retrofit.create(api))
}

/** Tags requests with the sign-in of their work. Retrofit makes the call on the caller's own thread. */
class SignInCalls(private val calls: Call.Factory) : Call.Factory {
    override fun newCall(request: Request): Call {
        val asked = askedSignIn.get() ?: return calls.newCall(request)
        return calls.newCall(request.newBuilder().tag(AskedSignIn::class.java, asked).build())
    }
}
