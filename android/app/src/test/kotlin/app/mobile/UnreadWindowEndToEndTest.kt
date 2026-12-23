package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import app.mobile.auth.SessionApi
import app.mobile.api.models.ChannelMarkRead200Response
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.ChannelFeedRoute
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.theme.AppTheme
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The real view model and screen reading down through a 500-row unread window (UL-780). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class UnreadWindowEndToEndTest {
    @get:Rule
    val compose = createComposeRule()

    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), signedInStore().signIns)
    private val api = FakeMessagesApi(pageSize = 50)
    private val dao = FakeMessageDao()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1L }, signedInStore().signIns)
    private val channelsApi = FakeChannelsApi()
    private val marks = FakeReadStateApi()
    private val conversations = ConversationRepository(
        FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(marks), signedInStore().signIns,
    )
    private val channel = CHANNEL.toString()

    @Composable
    private fun RealFeed(viewModel: FeedViewModel, onVisibleSeqs: (Set<Long>, Long?) -> Unit) {
        val items by viewModel.items.collectAsState()
        val hasMoreBefore by viewModel.hasMoreBefore.collectAsState()
        val loadingOlder by viewModel.loadingOlder.collectAsState()
        val refreshing by viewModel.refreshing.collectAsState()
        val syncFailed by viewModel.syncFailed.collectAsState()
        val connection by viewModel.connection.collectAsState()
        val editing by viewModel.editing.collectAsState()
        val notice by viewModel.notice.collectAsState()
        val hasMoreAfter by viewModel.hasMoreAfter.collectAsState()
        val loadingNewer by viewModel.loadingNewer.collectAsState()
        val newerFailed by viewModel.newerFailed.collectAsState()
        val firstUnreadSeq by viewModel.firstUnreadSeq.collectAsState()
        val jumpSeq by viewModel.jumpSeq.collectAsState()
        val jumpToken by viewModel.jumpToken.collectAsState()
        val ownSendToken by viewModel.ownSendToken.collectAsState()
        val newBelowCount by viewModel.newBelowCount.collectAsState()
        val navigationLoading by viewModel.navigationLoading.collectAsState()
        val windowActive by viewModel.windowActive.collectAsState()
        ChannelFeed(
            FeedUi(
                items = items,
                hasMoreBefore = hasMoreBefore,
                loadingOlder = loadingOlder,
                refreshing = refreshing,
                syncFailed = syncFailed,
                connection = connection,
                editing = editing,
                notice = notice,
                hasMoreAfter = hasMoreAfter,
                loadingNewer = loadingNewer,
                newerFailed = newerFailed,
                firstUnreadSeq = firstUnreadSeq,
                jumpSeq = jumpSeq,
                jumpToken = jumpToken,
                ownSendToken = ownSendToken,
                newBelowCount = newBelowCount,
                navigationLoading = navigationLoading,
                windowActive = windowActive,
                restorationId = viewModel.restorationId,
            ),
            onLoadOlder = viewModel::loadOlder,
            onLoadNewer = viewModel::loadNewer,
            onJumpToLatest = viewModel::jumpToLatest,
            onClearNewBelow = viewModel::clearNewBelow,
            onRefresh = viewModel::refresh,
            onSend = viewModel::send,
            onRetry = viewModel::retry,
            onVisibleSeqs = onVisibleSeqs,
            actions = MessageActions(
                onEdit = viewModel::startEdit,
                onDelete = viewModel::delete,
                onSaveEdit = { viewModel.saveEdit(it) },
                onCancelEdit = viewModel::cancelEdit,
                onDismissNotice = viewModel::consumeNotice,
            ),
        )
    }

    private fun pump() {
        ShadowLooper.idleMainLooper()
        compose.waitForIdle()
    }

    private fun pumpUntil(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(0, 200_000)
        }
        compose.waitForIdle()
        assertTrue(description, condition())
    }

    private fun dwellForReadMark() {
        ShadowLooper.idleMainLooper(1_100, TimeUnit.MILLISECONDS)
        compose.waitForIdle()
    }

    private fun shown(): List<Int> = (1..500).filter { seq ->
        compose.onAllNodesWithText("m$seq").fetchSemanticsNodes().any { it.boundsInRoot.height > 0 }
    }

    @Test
    fun scrollingDownPageByPageDoesNotMarkRowsThatOnlyPassedQuickly() {
        api.seed(500)
        val newerRequests = mutableListOf<String>()
        api.beforeList = { afterSeq, _, _ ->
            if (afterSeq != null) {
                newerRequests += afterSeq
                yield()
            }
        }
        runBlocking {
            workspaces.refresh()
            workspaceApi.projects = { listOf(project("CORE")) }
            channelsApi.channels = {
                listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "40", unreadCount = 460))
            }
            conversations.refresh("team")
        }
        val viewModel = FeedViewModel(messages, workspaces, FakeRealtime(onState = messages::noteConnection), conversations, signedInStore(), Clock { 1L })
        viewModel.setReadingActive(true)
        var seenOnScreen = emptySet<Long>()
        compose.setContent {
            AppTheme {
                Box(Modifier.size(400.dp, 600.dp)) {
                    RealFeed(viewModel) { seqs, _ ->
                        seenOnScreen = seqs
                        viewModel.noteVisibleSeqs(seqs)
                    }
                }
            }
        }
        viewModel.open(channel)
        pumpUntil("the opening window") { viewModel.items.value?.lastOrNull()?.seq == 90L }

        val stages = mutableListOf<List<Int>>()
        fun settle(expectedEnd: Long) {
            pumpUntil("rows through $expectedEnd") { (viewModel.items.value?.lastOrNull()?.seq ?: 0) >= expectedEnd }
            dwellForReadMark()
            pump()
            val rows = shown()
            stages += rows
            val highestSeen = seenOnScreen.maxOrNull() ?: 0
            assertTrue(
                "marks ${marks.marks.map { it.second }} exceed the highest row $highestSeen really shown in $rows",
                marks.marks.all { it.second.toLong() <= highestSeen },
            )
        }

        settle(90)
        listOf(190L, 290L, 390L, 490L, 500L).forEach { end ->
            val requestsBefore = newerRequests.size
            repeat(12) {
                if (newerRequests.size == requestsBefore) {
                    compose.onNode(hasScrollToIndexAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -500f) }
                    compose.waitForIdle()
                    pump()
                }
            }
            assertTrue("one newer page for this reach, requests=$newerRequests", newerRequests.size == requestsBefore + 1)
            settle(end)
        }

        assertEquals(
            listOf(
                (38..44).toList(),
                (83..91).toList(),
                (183..191).toList(),
                (283..291).toList(),
                (383..391).toList(),
                (483..491).toList(),
            ),
            stages,
        )
        // Rows 45 and later passed too quickly for their one second. The rows dwelled on after each
        // page are remembered for this visit, but the contiguous frontier is still stopped at 45.
        assertEquals(listOf("44"), marks.marks.map { it.second })
    }

    /** A jump ahead in the real route: nothing it skipped is read, and both of the bar's actions work. */
    @Test
    fun aJumpMarksNothingItSkippedAndTheBarLeadsBackAndMarksAll() {
        marks.answer = { id, seq -> ChannelMarkRead200Response(id, seq, mentionCount = 0, unreadCount = 500 - seq.toInt()) }
        val viewModel = openedWindow(500, resumedScreen())
        dwellForReadMark()
        val before = marks.marks.map { it.second.toLong() }.max()
        assertTrue("$before", before in 41..50)

        viewModel.jumpTo(300)
        pumpUntil("the jump") { viewModel.items.value.orEmpty().any { it.seq == 300L } }
        pump()
        dwellForReadMark()
        assertTrue(300 in shown())
        assertEquals(before, marks.marks.map { it.second.toLong() }.max())

        compose.onNodeWithText("Go to first unread").performClick()
        pumpUntil("the first unread message") { viewModel.items.value.orEmpty().any { it.seq == before + 1 } }
        pump()
        assertTrue("${shown()}", (before + 1).toInt() in shown())

        viewModel.jumpTo(300)
        pumpUntil("the second jump") { viewModel.items.value.orEmpty().any { it.seq == 300L } }
        pump()
        compose.onNodeWithText("Mark all read").performClick()
        pumpUntil("the mark") { marks.marks.last().second == "500" }
        pump()
        compose.onNodeWithText("Mark all read").assertDoesNotExist()
    }

    private val nextPage = CompletableDeferred<Unit>()

    /** The screen's own lifecycle, so that another app can come in front of it. */
    private class ScreenLifecycle : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    /** Gives the route [viewModel] instead of Hilt's. */
    private class FeedOwner(private val viewModel: FeedViewModel) : ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
        override val viewModelStore = ViewModelStore()
        override val defaultViewModelProviderFactory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T = viewModel as T
        }
    }

    private fun ScreenLifecycle.moveTo(state: Lifecycle.State) {
        compose.runOnUiThread { registry.currentState = state }
        pump()
    }

    private fun resumedScreen() = ScreenLifecycle().also { screen ->
        compose.runOnUiThread { screen.registry.currentState = Lifecycle.State.RESUMED }
    }

    /** A full-size screen of a channel with [total] messages, 40 of them read, at its opening window. */
    private fun openedWindow(total: Int, lifecycle: ScreenLifecycle? = null): FeedViewModel {
        api.seed(total)
        runBlocking {
            workspaces.refresh()
            workspaceApi.projects = { listOf(project("CORE")) }
            channelsApi.channels = {
                listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "40", unreadCount = total - 40))
            }
            conversations.refresh("team")
        }
        val viewModel = FeedViewModel(messages, workspaces, FakeRealtime(onState = messages::noteConnection), conversations, signedInStore(), Clock { 1L })
        if (lifecycle == null) {
            viewModel.setReadingActive(true)
            compose.setContent { AppTheme { RealFeed(viewModel, viewModel::noteVisibleSeqs) } }
            viewModel.open(channel)
        } else {
            val owner = FeedOwner(viewModel)
            compose.setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalLifecycleOwner provides lifecycle) {
                    AppTheme { ChannelFeedRoute(channel) }
                }
            }
        }
        pumpUntil("the opening window") { viewModel.items.value?.lastOrNull()?.seq == 90L }
        return viewModel
    }

    /** The end of the opening window, whose next page failed. */
    private fun failedAtTheWindowsEnd(lifecycle: ScreenLifecycle? = null): FeedViewModel {
        val viewModel = openedWindow(500, lifecycle)
        api.listFailure = { IOException("offline") }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        pumpUntil("the next page failed") { viewModel.newerFailed.value }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        pump()
        dwellForReadMark()
        api.listFailure = null
        // The answer takes longer than a frame, as on a network: the loading state is drawn first.
        api.beforeList = { afterSeq, _, _ -> if (afterSeq != null) nextPage.await() }
        return viewModel
    }

    /** The banner's button and the list's one, from the top. */
    private fun retryButtons(): List<SemanticsNodeInteraction> {
        val all = compose.onAllNodesWithText("Try again")
        val nodes = all.fetchSemanticsNodes()
        assertEquals("the banner's retry and the list's", 2, nodes.size)
        return nodes.indices.sortedBy { nodes[it].boundsInRoot.top }.map { all[it] }
    }

    private fun assertNextPageWithoutAJump(viewModel: FeedViewModel) {
        pumpUntil("the next page is requested") { viewModel.loadingNewer.value }
        pump()
        nextPage.complete(Unit)
        assertTheReaderStayed(viewModel)
    }

    private fun assertTheReaderStayed(viewModel: FeedViewModel) {
        pumpUntil("the next page") { viewModel.items.value?.lastOrNull()?.seq == 190L }
        dwellForReadMark()
        assertFalse(viewModel.newerFailed.value)
        assertTrue("still the same window", viewModel.windowActive.value)
        val rows = shown()
        assertTrue("the rows on screen stay: $rows", 90 in rows)
        assertTrue(
            "marks ${marks.marks.map { it.second }} exceed the rows really shown $rows",
            marks.marks.all { it.second.toInt() <= rows.last() },
        )
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun aTouchOnTheFailedPagesRetryLoadsThatPage() {
        val viewModel = failedAtTheWindowsEnd()
        retryButtons().last().performClick()
        assertNextPageWithoutAJump(viewModel)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun theBannersRetryAlsoLoadsTheFailedPage() {
        val viewModel = failedAtTheWindowsEnd()
        retryButtons().first().performClick()
        assertNextPageWithoutAJump(viewModel)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun aPageThatArrivesWithoutADelayKeepsTheReadersPlace() {
        val viewModel = failedAtTheWindowsEnd()
        nextPage.complete(Unit)
        retryButtons().last().performClick()
        assertTheReaderStayed(viewModel)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun aPageThatArrivesBehindAnotherAppKeepsTheReadersPlace() {
        val screen = resumedScreen()
        val viewModel = failedAtTheWindowsEnd(screen)
        val refresh = holdTheRefresh()
        retryButtons().first().performClick()
        pump()
        screen.moveTo(Lifecycle.State.CREATED)
        refresh.complete(Unit)
        nextPage.complete(Unit)
        pumpUntil("the page arrives in the background") { !viewModel.newerFailed.value && !viewModel.loadingNewer.value }
        screen.moveTo(Lifecycle.State.RESUMED)
        assertTheReaderStayed(viewModel)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun aPageAskedForByTheRefreshOnReturnKeepsTheReadersPlace() {
        val screen = resumedScreen()
        val viewModel = failedAtTheWindowsEnd(screen)
        val refresh = holdTheRefresh()
        screen.moveTo(Lifecycle.State.CREATED)
        screen.moveTo(Lifecycle.State.RESUMED)
        assertTrue("the return refreshes", viewModel.refreshing.value)
        screen.moveTo(Lifecycle.State.CREATED)
        refresh.complete(Unit)
        nextPage.complete(Unit)
        pumpUntil("the page arrives in the background") { !viewModel.newerFailed.value && !viewModel.loadingNewer.value }
        screen.moveTo(Lifecycle.State.RESUMED)
        assertTheReaderStayed(viewModel)
    }

    /** Holds the newest page until the returned gate opens; the next one waits for [nextPage]. */
    private fun holdTheRefresh(): CompletableDeferred<Unit> {
        val refresh = CompletableDeferred<Unit>()
        api.beforeList = { afterSeq, _, _ -> if (afterSeq != null) nextPage.await() else refresh.await() }
        return refresh
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun aPageThatJoinsTheStoredNewestPageBehindAnotherAppKeepsTheReadersPlace() {
        val screen = resumedScreen()
        val viewModel = openedWindow(230, screen)
        // Away and back: the refresh stores the newest page, 181..230, below the window.
        screen.moveTo(Lifecycle.State.CREATED)
        screen.moveTo(Lifecycle.State.RESUMED)
        pumpUntil("the newest page is stored") { dao.messages.value.any { it.seq == 230L } && !viewModel.refreshing.value }
        api.beforeList = { afterSeq, _, _ -> if (afterSeq != null) nextPage.await() }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        pumpUntil("the next page is requested") { viewModel.loadingNewer.value }
        pump()
        dwellForReadMark()
        assertTrue("at the window's end: ${shown()}", shown().last() == 90)

        screen.moveTo(Lifecycle.State.CREATED)
        nextPage.complete(Unit)
        pumpUntil("the page arrives in the background") { !viewModel.loadingNewer.value }
        screen.moveTo(Lifecycle.State.RESUMED)
        pumpUntil("the page and the stored rows") { viewModel.items.value?.lastOrNull()?.seq == 230L }
        dwellForReadMark()

        val rows = shown()
        assertTrue("the rows on screen stay: $rows", 90 in rows)
        assertTrue("marks ${marks.marks.map { it.second }}, shown $rows", marks.marks.all { it.second.toInt() <= rows.last() })
    }
}
