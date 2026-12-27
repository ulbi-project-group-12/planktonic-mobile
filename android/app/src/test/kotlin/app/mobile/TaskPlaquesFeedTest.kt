package app.mobile

import app.mobile.api.models.MessagesList200ResponseMessagesInnerTasksInner
import app.mobile.chats.ReactionDoubt
import app.mobile.data.local.MessageTask
import app.mobile.data.local.encodeTasks
import app.mobile.data.local.tasks
import app.mobile.realtime.ConnectionState
import app.mobile.tasks.MessageRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The plaques (UL-643) in the feed, in a window and in Room, over the real repositories. */
class TaskPlaquesFeedTest {
    private fun ReactionWorld.put(seq: Long, vararg keys: String, title: String = "v1") {
        val index = api.server.indexOfFirst { it.seq == "$seq" }
        api.server[index] = api.server[index].copy(tasks = keys.map { MessagesList200ResponseMessagesInnerTasksInner(it, it.substringBefore('-'), "TODO", title) }.takeIf { it.isNotEmpty() })
    }

    private fun ReactionWorld.ref(seq: Long) = MessageRef(channel, "${idOf("message:$seq")}")

    private fun plaque(key: String, title: String = "v1") = MessageTask(key, key.substringBefore('-'), title, "TODO")

    private fun List<MessageTask>.text() = joinToString(" ") { "${it.key}:${it.title}" }

    private fun ReactionWorld.shown(seq: Long) = item(seq).tasks.text()

    private fun ReactionWorld.inRoom(seq: Long) = dao.messages.value.first { it.seq == seq }.tasks().text()

    private fun ReactionWorld.assertBoth(seq: Long, expected: String) = assertEquals(expected to expected, shown(seq) to inRoom(seq))

    private fun ReactionWorld.now() = testAdvance(1)

    @Test
    fun aPageBringsThemAndAnEventAddsToThem() = reactionWorld {
        put(3, "WEB-1")
        messages.refreshLatest(channel)
        now()
        assertBoth(3, "WEB-1:v1")
        messages.plaques.hearCreated("team", ref(3), plaque("WEB-2"), 1)
        messages.plaques.hearUpdated("team", plaque("WEB-1", "v2"), 2)
        now()
        assertBoth(3, "WEB-1:v2 WEB-2:v1")
        // An edit has no `tasks`: that says nothing.
        hearEdit(3)
        assertEquals("new", item(3).body)
        assertBoth(3, "WEB-1:v2 WEB-2:v1")
        hearEdit(3, deleted = true)
        now()
        assertBoth(3, "")
    }

    @Test
    fun aTaskMadeWhileThePageIsOutStaysBesideItsAnswer() = reactionWorld {
        val gate = holdPages()
        val reading = begin { messages.refreshLatest(channel) }
        messages.plaques.hearCreated("team", ref(2), plaque("WEB-7"), 1)
        api.afterList = null
        gate.complete(Unit)
        reading.await()
        now()
        assertBoth(2, "WEB-7:v1")
    }

    /** The rows of a window are not in Room. */
    @Test
    fun aWindowFollowsTheTasksToo() = reactionWorld(count = 200) {
        put(10, "WEB-1")
        feed.jumpTo(10)
        settle()
        assertTrue(dao.messages.value.none { it.seq == 10L })
        assertEquals("WEB-1:v1", shown(10))
        messages.plaques.hearCreated("team", ref(10), plaque("WEB-2"), 1)
        messages.plaques.hearUpdated("team", plaque("WEB-1", "v2"), 2)
        now()
        assertEquals("WEB-1:v2 WEB-2:v1", shown(10))
        hearEdit(10)
        assertEquals("WEB-1:v2 WEB-2:v1", shown(10))
        put(10)
        messages.plaques.lose("team", "WEB")
        assertEquals("", shown(10))
        settle()
        assertEquals("", shown(10))
    }

    @Test
    fun aLostProjectHidesItsTasksUntilARereadHasThem() = reactionWorld {
        feed.noteVisibleSeqs(setOf(3L))
        put(3, "WEB-1", "CORE-1")
        messages.refreshLatest(channel)
        now()
        api.listFailure = { httpError(503) }
        messages.plaques.lose("team", "WEB")
        now()
        assertBoth(3, "CORE-1:v1")
        // The word was old: the reader is back in it by now.
        api.listFailure = null
        settle()
        assertBoth(3, "CORE-1:v1 WEB-1:v1")
    }

