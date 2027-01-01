package app.mobile

import app.mobile.notifications.NotificationCenter.Companion.GATHER_MS
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The number at the bell, reading one and all, and the events of both (UL-1005). */
class NotificationReadTest {
    private val MyWorkWorld.state get() = center.list.value
    private val MyWorkWorld.badge get() = center.unread.value

    private fun MyWorkWorld.look() {
        center.open()
        later(GATHER_MS)
    }

    private fun MyWorkWorld.markRead(n: Int) {
        center.markRead("${notificationId(n)}")
        now()
    }

    // The number.

    @Test
    fun `a connect brings the number, without the list`() = myWorkWorld(connected = false) {
        assertNull(badge)
        connect()
        assertEquals(4, badge)
        assertEquals(1, count("unread"))
        assertEquals(0, count("notifications"))
    }

    @Test
    fun `without a live connection the screens ask for it`() = myWorkWorld(connected = false) {
        center.openCount()
        later(GATHER_MS)
        assertEquals(4, badge)
        center.openCount()
        later(HOUR)
        assertEquals("it is known", 1, count("unread"))
    }

    @Test
    fun `a new one is counted by the server and stands in the list`() = myWorkWorld {
        look()
        val before = count("notifications")
        comes(5, "elsewhere")
        assertEquals("mention in elsewhere", told()!!.first())
        assertEquals("nothing is added here", 4, badge)
        later(GATHER_MS)
        assertEquals(5, badge)
        assertEquals("the event had the row", before, count("notifications"))
    }

    @Test
    fun `a burst is one request`() = myWorkWorld {
        look()
        val before = count("unread") to count("notifications")
        for (n in 5..30) comes(n)
        for (n in 5..20) readElsewhere(n)
        later(HOUR)
        assertEquals(notifications.unread, badge)
        assertEquals(before.first + 1 to before.second, count("unread") to count("notifications"))
        assertEquals((30 downTo 21) + (4 downTo 1), unreadRows())
    }

    @Test
    fun `a number asked before a change and answered after it is asked for again`() = myWorkWorld {
        held += "unread"
        comes(5)
        later(GATHER_MS)
        for (n in 1..3) readElsewhere(n)
        releaseFirst("unread")
        later(GATHER_MS)
        release("unread")
        later(HOUR)
        assertEquals(2, badge)
        assertEquals(3, count("unread"))
    }

    @Test
    fun `an answer of before a connect is nothing`() = myWorkWorld {
        held += "unread"
        comes(5)
        later(GATHER_MS)
        disconnect()
        readElsewhere(isHeard = false)
        connect()
        asked.last { it.name == "unread" }.gate.complete(Unit)
        now()
        assertEquals("the hanging one holds nothing up", 0, badge)
        release("unread")
        later(HOUR)
        assertEquals(0, badge)
    }

    @Test
    fun `what was read on the web meanwhile is told by the connect`() = myWorkWorld {
        look()
        disconnect()
        readElsewhere(2, isHeard = false)
        readElsewhere(4, isHeard = false)
        assertEquals("offline the last is kept", 4, badge)
        connect()
        assertEquals(2, badge)
        assertEquals(listOf(3, 1), unreadRows())
    }

    @Test
    fun `a failure keeps the number and is repeated with a growing pause`() = myWorkWorld {
        repeat(200) { fail("unread", httpError(500)) }
        comes(5)
        later(GATHER_MS)
        assertEquals(4, badge)
        val before = count("unread")
        later(HOUR)
        assertTrue("${count("unread") - before}", count("unread") - before in 10..18)
        failures.clear()
        later(300_000)
        assertEquals(5, badge)
    }

    @Test
    fun `without a connection nothing is repeated`() = myWorkWorld(connected = false) {
        repeat(9) { fail("unread", java.io.IOException("offline")) }
        center.openCount()
        later(HOUR)
        assertEquals(1, count("unread"))
    }

    @Test
    fun `a pause of the server holds the number back, and what comes meanwhile`() = myWorkWorld {
        fail("unread", httpError(429, """{"retryAfterMs":60000}"""))
        comes(5)
        later(GATHER_MS)
        val before = count("unread")
        comes(6)
        later(59_000)
        assertEquals(before, count("unread"))
        later(1_000)
        assertEquals(6, badge)
        assertEquals(before + 1, count("unread"))
    }

