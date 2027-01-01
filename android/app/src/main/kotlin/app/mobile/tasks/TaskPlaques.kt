package app.mobile.tasks

import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.MessageTask
import app.mobile.data.local.encodeTasks
import app.mobile.data.local.tasks
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

/** The message a task is made from. */
data class MessageRef(val channelId: String, val messageId: String)

val MessageTask.statusKind: TaskStatusKind get() = TaskStatusKind.of(status)
val MessageTask.route: TaskRoute get() = TaskRoute.of(projectKey, key)
val MessageTask.number: Int get() = key.substringAfterLast('-').toIntOrNull() ?: Int.MAX_VALUE

private fun TaskItem.asPlaque() = MessageTask(key.uppercase(), key.substringBeforeLast('-').uppercase(), title, column.category)

/**
 * What is known of the tasks made from messages beside the stored rows (UL-643), in memory. A task changes no `version`
 * of its message, and only a history page has all tasks of one. So this lies over every row, wherever it is ([over]):
 * the page asked for last, and what was told after it was asked for.
 *
 * One counter orders all of it. A request takes its moment when it goes out ([asking]), an event when it is heard, and of
 * two words the one asked for later counts. Of each task the newest version known stays, so a late event brings back
 * nothing. A page's task has no version: where an answer that was asked for before the page comes in after it and says
 * something else, the page stays and the channel is read once more.
 *
 * After a loss (of a project, a task alone, or a channel) nothing of it shows until a history page that was asked for
 * later has it. No other answer brings back what only an event told of: not a task, a list, or one message read alone.
 * Task keys are unique per workspace only.
 */
@Singleton
class TaskPlaques @Inject constructor() {
    private class Known(val version: Int, val task: MessageTask, val asked: Long, val told: Long)

    /** [change] is the one of [changes] that it came with. */
    private class Page(val channelId: String, val asked: Long, val tasks: List<MessageTask>, val change: Long)

    /** A task that an event or the answer to its creation told of. */
    private class Added(val asked: Long, val told: Long)

    private class AddedTo(val channelId: String, val tasks: MutableMap<String, Added> = mutableMapOf())

    /** A whole list of the workspace's projects. */
    private class Listing(val asked: Long, val projects: Set<String>)

    /** [scope] is the key of a project or of a task: a project key has no "-". */
    private data class Scope(val slug: String, val scope: String)

    private val lock = Any()
    private var moment = 0L

    /** What was asked for before the last sign-in ended tells nothing. */
    private var floor = 0L

    private val slugs = mutableMapOf<String, String>()
    private val known = mutableMapOf<Scope, Known>()
    private val losses = mutableMapOf<Scope, Long>()

    /** When the server last said that it has no such message, by message id. An answer that was asked for later knows better. */
    private val missing = mutableMapOf<String, Long>()

    /** When each workspace was refused last, with all its projects (UL-1095). */
    private val placeLosses = mutableMapOf<String, Long>()

    /** The latest moment of a history page that had the project or the task. */
    private val proofs = mutableMapOf<Scope, Long>()
    private val listings = mutableMapOf<String, Listing>()

    /** When the reader last came into a project of the workspace. */
    private val regains = mutableMapOf<String, Long>()

    /** By message id, the one read last at the end. */
    private val pages = LinkedHashMap<String, Page>()

    /** By message id, also of messages that are not here: their page may be on its way. */
    private val added = mutableMapOf<String, AddedTo>()

    /** When each channel was refused, and when the last answered page of its history was asked for. */
    private val refusals = mutableMapOf<String, Long>()
    private val readAt = mutableMapOf<String, Long>()

    /** When each channel was refused of which nothing was here then. No plaque hides for it: a list that brings the channel later tells it, see [refuse]. */
    private val unlisted = mutableMapOf<String, Long>()

    /** Refused channels that were listed since: their rows were asked for again. */
    private val asked = mutableSetOf<String>()
    private val deleted = mutableSetOf<String>()
    private val readsOut = mutableListOf<Long>()

    /** The last of [changes] that Room has. */
    private var savedChange = 0L

    private val changesState = MutableStateFlow(0L)

    /** Grows with everything that [over], [isRefused] or [isDeleted] may answer differently from now on. */
    val changes: StateFlow<Long> = changesState.asStateFlow()

    private val saveSignals = Channel<Unit>(Channel.CONFLATED)

