package app.mobile

import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageTask
import app.mobile.data.local.encodeTasks
import app.mobile.data.local.tasks
import app.mobile.tasks.MessageRef
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskPlaques
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private fun plaque(key: String, title: String = "v1", status: String = "TODO") = MessageTask(key, key.substringBefore('-'), title, status)

private fun row(id: String, vararg tasks: MessageTask, channel: String = "general", deleted: Boolean = false) =
    reactionRow().copy(id = id, clientMsgId = "c$id", channelId = channel, deleted = deleted, tasksJson = encodeTasks(tasks.toList()))

private fun item(key: String, version: Int, title: String = "v$version") =
    TaskItem(task(project = key.substringBefore('-'), number = key.substringAfter('-').toInt(), version = version, title = title))

/** The table of the plaques (UL-643): every event against what is known of the message. */
class TaskPlaquesTest {
    private val doubts = mutableListOf<String>()
    private val plaques = TaskPlaques().apply {
        onDoubt = { doubts += it }
        place("team", listOf("general"))
    }
    private val m = MessageRef("general", "m")

    private fun page(vararg rows: MessageEntity, askedAt: Long = plaques.asking(), channel: String = "general") = plaques.takePage(channel, rows.toList(), askedAt)

    private fun shown(row: MessageEntity = row("m")) = plaques.shown(row).joinToString(" ") { "${it.key}:${it.title}" }

    @Test
    fun aPageReplacesAllThatWasKnownBeforeItWasAskedFor() {
        page(row("m", plaque("WEB-2"), plaque("WEB-1")))
        assertEquals("WEB-1:v1 WEB-2:v1", shown())
        plaques.hearCreated("team", m, plaque("WEB-10"), 1)
        assertEquals("WEB-1:v1 WEB-2:v1 WEB-10:v1", shown())
        page(row("m", plaque("WEB-2")))
        assertEquals("WEB-2:v1", shown())
        page(row("m"))
        assertEquals("", shown())
    }

    @Test
    fun anEventDuringAPageIsAppliedOverItsAnswer() {
        val asked = plaques.asking(isPage = true)
        plaques.hearCreated("team", m, plaque("WEB-1"), 1)
        plaques.hearUpdated("team", plaque("WEB-2", "v2"), 2)
        page(row("m", plaque("WEB-2")), askedAt = asked)
        assertEquals("WEB-1:v1 WEB-2:v2", shown())
        // The next one was asked for after both.
        page(row("m", plaque("WEB-2", "v3")))
        assertEquals("WEB-2:v3", shown())
    }

    @Test
    fun aPageAskedForBeforeAnotherThatIsInTellsNothing() {
        val early = plaques.asking()
        page(row("m", plaque("WEB-1", "new")))
        page(row("m"), askedAt = early)
        assertEquals("WEB-1:new", shown())
    }

    @Test
    fun aLateEventShowsTheNewestCopyKnown() {
        plaques.hearUpdated("team", plaque("WEB-1", "v3"), 3)
        plaques.hearCreated("team", m, plaque("WEB-1", "v1"), 1)
        plaques.hearCreated("team", m, plaque("WEB-1", "v1"), 1)
        plaques.hearUpdated("team", plaque("WEB-1", "v2"), 2)
        assertEquals("WEB-1:v3", shown())
    }

    @Test
    fun theAnswerToTheCreationAndItsEventAreOnePlaque() {
        val asked = plaques.asking()
        plaques.hearCreated("team", m, plaque("WEB-1"), 1)
        plaques.hearUpdated("team", plaque("WEB-1", "v2"), 2)
        plaques.made("team", m, item("WEB-1", 1), asked)
        assertEquals("WEB-1:v2", shown())
        plaques.learn("team", listOf(item("WEB-1", 3)), plaques.asking())
        assertEquals("WEB-1:v3", shown())
    }

    /** A column that was renamed or moved changes no version. */
    @Test
    fun ofTwoAnswersWithOneVersionTheOneAskedForLaterCounts() {
        val early = plaques.asking()
        plaques.made("team", m, item("WEB-1", 1, "later"), plaques.asking())
        plaques.learn("team", listOf(item("WEB-1", 1, "earlier")), early)
        assertEquals("WEB-1:later", shown())
        plaques.learn("team", listOf(item("WEB-1", 1, "last")), plaques.asking())
        assertEquals("WEB-1:last", shown())
    }