    @Test
    fun `a pause that another request has brought holds it back too`() = myWorkWorld {
        fail("notifications", httpError(429, """{"retryAfterMs":60000}"""))
        center.open()
        now()
        val before = count("unread")
        comes(5)
        later(59_000)
        assertEquals(before, count("unread"))
        later(1_000)
        assertEquals(5, badge)
    }

    @Test
    fun `the next person sees nothing of the last one's`() = myWorkWorld {
        look()
        held += listOf("unread", "read", "read all")
        comes(5)
        later(GATHER_MS)
        markRead(4)
        center.readAll()
        now()
        signOut()
        assertNull(badge)
        assertEquals(app.mobile.notifications.NotificationListState(), state)
        signIn("other")
        notifications.all.clear()
        notifications.all += listOf(ServerNotification(1, "general"), ServerNotification(2, "backend"))
        held -= "unread"
        connect()
        assertEquals(2, badge)
        for (name in listOf("unread", "read", "read all")) release(name)
        later(HOUR)
        assertEquals(2, badge)
        look()
        assertFalse(state.readFailed || state.isReadingAll)
        assertEquals(listOf(2, 1), unreadRows())
    }

    @Test
    fun `the end of a pause asks no second time beside a request that is out`() = myWorkWorld {
        held += "unread"
        comes(5)
        later(GATHER_MS)
        fail("notifications", httpError(429, """{"retryAfterMs":1000}"""))
        center.open()
        now()
        comes(6)
        val before = count("unread")
        later(2_000)
        assertEquals(before, count("unread"))
        release("unread")
        later(GATHER_MS)
        assertEquals(6, badge)
    }

    @Test
    fun `opening the list finds what the events have missed`() = myWorkWorld {
        notifications.all += ServerNotification(5, "general")
        look()
        assertEquals(5, badge)
    }

    @Test
    fun `the reader does not wait for the end of a growing pause`() = myWorkWorld {
        repeat(5) { fail("unread", httpError(500)) }
        comes(5)
        later(200_000)
        failures.clear()
        assertEquals(4, badge)
        center.open()
        now()
        assertEquals(5, badge)
    }

    @Test
    fun `a server that answers again is asked before the pause is over`() = myWorkWorld {
        disconnect()
        notifications.all += ServerNotification(5, "general")
        trouble = { httpError(500) }
        connect()
        assertEquals(4, badge)
        trouble = null
        later(9_000)
        assertEquals(5, badge)
    }

    // New rows.

    @Test
    fun `one that came during a read and was read with all others`() = myWorkWorld {
        held += "notifications"
        center.open()
        now()
        comes(5)
        readElsewhere()
        releaseFirst("notifications")
        assertEquals(emptyList<Int>(), unreadRows())
        assertEquals(5, state.rows!!.size)
    }

    @Test
    fun `what came during one read is not put in after the next`() = myWorkWorld {
        held += "notifications"
        center.open()
        now()
        comes(5)
        release("notifications")
        notifications.all.removeAll { it.n == 5 }
        look()
        assertEquals(listOf(4, 3, 2, 1), unreadRows())
    }

    @Test
    fun `an event before the answer that lacks it, and one after the answer that has it`() = myWorkWorld {
        held += "notifications"
        center.open()
        now()
        comes(5)
        assertNull(told())
        release("notifications")
        assertEquals(listOf(5, 4, 3, 2, 1), unreadRows())
        notifications.all += ServerNotification(6, "general")
        look()
        hear("notification:new", notifications.news(6))
        assertEquals(listOf(6, 5, 4, 3, 2, 1), unreadRows())
    }

    @Test
    fun `a late one takes its place, and one below the pages that are here comes with its page`() = myWorkWorld {
        notifications.all.clear()
        notifications.all += listOf(2, 4, 6, 8).map { ServerNotification(it, "general") }
        notifications.pageSize = 2
        look()
        comes(7)
        assertEquals(listOf(8, 7, 6), unreadRows())
        comes(3)
        assertEquals(listOf(8, 7, 6), unreadRows())
        held += "notifications older"
        center.loadOlder()
        now()
        // Committed after that page was read.
        comes(5)
        release("notifications older")
        assertEquals(listOf(8, 7, 6, 5, 4, 3), unreadRows())
        center.loadOlder()
        now()
        assertEquals(listOf(8, 7, 6, 5, 4, 3, 2), unreadRows())
        comes(1)
        assertEquals("the last page is here", listOf(8, 7, 6, 5, 4, 3, 2, 1), unreadRows())
    }

