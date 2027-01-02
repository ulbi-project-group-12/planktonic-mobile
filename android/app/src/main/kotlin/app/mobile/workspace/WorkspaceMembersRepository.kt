package app.mobile.workspace

import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.apis.WorkspaceApi.IncludeBlockedWorkspaceListMembers
import app.mobile.api.apis.WorkspaceOwnershipApi
import app.mobile.api.models.InviteCreateRequest
import app.mobile.auth.Reauthentication
import app.mobile.auth.SINGLE_SHOT_TIMEOUT_MS
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.auth.leaving
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.di.ApplicationScope
import app.mobile.di.SingleShot
import app.mobile.projects.ProjectRefusal
import app.mobile.realtime.UnconfirmedRows
import app.mobile.tasks.Place
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.hearingWorkspace
import app.mobile.tasks.namesNoWorkspace
import java.net.SocketTimeoutException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the reader asked for, with the name of the person as it was then. */
sealed interface MemberChange {
    val userId: String
    val name: String

    data class SetRole(override val userId: String, override val name: String, val role: WorkspaceRole) : MemberChange

    /** [blockedAs]: their role, when their account is blocked. Then the list names them only to whom it lets remove them. */
    data class Remove(override val userId: String, override val name: String, val blockedAs: WorkspaceRole? = null) : MemberChange

    /** The workspace is handed over to them (UL-1019). */
    data class Transfer(override val userId: String, override val name: String) : MemberChange
}

enum class MemberProblem {
    /** The server says that the reader may not. */
    FORBIDDEN,

    /** The person's role is another one by now, and nothing was done. */
    CHANGED,

    /** The person is not in the workspace any more. */
    LEFT,

    /** It may have been done: no answer came. */
    UNKNOWN,
    OFFLINE,

    /** The server still asks who the reader is, right after they confirmed it. */
    NOT_CONFIRMED,
    RATE_LIMITED,
    FAILED,
}

/** [isUnclear]: this try came to nothing, but an earlier transfer of the workspace, whose answer was lost, may have been done. */
data class MemberNotice(val change: MemberChange, val problem: MemberProblem, val isUnclear: Boolean = false)

enum class MembersFailure { FAILED, WORKSPACE_GONE }

/** The people of a workspace. Without [people] and [failure] they are waited for. */
data class WorkspaceMembersState(
    val people: List<WorkspaceMember>? = null,
    /** The reader's own; null while it is not known, and for a role that this app does not know: then nothing can be changed. */
    val viewerRole: WorkspaceRole? = null,
    /** The last read failed: [people] may be out of date. */
    val failure: MembersFailure? = null,
    /** The reader pulled the list, and waits. */
    val isPulled: Boolean = false,
    /** Out now. One at a time. */
    val busy: MemberChange? = null,
    val notice: MemberNotice? = null,
    /** Done, and the reader is an admin now. */
    val handedOver: MemberChange.Transfer? = null,
    /** The time of a 429 to a change runs. */
    val isResting: Boolean = false,
) {
    val canChange: Boolean get() = busy == null && !isResting

    fun withoutBlocked() = copy(people = people?.filterNot { it.isBlocked })
}

/**
 * The people of a workspace with their roles (UL-627), in memory only, for one sign-in.
 *
 * Nothing is shown before the server said it. A change goes out once and is never repeated by itself; the row changes with its answer. Rows and the
 * reader's role come from one read, and only from one that was asked for after the last connect, the last refusal and the last answer to a change: each of
 * them replaces the read that is out. What a change is refused with is followed by one read, whatever that one says.
 *
 * The one read also has the people whose account is blocked (UL-1109), when the reader may remove them. Only [stateWithBlocked] gives them out. The server
 * marks each of them, and the rest is its ordinary list, so [state] leaves them out and needs no second request, refusal and rest to keep in step.
 *
 * A transfer of the workspace may be asked to confirm who the reader is ([reauthentication]). It goes on only while the reader is at it: closing its dialog
 * ([endTransfer]), leaving the screen or the workspace ([leaveTransfers]), a refusal of the workspace and a sign-out end it, and nothing more is sent.
 *
 * A refusal of the workspace goes the way of all ([hearingWorkspace]), and comes back from there ([ClosedChannels.workspaces]). Only a list of the chats
 * opens it again; the people are read once then. After a connect the rows go by [UnconfirmedRows].
 */
