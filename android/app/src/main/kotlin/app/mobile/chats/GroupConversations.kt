package app.mobile.chats

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.models.ChannelGetById200Response
import app.mobile.api.models.ChannelCreateGroupConversationRequest
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.SINGLE_SHOT_TIMEOUT_MS
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignedIn
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.data.CreateAttempt
import app.mobile.data.CreateAttempts
import app.mobile.data.CreateFailure
import app.mobile.data.local.MessageStatus
import app.mobile.di.SingleShot
import app.mobile.files.AttachmentUploads
import app.mobile.files.UploadItem
import app.mobile.json.Nullable
import app.mobile.realtime.RealtimeSync
import app.mobile.realtime.RealtimeSync.RemovalCause
import app.mobile.realtime.RealtimeSync.RemovalResult
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.hearingWorkspace
import app.mobile.tasks.isBareRefusal
import app.mobile.tasks.namesNoWorkspace
import app.mobile.tasks.neverLeft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/**
 * The groups being created, one [CreateAttempt] for each sign-in and workspace (UL-1061); the content is the ids of the people
 * ticked. Kept here and not in a view model: a closed app window or another workspace does not end the doubt.
 */
@Singleton
class GroupAttempts(now: () -> Long) : CreateAttempts<Pair<Int, String>, Set<String>>(now), SignOutHook {
    @Inject
    constructor() : this(::monotonicMs)

    fun of(signIn: Int, slug: String): CreateAttempt<Set<String>> = of(signIn to slug)

    override suspend fun onSignOut() = clear()
}

sealed interface CreateGroupResult {
    data class Created(val channelId: String) : CreateGroupResult

    data class Failed(val failure: CreateFailure, val neverLeft: Boolean = false) : CreateGroupResult

    data object SignInEnded : CreateGroupResult
}

/** What the server says of a group that exists, or did. */
sealed interface FoundGroup {
    /** [name]: its people, as in the lists. */
    data class Readable(val name: String) : FoundGroup

    /** The user is not in it. */
    data object Gone : FoundGroup

    /** Nothing clear; [reason] is for the user. */
    data class Unknown(val reason: OpenResult) : FoundGroup
}

/** A new group conversation (UL-625). */
class NewGroups @Inject constructor(
    @param:SingleShot private val channelsApi: SessionApi<ChannelsApi>,
    private val signIns: SignIns,
    private val readApi: SessionApi<ChannelsApi> = channelsApi,
    private val closed: ClosedChannels = ClosedChannels(),
    private val tasks: TaskRepository? = null,
) {
    /**
     * One POST, never repeated here: the user decides about another one, and [key] makes it the same request (UL-1061).
     * Returns as soon as it ends; the caller reads the list.
     *
     * The deadline is around the whole call: the client's own starts only when the dispatcher lets the
     * call out. Running out of it says nothing about the server, unlike a failure to connect.
     */
    suspend fun create(slug: String, userIds: List<String>, key: UUID): CreateGroupResult = signIns.boundOr(CreateGroupResult.SignInEnded) {
        withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) { post(slug, userIds, key) } ?: CreateGroupResult.Failed(CreateFailure.Lost)
    }

    private suspend fun SignedIn.post(slug: String, userIds: List<String>, key: UUID): CreateGroupResult =
        try {
            val request = ChannelCreateGroupConversationRequest(userIds.map(UUID::fromString), Nullable(key))
            // Somebody picked may be the one who is not there.
            val made = hearingWorkspace(tasks, slug, HttpException::namesNoWorkspace) { channelsApi { channelCreateGroupConversation(slug, request) } }
            CreateGroupResult.Created(made.channelId.toString())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: Exception) {
            val failure = CreateFailure.of(error, keyUsed = "channel.client_request_id_reused", naming = "channelId")
            CreateGroupResult.Failed(if (failure is CreateFailure.KeyUsed) failure.copy(id = failure.id?.lowercase()) else failure, error.neverLeft())
        }

    /** Asks for the group itself: a list can lack one that exists. */
    suspend fun find(slug: String, channelId: String): FoundGroup = signIns.bound {
        withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) {
            try {
                val group = hearingWorkspace(tasks, slug, HttpException::namesNoWorkspace) { readApi { channelGetById(slug, UUID.fromString(channelId)) } }
                FoundGroup.Readable(group.groupParticipants.orEmpty().joinToString(", ") { it.name })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ended: SignInChangedException) {
                throw ended
            } catch (error: HttpException) {
                if (error.isChannelRefusal()) {
                    closed.refuse(channelId, ChannelAsk.Press, signIn, onlyIfHere = true)
                    FoundGroup.Gone
                } else {
                    FoundGroup.Unknown(OpenResult.Unavailable)
                }
            } catch (_: IOException) {
                FoundGroup.Unknown(OpenResult.Offline)
            } catch (_: Exception) {
                FoundGroup.Unknown(OpenResult.Unavailable)
            }
        } ?: FoundGroup.Unknown(OpenResult.Unavailable)
    }
}

