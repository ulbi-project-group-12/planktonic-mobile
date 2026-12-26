package app.mobile.data.local

import app.mobile.api.infrastructure.Serializer
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** One chip under a message (`MessageReactionSchema` in packages/contracts/src/reaction.ts). */
@Serializable
data class Reaction(
    /** As the server sent it: with and without a variation selector are two reactions. */
    val emoji: String,
    val count: Int,
    /** The reader is one of them. */
    val mine: Boolean,
)

private val reactionListSerializer = ListSerializer(Reaction.serializer())
private val chipsJson = Json { ignoreUnknownKeys = true }

/** An empty list says that there are none, which is not the same as null: nobody has told. */
fun encodeReactions(reactions: List<Reaction>): String = chipsJson.encodeToString(reactionListSerializer, reactions)

/** The chips serialized on the row; an unknown or malformed value shows none. */
fun MessageEntity.reactions(): List<Reaction> {
    val encoded = reactionsJson ?: return emptyList()
    return try {
        chipsJson.decodeFromString(reactionListSerializer, encoded)
    } catch (_: IllegalArgumentException) {
        emptyList()
    }
}

/** A part of a message in the api's own JSON, for the columns that keep it as it came. */
internal fun <T> encodeWire(serializer: KSerializer<T>, value: T?): String? =
    value?.let { Serializer.kotlinxSerializationJson.encodeToString(serializer, it) }

/**
 * This copy with what only a read of the history has (UL-602) from [known]. Events and the answers to a send, an
 * edit or a deletion come without it, which does not mean that it is gone. A deleted message keeps its thread.
 */
fun MessageEntity.withExtrasOf(known: MessageEntity): MessageEntity = copy(
    reactionsJson = known.reactionsJson.takeUnless { deleted },
    threadJson = known.threadJson,
    threadReplyCount = known.threadReplyCount,
    tasksJson = known.tasksJson,
)