    @Test
    fun anAnswerOlderThanThePageThatSaysSomethingElseHasTheChannelReadOnce() {
        val early = plaques.asking()
        page(row("m", plaque("WEB-1", "page")))
        doubts.clear()
        plaques.learn("team", listOf(item("WEB-1", 2, "answer")), early)
        assertEquals("WEB-1:page", shown())
        assertEquals(listOf("general"), doubts)
        page(row("m", plaque("WEB-1", "page")))
        assertEquals(listOf("general"), doubts)
        plaques.learn("team", listOf(item("WEB-1", 2, "answer")), early)
        assertEquals(listOf("general"), doubts)
    }

    /** The same, and the page comes in last. */
    @Test
    fun aPageThatSaysSomethingElseThanAnAnswerThatCameWhileItWasOutIsReadOnce() {
        val list = plaques.asking()
        val asked = plaques.asking()
        plaques.learn("team", listOf(item("WEB-1", 2)), list)
        page(row("m", plaque("WEB-1", "v1")), askedAt = asked)
        assertEquals(listOf("general"), doubts)
        page(row("m", plaque("WEB-1", "v2")))
        assertEquals("WEB-1:v2", shown())
        assertEquals(listOf("general"), doubts)
    }

    /** The creation is answered with version 1 after a page that has version 2: an event of version 3 may be lost. */
    @Test
    fun anAnswerToTheCreationThatIsOlderThanThePageHasTheChannelReadOnce() {
        val asked = plaques.asking()
        page(row("m", plaque("WEB-1", "v2")))
        doubts.clear()
        plaques.made("team", m, item("WEB-1", 1), asked)
        assertEquals("WEB-1:v2", shown())
        assertEquals(listOf("general"), doubts)
        page(row("m", plaque("WEB-1", "v3")))
        assertEquals("WEB-1:v3", shown())
        assertEquals(listOf("general"), doubts)
    }

    /** Neither one message read alone, nor a task, nor a list of projects brings back what only an event told of. */
    @Test
    fun afterALossOnlyAPageOfTheHistoryShowsWhatAnEventTold() {
        val n = MessageRef("general", "n")
        for (loss in listOf("channel", "project")) {
            page(row("m"), row("n"))
            if (loss == "channel") plaques.refuse(listOf("general")) else plaques.lose("team", "WEB")
            plaques.place("team", listOf("general"))
            plaques.hearCreated("team", n, plaque("WEB-2"), 1)
            plaques.takePage("general", listOf(row("m", plaque("WEB-1"))), plaques.asking(), isSingle = true)
            plaques.learn("team", listOf(item("WEB-2", 2)), plaques.asking())
            plaques.listed("team", setOf("WEB"), plaques.asking())
            assertEquals("$loss: what was read", "WEB-1:v1", shown())
            assertEquals(loss, "", shown(row("n")))
            page(row("m", plaque("WEB-1")))
            assertEquals(loss, "WEB-2:v2", shown(row("n")))
            plaques.clear()
            plaques.place("team", listOf("general"))
        }
    }

    @Test
    fun aTaskMadeAfterALossIsReadAgainUntilAPageHasIt() {
        page(row("m"))
        plaques.lose("team", "WEB")
        doubts.clear()
        plaques.made("team", m, item("WEB-1", 1), plaques.asking())
        assertEquals("", shown())
        assertEquals(listOf("general"), doubts)
        page(row("m", plaque("WEB-1")))
        assertEquals("WEB-1:v1", shown())
    }

    @Test
    fun nothingOfALostProjectShowsUntilAReadAskedForLaterHasIt() {
        page(row("m", plaque("WEB-1"), plaque("CORE-1")))
        val pageBefore = plaques.asking()
        val listBefore = plaques.asking()
        doubts.clear()
        plaques.lose("team", "WEB")
        assertEquals("CORE-1:v1", shown())
        assertEquals(listOf("general"), doubts)
        // Neither do its events, nor the answers that were asked for before.
        plaques.hearCreated("team", m, plaque("WEB-2"), 1)
        plaques.learn("team", listOf(item("WEB-1", 5)), listBefore)
        page(row("m", plaque("WEB-1"), plaque("CORE-1")), askedAt = pageBefore)
        assertEquals("CORE-1:v1", shown())
        page(row("m", plaque("WEB-1"), plaque("CORE-1")))
        assertEquals("CORE-1:v1 WEB-1:v1", shown())
    }

