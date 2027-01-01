package app.mobile

import java.net.UnknownHostException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

fun CoroutineScope.launchCatching(block: suspend () -> Unit) = launch { runCatching { block() } }

/** The mentions half of "My work" (UL-661): what brings the mentions, and what takes them away. */
class MentionRepositoryTest {
    private fun MyWorkWorld.many(count: Int) {
        mentions.clear()
        mentions += (1..count).map { ServerMention(it, "general") }
    }

    /** Somebody else asked, "Open original" say, and nothing of that channel is on this device. */
    @Test
    fun `a refusal of a channel that is not here takes its mentions at once`() = myWorkWorld {
        appear()
        held += "mentions"
        hidden += "general"
        messages.closedChannels.refuse("${idOf("general")}", app.mobile.chats.ChannelAsk.Press, signIn, onlyIfHere = true)
        now()
        assertEquals(listOf(3, 2), numbers())
    }

    @Test
    fun `appearing reads the newest page`() = myWorkWorld {
        held += "mentions"
        appear()
        assertTrue(list!!.loading)
        assertNull(numbers())
        release("mentions")
        assertEquals(listOf(3, 2, 1), numbers())
        assertFalse(list!!.loading)
        assertFalse(list!!.hasOlder)
        val (direct, backend) = list!!.mentions!!
        assertNull(direct.channelName)
        assertEquals("backend", backend.channelName)
        assertEquals(2L, backend.seq)
        assertEquals("Ada", backend.authorName)
    }

    @Test
    fun `a reply has its thread and a row without a number is left out`() = myWorkWorld {
        mentions += ServerMention(4, "general", isReply = true, kind = "HERE")
        appear()
        val reply = list!!.mentions!!.first()
        assertNull(reply.seq)
        assertEquals("${idOf("root:4")}", reply.threadRootId)
        assertTrue(reply.isOfAll)
        assertFalse(list!!.mentions!![1].isOfAll)
    }

    @Test
    fun `older mentions follow without doubles`() = myWorkWorld {
        pageSize = 3
        many(8)
        appear()
        assertEquals(listOf(8, 7, 6), numbers())
        assertTrue(list!!.hasOlder)
        held += "mentions older"
        mentioned.loadOlder()
        mentioned.loadOlder()
        now()
        assertTrue(list!!.loadingOlder)
        release("mentions older")
        assertEquals((8 downTo 3).toList(), numbers())
        assertEquals(1, count("mentions older"))
        mentioned.loadOlder()
        now()
        assertEquals((8 downTo 1).toList(), numbers())
        assertFalse(list!!.hasOlder)
        mentioned.loadOlder()
        now()
        assertEquals(2, count("mentions older"))
    }

    /** UL-1122 */
    @Test
    fun `an older page that fails without a connection takes nothing`() = myWorkWorld {
        pageSize = 3
        many(5)
        appear()
        disconnect()
        fail("mentions older", httpError(500))
        mentioned.loadOlder()
        now()
        assertTrue(list!!.olderFailed)
        assertEquals(listOf(5, 4, 3), numbers())
    }

    @Test
    fun `a failed older page keeps the rows`() = myWorkWorld {
        pageSize = 3
        many(5)
        appear()
        fail("mentions older", httpError(500))
        mentioned.loadOlder()
        now()
        assertTrue(list!!.olderFailed)
        assertFalse(list!!.failed)
        assertEquals(listOf(5, 4, 3), numbers())
        mentioned.loadOlder()
        now()
        assertFalse(list!!.olderFailed)
        assertEquals((5 downTo 1).toList(), numbers())
    }

    @Test
    fun `a read again has all pages that were loaded`() = myWorkWorld {
        pageSize = 3
        many(8)
        appear()
        mentioned.loadOlder()
        now()
        leave()
        many(9)
        held += "mentions older"
        appear()
        assertEquals("nothing changes before all is there", (8 downTo 3).toList(), numbers())
        release("mentions older")
        assertEquals((9 downTo 4).toList(), numbers())
        assertTrue(list!!.hasOlder)
    }

    @Test
    fun `a failure that says nothing keeps the mentions`() = myWorkWorld {
        fail("mentions", httpError(503))
        appear()
        assertNull(numbers())
        assertTrue(list!!.failed)
        mentioned.openList("team")
        now()
        assertFalse(list!!.failed)
        for (nothing in listOf(httpError(500), bareError(403), bareError(404), httpError(403, """{"code":"auth.email_not_verified"}"""), UnknownHostException())) {
            fail("mentions", nothing)
            mentioned.openList("team")
            now()
            assertEquals("$nothing", listOf(3, 2, 1), numbers())
            assertTrue(list!!.failed)
            assertFalse(tasks.current(signIn, "team").isRefused)
        }
        assertEquals(7, count("mentions"))
    }

