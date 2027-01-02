package app.mobile

import android.app.Application
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import app.mobile.search.SearchFailure
import app.mobile.search.SearchFilters
import app.mobile.search.SearchHit
import app.mobile.search.SearchState
import app.mobile.search.searchHitOf
import app.mobile.data.local.ConversationKind
import app.mobile.chats.Conversation
import app.mobile.tasks.Project
import app.mobile.ui.search.SearchActions
import app.mobile.ui.search.SearchFiltersForm
import app.mobile.ui.search.SearchOffer
import app.mobile.ui.search.SearchScreen
import app.mobile.ui.theme.AppTheme
import app.mobile.workspace.MembersFailure
import app.mobile.workspace.WorkspaceMember
import app.mobile.workspace.WorkspaceMembersState
import app.mobile.workspace.WorkspaceRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
class SearchScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val done = mutableListOf<String>()
    private val actions = SearchActions(
        onType = { done += "type $it" }, onSubmit = { done += "submit" }, onFilters = { done += "filters" }, onRetry = { done += "retry" },
        onMore = { done += "more" }, onOpen = { done += "open ${it.channelId} ${it.seq} ${it.threadRootId}" },
    )
    private var state by mutableStateOf<SearchState?>(SearchState("team"))

    private fun show(content: @Composable () -> Unit) {
        compose.setContent { AppTheme(darkTheme = false) { Surface(content = content) } }
        compose.waitForIdle()
    }

    private fun screen() = show { SearchScreen(state, "", { "Bob" }, actions) }

    private fun hit(n: Int, match: String? = null) = searchHitOf(searchHit(n, text = "note $n ", match = match))

    private fun found(vararg hits: SearchHit, hasMore: Boolean = false) = SearchState("team", "deploy", hits = hits.toList(), hasMore = hasMore)

    @Test
    fun theFieldTypesAndTheKeySearches() {
        var text by mutableStateOf("")
        show { SearchScreen(state, text, { null }, actions.copy(onType = { text = it; done += "type $it" })) }
        compose.onNodeWithText("Type a query to search the messages.").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("d")
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.onNodeWithContentDescription("Search filters").performClick()
        assertEquals(listOf("type d", "submit", "filters"), done)
    }

    @Test
    fun aHitIsSpokenOnceWithItsMatchesAndLeadsToItsMessage() {
        state = found(hit(7, match = "deploy"))
        screen()
        val row = compose.onNodeWithContentDescription("# general. Ada,", substring = true).fetchSemanticsNode()
        val spoken = row.config.getOrNull(SemanticsProperties.ContentDescription)!!.single()
        assertTrue(spoken, spoken.endsWith(". note 7 deploy Matches: deploy"))
        assertEquals("Open in channel", row.config.getOrNull(SemanticsActions.OnClick)!!.label)
        compose.onNodeWithText("note 7 deploy").assertDoesNotExist()
        compose.onNodeWithContentDescription("# general.", substring = true).performClick()
        assertEquals(listOf("open ${idOf("general")} 7 null"), done)
    }

    @Test
    fun aReplyInAThreadLeadsToItsThread() {
        state = found(hit(1).copy(seq = null, threadRootId = "root"))
        screen()
        compose.onNodeWithContentDescription("# general.", substring = true).performClick()
        assertEquals(listOf("open ${idOf("general")} null root"), done)
    }

    @Test
    fun aDirectMessageIsNamedByItsPerson() {
        state = found(hit(1).copy(kind = ConversationKind.DIRECT, channelName = null))
        screen()
        compose.onNodeWithContentDescription("Bob. Ada,", substring = true).assertExists()
    }

    @Test
    fun eachStateSaysWhatItIs() {
        screen()
        state = SearchState("team", "deploy", loading = true)
        compose.onNodeWithContentDescription("Searching…").assertIsDisplayed()
        state = SearchState("team", "deploy", hits = emptyList())
        compose.onNodeWithText("Nothing found for “deploy”.").assertIsDisplayed()
        state = SearchState("team", "deploy", failure = SearchFailure.RATE_LIMITED, waitSeconds = 7)
        compose.onNodeWithText("Too many attempts. Try again in 7 s.").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsNotEnabled()
        state = SearchState("team", "deploy", failure = SearchFailure.TIMEOUT)
        compose.onNodeWithText("The search took too long.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsEnabled().performClick()
        state = found(hit(1), hasMore = true).copy(approximate = true)
        compose.onNodeWithText("Results for deploy").assertIsDisplayed()
        compose.onNodeWithText("No exact matches for “deploy”.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Show more").performClick()
        state = found(hit(1), hasMore = true).copy(moreFailure = SearchFailure.OFFLINE, waitSeconds = null)
        compose.onNodeWithText("No connection to the server.", substring = true).assertIsDisplayed()
        state = found(hit(1), hasMore = true).copy(moreFailure = SearchFailure.RATE_LIMITED, waitSeconds = 3)
        compose.onNodeWithText("Show more").assertIsNotEnabled()
        compose.onNodeWithText("Too many attempts. Try again in 3 s.").assertIsDisplayed()
        assertEquals(listOf("retry", "more"), done)
    }

    private val offer = SearchOffer(
        listOf(Project("WEB", "Website", true, "p1")),
        listOf(Conversation("c1", ConversationKind.CHANNEL, "old", projectKey = "WEB", archived = true)),
    )
    private val people = WorkspaceMembersState(listOf(WorkspaceMember("u1", "Grace", WorkspaceRole.MEMBER)))
    private val applied = mutableListOf<SearchFilters>()

    private fun form(filters: SearchFilters = SearchFilters(), authors: WorkspaceMembersState = people) =
        show { SearchFiltersForm(workspace, filters, offer, authors, { done += "reload" }, { applied += it }, { done += "close" }) }

    private var workspace by mutableStateOf("team")

    @Test
    fun theDraftOfOneWorkspaceIsNotAppliedToAnother() {
        form()
        pick("Any project", "Website")
        workspace = "other"
        compose.waitForIdle()
        compose.onNodeWithText("Done").performScrollTo().performClick()
        assertEquals(listOf(SearchFilters()), applied)
    }

    private fun pick(field: String, option: String) {
        compose.onNodeWithText(field).performScrollTo().performClick()
        compose.onNodeWithText(option).performClick()
    }

    @Test
    fun doneAppliesTheDraft() {
        form()
        pick("Any project", "Website")
        pick("Any channel", "# old (Archived)")
        pick("Anyone", "Grace")
        assertTrue(applied.isEmpty())
        compose.onNodeWithText("Done").performScrollTo().performClick()
        assertEquals(listOf(SearchFilters("p1", "c1", "u1")), applied)
        assertEquals(listOf("close"), done)
    }

    @Test
    fun cancelDropsTheDraft() {
        form(SearchFilters(authorId = "u1"))
        compose.onNodeWithText("Reset filters").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        assertTrue(applied.isEmpty())
        assertEquals(listOf("close"), done)
    }

    @Test
    fun membersThatCouldNotBeReadCanBeAskedForAgain() {
        form(authors = WorkspaceMembersState(failure = MembersFailure.FAILED))
        compose.onNodeWithText("Could not load the members.").assertExists()
        compose.onNodeWithText("Try again").performScrollTo().performClick()
        assertEquals(listOf("reload"), done)
    }
}
