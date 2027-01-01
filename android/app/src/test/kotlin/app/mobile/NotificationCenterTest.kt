package app.mobile

import app.mobile.notifications.NotificationCenter
import app.mobile.realtime.ConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What brings the notifications, and what takes away what they name (UL-671). */
class NotificationCenterTest {
    private val everything = listOf("WEB-1", "mention in direct", "mention in backend", "mention in general")

    private fun MyWorkWorld.look() {
        center.open()
        now()
    }

    private val MyWorkWorld.state get() = center.list.value

    private fun MyWorkWorld.many(count: Int, perPage: Int) {
        notifications.all.clear()
        notifications.all += (1..count).map { ServerNotification(it, "general") }
        notifications.pageSize = perPage
    }

    private fun MyWorkWorld.ids() = state.rows!!.map { it.id.takeLast(4).toInt(16) }

    @Test
    fun `appearing reads the newest page`() = myWorkWorld {
        assertEquals(0, count("notifications"))
        held += "notifications"
        look()
        assertTrue(state.loading)
        assertNull(told())
        release("notifications")
        assertEquals(everything, told())
        assertFalse(state.loading || state.failed || state.hasOlder)
        assertEquals(1, count("notifications"))
    }

    @Test
    fun `a screen made anew during a read asks no second time`() = myWorkWorld {
        held += "notifications"
        look()
        center.close()
        look()
        release("notifications")
        assertEquals(everything, told())
        assertEquals(1, count("notifications"))
    }

    // Paging.

    @Test
    fun `older pages come one by one, and newer rows move none of them`() = myWorkWorld {
        many(7, perPage = 3)
        look()
        assertEquals(listOf(7, 6, 5), ids())
        notifications.all += listOf(ServerNotification(8, "general"), ServerNotification(9, "general"))
        held += "notifications older"
        center.loadOlder()
        center.loadOlder()
        now()
        assertTrue(state.loadingOlder)
        release("notifications older")
        assertEquals(listOf(7, 6, 5, 4, 3, 2), ids())
        center.loadOlder()
        now()
        assertEquals(listOf(7, 6, 5, 4, 3, 2, 1), ids())
        assertFalse(state.hasOlder)
        center.loadOlder()
        now()
        assertEquals(2, count("notifications older"))
    }

    @Test
    fun `reading again brings all pages that were here, in one step`() = myWorkWorld {
        many(7, perPage = 3)
        look()
        center.loadOlder()
        now()
        notifications.all += listOf(ServerNotification(8, "general"), ServerNotification(9, "general"))
        held += "notifications older"
        center.open()
        now()
        assertEquals("the new first page alone is not shown", listOf(7, 6, 5, 4, 3, 2), ids())
        // Asked for during that read: it waits, and goes by the new cursor.
        center.loadOlder()
        now()
        release("notifications older")
        assertEquals(listOf(9, 8, 7, 6, 5, 4, 3, 2, 1), ids())
        assertFalse(state.loadingOlder)
    }

    @Test
    fun `an older page that fails is asked for by the reader alone`() = myWorkWorld {
        many(7, perPage = 3)
        look()
        fail("notifications older", httpError(500))
        center.loadOlder()
        now()
        assertTrue(state.olderFailed)
        assertEquals(3, state.rows!!.size)
        later(HOUR)
        assertEquals(1, count("notifications older"))
        center.loadOlder()
        now()
        assertFalse(state.olderFailed)
        assertEquals(6, state.rows!!.size)
    }

    /** A press during an older page waits for it, and for no pause. */
    @Test
    fun `a pause holds back no press that waited for an older page`() = myWorkWorld {
        many(7, perPage = 3)
        look()
        fail("notifications", httpError(429))
        look()
        held += "notifications older"
        center.loadOlder()
        now()
        center.open()
        now()
        val before = count("notifications")
        release("notifications older")
        assertEquals(before + 1, count("notifications"))
        assertFalse(state.failed)
    }

    /** The list would fail on two rows with one key. */
    @Test
    fun `a row that comes twice is shown once`() = myWorkWorld {
        notifications.all += ServerNotification(4, task = "WEB-1")
        look()
        assertEquals(everything, told())
    }

    // Losses.

    @Test
    fun `a channel that is refused loses its text at once and the others stay`() = myWorkWorld {
        look()
        hidden += "general"
        held += "notifications"
        messages.noteRefused("${idOf("general")}", app.mobile.chats.ChannelAsk.Press)
        now()
        assertEquals(everything.dropLast(1) + "mention hidden", told())
    }

    @Test
    fun `a removal from a channel takes its text, and its return brings it back`() = myWorkWorld {
        look()
        hidden += "general"
        hearRemoved("general")
        assertEquals(everything.dropLast(1) + "mention hidden", told())
        later(60_000)
        val before = count("notifications")
        hidden -= "general"
        readChats()
        later(60_000)
        assertEquals(everything, told())
        assertEquals("one read for the return", before + 1, count("notifications"))
    }

