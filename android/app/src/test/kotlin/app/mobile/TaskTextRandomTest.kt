package app.mobile

import app.mobile.api.models.InviteList200ResponseInnerCreatedBy
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.auth.SessionApi
import app.mobile.tasks.Place
import app.mobile.tasks.TaskDraft
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskTrouble
import app.mobile.tasks.base
import app.mobile.tasks.value
import java.io.IOException
import java.net.UnknownHostException
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The title and the description of two tasks typed in any order with other people, a bad network, refusals, workspace
 * switches and processes that end (UL-1048), against [Mine]: what the reader typed is here or was stored.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskTextRandomTest {
    private class Remote(var version: Int = 1, val texts: MutableMap<TaskField, String> = mutableMapOf(TaskField.TITLE to "A", TaskField.DESCRIPTION to "A")) {
        /** When somebody else last wrote the field. */
        val theirs = mutableMapOf(TaskField.TITLE to 0, TaskField.DESCRIPTION to 0)
    }

    /** The reader's side of one field. */
    private class Mine(var typing: String? = null, var opened: String = "", var openedAt: Int = 0, var sent: String? = null, var sentAt: Int = 0) {
        /** What the editor, and the save, began on was seen by a former process. */
        var openedBefore = false
        /** What the reader saw there when the save began. */
        var shown = ""
        var sentBefore = false
        var lastSent = "A"

        // What this process can know: its own texts that the server took, by the version they were sent for, and what it showed.
        val own = mutableMapOf<String, Int>()
        val seen = mutableSetOf<Pair<Int, String>>()
        fun wasSeenWithout(text: String, after: Int) = seen.any { (version, shown) -> version > after && shown != text }

        /** Texts that may be written over without a question: the one the save began on and the reader's own, unless a read showed another since. */
        fun known(): Set<String> = if (sentBefore) emptySet() else
            (own.filter { (text, version) -> !wasSeenWithout(text, version) }.keys + listOf(shown).filterNot { wasSeenWithout(it, sentAt) }).toSet()
    }

    private val outcomes = mutableMapOf<String, Int>()

    private fun scenario(seed: Int) = runTest {
        val random = Random(seed)
        val tokens = signedInStore()
        val signIn = tokens.current.signIn
        val api = FakeTasksApi()
        fun process() = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)).let { it to TaskRepository(SessionApi(api), SessionApi(api), tokens.signIns, it) }
        var (scope, tasks) = process()
        val keys = listOf("WEB-1", "WEB-2")
        val fields = listOf(TaskField.TITLE, TaskField.DESCRIPTION)
        val server = keys.associateWith { Remote() }
        val mine = keys.flatMap { key -> fields.map { key to it } }.associateWith { Mine() }
        val stored = mutableSetOf<String>()
        var access = true
        var online = true
        var ask = 0
        var visit = 0
        var names = 0
        val lossMarks = keys.associateWith { 0 }.toMutableMap()
        var projectLoss = 0
        /** The newest read that let the reader in: a refusal asked for before it closes nothing (UL-1095). */
        var admitted = 0
        var isClosed = false
        var out = mutableMapOf<Pair<String, TaskField>, String>()
        // A request that left goes on there when the process ends.
        val remoteScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val log = mutableListOf<String>()
        /** What the server found wrong: thrown there it would only end the save. */
        var broken: String? = null
        fun fail(text: String, about: Any = ""): Nothing = throw AssertionError("seed $seed: $text\n${log.filter { "$about" in it }.takeLast(40).joinToString("\n")}")
        fun state() = tasks.current(signIn, "team")

        /** The author's name says which request asked. */
        fun json(key: String, number: Int): TaskList200ResponseInner {
            val remote = server.getValue(key)
            return task(number = key.last().digitToInt(), version = remote.version, title = remote.texts.getValue(TaskField.TITLE), description = remote.texts.getValue(TaskField.DESCRIPTION))
                .copy(author = InviteList200ResponseInnerCreatedBy(id = ME, name = "$number"))
        }
        fun loseProject() {
            isClosed = true
            projectLoss = ask
            keys.forEach { lossMarks[it] = ask }
        }
        suspend fun <T> read(answer: (Int) -> T): T {
            val number = ++ask
            val asked = visit
            delay(random.nextLong(0, 40))
            val value = if (access) answer(number) else null
            delay(random.nextLong(0, 40))
            if (!online) throw UnknownHostException()
            if (value != null) {
                if (asked == visit && number > projectLoss) {
                    admitted = maxOf(admitted, number)
                    isClosed = false
                }
                return value
            }
            if (isClosed || number > admitted) loseProject()
            throw httpError(403, """{"code":"task.read_forbidden"}""")
        }
        api.byKey = { _, _, key -> read { json(key, it) } }
        api.list = { _, _ -> read { number -> keys.map { json(it, number) } } }
        api.update = { _, key, request ->
            val field = if (request.title != null) TaskField.TITLE else TaskField.DESCRIPTION
            val text = request.title ?: request.description!!
            val id = key to field
            val mineOut = out
            if (mineOut.put(id, "queued") != null) broken = "two saves of $id at once"
            val own = mine.getValue(id)
            val (seenAt, isBefore) = own.sentAt to own.sentBefore
            // Nothing learned later counts: what changes there from now on is refused by its version.
            val known = own.known()
            val number = ++ask
            val asked = askedNow()
            try {
                delay(random.nextLong(0, 60))
                asked.ensureMayLeave()
                if (state().edits[key]?.get(field)?.refused == true) broken = "$id left after the refusal"
                mineOut[id] = "sent"
                remoteScope.async {
                    runCatching {
                        delay(random.nextLong(0, 30))
                        if (!online) throw UnknownHostException()
                        if (random.nextInt(8) == 0) throw httpError(429)
                        if (!access) {
                            if (mineOut === out && state().edits[key]?.get(field)?.refused != true) lossMarks[key] = ask
                            throw httpError(404, """{"code":"task.not_found"}""")
                        }
                        val remote = server.getValue(key)
                        if (request.version != remote.version) {
                            val body = conflictBody(json(key, number))
                            mineOut[id] = "refused"
                            delay(random.nextLong(0, 60))
                            throw httpError(409, body)
                        }
                        val there = remote.texts.getValue(field)
                        if (remote.theirs.getValue(field) > seenAt && there !in known || isBefore && request.version != seenAt) broken = "$id replaced a text nobody saw"
                        if (text != text.trim() || field == TaskField.TITLE && text.length !in 1..80) broken = "$id was sent though the api refuses it"
                        remote.version++
                        remote.texts[field] = text
                        stored += text
                        if (mineOut === out) own.own[text] = request.version
                        outcomes.merge(if (isBefore) "saved over an old base" else "saved", 1, Int::plus)
                        val answer = json(key, number)
                        mineOut[id] = "stored"
                        delay(random.nextLong(0, 60))
                        if (random.nextInt(3) == 0) throw IOException("lost")
                        answer
                    }
                }.await().getOrThrow()
            } finally {
                mineOut -= id
            }
        }

        fun verify() {
            broken?.let { fail(it) }
            val state = state()
            for ((id, own) in mine) {
                val (key, field) = id
                val draft = state.drafts[key]?.get(field)
                val edit = state.edits[key]?.get(field)
                val typing = own.typing
                if (typing != null && typing.trim() != own.opened.trim() && draft?.text != typing) fail("$id: typed '$typing', the editor has ${draft?.text}")
                val sent = own.sent
                if (sent != null && sent !in stored && edit?.value?.typed != sent && draft?.isChanged != true) fail("$id: '$sent' is lost", id)
                val copy = state.server(TaskRoute("WEB", key)) ?: continue
                if (copy.authorName.toInt() <= lossMarks.getValue(key)) fail("$key asked at ${copy.authorName} is shown after the refusal")
                own.seen += copy.version to copy.value(field).typed!!
                val shown = state.item(TaskRoute("WEB", key))!!.value(field)
                val expected = if (edit?.isSaving == true && !edit.refused) edit.value else copy.value(field)
                if (!shown.isSame(expected)) fail("$id shows $shown")
            }
        }

        /** What came back began on a task that the reader saw, for the editor or for the save. */
        fun seen(draft: TaskDraft, own: Mine): Int = draft.base.version.also { if (it != own.openedAt && it != own.sentAt) fail("$draft has a base nobody saw") }

        fun open() {
            tasks.activate(signIn, "team")
            keys.forEach { tasks.show("team", TaskRoute("WEB", it)); tasks.readCard("team", TaskRoute("WEB", it)) }
            tasks.readList("team", "WEB")
        }

        open()
        var id = mine.keys.first()
        // Events come in runs too: chance alone seldom writes back what was replaced while something else is typed.
        val planned = ArrayDeque<Int>()
        repeat(100) {
            // Mostly the same field again, or a save would seldom meet anything.
            if (planned.isEmpty() && random.nextInt(8) == 0) id = mine.keys.random(random)
            val (key, field) = id
            val own = mine.getValue(id)
            val route = TaskRoute("WEB", key)
            val unsaved = tasks.unsaved(Place(signIn, "team"))!!
            val item = state().item(route)
            val edit = state().edits[key]?.get(field)
            val draft = state().drafts[key]?.get(field)
            // The app closed an untouched editor, or put a text back that it began on an older one.
            if (draft == null || draft.isPutBack) own.typing = null
            // A process mostly ends idle, so a running save calls for it too.
            val isEnd = out.isNotEmpty() && random.nextInt(6) == 0
            if (planned.isEmpty() && random.nextInt(10) == 0) planned += listOf(0, 4, 8, 0, 4, 13, 17, 14, 8)
            val op = if (isEnd) 19 else planned.removeFirstOrNull() ?: random.nextInt(20)
            if (op in 8..10 && item != null && draft?.isChanged == true) outcomes.merge("pressed", 1, Int::plus)
            log += "op$op $id v${server.getValue(key).version} item=${item?.version} edit=$edit draft=$draft"
            when (op) {
                in 0..3 -> if (item != null && draft == null) {
                    unsaved.beginTyping(route, field, item.base(field))
                    if (edit?.isSaving != true) {
                        own.opened = item.value(field).typed!!
                        own.openedBefore = false
                        own.openedAt = item.version
                        own.typing = state().drafts[key]?.get(field)?.text ?: fail("$id: no editor")
                    }
                }
                in 4..7 -> if (item != null && draft != null) {
                    if (draft.isPutBack) {
                        own.opened = draft.base.value.typed!!
                        own.openedAt = seen(draft, own)
                        own.openedBefore = own.sentBefore
                    }
                    val text = when (random.nextInt(8)) {
                        0 -> ""
                        1 -> "x".repeat(81) + names++
                        2 -> own.opened
                        else -> " M${names++}\n"
                    }
                    own.typing = text
                    // The kept text is only in the editor now, and the reader types over it.
                    if (edit == null || edit.refused) own.sent = null
                    unsaved.type(route, field, text)
                }
                in 8..10 -> if (item != null && draft != null) {
                    unsaved.saveTyped(route, field)
                    if (state().drafts[key]?.get(field) == null) {
                        val isSame = draft.text.trim() == draft.base.value.typed!!.trim()
                        own.sentAt = if (draft.isPutBack) seen(draft, own) else own.openedAt
                        own.sent = if (isSame) null else draft.text.trim()
                        own.shown = draft.base.value.typed!!
                        if (!draft.isPutBack) own.sentBefore = own.openedBefore
                        own.sent?.ifEmpty { null }?.let { own.lastSent = it }
                        own.typing = null
                    }
                }
                11 -> if (draft != null && random.nextBoolean()) {
                    unsaved.cancelTyping(route, field)
                    own.typing = null
                    if (edit == null || edit.refused) own.sent = null
                }
                12 -> if (item != null && edit != null && !edit.isSaving && draft == null) {
                    outcomes.merge(edit.trouble.toString(), 1, Int::plus)
                    if (edit.trouble == TaskTrouble.Conflict) {
                        own.sentAt = item.version
                        own.shown = item.value(field).typed!!
                        own.sentBefore = false
                    }
                    if (random.nextInt(4) > 0) unsaved.retry(route, field, item.base(field)) else { unsaved.dismiss(route, field); own.sent = null }
                }
                13, 14 -> {
                    val remote = server.getValue(key)
                    remote.version++
                    remote.theirs[field] = remote.version
                    // Also what was there before, or what the reader sent.
                    remote.texts[field] = when (if (planned.isEmpty()) random.nextInt(4) else if (op == 14) 1 else 2) {
                        0 -> own.opened.ifEmpty { "A" }
                        1 -> own.lastSent
                        else -> "X${names++}"
                    }
                    stored += remote.texts.getValue(field)
                    if (random.nextBoolean() && online) tasks.taskUpdated("team", "WEB", key)
                }
                15 -> if (random.nextInt(3) == 0) {
                    access = false
                    if (random.nextBoolean()) { loseProject(); tasks.projectRemoved("team", "WEB") }
                } else if (!access) {
                    access = true
                    online = true
                    open()
                }
                16 -> online = !online || random.nextBoolean()
                17 -> if (random.nextBoolean()) { online = true; tasks.refresh("team") } else open()
                18 -> if (random.nextInt(3) == 0) {
                    tasks.activate(signIn, "other")
                    advanceTimeBy(random.nextLong(0, 80))
                    visit++
                    open()
                } else tasks.hide("team", route)
                19 -> if (isEnd || random.nextInt(4) == 0) {
                    outcomes.merge("died", 1, Int::plus)
                    out.values.forEach { outcomes.merge("died $it", 1, Int::plus) }
                    mine.values.forEach {
                        it.openedBefore = true
                        it.sentBefore = true
                        it.own.clear()
                        it.seen.clear()
                    }
                    val texts = tasks.unsavedTexts.value.values.flatten()
                    for ((typed, left) in mine) {
                        val text = left.typing?.takeIf { it.trim() != left.opened.trim() } ?: continue
                        if (texts.none { it.taskKey to it.field == typed && it.text == text }) fail("$typed: '$text' would not outlive the process")
                        // From now on a read can show that it was stored, and close the editor.
                        left.sent = text.trim()
                    }
                    mine.values.forEach { it.typing = null }
                    scope.cancel()
                    runCurrent()
                    process().let { (nextScope, next) -> scope = nextScope; tasks = next }
                    out = mutableMapOf()
                    visit++
                    keys.forEach { lossMarks[it] = 0 }
                    projectLoss = 0
                    tasks.restoreTexts(signIn, texts)
                    open()
                }
            }
            verify()
            advanceTimeBy(random.nextLong(0, 50))
            runCurrent()
            verify()
        }
        online = true
        access = true
        advanceUntilIdle()
        val calls = api.updates.size
        open()
        advanceUntilIdle()
        verify()
        if (api.updates.size != calls) fail("a save by itself")
        for (key in keys) state().edits[key].orEmpty().forEach { (field, edit) -> if (edit.isSaving) fail("$key $field never ended") }
        scope.cancel()
    }

    @Test
    fun whateverHappensATypedTextIsHereOrStoredAndNobodysTextIsReplacedUnseen() {
        val seeds = System.getProperty("taskTextSeeds")?.toInt() ?: SEEDS
        for (seed in 1..seeds) scenario(seed)
        println("random texts seeds=$seeds $outcomes")
        for (needed in listOf("Conflict", "saved", "saved over an old base", "died queued", "died sent", "died refused", "died stored")) assertTrue("$needed was not reached: $outcomes", (outcomes[needed] ?: 0) > 0)
    }

    private companion object {
        const val SEEDS = 500
    }
}
