package app.mobile

import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.ChannelListPane
import app.mobile.chats.LostText
import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import app.mobile.chats.ChannelClosure
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.MessageStatus
import app.mobile.ui.chats.ChannelInfoScreen
import app.mobile.ui.chats.ChannelInfoState
import app.mobile.ui.chats.ChannelPane
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.feed.ThreadActions
import app.mobile.ui.feed.ThreadPane
import app.mobile.ui.feed.ThreadUi
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val CLOSED = "This channel is not available to you."

/** What stands in the place of a channel that is closed to the reader (UL-1055). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w400dp-h800dp")
class ClosedChannelUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val done = mutableListOf<String>()

    private fun item(seq: Long) = FeedItem(
        authorId = "$ADA", clientMsgId = "c$seq", authorName = "Ada", body = "msg $seq", createdAt = seq, edited = false, deleted = false,
        deletedByModerator = false, status = MessageStatus.SENT, seq = seq, id = "m$seq", saved = false,
    )

    private val rows = (1L..80L).map(::item)
    private var ui by mutableStateOf(FeedUi(items = rows))

    private fun feed() = compose.setContent { Feed() }

    @androidx.compose.runtime.Composable
    private fun Feed() {
        AppTheme {
            Surface(androidx.compose.ui.Modifier.fillMaxSize()) {
                ChannelFeed(ui, onLoadOlder = {}, onRefresh = { done += "again" }, onSend = { true }, onRetry = {}, actions = MessageActions(onSave = { _, _ -> }))
            }
        }
    }

    private fun close() {
        ui = ui.copy(items = null, closure = ChannelClosure.REFUSED)
        compose.waitForIdle()
        compose.onNodeWithText(CLOSED).assertIsDisplayed()
    }

    private fun reopen() {
        // The rows of Room come a moment after the channel.
        ui = ui.copy(closure = ChannelClosure.OPEN)
        compose.waitForIdle()
        ui = ui.copy(items = rows)
        compose.waitForIdle()
    }

    @Test
    fun aReaderOfOldMessagesComesBackToTheSamePlace() {
        feed()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(40)
        compose.waitForIdle()
        val shown = rows.first { compose.onAllNodes(androidx.compose.ui.test.hasText(it.body)).fetchSemanticsNodes().isNotEmpty() && it.seq!! > 30 }.body
        val top = compose.onNodeWithText(shown).getUnclippedBoundsInRoot().top
        close()
        compose.onNodeWithText(shown).assertDoesNotExist()
        reopen()
        assertEquals(top, compose.onNodeWithText(shown).getUnclippedBoundsInRoot().top)
    }

    /** The phone is turned while the channel is closed, and messages came meanwhile. */
    @Test
    fun aRotationWhileClosedKeepsThePlaceToo() {
        val tester = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        tester.setContent { Feed() }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(40)
        compose.waitForIdle()
        val shown = rows.first { compose.onAllNodes(androidx.compose.ui.test.hasText(it.body)).fetchSemanticsNodes().isNotEmpty() && it.seq!! > 30 }.body
        val top = compose.onNodeWithText(shown).getUnclippedBoundsInRoot().top
        close()
        repeat(2) { tester.emulateSavedInstanceStateRestore() }
        ui = ui.copy(closure = ChannelClosure.OPEN, items = rows + (81L..95L).map { item(it) })
        compose.waitForIdle()
        assertEquals(top, compose.onNodeWithText(shown).getUnclippedBoundsInRoot().top)
    }

    @Test
    fun aRotationWhileClosedKeepsTheEndToo() {
        val tester = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        tester.setContent { Feed() }
        close()
        tester.emulateSavedInstanceStateRestore()
        ui = ui.copy(closure = ChannelClosure.OPEN, items = rows + item(81) + item(82))
        compose.waitForIdle()
        compose.onNodeWithText("msg 82").assertIsDisplayed()
    }

    @Test
    fun aReaderAtTheEndComesBackToTheEnd() {
        feed()
        close()
        ui = ui.copy(closure = ChannelClosure.OPEN, items = rows + item(81) + item(82))
        compose.waitForIdle()
        compose.onNodeWithText("msg 82").assertIsDisplayed()
    }

    /** It is told, and an open menu does not wait below. */
    @Test
    fun whatWasOpenGoesWithTheChannel() {
        feed()
        compose.onNodeWithText("msg 80").performTouchInput { longClick() }
        compose.onNodeWithText("Add to saved").assertIsDisplayed()
        close()
        compose.onNodeWithText("Add to saved").assertDoesNotExist()
        compose.onNodeWithText(CLOSED).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("again"), done)
        ui = ui.copy(asking = true)
        compose.onNodeWithText("Try again").assertIsNotEnabled()
        reopen()
        compose.onNodeWithText("Add to saved").assertDoesNotExist()
    }

    @Test
    fun aQuestionDoesNotComeBackWithTheChannel() {
        ui = ui.copy(items = rows.map { it.copy(canModerate = true) })
        feed()
        compose.onNodeWithText("msg 80").performTouchInput { longClick() }
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete member's message").assertIsDisplayed()
        close()
        compose.onNodeWithText("Delete member's message").assertDoesNotExist()
        ui = ui.copy(closure = ChannelClosure.OPEN, items = rows.map { it.copy(canModerate = true) })
        compose.waitForIdle()
        compose.onNodeWithText("Delete member's message").assertDoesNotExist()
    }

    @Test
    fun aClosedThreadShowsNothingElse() {
        compose.setContent {
            AppTheme { ThreadPane(ThreadUi(closure = ChannelClosure.REFUSED, keepsText = true), beside = false, onClose = {}, actions = ThreadActions(onRetryAccess = { done += "access" }, onRetry = { done += "thread" })) }
        }
        compose.onNodeWithText("What you have not sent is kept on this device.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("access"), done)
    }

    @Test
    fun theNameGoesFromTheTitle() {
        var row by mutableStateOf(ChannelRow("$CHANNEL", "general", kind = ConversationKind.CHANNEL))
        compose.setContent { AppTheme { ChannelPane(row, showBack = true, onBack = {}, pins = { androidx.compose.material3.Text("pins") }) } }
        compose.onNodeWithText("general").assertExists()
        compose.onNodeWithText("pins").assertExists()
        row = row.copy(isClosed = true)
        compose.onNodeWithText("general").assertDoesNotExist()
        compose.onNodeWithText("pins").assertDoesNotExist()
        compose.onNodeWithText("Unavailable channel").assertExists()
    }

    /** Who is in it is not told, and leaving it stays possible. */
    @Test
    fun aboutAClosedChannelOnlyTheLeaveIsLeft() {
        val state = ChannelInfoState("$CHANNEL", slug = "team", kind = ConversationKind.GROUP, isRefused = true)
        compose.setContent { AppTheme { ChannelInfoScreen(state, onBack = {}, onRetry = { done += "again" }, onLeave = {}) } }
        compose.onNodeWithText(CLOSED).assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("again"), done)
        compose.onNodeWithText("Leave", substring = true).assertIsDisplayed()
    }

    /** Nothing to try once the loss is certain, as in the feed. */
    @Test
    fun aboutALostChannelThereIsNothingToTry() {
        val state = ChannelInfoState("$CHANNEL", slug = "team", kind = ConversationKind.GROUP, isRefused = true, isLost = true)
        compose.setContent { AppTheme { ChannelInfoScreen(state, onBack = {}, onRetry = {}, onLeave = {}) } }
        compose.onNodeWithText(CLOSED).assertIsDisplayed()
        compose.onNodeWithText("Try again").assertDoesNotExist()
    }

    private fun lost(key: String, text: String = "text $key", hasFiles: Boolean = false, isEdit: Boolean = false, mayBeSent: Boolean = false) =
        LostText(key, "$CHANNEL", rootId = null, signIn = 1, text, hasFiles, isEdit, mayBeSent)

    private fun clipboard() = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        .getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text

    /** The list takes what it is told to, as the screen does. */
    private fun lostFeed(vararg texts: LostText) {
        ui = ui.copy(items = null, closure = ChannelClosure.LOST, lost = texts.toList())
        val close = { keys: List<String> ->
            done += keys
            ui = ui.copy(lost = ui.lost.filterNot { it.key in keys })
        }
        compose.setContent { AppTheme { ChannelFeed(ui, onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {}, actions = MessageActions(onCloseLost = close)) } }
    }

    /** Copied, it is off the list, and the word about the copy stays until it is closed (UL-1103). */
    @Test
    fun whatWasNotSentIsToldAndCopied() {
        lostFeed(lost("a"), lost("b", hasFiles = true), lost("c", isEdit = true), lost("d", text = "", hasFiles = true))
        compose.onNodeWithText("3 messages of yours were not sent. The attached files were not sent. Your edit was not saved.")
            .assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithText("Copy my text").performClick()
        assertEquals("text a\n\ntext b\n\ntext c", clipboard())
        assertEquals(listOf("a", "b", "c"), done)
        compose.onNodeWithText("Text copied.").assertIsDisplayed()
        compose.onNodeWithText("Copy my text").assertDoesNotExist()
        compose.onNodeWithText("1 message of yours was not sent. The attached files were not sent.").assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        assertEquals(listOf("a", "b", "c", "d"), done)
        compose.onNodeWithText("Close").assertDoesNotExist()
    }

    @Test
    fun theWordAboutACopyIsClosedToo() {
        lostFeed(lost("a"))
        compose.onNodeWithText("Copy my text").performClick()
        compose.onNodeWithText("Text copied.").assertIsDisplayed()
        // Another loss: that text is not copied.
        ui = ui.copy(lost = listOf(lost("b")))
        compose.onNodeWithText("Text copied.").assertDoesNotExist()
        compose.onNodeWithText("Copy my text").performClick()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Text copied.").assertDoesNotExist()
        assertEquals(listOf("a", "b"), done)
    }

    /** Of an edit that is saved and lost again the key is the same, and the text is not copied. */
    @Test
    fun theWordAboutACopyIsNotOfALaterEdit() {
        lostFeed(lost("a", isEdit = true))
        compose.onNodeWithText("Copy my text").performClick()
        compose.onNodeWithText("Text copied.").assertIsDisplayed()
        ui = ui.copy(lost = listOf(lost("a", text = "another text", isEdit = true)))
        compose.onNodeWithText("Text copied.").assertDoesNotExist()
        compose.onNodeWithText("Copy my text").performClick()
        assertEquals("another text", clipboard())
        compose.waitForIdle()
        // The same text again is another loss too.
        ui = ui.copy(lost = listOf(lost("a", text = "another text", isEdit = true)))
        compose.onNodeWithText("Text copied.").assertDoesNotExist()
    }

    /** It is lost again before the list is drawn without it. */
    @Test
    fun theWordAboutACopyIsNotOfATextThatCameAtOnce() {
        var texts by mutableStateOf(listOf(lost("a", isEdit = true)))
        compose.setContent { AppTheme { app.mobile.ui.feed.LostTextsNotice(texts, { texts = listOf(lost("a", text = "another text", isEdit = true)) }) } }
        compose.onNodeWithText("Copy my text").performClick()
        compose.onNodeWithText("Text copied.").assertDoesNotExist()
        compose.onNodeWithText("Copy my text").assertIsDisplayed()
    }

    @Test
    fun theWordAboutACopySurvivesARotation() {
        val tester = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        var texts by mutableStateOf(listOf(lost("a"), lost("d", text = "", hasFiles = true)))
        tester.setContent { AppTheme { app.mobile.ui.feed.LostTextsNotice(texts, { keys -> texts = texts.filterNot { it.key in keys } }) } }
        compose.onNodeWithText("Copy my text").performClick()
        compose.onNodeWithText("Text copied.").assertIsDisplayed()
        tester.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Text copied.").assertIsDisplayed()
        texts = texts + lost("b")
        compose.onNodeWithText("Text copied.").assertDoesNotExist()
    }

    /** Some devices refuse the clipboard by policy. */
    @Test
    @Config(shadows = [RefusingClipboard::class])
    fun aFailedCopyKeepsTheText() {
        lostFeed(lost("a"))
        compose.onNodeWithText("Copy my text").performClick()
        assertEquals(emptyList<String>(), done)
        compose.onNodeWithText("Text copied.").assertDoesNotExist()
        compose.onNodeWithText("Copy my text").assertIsDisplayed()
        compose.onNodeWithText("Could not copy the text.").assertIsDisplayed()
    }

    @org.robolectric.annotation.Implements(android.content.ClipboardManager::class)
    class RefusingClipboard : org.robolectric.shadows.ShadowClipboardManager() {
        @Suppress("unused")
        @org.robolectric.annotation.Implementation
        override fun setPrimaryClip(clip: android.content.ClipData?) = throw SecurityException("by policy")
    }

    /** Of a request without a clear answer nobody knows. */
    @Test
    fun whatMayHaveBeenSentIsSaidSo() {
        ui = ui.copy(items = null, closure = ChannelClosure.LOST, lost = listOf(lost("a", mayBeSent = true)))
        feed()
        compose.onNodeWithText("1 message of yours may not have been sent.")
            .assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        ui = ui.copy(lost = listOf(lost("a"), lost("b", hasFiles = true, mayBeSent = true), lost("c", mayBeSent = true), lost("d", isEdit = true, mayBeSent = true)))
        compose.onNodeWithText(
            "1 message of yours was not sent. 2 messages of yours may not have been sent. The attached files may not have been sent. Your edit may not have been saved.",
        ).assertExists()
    }

    @Test
    fun ofFilesAloneThereIsNothingToCopy() {
        ui = ui.copy(items = null, closure = ChannelClosure.LOST, lost = listOf(lost("a", text = "", hasFiles = true)))
        feed()
        compose.onNodeWithText("The attached files were not sent.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Copy my text").assertDoesNotExist()
        compose.onNodeWithText("Close").assertIsDisplayed()
    }

    /** The reader may have left it by then, and the list has no such channel. The closed one beside the list tells it itself. */
    @Test
    fun theListTellsItWithoutTheChannel() {
        var selected by mutableStateOf<String?>(null)
        var closed by mutableStateOf(setOf("$CHANNEL"))
        compose.setContent { AppTheme { ChannelListPane(ChatsUi(emptyList(), lost = listOf(lost("a")), closed = closed), selected, {}) } }
        compose.onNodeWithText("You have lost access to a channel. 1 message of yours was not sent.").assertIsDisplayed()
        selected = "$CHANNEL"
        compose.waitForIdle()
        compose.onNodeWithText("Copy my text").assertDoesNotExist()
        // Open again, and no list has it yet: its feed does not tell it.
        closed = emptySet()
        compose.waitForIdle()
        compose.onNodeWithText("Copy my text").assertIsDisplayed()
    }

    @Test
    fun aClosedThreadTellsItToo() {
        compose.setContent {
            AppTheme { ThreadPane(ThreadUi(closure = ChannelClosure.LOST, lost = listOf(lost("a"))), beside = false, onClose = {}) }
        }
        compose.onNodeWithText("Copy my text").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "ru")
    fun itIsSaidInRussian() {
        feed()
        ui = ui.copy(items = null, closure = ChannelClosure.REFUSED, keepsText = true)
        compose.onNodeWithText("Этот канал вам недоступен", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Повторить").assertIsDisplayed()
        ui = ui.copy(lost = listOf(lost("a"), lost("b")))
        compose.onNodeWithText("Не отправлены 2 ваших сообщения.").assertExists()
        compose.onNodeWithText("Скопировать мой текст").assertExists()
        ui = ui.copy(lost = listOf(lost("a", hasFiles = true, mayBeSent = true), lost("b", mayBeSent = true), lost("c", isEdit = true, mayBeSent = true)))
        compose.onNodeWithText("2 ваших сообщения, возможно, не отправлены. Прикреплённые файлы, возможно, не отправлены. Ваша правка, возможно, не сохранена.").assertExists()
    }
}