    /** The server may name it again before this device knows that it is open. */
    @Test
    fun `a closed channel shows nothing of a later answer until it is open here`() = myWorkWorld {
        look()
        hidden += "general"
        hearRemoved("general")
        hidden -= "general"
        look()
        assertEquals(everything.dropLast(1) + "mention hidden", told())
        readChats()
        later(60_000)
        assertEquals(everything, told())
    }

    /** The read was asked for before the return, and nobody looked when that was heard. */
    @Test
    fun `a return that is heard off screen during a read brings one more`() = myWorkWorld {
        look()
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        later(1_000)
        held += "notifications"
        look()
        center.close()
        joined += "WEB"
        hearProject("WEB", isAdded = true)
        later(1_000)
        look()
        release("notifications")
        assertEquals(everything, told())
    }

    @Test
    fun `a project that is lost takes its tasks and channels`() = myWorkWorld {
        look()
        joined -= "WEB"
        held += "notifications"
        hearProject("WEB", isAdded = false)
        assertEquals(listOf("task hidden", "mention in direct", "mention in backend", "mention hidden"), told())
        release("notifications")
        assertEquals(listOf("task hidden", "mention in direct", "mention in backend", "mention hidden"), told())
        joined += "WEB"
        hearProject("WEB", isAdded = true)
        later(60_000)
        assertEquals(everything, told())
    }

    /** Its project is not known here: any that is lost may be it. */
    @Test
    fun `a channel that no list has goes with any project`() = myWorkWorld {
        notifications.all += ServerNotification(5, "elsewhere")
        look()
        assertEquals("mention in elsewhere", told()!!.first())
        held += "notifications"
        sync.onEvent("project:removed", kotlinx.serialization.json.buildJsonObject { put("workspaceSlug", kotlinx.serialization.json.JsonPrimitive("other")); put("projectKey", kotlinx.serialization.json.JsonPrimitive("SHOP")) })
        now()
        assertEquals(listOf("mention hidden") + everything, told())
    }

    @Test
    fun `a workspace that is refused takes all of its rows and no other`() = myWorkWorld {
        notifications.all += ServerNotification(5, "elsewhere")
        look()
        val before = count("notifications")
        isMember = false
        tasks.closeWorkspace("team", tasks.asking())
        now()
        assertEquals(listOf("mention in elsewhere", "task hidden", "mention hidden", "mention hidden", "mention hidden"), told())
        assertEquals("it is read once it is open again", before, count("notifications"))
        isMember = true
        readChats()
        later(1_000)
        assertEquals(listOf("mention in elsewhere") + everything, told())
        assertEquals(before + 1, count("notifications"))
    }

    /** A page that was asked for before the refusal names it still. One fresh read decides. */
    @Test
    fun `an answer asked before the last refusal names nothing of it`() = myWorkWorld {
        look()
        held += "notifications"
        center.open()
        now()
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        joined += "WEB"
        releaseFirst("notifications")
        assertEquals("the old answer", listOf("task hidden", "mention in direct", "mention in backend", "mention hidden"), told())
        assertEquals(3, count("notifications"))
        release("notifications")
        assertEquals("task hidden is gone with the later answer", "WEB-1", told()!!.first())
        assertEquals(3, count("notifications"))
    }

    /** 403 and 404 without a code may be a proxy's. */
    @Test
    fun `a bare refusal decides nothing`() = myWorkWorld {
        look()
        for (code in listOf(403, 404)) {
            fail("look", httpError(code, ""))
            runCatching { messages.readById("${idOf("general")}", "${idOf("notified:1")}") }
            now()
            assertEquals(everything, told())
        }
        for (code in listOf(403, 404)) {
            fail("notifications", httpError(code, ""))
            look()
            assertEquals(everything, told())
            assertTrue(state.failed)
        }
    }

    // The connection.

    @Test
    fun `after a connect the rows are read again, and a failure takes them`() = myWorkWorld {
        look()
        disconnect()
        assertEquals(everything, told())
        fail("notifications", httpError(500))
        connect()
        assertNull("what was missed is unknown", told())
        assertTrue(state.failed)
        hidden += "general"
        look()
        assertEquals(everything.dropLast(1) + "mention hidden", told())
        assertFalse(state.failed)
    }

    @Test
    fun `a slow answer after a connect leaves the old rows for two seconds`() = myWorkWorld {
        look()
        disconnect()
        held += "notifications"
        connect()
        assertEquals(everything, told())
        later(NotificationCenter.CONFIRM_MS - 1)
        assertEquals(everything, told())
        later(1)
        assertNull(told())
        assertTrue(state.loading)
        release("notifications")
        assertEquals(everything, told())
        later(NotificationCenter.CONFIRM_MS)
        assertEquals("and the new ones stay", everything, told())
    }

    @Test
    fun `a new answer after a connect stays`() = myWorkWorld {
        look()
        disconnect()
        connect()
        assertEquals(2, count("notifications"))
        later(HOUR)
        assertEquals(everything, told())
        assertEquals(2, count("notifications"))
    }

