package app.mobile.chats

import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.Reaction
import app.mobile.data.local.encodeReactions
import app.mobile.data.local.reactions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A tap that has no answer yet: the reader puts [emoji] on a message ([on]) or takes it back. */
class ReactionToggle internal constructor(
    val channelId: String,
    val messageId: String,
    val seq: Long,
    val emoji: String,
    val on: Boolean,
    /** `SignIns.current` at the tap: it goes out in no other sign-in. */
    val signIn: Int,
) {
    /** When its request went out; null while it waits for its turn. */
    internal var sentAt: Long? = null

    /** Another change of the message was heard while the request was out: which came first is not known. */
    internal var disturbed = false

    /** The counts of its own `reaction:changed`, when that came before the answer. */
    internal var echo: List<ReactionCount>? = null

    /** The message was deleted meanwhile. */
    @Volatile
    internal var deleted = false
}

/** A message whose reactions have to be read again. */
data class ReactionDoubt(val messageId: String, val seq: Long)

/**
 * What is known of reactions beside the stored rows (UL-602), in memory. A reaction does not change a message's
 * `version`, and only a history read brings the chips, so no copy of a row can tell whether its chips are newer than
 * those heard here. Hence this lies over every row, wherever it is ([over]), and the taps without an answer over that
 * ([shown]): a refused one leaves nothing to take back.
 *
 * Answers and events race. Every request for history ([asking]) and every change takes the next moment, and a page
 * asked for before a change takes that change over its own chips (the web's rule of UL-903). Where the order cannot be
 * told, the message is read again ([nextDoubt]).
 *
 * After the server refused a channel nothing of it shows until a read has the row that was asked for after the refusal was
 * heard (UL-1077): of two answers nobody knows which one the server gave last, and hiding too much costs one read.
 *
 * Nor does a message whose own mark is not known: after a lost answer an event tells the new counts, but not whether
 * the reader is in them, and a tap on such a chip would do the opposite of what it says.
 *
 * It also decides which channels are closed (UL-1055), and [closing] tells the screens and keeps them for the next process.
 *
 * [limit]: how many messages are remembered that no screen has had, see [forgetSurplus].
 */
class ReactionLedger(private val limit: Int = 1_000, private val closing: ClosedChannels = ClosedChannels()) {
    private class Own(val at: Long, val mine: Boolean)

    /** The last word on one message. */
    private class Known(val channelId: String, var at: Long, var chips: List<Reaction>, var mineAt: Long?) {
        /** What the reader has, as far as a change said so. */
        val own = mutableMapOf<String, Own>()

        /** The emoji whose request was out: whether the count has the reader in it is not known. */
        var uncertain: String? = null

        /** The emoji whose last request has no known end, and since when. */
        var lost: String? = null
        var lostAt = 0L

        /** Which counts have the reader in them is not known: they were heard after [lost], or no copy told it. */
        var isUnknown = false

        fun found() {
            lost = null
            isUnknown = false
        }

        /** The chips with `mine` from [base] while only events told of the message: they do not say it ([mineAt]). */
        fun over(base: () -> List<Reaction>): List<Reaction> {
            if (mineAt != null) return chips
            val before = base()
            return chips.map { it.copy(mine = own[it.emoji]?.mine ?: before.has(it.emoji)) }
        }
    }

    /**
     * [at]: when the newest refusal was heard. [pagesAt]: the newest one of a page or the read mark since the channel closed, 0 without one.
     * [isRemoval]: the channel left the device, and nothing of it is on it.
     */
    private class Refusal(var at: Long, var pagesAt: Long = at, var isRemoval: Boolean = false) {
        val since = at

        /** The user was out of the channel: what is written there since is not sent by an opening. */
        var isLoss = false

        /** A read asked for later was answered. */
        var over = false

        /** After a removal: something of it is on the device all the same. */
        var hasRows = false

        /** The slug of the refused workspace that it is closed with (UL-1100): a list of that opens it, but for one that was lost ([isLoss]). */
        var workspace: String? = null

        /** The messages that have been read or written since. */
        val readBack = mutableSetOf<String>()

        /** Room has no chips of the others any more. */
        var isCleared = isRemoval
    }

