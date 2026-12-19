package app.mobile.auth

import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import java.io.IOException

/** The sign-in a request was started in; [BearerTokenInterceptor] sends it in no other. */
class AskedSignIn(val signIn: Int)

/** The request was not sent: its sign-in ended while it waited. */
class SignInChangedException : IOException("The sign-in changed before the request was sent")

private val askedSignIn = ThreadLocal<AskedSignIn?>()

/**
 * Runs [block] so that the requests it makes belong to [signIn]. A request gets its token only when
 * OkHttp sends it, which can be after another account signed in: without this, an edit of one
 * account would be written to the next one.
 */
suspend fun <T> sentAs(signIn: Int, block: suspend () -> T): T =
    withContext(askedSignIn.asContextElement(AskedSignIn(signIn))) { block() }

/** Tags the requests made inside [sentAs]. Retrofit makes the call on the caller's own thread. */
class SignInCalls(private val calls: Call.Factory) : Call.Factory {
    override fun newCall(request: Request): Call {
        val asked = askedSignIn.get() ?: return calls.newCall(request)
        return calls.newCall(request.newBuilder().tag(AskedSignIn::class.java, asked).build())
    }
}
