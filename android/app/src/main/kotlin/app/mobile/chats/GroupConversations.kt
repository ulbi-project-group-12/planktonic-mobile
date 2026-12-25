package app.mobile.chats

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.models.ChannelCreateGroupConversationRequest
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.SINGLE_SHOT_TIMEOUT_MS
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignedIn
import app.mobile.auth.SignIns
import app.mobile.di.LeaveQuestion
import app.mobile.di.SingleShot
import app.mobile.realtime.RealtimeSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withTimeoutOrNull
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
    private val signIns: SignIns,
    @param:LeaveQuestion private val questionApi: SessionApi<ChannelsApi> = channelsApi,
) {
    /** Throws when they cannot be read. */
    suspend fun participants(slug: String, channelId: String): List<Participant> = signIns.bound {
        channelsApi { channelGetById(slug, UUID.fromString(channelId)) }.groupParticipants.orEmpty()
            .map { Participant(it.userId.toString(), it.name, it.active) }
    }

    /**
     * One POST, never repeated here. Leaving deletes the draft and the unsent messages, so it needs the
     * server's word about this group; a list that lacks it is not enough. That word counts only for the
     * [RealtimeSync.Membership] it was asked about: the user can be back since, and have written.
     *
     * | The POST says | Membership changed since | Is the user in the group? |
     * |---|---|---|
     * | 204, `channel.not_found` | no | no |
     * | another refusal | no | yes |
     * | any of these | yes | ask for the group |
     * | nothing clear (another 404, 408, 5xx, network) | either | ask for the group |
     *
     * | In the group? | Then |
     * |---|---|
     * | yes | FAILED, everything stays |
     * | no, and the membership is still the same | the group goes, LEFT |
     * | unclear, but the POST said 204 and only removals came since, or since a later "no" that nothing overtook: its own event | the group goes, LEFT |
     * | otherwise, also when the device could not delete | FAILED, for another try |
     *
     * An answer that a change overtook decides nothing. The last comparison, the deletion and LEFT are one
     * step, see [RealtimeSync.removeMembership]. LEFT closes the chat, and the draft goes with it. [slug]
     * must be the group's own workspace. The group goes from the device whichever workspace is shown by
     * then: channel ids are global.
     */
    suspend fun leave(slug: String, channelId: String): LeaveResult = signIns.boundOr(LeaveResult.ABANDONED) {
        val before = sync.membership(channelId)
        var asked = before
        var accepted = false
        var inGroup = isInGroupAfter {
            leaveApi { channelLeave(slug, UUID.fromString(channelId)) }
            accepted = true
        }
        // After a 204: the membership that is over, as long as nothing shows a return. A change is looked at below.
        var ended = before.takeIf { accepted }
        // Once for an answer that is not clear, and once more for one that a change overtook.
        var checks = 0
        while (checks < 2 && (sync.membership(channelId) != asked || (checks == 0 && inGroup == null))) {
            checks++
            asked = sync.membership(channelId)
            inGroup = isInGroup(slug, channelId)
            val now = sync.membership(channelId)
            ended = if (accepted && inGroup == false && now == asked) asked else ended?.takeIf { now.hasNoSignOfReturnSince(it) }
        }
        val endedAs = ended
        // Judged only under the locks: the leave's own event may come while the deletion waits for them.
        val left = onDevice {
            sync.removeMembership(channelId) { now ->
                inGroup == false && now == asked || inGroup != true && endedAs != null && now.isOnlyRemovedSince(endedAs)
            }
        }
        if (left) LeaveResult.LEFT else LeaveResult.FAILED
    }

    /** The `channel:removed` of the group as they are counted, the count of now first. */
    fun observeRemovals(channelId: String): Flow<Int> = messages.observeRemovals(channelId)

    /** Grows with each `channel:removed` of the group. */
    fun removals(channelId: String): Int = messages.removals(channelId)

    /** A `channel:removed` came after the count was [since], and it has emptied the device: its deletion can fail. */
    suspend fun isRemoved(channelId: String, since: Int): Boolean =
        messages.removals(channelId) != since && onDevice { sync.isEmptied(channelId) }

    /** False when Room fails. */
    private suspend fun onDevice(work: suspend () -> Boolean): Boolean = try {
        work()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ended: SignInChangedException) {
        throw ended
    } catch (_: Exception) {
        false
    }

    /** What the answer to the [leave] request says; null when it is not clear. */
    private suspend fun isInGroupAfter(leave: suspend () -> Unit): Boolean? = try {
        leave()
        false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ended: SignInChangedException) {
        throw ended
    } catch (error: HttpException) {
        when {
            error.isChannelNotFound() -> false
            // A 408 is a proxy giving up on the answer, not a refusal.
            error.code() in 400..499 && error.code() != 404 && error.code() != 408 -> true
            else -> null
        }
    } catch (_: Exception) {
        null
    }

    /** What the server says of the group itself; null without a clear answer. */
    private suspend fun SignedIn.isInGroup(slug: String, channelId: String): Boolean? = try {
        questionApi { channelGetById(slug, UUID.fromString(channelId)) }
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

    private fun HttpException.isChannelNotFound(): Boolean =
        code() == 404 && GitHubSignIn.errorCode(response()?.errorBody()?.string()) == "channel.not_found"
}