    private class Doubt(val channelId: String, val seq: Long, val at: Long)

    private val lock = Any()
    private var moment = 0L

    init {
        closing.nextMoment = ::nextMoment
    }

    /** A page asked for before the last sign-in ended tells nothing. */
    private var floor = 0L

    /** By message id, the one changed last at the end. */
    private val known = LinkedHashMap<String, Known>()
    private val doubts = LinkedHashMap<String, Doubt>()

    /**
     * Those of [known] that only pages told of, the one read last at the end. They are there for pages that overlap: the
     * answer that comes last may be the older one. So the latest [limit] are enough.
     */
    private val pageOnly = LinkedHashSet<String>()

    /** By channel, in the order tapped. */
    private val queues = mutableMapOf<String, MutableList<ReactionToggle>>()
    private val refusals = closing.ids.value.associateWithTo(mutableMapOf()) { id -> Refusal(++moment).also { it.workspace = closing.placed[id] } }

    /** The refused workspaces by slug, and when the newest refusal was heard. */
    private val workspaces = closing.workspaces.value.keys.associateWithTo(mutableMapOf()) { ++moment }

    /** Of those, since when they are closed without a break; none for those of an earlier process. */
    private val workspacesSince = mutableMapOf<String, Long>()

    /** By slug, the server ids of the workspaces that were in the list of this sign-in: the row of one goes when the server's list lacks it. */
    private val workspaceIds = mutableMapOf<String, String>()

    /** Those of [workspaces], as far as they are known, and of gone ones of an earlier process that are not among them any more. The one refused last at the end. */
    private val refusedIds = LinkedHashMap(closing.refusedWorkspaceIds)

    /** Those of [workspaces] that the server's list of all workspaces lacks, and when the newest one was asked for. */
    private val gone = closing.goneWorkspaces.value.toMutableSet()
    private var workspacesListedAt = 0L

    /** The channel of each read of a history that is out, by when it was asked for. */
    private val readsOut = mutableMapOf<Long, String>()

    /** By channel, the messages that a page or a screen has had: there may be a copy that only this keeps right. */
    private val loaded = mutableMapOf<String, MutableSet<String>>()

    /** Messages whose row in Room has not got the last word yet, by when that was. */
    private val unsaved = LinkedHashMap<String, Long>()

    private val changesState = MutableStateFlow(0L)

    /** Grows with everything that [over], [shown] or [isRefused] may answer differently from now on. */
    val changes: StateFlow<Long> = changesState.asStateFlow()

    private fun <T> change(block: () -> T): T = synchronized(lock) {
        block().also {
            val closed = refusals.filterValues { !it.over }
            closing.set(
                closed.keys,
                refused = closed.filterValues { !it.isRemoval }.mapValues { (_, it) -> Closing(it.at, it.pagesAt, it.since, it.workspace) },
                stored = closed.filterValues { !it.isRemoval || it.hasRows }.keys,
                workspaces,
                closed.mapNotNull { (id, it) -> it.workspace?.let { slug -> id to slug } }.toMap(),
                gone.toSet(),
                refusedIds.toMap(),
            )
            changesState.value += 1
        }
    }

    // What shows.

    /** [row] with the last word on its chips. */
    fun over(row: MessageEntity): MessageEntity = synchronized(lock) {
        val id = row.id ?: return row
        val entry = known[id]
        val json = when {
            row.deleted || isHidden(row.channelId, id) || entry?.isUnknown == true -> null
            entry == null -> row.reactionsJson
            // Counts alone do not say which are the reader's.
            entry.mineAt == null && row.reactionsJson == null -> null
            else -> encodeReactions(entry.over(row::reactions))
        }
        if (json == row.reactionsJson) row else row.copy(reactionsJson = json)
    }

    /** The chips of [row] with the reader's taps over them. */
    fun shown(row: MessageEntity): List<Reaction> = synchronized(lock) {
        val id = row.id
        if (id == null || row.deleted || row.status != MessageStatus.SENT) return emptyList()
        loaded.getOrPut(row.channelId) { mutableSetOf() } += id
        over(row).reactions().with(queues[row.channelId].orEmpty().filter { it.messageId == id })
    }

