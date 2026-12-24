package app.mobile.auth

import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/** How long one refresh may take in all: every request that got a 401 waits for it. */
private const val REFRESH_TIMEOUT_SECONDS = 20L

/** `COMPLETE_TIMEOUT_MS` of the web's file-uploads.ts. */
private const val COMPLETE_TIMEOUT_SECONDS = 60

private const val LETTER_TIMEOUT_SECONDS = 20

/**
 * The client the refresh call itself goes through: no session, so a 401 there never refreshes.
 *
 * It has a dispatcher of its own. OkHttp runs at most 5 calls to a host per dispatcher, and a call
 * that got a 401 keeps its place while it waits for the refresh. On a shared dispatcher five such
 * calls would leave no place for the refresh, and all of them would wait forever (UL-784).
 */
fun refreshClient(base: OkHttpClient): OkHttpClient =
    base.newBuilder()
        .dispatcher(Dispatcher())
        .callTimeout(REFRESH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

/** Calls without a session: signing in and what is asked before it. No token, and a 401 never refreshes. */
fun publicClient(base: OkHttpClient): OkHttpClient = base.newBuilder().addInterceptor(::waitForTheLetter).build()

/** The api answers a recovery request once its letter is sent, which may take it 10 seconds (UL-723). */
private fun waitForTheLetter(chain: Interceptor.Chain): Response {
    val slow = chain.request().url.encodedPath.endsWith("/login/two-factor/recovery")
    return (if (slow) chain.withReadTimeout(LETTER_TIMEOUT_SECONDS, TimeUnit.SECONDS) else chain).proceed(chain.request())
}

/** Calls that need a session: the access token on each request, one shared refresh on a 401 (UL-511). */
fun sessionClient(base: OkHttpClient, store: TokenStore, refresher: TokenRefresher): OkHttpClient =
    base.newBuilder()
        .addInterceptor(::failAsAnIOException)
        .addInterceptor(BearerTokenInterceptor(store))
        .addInterceptor(::waitForTheStorage)
        .addNetworkInterceptor(LeavingInterceptor())
        .authenticator(RefreshAuthenticator(refresher))
        .build()

/**
 * Around everything of a session's request that reads or writes on the device: the token, the refresh, the check
 * before a message leaves. OkHttp passes on only an IOException; any other ends its thread, and the app with it. Also
 * a CancellationException: the caller's own does not come this way, it cancels the call.
 */
private fun failAsAnIOException(chain: Interceptor.Chain): Response =
    try {
        chain.proceed(chain.request())
    } catch (failure: IOException) {
        throw failure
    } catch (failure: Exception) {
        throw IOException("The request failed on the device", failure)
    }

/** The longest a single-shot request takes in all: the sheet cannot be closed while it is out. */
const val SINGLE_SHOT_TIMEOUT_MS = 30_000L

/**
 * [client] that never sends a request a second time by itself (UL-625). OkHttp resends even a POST
 * when a kept-alive connection turns out to be gone, and a route that makes something new without an
 * idempotency key (a group conversation) would make it twice. A 401 is still refreshed and repeated:
 * the api did nothing with that request. It also resends on a 503 with `Retry-After: 0`, which a proxy
 * may answer after the api took the request, so that header never reaches it.
 */
fun singleShotClient(client: OkHttpClient): OkHttpClient =
    client.newBuilder()
        .retryOnConnectionFailure(false)
        .callTimeout(SINGLE_SHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        }
        .build()

/** The api copies and checks an uploaded file before it answers `complete`, for up to 30 seconds (UL-615). */
private fun waitForTheStorage(chain: Interceptor.Chain): Response {
    val path = chain.request().url.encodedPath
    val slow = path.contains("/files/") && path.endsWith("/complete")
    return (if (slow) chain.withReadTimeout(COMPLETE_TIMEOUT_SECONDS, TimeUnit.SECONDS) else chain).proceed(chain.request())
}
