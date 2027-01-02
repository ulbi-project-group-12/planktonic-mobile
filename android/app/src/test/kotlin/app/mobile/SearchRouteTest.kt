package app.mobile

import android.app.Application
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollToIndex
import androidx.lifecycle.viewModelScope
import app.mobile.api.apis.WorkspaceOwnershipApi
import app.mobile.auth.SessionApi
import app.mobile.ui.search.SearchRoute
import app.mobile.ui.search.SearchViewModel
import app.mobile.ui.theme.AppTheme
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceMembersRepository
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The tab with its real view model: a jump to a message takes it off the screen, and it comes back. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
class SearchRouteTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun thePlaceInTheResultsIsKeptWhileTheTabIsAway() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val world = SearchWorld(TestScope(), scope)
        world.server.answer = { searchPage(*IntArray(20) { it + 1 }) }
        val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(world.workspaceApi), SessionApi(FakeInviteApi()), world.tokens.signIns, tasks = world.tasks, closed = world.closed,
        )
        runBlocking { workspaces.refresh() }
        val ownership = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WorkspaceOwnershipApi::class.java)) { _, _, _ -> unused() } as WorkspaceOwnershipApi
        val members = WorkspaceMembersRepository(
            SessionApi(world.workspaceApi), SessionApi(world.workspaceApi), SessionApi(ownership), reauthentication(world.tokens, FakeSecurityServer(), ElapsedClock(), scope), world.tokens.signIns, scope,
            world.tasks, world.closed, world.conversations,
        )
        var isOnTab by mutableStateOf(true)
        lateinit var viewModel: SearchViewModel
        compose.runOnUiThread { viewModel = SearchViewModel(world.search, workspaces, world.conversations, world.projects, members, world.closed, world.tokens.signIns) }
        try {
            compose.setContent { AppTheme(darkTheme = false) { Surface { if (isOnTab) SearchRoute({}, viewModel) } } }
            compose.runOnIdle {
                viewModel.type("deploy")
                viewModel.submit()
            }
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(15)
            compose.onNodeWithContentDescription("note 15", substring = true).assertIsDisplayed()
            isOnTab = false
            compose.waitForIdle()
            isOnTab = true
            compose.waitForIdle()
            compose.onNodeWithContentDescription("note 15", substring = true).assertIsDisplayed()
        } finally {
            viewModel.viewModelScope.cancel()
            scope.cancel()
        }
    }
}