    @Test
    fun `a limit holds what goes out by itself`() = myWorkWorld {
        appear()
        fail("mentions", httpError(429))
        mentioned.openList("team")
        now()
        val before = count("mentions")
        change(1) { it.copy(text = "edited 1") }
        change(2) { it.copy(text = "edited 2") }
        assertEquals(before, count("mentions"))
        mentioned.openList("team")
        now()
        assertEquals("the reader asks", before + 1, count("mentions"))
        change(1) { it.copy(text = "again 1") }
        later(20_000)
        assertEquals("once the time is over", before + 2, count("mentions"))
        assertEquals("again 1", list!!.mentions!!.last().excerpt)
    }

    @Test
    fun `a connect reads again`() = myWorkWorld {
        appear()
        disconnect()
        connect()
        assertEquals(2, count("mentions"))
        leave()
        disconnect()
        connect()
        assertEquals(2, count("mentions"))
    }

    @Test
    fun `a refused read closes the workspace`() = myWorkWorld {
        appear()
        isMember = false
        fail("projects", *Array(9) { httpError(503) })
        mentioned.openList("team")
        now()
        assertNull(numbers())
        assertNull(keys())
        assertTrue(tasks.current(signIn, "team").isRefused)
        assertTrue(list!!.isClosed)
    }

    @Test
    fun `a refusal of the workspace takes the mentions`() = myWorkWorld {
        appear()
        held += "mentions"
        mentioned.openList("team")
        now()
        isMember = false
        fail("projects", *Array(9) { httpError(503) })
        scope.launchCatching { conversations.members("team") }
        now()
        assertNull(numbers())
        releaseFirst("mentions")
        assertNull("asked before the refusal", numbers())
    }

    @Test
    fun `mentions come back with the workspace`() = myWorkWorld {
        appear()
        isMember = false
        scope.launchCatching { conversations.members("team") }
        now()
        assertNull(numbers())
        isMember = true
        readChats()
        assertEquals(listOf(3, 2, 1), numbers())
        assertFalse(list!!.isClosed)
        assertFalse(list!!.failed)
    }

    @Test
    fun `a removed channel takes its mentions`() = myWorkWorld {
        appear()
        held += "mentions"
        hidden += "general"
        hearRemoved("general")
        assertEquals(listOf(3, 2), numbers())
        release("mentions")
        assertEquals(listOf(3, 2), numbers())
    }

    @Test
    fun `a channel that a list lacks takes its mentions`() = myWorkWorld {
        appear()
        held += listOf("mentions", "page general")
        hidden += "general"
        readChats()
        assertEquals(listOf(3, 2), numbers())
    }

    @Test
    fun `a refused channel takes its mentions`() = myWorkWorld {
        appear()
        hidden += "general"
        held += "mentions"
        scope.launchCatching { messages.refreshLatest("${idOf("general")}") }
        now()
        assertEquals(listOf(3, 2), numbers())
    }

    @Test
    fun `an opened channel brings its mentions back`() = myWorkWorld {
        appear()
        hidden += "general"
        scope.launchCatching { messages.refreshLatest("${idOf("general")}") }
        now()
        assertEquals(listOf(3, 2), numbers())
        hidden -= "general"
        scope.launchCatching { messages.refreshLatest("${idOf("general")}") }
        now()
        assertEquals(listOf(3, 2, 1), numbers())
    }

    @Test
    fun `a lost project takes the mentions of its channels`() = myWorkWorld {
        appear()
        held += "mentions"
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        assertEquals(listOf(3, 2), numbers())
        release("mentions")
        assertEquals(listOf(3, 2), numbers())
    }

    @Test
    fun `a lost project takes the mentions of channels that nobody can place`() = myWorkWorld(connected = false) {
        appear()
        held += "mentions"
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        assertEquals("only the direct message is certain", listOf(3), numbers())
        release("mentions")
        assertEquals(listOf(3, 2), numbers())
    }

    @Test
    fun `an answer from before a loss brings nothing of it`() = myWorkWorld {
        held += "mentions"
        appear()
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        hidden += "backend"
        hearRemoved("backend")
        releaseFirst("mentions")
        assertEquals(listOf(3), numbers())
        release("mentions")
        assertEquals(listOf(3), numbers())
    }

    @Test
    fun `a deleted message leaves at once`() = myWorkWorld {
        appear()
        held += "mentions"
        mentioned.openList("team")
        now()
        change(1) { it.copy(isDeleted = true) }
        assertEquals(listOf(3, 2), numbers())
        releaseFirst("mentions")
        assertEquals(listOf(3, 2), numbers())
    }

    @Test
    fun `a deleted reply leaves at once`() = myWorkWorld {
        mentions += ServerMention(4, "general", isReply = true)
        appear()
        assertEquals(listOf(4, 3, 2, 1), numbers())
        change(4) { it.copy(isDeleted = true) }
        assertEquals(listOf(3, 2, 1), numbers())
    }

    @Test
    fun `an edited message is read again`() = myWorkWorld {
        appear()
        change(1) { it.copy(text = "other words 1") }
        assertEquals("other words 1", list!!.mentions!!.last().excerpt)
        assertEquals(2, count("mentions"))
        mentions += ServerMention(9, "general")
        leave()
        change(9) { it.copy(text = "unseen 9") }
        assertEquals("not on screen", 2, count("mentions"))
    }

