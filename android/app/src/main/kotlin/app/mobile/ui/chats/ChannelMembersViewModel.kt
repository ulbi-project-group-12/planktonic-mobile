package app.mobile.ui.chats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.ChannelMembers
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MemberChange
import app.mobile.chats.MembersRead
import app.mobile.chats.PendingInvitation
import app.mobile.chats.Roster
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the reader is changing: one thing at a time. */
sealed interface MemberTarget {
    data class Invite(val userId: String, val name: String) : MemberTarget

    data class Revoke(val inviteId: String) : MemberTarget

    data class Remove(val userId: String) : MemberTarget
}

/** Why the last change did not come out as asked. */
enum class MembersNotice(val aboutInvite: Boolean = false) {
    ALREADY_MEMBER(aboutInvite = true),
    NOT_IN_PROJECT(aboutInvite = true),
    INVITE_FORBIDDEN(aboutInvite = true),
    INVITE_FAILED(aboutInvite = true),

    /** Neither the answer nor the list came: the invitation may be there. */
    INVITE_UNCLEAR(aboutInvite = true),
    REVOKE_FAILED,
    REVOKE_UNCLEAR,
    REMOVE_FAILED,
    REMOVE_UNCLEAR,

    /** Revoking and removing: the reader is no admin of the channel any more. */
    FORBIDDEN,
}

/** The invitation that was just made, to send its [link]. */
data class CreatedInvitation(val id: String, val name: String, val link: String)

data class ChannelMembersState(
    /** Null until it is read, and from a refusal until a later read works. */
    val roster: Roster? = null,
    /** Null until they are read. */
    val invitations: List<PendingInvitation>? = null,
    val failed: Boolean = false,
    val invitationsFailed: Boolean = false,
    val busy: MemberTarget? = null,
    val notice: MembersNotice? = null,
    val created: CreatedInvitation? = null,
    /** Who had accepted the invitation before it could be revoked. */
    val joinedMeanwhile: String? = null,
)

/**
 * The people of a project channel in "About channel" (UL-621). They are read when the screen comes to the front, after
 * every change and, while it is shown, after a stored list that has the channel: the server says there that a role
 * changed, and a connect reads one. A change stops a read that is out, so no answer from before it is shown after it.
 */