    /** The pause keeps the first page back, and not the older one: that would stand alone, without what is newer. */
    @Test
    fun `an older page that is out goes with the rows it belongs to`() = myWorkWorld {
        many(9, perPage = 3)
        look()
        fail("notifications", httpError(429))
        look()
        disconnect()
        connect()
        held += "notifications older"
        center.loadOlder()
        later(NotificationCenter.CONFIRM_MS)
        assertNull(told())
        release("notifications older")
        assertNull("not without the newest", told())
        later(HOUR)
        assertEquals(listOf(9, 8, 7), ids())
    }

    /** The reader pressed for it: the pause does not hold it back once the older page is out of the way. */
    @Test
    fun `a press that waited for an older page is not lost with it`() = myWorkWorld {
        many(9, perPage = 3)
        look()
        fail("notifications", httpError(429))
        look()
        disconnect()
        connect()
        held += "notifications older"
        center.loadOlder()
        now()
        center.open()
        val before = count("notifications")
        later(NotificationCenter.CONFIRM_MS - 1)
        assertEquals(before, count("notifications"))
        later(1)
        assertEquals(before + 1, count("notifications"))
        assertEquals(listOf(9, 8, 7), ids())
        release("notifications older")
        assertEquals(listOf(9, 8, 7), ids())
    }

    @Test
    fun `a press that waited is not read for anybody after a sign-out`() = myWorkWorld {
        many(9, perPage = 3)
        look()
        held += "notifications older"
        center.loadOlder()
        now()
        center.open()
        val before = count("notifications")
        signOut()
        later(HOUR)
        assertEquals(before, count("notifications"))
    }

    @Test
    fun `an answer to a question of before the connect is dropped`() = myWorkWorld {
        held += "notifications"
        look()
        disconnect()
        connect()
        assertEquals(2, count("notifications"))
        hidden += "general"
        releaseFirst("notifications")
        assertNull(told())
        release("notifications")
        assertEquals(1, state.rows!!.count { it.told() == "mention in general" })
    }

    @Test
    fun `a connect while nobody looks forgets the rows and asks nothing`() = myWorkWorld {
        look()
        center.close()
        disconnect()
        connect()
        assertNull(told())
        assertEquals(1, count("notifications"))
        held += "notifications"
        look()
        assertNull(told())
        release("notifications")
        assertEquals(everything, told())
    }

    /** The connect found the server failing. Once the chats could be read, what failed here is read once more. */
    @Test
    fun `a server that answers again is asked once more`() = myWorkWorld {
        look()
        disconnect()
        trouble = { httpError(500) }
        connect()
        assertTrue(state.failed)
        val before = count("notifications")
        trouble = null
        later(120_000)
        assertEquals(everything, told())
        assertEquals(before + 1, count("notifications"))
    }

    // Bounds.

    @Test
    fun `an hour of failures is one request for each wish`() = myWorkWorld {
        for (failure in listOf({ httpError(500) }, { httpError(404) }, { httpError(403, "") }, { java.io.IOException("offline") }, { httpError(429) })) {
            val before = count("notifications")
            repeat(20) { fail("notifications", failure()) }
            look()
            later(HOUR)
            assertEquals(1, count("notifications") - before)
            assertTrue(state.failed)
            notifications.run { failures.remove("notifications") }
            center.close()
        }
    }

    @Test
    fun `a loss while the server fails asks once`() = myWorkWorld {
        look()
        repeat(20) { fail("notifications", httpError(500)) }
        val before = count("notifications")
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        later(HOUR)
        assertEquals(1, count("notifications") - before)
        assertEquals("task hidden", told()!!.first())
    }

    @Test
    fun `a pause that the server asks for is kept, and the reader may ask all the same`() = myWorkWorld {
        look()
        fail("notifications", httpError(429))
        center.open()
        now()
        val before = count("notifications")
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        later(9_000)
        assertEquals(before, count("notifications"))
        later(1_500)
        assertEquals("what waited goes once", before + 1, count("notifications"))
        fail("notifications", httpError(429))
        look()
        look()
        assertEquals("a press goes at once", before + 3, count("notifications"))
        later(HOUR)
        assertEquals(before + 3, count("notifications"))
    }

    // The session.

    @Test
    fun `a sign-out empties it and drops the answer on its way`() = myWorkWorld {
        look()
        held += "notifications"
        center.open()
        now()
        signOut()
        assertNull(told())
        assertFalse(state.loading)
        signIn("next")
        release("notifications")
        assertNull("the answer was the last person's", told())
        assertEquals(2, count("notifications"))
        look()
        assertEquals(everything, told())
    }

    /** The hook runs while the sign-in still counts. */
    @Test
    fun `the sign-out itself empties it`() = myWorkWorld {
        look()
        center.onSignOut()
        assertNull(told())
        tasks.plaques.noteUnlisted("a", tasks.asking())
        tasks.plaques.clear()
        assertEquals(0, tasks.plaques.refusedAt("a"))
    }

    @Test
    fun `another person without a sign-out finds nothing`() = myWorkWorld {
        look()
        signIn("next")
        assertNull(told())
        later(HOUR)
        assertNull(told())
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}
