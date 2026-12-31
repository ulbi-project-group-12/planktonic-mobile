package app.mobile.chats

import app.mobile.auth.GitHubSignIn
import app.mobile.files.UploadApiException
import app.mobile.tasks.isBareRefusal
import app.mobile.tasks.isRefusal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import okhttp3.Interceptor
import okhttp3.Response
import retrofit2.HttpException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/** Codes of a 403 or 404 that say nothing of the way into the channel: one message, one right, the account, the session, the platform, or what the channel is in. */
private val NOT_OF_CHANNEL = listOf("message.", "pin.", "auth.", "impersonation.", "platform.", "workspace.", "project.")

/** The server refused the channel itself, by the [status] and [code] of an answer to a request for it. */
internal fun isChannelRefusal(status: Int, code: String?): Boolean = isRefusal(status, code) && NOT_OF_CHANNEL.none { code?.startsWith(it) == true }

internal val UploadApiException.isChannelRefusal: Boolean get() = isChannelRefusal(status, code)

/** No clear answer: the server may have done it, or was never asked. */
internal val UploadApiException.isUnclear: Boolean get() = status >= 500 || status == 408 || isBareRefusal(status, code)

/** The code of the answer. The body stays for whoever reads it next. */
internal fun HttpException.peekCode(): String? = try {
    GitHubSignIn.errorCode(response()?.errorBody()?.source()?.peek()?.readUtf8())
} catch (_: IOException) {
    null
}

internal fun HttpException.isChannelRefusal(): Boolean = isChannelRefusal(code(), peekCode())

/** Of a write, whose other refusals may be about the right to write. The body stays for whoever reads it next. */
internal fun HttpException.saysNoChannel(): Boolean = code() == 404 && peekCode() == CHANNEL_NOT_FOUND

internal const val CHANNEL_NOT_FOUND = "channel.not_found"

/**
 * How often the server let the user into each channel (UL-938): a leave must not go by an older "not found".
 * [NoteChannelAccess] counts the answers of the channel's own routes, and [ConversationRepository] each list
 * that has it, stored or not, and a direct message that was opened. An upload link for the channel counts
 * too. The answer to a leave itself is none. A push of a message is counted apart ([pushes]).
 */
@Singleton
class ChannelAccess @Inject constructor() {
    private val counts = ConcurrentHashMap<String, Int>()
    private val pushes = ConcurrentHashMap<String, Int>()
    private val everywhere = AtomicInteger()

    /** The number of the last removal of each channel, by lowercase id, until the user is seen in it again. */
    private val removed = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val removals = AtomicInteger()

    /** How often each channel was removed, or the server refused a request for it, by lowercase id. */
    private val losses = MutableStateFlow<Map<String, Int>>(emptyMap())

    fun count(channelId: String): Int = (counts[channelId.lowercase()] ?: 0) + everywhere.get()

    fun note(channelId: String) {
        counts.merge(channelId.lowercase(), 1, Int::plus)
    }

    /**
     * How many pushes of the channel's messages came. In a busy group some are still on their way when a leave has
     * worked, so only the question about a lost channel counts them, never the leave.
     */
    fun pushes(channelId: String): Int = pushes[channelId.lowercase()] ?: 0

    fun notePush(channelId: String) {
        pushes.merge(channelId.lowercase(), 1, Int::plus)
    }

    /** The user came into a workspace, whose channels the answer does not name (UL-889): any may be readable again. */
    fun noteEverywhere() {
        everywhere.incrementAndGet()
    }

    /** The channel was removed from the device in this sign-in, and neither a list nor a read has had it since (UL-889). */
    fun isRemoved(channelId: String): Boolean = channelId.lowercase() in removed.value

    /** Of the removed ones, those that a list read since then lacks. */
    private val lost = MutableStateFlow<Set<String>>(emptySet())

    /** Whether the loss is certain: the channel was removed, and a list read since then lacks it. */
    fun observeLost(channelId: String): Flow<Boolean> = combine(removed, lost) { removed, lost -> channelId.lowercase().let { it in removed && it in lost } }.distinctUntilChanged()

    /** A list without these was stored, asked for after their removal. */
    fun noteMissing(channelIds: Collection<String>) = lost.update { all -> all + channelIds.map { it.lowercase() } }

    fun noteRemoved(channelId: String) {
        val number = removals.incrementAndGet()
        lost.update { it - channelId.lowercase() }
        removed.update { it + (channelId.lowercase() to number) }
        noteLoss(channelId)
    }

    /**
     * A 403 or 404 to a request for the channel, listed or not (UL-596), see [isChannelRefusal]. It may be about
     * something else in the channel, so nothing is deleted for it: what is known of the channel's people is asked for again.
     */
    fun noteRefused(channelId: String) = noteLoss(channelId)

    private fun noteLoss(channelId: String) = losses.update { it + (channelId.lowercase() to (it[channelId.lowercase()] ?: 0) + 1) }

    /** Grows with each removal and refusal of the channel, the count of now first. */
    fun observeLosses(channelId: String): Flow<Int> = losses.map { it[channelId.lowercase()] ?: 0 }.distinctUntilChanged()

    /** For [noteRead], when the read is sent. */
    fun lastRemoval(): Int = removals.get()

    /** The server let the user read the channel. A removal after [askedAt] is newer than that answer. */
    fun noteRead(channelId: String, askedAt: Int = lastRemoval()) {
        val id = channelId.lowercase()
        removed.update { all -> if ((all[id] ?: return) > askedAt) all else all - id }
    }

    fun forgetRemovals() {
        removed.value = emptyMap()
        lost.value = emptySet()
    }
}

/**
 * Every request of the session goes through here, so no read of a channel can be forgotten. Any answer of the
 * channel makes a running question ask again, but only a read (every GET below a channel needs access to it now)
 * takes a [PendingRemovals.Note] or a removal ([ChannelAccess.isRemoved]) away: an accepted write says that it was accepted, a leave even the opposite.
 */
class NoteChannelAccess(private val access: ChannelAccess, private val removals: PendingRemovals) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val asked = removals.notes
        val askedAt = access.lastRemoval()
        val response = chain.proceed(chain.request())
        val channelId = CHANNEL.find(chain.request().url.encodedPath)?.groupValues?.get(1) ?: return response
        if (response.isSuccessful) {
            access.note(channelId)
            if (chain.request().method == "GET") {
                access.noteRead(channelId, askedAt)
                removals.returned(asked, listOf(channelId))
            }
        } else if ((response.code == 403 || response.code == 404) && isChannelRefusal(response.code, response.errorCode())) {
            access.noteRefused(channelId)
        }
        return response
    }

    /** Whoever asked still reads the whole body. */
    private fun Response.errorCode(): String? = try {
        GitHubSignIn.errorCode(peekBody(ERROR_BYTES).string())
    } catch (_: IOException) {
        null
    }

    private companion object {
        const val ERROR_BYTES = 1024 * 1024L
        val CHANNEL = Regex("/channels/([0-9a-fA-F-]{36})(?:/|$)")
    }
}