    /** Something was told: Room is to get what it changes there. */
    val saves: Flow<Unit> = saveSignals.receiveAsFlow()

    /** The rows of a channel are to be read again. Never called under the lock here. */
    @Volatile
    var onDoubt: (channelId: String) -> Unit = {}

    /** [block] returns the channels to read again. */
    private fun change(block: () -> Collection<String>) {
        val doubts = synchronized(lock) { block().toSet().also { changesState.value += 1 } }
        saveSignals.trySend(Unit)
        doubts.forEach(onDoubt)
    }

    // Requests.

    /** A request goes out now. That of a history page ends with [answered]. */
    fun asking(isPage: Boolean = false): Long = synchronized(lock) { (++moment).also { if (isPage) readsOut += it } }

    fun answered(askedAt: Long): Unit = synchronized(lock) { readsOut -= askedAt }

    // What shows.

    /**
     * [row] as Room is to have it. Beside what shows, it keeps what a former process stored and nothing confirmed or took
     * away yet, see [shown].
     */
    fun over(row: MessageEntity): MessageEntity {
        val shown = tasksOf(row, isForRoom = true)
        return if (shown == row.tasks()) row else row.copy(tasksJson = encodeTasks(shown))
    }

    /**
     * The plaques under [row], by number. Those that a former process stored show once this one was told of their project
     * by a list, or of the row by a page: that process may have ended after a loss, and before Room took it.
     */
    fun shown(row: MessageEntity): List<MessageTask> = tasksOf(row, isForRoom = false)

    private fun tasksOf(row: MessageEntity, isForRoom: Boolean): List<MessageTask> = synchronized(lock) {
        val id = row.id?.lowercase()
        if (id == null || row.deleted || row.status != MessageStatus.SENT || id in deleted) return emptyList()
        val channel = row.channelId.lowercase()
        shownLocked(id, channel, isForRoom) { row.tasks().filter { isForRoom || isListed(channel, it) } }
    }

    private fun isListed(channelId: String, task: MessageTask) = slugs[channelId]?.let { listings[it] }?.projects?.contains(task.projectKey) == true

    private fun shownLocked(id: String, channelId: String, isForRoom: Boolean = false, stored: () -> List<MessageTask>): List<MessageTask> {
        val slug = slugs[channelId]
        val refusedAt = refusals[channelId]
        val page = pages[id]
        val asked = page?.asked ?: 0
        val base = page?.tasks ?: if (refusedAt == null) stored() else emptyList()
        val tasks = LinkedHashMap<String, MessageTask>()
        // Whose loss it was is not known without the workspace: Room keeps what does not show until then.
        for (task in base) if (mayShow(slug, task, asked) || (isForRoom && slug == null)) tasks[task.key] = newest(slug, task, asked)
        if (slug != null && (refusedAt == null || (readAt[channelId] ?: 0) > refusedAt)) {
            for ((key, one) in added[id]?.tasks.orEmpty()) {
                val task = known[Scope(slug, key)]?.task ?: continue
                if (key !in tasks && one.asked > (refusedAt ?: 0) && mayShow(slug, task, one.asked, isTold = true)) tasks[key] = task
            }
        }
        return if (tasks.size < 2) tasks.values.toList() else tasks.values.sortedWith(compareBy({ it.number }, { it.key }))
    }

    /** [task] of something asked for at [asked], or what was asked for later. */
    private fun newest(slug: String?, task: MessageTask, asked: Long): MessageTask =
        slug?.let { known[Scope(it, task.key)] }?.takeIf { it.asked > asked }?.task ?: task

    /** Nothing asked for before a loss shows. What was only [isTold], by no page, waits for one that proves the loss over. */
    private fun mayShow(slug: String?, task: MessageTask, asked: Long, isTold: Boolean = false): Boolean {
        // The workspace is not known yet: a loss in any of them hides it.
        if (slug == null) return placeLosses.isEmpty() && losses.keys.none { it.scope == task.projectKey || it.scope == task.key }
        val project = Scope(slug, task.projectKey)
        val unlisted = listings[slug]?.takeIf { task.projectKey !in it.projects }?.asked ?: 0
        val one = Scope(slug, task.key)
        return isOver(project, maxOf(losses[project] ?: 0, placeLosses[slug] ?: 0, unlisted), asked, isTold) && isOver(one, losses[one] ?: 0, asked, isTold)
    }

