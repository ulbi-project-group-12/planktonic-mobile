package app.mobile

import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskRoute
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The tasks half of "My work" (UL-661): what brings the reader's tasks, and what takes them away. */
class MyTasksTest {
    private val all = listOf("CORE-1", "WEB-1", "WEB-2")
    private fun noWorkspace() = httpError(404, """{"code":"workspace.not_found"}""")

    @Test
    fun `appearing reads my tasks`() = myWorkWorld {
        assertNull(mine)
        held += "mine"
        appear()
        assertTrue(mine!!.loading)
        assertNull(keys())
        release("mine")
        assertEquals(all, keys())
        assertFalse(mine!!.loading)
        assertEquals(1, count("mine"))
    }

    @Test
    fun `tasks are grouped by project in the order of the server`() = myWorkWorld {
        appear()
        assertEquals(listOf("Core" to listOf("CORE-1"), "Web" to listOf("WEB-1", "WEB-2")), mine!!.byProject.map { it.name to it.items.map { task -> task.key } })
    }

    @Test
    fun `rows stay while they are read again`() = myWorkWorld {
        appear()
        leave()
        tasksOf.removeAt(1)
        held += "mine"
        appear()
        assertEquals(all, keys())
        release("mine")
        assertEquals(listOf("CORE-1", "WEB-2"), keys())
    }

    @Test
    fun `a burst is one read more`() = myWorkWorld {
        held += "mine"
        appear()
        repeat(5) { hearTask("WEB-1") }
        tasks.readMine("team")
        release("mine")
        assertEquals(2, count("mine"))
        assertEquals(all, keys())
    }

    @Test
    fun `an older answer never replaces a newer one`() = myWorkWorld {
        held += "mine"
        appear()
        tasksOf.clear()
        tasksOf += myTask("WEB", 9)
        hearTask("WEB-9")
        release("mine")
        assertEquals(listOf("WEB-9"), keys())
    }

    @Test
    fun `a failure that says nothing keeps the rows`() = myWorkWorld {
        fail("mine", httpError(503))
        appear()
        assertNull(keys())
        assertEquals(TaskFailure.UNAVAILABLE, mine!!.failure)
        tasks.readMine("team")
        now()
        assertEquals(all, keys())
        assertNull(mine!!.failure)
        for (nothing in listOf(httpError(500), bareError(403), bareError(404), httpError(403, """{"code":"auth.email_not_verified"}"""), UnknownHostException())) {
            fail("mine", nothing)
            tasks.readMine("team")
            now()
            assertEquals(all, keys())
            assertTrue("$nothing", mine!!.failure?.isLoss == false)
            assertFalse(tasks.current(signIn, "team").isRefused)
        }
        assertEquals(7, count("mine"))
    }

    @Test
    fun `a failure does not open a refused workspace`() = myWorkWorld {
        appear()
        isMember = false
        tasks.readMine("team")
        now()
        isMember = true
        for (nothing in listOf(httpError(500), bareError(404), httpError(403, """{"code":"auth.email_not_verified"}"""), UnknownHostException())) {
            fail("mine", nothing)
            tasks.readMine("team")
            now()
            assertTrue("$nothing", tasks.current(signIn, "team").isRefused)
            assertNull(keys())
        }
    }

    @Test
    fun `a refused read closes the workspace`() = myWorkWorld {
        appear()
        isMember = false
        fail("projects", *Array(9) { httpError(503) })
        tasks.readMine("team")
        now()
        assertNull(keys())
        assertTrue(tasks.current(signIn, "team").isRefused)
        assertTrue(messages.closedChannels.isRefusedWorkspace("team"))
        assertNull(numbers())
    }

    @Test
    fun `a refusal of the workspace to another request takes the rows`() = myWorkWorld {
        appear()
        isMember = false
        fail("projects", *Array(9) { httpError(503) })
        scopeOfPeople()
        assertNull(keys())
        assertTrue(tasks.current(signIn, "team").isRefused)
    }

    private fun MyWorkWorld.scopeOfPeople() {
        scope.launchCatching { conversations.members("team") }
        now()
    }

    @Test
    fun `an answer from before the refusal shows nothing`() = myWorkWorld {
        held += "mine"
        appear()
        isMember = false
        fail("projects", *Array(9) { httpError(503) })
        scopeOfPeople()
        releaseFirst("mine")
        assertNull(keys())
        assertTrue(tasks.current(signIn, "team").isRefused)
    }

    @Test
    fun `try again asks and lets in`() = myWorkWorld {
        appear()
        isMember = false
        fail("projects", *Array(9) { httpError(503) })
        scopeOfPeople()
        fail("mine", httpError(500))
        tasks.readMine("team")
        now()
        assertTrue("a failure does not open a refused workspace", tasks.current(signIn, "team").isRefused)
        isMember = true
        tasks.readMine("team")
        now()
        assertFalse(tasks.current(signIn, "team").isRefused)
        assertEquals(all, keys())
    }

    @Test
    fun `the rows come back when the workspace opens`() = myWorkWorld {
        appear()
        isMember = false
        scopeOfPeople()
        assertNull(keys())
        isMember = true
        readChats()
        assertEquals(all, keys())
    }

    @Test
    fun `a lost project takes its rows`() = myWorkWorld {
        appear()
        held += "mine"
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        assertEquals(listOf("CORE-1"), keys())
        release("mine")
        assertEquals(listOf("CORE-1"), keys())
    }

    @Test
    fun `a refused card takes the rows of its project`() = myWorkWorld {
        appear()
        held += "mine"
        joined -= "WEB"
        tasks.readCard("team", TaskRoute("WEB", "WEB-1"))
        now()
        assertEquals(listOf("CORE-1"), keys())
    }

