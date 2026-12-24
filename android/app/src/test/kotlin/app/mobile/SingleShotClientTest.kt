package app.mobile

import app.mobile.auth.singleShotClient
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** A group's POST reaches the server once (UL-625), also over a kept-alive connection that is gone. */
class SingleShotClientTest {
    /**
     * Answers 200, except to the first POST: [firstPost], or with none it closes the connection once it
     * has read the request.
     */
    private class Server(private val firstPost: String? = null) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<String>()
        val url = "http://127.0.0.1:${socket.localPort}/"

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val connection = try {
                        socket.accept()
                    } catch (_: IOException) {
                        break
                    }
                    thread(isDaemon = true) {
                        connection.use {
                            val input = BufferedInputStream(it.getInputStream())
                            while (true) {
                                val method = read(input) ?: break
                                requests += method
                                val first = method == "POST" && requests.count { seen -> seen == "POST" } == 1
                                if (first && firstPost == null) break
                                val status = if (first) firstPost else "200 OK"
                                it.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 0\r\n\r\n".toByteArray())
                            }
                        }
                    }
                }
            }
        }

        private fun read(input: InputStream): String? {
            fun line(): String? {
                val text = StringBuilder()
                while (true) {
                    val byte = input.read()
                    if (byte < 0) return null
                    if (byte == '\n'.code) return text.toString().trimEnd('\r')
                    text.append(byte.toChar())
                }
            }
            val first = line() ?: return null
            var length = 0
            while (true) {
                val header = line() ?: return null
                if (header.isEmpty()) break
                if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
            }
            repeat(length) { input.read() }
            return first.substringBefore(' ')
        }

        override fun close() = socket.close()
    }

    @Test
    fun aPostIsNotSentAgainWhenTheConnectionDiesUnderIt() = Server().use { server ->
        val client = singleShotClient(OkHttpClient())
        client.newCall(Request.Builder().url(server.url).build()).execute().close()

        assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url(server.url).post("{}".toRequestBody()).build()).execute().close()
        }

        assertEquals(listOf("GET", "POST"), server.requests.toList())
    }

    @Test
    fun aPostIsNotSentAgainAfterA503ThatAsksForItAtOnce() = Server("503 Service Unavailable\r\nRetry-After: 0").use { server ->
        val client = singleShotClient(OkHttpClient())

        val code = client.newCall(Request.Builder().url(server.url).post("{}".toRequestBody()).build()).execute().use { it.code }

        assertEquals(503, code)
        assertEquals(listOf("POST"), server.requests.toList())
    }

    /** The "New message" sheet cannot be closed while this request is out, so it has to end. */
    @Test
    fun aSingleShotRequestEndsInHalfAMinute() {
        assertEquals(30_000, singleShotClient(OkHttpClient()).callTimeoutMillis)
    }
}
