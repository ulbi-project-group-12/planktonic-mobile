package app.mobile

import app.mobile.auth.SessionRetrofit
import app.mobile.auth.TokenRefresher
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.di.AppModule
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import okhttp3.OkHttpClient

/**
 * A server behind a proxy that lost its answer: every DELETE runs [onDelete] and gets a 503 with `Retry-After: 0`,
 * after which OkHttp by itself sends any request again. Everything else gets [body].
 */
class RepeatingServer(store: MemoryTokenStore, private val onDelete: () -> Unit = {}, private val body: () -> String) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val requests = CopyOnWriteArrayList<String>()

    private val configuration = AppConfiguration.Ready(AppEnvironment.DEV, "http://127.0.0.1:${socket.localPort}")
    private val base = OkHttpClient()
    private val refresher = TokenRefresher(store, AppModule.refreshApi(configuration, base))

    /** The app's two clients for a session. */
    val regular: SessionRetrofit = AppModule.sessionRetrofit(configuration, base, store, refresher)
    val singleShot: SessionRetrofit = AppModule.singleShotRetrofit(configuration, base, store, refresher)

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                try {
                    socket.accept().use { connection ->
                        val lines = connection.getInputStream().bufferedReader()
                        val request = lines.readLine()?.substringBeforeLast(' ') ?: return@use
                        while (!lines.readLine().isNullOrEmpty()) Unit
                        requests += request
                        val deleted = request.startsWith("DELETE")
                        if (deleted) onDelete()
                        val answer = if (deleted) "" else body()
                        val status = if (deleted) "503 Service Unavailable\r\nRetry-After: 0" else "200 OK\r\nContent-Type: application/json"
                        connection.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: ${answer.length}\r\nConnection: close\r\n\r\n$answer".toByteArray())
                    }
                } catch (_: IOException) {
                    // Closed, or the client went.
                }
            }
        }
    }

    override fun close() = socket.close()
}