    @Test
    fun `without a task left it is read again before it says so`() = myWorkWorld {
        tasksOf.removeAll { it.project.key == "CORE" }
        appear()
        held += "mine"
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        assertNull(keys())
        assertTrue(mine!!.loading)
        release("mine")
        assertEquals(emptyList<String>(), keys())
    }

    @Test
    fun `a list without the project takes its rows`() = myWorkWorld(connected = false) {
        appear()
        joined -= "WEB"
        held += "mine"
        readChats()
        assertEquals(listOf("CORE-1"), keys())
    }

    @Test
    fun `a project the admin is not in takes its rows`() = myWorkWorld(connected = false) {
        isAdmin = true
        appear()
        joined -= "WEB"
        held += "mine"
        readChats()
        assertEquals(listOf("CORE-1"), keys())
    }

    @Test
    fun `an answer from before the loss of a project brings no rows of it`() = myWorkWorld {
        held += "mine"
        appear()
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        releaseFirst("mine")
        assertEquals(listOf("CORE-1"), keys())
        assertEquals("one more read tells", 2, count("mine"))
        release("mine")
        assertEquals(listOf("CORE-1"), keys())
    }

    @Test
    fun `a returned project brings its rows back`() = myWorkWorld {
        appear()
        joined -= "WEB"
        hearProject("WEB", isAdded = false)
        assertEquals(listOf("CORE-1"), keys())
        joined += "WEB"
        readChats()
        assertEquals(all, keys())
    }

    @Test
    fun `my tasks let into their projects`() = myWorkWorld {
        appear()
        fail("card WEB-1", httpError(404, """{"code":"project.not_found"}"""))
        fail("projects", *Array(9) { httpError(503) })
        tasks.readCard("team", TaskRoute("WEB", "WEB-1"))
        now()
        assertEquals(all, keys())
        assertNull(tasks.current(signIn, "team").block("WEB"))
    }

    @Test
    fun `a task that is gone leaves my work`() = myWorkWorld {
        appear()
        held += "mine"
        tasks.readMine("team")
        now()
        tasksOf.removeAt(1)
        tasks.readCard("team", TaskRoute("WEB", "WEB-1"))
        now()
        assertEquals(listOf("CORE-1", "WEB-2"), keys())
        releaseFirst("mine")
        assertEquals("an older answer has it", listOf("CORE-1", "WEB-2"), keys())
    }

    @Test
    fun `events read only while it is on screen`() = myWorkWorld {
        hearTask("WEB-1")
        assertEquals(0, count("mine"))
        appear()
        assertEquals(1, count("mine"))
        hearTask("WEB-1")
        assertEquals(2, count("mine"))
        hearProject("WEB", isAdded = true)
        assertEquals(3, count("mine"))
        disconnect()
        connect()
        assertEquals(4, count("mine"))
        leave()
        hearTask("WEB-1")
        disconnect()
        connect()
        assertEquals(4, count("mine"))
    }

    @Test
    fun `reads by themselves end`() = myWorkWorld {
        appear()
        val before = count("mine")
        fail("mine", *Array(50) { noWorkspace() })
        tasks.readMine("team")
        repeat(100) { later(60_000) }
        assertTrue("${count("mine") - before} reads", count("mine") - before <= 6)
        assertNull(keys())
        // The chats let the reader in: they are told, and can ask again.
        assertFalse(tasks.current(signIn, "team").isRefused)
        assertEquals(TaskFailure.UNAVAILABLE, mine!!.failure)
        assertFalse(mine!!.loading)
        failures.clear()
        tasks.readMine("team")
        now()
        assertEquals(all, keys())
    }

    @Test
    fun `nothing of one account shows in the next`() = myWorkWorld {
        appear()
        held += "mine"
        tasks.readMine("team")
        now()
        signOut()
        signIn("next")
        assertNull(mine)
        release("mine")
        assertNull(mine)
        tasksOf.clear()
        appear()
        assertEquals(emptyList<String>(), keys())
    }

    @Test
    fun `another workspace has its own`() = myWorkWorld {
        held += "mine"
        appear()
        tasks.activate(signIn, "other")
        release("mine")
        assertNull(tasks.current(signIn, "other").mine)
        assertNull(tasks.current(signIn, "team").mine)
    }

    @Test
    fun `an answer from before a list without the project brings no rows of it`() = myWorkWorld(connected = false) {
        held += listOf("mine", "mentions")
        appear()
        joined -= "CORE"
        readChats()
        joined += "CORE"
        held -= "mine"
        releaseFirst("mine")
        assertEquals("a read that was asked for later has them", 2, count("mine"))
        assertEquals(listOf("CORE-1", "WEB-1", "WEB-2"), keys())
    }

    @Test
    fun `an answer from before a project was missed brings no rows of it once it is back`() = myWorkWorld(connected = false) {
        held += "mine"
        appear()
        joined -= "CORE"
        readChats()
        joined += "CORE"
        readChats()
        releaseFirst("mine")
        assertEquals(listOf("WEB-1", "WEB-2"), keys())
        release("mine")
        assertEquals(listOf("CORE-1", "WEB-1", "WEB-2"), keys())
    }

    @Test
    fun `an answer from before a task was gone does not bring it back`() = myWorkWorld {
        appear()
        held += "mine"
        tasks.readMine("team")
        now()
        tasksOf.removeAll { it.key == "WEB-1" }
        tasks.readCard("team", TaskRoute("WEB", "WEB-1"))
        now()
        assertEquals(listOf("CORE-1", "WEB-2"), keys())
        releaseFirst("mine")
        assertEquals(listOf("CORE-1", "WEB-2"), keys())
    }
}
