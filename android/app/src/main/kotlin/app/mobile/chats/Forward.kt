package app.mobile.chats

import app.mobile.api.apis.MessagesApi
import app.mobile.api.models.MessagesForwardRequest
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.SignInChangedException
import app.mobile.data.local.ForwardedOriginal
import app.mobile.data.local.MessageEntity
import app.mobile.di.SingleShot
import app.mobile.files.UploadApiException
import app.mobile.tasks.neverLeft
import app.mobile.tasks.trimmedByApi
import java.security.MessageDigest
import java.text.Normalizer
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import retrofit2.HttpException

/**
 * What a press of "Forward" was made for, as the server sees it (UL-608): two presses that it would store as one copy are
 * equal. It trims the note, and one in another Unicode normal form reads the same. [note] is its digest, which is short
 * enough for the saved state.
 */
@Serializable
data class ForwardPair(val target: String, val note: String) {
    companion object {
        fun of(target: String, note: String): ForwardPair {
            val same = Normalizer.normalize(note.trimmedByApi(), Normalizer.Form.NFC)
            val digest = MessageDigest.getInstance("SHA-256").digest(same.toByteArray())
            return ForwardPair(target.lowercase(), digest.joinToString("") { "%02x".format(it) })
        }
    }
}

/** A pair whose copy may exist, with the key that makes no second one. */
@Serializable
data class ForwardDoubt(val pair: ForwardPair, val key: String)

/**
 * One key for each target and note, for as long as the sheet lives: a pair whose answer was lost must go out again with the
 * key it had, also after other presses, or the server makes a second copy.
 */
class ForwardKeys(former: List<ForwardDoubt> = emptyList()) {
    private val keys = former.associateTo(LinkedHashMap()) { it.pair to it.key }
    private val doubtful = former.mapTo(LinkedHashSet()) { it.pair }

    fun keyFor(pair: ForwardPair, newKey: () -> UUID): UUID = UUID.fromString(keys.getOrPut(pair) { newKey().toString() })

    fun isDoubtful(pair: ForwardPair): Boolean = pair in doubtful

    /** Another pair than [pair] got no clear answer. */
    fun hasOther(pair: ForwardPair?): Boolean = doubtful.any { it != pair }

    /** No key more fits in the saved state, and one that is lost could make a second copy: only a pair in doubt goes out, with the key it has. */
    fun hasNoRoomFor(pair: ForwardPair): Boolean = pair !in doubtful && doubtful.size >= MAX_DOUBTS

    /** No clear answer: the copy may exist. */
    fun doubt(pair: ForwardPair) {
        doubtful += pair
    }

    /** The server has said that there is no copy. */
    fun settle(pair: ForwardPair) {
        doubtful -= pair
    }

    /** The key belongs to something else. */
    fun renew(pair: ForwardPair) {
        keys -= pair
    }

    /** For the next process, with [sending], whose answer it will not hear. */
    fun saved(sending: ForwardPair?): List<ForwardDoubt> =
        (doubtful + setOfNotNull(sending)).mapNotNull { pair -> keys[pair]?.let { ForwardDoubt(pair, it) } }

    companion object {
        /** All of them are saved, in at most 7,200 characters a sheet (two bytes each). */
        const val MAX_DOUBTS = 40
    }
}

/** The copy that the server made. */
data class ForwardedCopy(val channelId: String, val messageId: String, val seq: Long?)

sealed interface ForwardAnswer {
    data class Done(val copy: ForwardedCopy) : ForwardAnswer

    data class Refused(val status: Int, val code: String?, val waitMs: Long?) : ForwardAnswer {
        /** Given after the look for a stored copy, so there is none. Any other refusal says nothing of an earlier try. */
        val endsDoubt: Boolean get() = code in AFTER_THE_LOOK

        /** The source and the message were read before it. */
        val provesSource: Boolean get() = code == SEND_FORBIDDEN || code == FORWARD_FORBIDDEN
    }

    /** The request never left. */
    data object Offline : ForwardAnswer

    /** No clear answer: the message may have been forwarded. */
    data object Lost : ForwardAnswer

    data object SignInEnded : ForwardAnswer