    @Test
    fun aRereadWithoutTheLostTasksEndsTheDoubt() {
        page(row("m", plaque("WEB-1")))
        plaques.lose("team", "WEB")
        doubts.clear()
        page(row("m"))
        plaques.lose("team", "WEB")
        assertEquals(emptyList<String>(), doubts)
    }

    @Test
    fun oneTaskIsLostAlone() {
        page(row("m", plaque("WEB-1"), plaque("WEB-11")))
        plaques.lose("team", "WEB-1")
        assertEquals("WEB-11:v1", shown())
    }

    @Test
    fun aListWithoutTheProjectHidesWhatWasAskedForBeforeItOnly() {
        // A former process stored it.
        plaques.listed("team", setOf("CORE", "WEB"), plaques.asking())
        assertEquals("WEB-1:v1", shown(row("old", plaque("WEB-1"))))
        page(row("m", plaque("WEB-1")))
        val list = plaques.asking()
        page(row("n", plaque("WEB-2")))
        doubts.clear()
        plaques.listed("team", setOf("CORE"), list)
        assertEquals("", shown())
        assertEquals("", shown(row("old", plaque("WEB-1"))))
        assertTrue(plaques.isWithheld(row("old", plaque("WEB-1"))))
        assertEquals("its page is read again already", false, plaques.isWithheld(row("m", plaque("WEB-1"))))
        assertEquals("WEB-2:v1", shown(row("n")))
        assertEquals(listOf("general"), doubts)
        // It is back: only what is asked for from now on shows.
        doubts.clear()
        plaques.listed("team", setOf("CORE", "WEB"), plaques.asking())
        assertEquals("", shown())
        assertEquals(listOf("general"), doubts)
        page(row("m", plaque("WEB-1", "again")))
        assertEquals("WEB-1:again", shown())
    }

    @Test
    fun anOlderListOfProjectsTellsNothing() {
        page(row("m", plaque("WEB-1")))
        val early = plaques.asking()
        plaques.listed("team", setOf("WEB"), plaques.asking())
        plaques.listed("team", emptySet(), early)
        assertEquals("WEB-1:v1", shown())
    }

    @Test
    fun aProjectThatIsBackHasItsChannelsReadAgain() {
        page(row("m"))
        page(row("x", channel = "elsewhere"), channel = "elsewhere")
        plaques.place("other", listOf("elsewhere"))
        doubts.clear()
        plaques.regain("team")
        assertEquals(listOf("general"), doubts)
    }

    @Test
    fun anOlderRefusalMovesNoNewerOneBack() {
        val heardAt = plaques.asking()
        val between = plaques.asking()
        plaques.refuse(listOf("general"))
        plaques.refuse(listOf("general"), heardAt)
        page(row("m", plaque("WEB-1")), askedAt = between)
        assertEquals("", shown(row("m", plaque("WEB-1"))))
    }

    @Test
    fun nothingOfARefusedChannelShowsUntilAPageAskedForLater() {
        page(row("m", plaque("WEB-1")))
        val early = plaques.asking()
        plaques.refuse(listOf("general"))
        assertTrue(plaques.isRefused("general"))
        page(row("m", plaque("WEB-1")), askedAt = early)
        plaques.hearCreated("team", m, plaque("WEB-2"), 1)
        assertEquals("", shown(row("m", plaque("WEB-1"))))
        // Listed again: one read, however often it is listed.
        doubts.clear()
        repeat(3) { plaques.place("team", listOf("general")) }
        assertEquals(listOf("general"), doubts)
        page(row("m", plaque("WEB-1"), plaque("WEB-2")))
        assertEquals("WEB-1:v1 WEB-2:v1", shown())
        assertEquals(false, plaques.isRefused("general"))
    }

    @Test
    fun aDeletedMessageShowsNoneForGood() {
        page(row("m", plaque("WEB-1")))
        plaques.noteDeleted("m")
        page(row("m", plaque("WEB-1")))
        plaques.hearCreated("team", m, plaque("WEB-2"), 1)
        assertEquals("", shown(row("m", plaque("WEB-1"))))
        assertEquals("", shown(row("x", plaque("WEB-1"), deleted = true)))
    }

    @Test
    fun theSameKeyInAnotherWorkspaceIsAnotherTask() {
        page(row("m", plaque("WEB-1")))
        plaques.hearUpdated("other", plaque("WEB-1", "theirs"), 9)
        plaques.lose("other", "WEB")
        assertEquals("WEB-1:v1", shown())
    }