    private fun isOver(scope: Scope, boundary: Long, asked: Long, isTold: Boolean) =
        boundary == 0L || (asked > boundary && (!isTold || (proofs[scope] ?: 0) > boundary))

    /** The server does not let the reader into the channel, by the last that is known. */
    fun isRefused(channelId: String): Boolean = synchronized(lock) {
        val id = channelId.lowercase()
        refusals[id]?.let { (readAt[id] ?: 0) <= it } == true
    }

    /**
     * When the last loss of the channel was heard, whoever heard it and whether or not anything of it is here (UL-671); 0 without one. What was asked for
     * up to then says nothing of it.
     */
    fun refusedAt(channelId: String): Long = synchronized(lock) { channelId.lowercase().let { maxOf(refusals[it] ?: 0, unlisted[it] ?: 0) } }

    /** The same of a task alone. */
    fun lostAt(slug: String, taskKey: String): Long = synchronized(lock) { losses[Scope(slug, taskKey.uppercase())] ?: 0 }

    /** The same of one message. */
    fun missingAt(messageId: String): Long = synchronized(lock) { missing[messageId.lowercase()] ?: 0 }

    /** The server has no such message for the reader (404 `message.not_found`), whoever asked. */
    fun noteMissing(messageId: String) = change {
        missing[messageId.lowercase()] = ++moment
        emptySet()
    }

    /** The channel, of which nothing is here, was refused at the moment [heardAt]. */
    fun noteUnlisted(channelId: String, heardAt: Long) = change {
        unlisted[channelId.lowercase()] = heardAt
        emptySet()
    }

    /** It was listed since, which a page of its history has not confirmed yet. */
    fun isListedAgain(channelId: String): Boolean = synchronized(lock) { isRefused(channelId) && channelId.lowercase() in asked }

    fun isDeleted(messageId: String): Boolean = synchronized(lock) { messageId.lowercase() in deleted }

    /** Something that [row] has is hidden, and no page has told of the row since the process began. */
    fun isWithheld(row: MessageEntity): Boolean = synchronized(lock) {
        val id = row.id?.lowercase() ?: return false
        id !in pages && !row.deleted && row.tasks().any { !mayShow(slugs[row.channelId.lowercase()], it, 0) }
    }

    /** The messages read here that show a task of [scopes]. */
    private fun showing(slug: String, scopes: Collection<String>): Set<MessageRef> {
        val messages = pages.mapTo(mutableSetOf()) { (id, page) -> MessageRef(page.channelId, id) }
        added.mapTo(messages) { (id, to) -> MessageRef(to.channelId, id) }
        return messages.filterTo(mutableSetOf()) { (channelId, id) ->
            slugs[channelId] == slug && shownLocked(id, channelId) { emptyList() }.any { it.projectKey in scopes || it.key in scopes }
        }
    }

    // What the server tells.

    /** The channels known to be in the workspace [slug], in lower case. */
    fun channelsOf(slug: String): Set<String> = synchronized(lock) { slugs.filterValues { it == slug }.keys.toSet() }

    fun placeOf(channelId: String): String? = synchronized(lock) { slugs[channelId.lowercase()] }

    fun knowsPlace(channelId: String): Boolean = synchronized(lock) { channelId.lowercase() in slugs }

    /** These channels are listed in the workspace [slug]. A refused one is read again, once. */
    fun place(slug: String, channelIds: Collection<String>) {
        val ids = channelIds.map { it.lowercase() }
        val isKnown = synchronized(lock) { ids.all { slugs[it] == slug && (!isRefused(it) || it in asked) } }
        if (isKnown) return
        change {
            // A page that came in before could not be held against what is known of the workspace.
            val isUnclear = ids.filterTo(mutableSetOf()) { slugs.put(it, slug) != slug && it in readAt }
            ids.filterTo(isUnclear) { isRefused(it) && asked.add(it) }
        }
    }

