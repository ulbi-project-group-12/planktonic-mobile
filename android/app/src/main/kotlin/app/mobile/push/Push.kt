package app.mobile.push

import android.content.Context
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.chats.ChannelOpenings
import com.google.android.gms.tasks.Task
import dagger.hilt.android.qualifiers.ApplicationContext
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import retrofit2.http.Body
import retrofit2.http.POST
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/*
 * Push notifications on Android (UL-520) over FCM. The api side is UL-496 (devices) and UL-497
 * (sending). Firebase is configured from build properties instead of google-services.json, so that no
 * project file is committed: a build without them has no push at all, and nothing else changes.
 */

/** The Firebase project's Android app, from `firebase*` Gradle properties; blank when not set up. */
data class FirebaseConfig(val appId: String, val apiKey: String, val projectId: String, val senderId: String) {
    val complete: Boolean get() = listOf(appId, apiKey, projectId, senderId).all { it.isNotBlank() }
}

/** Where the device's push token comes from: FCM in the app, a fake in tests. */
interface PushTokenSource {
    /** False in a build without a Firebase project: no token, no permission prompt. */
    val available: Boolean

    /** Sets the push service up; call once, early (the application's onCreate). */
    fun prepare()

    suspend fun token(): String?

    /** Drops the token, so that this device stops getting the signed-out account's pushes. */
    suspend fun delete()
}

class FirebasePushTokenSource(private val context: Context, private val config: FirebaseConfig) : PushTokenSource {
    override val available: Boolean get() = config.complete

    private val messaging: FirebaseMessaging? by lazy {
        if (!available) return@lazy null
        if (FirebaseApp.getApps(context).none { it.name == FirebaseApp.DEFAULT_APP_NAME }) {
            FirebaseApp.initializeApp(
                context,
                FirebaseOptions.Builder()
                    .setApplicationId(config.appId)
                    .setApiKey(config.apiKey)
                    .setProjectId(config.projectId)
                    .setGcmSenderId(config.senderId)
                    .build(),
            )
        }
        FirebaseMessaging.getInstance()
    }

    override fun prepare() {
        messaging
    }

    override suspend fun token(): String? = messaging?.token?.await()

    override suspend fun delete() {
        messaging?.deleteToken()?.await()
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        val error = task.exception
        when {
            error != null -> continuation.resumeWithException(error)
            task.isCanceled -> continuation.cancel()
            else -> continuation.resume(task.result)
        }
    }
}

/**
 * Whether the server may hold this device's token for a session, kept across launches: a sign-out
 * that could not delete the token (offline) tries again on the next launch.
 */
interface PushState {
    var registered: Boolean
}

class PreferencesPushState(context: Context) : PushState {
    private val preferences = context.getSharedPreferences("push", Context.MODE_PRIVATE)
    override var registered: Boolean
        get() = preferences.getBoolean(KEY, false)
        set(value) {
            preferences.edit().putBoolean(KEY, value).apply()
        }

    private companion object {
        const val KEY = "registered"
    }
}

/** `POST /api/me/push-devices` (UL-496), by hand until the generated client is regenerated. */
interface PushDevicesApi {
    @POST("api/me/push-devices")
    suspend fun register(@Body body: RegisterPushDeviceRequest): PushDeviceResponse
}

@Serializable
data class RegisterPushDeviceRequest(val platform: String, val token: String, val appVersion: String)

@Serializable
data class PushDeviceResponse(val id: String)

/**
 * Keeps the server's copy of this device's token current. It sends the token on every launch while
 * signed in, after every sign-in and whenever FCM issues a new one, even when it has not changed:
 * the server keeps `lastSeenAt` by it, and FCM treats a token unused for about a month as stale.
 * The server drops the device when the session ends; on sign-out the token itself is deleted too.
 */