    @Test
    fun `an event that was written before a loss names nothing after it`() = myWorkWorld {
        look()
        notifications.all += ServerNotification(5, "general")
        val late = notifications.news(5)
        joined -= "WEB"
        held += "notifications"
        hearProject("WEB", isAdded = false)
        hear("notification:new", late)
        assertFalse("${told()}", "mention in general" in told()!!)
        assertEquals("mention hidden", told()!!.first())
        release("notifications")
        later(60_000)
        assertFalse("${told()}", "mention in general" in told()!!)
    }

    @Test
    fun `one that cannot be read brings the list and the number`() = myWorkWorld {
        look()
        notifications.all += ServerNotification(5, "general")
        hear("notification:new", buildJsonObject { put("notification", JsonPrimitive("?")) })
        later(GATHER_MS)
        assertEquals(listOf(5, 4, 3, 2, 1), unreadRows())
        assertEquals(5, badge)
        for (broken in listOf(buildJsonObject { }, buildJsonObject { put("all", true); put("upTo", "soon") })) hear("notification:read", broken)
        assertEquals(5, unreadRows()!!.size)
    }

    // One.

    @Test
    fun `a tapped one is read at once, and the number follows the answer`() = myWorkWorld {
        look()
        held += "read"
        markRead(3)
        assertEquals(listOf(4, 2, 1), unreadRows())
        assertEquals(4, badge)
        markRead(3)
        release("read")
        later(GATHER_MS)
        assertEquals(3, badge)
        markRead(3)
        assertEquals(1, count("read"))
    }

    @Test
    fun `its answer and its event are one request for the number`() = myWorkWorld {
        look()
        val told = mutableListOf<suspend () -> Unit>()
        notifications.publish = { name, payload -> told += { hear(name, payload) } }
        val before = count("unread") to count("notifications")
        markRead(3)
        told.forEach { it() }
        later(HOUR)
        assertEquals(before.first + 1 to before.second, count("unread") to count("notifications"))
    }

    @Test
    fun `one that the server did not take is unread again, and the reader repeats it`() = myWorkWorld {
        look()
        for (failure in listOf(httpError(500), httpError(429), java.io.IOException("offline"), httpError(404, ""))) {
            fail("read", failure)
            markRead(3)
            assertEquals("$failure", listOf(4, 3, 2, 1), unreadRows())
            assertTrue(state.readFailed)
        }
        val before = count("read")
        later(HOUR)
        assertEquals("nothing repeats it by itself", before, count("read"))
        assertEquals(4, badge)
        center.retryRead()
        now()
        assertFalse(state.readFailed)
        later(GATHER_MS)
        assertEquals(3, badge)
    }

    @Test
    fun `a lost answer is made up for by the event`() = myWorkWorld {
        look()
        fail("read", java.io.IOException("reset"))
        markRead(3)
        assertTrue(state.readFailed)
        readElsewhere(3)
        assertFalse(state.readFailed)
        assertEquals(listOf(4, 2, 1), unreadRows())
    }

    @Test
    fun `one that is not there any more goes with the next list`() = myWorkWorld {
        look()
        notifications.all.removeAll { it.n == 3 }
        markRead(3)
        assertFalse(state.readFailed)
        later(GATHER_MS)
        assertEquals(listOf(4, 2, 1), unreadRows())
        assertEquals(3, badge)
    }

    @Test
    fun `a list asked before a reading does not take it back`() = myWorkWorld {
        look()
        held += "notifications"
        center.open()
        now()
        markRead(3)
        readElsewhere(2)
        release("notifications")
        assertEquals(listOf(4, 1), unreadRows())
    }

    @Test
    fun `a reading that overtakes its notification counts`() = myWorkWorld {
        look()
        notifications.all += ServerNotification(5, "general")
        val late = notifications.news(5)
        readElsewhere(5)
        hear("notification:new", late)
        assertEquals(listOf(4, 3, 2, 1), unreadRows())
        assertEquals(5, state.rows!!.size)
    }

