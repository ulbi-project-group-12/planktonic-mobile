package app.mobile.auth

import kotlinx.coroutines.runBlocking
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

private const val AUTHORIZATION = "Authorization"
private const val BEARER = "Bearer "

/**
 * Adds the session's access token to every request that does not carry its own, and tags the request
 * with that session, so a 401 is answered for the sign-in that sent it ([RefreshAuthenticator]).
 * A request made inside [sentAs] fails instead of going out under another sign-in.
 */
class BearerTokenInterceptor(private val store: TokenStore) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val session = store.session.value
        val asked = request.tag(AskedSignIn::class.java)
        if (asked != null && session?.signIn != asked.signIn) throw SignInChangedException()
        if (session == null || request.header(AUTHORIZATION) != null) return chain.proceed(request)
        return chain.proceed(
            request.newBuilder()
                .header(AUTHORIZATION, BEARER + session.tokens.accessToken)
                .tag(StoredSession::class.java, session)
                .build(),
        )
    }
}

/**
 * OkHttp's answer to a 401: refresh once ([TokenRefresher] keeps it to one in flight) and retry the
 * request with the new token. A request sent without a token (sign-in itself), already retried, or
 * sent by an earlier sign-in is left to fail: a wrong password never triggers a refresh, nothing
 * loops, and no request of one account is repeated on another.
 */
class RefreshAuthenticator(private val refresher: TokenRefresher) : Authenticator {
    override fun authenticate(route: Route?, response: Response): Request? {
        val sent = response.request.tag(StoredSession::class.java) ?: return null
        if (response.priorResponse != null) return null
        // OkHttp calls this on its own background thread, never the main one.
        val fresh = runBlocking { refresher.refresh(sent) } ?: return null
        return response.request.newBuilder().header(AUTHORIZATION, BEARER + fresh).build()
    }
}