    @Test
    fun theEndOfTheSessionForgetsAllAndAnEarlierAnswerTellsNothing() {
        page(row("m", plaque("WEB-1")))
        val asked = plaques.asking()
        plaques.clear()
        page(row("m", plaque("WEB-1")), askedAt = asked)
        plaques.made("team", m, item("WEB-2", 1), asked)
        plaques.listed("team", emptySet(), asked)
        assertEquals("", shown())
        assertEquals(row("m", plaque("WEB-1")), plaques.over(row("m", plaque("WEB-1"))))
    }

    /** The one before may have ended after a loss and before Room took it. */
    @Test
    fun whatAFormerProcessStoredShowsOnceThisOneWasToldOfIt() {
        val stored = row("m", plaque("CORE-1"), plaque("WEB-1"))
        val fresh = TaskPlaques()
        fun text() = fresh.shown(stored).joinToString(" ") { it.key }
        assertEquals("no word yet", "", text())
        assertEquals("Room keeps them", stored, fresh.over(stored))
        fresh.listed("team", setOf("CORE"), fresh.asking())
        assertEquals("whose channel it is, is not known", "", text())
        assertEquals(stored, fresh.over(stored))
        fresh.place("team", listOf("general"))
        assertEquals("CORE-1", text())
        assertEquals(listOf("CORE-1"), fresh.over(stored).tasks().map { it.key })
        // A page of the row says all.
        fresh.takePage("general", listOf(stored), fresh.asking())
        assertEquals("CORE-1 WEB-1", text())
    }

    /** Keys are of one workspace only: the loss may be of another. */
    @Test
    fun aLossErasesNothingOfAChannelWhoseWorkspaceIsNotKnown() {
        val stored = row("x", plaque("WEB-1"), channel = "far")
        plaques.lose("team", "WEB")
        assertEquals("", shown(stored))
        assertEquals(stored, plaques.over(stored))
        plaques.listed("other", setOf("WEB"), plaques.asking())
        plaques.place("other", listOf("far"))
        assertEquals("WEB-1:v1", shown(stored))
        assertEquals(stored, plaques.over(stored))
        // It was of its own after all.
        val mine = row("y", plaque("WEB-1"), channel = "near")
        plaques.place("team", listOf("near"))
        assertEquals(null, plaques.over(mine).tasksJson)
    }

    /** Nothing said whose channel it is when the page came in, so the loss it was asked for before hides its task. */
    @Test
    fun aChannelThatGetsItsPlaceAfterItsPageIsReadOnceMore() {
        val asked = plaques.asking()
        plaques.lose("team", "WEB")
        page(row("m", plaque("WEB-1"), channel = "far"), askedAt = asked, channel = "far")
        doubts.clear()
        repeat(2) { plaques.place("team", listOf("far")) }
        assertEquals(listOf("far"), doubts)
        page(row("m", plaque("WEB-1"), channel = "far"), channel = "far")
        assertEquals("WEB-1:v1", shown(row("m", channel = "far")))
        assertEquals(listOf("far"), doubts)
    }

    /** The page was read by the server before the reader came into the project, and comes in after the word of it. */
    @Test
    fun aPageThatWasOutWhenAProjectCameIsReadOnceMore() {
        val asked = plaques.asking()
        plaques.regain("team")
        page(row("m"), askedAt = asked)
        assertEquals(listOf("general"), doubts)
        page(row("m", plaque("WEB-1")))
        assertEquals(listOf("general"), doubts)
    }