/** Somebody else in a group conversation; inactive ones have left the workspace. */
data class Participant(val userId: String, val name: String, val active: Boolean)

/** What the user has not sent in a group and a leave deletes (UL-939): messages and chosen files. */
data class Unsent(
    val messages: Int,
    val files: Boolean,
    /** A draft, here or in a thread and also of an earlier process (UL-612), or an open edit in a thread (UL-989). */
    val texts: Boolean = false,
    /** Each of them by a name of its own: a question about some says nothing of one that came later. */
    val names: Set<String> = emptySet(),
)

enum class LeaveResult {
    LEFT,

    /** Not by this leave, as far as is known: the group went as a lost channel does. Its chat stays, with what came later. */
    OUT,
    FAILED,

    /** The sign-in that asked is over: nothing changes here. */
    ABANDONED,
}

/** Who is in a group conversation, and leaving it (UL-625) or a private channel (UL-621): the same route and the same rules. */
class GroupMembership(
    private val channelsApi: SessionApi<ChannelsApi>,
    private val leaveApi: SessionApi<ChannelsApi>,
    private val sync: RealtimeSync,
    private val messages: MessageRepository,
    private val signIns: SignIns,
    private val io: CoroutineContext,
    private val files: Flow<Map<String, List<UploadItem>>> = flowOf(emptyMap()),
    private val threads: Flow<Map<String, ThreadItems>> = flowOf(emptyMap()),
) {
    @Inject
    constructor(
        channelsApi: SessionApi<ChannelsApi>,
        @SingleShot leaveApi: SessionApi<ChannelsApi>,
        sync: RealtimeSync,
        messages: MessageRepository,
        signIns: SignIns,
        uploads: AttachmentUploads,
        threadWork: ThreadWork,
    ) : this(channelsApi, leaveApi, sync, messages, signIns, Dispatchers.IO, uploads.items, threadWork.items)

    /**
     * The groups that are being left, by lowercase id: a refusal that is heard meanwhile may be the leave's own doing, so it is told
     * ([Leave.isRefused]) only if the leave ends with the group still here.
     */
    private val leaves = ConcurrentHashMap<String, Leave>()

    private class Leave {
        @Volatile
        var isRefused = false
    }

    /** Throws when they cannot be read. */
    suspend fun participants(slug: String, channelId: String): List<Participant> = signIns.bound {
        val begun = messages.closedChannels.begin(channelId, ChannelAsk.PARTICIPANTS)
        val group = try {
            channelsApi { channelGetById(slug, UUID.fromString(channelId)) }
        } catch (error: HttpException) {
            if (error.isChannelRefusal()) {
                val leave = leaves[channelId.lowercase()]
                leave?.isRefused = true
                // Over by now: nobody else tells.
                if (leave == null || leaves[channelId.lowercase()] !== leave) messages.noteRefused(channelId, ChannelAsk.PARTICIPANTS)
            }
            throw error
        }
        messages.closedChannels.noteAnswered(channelId, ChannelAsk.PARTICIPANTS, begun)
        group.groupParticipants.orEmpty().map { Participant(it.userId.toString(), it.name, it.active) }
    }

    /** Whether [participants] may be asked for, see [ClosedChannels.mayAsk]. */
    fun mayAsk(channelId: String): Boolean = messages.closedChannels.mayAsk(channelId, ChannelAsk.PARTICIPANTS)

    /**
     * As it is now, and again with every change. A queued, a failed and a message being sent are all still not
     * [MessageStatus.SENT]; another person's are not read at all.
     */
    fun observeUnsent(channelId: String): Flow<Unsent?> =
        combine(messages.observeConfirmed(channelId), files, threads, messages.drafts.names) { rows, files, threads, drafts ->
            if (!drafts.isRead) return@combine null
            val typed = drafts.byChannel[channelId.lowercase()].orEmpty()
            val unsent = rows.filter { it.status != MessageStatus.SENT }.map { it.clientMsgId }
            val attached = files[channelId.lowercase()].orEmpty().map { it.id }
            val written = threads[channelId.lowercase()] ?: ThreadItems()
            Unsent(
                unsent.size + written.unsent.size, attached.isNotEmpty(),
                texts = typed.isNotEmpty() || written.drafts.isNotEmpty() || written.edits.isNotEmpty(),
                names = unsent.toSet() + attached + written.names + typed,
            )
        }.distinctUntilChanged()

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
     * An answer that a change overtook decides nothing: any sign of the user in the group needs a clear answer
     * to a later question. One that came only while the deletion waited for its locks gets one question more.
     * After a 204 the group's live events need one such answer, and count no more once it is "no".
     *
     * "Not in the group" is no word about this leave unless the POST said 204. When the channel is known as lost by the
     * time of the deletion, whether before the leave or during it, the group goes as a lost channel does, and the chat
     * stays with what is newer: OUT (UL-889), see [RealtimeSync.RemovalCause.LEAVE].
     *
     * The last comparison, the deletion and LEFT are one step, see [RealtimeSync.removeMembership]. LEFT closes
     * the chat, and the draft goes with it. [slug] must be the group's own workspace. The group goes from the
     * device whichever workspace is shown by then: channel ids are global. When the device could not delete, the
     * leave is noted, and [RealtimeSync] deletes later; the POST is not repeated for that (UL-902).
     *
     * The leave is noted before the POST too, and unless it ends with LEFT or "in the group" the note stays: the server
     * may have taken it, also when the process ends or the screen goes meanwhile. [RealtimeSync] asks about the group
     * later (UL-941).
     */
    suspend fun leave(slug: String, channelId: String): LeaveResult = signIns.boundOr(LeaveResult.ABANDONED) {
        var note: PendingRemovals.Note? = null
        var open = true
        val key = channelId.lowercase()
        val leave = Leave()
        leaves[key] = leave
        var result: LeaveResult? = null
        try {
            withContext(io) { note = sync.holdRemoval(this@boundOr, channelId) }
            leave(slug, channelId, leave) { open = false }.also { result = it }
        } finally {
            // All of it, in this order: the way back from [io] would throw in a leave that was cancelled.
            withContext(NonCancellable) {
                try {
                    withContext(io) { note?.let { sync.releaseRemoval(it, open) } }
                } finally {
                    leaves.remove(key, leave)
                    // The group is still here: the refusal counts as any other.
                    if (leave.isRefused && (result == null || result == LeaveResult.FAILED)) messages.noteRefused(channelId, ChannelAsk.Press, signIn)
                }
            }
        }
    }

    /** [stays]: the server's last word is that the user is in the group. */
    private suspend fun SignedIn.leave(slug: String, channelId: String, heard: Leave, stays: () -> Unit): LeaveResult {
        val before = sync.membership(channelId)
        var asked = before
        var accepted = false
        // Its own `channel:removed` may come before its answer, and is no loss.
        messages.lostTexts.noteLeave(channelId)
        var inGroup = try {
            isInGroupAfter(heard) {
                leaveApi { channelLeave(slug, UUID.fromString(channelId)) }
                accepted = true
            }
        } finally {
            messages.lostTexts.noteLeaveAnswer(channelId, isLeft = accepted)
        }
        // After a 204: the membership that is over, as long as nothing shows a return. A change is looked at below.
        var ended = before.takeIf { accepted }
        // Once for an answer that is not clear, and once more for one that a change overtook.
        var checks = 0
        // After a 204 the group's live events cost one question: those still on their way are no sign once the server has said "no" again.
        var eventsCount = true
        fun RealtimeSync.Membership.counted() = if (eventsCount) this else copy(events = 0)
        fun isAsAsked(now: RealtimeSync.Membership) = now.counted() == asked.counted()
        fun isStillOver(now: RealtimeSync.Membership) = ended?.let { now.counted().hasNoSignOfReturnSince(it.counted()) } == true
        suspend fun ask() {
            asked = sync.membership(channelId)
            inGroup = isInChannel(channelsApi, slug, channelId) { heard.isRefused = true }
            if (accepted && inGroup == false) eventsCount = false
            val now = sync.membership(channelId)
            if (accepted && inGroup == false && isAsAsked(now)) ended = asked
        }
        var open = inGroup == null || !isAsAsked(sync.membership(channelId))
        while (checks < 2 && open) {
            checks++
            ask()
            // "In the group" is the last word: nothing is deleted.
            open = inGroup != true && !isAsAsked(sync.membership(channelId))
        }
        fun isLeft(now: RealtimeSync.Membership): Boolean =
            inGroup == false && isAsAsked(now) || inGroup != true && isStillOver(now)

        // Judged only under the locks: something may come while the deletion waits for them.
        var refused = false
        val cause = if (accepted) RemovalCause.CONFIRMED_LEAVE else RemovalCause.LEAVE
        var closesChat = false
        // Not on the caller's thread, the main one: the removal is noted on the disk while it has the locks.
        suspend fun delete(): Boolean = onDevice {
            val result = withContext(io) { sync.removeMembership(channelId, cause) { now -> isLeft(now).also { refused = !it } } }
            closesChat = result == RemovalResult.CHAT_CLOSES
            result != RemovalResult.NOTHING_DELETED
        }
        val wasLeft = isLeft(sync.membership(channelId))
        var left = delete()
        if (refused && wasLeft) {
            ask()
            left = delete()
        }
        if (!left && inGroup == true) {
            stays()
            messages.lostTexts.noteBack(channelId)
        }
        return if (!left) LeaveResult.FAILED else if (closesChat) LeaveResult.LEFT else LeaveResult.OUT
    }

    /** The `channel:removed` of the group as they are counted, the count of now first. */
    fun observeRemovals(channelId: String): Flow<Int> = messages.observeRemovals(channelId)

    /** Grows with each `channel:removed` of the group. */
    fun removals(channelId: String): Int = messages.removals(channelId)

    /** A removal came after the count was [since], and it is done: its deletion can fail. What was written later may be there. */
    suspend fun isRemoved(channelId: String, since: Int): Boolean =
        messages.removals(channelId) != since && onDevice { sync.isEmptied(channelId) || sync.isDone(channelId) }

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
    private suspend fun isInGroupAfter(heard: Leave, leave: suspend () -> Unit): Boolean? = try {
        leave()
        false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ended: SignInChangedException) {
        throw ended
    } catch (error: HttpException) {
        when {
            error.saysNoChannel() -> false.also { heard.isRefused = true }
            // A 408 is a proxy giving up on the answer, not a refusal.
            error.code() in 400..499 && error.code() != 404 && error.code() != 408 && !isBareRefusal(error.code(), error.peekCode()) -> true
            else -> null
        }
    } catch (_: Exception) {
        null
    }

}

