package app.mobile.realtime

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the app does with the realtime connection (UL-518): events of packages/contracts/src/realtime.ts
 * go into Room, where the screens see them; each connect first catches up through REST.
 */
@Singleton
class RealtimeSync @Inject constructor(
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val workspaces: WorkspaceRepository,
) : RealtimeHandler {
    override suspend fun onConnected() {
        // Channel lists may have changed while away (joined, left, renamed): read the current one.
        currentSlug()?.let { slug ->
            try {
                conversations.refresh(slug)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
        messages.catchUpAll()
    }

    override suspend fun onEvent(name: String, payload: JsonElement?) {
        val data = payload as? JsonObject ?: return
        when (name) {
            MESSAGE_NEW, MESSAGE_UPDATED, MESSAGE_DELETED -> data["message"]?.let { messages.applyLive(decodeMessage(it)) }
            CHANNEL_REMOVED -> {
                val ids = (data["channelIds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: return
                messages.removeChannels(ids)
                conversations.removeChannels(ids)
            }
            DIRECT_MESSAGES_CHANGED, CHANNEL_CHANGED, CHANNEL_UPDATED -> {
                val slug = (data["workspaceSlug"] as? JsonPrimitive)?.contentOrNull ?: return
                // Only the shown workspace's list is kept fresh; another one is read when opened.
                if (slug == currentSlug()) conversations.refresh(slug)
            }
        }
    }

    private suspend fun currentSlug(): String? = workspaces.current.first()?.slug

    companion object {
        const val MESSAGE_NEW = "message:new"
        const val MESSAGE_UPDATED = "message:updated"
        const val MESSAGE_DELETED = "message:deleted"
        const val CHANNEL_REMOVED = "channel:removed"
        const val DIRECT_MESSAGES_CHANGED = "direct-messages:changed"
        const val CHANNEL_CHANGED = "channel:changed"
        const val CHANNEL_UPDATED = "channel:updated"

        /** `MessageResponse`, read with the generated client's JSON setup (UUID, dates). */
        fun decodeMessage(element: JsonElement): MessagesList200ResponseMessagesInner =
            Serializer.kotlinxSerializationJson.decodeFromJsonElement(MessagesList200ResponseMessagesInner.serializer(), element)
    }
}