    private fun List<Reaction>.with(taps: List<ReactionToggle>) = taps.fold(this) { chips, tap -> toggleReaction(chips, tap.emoji, tap.on) }

    /** The server refused the channel, and no read asked for later has had the message. */
    fun isHidden(channelId: String, id: String): Boolean = synchronized(lock) { refusals[channelId]?.let { id !in it.readBack } == true }

    /** The channel is closed: by the last that is known the server does not let the reader into it. */
    fun isRefused(channelId: String): Boolean = synchronized(lock) { refusals[channelId]?.over == false }

    /** When the last refusal was heard, or the channel was removed; 0 without either: an answer asked for before proves nothing. */
    fun refusedAt(channelId: String): Long = synchronized(lock) { refusals[channelId]?.at ?: 0 }

    /** A request that is no read of the history goes out now, or something was refused. */
    fun nextMoment(): Long = synchronized(lock) { ++moment }

    // The reader's taps.

    /** Puts [emoji] on the message, or takes it back if the reader has it. [shown] are its chips on screen, null if not known. */
    fun tap(channelId: String, messageId: String, seq: Long, shown: List<Reaction>?, emoji: String, signIn: Int) = change {
        // The screen may be behind: what is known here stays known.
        val isUnknown = shown == null && known[messageId]?.mineAt == null
        val entry = known.getOrPut(messageId) { Known(channelId, at = 0, chips = shown.orEmpty(), mineAt = 0) }
        pageOnly -= messageId
        if (isUnknown) entry.isUnknown = true
        entry.chips = entry.over { shown.orEmpty() }
        entry.mineAt = entry.mineAt ?: 0
        val queue = queues.getOrPut(channelId) { mutableListOf() }
        // What is not shown is not taken back.
        val visible = if (entry.isUnknown || isHidden(channelId, messageId)) emptyList() else entry.chips
        val chips = visible.with(queue.filter { it.messageId == messageId })
        queue += ReactionToggle(channelId, messageId, seq, emoji, on = !chips.has(emoji), signIn)
    }

    fun next(channelId: String): ReactionToggle? = synchronized(lock) { queues[channelId]?.firstOrNull() }

    /** The request of [toggle] goes out now; null when it was dropped meanwhile. */
    fun sending(toggle: ReactionToggle): Long? = synchronized(lock) {
        if (next(toggle.channelId) !== toggle) null else (++moment).also { toggle.sentAt = it }
    }

    /** [toggle] is over without a word on it; false when it was dropped meanwhile. */
    fun drop(toggle: ReactionToggle): Boolean = change { remove(toggle) }

    private fun remove(toggle: ReactionToggle): Boolean {
        val queue = queues[toggle.channelId] ?: return false
        if (!queue.remove(toggle)) return false
        if (queue.isEmpty()) queues -= toggle.channelId
        return true
    }

    /** Nobody can react in the channel: those behind the first one would hear the same. */
    fun dropAll(channelId: String) = change { queues -= channelId }

    /** The server took [toggle]: [answer] has all chips of the message after it. */
    fun land(toggle: ReactionToggle, answer: List<Reaction>): Unit = change {
        val sentAt = toggle.sentAt
        if (sentAt == null || !remove(toggle)) return@change
        val id = toggle.messageId
        val entry = known[id] ?: return@change
        val inOrder = !toggle.disturbed && (toggle.echo ?: answer.counts()) == answer.counts()
        val now = ++moment
        // The other chips stay as the event told them, or they would blink until the read.
        entry.chips = if (inOrder) answer else entry.chips.keeping(toggle.emoji, answer)
        entry.at = now
        entry.mineAt = now
        entry.uncertain = null
        touched(id, entry)
        if (inOrder) {
            entry.found()
            refusals[toggle.channelId]?.readBack?.add(id)
            settle(id, sentAt)
        } else {
            doubt(toggle)
        }
    }

