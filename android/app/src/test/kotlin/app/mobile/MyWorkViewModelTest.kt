package app.mobile

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.mobile.tasks.TaskRoute
import app.mobile.ui.tasks.TasksViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What the Tasks tab asks for while "My work" is on screen (UL-661). */
@OptIn(ExperimentalCoroutinesApi::class)
class MyWorkViewModelTest {
    @Before
    fun main() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    private fun tab(test: suspend MyWorkWorld.(TasksViewModel) -> Unit) = myWorkWorld {
        val model = TasksViewModel(workspaces, conversations, projects, tasks, tokens.signIns, FakeRealtime(), SavedStateHandle(), messages = messages, mentioned = mentioned)
        scope.launch { model.ui.collect {} }
        now()
        try {
            test(model)
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun `my work is read only while it is on screen`() = tab { model ->
        assertEquals(0, count("mine") + count("mentions"))
        model.showMyWork()
        now()
        assertEquals(listOf(1, 1), listOf(count("mine"), count("mentions")))
        assertEquals(listOf("CORE-1", "WEB-1", "WEB-2"), model.ui.value.tasks.mine?.items?.map { it.key })
        assertEquals(3, model.mentions.value?.mentions?.size)
        model.hideMyWork()
        hearTask("WEB-1")
        connect()
        assertEquals(listOf(1, 1), listOf(count("mine"), count("mentions")))
    }

    @Test
    fun `the next screen may come before the last one goes`() = tab { model ->
        model.showMyWork()
        model.showMyWork()
        model.hideMyWork()
        now()
        assertEquals(1, count("mine"))
        hearTask("WEB-1")
        assertEquals("it is still on screen", 2, count("mine"))
    }

    @Test
    fun `it follows the workspace`() = tab { model ->
        model.showMyWork()
        now()
        held += listOf("mine", "mentions")
        current.set("other")
        mentioned.openWorkspace("other")
        now()
        assertEquals("other", model.mentions.value?.slug)
        assertEquals(emptyList<String>(), model.ui.value.tasks.mine?.items)
        current.set("team")
        mentioned.openWorkspace("team")
        now()
        assertNull("nothing of an earlier stay", model.ui.value.tasks.mine?.items)
        release("mine")
        release("mentions")
        assertEquals(3, model.ui.value.tasks.mine?.items?.size)
        assertEquals(3, model.mentions.value?.mentions?.size)
    }

    @Test
    fun `each half is read again alone, a pull reads both`() = tab { model ->
        model.showMyWork()
        now()
        model.reloadMyTasks()
        now()
        assertEquals(listOf(2, 1), listOf(count("mine"), count("mentions")))
        model.reloadMentions()
        now()
        assertEquals(listOf(2, 2), listOf(count("mine"), count("mentions")))
        val lists = count("projects")
        model.refreshMyWork()
        now()
        assertEquals(listOf(3, 3), listOf(count("mine"), count("mentions")))
        assertEquals("the lists of the chats are not asked for", lists, count("projects"))
    }

    @Test
    fun `try again after a refused workspace brings both halves back`() = tab { model ->
        model.showMyWork()
        now()
        isMember = false
        model.refreshMyWork()
        now()
        assertTrue(model.ui.value.tasks.isRefused)
        assertNull(model.ui.value.tasks.mine?.items)
        assertNull(model.mentions.value?.mentions)
        model.refreshMyWork()
        now()
        assertTrue(model.ui.value.tasks.isRefused)

        isMember = true
        model.refreshMyWork()
        now()
        assertFalse(model.ui.value.tasks.isRefused)
        assertEquals(3, model.ui.value.tasks.mine?.items?.size)
        assertEquals(3, model.mentions.value?.mentions?.size)
    }

    /** With "Projects" under it the first card may be a restored one, and brings its project. */
    @Test
    fun `a task opened from my work picks no project`() = tab { model ->
        readChats()
        assertEquals("CORE", model.ui.value.selectedProject)
        model.showCard(TaskRoute("WEB", "WEB-1"), isOverProject = false)
        now()
        assertEquals("CORE", model.ui.value.selectedProject)
        // The section changed under the open card, and the activity was made anew.
        model.showCard(TaskRoute("WEB", "WEB-1"), isOverProject = true)
        now()
        assertEquals("CORE", model.ui.value.selectedProject)
    }
}
