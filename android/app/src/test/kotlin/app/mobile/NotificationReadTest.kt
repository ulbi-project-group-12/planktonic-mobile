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

    @Test
    fun `a retry that waits is not sent without a connection, and the connect asks`() = myWorkWorld {
        fail("unread", httpError(500))
        comes(5)
        later(GATHER_MS)
        val before = count("unread")
        disconnect()
        later(HOUR)
        assertEquals(before, count("unread"))
        connect()
        assertEquals(5, badge)
        assertEquals(before + 1, count("unread"))
    }

    @Test
    fun `neither an event nor the end of a pause asks without a connection`() = myWorkWorld {
        val before = count("unread")
        comes(5)
        disconnect()
        later(HOUR)
        assertEquals(before, count("unread"))
        connect()
        fail("unread", httpError(429, """{"retryAfterMs":60000}"""))
        comes(6)
        later(GATHER_MS)
        disconnect()
        val limited = count("unread")
        later(HOUR)
        assertEquals(limited, count("unread"))
    }

    @Test
    fun `what the reader does asks also without a connection`() = myWorkWorld {
        look()
        disconnect()
        notifications.all += ServerNotification(5, "general")
        look()
        assertEquals(5, badge)
        markRead(3)
        later(GATHER_MS)
        assertEquals(4, badge)
        fail("unread", httpError(500))
        look()
        assertEquals(4, badge)
        markRead(2)
        later(GATHER_MS)
        assertEquals("the failure before it holds nothing up", 3, badge)
        center.readAll()
        later(GATHER_MS)
        assertEquals(0, badge)
    }

    @Test
    fun `opening the list during a retry asks behind it`() = myWorkWorld {
        fail("unread", httpError(500))
        comes(5)
        later(GATHER_MS)
        held += "unread"
        later(10_000)
        val before = count("unread")
        notifications.all += ServerNotification(6, "general")
        center.open()
        center.open()
        later(GATHER_MS)
        assertEquals("the retry is still out", before, count("unread"))
        release("unread")
        later(GATHER_MS)
        assertEquals(6, badge)
        assertEquals(before + 1, count("unread"))
        assertEquals(1, notifications.mostCounting)
    }

    @Test
    fun `a retry that fails keeps back no request of the reader`() = myWorkWorld {
        fail("unread", httpError(500), httpError(500))
        comes(5)
        later(GATHER_MS)
        held += "unread"
        later(10_000)
        center.open()
        release("unread")
        assertEquals(5, badge)
        assertEquals(1, notifications.mostCounting)
    }

    @Test
    fun `a connect ends the request that is out and asks after it`() = myWorkWorld {
        held += "unread"
        comes(5)
        later(GATHER_MS)
        readElsewhere(isHeard = false)
        disconnect()
        connect()
        disconnect()
        connect()
        release("unread")
        later(HOUR)
        assertEquals(0, badge)
        assertEquals(1, notifications.mostCounting)
    }

    @Test
    fun `after an outage the reader's own reading brings the number, but not in a pause`() = myWorkWorld {
        look()
        for (press in listOf<suspend () -> Unit>({ markRead(4) }, { center.readAll() })) {
            fail("unread", *Array(6) { httpError(500) })
            comes(5 + count("read"))
            later(400_000)
            val before = count("unread")
            failures.clear()
            press()
            later(GATHER_MS)
            assertEquals(before + 1, count("unread"))
            assertEquals(notifications.unread, badge)
        }
        fail("unread", httpError(429, """{"retryAfterMs":60000}"""))
        comes(8)
        later(GATHER_MS)
        val before = count("unread")
        markRead(8)
        later(50_000)
        assertEquals(before, count("unread"))
        later(10_000)
        assertEquals(before + 1, count("unread"))
        assertEquals(0, badge)
    }

    @Test
    fun `a press just before the drop is still asked for, but not after a pause`() = myWorkWorld {
        look()
        markRead(4)
        disconnect()
        later(GATHER_MS)
        assertEquals(3, badge)
        connect()
        fail("unread", httpError(429, """{"retryAfterMs":60000}"""))
        comes(5)
        later(GATHER_MS)
        markRead(5)
        later(GATHER_MS)
        val before = count("unread")
        disconnect()
        later(HOUR)
        assertEquals(before, count("unread"))
    }

    @Test
    fun `a steady stream of events does not put the number off`() = myWorkWorld {
        for (n in 5..9) {
            comes(n)
            later(GATHER_MS / 2)
        }
        assertTrue("$badge", badge!! >= 8)
    }

    @Test
    fun `all that is read on the web is no longer counted`() = myWorkWorld {
        readElsewhere()
        later(GATHER_MS)
        assertEquals(0, badge)
    }

    @Test
    fun `once a pause is over the next event is not slower`() = myWorkWorld {
        fail("unread", httpError(429, """{"retryAfterMs":1000}"""))
        comes(5)
        later(GATHER_MS + 1_000)
        assertEquals(5, badge)
        comes(6)
        later(GATHER_MS)
        assertEquals(6, badge)
    }

    /** One after the other on the same phone. The ids are the same here, so whatever is left of the last person shows. */
    private fun nextPerson(ofLast: suspend MyWorkWorld.() -> Unit, ofNext: suspend MyWorkWorld.() -> Unit) = myWorkWorld {
        notifications.clock = { createdAt(6) }
        look()
        ofLast()
        signOut()
        signIn("other")
        failures.clear()
        notifications.all.clear()
        notifications.all += (1..4).map { ServerNotification(it, "general") }
        ofNext()
    }

    @Test
    fun `a pause of the last person holds back nothing of the next one`() = nextPerson(
        {
            fail("unread", httpError(429, """{"retryAfterMs":$HOUR}"""))
            comes(5)
            later(GATHER_MS)
        },
        {
            connect()
            assertEquals(4, badge)
        },
    )

    @Test
    fun `a repeat of the last person holds back nothing of the next one`() = nextPerson(
        {
            fail("unread", *Array(6) { httpError(500) })
            comes(5)
            later(400_000)
        },
        {
            center.openCount()
            later(GATHER_MS)
            assertEquals(4, badge)
        },
    )

    @Test
    fun `a request of the last person holds back nothing of the next one`() = nextPerson(
        {
            held += "unread"
            comes(5)
            later(GATHER_MS)
        },
        {
            held -= "unread"
            center.openCount()
            later(GATHER_MS)
            assertEquals(4, badge)
        },
    )

    @Test
    fun `what the last person read, could not read or was reading is unread for the next one`() = nextPerson(
        {
            markRead(1)
            fail("read", httpError(500))
            markRead(2)
            held += "read"
            markRead(3)
        },
        {
            look()
            assertEquals(listOf(4, 3, 2, 1), unreadRows())
            assertFalse(state.readFailed)
        },
    )

    @Test
    fun `the same moment of two persons is not the same reading`() = nextPerson(
        {
            center.readAll()
            later(GATHER_MS)
            assertEquals(emptyList<Int>(), unreadRows())
        },
        {
            look()
            held += "notifications"
            center.readAll()
            now()
            assertEquals(emptyList<Int>(), unreadRows())
        },
    )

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

    /** The workspace is open again by then, so only the moment of the list tells. */
    @Test
    fun `an event that was written before a workspace was closed names nothing after it`() = myWorkWorld {
        look()
        notifications.all += ServerNotification(5, "general")
        val late = notifications.news(5)
        isMember = false
        tasks.closeWorkspace("team", tasks.asking())
        now()
        held += "notifications"
        isMember = true
        readChats()
        now()
        hear("notification:new", late)
        assertEquals("mention hidden", told()!!.first())
        release("notifications")
        assertEquals("mention in general", told()!!.first())
    }

    @Test
    fun `a project that comes back is read again for a row that an event brought`() = myWorkWorld {
        notifications.all.clear()
        notifications.all += ServerNotification(4, "elsewhere")
        look()
        comes(5)
        held += "notifications"
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        assertEquals("mention hidden", told()!!.first())
        val before = count("notifications")
        joined += "WEB"
        hearProject("WEB", isAdded = true)
        releaseFirst("notifications")
        assertEquals("the answer may be from before the return", before + 1, count("notifications"))
        release("notifications")
        assertEquals("mention in general", told()!!.first())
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

    /** A row, one that came by an event after it was read, and one whose list is on its way. */
    @Test
    fun `a thousand other readings take none back`() = myWorkWorld {
        suspend fun others(from: Int) = repeat(1_100) { hear("notification:read", notifications.readOne(from + it)) }
        look()
        markRead(3)
        notifications.all += ServerNotification(5, "general")
        val late = notifications.news(5)
        readElsewhere(5)
        hear("notification:new", late)
        others(from = 1_000)
        assertEquals(listOf(4, 2, 1), unreadRows())
        held += "notifications"
        center.open()
        now()
        readElsewhere(2)
        others(from = 3_000)
        release("notifications")
        assertEquals(listOf(4, 1), unreadRows())
    }

    @Test
    fun `a failure is over when the next try finds the row gone`() = myWorkWorld {
        look()
        fail("read", httpError(500), httpError(404, """{"code":"notification.not_found"}"""))
        markRead(3)
        assertTrue(state.readFailed)
        held += "notifications"
        center.retryRead()
        now()
        assertFalse(state.readFailed)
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
    fun `the event of a "Read all" that is known does not touch one that was committed late`() = myWorkWorld {
        notifications.clock = { createdAt(6) }
        look()
        val told = mutableListOf<suspend () -> Unit>()
        notifications.publish = { name, payload -> told += { hear(name, payload) } }
        center.readAll()
        now()
        comes(5)
        later(GATHER_MS)
        assertEquals(listOf(5), unreadRows())
        val before = count("notifications")
        told.forEach { it() }
        later(GATHER_MS)
        assertEquals(listOf(5), unreadRows())
        assertEquals(before, count("notifications"))
        // Also when there was another one in between. That may as well be news, so the list is asked.
        notifications.all.replaceAll { it.copy(isRead = true) }
        hear("notification:read", notifications.readAllAt(createdAt(7)))
        notifications.clock = { createdAt(8) }
        comes(6)
        later(GATHER_MS)
        val asked = count("notifications")
        held += "notifications"
        told.forEach { it() }
        later(GATHER_MS)
        assertEquals(asked + 1, count("notifications"))
        assertEquals(listOf(6), unreadRows())
        release("notifications")
        assertEquals(listOf(6), unreadRows())
    }

    /** One of before that moment that was committed after it: unread on the server, whichever of the answer and the event comes second. */
    @Test
    fun `the second of the answer and the event does not touch one that was committed between them`() {
        for (isEventFirst in listOf(true, false)) for (isListRead in listOf(true, false)) myWorkWorld {
            notifications.clock = { createdAt(6) }
            look()
            val event = notifications.readAllAt(createdAt(6))
            notifications.publish = { _, _ -> }
            held += "read all"
            center.readAll()
            now()
            val steps = listOf<suspend () -> Unit>({ hear("notification:read", event) }, { release("read all") }).let { if (isEventFirst) it else it.reversed() }
            notifications.all += ServerNotification(5, "general")
            held += "notifications"
            steps[0]()
            if (isListRead) release("notifications")
            steps[1]()
            release("notifications")
            later(HOUR)
            val story = "event first: $isEventFirst, list read: $isListRead"
            assertEquals(story, listOf(5), unreadRows())
            assertEquals(story, 1, badge)
        }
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
