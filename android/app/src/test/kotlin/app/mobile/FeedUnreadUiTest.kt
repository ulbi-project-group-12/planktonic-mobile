package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.MarkAllOutcome
import app.mobile.ui.feed.UnreadAboveUi
import app.mobile.ui.feed.scrollAfterFinger
import app.mobile.ui.feed.unreadDividerKey
import app.mobile.ui.theme.AppTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.test.performTextInput
import app.mobile.ui.feed.MessageActions
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** The first-unread divider, the new-messages pill and following the end (UL-780). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class FeedUnreadUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var items by mutableStateOf(emptyList<FeedItem>())
    private var ui by mutableStateOf(FeedUi(emptyList()))
    private var seen = emptySet<Long>()
    private var jumpLatestCalls = 0
    private var clearCountCalls = 0
    private var clearedThrough = 0L
    private var loadNewerCalls = 0
    private var loadOlderCalls = 0
    private var firstUnreadCalls = 0
    private var markAllCalls = 0
    private var acceptNewer = true
    private var covered = false
    private var windowFocused by mutableStateOf(true)
    private var screenHeight by mutableStateOf(600.dp)
    private var feedShown by mutableStateOf(true)

    /** What the view model would do with the oldest row on screen. */
    private var onFirst: (Long?) -> Unit = {}

    private fun message(seq: Long, body: String = "msg $seq", own: Boolean = false) = FeedItem(
        authorId = if (own) "me" else "ada",
        clientMsgId = "m$seq",
        authorName = if (own) "Me" else "Ada",
        body = body,
        createdAt = 1_765_000_000_000L + seq,
        edited = false,
        deleted = false,
        deletedByModerator = false,
        status = MessageStatus.SENT,
        seq = seq,
        own = own,
    )

    private fun show(
        messages: List<FeedItem>,
        state: FeedUi = FeedUi(messages),
        restoration: StateRestorationTester? = null,
        acceptNewerRequests: Boolean = true,
        height: Dp = 600.dp,
        width: Dp = 400.dp,
        fontScale: Float = 1f,
    ) {
        items = messages
        ui = state
        screenHeight = height
        jumpLatestCalls = 0
        clearCountCalls = 0
        loadNewerCalls = 0
        loadOlderCalls = 0
        firstUnreadCalls = 0
        markAllCalls = 0
        acceptNewer = acceptNewerRequests
        val content: @Composable () -> Unit = {
            AppTheme {
                // Robolectric leaves the focus with the window under a dialog: the test says who has it.
                val window = LocalWindowInfo.current
                val info = remember(window) {
                    object : WindowInfo by window {
                        override val isWindowFocused get() = windowFocused
                    }
                }
                val density = Density(LocalDensity.current.density, fontScale)
                if (feedShown) CompositionLocalProvider(LocalWindowInfo provides info, LocalDensity provides density) { Box(Modifier.size(width, screenHeight)) {
                    ChannelFeed(
                        ui.copy(items = items),
                        onLoadOlder = { loadOlderCalls++ },
                        onRefresh = {},
                        onLoadNewer = { loadNewerCalls++; acceptNewer },
                        onJumpToLatest = { jumpLatestCalls++ },
                        onClearNewBelow = {
                            clearCountCalls++
                            clearedThrough = it
                            ui = ui.copy(newBelowCount = 0)
                        },
                        onSend = { true },
                        onRetry = {},
                        onVisibleSeqs = { rows, first ->
                            seen = rows
                            onFirst(first)
                        },
                        onJumpToFirstUnread = {
                            firstUnreadCalls++
                            ui = ui.copy(jumpSeq = 1, jumpToken = ui.jumpToken + 1, firstUnreadToken = ui.jumpToken + 1)
                        },
                        onMarkAllRead = {
                            markAllCalls++
                            ui = ui.copy(unreadAbove = null, markAllOutcome = MarkAllOutcome(markAllCalls, ok = true))
                        },
                        onFeedCovered = { covered = it },
                    )
                } }
            }
        }
        if (restoration == null) compose.setContent(content) else restoration.setContent(content)
        compose.waitForIdle()
    }

    @Test
    fun aJumpShowsTheFrozenNewDividerAboveTheFirstUnreadMessage() {
        show(
            (1L..40L).map(::message),
            FeedUi(
                items = (1L..40L).map(::message),
                firstUnreadSeq = 35,
                jumpSeq = 35,
                jumpToken = 1,
                hasMoreBefore = true,
            ),
        )

        compose.onNodeWithText("New").assertIsDisplayed()
        compose.onNode(isHeading()).assertIsDisplayed()
        compose.onNodeWithText("msg 35").assertIsDisplayed()
    }

    @Test
    fun aJumpCentresItsTargetInTheVisibleList() {
        show(
            (1L..40L).map(::message),
            FeedUi(
                items = (1L..40L).map(::message),
                firstUnreadSeq = 35,
                jumpSeq = 35,
                jumpToken = 1,
                hasMoreBefore = true,
            ),
        )

        val row = compose.onNodeWithText("msg 35").getBoundsInRoot()
        val list = compose.onNode(hasScrollToIndexAction()).getBoundsInRoot()
        val rowCentre = (row.top.value + row.bottom.value) / 2f
        val listCentre = (list.top.value + list.bottom.value) / 2f

        assertEquals(listCentre, rowCentre, 24f)
    }

    @Test
    fun aJumpToARowTallerThanTheListKeepsItsStartVisible() {
        val tall = "tall start" + ("\n\n" + "x ".repeat(30)).repeat(80) + "\n\ntall end"
        val rows = (1L..6L).map { seq -> if (seq == 3L) message(seq, tall) else message(seq) }
        show(rows, FeedUi(items = rows, jumpSeq = 3, jumpToken = 1))

        val body = compose.onNodeWithText("tall start", substring = true).getBoundsInRoot()
        val list = compose.onNode(hasScrollToIndexAction()).getBoundsInRoot()

        assertTrue(body.top.value >= list.top.value)
        assertTrue(body.top.value < listCentre(list))
    }

    private fun listCentre(bounds: androidx.compose.ui.unit.DpRect): Float =
        (bounds.top.value + bounds.bottom.value) / 2f

    @Test
    fun recreationKeepsTheReadersPositionInsteadOfRepeatingAJump() {
        val restoration = StateRestorationTester(compose)
        show(
            (1L..40L).map(::message),
            FeedUi(
                items = (1L..40L).map(::message),
                jumpSeq = 35,
                jumpToken = 1,
                hasMoreBefore = true,
            ),
            restoration,
        )
        compose.onNode(hasScrollToIndexAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 120f) }
        compose.waitForIdle()
        val before = compose.onNodeWithText("msg 35").getBoundsInRoot()

        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()

        assertEquals(before, compose.onNodeWithText("msg 35").getBoundsInRoot())
    }

    @Test
    fun textThatCouldNotBeStoredIsBackInTheComposerBeforeWhatWasTypedSince() {
        var current by mutableStateOf(FeedUi(items = listOf(message(1))))
        compose.setContent {
            AppTheme {
                Box(Modifier.size(400.dp, 600.dp)) {
                    ChannelFeed(
                        current, onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {},
                        actions = MessageActions(onUnsentTextTaken = { current = current.copy(unsentText = null) }),
                    )
                }
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("typed since")
        current = current.copy(unsentText = "lost")
        compose.waitForIdle()
        compose.onNodeWithText("lost\ntyped since").assertIsDisplayed()
        assertNull(current.unsentText)
    }

    @Test
    fun aFirstJumpAfterProcessDeathIsNotSwallowedByTheRestoredTokens() {
        val rows = (1L..40L).map(::message)
        var current = FeedUi(
            items = rows,
            jumpSeq = 35,
            jumpToken = 1,
            hasMoreBefore = true,
            restorationId = "before-death",
        )
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            AppTheme {
                Box(Modifier.size(400.dp, 600.dp)) {
                    ChannelFeed(
                        current,
                        onLoadOlder = {},
                        onRefresh = {},
                        onSend = { true },
                        onRetry = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        // After process death the view model restarts its tokens; its first jump is 1 again.
        current = current.copy(jumpSeq = 5, jumpToken = 1, restorationId = "after-death")
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()

        compose.onNodeWithText("msg 5").assertIsDisplayed()
    }

    @Test
    fun aJumpToTheNewestRowKeepsItVisible() {
        show(
            (1L..40L).map(::message),
            FeedUi(items = (1L..40L).map(::message), jumpSeq = 40, jumpToken = 1),
        )

        compose.onNodeWithText("msg 40").assertIsDisplayed()
    }

    @Test
    fun aJumpToTheOldestRowKeepsItVisible() {
        show(
            (1L..40L).map(::message),
            FeedUi(items = (1L..40L).map(::message), jumpSeq = 1, jumpToken = 1),
        )

        compose.onNodeWithText("msg 1").assertIsDisplayed()
    }

    @Test
    fun aPageEdgeAloneMakesNoDividerWhenTheMessagesBeforeItAreUnknown() {
        show(
            (10L..40L).map(::message),
            FeedUi(
                items = (10L..40L).map(::message),
                firstUnreadSeq = 9,
                hasMoreBefore = true,
                jumpSeq = 10,
                jumpToken = 1,
            ),
        )

        compose.onNodeWithText("New").assertDoesNotExist()
    }

    @Test
    fun theDividerMayStandAtTheFirstRowWhenNothingBeforeItExists() {
        show(
            (10L..40L).map(::message),
            FeedUi(items = (10L..40L).map(::message), firstUnreadSeq = 9, hasMoreBefore = false, jumpSeq = 10, jumpToken = 1),
        )

        compose.onNodeWithText("New").assertIsDisplayed()
    }

    @Test
    fun theUnreadBarExposesBothActionsToClicksAndScreenReaders() {
        val rows = (1L..12L).map(::message)
        show(rows, FeedUi(rows, unreadAbove = UnreadAboveUi(3)))

        compose.onNodeWithText("3 unread above").assertIsDisplayed()
        compose.onNodeWithText("Go to first unread").assertHasClickAction().performClick()
        compose.waitForIdle()
        assertEquals(1, firstUnreadCalls)
        compose.onNodeWithContentDescription("Jumped to the first unread message").assertIsDisplayed()
        compose.onNode(isFocused()).fetchSemanticsNode()

        compose.onNodeWithText("Mark all read").assertHasClickAction().performClick()
        compose.waitForIdle()
        assertEquals(1, markAllCalls)
        compose.onNodeWithContentDescription("Channel marked as read").assertIsDisplayed()
        compose.onNode(isFocused()).fetchSemanticsNode()
    }

    @Test
    fun rowsUnderTheUnreadBarDoNotCountAsSeen() {
        val rows = (1L..40L).map(::message)
        val state = { unread: UnreadAboveUi? ->
            FeedUi(rows, firstUnreadSeq = 20, jumpSeq = 35, jumpToken = 1, hasMoreBefore = true, unreadAbove = unread)
        }
        show(rows, state(null))
        val withoutBar = seen
        ui = ui.copy(unreadAbove = UnreadAboveUi(3))
        compose.waitForIdle()
        val withBar = seen

        // Only the oldest rows, at the visual top, lie under it: the newest one stays readable.
        assertTrue("without $withoutBar with $withBar", withBar.min() > withoutBar.min())
        assertEquals(withoutBar.filter { it >= withBar.min() }.toSet(), withBar)
    }

    @Test
    fun anotherJumpIsNotAnnouncedAsTheFirstUnreadOne() {
        val rows = (1L..40L).map(::message)
        show(rows, FeedUi(rows, unreadAbove = UnreadAboveUi(3)))

        // The action was pressed, but a later jump is the one that landed.
        ui = ui.copy(jumpSeq = 20, jumpToken = 2, firstUnreadToken = 1)
        compose.waitForIdle()

        compose.onNodeWithText("msg 20").assertIsDisplayed()
        compose.onNodeWithContentDescription("Jumped to the first unread message").assertDoesNotExist()
    }

    @Test
    fun theFocusOfTheActionIsNotTakenAgainWhenItsRowComesBack() {
        val rows = (1L..40L).map(::message)
        show(rows, FeedUi(rows, unreadAbove = UnreadAboveUi(3)))
        compose.onNodeWithText("Go to first unread").performClick()
        compose.waitForIdle()
        compose.onNode(isFocused()).fetchSemanticsNode()

        compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(39)
        compose.waitForIdle()

        compose.onNodeWithText("msg 1").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertIsFocused()
    }

    @Test
    fun aJumpWaitsForItsOwnRowsInsteadOfSettlingForALaterOne() {
        val newest = (150L..200L).map(::message)
        show(newest, FeedUi(newest, hasMoreBefore = true))

        // The token is there before the window's rows are.
        ui = ui.copy(jumpSeq = 41, jumpToken = 1)
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("msg 150").fetchSemanticsNodes().isEmpty())

        items = (20L..70L).map(::message)
        compose.waitForIdle()
        compose.onNodeWithText("msg 41").assertIsDisplayed()
    }

    @Test
    fun aDialogOfAnyScreenCoversTheFeedAndEveryCoverIsReleased() {
        val rows = listOf(message(1, own = true))
        show(rows, FeedUi(rows))
        assertFalse(covered)
        windowFocused = false
        compose.waitForIdle()
        assertTrue(covered)
        windowFocused = true
        compose.waitForIdle()
        assertFalse(covered)

        compose.onNodeWithText("msg 1").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Delete").performClick()
        compose.waitForIdle()
        assertTrue(covered)
        // The channel closes under its own dialog.
        feedShown = false
        compose.waitForIdle()
        assertFalse(covered)
    }

    @Test
    fun aFailedUnreadBarShowsTheErrorAndTurnsItsActionIntoRetry() {
        val rows = (1L..12L).map(::message)
        show(rows, FeedUi(rows, unreadAbove = UnreadAboveUi(3, failed = true)), width = 240.dp)

        compose.onNodeWithText("Could not mark the channel read.").assertIsDisplayed()
        compose.onNodeWithText("Go to first unread").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertHasClickAction().performClick()
        assertEquals(1, markAllCalls)
    }

    @Test
    fun theDividerSkipsOwnMessagesAndStandsAboveTheFirstUnreadOneFromOthers() {
        val rows = listOf(message(35, own = true), message(36), message(37, own = true))

        assertEquals(rows[1].key, unreadDividerKey(rows, 35, hasMoreBefore = false))
        // A gap stops the proof at the earliest position rather than visually skipping what may hide in it.
        assertEquals(rows[0].key, unreadDividerKey(listOf(rows[0], rows[2]), 35, hasMoreBefore = false))
    }

    @Test
    fun thePillIsAButtonWithACountAndItsTapReturnsToLatest() {
        show(
            (1L..40L).map(::message),
            FeedUi(
                items = (1L..40L).map(::message),
                hasMoreAfter = true,
                newBelowCount = 3,
                windowActive = true,
            ),
        )

        val pill = compose.onNodeWithText("3 new messages")
        pill.assertIsDisplayed()
        assertEquals(Role.Button, pill.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role))
        pill.performClick()
        compose.waitForIdle()

        assertEquals(0, clearCountCalls)
        assertEquals(1, jumpLatestCalls)
    }

    @Test
    fun atTheEndTheFeedFollowsANewMessage() {
        show((1L..40L).map(::message))

        items = items + message(41)
        compose.waitForIdle()

        compose.onNodeWithText("msg 41").assertIsDisplayed()
        compose.onNodeWithText("1 new message").assertDoesNotExist()
    }

    @Test
    fun scrolledUpTheListDoesNotFollowAndThePillCountsTheArrival() {
        show((1L..40L).map(::message))
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(20)
        compose.waitForIdle()

        items = items + message(41)
        ui = ui.copy(newBelowCount = 1)
        compose.waitForIdle()

        compose.onNodeWithText("msg 41").assertDoesNotExist()
        compose.onNodeWithText("1 new message").assertIsDisplayed()
    }

    @Test
    fun scrolledUpAnArrivalDoesNotMoveTheRowsOnScreen() {
        show((1L..40L).map(::message))
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(20)
        compose.waitForIdle()
        val before = compose.onNodeWithText("msg 20").getBoundsInRoot()

        items = items + message(41)
        compose.waitForIdle()

        assertEquals(before, compose.onNodeWithText("msg 20").getBoundsInRoot())
    }

    @Test
    fun scrollingToTheEndByHandAlsoClearsTheCount() {
        show((1L..40L).map(::message))
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(20)
        compose.waitForIdle()
        items = items + message(41)
        ui = ui.copy(newBelowCount = 1)
        compose.waitForIdle()
        compose.onNodeWithText("1 new message").assertIsDisplayed()

        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()

        compose.onNodeWithText("1 new message").assertDoesNotExist()
    }

    @Test
    fun reachingTheLiveEndWhenAWindowJoinsClearsItsCount() {
        show(
            (1L..40L).map(::message),
            FeedUi(
                items = (1L..40L).map(::message),
                hasMoreAfter = true,
                newBelowCount = 3,
                windowActive = true,
            ),
        )
        compose.onNodeWithText("3 new messages").assertIsDisplayed()

        ui = ui.copy(hasMoreAfter = false, windowActive = false)
        compose.waitForIdle()

        assertEquals(1, clearCountCalls)
        compose.onNodeWithText("3 new messages").assertDoesNotExist()
    }

    @Test
    fun tappingTheCountScrollsToTheEndAndClearsIt() {
        show((1L..40L).map(::message))
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(20)
        compose.waitForIdle()
        items = items + message(41)
        ui = ui.copy(newBelowCount = 1)
        compose.waitForIdle()

        compose.onNodeWithText("1 new message").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("msg 41").assertIsDisplayed()
        compose.onNodeWithText("1 new message").assertDoesNotExist()
        assertEquals(1, clearCountCalls)
        assertEquals(41L, seen.max())
    }

    @Test
    fun scrolledAwayFromTheLiveEndWithoutAnythingNewShowsBackToLatest() {
        show((1L..40L).map(::message))
        compose.onNodeWithText("Back to latest").assertDoesNotExist()

        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(20)
        compose.waitForIdle()

        compose.onNodeWithText("Back to latest").assertIsDisplayed()
    }

    @Test
    fun aForwardPageKeepsTheRowsOnScreenAndDoesNotAskAgainWithoutANewReach() {
        show(
            (1L..40L).map(::message),
            FeedUi(
                items = (1L..40L).map(::message),
                hasMoreAfter = true,
                windowActive = true,
                jumpSeq = 20,
                jumpToken = 1,
            ),
        )
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()
        assertEquals(1, loadNewerCalls)

        ui = ui.copy(loadingNewer = true)
        compose.waitForIdle()
        val before = compose.onNodeWithText("msg 40").getBoundsInRoot()
        items = (1L..90L).map(::message)
        ui = ui.copy(loadingNewer = false)
        compose.waitForIdle()

        assertEquals(before, compose.onNodeWithText("msg 40").getBoundsInRoot())
        assertEquals(1, loadNewerCalls)
    }

    @Test
    fun aJoinKeepsTheRowsOnScreen() {
        show(
            (1L..90L).map(::message),
            FeedUi(
                items = (1L..90L).map(::message),
                hasMoreAfter = true,
                windowActive = true,
                jumpSeq = 41,
                jumpToken = 1,
            ),
        )
        compose.waitForIdle()
        val before = compose.onNodeWithText("msg 41").getBoundsInRoot()

        items = (1L..200L).map(::message)
        ui = ui.copy(hasMoreAfter = false, windowActive = false)
        compose.waitForIdle()

        assertEquals(before, compose.onNodeWithText("msg 41").getBoundsInRoot())
    }

    @Test
    fun theNewerPageIsNotRequestedBeforeTheJumpIsPlaced() {
        show(
            (1L..40L).map(::message),
            FeedUi(
                items = (1L..40L).map(::message),
                hasMoreAfter = true,
                windowActive = true,
                navigationLoading = true,
            ),
        )
        compose.waitForIdle()
        assertEquals(0, loadNewerCalls)

        ui = ui.copy(navigationLoading = false, jumpSeq = 40, jumpToken = 1)
        compose.waitForIdle()

        assertEquals(1, loadNewerCalls)
    }

    @Test
    fun aNewerPageDeferredDuringRefreshIsRequestedWhenItEnds() {
        show(
            (1L..40L).map(::message),
            FeedUi(
                items = (1L..40L).map(::message),
                hasMoreAfter = true,
                windowActive = true,
                refreshing = true,
            ),
        )
        compose.waitForIdle()
        assertEquals(0, loadNewerCalls)

        ui = ui.copy(refreshing = false)
        compose.waitForIdle()

        assertEquals(1, loadNewerCalls)
    }

    @Test
    fun aNewerRequestRefusedDuringARefreshIsMadeWhenItEnds() {
        show(
            (1L..40L).map(::message),
            FeedUi(items = (1L..40L).map(::message), hasMoreAfter = true, windowActive = true, refreshing = true),
            acceptNewerRequests = false,
        )
        ui = ui.copy(refreshing = false)
        compose.waitForIdle()
        assertEquals(1, loadNewerCalls)

        acceptNewer = true
        ui = ui.copy(refreshing = true)
        compose.waitForIdle()
        ui = ui.copy(refreshing = false)
        compose.waitForIdle()

        assertEquals(2, loadNewerCalls)
    }

    @Test
    fun aNewerPageDroppedByANavigationIsRequestedAgain() {
        show(
            (1L..40L).map(::message),
            FeedUi(items = (1L..40L).map(::message), hasMoreAfter = true, windowActive = true),
        )
        assertEquals(1, loadNewerCalls)

        // The navigation drops that page; it ends without moving the list away from the window's end.
        ui = ui.copy(navigationLoading = true)
        compose.waitForIdle()
        ui = ui.copy(navigationLoading = false)
        compose.waitForIdle()

        assertEquals(2, loadNewerCalls)
    }

    @Test
    fun anOlderPageDeferredDuringRefreshIsRequestedWhenItEnds() {
        show(
            (1L..40L).map(::message),
            FeedUi(items = (1L..40L).map(::message), hasMoreBefore = true, refreshing = true),
        )
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(40)
        compose.waitForIdle()
        assertEquals(0, loadOlderCalls)

        ui = ui.copy(refreshing = false)
        compose.waitForIdle()

        assertEquals(1, loadOlderCalls)
    }

    @Test
    fun afterAWindowJoinsAtTheLiveEndANewArrivalIsFollowed() {
        show(
            (1L..200L).map(::message),
            FeedUi(items = (1L..200L).map(::message), windowActive = true),
        )
        ui = ui.copy(windowActive = false)
        compose.waitForIdle()

        items = items + (201L..205L).map(::message)
        ui = ui.copy(newBelowCount = 5)
        compose.waitForIdle()

        compose.onNodeWithText("msg 205").assertIsDisplayed()
    }

    @Test
    fun theRetryAndTheSpinnerOfTheNextPageStandAboveThePill() {
        val rows = (1L..40L).map(::message)
        show(rows, FeedUi(items = rows, hasMoreAfter = true, windowActive = true, newerFailed = true))
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()
        val pill = compose.onNodeWithText("Back to latest").getBoundsInRoot()
        val retry = compose.onNodeWithText("Try again").getBoundsInRoot()
        assertTrue("retry $retry lies under the pill $pill", retry.bottom <= pill.top)

        ui = ui.copy(newerFailed = false)
        compose.waitForIdle()
        val spinner = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).getBoundsInRoot()
        assertTrue("spinner $spinner lies under the pill $pill", spinner.bottom <= pill.top)
    }

    /** Forty messages of a window, scrolled to its end, where the "newer" row with its retry stands. */
    private fun showWindowsEnd(rows: List<FeedItem> = (1L..40L).map(::message), height: Dp = 600.dp) {
        show(rows, FeedUi(items = rows, hasMoreAfter = true, windowActive = true, newerFailed = true), height = height)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()
    }

    private fun unsent(body: String) = message(99, body = body, own = true).copy(seq = null, status = MessageStatus.FAILED)

    private fun top(seq: Long) = compose.onNodeWithText("msg $seq").getBoundsInRoot().top

    @Test
    fun aPageThatComesInOneCompositionKeepsTheRowsOnScreen() {
        showWindowsEnd()
        val before = top(40)
        items = (1L..140L).map(::message)
        ui = ui.copy(newerFailed = false)
        compose.waitForIdle()
        assertEquals(before, top(40))
        assertTrue("seen $seen", seen.max() < 50)
    }

    @Test
    fun aPageThatComesTogetherWithItsJoinKeepsTheRowsOnScreen() {
        showWindowsEnd()
        val before = top(40)
        items = (1L..200L).map(::message)
        ui = ui.copy(newerFailed = false, hasMoreAfter = false, windowActive = false)
        compose.waitForIdle()
        assertEquals(before, top(40))
        assertTrue("seen $seen", seen.max() < 50)
    }

    @Test
    fun aPageThatComesWhileTheLastRowGoesKeepsTheRowBeforeIt() {
        showWindowsEnd()
        val before = top(39)
        items = (1L..140L).filter { it != 40L }.map(::message)
        compose.waitForIdle()
        assertEquals(before, top(39))
    }

    @Test
    fun aPageAboveAnUnsentMessageKeepsTheRowsOnScreen() {
        val mine = unsent("mine")
        showWindowsEnd((1L..40L).map(::message) + mine)
        ui = ui.copy(newerFailed = false, loadingNewer = true)
        compose.waitForIdle()
        val before = top(40)
        items = (1L..140L).map(::message) + mine
        ui = ui.copy(loadingNewer = false)
        compose.waitForIdle()
        assertEquals(before, top(40))
        assertTrue("seen $seen", seen.max() < 50)
    }

    @Test
    fun anUnsentMessageThatFillsTheScreenStaysWhenAPageComes() {
        val mine = unsent("mine\n".repeat(60))
        showWindowsEnd((1L..40L).map(::message) + mine)
        ui = ui.copy(newerFailed = false, loadingNewer = true)
        compose.waitForIdle()
        items = (1L..140L).map(::message) + mine
        ui = ui.copy(loadingNewer = false)
        compose.waitForIdle()
        assertEquals(emptySet<Long>(), seen)
    }

    @Test
    fun aMessageSentAtTheWindowsEndIsShownWhole() {
        showWindowsEnd()
        items = items + unsent("mine\n".repeat(12))
        compose.waitForIdle()
        compose.onNodeWithText("Try again").assertIsDisplayed()
    }

    @Test
    fun onAListLowerThanTheNewerRowAPageDoesNotMoveTheReaderToItsEnd() {
        // The banner is not shown here, so the rest of the height is the composer's.
        showWindowsEnd(height = 160.dp)
        assertEquals("the newer row fills the list", emptySet<Long>(), seen)
        items = (1L..140L).map(::message)
        ui = ui.copy(newerFailed = false)
        compose.waitForIdle()
        assertTrue("seen $seen", seen.isNotEmpty() && seen.all { it in 40L..50L })
    }

    @Test
    fun anArrivalAboveAnUnsentMessageAtTheLiveEndKeepsTheEnd() {
        val mine = unsent("mine")
        show((1L..40L).map(::message) + mine)
        val end = compose.onNodeWithText("mine").getBoundsInRoot()
        items = (1L..41L).map(::message) + mine
        compose.waitForIdle()
        assertEquals(end, compose.onNodeWithText("mine").getBoundsInRoot())
        compose.onNodeWithText("msg 41").assertIsDisplayed()
    }

    @Test
    fun aJumpThatComesTogetherWithAPageIsPlaced() {
        showWindowsEnd()
        items = (1L..140L).map(::message)
        ui = ui.copy(newerFailed = false, jumpSeq = 100, jumpToken = 1)
        compose.waitForIdle()
        compose.onNodeWithText("msg 100").assertIsDisplayed()
    }

    /** A window read near its end, its newest rows just below the screen, as while a page is out. */
    private fun showAboveWindowsEnd(firstIndex: Int) {
        val rows = (1L..90L).map(::message)
        show(rows, FeedUi(items = rows, hasMoreAfter = true, loadingNewer = true, windowActive = true))
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(firstIndex)
        compose.waitForIdle()
    }

    @Test
    fun aPageWithItsJoinKeepsTheRowsOnScreenHoweverManyRowsCome() {
        for ((firstIndex, added) in listOf(0 to 129, 0 to 130, 0 to 140, 0 to 400, 29 to 100, 29 to 101, 30 to 129, 30 to 130)) {
            if (firstIndex == 0 && added == 129) showAboveWindowsEnd(firstIndex) else resetAboveWindowsEnd(firstIndex)
            val newest = 90L - firstIndex
            val before = top(newest)
            items = (1L..90L + added).map(::message)
            ui = ui.copy(hasMoreAfter = false, loadingNewer = false, windowActive = false)
            compose.waitForIdle()
            assertEquals("first $firstIndex, $added rows", before, top(newest))
            assertTrue("first $firstIndex, $added rows, seen $seen", seen.max() <= newest + 1)
        }
    }

    private fun resetAboveWindowsEnd(firstIndex: Int) {
        val rows = (1L..90L).map(::message)
        items = rows
        ui = FeedUi(items = rows, hasMoreAfter = true, loadingNewer = true, windowActive = true)
        compose.waitForIdle()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(firstIndex)
        compose.waitForIdle()
    }

    @Test
    fun storedRowsShownBeforeTheOpeningJumpDoNotClearTheCount() {
        val rows = (198L..200L).map(::message)
        show(rows, FeedUi(items = rows, navigationLoading = true, newBelowCount = 160))
        assertEquals(0, clearCountCalls)
        ui = ui.copy(navigationLoading = false)
        compose.waitForIdle()
        assertEquals("the end reached by the reader clears it", 1, clearCountCalls)
    }

    @Test
    fun theEndClearsTheCountThroughItsLastConfirmedMessage() {
        val rows = (198L..200L).map(::message) + unsent("mine")
        show(rows, FeedUi(items = rows, newBelowCount = 1))
        assertEquals(200L, clearedThrough)
    }

    @Test
    fun aTallUnsentMessageDoesNotClearTheCountOfRowsBehindIt() {
        val rows = (198L..201L).map(::message) + unsent((1..80).joinToString("\n") { "line $it" })
        show(rows, FeedUi(items = rows, newBelowCount = 1))
        assertTrue("only the unsent message shows: $seen", seen.isEmpty())
        assertEquals(0, clearCountCalls)

        compose.onNodeWithText("1 new message").performClick()
        compose.waitForIdle()
        assertTrue("the pill leads to it: $seen", 201L in seen)
    }

    @Test
    fun thePillGoesOnceTheNewMessageIsSeenAboveTwoTallUnsentOnes() {
        val tall = (1..80).joinToString("\n") { "line $it" }
        val rows = (198L..201L).map(::message) + unsent(tall) + unsent("$tall 2").copy(clientMsgId = "second")
        show(rows, FeedUi(items = rows, newBelowCount = 1))
        assertEquals(0, clearCountCalls)

        compose.onNodeWithText("1 new message").performClick()
        compose.waitForIdle()

        assertTrue("the pill leads to it: $seen", 201L in seen)
        assertEquals(201L, clearedThrough)
        compose.onNodeWithText("1 new message").assertDoesNotExist()
        compose.onNodeWithText("Back to latest").assertDoesNotExist()
        // It stays so: neither the pill nor the count comes back by itself.
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals(1, clearCountCalls)
        compose.onNodeWithText("Back to latest").assertDoesNotExist()
    }

    @Test
    fun awayFromTheEndWithoutAnyConfirmedRowThePillPromisesNoNewMessage() {
        val tall = (1..80).joinToString("\n") { "line $it" }
        val rows = listOf("first", "second", "third").map { unsent("$tall $it").copy(clientMsgId = it) }
        show(rows, FeedUi(items = rows, newBelowCount = 1))
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(2)
        compose.waitForIdle()
        compose.onNodeWithText("Back to latest").assertIsDisplayed()
        compose.onNodeWithText("1 new message").assertDoesNotExist()
    }

    @Test
    fun aCountWithoutAnyConfirmedRowShowsNoPill() {
        val rows = listOf(unsent("mine"))
        show(rows, FeedUi(items = rows, newBelowCount = 1))
        compose.onNodeWithText("1 new message").assertDoesNotExist()
        compose.onNodeWithText("Back to latest").assertDoesNotExist()

        items = listOf(message(1, body = (1..80).joinToString("\n") { "line $it" })) + unsent((1..80).joinToString("\n") { "mine $it" })
        compose.waitForIdle()
        compose.onNodeWithText("1 new message").performClick()
        compose.waitForIdle()
        assertTrue("it leads to the row once that is here: $seen", 1L in seen)
        compose.onNodeWithText("1 new message").assertDoesNotExist()
    }

    @Test
    fun theDividerDoesNotCountAsPartOfItsMessage() {
        val rows = (1L..40L).map(::message)
        show(rows, FeedUi(items = rows, firstUnreadSeq = 20, jumpSeq = 20, jumpToken = 1))
        val height = top(22) - top(21)
        val list = compose.onNode(hasScrollToIndexAction())
        // The content padding below the last row is not a part of the list a row can be seen in.
        val end = list.getBoundsInRoot().bottom - 8.dp
        var halves = 0
        repeat(200) {
            if (20L !in seen) return@repeat
            val message = end - compose.onNodeWithText("New").getBoundsInRoot().bottom - 6.dp
            if (message < height) halves++
            assertTrue("seen with $message of $height", message >= height / 2 - 2.dp)
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 2f) }
            compose.waitForIdle()
        }
        assertTrue("message 20 left the screen step by step", 20L !in seen && halves > 2)
    }

    @Test
    fun aMessageArrivingUnderAFingerDoesNotStopWatchingTheRows() {
        show((1L..40L).map(::message))
        val list = compose.onNode(hasScrollToIndexAction())
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, viewConfiguration.touchSlop + 2f))
        }
        items = (1L..41L).map(::message)
        compose.waitForIdle()
        list.performTouchInput { up() }
        compose.waitForIdle()
        list.performScrollToIndex(30)
        compose.waitForIdle()
        assertTrue("seen $seen", seen.isNotEmpty() && seen.max() < 20)
    }

    @Test
    fun aJumpThatComesUnderAFingerIsPlacedOnceItLetsGo() {
        show((1L..40L).map(::message), FeedUi(emptyList(), navigationLoading = true))
        val list = compose.onNode(hasScrollToIndexAction())
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, viewConfiguration.touchSlop + 2f))
        }
        items = (1L..90L).map(::message)
        ui = FeedUi(emptyList(), firstUnreadSeq = 41, jumpSeq = 41, jumpToken = 1, hasMoreAfter = true, windowActive = true)
        compose.waitForIdle()
        list.performTouchInput { moveBy(Offset(0f, 5f)) }
        compose.waitForIdle()
        assertTrue("rows held before the jump are not read: $seen", seen.isEmpty())
        assertEquals(0, loadNewerCalls)
        // The "newer" row goes while the finger is down: the target has another index now.
        ui = ui.copy(loadingNewer = true)
        compose.waitForIdle()
        list.performTouchInput { up() }
        compose.waitForIdle()
        val bounds = compose.onNodeWithText("msg 41").getBoundsInRoot()
        val middle = (list.getBoundsInRoot().top + list.getBoundsInRoot().bottom) / 2
        assertTrue("$bounds is in the middle, $middle", (bounds.top + bounds.bottom) / 2 - middle in (-20).dp..20.dp)
        assertTrue("$seen", 41L in seen)

        ui = ui.copy(loadingNewer = false)
        list.performScrollToIndex(0)
        compose.waitForIdle()
        assertTrue("paging goes on", loadNewerCalls > 0)
    }

    @Test
    fun aFingerThatTouchesAgainAtOnceDoesNotFreezeTheJump() {
        lateinit var listState: LazyListState
        lateinit var scope: CoroutineScope
        compose.setContent {
            listState = rememberLazyListState()
            scope = rememberCoroutineScope()
            LazyColumn(Modifier.size(400.dp, 600.dp), listState) {
                items(90) { Box(Modifier.size(400.dp, 50.dp)) }
            }
        }
        val list = compose.onNode(hasScrollToIndexAction())
        compose.mainClock.autoAdvance = false
        fun drag() = list.performTouchInput {
            down(center)
            repeat(4) { moveBy(Offset(0f, -viewConfiguration.touchSlop)) }
        }
        drag()
        compose.mainClock.advanceTimeByFrame()
        assertTrue(listState.isScrollInProgress)
        val jump = scope.launch { scrollAfterFinger(listState) { listState.scrollToItem(60) } }
        compose.mainClock.advanceTimeByFrame()
        assertTrue("the finger holds the list", jump.isActive && listState.firstVisibleItemIndex < 60)
        // A jump that spins never gives the main thread back: only another thread can end it.
        val frozen = AtomicBoolean()
        val watchdog = thread(isDaemon = true) {
            try {
                Thread.sleep(20_000)
                frozen.set(true)
                jump.cancel()
            } catch (_: InterruptedException) {
            }
        }
        list.performTouchInput { up() }
        drag()
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        list.performTouchInput { up() }
        repeat(60) { compose.mainClock.advanceTimeByFrame() }
        watchdog.interrupt()
        assertFalse("the jump froze the main thread", frozen.get())
        assertTrue("placed once the finger let go", jump.isCompleted && listState.firstVisibleItemIndex >= 60)
    }

    @Test
    fun aPageTheListPlacesByItselfDoesNotStopAFling() {
        showAboveWindowsEnd(10)
        compose.mainClock.autoAdvance = false
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown(startY = top + 100f, endY = top + 300f, durationMillis = 100) }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        val oldest = oldestShown()
        items = (1L..190L).map(::message)
        ui = ui.copy(loadingNewer = false)
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertTrue("the fling still moves the list: $oldest, ${oldestShown()}", oldestShown() < oldest - 2)
    }

    private fun oldestShown(): Long =
        (1L..90L).first { compose.onAllNodesWithText("msg $it").fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun storedRowsThatFollowAJoinKeepThePlaceAboveAnUnsentMessage() {
        val mine = unsent("mine")
        val rows = (1L..40L).map(::message) + mine
        // Joined: nothing more to load, but the window still covers Room's rows.
        show(rows, FeedUi(items = rows, windowActive = true))
        val before = top(40)
        items = (1L..140L).map(::message) + mine
        ui = ui.copy(windowActive = false)
        compose.waitForIdle()
        assertEquals(before, top(40))
    }

    @Test
    fun aMarkThatLeavesMessagesUnreadDoesNotSayTheChannelIsRead() {
        val rows = (1L..12L).map(::message)
        show(rows, FeedUi(rows, unreadAbove = UnreadAboveUi(3)))

        compose.runOnIdle { ui = ui.copy(markAllOutcome = MarkAllOutcome(1, ok = true, all = false)) }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Marked as read in part. Newer messages are still unread.").assertIsDisplayed()
        compose.onNodeWithText("3 unread above").assertIsDisplayed()
        compose.onNode(isFocused()).assertDoesNotExist()
        compose.onNodeWithContentDescription("Channel marked as read").assertDoesNotExist()

        // What is left may also be below the screen, without a bar.
        compose.runOnIdle { ui = ui.copy(unreadAbove = null, markAllOutcome = MarkAllOutcome(2, ok = true, all = false)) }
        compose.waitForIdle()
        compose.onNode(isFocused()).fetchSemanticsNode()
        compose.onNodeWithContentDescription("Channel marked as read").assertDoesNotExist()
    }

    @Test
    fun theBarDoesNotDecideAboutItselfByHidingRows() {
        val long = (1..30).joinToString("\n") { "line $it" }
        val rows = (1L..6L).map { message(it, body = long) }
        var changes = 0
        // As the view model: a bar for as long as some row is the oldest one on screen.
        onFirst = { first ->
            if ((first != null) != (ui.unreadAbove != null)) {
                changes++
                ui = ui.copy(unreadAbove = first?.let { UnreadAboveUi(3) })
            }
        }
        show(rows, FeedUi(rows, hasMoreBefore = false))
        var hidden = 0
        compose.mainClock.autoAdvance = false
        repeat(60) { step ->
            compose.onNode(hasScrollToIndexAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 20f) }
            compose.mainClock.advanceTimeBy(500)
            changes = 0
            compose.mainClock.advanceTimeBy(1_000)
            assertEquals("the bar comes and goes at step $step", 0, changes)
            if (seen.isEmpty() && ui.unreadAbove != null) hidden++
        }
        assertTrue("some place leaves no row readable under the bar", hidden > 0)
    }

    /** Rows read again (UL-833) grow, shrink or turn into deleted ones around the reader, who stays put. */
    @Test
    fun rowsThatChangeOutOfSightDoNotMoveTheOnesOnScreen() {
        val tall = (1..12).joinToString("\n") { "line $it" }
        for (index in listOf(20, 0)) {
            val rows = (1L..60L).map(::message)
            if (index == 20) show(rows, FeedUi(rows)) else compose.runOnIdle { items = rows }
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(index)
            compose.waitForIdle()
            val onScreen = seen.sorted()
            val before = onScreen.map { compose.onNodeWithText("msg $it").getBoundsInRoot() }
            assertTrue(onScreen.size > 3)
            assertEquals(index == 0, 60L in onScreen)

            // Further away than the rows that only touch the edge.
            compose.runOnIdle {
                items = rows.map { row ->
                    val seq = row.seq!!
                    when {
                        seq in onScreen.first() - 2..onScreen.last() + 2 -> row
                        seq % 3 == 0L -> row.copy(body = "", deleted = true)
                        else -> row.copy(body = tall, edited = true)
                    }
                }
            }
            compose.waitForIdle()

            assertEquals(onScreen, seen.sorted())
            assertEquals(before, onScreen.map { compose.onNodeWithText("msg $it").getBoundsInRoot() })
            assertEquals("nor does the feed go to its end", 0, jumpLatestCalls)
        }
    }

    /** Both actions of the bar put the focus on a row, but not while the reader writes. */
    @Test
    fun theBarsActionsLeaveTheFocusInTheFieldTheReaderWritesIn() {
        val rows = (1L..40L).map(::message)
        show(rows, FeedUi(rows, unreadAbove = UnreadAboveUi(3)))
        compose.onNode(hasSetTextAction()).performTextInput("half a sen")
        compose.onNode(hasSetTextAction()).assertIsFocused()

        compose.onNodeWithText("Go to first unread").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jumped to the first unread message").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertIsFocused()

        compose.onNodeWithText("Mark all read").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Channel marked as read").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertIsFocused()
    }

    @Test
    fun aFailedBarInLargeTextLeavesRoomToReadUnderIt() {
        val long = (1..30).joinToString("\n") { "line $it" }
        val rows = (1L..6L).map { message(it, body = long) }
        show(rows, FeedUi(rows, unreadAbove = UnreadAboveUi(3, failed = true)), height = 330.dp, width = 240.dp, fontScale = 2f)

        val list = compose.onNode(hasScrollToIndexAction()).getBoundsInRoot()
        val bar = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasScrollToIndexAction().not()).getBoundsInRoot()
        assertTrue("$bar in $list", (bar.bottom - bar.top) <= (list.bottom - list.top) / 2)
        assertEquals("the row that fills the rest can be read", setOf(6L), seen)

        // What does not fit is still there to press and to read.
        compose.onNodeWithText("Could not mark the channel read.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Try again").performScrollTo().performClick()
        assertEquals(1, markAllCalls)
    }

    /** Between two tall rows in a list hardly higher than a line, neither shows a whole one. */
    @Test
    fun aRowThatShowsLessThanALineIsNotSeen() {
        val long = (1..30).joinToString("\n") { "line $it" }
        val rows = (1L..6L).map { message(it, body = long) }
        var first: Long? = null
        onFirst = { first = it }
        show(rows, FeedUi(rows), height = LOW_LIST_SCREEN, fontScale = 2f)
        val list = compose.onNode(hasScrollToIndexAction()).getBoundsInRoot()
        // Two lines of 40 do not fit between the paddings of 8, one does.
        assertTrue("$list", (list.bottom - list.top) in 60.dp..90.dp)

        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        compose.waitForIdle()
        val met = mutableListOf(seen to first)
        repeat(20) {
            compose.onNode(hasScrollToIndexAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -5f) }
            compose.waitForIdle()
            met += seen to first
        }
        assertEquals("$met", listOf(setOf(5L) to 5L, emptySet<Long>() to null, setOf(6L) to 6L), met.distinct())
    }

    @Test
    fun aMarkWhoseRestIsNotKnownSaysOnlyThatItWasTaken() {
        val rows = (1L..12L).map(::message)
        show(rows, FeedUi(rows, unreadAbove = UnreadAboveUi(3)))

        for ((token, bar) in listOf(1 to UnreadAboveUi(3), 2 to null)) {
            compose.runOnIdle { ui = ui.copy(unreadAbove = bar, markAllOutcome = MarkAllOutcome(token, ok = true, all = null)) }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Messages marked as read").assertIsDisplayed()
            compose.onNodeWithContentDescription("still unread", substring = true).assertDoesNotExist()
            compose.onNodeWithContentDescription("Channel marked as read").assertDoesNotExist()
            // The bar keeps the focus as long as it is there.
            compose.onAllNodes(isFocused()).assertCountEquals(if (bar == null) 1 else 0)
        }
    }

    /** The list gets lower with the keyboard and a long draft, and higher again. */
    @Test
    fun aListTooLowForTheBarAndALineOfTextHasNoBarUntilItGrows() {
        val long = (1..30).joinToString("\n") { "line $it" }
        val rows = (1L..6L).map { message(it, body = long) }
        show(rows, FeedUi(rows, unreadAbove = UnreadAboveUi(3, failed = true)), fontScale = 2f)
        compose.onNodeWithText("Try again").assertIsDisplayed()

        compose.runOnIdle { screenHeight = LOW_LIST_SCREEN }
        compose.waitForIdle()
        for (text in listOf("3 unread above", "Go to first unread", "Try again", "Could not mark the channel read.")) {
            compose.onNodeWithText(text).assertDoesNotExist()
        }
        assertEquals("nothing covers the row", setOf(6L), seen)
        assertTrue("nor is there space for a bar above the oldest row", runCatching { compose.onNode(hasScrollToIndexAction()).performScrollToIndex(6) }.isFailure)

        // A bar that went in the higher list and is due again in the low one covers nothing either.
        val due = ui.unreadAbove
        for ((height, bar) in listOf(600.dp to due, 600.dp to null, LOW_LIST_SCREEN to null, LOW_LIST_SCREEN to due)) {
            compose.runOnIdle {
                screenHeight = height
                ui = ui.copy(unreadAbove = bar)
            }
            compose.waitForIdle()
        }
        assertEquals("nothing covers the row", setOf(6L), seen)

        compose.runOnIdle { screenHeight = 600.dp }
        compose.waitForIdle()
        compose.onNodeWithText("Could not mark the channel read.").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsDisplayed().performClick()
        assertEquals(1, markAllCalls)
    }

    private companion object {
        /** Leaves the list some 70 dp above the composer in text of twice the size. */
        val LOW_LIST_SCREEN = 160.dp
    }
}
