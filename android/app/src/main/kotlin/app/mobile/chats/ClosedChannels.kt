package app.mobile.chats

import android.content.Context
import app.mobile.auth.PreferencesSecretFile
import app.mobile.auth.SecretFile
import app.mobile.auth.SignedIn
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import retrofit2.HttpException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Whether a channel may show. */
enum class ChannelClosure {
    OPEN,

    /** The server refused it, and that may pass: the reader can try again. */
    REFUSED,

    /** It was removed from the device, and no list has it since: the loss is certain. */
    LOST,
}

/** Which request the server refused because of the channel (UL-1077). */
sealed interface ChannelAsk {
    /** A read of the messages. */
    data object Page : ChannelAsk

    /** The read mark, which goes out by itself again, as a page does. */
    data object Mark : ChannelAsk

    /** Something the reader did: nobody repeats it. */
    data object Press : ChannelAsk

    /** A part of the channel that is read beside its messages, see [ClosedChannels.mayAsk]. */
    data class Part(private val name: String) : ChannelAsk

    companion object {
        val PINS = Part("pins")
        val SAVED = Part("saved")
        val NAMES = Part("names")
        val RIGHTS = Part("rights")
        val MEMBERS = Part("members")
        val INVITATIONS = Part("invitations")
        val PARTICIPANTS = Part("participants")

        fun thread(rootId: String) = Part("thread ${rootId.lowercase()}")
    }
}

/**
 * A closed channel: when its newest refusal was heard, when the newest one of a page or the read mark was (0: none since it closed), and since when it is closed.
 * [workspace]: the slug of the refused workspace that it is closed with (UL-1100). A list of that opens it, and nobody asks about it alone.
 */
data class Closing(val at: Long, val pagesAt: Long, val since: Long = at, val workspace: String? = null)

/**
 * The channels of which nothing shows (UL-1055), by id in lower case: the server refused the reader, or they were removed. Each opens
 * again with a read of its messages that was asked for after that, see [ReactionLedger], the only one that changes this.
 *
 * So are the [workspaces] that the server refused, with all their channels (UL-1100): a whole list of the workspace that was asked
 * for after the last refusal was heard opens it and the channels it names.
 *
 * [file] keeps those that may have something in Room for the next process; null: they end with the process.
 */