/** What the server says of the channel itself; null without a clear answer. */
internal suspend fun SignedIn.isInChannel(channelsApi: SessionApi<ChannelsApi>, slug: String, channelId: String, onRefused: suspend () -> Unit): Boolean? =
    askChannel(channelsApi, slug, channelId, gone = false, onRefused = onRefused) { true }

/**
 * What [seen] makes of the channel, [gone] when the user is not in it, which [onGone] hears; null without a clear answer. [onRefused] hears
 * every refusal of the channel, also one that does not say whether the user is in it.
 */
internal suspend fun <T : Any> SignedIn.askChannel(
    channelsApi: SessionApi<ChannelsApi>,
    slug: String,
    channelId: String,
    gone: T,
    onGone: suspend () -> Unit = {},
    onRefused: suspend () -> Unit = {},
    seen: (ChannelGetById200Response) -> T,
): T? = try {
    seen(channelsApi { channelGetById(slug, UUID.fromString(channelId)) })
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (ended: SignInChangedException) {
    throw ended
} catch (error: HttpException) {
    if (error.isChannelRefusal()) onRefused()
    if (error.isChannelNotFound()) gone.also { onGone() } else null
} catch (_: Exception) {
    null
}

/** The server's word that the user is not in the channel; another 404 may be a proxy's. Reads the body: ask once. */
internal fun HttpException.isChannelNotFound(): Boolean =
    code() == 404 && GitHubSignIn.errorCode(response()?.errorBody()?.string()) == CHANNEL_NOT_FOUND
