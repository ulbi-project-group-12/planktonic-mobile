package app.mobile.ui.chats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.ChannelAsk
import app.mobile.chats.ChannelMembers
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MemberChange
import app.mobile.chats.MembersRead
import app.mobile.chats.PendingInvitation
import app.mobile.chats.Roster
import app.mobile.realtime.UnconfirmedRows
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the reader is changing: one thing at a time. */
sealed interface MemberTarget {
    data class Invite(val userId: String, val name: String) : MemberTarget

    data class Revoke(val inviteId: String) : MemberTarget

    data class Remove(val userId: String, val isBlocked: Boolean = false) : MemberTarget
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
    /** The invitations that were accepted before they could be revoked. */
    val joinedMeanwhile: List<PendingInvitation> = emptyList(),
)

/**
 * The people of a project channel in "About channel" (UL-621). They are read when the screen comes to the front, after
 * every change and, while it is shown, after a stored list that has the channel: the server says there that a role
 * changed. A connect reads them too, and who is in them goes by [UnconfirmedRows]. A change stops a read that is out, so no answer from before it is shown after it.
 */
@HiltViewModel
class ChannelMembersViewModel @Inject constructor(
    private val members: ChannelMembers,
    private val conversations: ConversationRepository,
    signIns: SignIns,
    private val closedChannels: ClosedChannels = ClosedChannels(),
) : ViewModel() {
    private val mutableState = MutableStateFlow(ChannelMembersState())
    val state: StateFlow<ChannelMembersState> = mutableState.asStateFlow()

    private var slug = ""
    private var isPrivate = false
    private val shownId = MutableStateFlow("")
    private var channelId by shownId::value
    private var readJob: Job? = null
    private var changeJob: Job? = null
    private var watchJob: Job? = null

    /** How often the screen was left. */
    private var visits = 0

    /** The channel and the visit that have had their new tries, see [ClosedChannels.renew]: the background and a rotation are none. */
    private var renewed: Pair<String, Int>? = null

    /** After a 429, for the reads that nobody pressed for. */
    private var rest: Job? = null

    /** A connect made an answer worthless, or came, during [rest]: the lists are read at its end. */
    private var isOwed = false

    /** The one that the end of a [rest] began. */
    private var owedRead: Job? = null

    /** A change without an answer, until a read tells what became of it. */
    private var doubt: MemberTarget? = null

    /** Their revocation found them gone or got no answer: the first read that works says once who of them is in. */
    private var unsettled = emptyList<PendingInvitation>()
    private val unconfirmed = UnconfirmedRows { isDue -> if (isDue()) dropPeople(isFailed = readJob?.isActive != true && changeJob?.isActive != true) }

    init {
        viewModelScope.launch {
            conversations.connects.distinctUntilChangedBy { it.count }.drop(1).collect {
                // What a change reads at its end is asked again in [ask].
                readJob?.cancel()
                if (unconfirmed.connected(viewModelScope, hasRows = mutableState.value.let { it.roster != null || it.invitations != null }, isShown = watchJob != null)) dropPeople()
                if (rest?.isActive == true) isOwed = true else if (watchJob != null) read(isAsked = false)
            }
        }
    }

    /** Nobody is named any more. What is typed or under way stays. */
    private fun dropPeople(isFailed: Boolean = false) = mutableState.update { it.copy(roster = null, invitations = null, failed = it.failed || isFailed) }

    init {
        // The activity keeps this model across accounts.
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                leave()
                changeJob?.cancel()
                rest?.cancel()
                mutableState.value = ChannelMembersState()
            }
        }
    }

    init {
        viewModelScope.launch {
            var last = "" to false
            combine(shownId, closedChannels.ids) { id, _ -> id to (id in closedChannels) }.distinctUntilChanged().collect { now ->
                val (id, isClosed) = now
                val wasClosed = last == id to true
                last = now
                if (isClosed) {
                    readJob?.cancel()
                    doubt = null
                    unsettled = emptyList()
                    mutableState.update { ChannelMembersState(busy = it.busy) }
                } else if (wasClosed && watchJob != null) {
                    read()
                }
            }
        }
    }

    /** The screen of [channelId] is shown. */
    fun start(slug: String, channelId: String, isPrivate: Boolean) {
        this.slug = slug
        this.isPrivate = isPrivate
        this.channelId = channelId
        val visit = channelId to visits
        if (renewed != visit) members.renew(channelId)
        renewed = visit
        read()
        watchJob?.cancel()
        watchJob = viewModelScope.launch {
            conversations.storedLists.filter { channelId in it }.conflate().collect {
                owedRead = null
                while (rest?.isActive == true) rest?.join()
                // One after the same pause is for this list too.
                (owedRead ?: read(isAsked = false))?.join()
                delay(PAUSE_MS)
            }
        }
    }

    /** The screen is not in front. A change that is out goes on. */
    fun stop() {
        watchJob?.cancel()
        watchJob = null
        readJob?.cancel()
    }

    /** The screen is left, which a rotation or the background is not: what was said of the changes is over. */
    fun leave() {
        stop()
        visits++
        doubt = null
        unsettled = emptyList()
        mutableState.update { it.copy(notice = null, joinedMeanwhile = emptyList()) }
    }

    /** "Try again". */
    fun load() {
        members.renew(channelId)
        read()
    }

    /** Nothing beside a change, which reads at its end. */
    private fun read(isAsked: Boolean = true): Job? {
        // A closed channel is read when it opens.
        if (mutableState.value.busy != null || channelId in closedChannels) return null
        if (!closedChannels.mayAsk(channelId, ChannelAsk.MEMBERS)) {
            mutableState.update { it.copy(failed = true) }
            return null
        }
        readJob?.cancel()
        isOwed = false
        return viewModelScope.launch { ask(isAsked) }.also { readJob = it }
    }

    fun invite(userId: String, name: String) = change(MemberTarget.Invite(userId, name)) { members.invite(slug, channelId, userId) }

    fun revoke(inviteId: String) = change(MemberTarget.Revoke(inviteId)) { members.revoke(slug, channelId, inviteId) }

    fun remove(userId: String) = change(MemberTarget.Remove(userId, isBlocked = mutableState.value.roster?.people?.any { it.userId == userId && it.isBlocked } == true)) { members.remove(slug, channelId, userId) }

    /** The invite form is closed or used again: what it said is over. */
    fun forgetInvite() {
        if (doubt is MemberTarget.Invite) doubt = null
        mutableState.update { it.copy(created = null, notice = it.notice?.takeUnless(MembersNotice::aboutInvite)) }
    }

    private fun change(target: MemberTarget, send: suspend () -> MemberChange) {
        if (mutableState.value.busy != null) return
        readJob?.cancel()
        doubt = null
        val visit = visits
        val revoked = (target as? MemberTarget.Revoke)?.let { asked -> mutableState.value.invitations?.firstOrNull { it.id == asked.inviteId } }
        mutableState.update { it.copy(busy = target, notice = null, joinedMeanwhile = emptyList(), created = if (target is MemberTarget.Invite) null else it.created) }
        changeJob = viewModelScope.launch {
            val result = send()
            if (result == MemberChange.SignInEnded) return@launch
            if (result == MemberChange.Lost) {
                refuse(isLost = true)
                mutableState.update { it.copy(busy = null) }
                return@launch
            }
            if (result == MemberChange.Unclear || result == MemberChange.Gone) {
                // Not revoked by this: another admin did it, it expired, or the person is in.
                if (revoked != null && visits == visit) unsettled = unsettled.filterNot { it.id == revoked.id } + revoked
            }
            if (result == MemberChange.Unclear) {
                // Only the server can tell what became of it.
                doubt = target
                ask(isAsked = true)
                mutableState.update { it.copy(busy = null, notice = if (doubt == null) it.notice else target.unclear) }
                return@launch
            }
            mutableState.update { it.after(target, result).copy(busy = null, notice = noticeOf(target, result)) }
            // Off screen the next visit reads.
            if (watchJob != null) read()
        }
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

    private val MemberTarget.unclear: MembersNotice
        get() = when (this) {
            is MemberTarget.Invite -> MembersNotice.INVITE_UNCLEAR
            is MemberTarget.Revoke -> MembersNotice.REVOKE_UNCLEAR
            is MemberTarget.Remove -> MembersNotice.REMOVE_UNCLEAR
        }

    /** The answer to [target] is missing: what the lists asked for after it say. [joined] had accepted before. */
    private fun noticeAfter(target: MemberTarget, read: MembersRead.Loaded, joined: List<PendingInvitation>): MembersNotice? {
        val isIn = { userId: String -> read.roster.people.any { it.userId == userId } }
        return when (target) {
            is MemberTarget.Invite -> when {
                read.invitations?.any { it.userId == target.userId } == true -> null
                isIn(target.userId) -> MembersNotice.ALREADY_MEMBER
                // Without the rights the invitations are not told: only a read with them settles it.
                !read.roster.canInvite || read.invitations == null -> target.unclear
                else -> MembersNotice.INVITE_FAILED
            }
            is MemberTarget.Revoke -> when {
                joined.any { it.id == target.inviteId } -> null
                !read.roster.canInvite || read.invitations == null -> target.unclear
                read.invitations.none { it.id == target.inviteId } -> null
                else -> MembersNotice.REVOKE_FAILED
            }
            is MemberTarget.Remove -> when {
                isIn(target.userId) -> MembersNotice.REMOVE_FAILED
                // Somebody blocked is also missing for a reader who has lost the right meanwhile.
                target.isBlocked && !read.roster.hasBlocked -> target.unclear
                else -> null
            }
        }
    }

    /** Shows [read], and what it tells about the changes before it. */
    private fun show(read: MembersRead.Loaded) {
        val asked = doubt
        val isIn = { invitation: PendingInvitation -> read.roster.people.any { it.userId == invitation.userId } }
        // The server takes an accepted invitation away together with letting the person in.
        val joined = unsettled.filter { asked -> isIn(asked) && read.invitations?.any { it.id == asked.id } != true }
        val notice = asked?.let { noticeAfter(it, read, joined) }
        if (notice != asked?.unclear) doubt = null
        // Who is not in now had not accepted, unless it is still unknown whether the revocation came through.
        unsettled = unsettled.filter { it.id == (doubt as? MemberTarget.Revoke)?.inviteId }
        val made = (asked as? MemberTarget.Invite)?.let { target -> read.invitations?.firstOrNull { it.userId == target.userId } }
        mutableState.update { before ->
            before.with(read).let { now ->
                now.copy(
                    notice = if (asked == null) now.notice else notice,
                    created = made?.let { CreatedInvitation(it.id, it.name, it.link) } ?: now.created,
                    joinedMeanwhile = now.joinedMeanwhile.filter(isIn) + joined,
                )
            }
        }
    }

    private suspend fun ask(isAsked: Boolean): MembersRead {
        val refusal = closedChannels.lastRefusal(channelId)
        val connect = conversations.connects.value.count
        val read = members.read(slug, channelId, isPrivate)
        if (channelId in closedChannels) return read
        rest?.cancel()
        val waitMs = (read as? MembersRead.Failed)?.waitMs ?: (read as? MembersRead.Loaded)?.waitMs
        rest = waitMs?.let {
            viewModelScope.launch {
                delay(it)
                if (isOwed && watchJob != null) owedRead = read(isAsked = false)
            }
        }
        // Refused and open again meanwhile, or a connect came: the answer is of before, and nothing else reads while a change is out.
        isOwed = closedChannels.lastRefusal(channelId) != refusal || conversations.connects.value.count != connect
        if (isOwed) {
            if (waitMs == null) return ask(isAsked)
            mutableState.update { it.copy(failed = true) }
            return MembersRead.Failed(waitMs)
        }
        when (read) {
            is MembersRead.Loaded -> {
                if (read.invitations == null && unconfirmed.failed(conversations.connects.value.isLive)) mutableState.update { it.copy(invitations = null) }
                unconfirmed.settle()
                show(read)
            }
            is MembersRead.Refused -> refuse(isLost = read.lost && isAsked)
            is MembersRead.Failed -> {
                if (unconfirmed.failed(conversations.connects.value.isLive)) dropPeople()
                mutableState.update { it.copy(failed = true) }
            }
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
        doubt = null
        unsettled = emptyList()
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