@Singleton
class PushRegistrar(
    private val source: PushTokenSource,
    private val api: SessionApi<PushDevicesApi>,
    private val signIns: SignIns,
    private val state: PushState,
    private val appVersion: String,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) : SignOutHook {
    @Inject
    constructor(
        source: PushTokenSource,
        api: SessionApi<PushDevicesApi>,
        signIns: SignIns,
        @ApplicationContext context: Context,
        appVersion: app.mobile.version.AppVersion,
    ) : this(source, api, signIns, PreferencesPushState(context), appVersion.toString(), CoroutineScope(SupervisorJob() + Dispatchers.IO))

    val available: Boolean get() = source.available

    /** Delete and read the token one at a time, so a slow sign-out delete never undoes the next sign-in's. */
    private val lock = Mutex()

    /** One registration at a time, in order. Apart from [lock]: a sign-out waits for no request. */
    private val sending = Mutex()

    private class Sent(val signIn: Int, val at: Long)

    @Volatile
    private var lastSent: Sent? = null

    /** The last deletion asked for. They run in line, so once it is over all are. */
    @Volatile
    private var deletion: Job? = null

    fun start() {
        if (!source.available) return
        source.prepare()
        scope.launch {
            // A sign-out that could not delete the token (offline) finishes now. A sign-in meanwhile is not held up by it.
            if (signIns.current == null && state.registered) startDeletion()
            // The current state first (a launch while signed in), then every new sign-in.
            // A call still out for the last one gives way, and holds up neither its end nor the next.
            signIns.changes.collectLatest { if (it != null) register() }
        }
    }

    /**
     * The app came to the front: send the token again, at most once an hour in one sign-in, for
     * `lastSeenAt`. What the last account sent does not hold up a new one whose registration failed.
     */
    fun onForeground() {
        if (!source.available) return
        val sent = lastSent
        if (sent != null && sent.signIn == signIns.current && clock() - sent.at < RESEND_MS) return
        registerInBackground()
    }

    /** One that comes during a deletion may be what is deleted: the registration then reads the token itself. */
    fun onNewToken(token: String) = registerInBackground(token.takeUnless { deletion?.isActive == true })

    /** For the sign-in of this moment only: a call without an answer ends with it, and holds up no registration of the next. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun registerInBackground(known: String? = null) {
        val signIn = signIns.current ?: return
        scope.launch { signIns.changes.mapLatest { if (it == signIn) signIns.boundOr(false, signIn) { register(known) } }.first() }
    }

    /**
     * True when the server has the token. A failure waits for the next launch, sign-in or token.
     *
     * While the last account's token is still being deleted, it is sent first, as it is (UL-1017): if the server did
     * not hear of the sign-out, it goes on sending that account's pushes here, and this moves the token to the new
     * session at once. The token after the deletion follows, strictly later: the server keeps one for a session, the last.
     */
    suspend fun register(known: String? = null): Boolean {
        if (!source.available) return false
        return signIns.boundOr(false) {
            sending.withLock {
                try {
                    deletion?.let { takeOver(it) }
                    // Behind every deletion asked for so far.
                    val token = lock.withLock {
                        (known ?: source.token())?.also {
                            ensureCurrent()
                            state.registered = true
                        }
                    } ?: return@withLock false
                    send(token)
                    lastSent = Sent(signIn, clock())
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            }
        }
    }

    /**
     * Sends the token that the deletion [running] is about to take away, without [lock], which that one holds.
     * Tried again while the deletion goes on: until it works, the last account's pushes may still come here.
     */
    private suspend fun SignedIn.takeOver(running: Job) {
        var wait = TAKE_OVER_RETRY_MS
        while (running.isActive) {
            try {
                val token = source.token() ?: return
                // Otherwise it may be the new one, which goes out only with [PushState.registered] set.
                if (running.isActive) send(token)
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                withTimeoutOrNull(wait) { running.join() }
                wait *= 2
            }
        }
    }

    private suspend fun SignedIn.send(token: String) = api { register(RegisterPushDeviceRequest(PLATFORM, token, appVersion)) }

    override suspend fun onSignOut() {
        if (!source.available || !state.registered) return
        // Also runs before a new session is saved: never hold a sign-in up for long.
        withTimeoutOrNull(DELETE_TIMEOUT_MS) { startDeletion().join() }
    }

    /**
     * FCM goes on deleting whether it is waited for or not, so the deletion keeps [lock] to its end: the next sign-in
     * registers for good only with the token after it (UL-1017). In line for [lock] at once, so before the next
     * sign-in, whose session is not saved yet.
     */
    private fun startDeletion(): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { deleteToken() }.also { deletion = it }

    private suspend fun deleteToken() = lock.withLock {
        // An earlier deletion that was slow has done it.
        if (!state.registered) return@withLock
        try {
            source.delete()
            state.registered = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Kept as registered: the next launch tries again.
        }
    }

    private companion object {
        const val PLATFORM = "android"
        const val DELETE_TIMEOUT_MS = 5_000L
        const val TAKE_OVER_RETRY_MS = 2_000L
        const val RESEND_MS = 60 * 60 * 1000L
    }
}

/** The conversation a tapped notification is about; one of the notification centre (UL-671) also leads to a message or a thread in it. */
data class PushTarget(val workspaceId: String, val channelId: String, val seq: Long? = null, val threadRootId: String? = null)

/**
 * A message push's `data` (UL-497: `type`, `workspaceId`, `channelId`, `messageId`), which FCM puts in
 * the extras of the activity a tapped notification opens. Anything else is not a push of ours.
 */
object PushExtras {
    const val TYPE = "type"
    const val WORKSPACE_ID = "workspaceId"
    const val CHANNEL_ID = "channelId"
    const val MESSAGE_ID = "messageId"
    val KEYS = listOf(TYPE, WORKSPACE_ID, CHANNEL_ID, MESSAGE_ID)

    private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    fun isId(text: String): Boolean = UUID.matches(text)

    fun target(get: (String) -> String?): PushTarget? {
        if (get(TYPE) != "message") return null
        val workspace = get(WORKSPACE_ID)?.takeIf(UUID::matches) ?: return null
        val channel = get(CHANNEL_ID)?.takeIf(UUID::matches) ?: return null
        return PushTarget(workspace.lowercase(), channel.lowercase())
    }
}

/**
 * A tapped notification's conversation, waiting for the chats screen (and for a sign-in). Dropped on
 * sign-out and before a new session, so it never opens for another account.
 */
@Singleton
class PendingPushOpen @Inject constructor() : SignOutHook {
    /** [isOpen] ends once: true when the shell shows the conversation, false when it will not. */
    class Opening(val target: PushTarget, val asked: Int, val yields: Boolean = false) {
        val isOpen = CompletableDeferred<Boolean>()
    }

    private val state = MutableStateFlow<Opening?>(null)
    val opening: StateFlow<Opening?> = state.asStateFlow()

    /** The hand-over to the shell, and the order in which the user asked for what it is to open. */
    val openings = ChannelOpenings()

    fun set(target: PushTarget): Opening = set(Opening(target, openings.ask()))

    /** For the wish [asked], which was looked up first (UL-671): it gives way to any newer one, see [ChannelOpening]. */
    fun set(target: PushTarget, asked: Int): Opening = set(Opening(target, asked, yields = true))

    private fun set(newer: Opening) = newer.also { state.getAndUpdate { newer }?.isOpen?.complete(false) }

    fun take(): Opening? = state.getAndUpdate { null }

    /** Whoever asked for it does not wait any more: it does not open later. */
    fun withdraw(opening: Opening) {
        opening.isOpen.complete(false)
        state.compareAndSet(opening, null)
    }

    override suspend fun onSignOut() {
        take()?.isOpen?.complete(false)
        openings.clear()
    }
}
