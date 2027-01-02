package app.mobile

import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.apis.WorkspaceOwnershipApi
import app.mobile.auth.SessionApi
import app.mobile.ui.search.SearchViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceMembersRepository
import app.mobile.workspace.WorkspaceRepository
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {
    private fun viewModelWorld(test: suspend SearchWorld.(SearchViewModel, WorkspaceRepository) -> Unit) = searchWorld {
        Dispatchers.setMain(StandardTestDispatcher(this.test.testScheduler))
        val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi<WorkspaceApi>(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns, tasks = tasks, closed = closed)
        workspaces.refresh()
        // No transfer of the workspace is made here.
        val ownership = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WorkspaceOwnershipApi::class.java)) { _, _, _ -> unused() } as WorkspaceOwnershipApi
        val members = WorkspaceMembersRepository(
            SessionApi(workspaceApi), SessionApi(workspaceApi), SessionApi(ownership), reauthentication(tokens, FakeSecurityServer(), ElapsedClock(), scope), tokens.signIns, scope, tasks, closed, conversations,
        )
        val viewModel = SearchViewModel(search, workspaces, conversations, projects, members, closed, tokens.signIns)
        try {
            now()
            test(viewModel, workspaces)
        } finally {
            viewModel.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun theOfferIsOfTheWorkspaceAndGoesWhenItIsRefused() = viewModelWorld { viewModel, _ ->
        assertEquals(listOf("WEB"), viewModel.offer.value.projects.map { it.key })
        val project = viewModel.offer.value.projects.single()
        assertEquals(listOf("general", "random"), viewModel.offer.value.channelsOf(project.id).map { it.name })
        assertEquals("general", viewModel.offer.value.nameOf("${idOf("general")}"))
        tasks.closeWorkspaceInWrite("team", this)
        assertTrue(viewModel.offer.value.projects.isEmpty())
        assertTrue(viewModel.offer.value.conversations.isEmpty())
    }

    @Test
    fun theFieldAndTheSearchOfOneWorkspaceDoNotGoToTheNext() = viewModelWorld { viewModel, workspaces ->
        viewModel.type("deploy")
        viewModel.submit()
        now()
        assertEquals("deploy", viewModel.state.value?.query)
        val list = viewModel.list
        workspaces.switchTo("other")
        now()
        assertTrue(list !== viewModel.list)
        assertEquals("", viewModel.text)
        assertEquals("other", viewModel.state.value?.slug)
        assertEquals("", viewModel.state.value?.query)
        assertNull(viewModel.state.value?.hits)
    }
}