    /** Whatever made a row differ from Room's, there is something to save, and it is among what is compared. */
    @Test
    fun everyChangeIsSaved() {
        val n = MessageRef("general", "n")
        val events = listOf<Pair<String, () -> Unit>>(
            "a page" to { page(row("m", plaque("WEB-1"))) },
            "the same words, asked for later" to { plaques.hearUpdated("team", plaque("WEB-1", "v2"), 2) },
            "a new task" to { plaques.hearCreated("team", n, plaque("WEB-2"), 1) },
            "a loss" to { plaques.lose("team", "WEB") },
            "a page of another message" to { page(row("m", plaque("WEB-1"))) },
            "a list" to { plaques.listed("team", emptySet(), plaques.asking()) },
            "a refusal" to { plaques.refuse(listOf("general")) },
            "listed again" to { plaques.place("team", listOf("general")) },
        )
        var room = listOf(row("m"), row("n"))
        for ((name, event) in events) {
            event()
            val change = plaques.unsaved()
            assertTrue(name, change != null)
            room = room.map { if (it.tasksJson != null || it.id in plaques.told()) plaques.over(it) else it }
            plaques.saved(checkNotNull(change))
            assertEquals(name, null, plaques.unsaved())
            for (row in room) assertEquals("$name ${row.id}", plaques.shown(row), row.tasks())
        }
        // What nobody has to look through the rows for.
        plaques.place("team", listOf("general"))
        assertEquals(null, plaques.unsaved())
        plaques.hearUpdated("team", plaque("WEB-1", "v3"), 3)
        val early = checkNotNull(plaques.unsaved())
        plaques.hearUpdated("team", plaque("WEB-1", "v4"), 4)
        plaques.saved(early)
        assertTrue("told while Room was written", plaques.unsaved() != null)
    }

    /** Room failed: the row there still has the task. "No tasks" is remembered until Room took it, and not for ever after. */
    @Test
    fun thatAMessageHasNoTasksIsKnownUntilRoomHasIt() {
        val stored = row("m", plaque("WEB-1"))
        page(row("m"))
        repeat(3) { turn -> page(*Array(2_000) { row("$turn-$it") }) }
        assertEquals(emptyList<MessageTask>(), plaques.over(stored).tasks())
        plaques.saved(checkNotNull(plaques.unsaved()))
        page(row("last"))
        assertEquals("forgotten", stored, plaques.over(stored))
        // Told after the look at the rows began.
        val began = checkNotNull(plaques.unsaved())
        page(row("m"))
        plaques.saved(began)
        page(*Array(2_000) { row("later-$it") })
        assertEquals(emptyList<MessageTask>(), plaques.over(stored).tasks())
    }

    @Test
    fun whatRoomHasIsReadWhateverItIs() {
        assertEquals(emptyList<MessageTask>(), row("m").copy(tasksJson = "[1]").tasks())
        assertEquals(emptyList<MessageTask>(), row("m").copy(tasksJson = "no").tasks())
        assertEquals(null, encodeTasks(emptyList()))
        val strange = listOf(MessageTask("WEB-1", "WEB", "t", "PARKED"))
        assertEquals(strange, row("m").copy(tasksJson = encodeTasks(strange)).tasks())
    }
}

/**
 * Tasks, access and slow answers in random order: at rest the phone shows what the server does, in Room too, and at no
 * moment anything of a project that is lost, by all that was heard.
 */
class TaskPlaquesRandomTest {
    private class ServerTask(val message: String, var title: String, var version: Int)

    /** A request: [read] is done by the server at some time, [take] on the phone at a later one. */
    private class Call(val read: () -> (() -> Unit)) {
        var answer: (() -> Unit)? = null
    }

