package app.mobile.auth

import app.mobile.files.UploadApiException
import app.mobile.tasks.neverLeft
import java.io.IOException
import java.net.URISyntaxException
import java.time.DateTimeException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import retrofit2.HttpException

/**
 * [call] with an answer the generated client cannot read as a [SerializationException], whatever its adapters
 * for dates, ids and addresses throw. The text of the answer is not in the message.
 */
internal suspend fun <T> readAnswer(call: suspend () -> T): T = try {
    call()
} catch (malformed: DateTimeException) {
    throw SerializationException("Unreadable date", malformed)
} catch (malformed: URISyntaxException) {
    throw SerializationException("Unreadable address", malformed)
} catch (malformed: IllegalArgumentException) {
    // A SerializationException is one too.
    throw malformed as? SerializationException ?: SerializationException("Unreadable value", malformed)
}

/** What came of a request. No data classes: an answer may hold a secret, and must not be printed with it. */
internal sealed interface Reply<out T> {
    class Ok<T>(val value: T) : Reply<T>

    /**
     * [status] and [code] are the api's, null without an answer of its. [unclear]: the server may have done what it
     * was asked all the same.
     */
    class Failed(val status: Int?, val code: String?, val retryAfterMs: Long?, val unclear: Boolean) : Reply<Nothing>
}

/** The outcome of [call]; only the end of the caller or of its sign-in is thrown. */
internal suspend fun <T> reply(call: suspend () -> T): Reply<T> = try {
    Reply.Ok(readAnswer(call))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (ended: SignInChangedException) {
    throw ended
} catch (error: HttpException) {
    val refusal = UploadApiException.of(error)
    Reply.Failed(refusal.status, refusal.code, refusal.retryAfterMs, unclear = refusal.status == 408 || refusal.status >= 500)
} catch (error: IOException) {
    Reply.Failed(null, null, null, unclear = !error.neverLeft())
} catch (_: SerializationException) {
    // Not the api's answer. Its text would hold a part of that, so it goes no further.
    Reply.Failed(200, null, null, unclear = true)
}