    companion object {
        const val NOT_FOUND = "message.not_found"
        const val SEND_FORBIDDEN = "message.send_forbidden"
        const val FORWARD_FORBIDDEN = "message.forward_forbidden"
        const val KEY_REUSED = "message.client_msg_id_reused"

        /** Of the source or of the target: it does not say which. */
        const val NO_CHANNEL = "channel.not_found"
        private val AFTER_THE_LOOK = setOf(NOT_FOUND, SEND_FORBIDDEN, FORWARD_FORBIDDEN, KEY_REUSED)
    }
}

sealed interface FoundMessage {
    data class Here(val row: MessageEntity) : FoundMessage

    /** The channel can be read, and the message is not there. */
    data object Gone : FoundMessage

    /** The page that was to have it lacks it, which proves nothing. */
    data object Missing : FoundMessage

    /** The channel cannot be read. */
    data object Refused : FoundMessage

    data object Unclear : FoundMessage

    data object SignInEnded : FoundMessage
}

/** Forwarding a message, and reading one by its id (UL-608). Nothing of the copy is stored here: its event or the next read brings it. */
class Forwards @Inject constructor(
    /** Its key makes a repeat harmless, but only a client that repeats nothing by itself can tell that a request never left. */
    @param:SingleShot private val messagesApi: SessionApi<MessagesApi>,
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val signIns: SignIns,
) {
    /** One POST. [note] goes as typed: the server trims it. */
    suspend fun send(signIn: Int, channelId: String, messageId: String, target: String, key: UUID, note: String): ForwardAnswer =
        signIns.boundOr(ForwardAnswer.SignInEnded, signIn) {
            try {
                val request = MessagesForwardRequest(clientMsgId = key, targetChannelId = UUID.fromString(target), note = note)
                val copy = messagesApi { messagesForward(UUID.fromString(channelId), UUID.fromString(messageId), request) }
                ForwardAnswer.Done(ForwardedCopy(copy.channelId.toString(), copy.id.toString(), copy.seq.toLongOrNull()))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ended: SignInChangedException) {
                throw ended
            } catch (error: HttpException) {
                val refusal = UploadApiException.of(error)
                if (refusal.status == 404 && refusal.code == ForwardAnswer.NOT_FOUND) messages.noteMissing(messageId, signIn)
                if (refusal.isUnclear || refusal.status !in 400..499) ForwardAnswer.Lost else ForwardAnswer.Refused(refusal.status, refusal.code, refusal.retryAfterMs)
            } catch (error: Exception) {
                if (error.neverLeft()) ForwardAnswer.Offline else ForwardAnswer.Lost
            }
        }

    /** The target was refused as no such channel, while the source could be read: it closes, whatever has become of the sheet. */
    suspend fun noteTargetGone(signIn: Int, target: String) = messages.noteRefused(target, ChannelAsk.Press, signIn)

    /** The server's word on a message of a channel that is listed here: a refusal closes the channel, as that of any read does. */
    suspend fun read(signIn: Int, channelId: String, messageId: String): FoundMessage = found(signIn, messageId) { messages.readById(channelId, messageId) }

    /** Where the original is, and whether the reader may see it. The refusal of a channel of which nothing is here is no news. */
    suspend fun find(signIn: Int, original: ForwardedOriginal): FoundMessage = found(signIn, original.messageId) {
        val isListed = conversations.listedChannels().any { it.equals(original.channelId, ignoreCase = true) }
        messages.readById(original.channelId, original.messageId, isListed)
    }

    private suspend fun found(signIn: Int, messageId: String, read: suspend () -> MessageEntity?): FoundMessage = signIns.boundOr(FoundMessage.SignInEnded, signIn) {
        try {
            read()?.let(FoundMessage::Here) ?: FoundMessage.Missing
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: HttpException) {
            when {
                error.code() == 404 && error.peekCode() == ForwardAnswer.NOT_FOUND -> FoundMessage.Gone.also { messages.noteMissing(messageId, signIn) }
                error.isChannelRefusal() -> FoundMessage.Refused
                else -> FoundMessage.Unclear
            }
        } catch (_: Exception) {
            FoundMessage.Unclear
        }
    }
}
