package app.mobile.realtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import app.mobile.auth.SignIns
import app.mobile.auth.StoredSession
import app.mobile.auth.TokenRefresher
import app.mobile.auth.TokenStore
import app.mobile.config.AppConfiguration
import app.mobile.di.RefreshClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** WebSockets on the app's OkHttp client (its `X-Client`/`X-App-Version` headers included). */
class OkHttpFrameSocketFactory @Inject constructor(@RefreshClient client: OkHttpClient) : FrameSocketFactory {
    // No read timeout: a quiet socket is normal, and the Socket.IO heartbeat decides when it is dead.
    private val client = client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()

    override fun open(url: String): FrameSocket {
        val frames = Channel<String>(Channel.UNLIMITED)
        val webSocket = client.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    frames.trySend(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(NORMAL_CLOSURE, null)
                    frames.close()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    frames.close()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    frames.close()
                }
            },
        )
        return object : FrameSocket {
            override val frames: Channel<String> = frames

            override fun send(text: String): Boolean = webSocket.send(text)

            override val isBehind: Boolean get() = webSocket.queueSize() > 0

            override fun close() {
                webSocket.close(NORMAL_CLOSURE, null)
                frames.close()
            }
        }
    }

    private companion object {
        const val NORMAL_CLOSURE = 1000
    }
}

/** The stored access token, refreshed through the same single-flight refresher as REST. */
class TokenRealtimeAuth @Inject constructor(
    private val store: TokenStore,
    private val refresher: TokenRefresher,
) : RealtimeAuth {
    /** The session the last [token] came from: a refusal is answered for that sign-in only (UL-775). */
    @Volatile
    private var used: StoredSession? = null

    override fun token(): String? = store.session.value.also { used = it }?.tokens?.accessToken

    override suspend fun refresh(rejected: String): String? =
        used?.takeIf { it.tokens.accessToken == rejected }?.let { refresher.refresh(it) }
}

/**
 * Runs the [RealtimeClient] while it is useful: the app in the foreground, a network, a session.
 * Going to the background closes the socket (Android would cut it anyway); coming back, getting the
 * network back or signing in connects again, and every connect catches up through REST.
 */
@Singleton
class RealtimeService @Inject constructor(
    @ApplicationContext private val context: Context,
    configuration: AppConfiguration,
    factory: OkHttpFrameSocketFactory,
    auth: TokenRealtimeAuth,
    handler: RealtimeSync,
    private val signIns: SignIns,
) : Realtime {
    private val client = (configuration as? AppConfiguration.Ready)?.let {
        RealtimeClient(SocketIo.url(it.apiBaseUrl), factory, auth, handler)
    }
    override val state: StateFlow<ConnectionState> = client?.state ?: MutableStateFlow(ConnectionState.OFFLINE)

    override fun emit(name: String, payload: JsonObject): Boolean = client?.emit(name, payload) == true

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var started = false

    /** From the main thread, once (MobileApplication.onCreate). */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        val client = client ?: return
        if (started) return
        started = true
        val foreground = ProcessLifecycleOwner.get().lifecycle.currentStateFlow.map { it.isAtLeast(Lifecycle.State.STARTED) }
        // The sign-in, not just "signed in": another account needs a connection of its own.
        scope.launch {
            combine(foreground, network(), signIns.changes) { visible, online, session -> session.takeIf { visible && online } }
                .distinctUntilChanged()
                .collectLatest { wanted -> if (wanted != null) signIns.boundOr(Unit, wanted) { client.run() } }
        }
    }

    private fun network(): Flow<Boolean> = callbackFlow {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            trySend(true)
            awaitClose()
            return@callbackFlow
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(true)
            }

            override fun onLost(network: Network) {
                trySend(manager.activeNetwork != null)
            }
        }
        trySend(manager.activeNetwork != null)
        manager.registerDefaultNetworkCallback(callback)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged()
}