    @Test
    fun `an edit while the list is out is read after it`() = myWorkWorld {
        held += "mentions"
        appear()
        change(1) { it.copy(text = "other words 1") }
        assertEquals(1, count("mentions"))
        release("mentions")
        assertEquals("other words 1", list!!.mentions!!.last().excerpt)
        assertEquals(2, count("mentions"))
    }

    @Test
    fun `an edit is no reason for reads without end`() = myWorkWorld {
        appear()
        fail("mentions", *Array(50) { httpError(500) })
        change(1) { it.copy(text = "other words 1") }
        repeat(20) { later(60_000) }
        assertEquals(2, count("mentions"))
        assertTrue(list!!.failed)
    }

    @Test
    fun `mentions only in closed channels are told`() = myWorkWorld {
        mentions.removeAll { it.channel != "general" }
        appear()
        hidden += "general"
        scope.launchCatching { messages.refreshLatest("${idOf("general")}") }
        now()
        assertEquals(emptyList<Int>(), numbers())
        assertTrue(list!!.hidesClosed)
    }

    @Test
    fun `nothing of one account shows in the next`() = myWorkWorld {
        appear()
        held += "mentions"
        mentioned.openList("team")
        now()
        signOut()
        assertNull(list)
        signIn("next")
        release("mentions")
        assertNull(list?.mentions)
        mentions.clear()
        appear()
        assertEquals(emptyList<Int>(), numbers())
    }

    @Test
    fun `another workspace has its own mentions`() = myWorkWorld {
        held += "mentions"
        appear()
        mentioned.openWorkspace("other")
        now()
        assertEquals("other", list!!.slug)
        releaseFirst("mentions")
        assertEquals(emptyList<Int>(), numbers())
    }

    @Test
    fun `an older answer never replaces a newer one`() = myWorkWorld {
        held += "mentions"
        appear()
        change(1, isHeard = false) { it.copy(text = "changed 1") }
        connect()
        assertEquals(2, count("mentions"))
        asked.last { it.name == "mentions" }.gate.complete(Unit)
        now()
        assertEquals("changed 1", list!!.mentions!!.last().excerpt)
        releaseFirst("mentions")
        assertEquals("changed 1", list!!.mentions!!.last().excerpt)
    }

    @Test
    fun `an answer from before the refusal of the workspace shows nothing once it is open`() = myWorkWorld {
        held += "mentions"
        appear()
        isMember = false
        readChats()
        assertTrue(list!!.isClosed)
        isMember = true
        readChats()
        assertFalse(list!!.isClosed)
        assertEquals("the read that follows the opening", 2, count("mentions"))
        releaseFirst("mentions")
        assertNull(numbers())
        release("mentions")
        assertEquals(listOf(3, 2, 1), numbers())
    }

    @Test
    fun `a list alone does not open a closed channel`() = myWorkWorld {
        appear()
        hidden += "general"
        held += "page general"
        scope.launchCatching { messages.refreshLatest("${idOf("general")}") }
        now()
        releaseFirst("page general")
        hidden -= "general"
        mentioned.openList("team")
        now()
        assertEquals("the server lists it again, and its messages were not read yet", listOf(3, 2), numbers())
        assertTrue(list!!.hidesClosed)
    }

    @Test
    fun `a returned project brings its mentions back`() = myWorkWorld {
        appear()
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        readChats()
        assertEquals(listOf(3, 2), numbers())
        joined += "WEB"
        hearProject("WEB", isAdded = true)
        readChats()
        assertEquals(listOf(3, 2, 1), numbers())
    }

    @Test
    fun `a project without tasks of the reader brings its mentions back too`() = myWorkWorld {
        tasksOf.removeAll { it.project.key == "WEB" }
        appear()
        joined -= "WEB"
        readChats()
        assertEquals(listOf(3, 2), numbers())
        joined += "WEB"
        readChats()
        assertEquals(listOf(3, 2, 1), numbers())
    }

    @Test
    fun `lists that change nothing do not read the mentions`() = myWorkWorld {
        appear()
        val before = count("mentions")
        repeat(5) { readChats() }
        assertEquals(before, count("mentions"))
    }

    @Test
    fun `a workspace that opens during a limit offers to try again`() = myWorkWorld {
        appear()
        fail("mentions", httpError(429))
        mentioned.openList("team")
        now()
        isMember = false
        scope.launchCatching { conversations.members("team") }
        now()
        isMember = true
        readChats()
        assertFalse(list!!.isClosed)
        assertNull(numbers())
        assertTrue("it says so", list!!.failed)
        assertFalse(list!!.loading)
        later(20_000)
        assertEquals(listOf(3, 2, 1), numbers())
        assertFalse(list!!.failed)
    }

    @Test
    fun `a project that is new in the list brings its mentions`() = myWorkWorld(connected = false) {
        joined -= "WEB"
        readChats()
        appear()
        assertEquals(listOf(3, 2), numbers())
        joined += "WEB"
        readChats()
        assertEquals(listOf(3, 2, 1), numbers())
    }
}