    /** The server did not take [toggle], or nobody knows ([unclear]). False when it was dropped meanwhile. */
    fun fail(toggle: ReactionToggle, unclear: Boolean): Boolean = change {
        if (!remove(toggle)) return@change false
        if ((unclear || toggle.disturbed) && !toggle.deleted) doubt(toggle)
        if (unclear) known[toggle.messageId]?.let { entry ->
            entry.lost = toggle.emoji
            entry.lostAt = moment
        }
        true
    }

    // What the server tells.

    /** The moment a request for history goes out; [answered] follows. */
    fun asking(channelId: String): Long = synchronized(lock) { (++moment).also { readsOut[it] = channelId } }

    fun answered(askedAt: Long): Unit = synchronized(lock) { readsOut -= askedAt }

    /** `reaction:changed`, for the reader [readerId]. */
    fun apply(change: ReactionChange, readerId: String?): Unit = change {
        val id = change.messageId
        val now = ++moment
        val isOwn = change.actorId.equals(readerId, ignoreCase = true)
        val entry = known[id] ?: Known(change.channelId, at = 0, chips = emptyList(), mineAt = null)
        val held = entry.chips
        if (isOwn) entry.own[change.emoji] = Own(now, change.actorReacted)
        var chips = change.counts.map { chip ->
            Reaction(chip.emoji, chip.count, mine = if (isOwn && chip.emoji == change.emoji) change.actorReacted else held.has(chip.emoji))
        }
        if (isOwn && change.emoji == entry.lost) entry.found() else if (entry.lost != null) entry.isUnknown = true
        entry.uncertain = null
        queues[change.channelId]?.firstOrNull()?.takeIf { it.messageId == id && it.sentAt != null }?.let { sent ->
            val isSame = isOwn && change.emoji == sent.emoji
            if (isSame && change.actorReacted == sent.on) sent.echo = change.counts else sent.disturbed = true
            if (!isSame) {
                entry.uncertain = sent.emoji
                chips = chips.keeping(sent.emoji, held)
            }
        }
        entry.chips = chips
        entry.at = now
        touched(id, entry)
    }

    /** [rows] are the server's copies in a history page of the channel, asked for at [askedAt]. */
    fun take(channelId: String, rows: List<MessageEntity>, askedAt: Long): Unit = change {
        loaded.getOrPut(channelId) { mutableSetOf() } += rows.mapNotNull { it.id }
        val refusal = refusals[channelId]
        if (askedAt <= floor || askedAt <= (refusal?.at ?: 0)) return@change
        closing.forgetUnlisted(channelId, askedAt)
        if (refusal?.over == false) {
            refusal.over = true
            closing.noteLetIn(channelId, isReturn = refusal.isLoss)
        }
        for (row in rows) {
            val id = row.id ?: continue
            refusal?.readBack?.add(id)
            settle(id, askedAt)
            if (id !in known) {
                if (row.deleted) continue
                known[id] = Known(channelId, at = 0, chips = emptyList(), mineAt = null)
                pageOnly += id
            }
            val entry = known.getValue(id)
            val mineAt = entry.mineAt
            if (entry.lostAt < askedAt) entry.found()
            if (entry.at <= askedAt) {
                entry.at = askedAt
                entry.chips = row.reactions()
                entry.uncertain = null
            } else if (mineAt == null || mineAt <= askedAt) {
                val page = row.reactions()
                entry.chips = entry.chips.map { chip -> chip.copy(mine = entry.own[chip.emoji]?.takeIf { it.at > askedAt }?.mine ?: page.has(chip.emoji)) }
                entry.uncertain?.let { entry.chips = entry.chips.keeping(it, page) }
            } else {
                continue
            }
            entry.mineAt = askedAt
            // Its row in Room is not cleared after a refusal, see [hidden], and a change that was heard has to get there also when the page is of a window.
            if (refusal != null || id !in pageOnly) unsaved[id] = ++moment
            if (pageOnly.remove(id)) pageOnly += id
        }
        val oldestRead = readsOut.keys.minOrNull() ?: Long.MAX_VALUE
        while (pageOnly.size > limit) {
            val oldest = pageOnly.first()
            if (oldest in unsaved || known.getValue(oldest).at > oldestRead) break
            pageOnly -= oldest
            known -= oldest
        }
    }