@Singleton
class ClosedChannels(private val file: SecretFile? = null) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(PreferencesSecretFile(context, "channels", file = "closed_channels"))

    /** On the disk, and what should be there. */
    private var written: Set<String> = file?.read()?.decodeToString()?.split('\n').orEmpty().filterTo(mutableSetOf()) { it.isNotEmpty() }
    private var stored = written

    /** Channels that are closed with their workspace, by id, as the last process left them. */
    internal val placed: Map<String, String> = written.filter { WORKSPACE in it }.associate { it.substringBefore(WORKSPACE) to it.substringAfter(WORKSPACE) } - ""
    @Volatile
    private var withWorkspace = placed
    private val writtenWorkspaces = written.filter { it.startsWith(WORKSPACE) && WORKSPACE !in it.substring(1) }.mapTo(mutableSetOf()) { it.substring(1) }

    /** By slug, the server ids of the refused workspaces: a push names no slug, and Room forgets a workspace that the server's list lacks. */
    @Volatile
    internal var refusedWorkspaceIds: Map<String, String> =
        written.filter { it.startsWith(WORKSPACE) && WORKSPACE in it.substring(1) }.associate { it.substring(1).substringBefore(WORKSPACE) to it.substringAfterLast(WORKSPACE) }
        private set
    private val workspacesState = MutableStateFlow((writtenWorkspaces + placed.values).associateWith { 0L })
    private val goneState = MutableStateFlow(placed.values.toSet() - writtenWorkspaces)

    /** Those of [workspaces] that the server's list of all workspaces lacks: nobody asks about them until it has them again, and the file has only their channels and their server id. */
    val goneWorkspaces: StateFlow<Set<String>> = goneState.asStateFlow()

    /** The refused workspaces by slug, and when their newest refusal was heard: nothing of them shows. */
    val workspaces: StateFlow<Map<String, Long>> = workspacesState.asStateFlow()
    private val idsState = MutableStateFlow(written.mapTo(mutableSetOf()) { it.substringBefore(WORKSPACE) } - "")
    val ids: StateFlow<Set<String>> = idsState.asStateFlow()

    private val closingsState = MutableStateFlow(idsState.value.associateWith { Closing(at = 0, pagesAt = 0, workspace = placed[it]) })

    /** Those of [ids] that the server refused: they are asked about, and again when a refusal is heard meanwhile. */
    val closings: StateFlow<Map<String, Closing>> = closingsState.asStateFlow()

    /** [ids], [closings] and what [workspaceOf] says, of one moment: read one after the other, they may lie on both sides of a refusal. */
    class Snapshot(val ids: Set<String>, val closings: Map<String, Closing>, val withWorkspace: Map<String, String>)

    @Synchronized
    fun snapshot() = Snapshot(idsState.value, closingsState.value, withWorkspace)

    /** Let in while [set] has not been told yet, see [openings]. */
    private val letIn = mutableSetOf<String>()
    private var openingsCounted = 0L
    private val openingsState = MutableStateFlow<Map<String, Long>>(emptyMap())

    /**
     * By channel, the number of its last opening in this sign-in: a page was let in after a refusal, and [ids] lacks it by then. Not the return
     * after a loss. A number and not the difference of two [ids]: a channel that closes and opens before anybody looks has none.
     */
    val openings: StateFlow<Map<String, Long>> = openingsState.asStateFlow()

    /** The ids of [closings]. */
    val refused: Set<String> get() = closingsState.value.keys

    /** How often a part was refused with the whole channel although a page was let in right after. */
    private class Tries {
        var contradicted = 0
        var isRefused = false

        /**
         * New tries were given while a request may have been out: its refusal, heard or not, was of a try before them. So once it is
         * counted no more than this many are used up. Null once a request has begun since.
         */
        var cap: Int? = null
    }

    /** By channel and part. */
    private val tries = mutableMapOf<String, MutableMap<ChannelAsk.Part, Tries>>()

    /** Channels of which a page was refused since they were last open. */
    private val pagesRefused = mutableSetOf<String>()
    /** By channel, the number of its newest refusal, of all that were heard. */
    private val refusalNumbers = ConcurrentHashMap<String, Long>()
    private var refusalsHeard = 0L

    /**
     * Another number than before: the channel was refused meanwhile, also when it is open again and nobody saw it closed. 0: never.
     * Waits for no lock: some are held while the disk is written, and this is asked at a press of a key.
     */
    fun lastRefusal(channelId: String): Long = refusalNumbers[channelId.lowercase()] ?: 0

    /** [at]: when it was heard, a moment of the [ReactionLedger]. [tasksAt]: the same of the `TaskPlaques`, which count for themselves. */
    internal class Unlisted(val ask: ChannelAsk, val at: Long, val tasksAt: Long)

    /** Refused channels of which nothing is here, by when that was heard: a list that was asked for before may still name them. */
    private val unlisted = mutableMapOf<String, Unlisted>()

    /** The moments of the [ReactionLedger] that this belongs to. */
    internal var nextMoment: () -> Long = { 0 }

    /** The channel is here now, for whoever is in a write of the sign-in already: it closes as of when the refusal was heard. */
    internal var onRefusedInWrite: (channelId: String, refusal: Unlisted) -> Unit = { _, _ -> }
    private val renewalsState = MutableStateFlow(0L)

    /** Grows when a part that was given up may be asked for again. */
    val renewals: StateFlow<Long> = renewalsState.asStateFlow()

    /** Where a refusal goes: the repository of the messages, which closes the channel. */
    internal var onRefused: suspend (channelId: String, ask: ChannelAsk, signIn: Int, onlyIfHere: Boolean) -> Unit = { _, _, _, _ -> }

    /**
     * The server refused [ask] because of the channel, in [signIn]: nothing of it shows until a page asked for from now on is let in,
     * whoever asked and whatever has become of their screen. [onlyIfHere]: the channel may be none of those on the device, and is no news then.
     */
    suspend fun refuse(channelId: String, ask: ChannelAsk, signIn: Int, onlyIfHere: Boolean = false) = onRefused(channelId, ask, signIn, onlyIfHere)

    /** [request] for [ask] of the channel: a refusal of the channel is told, and thrown on. [isWhole]: with its answer all of the part is there. */
    internal suspend fun <T> SignedIn.telling(
        channelId: String, ask: ChannelAsk, isWhole: Boolean = true, isRefusal: (HttpException) -> Boolean = HttpException::isChannelRefusal, request: suspend () -> T,
    ): T {
        val begun = if (ask is ChannelAsk.Part) begin(channelId, ask) else 0
        val answer = try {
            request()
        } catch (error: HttpException) {
            if (isRefusal(error)) refuse(channelId, ask, signIn)
            throw error
        }
        if (isWhole && ask is ChannelAsk.Part) noteAnswered(channelId, ask, begun)
        return answer
    }

    /**
     * Whether [part] may be asked for now: the channel is open, and the part was not refused with it [REFUSED_TRIES] times while
     * pages were let in. Each such refusal closes the channel for one read, so without an end a part that is refused for good
     * would close it with every connect. New tries come with [renew], and with a page that was refused and is let in again.
     */
    @Synchronized
    fun mayAsk(channelId: String, part: ChannelAsk.Part): Boolean =
        channelId !in this && (tries[channelId.lowercase()]?.get(part)?.contradicted ?: 0) < REFUSED_TRIES

    /** Nobody asks for [part] any more although the channel is open. */
    @Synchronized
    fun isGivenUp(channelId: String, part: ChannelAsk.Part): Boolean = channelId !in this && !mayAsk(channelId, part)

    /** A request for [part] goes out now; the result is for [noteAnswered]. */
    @Synchronized
    fun begin(channelId: String, part: ChannelAsk.Part): Long {
        val id = channelId.lowercase()
        tries[id]?.get(part)?.cap = null
        return refusalNumbers[id] ?: 0
    }

    /** [part] was let in, asked for at [begun]. Nothing when the channel was refused since, also when it is open again: the answer is older. */
    @Synchronized
    fun noteAnswered(channelId: String, part: ChannelAsk.Part, begun: Long) {
        val id = channelId.lowercase()
        if (id !in ids.value && (refusalNumbers[id] ?: 0) == begun) tries[id]?.remove(part)
    }

    /**
     * New tries for [part], or for all parts: after a visit or the reader's own wish all of them, after an event about the channel or the
     * part ([isEvent]) one, since a busy thread that is refused for good would close the channel three times with each reply.
     * Never after a connect or a resume.
     */
    @Synchronized
    fun renew(channelId: String, part: ChannelAsk.Part? = null, isEvent: Boolean = false) {
        val limit = if (isEvent) REFUSED_TRIES - 1 else 0
        val all = tries[channelId.lowercase()] ?: return
        val renewed = if (part == null) all.values.toList() else listOfNotNull(all[part])
        renewed.forEach { it.cap = minOf(it.cap ?: limit, limit) }
        if (renewed.none { it.contradicted > limit }) return
        renewed.forEach { it.contradicted = minOf(it.contradicted, limit) }
        renewalsState.update { it + 1 }
    }

    /** Under the lock of the ledger, as the next two. */
    @Synchronized
    internal fun noteRefused(channelId: String, ask: ChannelAsk) {
        refusalNumbers[channelId] = ++refusalsHeard
        unlisted -= channelId
        when (ask) {
            ChannelAsk.Page -> pagesRefused += channelId
            is ChannelAsk.Part -> tries.getOrPut(channelId) { mutableMapOf() }.getOrPut(ask) { Tries() }.isRefused = true
            ChannelAsk.Mark, ChannelAsk.Press -> Unit
        }
    }

    /** A page asked for after the last refusal was let in. [isReturn]: the channel was lost. */
    @Synchronized
    internal fun noteLetIn(channelId: String, isReturn: Boolean = false) {
        if (!isReturn) letIn += channelId
        // The whole channel was refused: the parts were right.
        if (pagesRefused.remove(channelId)) {
            tries -= channelId
            return
        }
        tries[channelId]?.values?.filter { it.isRefused }?.forEach {
            it.isRefused = false
            it.contradicted = minOf(it.contradicted + 1, it.cap ?: Int.MAX_VALUE)
            it.cap = null
        }
    }

    /** Null: of all channels. */
    @Synchronized
    internal fun forgetTries(channelIds: Collection<String>?) {
        if (channelIds == null) {
            tries.clear()
            pagesRefused.clear()
            unlisted.clear()
            letIn.clear()
            openingsState.value = emptyMap()
        } else {
            tries -= channelIds.toSet()
            pagesRefused -= channelIds.toSet()
            unlisted -= channelIds.toSet()
        }
    }

    /** The channel was refused, and nothing of it is on the device. Under the lock of the ledger. */
    @Synchronized
    internal fun noteUnlisted(channelId: String, refusal: Unlisted) {
        unlisted[channelId] = refusal
    }

    /** A page asked for at [askedAt] was let in: a refusal from before that is over. Under the lock of the ledger. */
    @Synchronized
    internal fun forgetUnlisted(channelId: String, askedAt: Long) {
        if ((unlisted[channelId] ?: return).at < askedAt) unlisted -= channelId
    }

    /**
     * A list that was asked for at [askedAt] is stored now, or a conversation that was made or found, in the same write of the sign-in:
     * those of its [channelIds] that were refused since close before they show. An answer that was asked for later is news of its own.
     */
    internal fun noteListed(channelIds: List<String>, askedAt: Long) {
        val refused = synchronized(this) { channelIds.mapNotNull { id -> unlisted.remove(id.lowercase())?.takeIf { it.at > askedAt }?.let { id to it } } }
        for ((id, refusal) in refused) onRefusedInWrite(id, refusal)
    }

    /** Where a list of a workspace goes, see [ReactionLedger.listed]. */
    internal var onWorkspaceListed: (slug: String, channelIds: List<String>, askedAt: Long) -> Unit = { _, _, _ -> }

    /** By slug, how often a workspace was closed in this process. Not how often it was refused while it was closed. */
    @Volatile
    var workspaceClosings = emptyMap<String, Int>()
        private set

    fun closingsOf(slug: String): Int = workspaceClosings[slug] ?: 0

    private val closingsToldState = MutableStateFlow(workspaceClosings)

    /**
     * [workspaceClosings] as news, told after [workspaces]: a workspace that was closed and opened before anybody looked is the same as before
     * there, and another one here.
     */
    val closingsTold: StateFlow<Map<String, Int>> = closingsToldState.asStateFlow()

    /** By slug, when the newest refusal of a workspace was heard in this process, open again or not. */
    @Volatile
    private var workspacesRefusedAt = emptyMap<String, Long>()

    fun workspaceRefusedAt(slug: String): Long = workspacesRefusedAt[slug] ?: 0

    /** An answer to what was asked at [askedAt], by [nextMoment], may be older than a refusal of the workspace: it says nothing, and what it was for is asked once more. */
    fun isOutdated(slug: String, askedAt: Long): Boolean = workspaceRefusedAt(slug) > askedAt

    /** The slug of the refused workspace that the channel is closed with, also when it was lost before: a list of that tells of it, and nobody asks about it alone. */
    fun workspaceOf(channelId: String): String? = withWorkspace[channelId.lowercase()]

    /** Where the server's list of all workspaces goes, asked for at a moment of the [ReactionLedger]. */
    internal var onWorkspaces: (slugs: Set<String>, askedAt: Long) -> Unit = { _, _ -> }

    /** Where the ids of the stored workspaces go before their rows do, by slug. */
    internal var onWorkspaceIds: (ids: Map<String, String>) -> Unit = {}

    fun isRefusedWorkspace(slug: String?): Boolean = slug in workspaces.value

    /**
     * By the server's id [id], as a push names it. Also of a workspace that was gone when an earlier process ended: that is not in [workspaces],
     * and ends with the first list that has it. Not of one whose id nobody knew.
     */
    fun isRefusedWorkspaceId(id: String): Boolean = refusedSlugOf(id) != null

    /** The slug that goes with the server's id [id] of a refused workspace, see [isRefusedWorkspaceId]. */
    fun refusedSlugOf(id: String?): String? = id?.lowercase()?.let { wanted -> refusedWorkspaceIds.entries.firstOrNull { it.value == wanted }?.key }

    /** [id] is certainly none of the refused ones: the ids of all of them are known. */
    fun isOtherWorkspaceId(id: String): Boolean = !isRefusedWorkspaceId(id) && refusedWorkspaceIds.keys.containsAll(workspaces.value.keys)

    /** Whether a list of [slug] that was asked for at [askedAt] is newer than the last refusal. */
    internal fun opensWorkspace(slug: String, askedAt: Long): Boolean = askedAt > (workspaces.value[slug] ?: return true)

    private val pressesFlow = MutableSharedFlow<String>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The reader asks to try again: `RealtimeSync` reads the channel. */
    val presses: SharedFlow<String> = pressesFlow

    /** Not [isAsked]: the app came to the front, which gives the parts no new tries. */
    fun retry(channelId: String, isAsked: Boolean = true) {
        if (isAsked) renew(channelId)
        pressesFlow.tryEmit(channelId)
    }

    /** By id in lower case, those that a press is asking about now. */
    val asking = MutableStateFlow<Set<String>>(emptySet())

    /** Under the lock of the ledger. [stored]: those of which something may be on the device in the next process. */
    @Synchronized
    internal fun set(ids: Set<String>, refused: Map<String, Closing>, stored: Set<String>, workspaces: Map<String, Long> = emptyMap(), withWorkspace: Map<String, String> = emptyMap(), gone: Set<String> = emptySet(), workspaceIds: Map<String, String> = emptyMap()) {
        refusedWorkspaceIds = workspaceIds
        this.withWorkspace = withWorkspace
        goneState.value = gone
        for (slug in workspaces.keys - workspacesState.value.keys) workspaceClosings += slug to closingsOf(slug) + 1
        workspacesRefusedAt += workspaces
        workspacesState.value = workspaces.toMap()
        closingsToldState.value = workspaceClosings
        closingsState.value = refused.toMap()
        if (idsState.value != ids) idsState.value = ids.toSet()
        // After [ids]: whoever hears of it finds the channel open.
        if (letIn.isNotEmpty()) {
            openingsState.update { all -> all + letIn.associateWith { ++openingsCounted } }
            letIn.clear()
        }
        this.stored = stored.mapTo(mutableSetOf()) { id -> withWorkspace[id]?.let { id + WORKSPACE + it } ?: id } + (workspaces.keys - gone).map { WORKSPACE + it } +
            workspaceIds.entries.toList().takeLast(IDS_KEPT).map { (slug, id) -> WORKSPACE + slug + WORKSPACE + id }
        write()
    }

    /** A write that failed is tried again with the next change, and by the loop that asks about these channels. */
    @Synchronized
    internal fun write() {
        if (written == stored) return
        if (file?.write(if (stored.isEmpty()) null else stored.joinToString("\n").toByteArray()) != false) written = stored
    }

    operator fun contains(channelId: String): Boolean = channelId.lowercase() in ids.value

    fun observe(channelId: String, lost: Flow<Boolean>): Flow<ChannelClosure> = combine(ids, lost) { ids, isLost ->
        if (channelId.lowercase() !in ids) ChannelClosure.OPEN else if (isLost) ChannelClosure.LOST else ChannelClosure.REFUSED
    }.distinctUntilChanged()

    companion object {
        /** See [mayAsk]. */
        const val REFUSED_TRIES = 3

        /** Of the refused workspaces, the last so many keep their server id in the file: one that the user has left for good would stay in it for ever. */
        const val IDS_KEPT = 50

        /** In the file: "id", "id@slug" for one that is closed with its workspace, "@slug", and "@slug@server id", which alone closes nothing but the pushes. Neither an id nor a slug has it. */
        private const val WORKSPACE = "@"
    }
}