    // All.

    @Test
    fun `all are read by the server's moment, and one that comes meanwhile stays unread`() = myWorkWorld {
        look()
        held += "read all"
        center.readAll()
        now()
        assertTrue(state.isReadingAll)
        assertEquals("nothing is guessed", listOf(4, 3, 2, 1), unreadRows())
        center.readAll()
        comes(5)
        release("read all")
        assertEquals(listOf(5), unreadRows())
        assertFalse(state.isReadingAll)
        later(GATHER_MS)
        assertEquals(1, badge)
        assertTrue(state.hasUnread)
        assertEquals(1, count("read all"))
    }

    @Test
    fun `its answer and its event read the list once`() = myWorkWorld {
        look()
        val told = mutableListOf<suspend () -> Unit>()
        notifications.publish = { name, payload -> told += { hear(name, payload) } }
        val before = count("unread") to count("notifications")
        center.readAll()
        now()
        told.forEach { it() }
        later(HOUR)
        assertEquals(before.first + 1 to before.second + 1, count("unread") to count("notifications"))
        assertEquals(emptyList<Int>(), unreadRows())
        assertEquals(0, badge)
        assertFalse(state.hasUnread)
        center.readAll()
        now()
        assertEquals("there is nothing to read", 1, count("read all"))
    }

    @Test
    fun `a list on its way at that moment does not take it back`() = myWorkWorld {
        look()
        held += "notifications"
        center.open()
        now()
        readElsewhere()
        releaseFirst("notifications")
        assertEquals("the old answer", emptyList<Int>(), unreadRows())
        release("notifications")
        assertEquals(emptyList<Int>(), unreadRows())
    }

    /** Its time is of before the moment, and the server had not committed it then. */
    @Test
    fun `one that is committed late stays unread`() = myWorkWorld {
        notifications.clock = { createdAt(6) }
        look()
        readElsewhere()
        comes(5)
        later(GATHER_MS)
        assertEquals(listOf(5), unreadRows())
        assertEquals(1, badge)
        // The same with a row that the phone has before it hears of the reading.
        notifications.all += ServerNotification(6, "general")
        val news = notifications.news(6)
        hear("notification:new", news)
        hear("notification:read", buildJsonObject { put("all", true); put("upTo", "${createdAt(7).toInstant()}") })
        later(GATHER_MS)
        assertEquals("the list decides", listOf(6, 5), unreadRows())
    }

    @Test
    fun `all that fails is told and repeated by the reader alone`() = myWorkWorld {
        look()
        fail("read all", httpError(500))
        center.readAll()
        now()
        assertTrue(state.readFailed)
        assertEquals(listOf(4, 3, 2, 1), unreadRows())
        later(HOUR)
        assertEquals(1, count("read all"))
        center.retryRead()
        now()
        later(GATHER_MS)
        assertFalse(state.readFailed)
        assertEquals(0, badge)
    }

    @Test
    fun `a failure is over once all was read elsewhere`() = myWorkWorld {
        look()
        fail("read all", httpError(500))
        center.readAll()
        now()
        readElsewhere()
        later(GATHER_MS)
        assertFalse(state.readFailed)
        comes(5)
        later(GATHER_MS)
        assertFalse("the new one is no part of it", state.readFailed)
    }

    @Test
    fun `all of them, also those that are not here`() = myWorkWorld {
        notifications.all.clear()
        notifications.all += listOf(ServerNotification(1, "general"), ServerNotification(2, "general", isRead = true))
        notifications.pageSize = 1
        look()
        assertEquals(emptyList<Int>(), unreadRows())
        assertTrue(state.hasUnread)
        center.readAll()
        later(GATHER_MS)
        assertEquals(0, badge)
        assertFalse(state.hasUnread)
    }

    /** Neither the list on screen nor a page further down marks anything. */
    @Test
    fun `looking marks nothing`() = myWorkWorld {
        notifications.pageSize = 2
        look()
        center.loadOlder()
        later(HOUR)
        assertEquals(0, count("read") + count("read all"))
        assertEquals(4, badge)
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}