@HiltViewModel
class ChannelMembersViewModel @Inject constructor(
    private val members: ChannelMembers,
    private val conversations: ConversationRepository,
    signIns: SignIns,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ChannelMembersState())
    val state: StateFlow<ChannelMembersState> = mutableState.asStateFlow()

    private var slug = ""
    private var channelId = ""
    private var readJob: Job? = null
    private var changeJob: Job? = null
    private var watchJob: Job? = null

    /** After a 429, for the reads that nobody pressed for. */
    private var waitMs = 0L

    /** Its revocation found it gone or got no answer: the first read that works says once whether the person is in. */
    private var unsettled: PendingInvitation? = null

    init {
        // The activity keeps this model across accounts.
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                stop()
                changeJob?.cancel()
                waitMs = 0
                mutableState.value = ChannelMembersState()
            }
        }
    }

    /** The screen of [channelId] is shown. */
    fun start(slug: String, channelId: String) {
        this.slug = slug
        this.channelId = channelId
        load()
        watchJob?.cancel()
        watchJob = viewModelScope.launch {
            conversations.storedLists.filter { channelId in it }.conflate().collect {
                load(isAsked = false)?.join()
                delay(maxOf(PAUSE_MS, waitMs))
            }
        }
    }

    /** A change that is out goes on. */
    fun stop() {
        watchJob?.cancel()
        watchJob = null
        readJob?.cancel()
        unsettled = null
    }

    /** Nothing beside a change, which reads at its end. */
    fun load(isAsked: Boolean = true): Job? {
        if (mutableState.value.busy != null) return null
        readJob?.cancel()
        return viewModelScope.launch { read(isAsked) }.also { readJob = it }
    }

    fun invite(userId: String, name: String) = change(MemberTarget.Invite(userId, name)) { members.invite(slug, channelId, userId) }

    fun revoke(inviteId: String) = change(MemberTarget.Revoke(inviteId)) { members.revoke(slug, channelId, inviteId) }

    fun remove(userId: String) = change(MemberTarget.Remove(userId)) { members.remove(slug, channelId, userId) }

    /** The invite form is closed or used again: what it said is over. */
    fun forgetInvite() = mutableState.update { it.copy(created = null, notice = it.notice?.takeUnless(MembersNotice::aboutInvite)) }

    private fun change(target: MemberTarget, send: suspend () -> MemberChange) {
        if (mutableState.value.busy != null) return
        readJob?.cancel()
        val visit = watchJob
        val revoked = (target as? MemberTarget.Revoke)?.let { asked -> mutableState.value.invitations?.firstOrNull { it.id == asked.inviteId } }
        mutableState.update { it.copy(busy = target, notice = null, joinedMeanwhile = null, created = if (target is MemberTarget.Invite) null else it.created) }
        changeJob = viewModelScope.launch {
            val result = send()
            if (result == MemberChange.SignInEnded) return@launch
            if (result == MemberChange.Lost) {
                refuse(isLost = true)
                mutableState.update { it.copy(busy = null) }
                return@launch
            }
            if (result == MemberChange.Unclear) {
                // Only the server can tell what became of it.
                if (revoked != null && visit != null && watchJob === visit) unsettled = revoked
                val notice = noticeAfter(target, read(isAsked = true))
                mutableState.update {
                    it.copy(busy = null, notice = notice.takeUnless { _ -> notice == MembersNotice.REVOKE_UNCLEAR && it.joinedMeanwhile != null })
                }
                return@launch
            }
            if (result == MemberChange.Gone && target is MemberTarget.Revoke) {
                // Not revoked by this: another admin did it, it expired, or the person is in.
                mutableState.update { it.after(target, result) }
                if (revoked != null && visit != null && watchJob === visit) unsettled = revoked
                read(isAsked = true)
                mutableState.update { it.copy(busy = null) }
                return@launch
            }
            mutableState.update { it.after(target, result).copy(busy = null, notice = noticeOf(target, result)) }
            // Off screen the next visit reads.
            if (watchJob != null) load()
        }
    }

    /** The person of [revoked] had accepted before: named, and nothing is unclear any more. */
    private fun ChannelMembersState.settling(revoked: PendingInvitation?): ChannelMembersState =
        if (revoked == null || roster?.people?.none { it.userId == revoked.userId } != false) {
            this
        } else {
            copy(joinedMeanwhile = revoked.name, notice = notice.takeUnless { it == MembersNotice.REVOKE_UNCLEAR })
        }

    /** What is known at once, before the lists are read again. */
    private fun ChannelMembersState.after(target: MemberTarget, result: MemberChange): ChannelMembersState = when {
        result == MemberChange.Forbidden -> copy(roster = roster?.withoutRights(), invitations = emptyList(), created = null)
        result is MemberChange.Done && target is MemberTarget.Invite && result.inviteId != null ->
            copy(created = CreatedInvitation(result.inviteId, target.name, members.link(slug, channelId, result.inviteId)))
        result !is MemberChange.Done && result != MemberChange.Gone -> this
        target is MemberTarget.Revoke ->
            copy(invitations = invitations?.filterNot { it.id == target.inviteId }, created = created?.takeUnless { it.id == target.inviteId })
        target is MemberTarget.Remove -> copy(roster = roster?.let { all -> all.copy(people = all.people.filterNot { it.userId == target.userId }) })
        else -> this
    }

    private fun noticeOf(target: MemberTarget, result: MemberChange): MembersNotice? = when (target) {
        is MemberTarget.Invite -> when (result) {
            is MemberChange.Done -> null
            MemberChange.AlreadyMember -> MembersNotice.ALREADY_MEMBER
            MemberChange.Gone -> MembersNotice.NOT_IN_PROJECT
            MemberChange.Forbidden -> MembersNotice.INVITE_FORBIDDEN
            else -> MembersNotice.INVITE_FAILED
        }
        is MemberTarget.Revoke, is MemberTarget.Remove -> when (result) {
            // Gone already is what was asked for.
            is MemberChange.Done, MemberChange.Gone -> null
            MemberChange.Forbidden -> MembersNotice.FORBIDDEN
            else -> if (target is MemberTarget.Revoke) MembersNotice.REVOKE_FAILED else MembersNotice.REMOVE_FAILED
        }
    }

    /** The answer to [target] is missing: the lists asked for after it tell, when they came. */
    private fun noticeAfter(target: MemberTarget, read: MembersRead): MembersNotice? {
        val loaded = read as? MembersRead.Loaded
        if (read is MembersRead.Refused) return null
        val rightsGone = loaded?.roster?.canInvite == false
        return when (target) {
            is MemberTarget.Invite -> {
                val made = loaded?.invitations?.firstOrNull { it.userId == target.userId }
                when {
                    made != null -> {
                        mutableState.update { it.copy(created = CreatedInvitation(made.id, made.name, made.link)) }
                        null
                    }
                    loaded?.roster?.people?.any { it.userId == target.userId } == true -> MembersNotice.ALREADY_MEMBER
                    rightsGone -> MembersNotice.INVITE_FORBIDDEN
                    loaded?.invitations == null -> MembersNotice.INVITE_UNCLEAR
                    else -> MembersNotice.INVITE_FAILED
                }
            }
            is MemberTarget.Revoke -> when {
                rightsGone -> MembersNotice.FORBIDDEN
                loaded?.invitations == null -> MembersNotice.REVOKE_UNCLEAR
                loaded.invitations.none { it.id == target.inviteId } -> null
                else -> MembersNotice.REVOKE_FAILED
            }
            is MemberTarget.Remove -> when {
                loaded == null -> MembersNotice.REMOVE_UNCLEAR
                loaded.roster.people.none { it.userId == target.userId } -> null
                else -> MembersNotice.REMOVE_FAILED
            }
        }
    }

    private suspend fun read(isAsked: Boolean): MembersRead {
        val read = members.read(slug, channelId)
        waitMs = (read as? MembersRead.Failed)?.waitMs ?: 0
        when (read) {
            is MembersRead.Loaded -> {
                val revoked = unsettled
                unsettled = null
                mutableState.update { it.with(read).settling(revoked) }
            }
            is MembersRead.Refused -> refuse(isLost = read.lost && isAsked)
            is MembersRead.Failed -> mutableState.update { it.copy(failed = true) }
            MembersRead.SignInEnded -> Unit
        }
        return read
    }

    private fun ChannelMembersState.with(read: MembersRead.Loaded) = copy(
        roster = read.roster,
        // Those of before stay while the new ones cannot be read.
        invitations = read.invitations ?: invitations,
        failed = false,
        invitationsFailed = read.invitations == null,
        created = created?.takeIf { made -> read.roster.canInvite && read.invitations?.any { it.id == made.id } != false },
    )

    /**
     * Nothing of the channel shows until a later read works. [isLost]: the list is read, which takes the channel from the
     * device as after any loss without an event (`LostChannels`) and closes this screen. Not for a read that a
     * list had caused, or the two would go round.
     */
    private fun refuse(isLost: Boolean) {
        unsettled = null
        mutableState.update { ChannelMembersState(failed = true, busy = it.busy) }
        if (!isLost) return
        val slug = slug
        viewModelScope.launch {
            try {
                conversations.refresh(slug)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The next list that is stored does the same.
            }
        }
    }

    internal companion object {
        /** Between two reads that nobody pressed for. */
        const val PAUSE_MS = 5_000L
    }
}