    /**
     * [rows] are the server's copies in a history page of the channel, asked for at [askedAt]. Here no tasks means none.
     * One message read alone ([isSingle]) tells of itself only.
     */
    fun takePage(channelId: String, rows: List<MessageEntity>, askedAt: Long, isSingle: Boolean = false) = change {
        val channel = channelId.lowercase()
        if (askedAt <= floor || askedAt <= (refusals[channel] ?: 0)) return@change emptySet()
        if (!isSingle) readAt[channel] = maxOf(askedAt, readAt[channel] ?: 0)
        val slug = slugs[channel]
        var isUnclear = askedAt < (regains[slug] ?: 0)
        for (row in rows) {
            val id = row.id?.lowercase() ?: continue
            if (row.deleted || askedAt < (pages[id]?.asked ?: 0)) continue
            val tasks = row.tasks()
            if (slug != null && !isSingle) tasks.forEach { prove(slug, it, askedAt) }
            pages -= id
            pages[id] = Page(channel, askedAt, tasks, changesState.value + 1)
            added[id]?.let { to ->
                to.tasks.values.removeAll { it.told < askedAt }
                if (to.tasks.isEmpty()) added -= id
            }
            // Of a loss that was heard while the page was out, too: the project may be there again.
            if (slug != null && tasks.any { contradicts(slug, it, askedAt) || !mayShow(slug, it, askedAt) }) isUnclear = true
        }
        forgetSurplus()
        if (isUnclear) setOf(channel) else emptySet()
    }

    /** `task:created`. */
    fun hearCreated(slug: String, source: MessageRef, task: MessageTask, version: Int) = change {
        val now = ++moment
        take(slug, task, version, now)
        val channel = source.channelId.lowercase()
        slugs[channel] = slug
        add(source, task.key, now)
        unlessShown(slug, channel, task, now)
    }

    /** A task of a lost project or in a refused channel: the reader may be back in it, which the channel's page says. */
    private fun unlessShown(slug: String, channel: String, task: MessageTask, asked: Long): Set<String> =
        if (mayShow(slug, task, asked, isTold = true) && refusals[channel].let { it == null || (readAt[channel] ?: 0) > it }) emptySet() else setOf(channel)

    /** `task:updated`. */
    fun hearUpdated(slug: String, task: MessageTask, version: Int) = change {
        take(slug, task, version, ++moment)
        emptySet()
    }

    /** The answer to a read or a save of the task that went out at [askedAt]. */
    fun learn(slug: String, items: List<TaskItem>, askedAt: Long) = change {
        if (askedAt <= floor) return@change emptySet()
        val doubts = mutableSetOf<String>()
        for (item in items) {
            val task = item.asPlaque()
            val isNews = take(slug, task, item.version, askedAt)
            if (!isNews) continue
            for (page in pages.values) {
                if (slugs[page.channelId] != slug) continue
                if (page.tasks.any { it.key == task.key && contradicts(slug, it, page.asked) }) doubts += page.channelId
            }
        }
        doubts
    }

    /** The answer to the creation, from [source], of a task that went out at [askedAt]. */
    fun made(slug: String, source: MessageRef, item: TaskItem, askedAt: Long) {
        learn(slug, listOf(item), askedAt)
        change {
            if (askedAt <= floor) return@change emptySet()
            val channel = source.channelId.lowercase()
            slugs[channel] = slug
            add(source, item.key.uppercase(), askedAt)
            unlessShown(slug, channel, item.asPlaque(), askedAt)
        }
    }

    /** Whether something new was told. */
    private fun take(slug: String, task: MessageTask, version: Int, asked: Long): Boolean {
        val scope = Scope(slug, task.key)
        val old = known[scope]
        if (old != null) {
            if (version < old.version) return false
            // A column that was renamed or moved changes no version: the one asked for later says.
            if (version == old.version && asked < old.asked) return false
        }
        known[scope] = Known(version, task, maxOf(asked, old?.asked ?: 0), ++moment)
        return old?.task != task
    }

    private fun add(source: MessageRef, key: String, asked: Long) {
        val id = source.messageId.lowercase()
        val tasks = added.getOrPut(id) { AddedTo(source.channelId.lowercase()) }.tasks
        tasks[key] = Added(maxOf(asked, tasks[key]?.asked ?: 0), ++moment)
    }

    private fun prove(slug: String, task: MessageTask, asked: Long) {
        for (scope in listOf(Scope(slug, task.projectKey), Scope(slug, task.key))) proofs[scope] = maxOf(asked, proofs[scope] ?: 0)
    }

    /** An answer asked for before the page came in after it was asked, with something else: which is newer is not known. */
    private fun contradicts(slug: String, task: MessageTask, asked: Long): Boolean {
        val other = known[Scope(slug, task.key)] ?: return false
        return other.asked < asked && other.told > asked && other.task != task && mayShow(slug, task, asked)
    }

    // Losses.