    /** A message that is written now has nothing that a read would tell, also while the read that opens the channel is out. */
    fun noteNew(channelId: String, messageId: String) {
        val refusal = synchronized(lock) { refusals[channelId]?.also { it.readBack += messageId } } ?: return
        // Something of it is on the device again: the next process has to know.
        if (refusal.isRemoval && !refusal.over) change { refusal.isRemoval = false }
    }

    /** Something unsent is in the channel. If it was removed, the next process has to know that it is closed; it is no reason to ask about it. */
    fun noteStored(channelId: String) {
        val refusal = synchronized(lock) { refusals[channelId.lowercase()] } ?: return
        if (refusal.isRemoval && !refusal.over) change { refusal.hasRows = true }
    }

    /** For good: what waits for it is not sent, and what is out has nobody to tell. */
    fun noteDeleted(channelId: String, messageId: String) {
        synchronized(lock) {
            queues[channelId]?.let { queue ->
                queue.removeAll { it.messageId == messageId && it.sentAt == null }
                queue.forEach { if (it.messageId == messageId) it.deleted = true }
                if (queue.isEmpty()) queues -= channelId
            }
            known -= messageId
            pageOnly -= messageId
            doubts -= messageId
            unsaved -= messageId
        }
    }

    /**
     * The server refused [ask] because of the channel, and that is heard now. A page that was asked for later may have been let in:
     * the refusal counts all the same. False when the channel was closed already: only a read asked for from now on opens it.
     * [heardAt]: it was heard then, see [noteUnlisted], and what was asked for since is newer.
     */
    fun refuse(channelId: String, ask: ChannelAsk, heardAt: Long? = null): Boolean = change {
        closing.noteRefused(channelId, ask)
        val at = heardAt ?: ++moment
        val isOfPages = ask == ChannelAsk.Page || ask == ChannelAsk.Mark
        val known = refusals[channelId]?.takeIf { !it.over }
        if (known != null) {
            known.at = maxOf(known.at, at)
            if (isOfPages) known.pagesAt = maxOf(known.pagesAt, at) else if (known.isRemoval) known.pagesAt = 0
            // A page asked for between the removal and this may still bring rows: the next process has to know.
            known.isRemoval = false
            return@change false
        }
        // Its page was let in while the workspace is refused, and this may be the word on that again.
        val slug = refusals[channelId]?.workspace?.takeIf { it in workspaces }
        forgetChannel(channelId)
        refusals[channelId] = Refusal(at, pagesAt = if (isOfPages) at else 0).also { it.workspace = slug }
        true
    }

    /**
     * The server refused the whole workspace [slug], and that is heard now (UL-1100): it closes with [channelIds], all that are known
     * to be in it. Those that are closed by themselves already are opened by its next list as well: that is the newer word. Not
     * those that were lost. Returns the ones that were open. [serverId]: its id, by which a push names it.
     */
    fun refuseWorkspace(slug: String, channelIds: Collection<String>, serverId: String? = null): List<String> = change {
        val id = serverId ?: workspaceIds[slug] ?: refusedIds[slug]
        refusedIds -= slug
        if (id != null) refusedIds[slug] = id
        workspaces[slug] = ++moment
        workspacesSince.getOrPut(slug) { moment }
        channelIds.distinct().filter { closeWith(slug, it, moment) }
    }

    private fun closeWith(slug: String, channelId: String, at: Long): Boolean {
        closing.noteRefused(channelId, ChannelAsk.Press)
        val known = refusals[channelId]?.takeIf { !it.over }
        if (known != null) {
            known.at = maxOf(known.at, at)
            // One that was removed may have a row again, by a list: the next process has to know that it is closed.
            known.hasRows = true
            known.workspace = slug
            return false
        }
        forgetChannel(channelId)
        refusals[channelId] = Refusal(at, pagesAt = 0).also { it.workspace = slug }
        return true
    }

