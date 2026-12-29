package app.mobile.data.local

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.MessagesList200ResponseMessagesInnerForwarded
import app.mobile.api.models.MessagesList200ResponseMessagesInnerTasksInner
import app.mobile.api.models.MessagesList200ResponseMessagesInnerThread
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

/** The message that a forwarded one quotes, as it was then (UL-608): the first one, also when a copy was forwarded. */
data class ForwardedOriginal(val messageId: String, val channelId: String, val body: String, val createdAt: Long)

/** Null for a message that is none, or deleted; an unknown or malformed value shows none. */
fun MessageEntity.forwarded(): ForwardedOriginal? {
    val encoded = forwardedJson?.takeUnless { deleted } ?: return null
    return try {
        val wire = Serializer.kotlinxSerializationJson.decodeFromString(MessagesList200ResponseMessagesInnerForwarded.serializer(), encoded)
        ForwardedOriginal(wire.messageId.toString(), wire.channelId.toString(), wire.body, wire.createdAt.toInstant().toEpochMilli())
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** The text that stands for the message in a list (`previewBody` of iOS): one forwarded without a comment has only the original's. */
fun MessageEntity.previewBody(): String {
    val encoded = forwardedJson?.takeIf { body.isBlank() } ?: return body
    return try {
        Serializer.kotlinxSerializationJson.decodeFromString(MessagesList200ResponseMessagesInnerForwarded.serializer(), encoded).body
    } catch (_: IllegalArgumentException) {
        body
    }
}

/** What the row of a message with replies says about its thread (`ThreadSummarySchema` in packages/contracts/src/message.ts). */
data class ThreadSummary(
    /** Deleted replies count too, so it only grows. */
    val replyCount: Int,
    /** Epoch milliseconds. */
    val lastReplyAt: Long,
    /** Who answered last, the newest first. */
    val repliers: List<String>,
)

/** Null without replies; an unknown or malformed value shows none. */
fun MessageEntity.thread(): ThreadSummary? {
    val encoded = threadJson?.takeIf { threadReplyCount > 0 } ?: return null
    return try {
        val wire = Serializer.kotlinxSerializationJson.decodeFromString(MessagesList200ResponseMessagesInnerThread.serializer(), encoded)
        ThreadSummary(threadReplyCount, wire.lastReplyAt.toInstant().toEpochMilli(), wire.recentReplierIds.map { it.toString() })
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** A task made from a message, as the message shows it (`MessageTaskSchema` in packages/contracts/src/message.ts); [status] is its column's category. */
data class MessageTask(val key: String, val projectKey: String, val title: String, val status: String)

private val wireTasks = ListSerializer(MessagesList200ResponseMessagesInnerTasksInner.serializer())

/** As the api sends them; null for none. */
fun encodeTasks(tasks: List<MessageTask>): String? =
    encodeWire(wireTasks, tasks.takeIf { it.isNotEmpty() }?.map { MessagesList200ResponseMessagesInnerTasksInner(it.key, it.projectKey, it.status, it.title) })

/** The tasks on the row; an unknown or malformed value shows none. */
fun MessageEntity.tasks(): List<MessageTask> {
    val encoded = tasksJson ?: return emptyList()
    return try {
        Serializer.kotlinxSerializationJson.decodeFromString(wireTasks, encoded).map { MessageTask(it.key.uppercase(), it.projectKey.uppercase(), it.title, it.status) }
    } catch (_: IllegalArgumentException) {
        emptyList()
    }
}

/** This copy with the thread of [other] if that has more replies: the count never goes back, whatever the versions. */
fun MessageEntity.withNewestThread(other: MessageEntity): MessageEntity =
    if (other.threadReplyCount > threadReplyCount) copy(threadJson = other.threadJson, threadReplyCount = other.threadReplyCount) else this

/**
 * This copy with what only a read of the history has (UL-602) from [known]. Events and the answers to a send, an
 * edit or a deletion come without it, which does not mean that it is gone. A deleted message keeps its thread. Of two threads the one with more replies stays.
 * What a message forwards (UL-608) never changes, so an event without it, or whose own could not be read, takes nothing away.
 */
fun MessageEntity.withExtrasOf(known: MessageEntity): MessageEntity = copy(
    reactionsJson = known.reactionsJson.takeUnless { deleted },
    tasksJson = known.tasksJson,
    forwardedJson = (forwardedJson ?: known.forwardedJson).takeUnless { deleted },
).withNewestThread(known)