    /** The server took a project, or a task alone, from the reader. The rows that showed it are read again: the word may be old. */
    fun lose(slug: String, scope: String) = change {
        val doubts = showing(slug, listOf(scope)).map { it.channelId }
        losses[Scope(slug, scope)] = ++moment
        doubts
    }

    /** The same of the whole workspace. Its rows are read again also when the reader is let in, see [regain]. */
    fun loseAll(slug: String) = change {
        val doubts = pages.values.map { it.channelId } + added.values.map { it.channelId }
        placeLosses[slug] = ++moment
        doubts.filter { slugs[it] == slug }
    }

    /** A list of all projects, asked for at [askedAt]. A page asked for later knows better than it. */
    fun listed(slug: String, projects: Set<String>, askedAt: Long) = change {
        val old = listings[slug]
        if (askedAt <= floor || askedAt < (old?.asked ?: 0)) return@change emptySet()
        val lost = (known.keys.filter { it.slug == slug }.map { it.scope.substringBeforeLast('-') } + pages.values.flatMap { page -> page.tasks.map { it.projectKey } })
            .filterNotTo(mutableSetOf(), projects::contains)
        val before = showing(slug, lost)
        listings[slug] = Listing(askedAt, projects)
        // One that is back: what was asked for before it was missed stays hidden.
        val back = if (old == null) emptySet() else projects - old.projects
        for (project in back) Scope(slug, project).let { losses[it] = maxOf(old?.asked ?: 0, losses[it] ?: 0) }
        // Of the first list too: Room may have rows from a former process.
        (before - showing(slug, lost)).map { it.channelId } + (if (back.isEmpty()) emptySet() else channelsRead(slug))
    }

    /** The reader came into a project: messages may have tasks that no page brought. */
    fun regain(slug: String) = change { channelsRead(slug) }

    /** Those whose page is still on its way are read again after it. */
    private fun channelsRead(slug: String): Set<String> {
        regains[slug] = ++moment
        return readAt.keys.filterTo(mutableSetOf()) { slugs[it] == slug }
    }

    /** The rows of the channel are read again: something of it may have been made without a word. */
    fun doubt(channelId: String) = change { setOf(channelId.lowercase()) }

    /** The server refused the channels, or does not list them: nothing of them shows until a page asked for from now on, or since [heardAt]. */
    fun refuse(channelIds: Collection<String>, heardAt: Long? = null) = change {
        for (id in channelIds.map { it.lowercase() }) {
            refusals[id] = maxOf(heardAt ?: ++moment, refusals[id] ?: 0)
            asked -= id
            pages.values.removeAll { it.channelId == id }
            added.values.removeAll { it.channelId == id }
        }
        emptySet()
    }

    /** For good. */
    fun noteDeleted(messageId: String) {
        val id = messageId.lowercase()
        if (synchronized(lock) { id in deleted }) return
        change {
            deleted += id
            pages -= id
            added -= id
            emptySet()
        }
    }

    /** The session is over. */
    fun clear() = change {
        floor = ++moment
        for (all in listOf(slugs, known, losses, missing, placeLosses, proofs, listings, regains, pages, added, refusals, readAt, unlisted)) all.clear()
        asked.clear()
        deleted.clear()
        emptySet()
    }

    /**
     * Pages without tasks are there for others that overlap, where the answer that comes last may be the older one, and for
     * Room, whose row may have a task until it is written.
     */
    private fun forgetSurplus() {
        if (pages.size <= LIMIT) return
        val oldestRead = readsOut.minOrNull() ?: Long.MAX_VALUE
        val surplus = pages.entries.filter { (id, page) -> page.tasks.isEmpty() && page.asked < oldestRead && page.change <= savedChange && id !in added }
        surplus.take(pages.size - LIMIT * 9 / 10).map { it.key }.forEach { pages -= it }
    }

    // The rows in Room.

    /**
     * The change that Room does not have yet, for [saved]; null when it has all. Whatever was told, the rows are compared
     * with [over] then: those with tasks, and those of [told].
     */
    fun unsaved(): Long? = synchronized(lock) { changesState.value.takeIf { it != savedChange } }

    fun saved(change: Long): Unit = synchronized(lock) { savedChange = maxOf(change, savedChange) }

    /** The messages that may show a task here: Room may have them without. */
    fun told(): Set<String> = synchronized(lock) { added.keys + pages.filterValues { it.tasks.isNotEmpty() }.keys }

    private companion object {
        /** Messages remembered, but for those with tasks. */
        const val LIMIT = 2_000
    }
}
