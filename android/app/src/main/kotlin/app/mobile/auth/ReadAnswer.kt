package app.mobile.auth

import java.net.URISyntaxException
import java.time.DateTimeException
import kotlinx.serialization.SerializationException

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
