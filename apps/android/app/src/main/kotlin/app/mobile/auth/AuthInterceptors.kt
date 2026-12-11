package app.mobile.auth

import kotlinx.coroutines.runBlocking
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

private const val AUTHORIZATION = "Authorization"
private const val BEARER = "Bearer "

/** Adds the session's access token to every request that does not carry its own. */
class BearerTokenInterceptor(private val store: TokenStore) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val token = store.tokens.value?.accessToken
        if (token == null || request.header(AUTHORIZATION) != null) return chain.proceed(request)
        return chain.proceed(request.newBuilder().header(AUTHORIZATION, BEARER + token).build())
    }
}

/**
 * OkHttp's answer to a 401: refresh once ([TokenRefresher] keeps it to one in flight) and retry the
 * request with the new token. A request sent without a token (sign-in itself) or already retried is
 * left to fail, so a wrong password never triggers a refresh and nothing loops.
 */
class RefreshAuthenticator(private val refresher: TokenRefresher) : Authenticator {
    override fun authenticate(route: Route?, response: Response): Request? {
        val sent = response.request.header(AUTHORIZATION)?.removePrefix(BEARER) ?: return null
        if (response.priorResponse != null) return null
        // OkHttp calls this on its own background thread, never the main one.
        val fresh = runBlocking { refresher.refresh(sent) } ?: return null
        return response.request.newBuilder().header(AUTHORIZATION, BEARER + fresh).build()
    }
}
