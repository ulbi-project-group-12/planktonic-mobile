package app.mobile.chats

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.models.ChannelCreateGroupConversationRequest
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.SINGLE_SHOT_TIMEOUT_MS
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignedIn
import app.mobile.auth.SignIns
import app.mobile.di.SingleShot
import app.mobile.realtime.RealtimeSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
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
    private val signIns: SignIns,
) {
    /**
     * One POST, never repeated: the route makes a new group every time and takes no idempotency key.
     * Returns as soon as it ends; the caller reads the list.
     *
     * The deadline is around the whole call: the client's own starts only when the dispatcher lets the
     * call out. Running out of it says nothing about the server, unlike a failure to connect.
     */
    suspend fun create(slug: String, userIds: List<String>): OpenResult = signIns.boundOr(OpenResult.SignInEnded) {
        withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) { post(slug, userIds) } ?: OpenResult.MayHaveBeenCreated
    }

    private suspend fun SignedIn.post(slug: String, userIds: List<String>): OpenResult =
        try {
            val request = ChannelCreateGroupConversationRequest(userIds.map(UUID::fromString))
            OpenResult.Opened(channelsApi { channelCreateGroupConversation(slug, request) }.channelId.toString())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: HttpException) {
            // A 408 is a proxy giving up, maybe after the api had the request.
            if (error.code() in 400..499 && error.code() != 408) OpenResult.GroupRefused else OpenResult.MayHaveBeenCreated
        } catch (_: UnknownHostException) {
            // Never reached the server, like the refused connection below.
            OpenResult.Offline
        } catch (_: ConnectException) {
            OpenResult.Offline
        } catch (_: Exception) {
            OpenResult.MayHaveBeenCreated
        }
}

/** Somebody else in a group conversation; inactive ones have left the workspace. */
data class Participant(val userId: String, val name: String, val active: Boolean)

enum class LeaveResult {
    LEFT,
    FAILED,

    /** The sign-in that asked is over: nothing changes here. */
    ABANDONED,
}

/** Who is in a group conversation, and leaving it (UL-625). */
class GroupMembership @Inject constructor(
    private val channelsApi: SessionApi<ChannelsApi>,
    @param:SingleShot private val leaveApi: SessionApi<ChannelsApi>,
    private val sync: RealtimeSync,
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val departed: DepartedChats,
    private val signIns: SignIns,
) {
    /** Throws when they cannot be read. */
    suspend fun participants(slug: String, channelId: String): List<Participant> = signIns.bound {
        channelsApi { channelGetById(slug, UUID.fromString(channelId)) }.groupParticipants.orEmpty()
            .map { Participant(it.userId.toString(), it.name, it.active) }
    }

    /**
     * One POST. The route is not idempotent: a `channel.not_found` means the user is out already, and
     * without a clear answer (another 404 may be a proxy's) the server is asked for the group itself.
     * Leaving deletes the draft and the unsent messages, so a list that lacks the group is not enough.
     * [slug] must be the group's own workspace. The group goes from the device whichever workspace is
     * shown by then: channel ids are global.
     */
    suspend fun leave(slug: String, channelId: String): LeaveResult = signIns.boundOr(LeaveResult.ABANDONED) {
        val removals = messages.removals(channelId)
        val inGroup = try {
            leaveApi { channelLeave(slug, UUID.fromString(channelId)) }
            false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: HttpException) {
            when {
                // Removed meanwhile, the user can be back since: the answer may be about the time between.
                error.isChannelNotFound() && messages.removals(channelId) == removals -> false
                // A 408 is a proxy giving up on the answer, not a refusal.
                error.code() in 400..499 && error.code() != 404 && error.code() != 408 -> null
                else -> isInGroup(slug, channelId)
            }
        } catch (_: Exception) {
            isInGroup(slug, channelId)
        }
        if (inGroup != false) {
            // `channel:removed` can come before an answer that is lost. It has emptied the device itself.
            val removed = messages.removals(channelId) != removals && conversations.observeListed(channelId).first() == null
            if (inGroup == true || !removed) return@boundOr LeaveResult.FAILED
            departed.add(channelId)
            return@boundOr LeaveResult.LEFT
        }
        // Closed first: nothing more is written into it.
        departed.add(channelId)
        removeFromDevice(channelId)
        LeaveResult.LEFT
    }

    /**
     * What the server says of the group itself; null without a clear answer, also when a removal came
     * meanwhile: the answer may be older than it, or than the user's return.
     */
    private suspend fun SignedIn.isInGroup(slug: String, channelId: String): Boolean? {
        val removals = messages.removals(channelId)
        val inGroup = try {
            channelsApi { channelGetById(slug, UUID.fromString(channelId)) }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: HttpException) {
            if (error.isChannelNotFound()) false else null
        } catch (_: Exception) {
            null
        }
        return inGroup.takeIf { messages.removals(channelId) == removals }
    }

    private fun HttpException.isChannelNotFound(): Boolean =
        code() == 404 && GitHubSignIn.errorCode(response()?.errorBody()?.string()) == "channel.not_found"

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