@Singleton
class WorkspaceMembersRepository @Inject constructor(
    private val api: SessionApi<WorkspaceApi>,
    /** Never repeated by the network stack: "never left" has to mean it. */
    @param:SingleShot private val changeApi: SessionApi<WorkspaceApi>,
    @param:SingleShot private val ownershipApi: SessionApi<WorkspaceOwnershipApi>,
    /** Of the transfer; its screen shows `ReauthDialog`. */
    val reauthentication: Reauthentication,
    private val signIns: SignIns,
    @param:ApplicationScope private val scope: CoroutineScope,
    private val tasks: TaskRepository,
    private val closed: ClosedChannels,
    private val conversations: ConversationRepository,
) : SignOutHook {
    private val lock = Any()

    private inner class Kept(val place: Place) {
        val state = MutableStateFlow(WorkspaceMembersState())

        /** Screens that show it: during a transition the next one comes before the last one goes. */
        var screens = 0
        var reading: Job? = null

        /** One read once the [rest] is over. */
        var isWanted = false
        var rest: Job? = null

        /** The newest refusal of the workspace that is dealt with here. */
        var bar = 0L

        /** Not read since the workspace was refused. */
        var isShut = false

        /** People whose removal was sent, and the answer lost. */
        val lostRemovals = mutableSetOf<String>()

        /** Transfers whose answer was lost, until a list that was asked for later is here: meanwhile nobody can say that the workspace was not handed over. */
        val lostTransfers = mutableSetOf<MemberChange.Transfer>()

        /** The transfer that the reader is at. */
        var transfer: Transferring? = null

        /** The server has the transfer, and its answer brings a read: an event that comes meanwhile is most likely of the transfer itself, and waits for it. */
        var isTransferOut = false
        var wasToldMeanwhile = false

        /** Runs while the event of a transfer that is done may still come. */
        var echo: Job? = null

        val doubt = UnconfirmedRows { isDue -> synchronized(lock) { if (isDue()) dropRows() } }

        val isRefused: Boolean get() = closed.isRefusedWorkspace(place.slug)
        val isCurrent: Boolean get() = kept[place] === this && signIns.current == place.signIn

        fun dropRows() = state.update { it.copy(people = null, viewerRole = null, isPulled = false) }
    }

    /** One press. */
    private class Transferring

    private val kept = mutableMapOf<Place, Kept>()
    private var isLive = false

    init {
        scope.launch { closed.closingsTold.collect { hearWorkspaces() } }
        scope.launch { closed.workspaces.collect { hearWorkspaces() } }
    }

    private fun hearWorkspaces(): Unit = synchronized(lock) { kept.values.toList().forEach(::checkWorkspace) }

    /**
     * The workspace was refused, whoever asked: what was known or asked for before is worth nothing, and nobody is named. Also when it is open again by
     * now. Before anything else that is done with [one].
     */
    private fun checkWorkspace(one: Kept) {
        val refusedAt = closed.workspaceRefusedAt(one.place.slug)
        if (refusedAt > one.bar || (one.isRefused && !one.isShut)) {
            one.bar = refusedAt
            one.isShut = true
            endRead(one)
            one.doubt.settle()
            one.dropRows()
            one.state.update { it.copy(notice = null, handedOver = null, failure = MembersFailure.WORKSPACE_GONE) }
            stop(one)
        }
        if (!one.isShut || one.isRefused) return
        one.isShut = false
        one.state.update { it.copy(failure = null) }
        read(one)
    }

    private fun keptOf(place: Place) = kept.getOrPut(place) { Kept(place) }.also(::checkWorkspace)

    /** The people for anybody who offers or names them (the authors of a search): nobody whose account is blocked, as in the server's ordinary list. */
    fun state(place: Place): Flow<WorkspaceMembersState> = stateWithBlocked(place).map { it.withoutBlocked() }.distinctUntilChanged()

    /** With the people whose account is blocked, marked: for the screen of the members only, which can remove them. */
    fun stateWithBlocked(place: Place): StateFlow<WorkspaceMembersState> = synchronized(lock) { keptOf(place).state.asStateFlow() }

    // The screen

    /** The screen is opened anew: what an earlier visit was told is over. */
    fun start(place: Place): Unit = synchronized(lock) {
        keptOf(place).state.update { it.copy(notice = null, handedOver = null) }
    }

    /** The list came on screen; it is read, whatever is here. */
    fun show(place: Place): Unit = synchronized(lock) {
        val one = keptOf(place)
        one.screens += 1
        if (one.reading == null) read(one)
    }

    fun hide(place: Place): Unit = synchronized(lock) {
        val one = kept[place] ?: return
        one.screens = maxOf(0, one.screens - 1)
    }

    /** The reader pulls the list or presses "Try again", also during the wait of a 429. */
    fun refresh(place: Place): Unit = synchronized(lock) {
        val one = kept[place] ?: return
        checkWorkspace(one)
        // A workspace comes back with the list of its chats only.
        if (one.isRefused) return reload(place.slug)
        one.rest?.cancel()
        one.rest = null
        if (one.reading == null) read(one)
        if (one.reading != null) one.state.update { it.copy(isPulled = it.people != null) }
    }

    /** Something else says that the list may be wrong. */
    fun reread(place: Place): Unit = synchronized(lock) { kept[place]?.let { read(it, isNew = true) } }

    private fun reload(slug: String) {
        scope.launch {
            try {
                conversations.refresh(slug)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // It stays closed, and can be asked for again.
            }
        }
    }

    // What others tell

    /** A connect, before any other read: what was missed is unknown, a lost right too. */
    fun connected(): Unit = synchronized(lock) {
        isLive = true
        for (one in kept.values.toList()) {
            one.echo?.cancel()
            if (one.doubt.connected(scope, hasRows = one.state.value.people != null, isShown = one.screens > 0)) one.dropRows()
            read(one, isNew = true)
        }
    }

    fun disconnected(): Unit = synchronized(lock) { isLive = false }

    /** An event says that the reader's own role in the workspace changed. Nothing can be changed until it is known. */
    fun changed(slug: String): Unit = synchronized(lock) {
        for (one in kept.values.toList()) if (one.place.slug == slug) when {
            one.isTransferOut -> one.wasToldMeanwhile = true
            // What the transfer did to the reader's role is here already: the controls stay as they are. It is read all the same, as this may be another change.
            one.echo?.isActive == true && one.screens > 0 -> {
                one.echo?.cancel()
                read(one, isNew = true)
            }
            else -> loseRight(one)
        }
    }

    private fun loseRight(one: Kept) {
        one.state.update { it.copy(viewerRole = null) }
        read(one, isNew = true)
    }

    // Reading

    /** [isNew]: what is out says nothing any more. */
    private fun read(one: Kept, isNew: Boolean = false) {
        if (one.reading != null && !isNew) return
        endRead(one)
        // Nobody waits for it, and a later screen asks anew.
        if (one.screens == 0 || !one.isCurrent || one.isRefused) return
        if (one.rest?.isActive == true) {
            one.isWanted = true
            return
        }
        if (one.state.value.people == null) one.state.update { it.copy(failure = null) }
        val job = scope.launch(start = CoroutineStart.LAZY) { ask(one, coroutineContext.job) }
        one.reading = job
        job.start()
    }

    private fun endRead(one: Kept) {
        one.reading?.cancel()
        one.reading = null
        one.isWanted = false
        one.state.update { it.copy(isPulled = false) }
    }

    private inner class Answer(val people: List<WorkspaceMember>, val viewerRole: WorkspaceRole?) {
        /** The reader among [people], with the role of that moment: [viewerRole] is another request's. */
        val ownRow get() = people.firstOrNull { it.userId.equals(signIns.user.value, ignoreCase = true) }
    }

    private suspend fun ask(one: Kept, job: Job) = signIns.boundOr(Unit, one.place.signIn) {
        val slug = one.place.slug
        val answer = attempt {
            coroutineScope {
                val people = async { hearingWorkspace(tasks, slug) { api { workspaceListMembers(slug, IncludeBlockedWorkspaceListMembers.TRUE) } } }
                val own = async { hearingWorkspace(tasks, slug) { api { workspaceGetBySlug(slug) } } }
                Answer(people.await().map { WorkspaceMember("${it.userId}", it.name, WorkspaceRole.of(it.role), isBlocked = it.blocked == true) }, WorkspaceRole.of(own.await().role))
            }
        }
        val refusal = answer.exceptionOrNull()?.let(::ProjectRefusal)
        write {
            synchronized(lock) {
                checkWorkspace(one)
                if (one.reading !== job) return@synchronized
                one.reading = null
                one.state.update { it.copy(isPulled = false) }
                if (refusal == null) take(one, answer.getOrThrow()) else fail(one, refusal)
            }
        }
    }

    private fun take(one: Kept, answer: Answer) {
        one.doubt.settle()
        val lost = one.lostTransfers.toList()
        one.lostTransfers.clear()
        one.state.update { now ->
            // The transfer that the list shows as done, also when its answer was lost and whatever became of a later try. None any more once the list says otherwise.
            val landed = (listOfNotNull(now.handedOver, now.notice?.change as? MemberChange.Transfer) + lost)
                .firstOrNull { transfer -> answer.people.any { it.userId == transfer.userId && it.role == WorkspaceRole.OWNER } }
            val notice = now.notice?.takeUnless { isMet(it, answer, hasOwner = landed != null) }
            now.copy(people = answer.people, viewerRole = answer.viewerRole, failure = null, notice = notice, handedOver = landed.takeIf { answer.viewerRole == WorkspaceRole.ADMIN })
        }
    }

    /** The list shows what was asked for: there is nothing to say of how it came to be. [hasOwner]: one of the transfers that were asked for was done. */
    private fun isMet(notice: MemberNotice, answer: Answer, hasOwner: Boolean): Boolean {
        val person = answer.people.firstOrNull { it.userId == notice.change.userId }
        return when (val change = notice.change) {
            is MemberChange.SetRole -> person?.role == change.role
            // That they are out is the word itself when they had left before.
            is MemberChange.Remove -> person == null && notice.problem != MemberProblem.LEFT &&
                // Somebody blocked is also missing for a reader who has lost the right meanwhile.
                (change.blockedAs == null || seesBlocked(answer.ownRow?.role, change.blockedAs))
            is MemberChange.Transfer -> hasOwner
        }
    }

    private fun fail(one: Kept, refusal: ProjectRefusal) {
        refusal.waitMs?.let { wait ->
            one.rest = scope.launch {
                delay(wait)
                synchronized(lock) {
                    if (one.rest !== coroutineContext.job) return@synchronized
                    one.rest = null
                    if (one.isWanted) read(one)
                }
            }
        }
        if (one.doubt.failed(isLive)) one.dropRows()
        one.state.update { it.copy(failure = MembersFailure.FAILED) }
    }

    // Changing

    fun setRole(place: Place, userId: String, role: WorkspaceRole): Unit = change(place, userId) { viewer, person ->
        MemberChange.SetRole(person.userId, person.name, role).takeIf { canChangeRole(viewer, person.role, person.isBlocked, role) }
    }

    fun remove(place: Place, userId: String): Unit = change(place, userId) { viewer, person ->
        MemberChange.Remove(person.userId, person.name, blockedAs = person.role.takeIf { person.isBlocked }).takeIf { canRemove(viewer, person.role) }
    }

    /** Hands the workspace over. Safe to repeat after a lost answer: the server does nothing when it is done already, and says so. */
    fun transfer(place: Place, userId: String): Unit = change(place, userId) { viewer, person ->
        MemberChange.Transfer(person.userId, person.name).takeIf { canTransfer(viewer, person.role, person.isBlocked) }
    }

    /** The dialog of a transfer opens or closes. What is with the server already goes on, and its answer is told in the list. */
    fun endTransfer(place: Place): Unit = synchronized(lock) {
        val one = kept[place] ?: return
        stop(one)
        one.state.update { now -> now.copy(notice = now.notice?.takeUnless { it.change is MemberChange.Transfer }) }
    }

    /** The screen is gone, or is of another workspace. */
    fun leaveTransfers(): Unit = synchronized(lock) { kept.values.forEach(::stop) }

    private fun stop(one: Kept) {
        if (one.transfer == null) return
        one.transfer = null
        reauthentication.cancel()
    }

    private fun change(place: Place, userId: String, changeOf: (viewer: WorkspaceRole?, WorkspaceMember) -> MemberChange?): Unit = synchronized(lock) {
        val one = kept[place]?.takeIf { it.isCurrent } ?: return
        checkWorkspace(one)
        val now = one.state.value
        val self = signIns.user.value
        if (!now.canChange || self == null || self.equals(userId, ignoreCase = true)) return
        // The right as it is now, and not as it was when the menu or the question opened.
        val change = now.people?.firstOrNull { it.userId == userId }?.let { changeOf(now.viewerRole, it) } ?: return
        one.state.update { it.copy(busy = change, notice = null, handedOver = null) }
        val bar = one.bar
        if (change is MemberChange.Transfer) {
            val mine = Transferring().also { one.transfer = it }
            scope.launch { handOver(one, change, bar, mine) }
        } else {
            scope.launch { send(one, change, bar) }
        }
    }

    /** [bar]: the newest refusal of the workspace at the press. */
    private suspend fun send(one: Kept, change: MemberChange, bar: Long) = signIns.boundOr(Unit, one.place.signIn) {
        val slug = one.place.slug
        val id = UUID.fromString(change.userId)
        // Also after a wait for a token: not to a workspace that was refused since the press.
        val mayLeave: suspend () -> Boolean = { synchronized(lock) { one.isCurrent && !one.isRefused && closed.workspaceRefusedAt(slug) <= bar } }
        // Null without an answer in time. The role is null after a removal.
        val answer = withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) {
            attempt {
                hearingWorkspace(tasks, slug, { it.namesNoWorkspace() }) {
                    leaving(mayLeave) {
                        when (change) {
                            is MemberChange.SetRole -> changeApi { workspaceChangeMemberRole(slug, id, InviteCreateRequest(wireOf(change.role))) }.role
                            is MemberChange.Remove -> {
                                changeApi { workspaceRemoveMember(slug, id) }
                                null
                            }
                            is MemberChange.Transfer -> error("sent by handOver")
                        }
                    }
                }
            }
        }
        val refusal = answer?.exceptionOrNull()?.let(::ProjectRefusal)
        write {
            synchronized(lock) {
                checkWorkspace(one)
                one.state.update { it.copy(busy = null) }
                // Refused since the press: the word is of another time, and the people are read again, or will be.
                if (one.bar > bar) read(one, isNew = true)
                else if (answer?.isSuccess == true) done(one, change, answer.getOrNull()) else refused(one, change, refusal)
            }
        }
    }

    /** As [send], and once more after the reader confirmed who they are. [mine]: the press that this is for. */
    private suspend fun handOver(one: Kept, change: MemberChange.Transfer, bar: Long, mine: Transferring) = signIns.boundOr(Unit, one.place.signIn) {
        val work = this
        val slug = one.place.slug
        val id = UUID.fromString(change.userId)
        fun isWanted() = synchronized(lock) { one.isCurrent && one.transfer === mine && closed.workspaceRefusedAt(slug) <= bar }
        // Null when the reader did not confirm, or has left it.
        val answer = attempt {
            reauthentication.confirmed(
                work,
                wanted = {
                    synchronized(lock) {
                        checkWorkspace(one)
                        // Nothing was done, so this was news.
                        if (endOut(one)) loseRight(one)
                        isWanted()
                    }
                },
            ) {
                synchronized(lock) { one.isTransferOut = true }
                // The time is the request's, and not the reader's at the question.
                withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) {
                    hearingWorkspace(tasks, slug, { it.namesNoWorkspace() }) {
                        leaving({ isWanted() }) { ownershipApi { workspaceTransferOwnership(slug, id) } }
                    }
                } ?: throw SocketTimeoutException("no answer to the transfer in time")
            }
        }
        val refusal = answer.exceptionOrNull()?.let(::ProjectRefusal)
        write {
            synchronized(lock) {
                checkWorkspace(one)
                val isWaitedFor = one.transfer === mine
                if (isWaitedFor) one.transfer = null
                val wasTold = endOut(one)
                val role = answer.getOrNull()?.role
                when {
                    // As in [send].
                    one.bar > bar -> read(one, isNew = true)
                    role != null -> handedOver(one, change, role, wasTold)
                    refusal == null || refusal.wasHeld -> {
                        // Nothing came of this try, and of the lost one nobody knows yet.
                        val isUnclear = isWaitedFor && one.lostTransfers.isNotEmpty()
                        if (isUnclear) one.state.update { it.copy(notice = MemberNotice(change, MemberProblem.UNKNOWN)) }
                        if (wasTold) loseRight(one) else if (isUnclear) read(one, isNew = true)
                    }
                    else -> {
                        if (wasTold) one.state.update { it.copy(viewerRole = null) }
                        if (!refused(one, change, refusal) && wasTold) read(one, isNew = true)
                    }
                }
                // Last: until there is a word for it, this is what keeps the dialog open.
                one.state.update { it.copy(busy = null) }
            }
        }
    }

    /** Whether an event waited for the answer. */
    private fun endOut(one: Kept): Boolean {
        one.isTransferOut = false
        return one.wasToldMeanwhile.also { one.wasToldMeanwhile = false }
    }

    /** The server said it: [role] is the new owner's, and whoever gets this answer is an admin from then on, also when it was done before. */
    private fun handedOver(one: Kept, change: MemberChange.Transfer, role: String, wasTold: Boolean) {
        val self = signIns.user.value
        one.state.update { now ->
            now.copy(
                people = now.people?.map {
                    when {
                        it.userId == change.userId -> it.copy(role = WorkspaceRole.of(role))
                        it.userId.equals(self, ignoreCase = true) -> it.copy(role = WorkspaceRole.ADMIN)
                        else -> it
                    }
                },
                viewerRole = WorkspaceRole.ADMIN,
                handedOver = change,
            )
        }
        one.echo?.cancel()
        one.echo = if (wasTold) null else scope.launch { delay(ECHO_MS) }
        read(one, isNew = true)
    }

    private fun done(one: Kept, change: MemberChange, role: String?) {
        when (change) {
            is MemberChange.SetRole -> one.state.update { now -> now.copy(people = now.people?.map { if (it.userId == change.userId) it.copy(role = role?.let(WorkspaceRole::of)) else it }) }
            is MemberChange.Remove -> dropPerson(one, change.userId)
            is MemberChange.Transfer -> Unit
        }
        // What was asked for before this may not have it.
        if (one.reading != null || one.isWanted) read(one, isNew = true)
    }

    private fun dropPerson(one: Kept, userId: String) {
        one.state.update { now -> now.copy(people = now.people?.filterNot { it.userId == userId }) }
    }

    /** [refusal] is null without an answer. One read follows where the list may be wrong (then true), and never another by itself. */
    private fun refused(one: Kept, change: MemberChange, refusal: ProjectRefusal?): Boolean {
        val isUnclear = change is MemberChange.Transfer && one.lostTransfers.isNotEmpty()
        fun tell(problem: MemberProblem) = one.state.update { it.copy(notice = MemberNotice(change, problem, isUnclear)) }
        when {
            refusal == null || refusal.mayHaveLanded -> {
                if (change is MemberChange.Remove) one.lostRemovals += change.userId
                if (change is MemberChange.Transfer) one.lostTransfers += change
                tell(MemberProblem.UNKNOWN)
            }
            refusal.status == 404 && refusal.code == "workspace.member_not_found" -> {
                // The earlier try had done it, or somebody else: the person is out, as was asked.
                val isRepeat = change is MemberChange.Remove && change.userId in one.lostRemovals
                dropPerson(one, change.userId)
                if (!isRepeat) tell(MemberProblem.LEFT)
            }
            refusal.status == 403 && refusal.isOfPlace -> {
                one.state.update { it.copy(viewerRole = null) }
                tell(MemberProblem.FORBIDDEN)
            }
            refusal.status == 409 -> tell(MemberProblem.CHANGED)
            else -> {
                val isOffline = refusal.neverLeft && !refusal.wasHeld
                val isDemand = refusal.status == 403 && refusal.code == Reauthentication.REQUIRED
                tell(
                    when {
                        // What these would say of this try is not what the reader has to know.
                        isUnclear && !isDemand -> MemberProblem.UNKNOWN
                        isOffline -> MemberProblem.OFFLINE
                        refusal.waitMs != null -> MemberProblem.RATE_LIMITED
                        isDemand -> MemberProblem.NOT_CONFIRMED
                        else -> MemberProblem.FAILED
                    },
                )
                refusal.waitMs?.let { rest(one, it) }
                // The server can be reached, and its list tells what became of the lost one. Without a connection the next connect brings it.
                if (!isUnclear || isOffline) return false
            }
        }
        read(one, isNew = true)
        return true
    }

    private fun rest(one: Kept, waitMs: Long) {
        one.state.update { it.copy(isResting = true) }
        scope.launch {
            delay(waitMs)
            synchronized(lock) { one.state.update { it.copy(isResting = false) } }
        }
    }

    override suspend fun onSignOut(): Unit = synchronized(lock) {
        for (one in kept.values) {
            endRead(one)
            one.rest?.cancel()
            one.echo?.cancel()
            one.doubt.settle()
            one.state.value = WorkspaceMembersState()
        }
        kept.clear()
        reauthentication.reset()
    }

    private fun wireOf(role: WorkspaceRole) = if (role == WorkspaceRole.ADMIN) InviteCreateRequest.Role.ADMIN else InviteCreateRequest.Role.MEMBER

    /** The result of a request. What ends the work itself is thrown on. */
    private suspend fun <T> attempt(ask: suspend () -> T): Result<T> = try {
        Result.success(ask())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ended: SignInChangedException) {
        throw ended
    } catch (error: Exception) {
        Result.failure(error)
    }

    private companion object {
        /** The event of a transfer comes about when its answer does. */
        const val ECHO_MS = 10_000L
    }
}
