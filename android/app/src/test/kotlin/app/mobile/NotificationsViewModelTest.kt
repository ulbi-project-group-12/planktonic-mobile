package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.push.PushTarget
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** From a row to what it is about (UL-671), through the ways that the app has already. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationsViewModelTest {
    private fun MyWorkWorld.add(vararg more: ServerNotification, screens: NotificationScreens) {
        notifications.all += more
        screens.model.reload()
        now()
    }

    @Test
    fun `a mention opens its conversation at the message`() = notificationScreens { screens ->
        screens.tap(1)
        assertEquals(listOf("team general at 7"), screens.opened)
        assertNull(screens.model.opening.value)
        assertEquals(1, count("look"))
    }

    @Test
    fun `a mention in a thread and replies open the thread`() = notificationScreens { screens ->
        val root = idOf("the root")
        add(ServerNotification(5, "general", root = root), ServerNotification(6, "bob", type = "thread_replies"), ServerNotification(7, "backend", type = "thread_replies", isDeleted = true), screens = screens)
        for (n in 5..7) screens.tap(n)
        assertEquals(listOf("team general thread $root", "team bob thread ${idOf("notified:6")}", "team backend thread ${idOf("notified:7")}"), screens.opened)
    }

    @Test
    fun `a task opens its card`() = notificationScreens { screens ->
        screens.tap(4)
        assertEquals(listOf("team WEB-1"), screens.opened)
        assertEquals("WEB", screens.tab.ui.value.selectedProject)
        assertNull(screens.model.opening.value)
    }

    @Test
    fun `a message and a task of another workspace bring it on screen`() = notificationScreens { screens ->
        add(ServerNotification(5, "elsewhere"), screens = screens)
        screens.tap(5)
        assertEquals("other", current.slug.value)
        screens.tap(4)
        assertEquals("team", current.slug.value)
        assertEquals(listOf("other elsewhere at 7", "team WEB-1"), screens.opened)
    }

    @Test
    fun `one is looked up at a time and the last tap counts`() = notificationScreens { screens ->
        held += "look"
        screens.tap(1)
        screens.tap(1)
        assertEquals("a second tap does nothing", 1, count("look"))
        assertEquals(screens.row(1).id, screens.model.opening.value?.id)
        screens.tap(2)
        assertEquals(screens.row(2).id, screens.model.opening.value?.id)
        release("look")
        assertEquals(listOf("team backend at 7"), screens.opened)
    }

    @Test
    fun `the answer for an earlier tap leaves the later one waiting`() = notificationScreens { screens ->
        held += "look"
        screens.tap(1)
        screens.tap(2)
        releaseFirst("look")
        assertEquals(screens.row(2).id, screens.model.opening.value?.id)
        assertTrue(screens.opened.isEmpty())
    }

    @Test
    fun `a slow answer opens nothing after the reader went elsewhere`() = notificationScreens { screens ->
        held += listOf("look", "card WEB-1")
        for ((n, name) in listOf(1 to "look", 4 to "card WEB-1")) {
            screens.tap(n)
            screens.goElsewhere()
            release(name)
            assertTrue(screens.opened.isEmpty())
            assertNull(screens.model.opening.value)
        }
        assertEquals("team", current.slug.value)
    }

    /** The row cannot be stuck on a lookup that nobody waits for. */
    @Test
    fun `coming back starts anew`() = notificationScreens { screens ->
        held += "look"
        screens.tap(1)
        screens.model.hide()
        screens.goElsewhere()
        screens.model.show()
        now()
        assertNull(screens.model.opening.value)
        screens.tap(1)
        assertEquals(2, count("look"))
        release("look")
        assertEquals(listOf("team general at 7"), screens.opened)
    }

    @Test
    fun `a screen made anew keeps the lookup`() = notificationScreens { screens ->
        held += "look"
        screens.tap(1)
        screens.model.hide()
        screens.model.show()
        now()
        release("look")
        assertEquals(listOf("team general at 7"), screens.opened)
    }

    // What the server says instead.

    @Test
    fun `a message that is gone can no longer be seen`() = notificationScreens { screens ->
        notifications.gone += idOf("notified:1")
        held += "notifications"
        screens.tap(1)
        assertEquals("mention hidden", told()!!.last())
        assertNull(screens.model.opening.value)
        assertTrue(screens.opened.isEmpty())
        assertEquals("the server is asked once more", 2, count("notifications"))
    }

    @Test
    fun `a message deleted meanwhile is told as that`() = notificationScreens { screens ->
        notifications.all[0] = notifications.all[0].copy(isDeleted = true)
        screens.tap(1)
        assertEquals("mention deleted", told()!!.last())
        assertTrue(screens.opened.isEmpty())
    }

    /** Nothing of that channel is on this device, so nobody else hears of it. */
    @Test
    fun `a channel that is refused takes all of its rows, listed here or not`() = notificationScreens { screens ->
        add(ServerNotification(5, "elsewhere"), ServerNotification(6, "elsewhere"), ServerNotification(7, "general"), screens = screens)
        hidden += listOf("elsewhere", "general")
        held += "notifications"
        screens.tap(5)
        assertEquals(listOf("mention in general", "mention hidden", "mention hidden"), told()!!.take(3))
        screens.tap(1)
        assertEquals(listOf("mention hidden", "mention hidden", "mention hidden"), told()!!.take(3))
        assertEquals("mention hidden", told()!!.last())
    }

    @Test
    fun `a task that is gone, and a project that is refused`() = notificationScreens { screens ->
        add(ServerNotification(5, task = "WEB-2"), ServerNotification(6, task = "WEB-3"), screens = screens)
        held += "notifications"
        screens.tap(6)
        assertEquals("only that task", listOf("task hidden", "WEB-2", "WEB-1"), told()!!.take(3))
        release("notifications")
        held += "notifications"
        joined -= "WEB"
        val before = count("notifications")
        screens.tap(5)
        assertEquals("task hidden", told()!![1])
        assertEquals("task hidden", told()!![2])
        assertEquals("one read for both losses", before + 1, count("notifications"))
    }

    @Test
    fun `a workspace that is refused by a task closes everywhere`() = notificationScreens { screens ->
        isMember = false
        screens.tap(4)
        assertTrue(messages.closedChannels.isRefusedWorkspace("team"))
        assertEquals(listOf("task hidden", "mention hidden", "mention hidden", "mention hidden"), told())
    }

    /** The loss is a fact wherever the reader is by then. */
    @Test
    fun `a refusal counts also after the reader went elsewhere`() = notificationScreens { screens ->
        notifications.gone += idOf("notified:1")
        held += listOf("look", "notifications")
        screens.tap(1)
        screens.goElsewhere()
        release("look")
        assertEquals("mention hidden", told()!!.last())
    }

    @Test
    fun `any other failure offers another try`() = notificationScreens { screens ->
        for (failure in listOf(httpError(500), httpError(404, ""), httpError(403, ""), httpError(429), java.io.IOException("offline"))) {
            for ((n, name) in listOf(1 to "look", 4 to "card WEB-1")) {
                fail(name, failure)
                screens.tap(n)
                assertTrue(screens.model.opening.value!!.hasFailed)
                assertTrue(screens.row(n).target != null)
            }
        }
        assertTrue(screens.opened.isEmpty())
        screens.tap(1)
        assertNull(screens.model.opening.value)
        assertEquals(listOf("team general at 7"), screens.opened)
    }

    @Test
    fun `no answer in time offers another try, and the late one opens nothing`() = notificationScreens { screens ->
        held += "look"
        screens.tap(1)
        later(30_000)
        assertTrue(screens.model.opening.value!!.hasFailed)
        release("look")
        later(3_600_000)
        assertTrue(screens.opened.isEmpty())
        assertEquals(1, count("look"))
    }

    @Test
    fun `a sign-out during a lookup opens nothing for the next person`() = notificationScreens { screens ->
        held += "look"
        screens.tap(1)
        signOut()
        now()
        assertNull("nothing of it is left for the next person", screens.model.opening.value)
        signIn("next")
        release("look")
        assertTrue(screens.opened.isEmpty())
        assertNull(screens.model.opening.value)
        assertNull(told())
    }

    /** It waits for the chats, which are not there to take it. */
    @Test
    fun `a push that waits to be opened is not put out by an older tap`() = notificationScreens { screens ->
        screens.chats.viewModelScope.cancel()
        held += "look"
        screens.tap(1)
        val push = screens.pushOpen.set(PushTarget("w1", "c1"))
        release("look")
        assertFalse(push.isOpen.isCompleted)
        assertSame(push, screens.pushOpen.opening.value)
    }

    @Test
    fun `a wish during the hand-over keeps the workspace on screen`() = notificationScreens { screens ->
        add(ServerNotification(5, "elsewhere"), screens = screens)
        val watch = scope.launch(UnconfinedTestDispatcher(test.testScheduler)) { screens.pushOpen.opening.filterNotNull().collect { screens.goElsewhere() } }
        screens.tap(5)
        later(10_000)
        watch.cancel()
        assertEquals("team", current.slug.value)
        assertTrue(screens.opened.isEmpty())
    }

    /** A push that is tapped while a row is looked up is the newer wish. */
    @Test
    fun `a wish of the meantime wins`() = notificationScreens { screens ->
        held += "look"
        screens.tap(1)
        screens.chats.go()
        release("look")
        assertTrue(screens.opened.isEmpty())
    }
}
