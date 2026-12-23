package app.mobile.chats

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.models.ChannelCreateGroupConversationRequest
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignedIn
import app.mobile.auth.SignIns
import app.mobile.di.SingleShot
import app.mobile.realtime.RealtimeSync
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import retrofit2.HttpException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.UUID
import javax.inject.Inject

/** A new group conversation (UL-625). */
class NewGroups @Inject constructor(
    @param:SingleShot private val channelsApi: SessionApi<ChannelsApi>,
    private val conversations: ConversationRepository,
    private val signIns: SignIns,
) {
    /**
     * One POST, never repeated: the route makes a new group every time and takes no idempotency key.
     * Without a clear answer the list is read once, for the user to look before trying again.
     */
    suspend fun create(slug: String, userIds: List<String>): OpenResult = signIns.boundOr(OpenResult.SignInEnded) {
        val result = try {
            val request = ChannelCreateGroupConversationRequest(userIds.map(UUID::fromString))
            OpenResult.Opened(channelsApi { channelCreateGroupConversation(slug, request) }.channelId.toString())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: HttpException) {
            if (error.code() in 400..499) OpenResult.GroupRefused else OpenResult.MayHaveBeenCreated
        } catch (_: UnknownHostException) {
            // Never reached the server, like the refused connection below.
            OpenResult.Offline
        } catch (_: ConnectException) {
            OpenResult.Offline
        } catch (_: Exception) {
            OpenResult.MayHaveBeenCreated
        }
        if (result is OpenResult.Opened || result == OpenResult.MayHaveBeenCreated) {
            try {
                conversations.refresh(slug)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The list catches up on the next refresh.
            }
        }
        result
    }
}

/** Somebody else in a group conversation; inactive ones have left the workspace. */
data class Participant(val userId: String, val name: String, val active: Boolean)

enum class LeaveResult {
    LEFT,
    FAILED,

    /** The sign-in or the workspace that asked is gone: nothing changes here. */
    ABANDONED,
}

/** Who is in a group conversation, and leaving it (UL-625). */
class GroupMembership @Inject constructor(
    private val channelsApi: SessionApi<ChannelsApi>,
    private val workspaces: WorkspaceRepository,
    private val sync: RealtimeSync,
    private val signIns: SignIns,
) {
    /** Throws when they cannot be read. */
    suspend fun participants(slug: String, channelId: String): List<Participant> = signIns.bound {
        channelsApi { channelGetById(slug, UUID.fromString(channelId)) }.groupParticipants.orEmpty()
            .map { Participant(it.userId.toString(), it.name, it.active) }
    }

    /**
     * One POST. The route is not idempotent: a 404 means the user is out already, and without a clear
     * answer the server's list says whether it worked.
     */
    suspend fun leave(slug: String, channelId: String): LeaveResult = signIns.boundOr(LeaveResult.ABANDONED) {
        val left = try {
            channelsApi { channelLeave(slug, UUID.fromString(channelId)) }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: HttpException) {
            error.code() == 404 || (error.code() >= 500 && goneFromList(slug, channelId))
        } catch (_: Exception) {
            goneFromList(slug, channelId)
        }
        if (workspaces.current.first()?.slug != slug) return@boundOr LeaveResult.ABANDONED
        if (!left) return@boundOr LeaveResult.FAILED
        removeFromDevice(channelId)
        LeaveResult.LEFT
    }

    private suspend fun SignedIn.goneFromList(slug: String, channelId: String): Boolean = try {
        channelsApi { channelListGroupConversations(slug) }.none { it.channelId.toString() == channelId }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ended: SignInChangedException) {
        throw ended
    } catch (_: Exception) {
        false
    }

    /**
     * Exactly what the server's `channel:removed` does: the uploads, the messages with the unsent
     * ones, the list row and the waiting counts go. The event that follows finds nothing to do.
     */
    private suspend fun removeFromDevice(channelId: String) {
        try {
            val data = JsonObject(mapOf("channelIds" to JsonArray(listOf(JsonPrimitive(channelId)))))
            sync.onEvent(RealtimeSync.CHANNEL_REMOVED, data)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (_: Exception) {
            // The user is out on the server; the event or the next list read removes the rest.
        }
    }
}
