package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.unreadDividerKey
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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

    private fun show(messages: List<FeedItem>, state: FeedUi = FeedUi(messages)) {
        items = messages
        ui = state
        jumpLatestCalls = 0
        clearCountCalls = 0
        compose.setContent {
            AppTheme {
                Box(Modifier.size(400.dp, 600.dp)) {
                    ChannelFeed(
                        ui.copy(items = items),
                        onLoadOlder = {},
                        onRefresh = {},
                        onLoadNewer = {},
                        onJumpToLatest = { jumpLatestCalls++ },
                        onClearNewBelow = {
                            clearCountCalls++
                            ui = ui.copy(newBelowCount = 0)
                        },
                        onSend = { true },
                        onRetry = {},
                        onVisibleSeqs = { seen = it },
                    )
                }
            }
        }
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
    fun theDividerSkipsOwnMessagesAndStandsAboveTheFirstUnreadOneFromOthers() {
        val rows = listOf(message(35, own = true), message(36), message(37, own = true))

        assertEquals(rows[1].key, unreadDividerKey(rows, 35, hasMoreBefore = false))
        assertEquals(null, unreadDividerKey(listOf(rows[0], rows[2]), 35, hasMoreBefore = false))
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
        compose.waitForIdle()

        compose.onNodeWithText("1 new message").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("msg 41").assertIsDisplayed()
        compose.onNodeWithText("1 new message").assertDoesNotExist()
        assertEquals(1, clearCountCalls)
        assertEquals(41L, seen.max())
    }
}
