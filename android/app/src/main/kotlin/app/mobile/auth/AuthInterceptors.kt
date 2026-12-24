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
 * Adds the session's access token to every request, and tags the request with that session, so a 401
 * is answered for the sign-in that sent it ([RefreshAuthenticator]). A request goes out only under the
 * sign-in it was started in ([SignIns.bound]); one that names none is not sent at all.
 */
class BearerTokenInterceptor(private val store: TokenStore) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val session = store.session.value
        val asked = request.tag(AskedSignIn::class.java)
        if (asked == null || session?.signIn != asked.signIn) throw SignInChangedException()
        return chain.proceed(
            request.newBuilder()
                .header(AUTHORIZATION, BEARER + session.tokens.accessToken)
                .tag(StoredSession::class.java, session)
                .build(),
        )
    }
}

/**
 * The last thing before a request is written to its connection, for each attempt: also for one repeated with a new
 * token or on another connection. What is written cannot be taken back. A network interceptor, see [sessionClient].
 */
class LeavingInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        // On OkHttp's own background thread, never the main one.
        chain.request().tag(AskedSignIn::class.java)?.let { asked -> runBlocking { asked.ensureMayLeave() } }
        return chain.proceed(chain.request())
    }
}

/**
 * OkHttp's answer to a 401: refresh once ([TokenRefresher] keeps it to one in flight) and retry the
 * request with the new token. A request already retried or sent by an earlier sign-in is left to fail:
 * nothing loops, and no request of one account is repeated on another.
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
