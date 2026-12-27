package app.mobile

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import app.mobile.api.models.WorkspaceGetPresence200Response
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelPerson
import app.mobile.chats.ConversationRepository
import app.mobile.chats.Participant
import app.mobile.chats.PresenceRepository
import app.mobile.chats.Roster
import app.mobile.data.local.ConversationKind
import app.mobile.ui.chats.ChannelInfoScreen
import app.mobile.ui.chats.ChannelInfoState
import app.mobile.ui.chats.ChannelMembersState
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.LocalOnlinePeople
import app.mobile.ui.chats.OnlinePeople
import app.mobile.ui.chats.PresenceViewModel
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.chats.rememberOnlinePeople
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.theme.AppTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Where somebody online is marked, and what TalkBack hears of it (UL-598). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
class PresenceUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val online = mutableStateOf<Set<String>?>(null)
    private val people = OnlinePeople(online, mutableStateOf(mapOf("d-ada" to "ada", "d-alan" to "alan")))
    private val rows = listOf(
        ChannelRow("d-ada", "Ada", kind = ConversationKind.DIRECT, unread = 2),
        ChannelRow("d-alan", "Alan", kind = ConversationKind.DIRECT),
        ChannelRow("g", "Ada, Alan", kind = ConversationKind.GROUP),
    )
    private val chats = ChatsUi(listOf(ChannelSection("direct", SectionTitle.Direct, rows)))
    private var feeds = 0
    private var switchers = 0

    private fun show(dark: Boolean = false, fontScale: Float = 1f, content: @Composable () -> Unit) = compose.setContent {
        AppTheme(darkTheme = dark) {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale), LocalOnlinePeople provides people, content = content)
        }
    }

    private fun shell(dark: Boolean = false, fontScale: Float = 1f) = show(dark, fontScale) {
        MainScaffold(
            chats = chats,
            profile = {},
            adaptiveInfo = currentWindowAdaptiveInfo(),
            workspaceSwitcher = {
                SideEffect { switchers++ }
                Text("Team")
            },
            online = people,
            conversation = { id, _ ->
                SideEffect { feeds++ }
                Text("feed of $id")
            },
        )
    }

    private fun come(vararg ids: String) = compose.runOnIdle { online.value = ids.toSet() }

    private fun forget() = compose.runOnIdle { online.value = null }

    /** What is spoken with each node whose text is [name]. */
    private fun spokenWith(name: String): List<List<String>> = compose.onAllNodes(hasText(name)).fetchSemanticsNodes()
        .map { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }

    private fun assertDots(count: Int) =
        assertEquals(count, compose.onAllNodesWithContentDescription("Online", useUnmergedTree = true).fetchSemanticsNodes().size)

    @Test
    fun theRowOfADirectMessageSaysWhoIsOnlineAndAGroupsDoesNot() {
        shell()
        assertDots(0)
        come("ada")
        assertDots(1)
        assertEquals(listOf(listOf("Online", "2 unread messages")), spokenWith("Ada"))
        assertEquals(listOf(emptyList<String>()), spokenWith("Alan"))
        assertEquals(listOf(emptyList<String>()), spokenWith("Ada, Alan"))
        come("alan")
        assertEquals(listOf(listOf("2 unread messages")), spokenWith("Ada"))
        assertEquals(listOf(listOf("Online")), spokenWith("Alan"))
        forget()
        assertDots(0)
        for (word in listOf("Offline", "offline")) compose.onNodeWithText(word, substring = true).assertDoesNotExist()
    }

    @Test
    fun theTitleOfADirectMessageSaysItOnAPhone() {
        shell()
        compose.onNodeWithText("Ada").performClick()
        assertDots(0)
        val before = title()
        come("ada")
        assertDots(1)
        assertEquals(listOf(listOf("Online")), spokenWith("Ada"))
        assertEquals("The name moved", before, title())
        forget()
        assertDots(0)
    }

    private fun title(): DpRect = compose.onNodeWithText("Ada", useUnmergedTree = true).getUnclippedBoundsInRoot()

    @Test
    @Config(qualifiers = TABLET)
    fun theRowAndTheTitleSayItOnATablet() {
        shell()
        compose.onNodeWithText("Ada").performClick()
        come("ada")
        assertDots(2)
        assertEquals(2, spokenWith("Ada").count { "Online" in it })
        // An open group has no mark of its own.
        compose.onNodeWithText("Ada, Alan").performClick()
        assertDots(1)
    }

    @Test
    @Config(qualifiers = TABLET)
    fun somebodyWhoComesOrGoesRecomposesNoFeed() {
        shell()
        compose.onNodeWithText("Ada").performClick()
        compose.waitForIdle()
        val before = feeds to switchers
        come("ada")
        assertDots(2)
        come("ada", "alan")
        come("linus")
        forget()
        compose.waitForIdle()
        assertEquals(before, feeds to switchers)
    }

    /** Only the dots read who is online: with nobody of them on screen there is nothing to compose. */
    @Test
    @Config(qualifiers = TABLET)
    fun somebodyWhoIsNotOnScreenRecomposesNothing() {
        shell()
        compose.onNodeWithText("Ada").performClick()
        come("ada")
        compose.waitForIdle()
        fun changes() = Recomposer.runningRecomposers.value.sumOf { it.changeCount }
        val before = changes()
        come("ada", "linus")
        compose.waitForIdle()
        assertEquals(before, changes())
        come("linus")
        compose.waitForIdle()
        assertTrue(changes() > before)
    }

    /** From the answers of the server to the row. */
    @Test
    fun theRowFollowsTheRepositories() {
        val tokens = signedInStore()
        val workspaceApi = FakeWorkspaceApi().apply { presence = { WorkspaceGetPresence200Response(listOf(idOf("user:Ada"))) } }
        val channelsApi = FakeChannelsApi().apply { directMessages = { listOf(directMessage("Ada"), directMessage("Alan")) } }
        val presence = PresenceRepository(SessionApi(workspaceApi), tokens.signIns, CoroutineScope(Dispatchers.Unconfined))
        val conversations = ConversationRepository(
            FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns, presence = presence,
        )
        val listed = ChatsUi(listOf(ChannelSection("direct", SectionTitle.Direct, listOf("Ada", "Alan").map { ChannelRow(idOf("dm:$it").toString(), it, kind = ConversationKind.DIRECT) })))
        val viewModel = PresenceViewModel(presence, conversations)
        compose.setContent { AppTheme { MainScaffold(chats = listed, profile = {}, online = rememberOnlinePeople(viewModel)) } }
        presence.open("team")
        presence.connected()
        compose.waitForIdle()
        assertDots(0)

        runBlocking { conversations.refresh("team") }
        compose.waitForIdle()
        assertEquals(listOf(listOf("Online")), spokenWith("Ada"))
        assertDots(1)

        presence.disconnected()
        compose.waitForIdle()
        assertDots(0)
    }

    private val group = ChannelInfoState(
        "g", kind = ConversationKind.GROUP, slug = "team",
        participants = listOf(Participant("ADA", "Ada", active = true), Participant("alan", "Alan", active = true), Participant("old", "Olga", active = false)),
    )

    private fun aGroupsPeopleAreMarked() {
        show { ChannelInfoScreen(group, onBack = {}, onRetry = {}, onLeave = {}) }
        come("ada", "old")
        assertDots(1)
        assertEquals(listOf(listOf("Online")), spokenWith("Ada"))
        // Said to be out of the workspace: nothing tells of them any more.
        assertEquals(listOf(emptyList<String>()), spokenWith("Olga"))
        forget()
        assertDots(0)
    }

    @Test
    fun aGroupsPeopleAreMarkedOnAPhone() = aGroupsPeopleAreMarked()

    @Test
    @Config(qualifiers = TABLET)
    fun aGroupsPeopleAreMarkedOnATablet() = aGroupsPeopleAreMarked()

    @Test
    fun aChannelsMembersAreMarked() {
        val roster = Roster(canInvite = false, emptyList(), listOf(ChannelPerson("ada", "Ada", isAdmin = true, canRemove = false), ChannelPerson("alan", "Alan", isAdmin = false, canRemove = false)))
        show {
            ChannelInfoScreen(
                ChannelInfoState("c", kind = ConversationKind.CHANNEL, slug = "team"), onBack = {}, onRetry = {}, onLeave = {},
                members = ChannelMembersState(roster = roster, invitations = emptyList()),
            )
        }
        assertDots(0)
        come("alan")
        assertEquals(listOf(emptyList<String>()), spokenWith("Ada"))
        assertEquals(listOf(listOf("Online")), spokenWith("Alan"))
    }

    private fun dot() = compose.onNodeWithContentDescription("Online", useUnmergedTree = true)

    /** The color in the middle of the dot. */
    private fun dotColor(): Color = dot().captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }

    @Test
    fun theDotIsTheWebsGreenInTheLightTheme() {
        shell(dark = false)
        come("ada")
        assertEquals(Color(0xFF1E7048), dotColor())
    }

    @Test
    fun theDotIsTheWebsGreenInTheDarkTheme() {
        shell(dark = true)
        come("ada")
        assertEquals(Color(0xFF35B578), dotColor())
    }

    private fun size(): Float = dot().getUnclippedBoundsInRoot().also { assertEquals(it.width.value, it.height.value, 0.5f) }.width.value

    @Test
    fun theDotHasItsSizeAtTheUsualFontScale() {
        shell()
        come("ada")
        assertEquals(10f, size(), 0.5f)
    }

    @Test
    fun theDotGrowsWithTheTextAndLeavesRoomForTheName() {
        shell(fontScale = 2f)
        come("ada")
        assertEquals(14f, size(), 0.5f)
        compose.onNodeWithText("Ada").performClick()
        dot().assertIsDisplayed()
        val name = title()
        assertTrue("The dot is over the name", dot().getUnclippedBoundsInRoot().left >= name.right)
        compose.onNodeWithText("Ada", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun aLongNameLeavesRoomForTheDot() {
        val name = "Konstantin Konstantinopolsky the Third of Constantinople"
        show(fontScale = 2f) {
            app.mobile.ui.chats.ChannelPane(ChannelRow("d-ada", name, kind = ConversationKind.DIRECT), showBack = true, onBack = {})
        }
        val before = compose.onNodeWithText(name, useUnmergedTree = true).getUnclippedBoundsInRoot()
        come("ada")
        assertEquals("The name changed", before, compose.onNodeWithText(name, useUnmergedTree = true).getUnclippedBoundsInRoot())
        dot().assertIsDisplayed()
        assertEquals(14f, size(), 0.5f)
        assertTrue(dot().getUnclippedBoundsInRoot().right <= 320.dp)
    }

    @Test
    @Config(qualifiers = "ru-$PHONE")
    fun itIsSaidInRussian() {
        shell()
        come("alan")
        assertEquals(listOf(listOf("В сети")), spokenWith("Alan"))
    }

    private companion object {
        const val PHONE = "w411dp-h891dp"
        const val TABLET = "w1280dp-h800dp"
    }
}