    @Test
    fun aRereadThatFailsIsNotRepeatedWithoutEnd() {
        for (failure in listOf(httpError(429), httpError(503), java.io.IOException("offline"))) reactionWorld {
            feed.noteVisibleSeqs(setOf(3L))
            put(3, "WEB-1")
            messages.refreshLatest(channel)
            now()
            val before = reads
            api.listFailure = { failure }
            messages.plaques.lose("team", "WEB")
            settle()
            assertBoth(3, "")
            assertTrue("$failure: ${reads - before} reads", reads - before in 1..12)
        }
    }

    /** By a process that is gone: only Room says that the row had it. */
    @Test
    fun whatAFormerProcessStoredGoesWithItsProject() = reactionWorld {
        feed.noteVisibleSeqs(setOf(1L))
        dao.setTasks(channel, ref(1).messageId, encodeTasks(listOf(plaque("WEB-1"))))
        messages.plaques.clear()
        messages.plaques.place("team", listOf(channel))
        now()
        assertBoth(1, "WEB-1:v1")
        val before = reads
        messages.plaques.listed("team", setOf("CORE"), messages.plaques.asking())
        now()
        assertBoth(1, "")
        settle()
        assertTrue("read again", reads > before)
    }

    @Test
    fun aRefusedChannelLosesAllOfThem() = reactionWorld {
        put(3, "WEB-1")
        messages.refreshLatest(channel)
        now()
        api.listFailure = { httpError(403) }
        messages.noteRefused(channel, messages.reactions.asking())
        now()
        assertBoth(3, "")
        api.listFailure = null
        comeBack()
        messages.refreshLatest(channel)
        now()
        assertBoth(3, "WEB-1:v1")
    }

    /** The channel is back, and only one message of it was read alone. */
    @Test
    fun oneMessageReadAloneBringsBackNothingOfTheOthers() = reactionWorld {
        messages.noteRefused(channel, messages.reactions.asking())
        api.listFailure = { httpError(503) }
        settle()
        messages.plaques.refuse(listOf(channel))
        messages.plaques.hearCreated("team", ref(3), plaque("WEB-1"), 1)
        api.listFailure = null
        messages.readAgain(channel, ReactionDoubt(ref(2).messageId, 2))
        assertEquals("", messages.plaques.shown(dao.messages.value.first { it.seq == 3L }).text())
        put(3, "WEB-1")
        messages.refreshLatest(channel)
        now()
        assertBoth(3, "WEB-1:v1")
    }

    @Test
    fun whatRoomDidNotTakeIsStoredWithTheNextWrite() = reactionWorld {
        dao.tasksFailure = java.io.IOException("disk")
        messages.plaques.hearCreated("team", ref(3), plaque("WEB-1"), 1)
        now()
        assertEquals("WEB-1:v1" to "", shown(3) to inRoom(3))
        dao.tasksFailure = null
        messages.plaques.hearUpdated("team", plaque("WEB-9"), 1)
        now()
        assertBoth(3, "WEB-1:v1")
    }

    @Test
    fun aReconnectReadsTheRowsAgain() = reactionWorld {
        feed.noteVisibleSeqs(setOf(3L))
        put(3, "WEB-1")
        reconnect()
        settle()
        assertEquals(ConnectionState.CONNECTED, realtime.state.value)
        assertBoth(3, "WEB-1:v1")
    }

    /** Each answer about a task is told, with the moment its request went out. */
    @Test
    fun theTaskListAndTheCardTellThePlaques() = reactionWorld {
        put(3, "WEB-1", title = "old")
        messages.refreshLatest(channel)
        now()
        taskApi.list = { _, _ -> listOf(task(number = 1, version = 2, title = "from the list")) }
        tasks.readList("team", "WEB")
        now()
        assertBoth(3, "WEB-1:from the list")
        taskApi.list = { _, _ -> throw httpError(403) }
        put(3)
        tasks.readList("team", "WEB")
        now()
        assertBoth(3, "")
    }

    @Test
    fun aTaskIsMadeOnlyFromAMessageThatIsThere() = reactionWorld {
        assertTrue(item(3).canMakeTask)
        hearEdit(3, deleted = true)
        assertFalse(item(3).canMakeTask)
        list(archived = true)
        now()
        assertFalse(item(2).canMakeTask)
        assertFalse(item(2).copy(seq = null, id = null).canMakeTask)
    }

    @Test
    fun theSignOutForgetsThem() = reactionWorld {
        messages.plaques.hearCreated("team", ref(3), plaque("WEB-1"), 1)
        signOut()
        assertFalse(messages.plaques.knowsPlace(channel))
    }
}