    /**
     * A whole list of the workspace [slug], asked for at [askedAt], has [channelIds]. After a refusal it opens the workspace and those of
     * them that were closed with it; what it lacks is a closed channel as any other from then on. An older one opens nothing, and
     * what it brings is closed too, but for what a page asked for later has let in.
     */
    fun listed(slug: String, channelIds: Collection<String>, askedAt: Long) {
        // Under the lock of the change: a look before a send is in no write of the sign-in, and a list may open it meanwhile.
        synchronized(lock) {
            val heardAt = workspaces[slug] ?: return forgetGone(setOf(slug))
            listedLocked(slug, channelIds, askedAt, heardAt)
        }
    }

    private fun listedLocked(slug: String, channelIds: Collection<String>, askedAt: Long, heardAt: Long) {
        change {
            if (askedAt <= heardAt) {
                // It may bring back the row of one that was removed, see [closeWith].
                channelIds.mapNotNull { refusals[it] }.filter { !it.over }.forEach {
                    it.hasRows = true
                    it.workspace = slug
                }
                channelIds.filter { id -> refusals[id].let { it == null || it.over && it.at < heardAt } }.forEach { closeWith(slug, it, heardAt) }
                return@change
            }
            workspaces -= slug
            workspacesSince -= slug
            refusedIds -= slug
            gone -= slug
            for ((id, refusal) in refusals.filterValues { it.workspace == slug && !it.over }) {
                refusal.workspace = null
                if (id !in channelIds || askedAt <= refusal.at || refusal.isLoss) continue
                refusal.over = true
                closing.noteLetIn(id)
            }
        }
    }

    /**
     * The server refused [ask] because of the channel, of which Room has nothing: that waits for a list, see [ClosedChannels.noteListed].
     * False when a page of it is out or has come since it was last forgotten: it may be on its way to a screen or to Room, so [refuse] it.
     */
    fun noteUnlisted(channelId: String, ask: ChannelAsk, tasksAt: Long): Boolean = synchronized(lock) {
        if (channelId in loaded || channelId in readsOut.values) return false
        closing.noteUnlisted(channelId, ClosedChannels.Unlisted(ask, at = ++moment, tasksAt))
        true
    }

    /** The channels of which a page has come, or is out. */
    fun read(): Set<String> = synchronized(lock) { loaded.keys + readsOut.values }

    /**
     * Those of [channelIds], of which nobody knows the workspace, that have not been closed since [slug] is, or since any workspace: a page that
     * was let in after that speaks for the channel, also when the workspace is refused again.
     */
    fun unasked(channelIds: Collection<String>, slug: String?): List<String> = synchronized(lock) {
        val since = if (slug == null) workspacesSince.values.maxOrNull() ?: 0 else workspacesSince[slug] ?: 0
        channelIds.filter { id -> refusals[id].let { it == null || it.over && it.at < since } }
    }

    /** The server's list of all workspaces has [slugs], asked for at [askedAt]: a refused one that it lacks is not asked about until a newer one has it. */
    fun workspacesListed(slugs: Set<String>, askedAt: Long) {
        synchronized(lock) {
            if (askedAt < workspacesListedAt) return
            forgetGone(slugs)
            if (workspaces.isEmpty()) return
        }
        change {
            workspacesListedAt = askedAt
            gone -= slugs
            gone += workspaces.filter { (slug, heardAt) -> slug !in slugs && askedAt > heardAt }.keys
        }
    }

    /** Of an earlier process, which left nothing but the id: whatever the server lists in this one is newer. */
    private fun forgetGone(slugs: Set<String>) {
        val back = refusedIds.keys.filter { it in slugs && it !in workspaces }
        if (back.isNotEmpty()) change { refusedIds -= back.toSet() }
    }

    /** The server ids of workspaces, by slug, while their rows are still there. */
    fun noteWorkspaceIds(ids: Map<String, String>): Unit = synchronized(lock) {
        workspaceIds += ids
        val news = ids.filter { (slug, id) -> slug in workspaces && refusedIds[slug] != id }
        if (news.isNotEmpty()) change { refusedIds += news }
    }

    /** Refused channels whose chips Room may still have, with the moment for [cleared]. */
    fun uncleared(): Map<String, Long> = synchronized(lock) { refusals.filterValues { !it.isCleared }.mapValues { it.value.at } }

