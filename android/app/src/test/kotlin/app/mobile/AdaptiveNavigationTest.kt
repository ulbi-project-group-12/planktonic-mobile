package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import app.mobile.chats.ChannelOpening
import app.mobile.data.local.ConversationKind
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.theme.AppTheme
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The signed-in shell at the three window size classes (UL-536), with screenshots. Compact: bottom
 * bar, one pane, a back arrow in the conversation. Medium: rail, still one pane. Expanded: rail, the
 * list and the conversation side by side, no back arrow.
 *
 * The layout assertions run in every `make test`. The screenshots go to app/screenshots:
 * `make screenshots` records them (Roborazzi), `./gradlew :app:verifyRoborazziDebug` compares a
 * change against the committed ones.
 *
 * The screens are plain composables, so the test runs on a bare [Application]: the real Hilt
 * application would start realtime and push, which need the Android keystore Robolectric lacks.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class AdaptiveNavigationTest {
    @get:Rule
    val compose = createComposeRule()

    private val chats = ChatsUi(
        listOf(
            ChannelSection(
                "project:CORE",
                SectionTitle.Project("Core"),
                listOf(
                    ChannelRow("c1", "general", "Ada: the release is green"),
                    ChannelRow("c2", "mobile", "Grace: push works on Android", isPrivate = true),
                ),
            ),
            ChannelSection("direct", SectionTitle.Direct, listOf(ChannelRow("c3", "Alan Turing", kind = ConversationKind.DIRECT))),
        ),
    )

    private fun shell() = compose.setContent { AppTheme { MainScaffold(chats = chats, profile = {}) } }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun compactShowsOnePaneWithABackArrow() {
        shell()
        compose.onRoot().captureRoboImage("screenshots/compact-list.png")

        compose.onNodeWithText("New message", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("mobile").performClick()
        // It would cover the Send button (UL-989).
        compose.onNodeWithText("New message", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Tasks").performClick()
        compose.onNodeWithText("New message", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Chats").performClick()
        compose.onNodeWithText("Messages arrive with the next version.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithText("general").assertDoesNotExist()
        compose.onRoot().captureRoboImage("screenshots/compact-conversation.png")

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("general").assertIsDisplayed()
    }

    /**
     * Where the shell goes by itself is no wish of the user; that they come back to the same place later is one. And each time
     * it is said which conversation is there.
     */
    @Test
    fun onlyTheUsersOwnChangesAreWishes() {
        var opened by mutableStateOf<ChannelOpening?>(null)
        var departed by mutableStateOf(emptySet<String>())
        var left = 0
        val places = mutableListOf<Pair<String?, Boolean>>()
        var isThere by mutableStateOf(true)
        compose.setContent {
            AppTheme {
                if (isThere) MainScaffold(
                    chats = chats, profile = { Text("me") }, openedChannel = opened, onLeave = { left += 1 }, onPlace = { id, isWish -> places += id to isWish },
                    departed = departed, conversation = { id, _ -> Text("feed of $id") },
                )
            }
        }
        compose.waitForIdle()
        assertEquals(listOf<Any?>(null to false), places.toList())
        fun after(what: String, shown: String?, isWish: Boolean, leaves: Int = 1, act: () -> Unit) {
            left = 0
            places.clear()
            act()
            compose.waitForIdle()
            assertEquals(what, leaves to listOf(shown to isWish), left to places.toList())
        }
        after("an opening", "a", false) { opened = openingOf("a") }
        after("another tab", null, true) { compose.onNodeWithText("Profile").performClick() }
        after("back to the same place", "a", true) { compose.onNodeWithText("Chats").performClick() }
        after("a leave", null, false) { departed = setOf("a") }
        after("another opening", "b", false) { opened = openingOf("b") }
        after("no shell", null, false, leaves = 0) { isThere = false }
    }

    /** Each way out of a conversation is told of, once, and nothing else: not the first screen, and not the same one after a rotation. */
    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun leavingAScreenIsToldOf() {
        var left = 0
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            AppTheme {
                MainScaffold(
                    chats = chats,
                    profile = { Text("me") },
                    onLeave = { left += 1 },
                    conversation = { _, onOpenThread -> TextButton(onClick = { onOpenThread("m1") }) { Text("open") } },
                    thread = { _, _, _, onClose -> TextButton(onClick = onClose) { Text("close") } },
                )
            }
        }
        fun after(what: String, times: Int, act: () -> Unit) {
            left = 0
            act()
            compose.waitForIdle()
            assertEquals(what, times, left)
        }
        after("nothing", 0) {}
        after("a conversation", 1) { compose.onNodeWithText("mobile").performClick() }
        after("rotation", 0) { restoration.emulateSavedInstanceStateRestore() }
        after("a thread", 1) { compose.onNodeWithText("open").performClick() }
        after("back from it", 1) { compose.onNodeWithText("close").performClick() }
        after("another tab", 1) { compose.onNodeWithText("Profile").performClick() }
        after("the same tab", 0) { compose.onNodeWithText("Profile").performClick() }
        after("the first tab", 1) { compose.onNodeWithText("Chats").performClick() }
        after("back", 1) { compose.onNodeWithContentDescription("Back").performClick() }
    }

    /** A phone on its side: a bottom bar, and the chat beside the list. The button stays, over the list. */
    @Test
    @Config(qualifiers = "w891dp-h411dp")
    fun withTwoPanesTheButtonLeavesTheChatFree() {
        shell()
        compose.onNodeWithText("mobile").performClick()
        compose.onNodeWithText("Messages arrive with the next version.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        val button = compose.onNodeWithText("New message", useUnmergedTree = true).assertIsDisplayed()
        // The title of the chat stands where its pane begins.
        val pane = compose.onAllNodesWithText("mobile").fetchSemanticsNodes().maxOf { it.boundsInRoot.left }
        assertTrue(with(compose.density) { button.getBoundsInRoot().right.toPx() } < pane)
    }

    /** The thread takes the place of the list, so the button would stand over the composer of the chat. "About channel" does not. */
    @Test
    @Config(qualifiers = "w891dp-h411dp")
    fun besideAThreadTheButtonIsGone() {
        var attached = 0
        var asked = 0
        compose.setContent {
            AppTheme {
                MainScaffold(
                    chats = chats,
                    profile = {},
                    onNewMessage = { asked += 1 },
                    conversation = { _, onOpenThread ->
                        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { onOpenThread("m1") }) { Text("open") }
                            TextButton(onClick = { attached += 1 }) { Text("Attach") }
                        }
                    },
                    thread = { _, _, _, onClose -> TextButton(onClick = onClose) { Text("close") } },
                    channelInfo = { _, _, _ -> Text("about") },
                )
            }
        }
        compose.onNodeWithText("mobile").performClick()
        compose.onNodeWithText("open").performClick()
        compose.onNodeWithText("general").assertDoesNotExist()
        compose.onNodeWithText("Attach").performClick()
        assertEquals("the tap reaches the composer", 1 to 0, attached to asked)
        compose.onNodeWithText("New message", useUnmergedTree = true).assertDoesNotExist()

        compose.onNodeWithText("close").performClick()
        compose.onNodeWithText("New message", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("About channel").performClick()
        compose.onNodeWithText("about").assertIsDisplayed()
        compose.onNodeWithText("general").assertIsDisplayed()
        compose.onNodeWithText("New message", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w700dp-h1000dp")
    fun mediumUsesTheRail() {
        shell()
        // The rail is narrower than the label: the button shows its icon, named for screen readers.
        // (The scaffold also composes a hidden copy of the button outside the rail.)
        val inTheRail = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))
        compose.onNode(hasContentDescription("New message") and inTheRail).assertIsDisplayed()
        compose.onNodeWithText("New message").assertDoesNotExist()
        compose.onRoot().captureRoboImage("screenshots/medium-list.png")

        // There it covers nothing, also with one pane.
        compose.onNodeWithText("mobile").performClick()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNode(hasContentDescription("New message") and inTheRail).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun expandedShowsListAndConversationSideBySideWithoutBack() {
        shell()
        compose.onNodeWithText("Select a conversation").assertIsDisplayed()

        compose.onNodeWithText("mobile").performClick()
        compose.onNode(hasContentDescription("New message") and hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))).assertIsDisplayed()
        compose.onNodeWithText("general").assertIsDisplayed()
        compose.onNodeWithText("Messages arrive with the next version.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        compose.onRoot().captureRoboImage("screenshots/expanded-list-detail.png")
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun theOpenConversationSurvivesRecreation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { AppTheme { MainScaffold(chats = chats, profile = {}) } }
        compose.onNodeWithText("Alan Turing").performClick()

        // What a rotation, a fold or a resize does to the activity: save, recreate, restore.
        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithText("Alan Turing").assertIsDisplayed()
    }
}
