package app.mobile.auth

import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** How long one refresh may take in all: every request that got a 401 waits for it. */
private const val REFRESH_TIMEOUT_SECONDS = 20L

/** The client the refresh call itself goes through: no session, so a 401 there never refreshes. */
fun refreshClient(base: OkHttpClient): OkHttpClient =
    base.newBuilder().callTimeout(REFRESH_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()

/**
 * Every other call: the access token on each request, one shared refresh on a 401 (UL-511).
 *
 * It has a dispatcher of its own. OkHttp runs at most 5 calls to a host per dispatcher, and a call
 * that got a 401 keeps its place while it waits for the refresh. On a shared dispatcher five such
 * calls would leave no place for the refresh, and all of them would wait forever (UL-784).
 */
fun sessionClient(base: OkHttpClient, store: TokenStore, refresher: TokenRefresher): OkHttpClient =
    base.newBuilder()
        .dispatcher(Dispatcher())
        .addInterceptor(BearerTokenInterceptor(store))
        .authenticator(RefreshAuthenticator(refresher))
        .build()