    /** Those of [messageIds] that nobody has read since the channel was refused, also when another page of it was. */
    fun hidden(channelId: String, messageIds: List<String>): List<String> = synchronized(lock) { messageIds.filter { isHidden(channelId, it) } }

    fun cleared(channelId: String, at: Long): Unit = synchronized(lock) { refusals[channelId]?.takeIf { it.at == at }?.isCleared = true }

    // Messages to read again.

    private fun doubt(toggle: ReactionToggle) {
        doubts[toggle.messageId] = Doubt(toggle.channelId, toggle.seq, ++moment)
    }

    /** Not while a tap of the message waits: its answer may tell enough. */
    fun nextDoubt(channelId: String): ReactionDoubt? = synchronized(lock) {
        val waiting = queues[channelId].orEmpty().map { it.messageId }
        doubts.entries.firstOrNull { (id, doubt) -> doubt.channelId == channelId && id !in waiting }?.let { (id, doubt) -> ReactionDoubt(id, doubt.seq) }
    }

    /** A read asked for at [askedAt] answers what was doubted before it. */
    private fun settle(messageId: String, askedAt: Long) {
        if ((doubts[messageId] ?: return).at < askedAt) doubts -= messageId
    }

    /** It is not asked for any more: no page has it, or somebody else reads the channel again. */
    fun forgetDoubt(messageId: String): Unit = synchronized(lock) { doubts -= messageId }

    // The rows in Room.

    private fun touched(id: String, entry: Known) {
        known -= id
        known[id] = entry
        pageOnly -= id
        unsaved[id] = moment
    }

    /** Messages whose row is to get the last word, with the moment for [saved]. */
    fun unsaved(): Map<String, Long> = synchronized(lock) { unsaved.toMap() }

    fun saved(messageId: String, at: Long): Unit = synchronized(lock) { if (unsaved[messageId] == at) unsaved -= messageId }

    /**
     * Forgets the messages heard of longest ago when there are too many that nobody has loaded: their rows, if any, are
     * right in Room. Never one that a tap or a doubt is about, that Room has not got, or that changed after a page on
     * its way was asked for: that page would win.
     */
    fun forgetSurplus(): Unit = synchronized(lock) {
        if (known.size <= limit) return
        val unloaded = known.filter { (id, entry) -> loaded[entry.channelId]?.contains(id) != true }
        if (unloaded.size <= limit) return
        val needed = queues.values.flatten().mapTo(mutableSetOf()) { it.messageId } + doubts.keys + unsaved.keys
        val oldestRead = readsOut.keys.minOrNull() ?: Long.MAX_VALUE
        unloaded.entries.filter { (id, entry) -> id !in needed && entry.at < oldestRead }
            .take(unloaded.size - limit * 9 / 10)
            .forEach { known -= it.key }
    }

    // The end.

    private fun forgetChannel(channelId: String) {
        queues -= channelId
        val ids = known.filterValues { it.channelId == channelId }.keys.toSet()
        known -= ids
        pageOnly -= ids
        unsaved -= ids
        doubts.values.removeAll { it.channelId == channelId }
        refusals -= channelId
        loaded -= channelId
    }

    /**
     * The channel left the device: what waits is never sent, late answers change nothing, and it is closed until a read asked
     * for from now on works. Not [isDeleted]: Room failed, and its rows may still be there.
     */
    fun forget(channelIds: Collection<String>, isDeleted: Boolean = true) = change {
        for (id in channelIds.map { it.lowercase() }) {
            forgetChannel(id)
            refusals[id] = Refusal(++moment, isRemoval = isDeleted).also { it.isLoss = true }
        }
        closing.forgetTries(channelIds.map { it.lowercase() })
    }

    /** The session is over: `mine` is of its reader. [keepsClosed]: the rows of its channels are still in Room. */
    fun clear(keepsClosed: Boolean = false) = change {
        floor = ++moment
        for (all in listOf(known, doubts, queues, unsaved, loaded)) all.clear()
        pageOnly.clear()
        workspaceIds.clear()
        if (!keepsClosed) {
            refusals.clear()
            workspaces.clear()
            workspacesSince.clear()
            gone.clear()
            refusedIds.clear()
        }
        closing.forgetTries(null)
    }
}
