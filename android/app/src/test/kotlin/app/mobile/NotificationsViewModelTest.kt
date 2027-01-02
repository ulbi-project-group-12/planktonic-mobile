package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.chats.FoundMessage
import app.mobile.data.local.ForwardedOriginal
import app.mobile.push.PushTarget
import app.mobile.workspace.enter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

    /** Whoever taps a row that leads nowhere is done with the one before it, also when that has failed. The check mark and "Read all" say nothing of where to go. */
    @Test
    fun `a tap on a row that leads nowhere ends the lookup of another`() = notificationScreens { screens ->
        add(ServerNotification(5, "general", isDeleted = true), ServerNotification(6, "general", isDeleted = true), screens = screens)
        held += "look"
        screens.tap(1)
        screens.model.markRead(screens.row(6))
        now()
        assertEquals("still looked up", screens.row(1).id, screens.model.opening.value?.id)
        screens.tap(5)
        assertNull(screens.model.opening.value)
        release("look")
        later(60_000)
        assertTrue("${screens.opened}", screens.opened.isEmpty())
        assertFalse(screens.row(5).isUnread)

        fail("look", httpError(500))
        screens.tap(1)
        screens.model.readAll()
        now()
        assertTrue(screens.model.opening.value!!.hasFailed)
        screens.tap(5)
        assertNull("nothing is left to try again", screens.model.opening.value)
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

    /** The thread outlives the message that began it. */
    @Test
    fun `a message found deleted takes its mentions and not its thread`() = notificationScreens { screens ->
        add(ServerNotification(5, "general"), ServerNotification(6, "general", root = idOf("notified:5")), screens = screens)
        notifications.all.replaceAll { if (it.n == 5) it.copy(isDeleted = true) else it }
        held += "notifications"
        screens.tap(5)
        assertEquals(listOf("mention in general", "mention hidden"), told()!!.take(2))
    }

    /** Of a mention in a thread the message itself, which the row does not lead to. */
    @Test
    fun `what another part of the app finds gone goes here too`() = notificationScreens { screens ->
        add(ServerNotification(5, "general", root = idOf("the root")), screens = screens)
        held += "notifications"
        messages.noteMissing("${idOf("notified:5")}".uppercase(), signIn + 1)
        now()
        assertEquals("heard by another sign-in", "mention in general", told()!![0])
        messages.noteMissing("${idOf("notified:5")}".uppercase(), signIn)
        now()
        assertEquals("mention hidden", told()!![0])
    }

    /** A row of a deleted reply leads nowhere, and goes with the message that began the thread all the same. */
    @Test
    fun `a deleted reply goes with the root of its thread`() = notificationScreens { screens ->
        add(ServerNotification(5, "general", root = idOf("the root"), isDeleted = true), ServerNotification(6, "general", root = idOf("another root"), isDeleted = true), screens = screens)
        held += "notifications"
        assertEquals(listOf("mention deleted", "mention deleted"), told()!!.take(2))
        messages.noteMissing("${idOf("the root")}".uppercase(), signIn)
        now()
        assertEquals(listOf("mention deleted", "mention hidden"), told()!!.take(2))
        screens.tap(6)
        assertTrue("it leads nowhere", screens.opened.isEmpty())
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
        assertNull("no other try is offered", screens.model.opening.value)
        screens.tap(1)
        assertEquals(listOf("mention hidden", "mention hidden", "mention hidden"), told()!!.take(3))
        assertEquals("mention hidden", told()!!.last())
    }

    /** "Open original" of a forwarded message asks by the same way, and nothing of that channel is on this device. */
    @Test
    fun `a refusal that another screen hears takes the rows at once`() = notificationScreens { screens ->
        add(ServerNotification(5, "elsewhere"), ServerNotification(6, "elsewhere"), screens = screens)
        held += "notifications"
        screens.model.reload()
        now()
        val before = count("notifications")
        hidden += "elsewhere"
        assertEquals(FoundMessage.Refused, screens.forwards.find(signIn, ForwardedOriginal("${idOf("the original")}", "${idOf("elsewhere")}", body = "", createdAt = 0)))
        now()
        assertEquals(listOf("mention hidden", "mention hidden", "WEB-1"), told()!!.take(3))
        releaseFirst("notifications")
        assertEquals("an answer asked before it brings nothing back", listOf("mention hidden", "mention hidden", "WEB-1"), told()!!.take(3))
        assertEquals("one fresh read", before + 1, count("notifications"))
        hidden -= "elsewhere"
        release("notifications")
        screens.model.reload()
        now()
        assertEquals(listOf("mention in elsewhere", "mention in elsewhere"), told()!!.take(2))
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

    /** UL-1122 */
    @Test
    fun `all rows of a task go when one of them, or its card, finds it gone`() {
        for (how in listOf("tap", "card")) notificationScreens { screens ->
            add(ServerNotification(5, task = "WEB-7"), ServerNotification(6, task = "WEB-7"), ServerNotification(7, task = "WEB-2"), screens = screens)
            held += "notifications"
            val before = count("notifications")
            if (how == "tap") screens.tap(5) else screens.tab.showCard(app.mobile.tasks.TaskRoute.of("WEB", "WEB-7"))
            now()
            assertEquals(how, listOf("WEB-2", "task hidden", "task hidden", "WEB-1"), told()!!.take(4))
            assertEquals(how, listOf(null, null), screens.model.list.value.rows!!.subList(1, 3).map { it.target })
            assertEquals("one read for both", before + 1, count("notifications"))
            // Only an answer that was asked for after it says more.
            release("notifications")
            assertEquals(how, "WEB-7", told()!![1])
        }
    }

    @Test
    fun `all rows of a message go when one of them finds it gone`() = notificationScreens { screens ->
        add(ServerNotification(5, "general", type = "thread_replies"), ServerNotification(6, "general", root = idOf("notified:5")), ServerNotification(7, "general"), screens = screens)
        notifications.gone += idOf("notified:5")
        held += "notifications"
        screens.tap(6)
        assertEquals(listOf("mention in general", "mention hidden", "RepliesHidden"), told()!!.take(3))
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

    // "Couldn't open" is the last word: nothing of it happens later.

    private fun MyWorkWorld.tapElsewhere(screens: NotificationScreens): List<String?> {
        add(ServerNotification(5, "elsewhere"), screens = screens)
        val places = mutableListOf<String?>()
        scope.launch(UnconfinedTestDispatcher(test.testScheduler)) { current.slug.collect { places += it } }
        screens.tap(5)
        return places
    }

    @Test
    fun `a slow look for the workspace does not switch after the failure was told`() = notificationScreens { screens ->
        val gate = CompletableDeferred<Unit>()
        workspaceDao.onSlugOf = { gate.await() }
        val places = tapElsewhere(screens)
        later(10_000)
        assertTrue(screens.model.opening.value!!.hasFailed)
        gate.complete(Unit)
        later(60_000)
        assertEquals(listOf("team"), places)
        assertTrue(screens.opened.isEmpty())
    }

    @Test
    fun `a switch that waits its turn is not made after the failure was told`() = notificationScreens { screens ->
        val gate = CompletableDeferred<Unit>()
        val turn = CompletableDeferred<Unit>()
        workspaceDao.onSlugOf = { gate.await() }
        val places = tapElsewhere(screens)
        scope.launch { tokens.signIns.bound { write { turn.await() } } }
        now()
        gate.complete(Unit)
        later(10_000)
        assertTrue(screens.model.opening.value!!.hasFailed)
        turn.complete(Unit)
        later(60_000)
        assertEquals(listOf("team"), places)
        assertTrue(screens.opened.isEmpty())
    }

    @Test
    fun `a switch that is under way is taken back with the failure`() = notificationScreens { screens ->
        workspaceDao.hide("other")
        workspaceDao.onSlugOf = { delay(7_000) }
        val places = tapElsewhere(screens)
        later(9_999)
        assertEquals("other", current.slug.value)
        later(1)
        assertTrue(screens.model.opening.value!!.hasFailed)
        assertEquals(listOf("team", "other", "team"), places)
    }

    @Test
    fun `a shell that is late takes nothing that was given up`() = notificationScreens { screens ->
        screens.takes = false
        val push = screens.pushOpen.set(PushTarget(workspaceDao.idOf("team")!!, "${idOf("general")}"))
        now()
        val handed = screens.chats.opened.value!!
        screens.pushOpen.withdraw(push)
        assertFalse(screens.chats.take(handed))
    }

    /** The back stack of tasks is made anew with its workspace: a card that is put there too early is lost. */
    @Test
    fun `a card waits for the workspace it is of`() = notificationScreens { screens ->
        screens.takes = false
        screens.tap(4)
        assertTrue(screens.tab.openedTask.value != null)
        assertFalse(screens.tab.isOpenedIn("other"))
        assertTrue(screens.tab.isOpenedIn("team"))
    }

    @Test
    fun `a card that waits for the shell gives way to a newer wish`() = notificationScreens { screens ->
        screens.takes = false
        screens.tap(4)
        val waiting = screens.tab.openedTask.value!!
        screens.goElsewhere()
        assertFalse(screens.tab.takeOpenedTask(waiting))
        assertNull("nor later", screens.tab.openedTask.value)
        screens.tap(4)
        assertTrue(screens.tab.takeOpenedTask(screens.tab.openedTask.value!!))
    }

    /** The shell still has the former one in hand. */
    @Test
    fun `the shell takes only the card that waits now`() = notificationScreens { screens ->
        screens.tab.openTask("WEB", "WEB-1")
        val former = screens.tab.openedTask.value!!
        screens.tab.openTask("WEB", "WEB-2")
        assertFalse(screens.tab.takeOpenedTask(former))
        assertTrue(screens.tab.takeOpenedTask(screens.tab.openedTask.value!!))
    }

    // The screen still shows "other" while the switch to "team" waits for it.

    private fun MyWorkWorld.tapTaskOnSlowScreen(screens: NotificationScreens) {
        scope.launch { workspaces.switchTo("other") }
        now()
        workspaceDao.hide("team")
        screens.tap(4)
        assertEquals("team", current.slug.value)
    }

    @Test
    fun `a switch is taken back when another tap ends the wait for it`() = notificationScreens { screens ->
        tapTaskOnSlowScreen(screens)
        fail("look", httpError(500))
        screens.tap(1)
        assertTrue(screens.model.opening.value!!.hasFailed)
        assertEquals("other", current.slug.value)
        workspaceDao.hide(null)
        later(60_000)
        assertEquals("other", current.slug.value)
        assertTrue(screens.opened.isEmpty())
    }

    @Test
    fun `a switch is taken back when the screens go, and in its turn`() = notificationScreens { screens ->
        tapTaskOnSlowScreen(screens)
        val turn = CompletableDeferred<Unit>()
        scope.launch { tokens.signIns.bound { write { turn.await() } } }
        now()
        screens.model.viewModelScope.cancel()
        now()
        turn.complete(Unit)
        now()
        assertEquals("other", current.slug.value)
    }

    @Test
    fun `a choice of the meantime outlives the end of the wait`() = notificationScreens { screens ->
        tapTaskOnSlowScreen(screens)
        workspaces.switchTo("team")
        screens.model.viewModelScope.cancel()
        now()
        assertEquals("team", current.slug.value)
    }

    @Test
    fun `a sign-out during the wait leaves the next person alone`() = notificationScreens { screens ->
        tapTaskOnSlowScreen(screens)
        signOut()
        workspaces.onSignOut()
        now()
        signIn("next")
        later(60_000)
        assertNull("not the workspace of the last person", current.slug.value)
        assertNull(screens.model.opening.value)
    }

    /** The two models see the switch one after the other: the older wish hears of it last. */
    @Test
    fun `an older opening does not take back the workspace that a newer one came into`() = notificationScreens { screens ->
        suspend fun enter(asked: Int, shown: StateFlow<String?>) =
            workspaces.enter("other", shown, { screens.openings.isNewest(asked) }) { screens.openings.isAdopted("other", asked) }
        val late = MutableStateFlow<String?>("team")
        val message = screens.openings.ask()
        val older = scope.async { enter(message, late) }
        now()
        assertEquals("other", current.slug.value)
        assertTrue(enter(screens.openings.ask(), MutableStateFlow("other")))
        late.value = "other"
        now()
        assertFalse(older.await())
        assertEquals("other", current.slug.value)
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

    // Reading (UL-1005).

    @Test
    fun `the bell has its number also where no live connection comes up`() = notificationScreens(connected = false) { screens ->
        screens.model.hide()
        later(1_000)
        assertEquals(4, screens.model.unread.value)
        signOut()
        signIn("other")
        later(1_000)
        assertEquals("for the next person too", 4, screens.model.unread.value)
    }

    @Test
    fun `a tap opens at once and marks as read beside that`() = notificationScreens { screens ->
        held += "read"
        screens.tap(1)
        assertEquals(1, screens.opened.size)
        assertEquals(listOf(4, 3, 2), unreadRows())
        release("read")
        later(1_000)
        assertEquals(3, screens.model.unread.value)
        screens.tap(1)
        assertEquals("it is read already", 1, count("read"))
    }

    @Test
    fun `it is read also when it does not open, or cannot be marked while it opens`() = notificationScreens { screens ->
        fail("look", httpError(500))
        screens.tap(1)
        assertTrue(screens.model.opening.value!!.hasFailed)
        assertEquals(listOf(4, 3, 2), unreadRows())
        fail("read", httpError(500))
        screens.tap(2)
        assertEquals(1, screens.opened.size)
        assertTrue(screens.model.list.value.readFailed)
        assertEquals(listOf(4, 3, 2), unreadRows())
    }

    @Test
    fun `one that leads nowhere is marked, and the button opens nothing`() = notificationScreens { screens ->
        hidden += "general"
        screens.model.reload()
        now()
        screens.model.markRead(screens.row(1))
        screens.model.markRead(screens.row(4))
        later(1_000)
        assertEquals(listOf(3, 2), unreadRows())
        assertEquals(2, screens.model.unread.value)
        assertEquals(emptyList<String>(), screens.opened)
        assertEquals(0, count("look"))
    }
}