    private inner class World(seed: Int) {
        val random = Random(seed)
        val channels = mapOf("general" to listOf("m1", "m2", "m3"), "random" to listOf("m4", "m5"))
        val ids = channels.values.flatten()
        val projects = listOf("WEB", "CORE")
        val tasks = LinkedHashMap<String, ServerTask>()
        val access = projects.toMutableSet()
        var inChannel = true
        val events = ArrayDeque<() -> Unit>()
        val calls = mutableListOf<Call>()
        var room = channels.flatMap { (channel, ids) -> ids.map { row(it, channel = channel) } }
        var plaques = TaskPlaques()
        var pagesAsked = 0
        val log = mutableListOf<String>()

        val readAt = mutableMapOf<String, Long>()
        val refusedAt = mutableMapOf<String, Long>()

        /** Since when each project is hidden, and the last read that had it. */
        val lostAt = mutableMapOf<String, Long>()
        val seenAt = mutableMapOf<String, Long>()

        init {
            start()
        }

        fun start() {
            plaques = TaskPlaques().apply { onDoubt = { askPage(it) } }
            // What the former process was told is lost stays hidden until this one reads that it is not.
            val hidden = lostAt.filter { (project, at) -> (seenAt[project] ?: 0) <= at }.keys
            lostAt.clear()
            hidden.forEach { lostAt[it] = 0 }
            seenAt.clear()
            listAsked = 0
            readAt.clear()
            refusedAt.clear()
            reconnect()
        }

        fun reconnect() {
            events.clear()
            askProjects()
            askChannels()
            channels.keys.forEach { askPage(it) }
        }

        fun canRead(channel: String) = channel != "general" || inChannel

        /** Until then nobody knows whose workspace they are of. */
        fun askChannels() {
            val of = plaques
            calls += Call {
                val there = channels.keys.filter(::canRead)
                fun() { if (of === plaques) of.place("team", there) }
            }
        }

        /** Of a page without its place in Room: a window, or [isSingle] one message alone. */
        fun askWindow(isSingle: Boolean) {
            val channel = channels.keys.random(random)
            val wanted = channels.getValue(channel).shuffled(random).take(if (isSingle) 1 else 2)
            askPage(channel, wanted, isStored = false, isSingle)
        }

        fun wire(id: String) = tasks.filter { (key, task) -> task.message == id && key.substringBefore('-') in access }.map { (key, task) -> plaque(key, task.title) }

        fun saw(projects: Collection<String>, asked: Long) = projects.forEach { seenAt[it] = maxOf(asked, seenAt[it] ?: 0) }

        fun refuse(channel: String) {
            refusedAt[channel] = plaques.asking()
            plaques.refuse(listOf(channel))
        }

        fun lose(project: String) {
            lost(project, plaques.asking())
            plaques.lose("team", project)
        }

        fun lost(project: String, at: Long) {
            lostAt[project] = maxOf(at, lostAt[project] ?: 0)
        }

        fun askPage(channel: String, wanted: List<String> = channels.getValue(channel), isStored: Boolean = true, isSingle: Boolean = false) {
            pagesAsked++
            val of = plaques
            val asked = of.asking(isPage = true)
            calls += Call {
                val rows = if (canRead(channel)) wanted.map { row(it, *wire(it).toTypedArray(), channel = channel) } else null
                fun() {
                    if (of === plaques) {
                        if (rows == null) {
                            // As `ReactionLedger.refuse`: a later answer knows better, and a refusal is news once.
                            if (asked >= (readAt[channel] ?: 0) && !of.isRefused(channel)) {
                                refuse(channel)
                                of.doubt(channel)
                            }
                        } else {
                            readAt[channel] = maxOf(asked, readAt[channel] ?: 0)
                            of.takePage(channel, rows, asked, isSingle)
                            if (asked > (refusedAt[channel] ?: 0)) saw(rows.flatMap { row -> row.tasks().map { it.projectKey } }, asked)
                            if (isStored) room = room.map { old -> rows.firstOrNull { it.id == old.id }?.let(of::over) ?: old }
                        }
                        of.answered(asked)
                    }
                }
            }
        }

        fun askProjects() {
            val of = plaques
            val asked = of.asking()
            calls += Call {
                val there = access.toSet()
                fun() {
                    if (of === plaques) {
                        of.listed("team", there, asked)
                        saw(there, asked)
                        if (asked >= listAsked) {
                            listAsked = asked
                            (projects - there).forEach { lost(it, asked) }
                        }
                    }
                }
            }
        }

        var listAsked = 0L

        fun askTasks(project: String) {
            val of = plaques
            val asked = of.asking()
            calls += Call {
                val there = if (project in access) tasks.filterKeys { it.startsWith(project) }.map { (key, task) -> item(key, task.version, task.title) } else null
                fun() {
                    if (of === plaques) {
                        if (there == null) {
                            lose(project)
                        } else {
                            of.learn("team", there, asked)
                        }
                    }
                }
            }
        }

        fun create(project: String, byMe: Boolean) {
            val of = plaques
            val asked = of.asking()
            val call = Call {
                val (channel, ids) = channels.entries.random(random)
                if (project !in access || !canRead(channel)) return@Call fun() {}
                val id = ids.random(random)
                val key = "$project-${tasks.keys.count { it.startsWith(project) } + 1}"
                tasks[key] = ServerTask(id, "v1", 1)
                events.addLast {
                    // Of a loss in a former process nothing is known here, and the event says that it is over.
                    if (lostAt[project] == 0L) lostAt -= project
                    plaques.hearCreated("team", MessageRef(channel, id), plaque(key), 1)
                }
                fun() { if (byMe && of === plaques) of.made("team", MessageRef(channel, id), item(key, 1), asked) }
            }
            if (byMe) calls += call else call.read()
        }

        fun rename() {
            val (key, task) = tasks.entries.randomOrNull(random) ?: return
            task.version += 1
            task.title = "v${task.version}"
            val copy = plaque(key, task.title)
            val version = task.version
            if (key.substringBefore('-') in access) events.addLast { plaques.hearUpdated("team", copy, version) }
        }

        fun changeAccess(project: String) {
            if (access.remove(project)) {
                events.addLast { lose(project) }
            } else {
                access += project
                events.addLast { plaques.regain("team"); askProjects() }
            }
        }

        fun changeChannel() {
            inChannel = !inChannel
            if (inChannel) events.addLast { plaques.place("team", listOf("general")) } else events.addLast { refuse("general") }
        }

        /** As `MessageRepository.storeTasks`. */
        fun store() {
            val change = plaques.unsaved() ?: return
            val told = plaques.told()
            room = room.map { row -> if (row.tasksJson != null || row.id in told) plaques.over(row) else row }
            plaques.saved(change)
        }

        fun step() {
            val what = random.nextInt(18)
            log += "$what access=$access channel=$inChannel events=${events.size} calls=${calls.size}"
            when (what) {
                0, 1 -> create(projects.random(random), byMe = random.nextBoolean())
                2, 3 -> rename()
                4 -> if (random.nextInt(3) == 0) changeAccess(projects.random(random))
                5 -> if (random.nextInt(4) == 0) changeChannel()
                6 -> askTasks(projects.random(random))
                7 -> if (random.nextInt(4) == 0) reconnect()
                8 -> if (random.nextInt(8) == 0) start()
                9, 10 -> events.removeFirstOrNull()?.invoke()
                11 -> store()
                13 -> if (random.nextInt(4) == 0) plaques.lose("elsewhere", projects.random(random))
                12 -> askWindow(isSingle = random.nextBoolean())
                else -> advance(calls.randomOrNull(random) ?: return)
            }
        }

        fun advance(call: Call) {
            val answer = call.answer
            if (answer == null) {
                call.answer = call.read()
            } else {
                calls -= call
                answer()
            }
        }

        fun verify() {
            for (row in room) for (task in plaques.shown(row)) {
                val lost = lostAt[task.projectKey] ?: continue
                assertTrue("${task.key} shows after its project was lost\n" + log.joinToString("\n"), (seenAt[task.projectKey] ?: 0) > lost)
            }
        }

        fun rest() {
            var turns = 0
            while (events.isNotEmpty() || calls.isNotEmpty()) {
                assertTrue("a flood of reads", turns++ < 1_000)
                val event = events.removeFirstOrNull()
                if (event != null) event() else advance(calls.first())
                verify()
                // `RealtimeSync.repairFeeds` asks a refused channel again after a pause.
                if (events.isEmpty() && calls.isEmpty() && inChannel && plaques.isRefused("general")) askPage("general")
            }
            store()
        }

        fun assertTruth() {
            for (row in room) {
                val truth = if (canRead(row.channelId)) wire(checkNotNull(row.id)).sortedWith(compareBy({ it.key.substringAfter('-').toInt() }, { it.key })) else emptyList()
                assertEquals("${row.id}\n" + log.joinToString("\n"), truth, plaques.shown(row))
                assertEquals("${row.id} in Room\n" + log.joinToString("\n"), truth, row.tasks())
            }
        }

        /** A process that has only Room and the lists. */
        fun assertTruthAfterARestart() {
            val shown = room.map { plaques.shown(it) }
            val next = TaskPlaques()
            for (row in room) assertEquals(emptyList<MessageTask>(), next.shown(row))
            next.place("team", channels.keys)
            next.listed("team", access.toSet(), next.asking())
            assertEquals(shown, room.map { next.shown(it) })
            assertEquals(room, room.map { next.over(it) })
        }
    }

    @Test
    fun atRestThePhoneShowsWhatTheServerDoes() {
        var plaques = 0
        for (seed in 1..SEEDS) {
            val world = World(seed)
            repeat(4) {
                repeat(40) {
                    world.step()
                    world.verify()
                }
                world.rest()
                world.assertTruth()
                world.assertTruthAfterARestart()
                plaques += world.room.sumOf { it.tasks().size }
            }
            assertTrue("seed $seed: ${world.pagesAsked} pages", world.pagesAsked < 800)
        }
        assertTrue("$plaques", plaques > SEEDS)
    }

    private companion object {
        const val SEEDS = 400
    }
}
