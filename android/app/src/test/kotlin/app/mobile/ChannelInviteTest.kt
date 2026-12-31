package app.mobile

import android.app.Application
import android.content.Intent
import android.net.Uri
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.AcceptResult
import app.mobile.chats.ChannelInviteLink
import app.mobile.chats.ChannelInvites
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.push.PendingPushOpen
import app.mobile.push.PushTarget
import app.mobile.ui.chats.ChannelInviteViewModel
import app.mobile.ui.chats.WorkspaceSwitch
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** An opened invitation to a private channel, from the link to the open channel (UL-621). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ChannelInviteTest {
    private val ada: UUID = idOf("user:Ada")
    private val alan: UUID = idOf("user:Alan")
    private val tokens = MemoryTokenStore().apply { signIn(ada) }
    private var joined = listOf("team", "other")
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { joined.map { workspace(it) } }
        projects = { listOf(project("WEB")) }
    }
    private var listed = emptyList<String>()
    private val channelsApi = FakeChannelsApi().apply {
        channels = { listed.map { channel(it, type = "PRIVATE") } }
        accept = { listed = listOf("secret") }
        byId = { if ("secret" in listed) channelDetails("PRIVATE", id = it) else throw notFound("channel.not_found") }
    }
    private val current = MemoryCurrentWorkspaceStore()
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), current, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val conversations = ConversationRepository(
        FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns,
    )
    private val open = PendingPushOpen()
    private val pending = pendingChannelInvite(tokens.signIns)
    private val link = ChannelInviteLink("other", idOf("secret").toString(), idOf("invite").toString())
    private var isShellThere = true
    private var went: PushTarget? = null
    private val target = PushTarget(workspace("other").id.toString(), link.channelId)

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun MemoryTokenStore.signIn(who: UUID) = save(Tokens(token(who), "refresh"))

    private fun notFound(code: String) = httpError(404, """{"code":"$code"}""")

    private fun ChannelInviteViewModel.accept() = state.value?.let(::accept)

    private fun ChannelInviteViewModel.dismiss() = state.value?.let(::dismiss)

    /** Takes and opens what is to be opened, as the shell does. */
    private fun TestScope.shell() = backgroundScope.launch {
        open.opening.filterNotNull().collect {
            if (isShellThere) went = open.take()?.also { taken -> taken.isOpen.complete(true) }?.target
        }
    }

    private suspend fun TestScope.shown(link: ChannelInviteLink? = this@ChannelInviteTest.link): ChannelInviteViewModel {
        shell()
        workspaces.refresh()
        current.set("team")
        pending.open(link)
        return ChannelInviteViewModel(pending, ChannelInvites(SessionApi(channelsApi), conversations, workspaces, open, tokens.signIns), tokens.signIns, workspaces).also { advanceUntilIdle() }
    }

    private suspend fun TestScope.accepted(): ChannelInviteViewModel = shown().also {
        it.accept()
        advanceUntilIdle()
    }

    private val ChannelInviteViewModel.result get() = state.value?.result

    // The link.

    @Test
    fun aLinkIsReadAsTheWebWritesIt() {
        val host = "app.example.com"
        val url = link.url("https://$host")

        assertEquals("https://$host/channel-invite/other/${link.channelId}/${link.inviteId}", url)
        assertEquals(link, ChannelInviteLink.parse(url, host))
        assertEquals(link, ChannelInviteLink.parse(url.replace(link.inviteId, link.inviteId.uppercase()), host))
        for (bad in listOf("$url/more", url.replace(link.inviteId, "1"), url.replace("https", "http"), url.replace(host, "evil.example.com"), "https://$host/chat")) {
            assertNull(bad, ChannelInviteLink.parse(bad, host))
        }
        assertFalse(ChannelInviteLink.isOne("https://evil.example.com/channel-invite/a/b/c", host))
        assertTrue(ChannelInviteLink.isOne("https://$host/channel-invite/a", host))
    }

    @Test
    fun anIntentIsTakenUnlessItComesFromRecents() {
        fun intent(url: String) = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        val recents = intent(link.url("https://app.example.com")).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        pending.takeFrom(recents)
        val foreign = intent("https://app.example.com/reset-password#x")
        pending.takeFrom(foreign)
        assertNull(pending.opened.value)
        assertTrue(foreign.data != null)

        val fresh = intent(link.url("https://app.example.com"))
        pending.takeFrom(fresh)
        assertEquals(link, pending.opened.value?.link)
        assertNull(fresh.data)
    }

    /** T4 */
    @Test
    fun aDamagedLinkSaysSoWithoutARequest() = runTest {
        pending.takeFrom(Intent(Intent.ACTION_VIEW, Uri.parse("https://app.example.com/channel-invite/other/1/2")))
        val opened = pending.opened.value
        assertTrue(opened != null && opened.link == null)

        val viewModel = shown(null)
        assertEquals(AcceptResult.UNAVAILABLE, viewModel.result)
        viewModel.accept()
        advanceUntilIdle()
        assertTrue(channelsApi.accepted.isEmpty())
        viewModel.dismiss()
        assertNull(viewModel.state.value)
    }

    /** T4: neither is a valid URI. */
    @Test
    fun aLinkThatIsNoUriSaysSoToo() {
        val start = "https://app.example.com/channel-invite"
        for (damaged in listOf("$start/%zz/x/y", "$start/other/a b/c", "https://APP.example.com:443/channel-invite/%zz")) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(damaged))
            pending.takeFrom(intent)
            val opened = pending.opened.value
            assertTrue(damaged, opened != null && opened.link == null)
            assertNull(intent.data)
            pending.close(null)
        }
        for (foreign in listOf("https://app.example.com.evil.com/channel-invite/%zz", "https://app.example.com@evil.com/channel-invite/%zz", "$start-more/%zz")) {
            pending.takeFrom(Intent(Intent.ACTION_VIEW, Uri.parse(foreign)))
            assertNull(foreign, pending.opened.value)
        }
    }

    // Whose it is.

    /** T1 */
    @Test
    fun oneOpenedWhileSignedOutWaitsForWhoSignsIn() = runTest {
        tokens.save(null)
        pending.open(link)
        assertNull(pending.claim())

        tokens.signIn(alan)

        assertEquals(link, pending.claim()?.link)
        // From here it is Alan's.
        tokens.save(null)
        tokens.signIn(ada)
        assertNull(pending.claim())
        assertNull(pending.opened.value)
    }

    /** T6: until the profile says who it is, the new sign-in may be anybody's. */
    @Test
    fun aSignInOfNobodyKnownIsNotGivenTheLastPersonsInvitation() = runTest {
        val viewModel = shown()
        tokens.save(null)
        tokens.save(Tokens("names nobody", "refresh"))
        advanceUntilIdle()
        assertNull(pending.claim())
        assertNull(viewModel.state.value)

        tokens.noteUser("$ada")
        advanceUntilIdle()
        assertEquals("it was the same person", link, viewModel.state.value?.link)
    }

    /** T5 */
    @Test
    fun itWaitsForTheSamePersonThroughAnEndedSession() = runTest {
        val viewModel = shown()
        tokens.save(null)
        advanceUntilIdle()
        assertNull(viewModel.state.value)

        tokens.signIn(ada)
        advanceUntilIdle()

        assertEquals(link, viewModel.state.value?.link)
    }

    /** T6 */
    @Test
    fun itIsNeverShownToAnotherPerson() = runTest {
        val viewModel = shown()
        tokens.save(null)
        tokens.signIn(alan)
        advanceUntilIdle()

        assertNull(viewModel.state.value)
        assertNull(pending.opened.value)
    }

    /** T7 */
    @Test
    fun anAnswerAfterAnAccountChangeOpensNothing() = runTest {
        val answer = CompletableDeferred<Unit>()
        channelsApi.accept = { answer.await() }
        val viewModel = shown()
        viewModel.accept()
        runCurrent()
        tokens.save(null)
        tokens.signIn(alan)

        answer.complete(Unit)
        advanceUntilIdle()

        assertNull(went)
        assertNull(viewModel.state.value)
        assertEquals("team", current.slug.value)
    }

    /** T2 */
    @Test
    fun theSameLinkAgainKeepsWhatIsShownAndANewerOneReplacesIt() = runTest {
        channelsApi.accept = { throw httpError(410) }
        val viewModel = accepted()
        pending.open(link)
        advanceUntilIdle()
        assertEquals(AcceptResult.EXPIRED, viewModel.result)

        val newer = link.copy(inviteId = idOf("newer").toString())
        pending.open(newer)
        advanceUntilIdle()

        assertEquals(newer, viewModel.state.value?.link)
        assertNull(viewModel.result)
    }

    /** The token names nobody, so the device learns whose the sign-in is with the profile, maybe after the answer. */
    @Test
    fun learningWhoTheUserIsKeepsWhatIsShown() = runTest {
        tokens.save(null)
        tokens.save(Tokens("names nobody", "refresh"))
        channelsApi.accept = { throw httpError(410) }
        val viewModel = accepted()
        assertNull(pending.opened.value?.user)

        tokens.noteUser("$ada")
        advanceUntilIdle()

        assertEquals("$ada", pending.opened.value?.user)
        assertEquals(AcceptResult.EXPIRED, viewModel.result)
    }

    /** T19 */
    @Test
    fun theSwitchIsNamedBeforeThePressAndOnlyWhenThereIsOne() = runTest {
        val viewModel = shown()
        assertEquals(WorkspaceSwitch("Other"), viewModel.switchesTo.value)
        current.set("other")
        advanceUntilIdle()
        assertNull(viewModel.switchesTo.value)

        current.set("team")
        pending.open(link.copy(slug = "newer"))
        advanceUntilIdle()
        assertEquals("not stored: the link's own text is not shown", WorkspaceSwitch(null), viewModel.switchesTo.value)
    }

    /** T3 */
    @Test
    fun aNewerLinkEndsTheWorkOfTheOlder() = runTest {
        val answer = CompletableDeferred<Unit>()
        channelsApi.accept = {
            answer.await()
            listed = listOf("secret")
        }
        val viewModel = shown()
        viewModel.accept()
        runCurrent()
        val newer = link.copy(inviteId = idOf("newer").toString())

        pending.open(newer)
        runCurrent()
        answer.complete(Unit)
        advanceUntilIdle()

        assertEquals(newer, viewModel.state.value?.link)
        assertTrue(viewModel.state.value?.canAccept == true)
        assertNull(went)
    }

    @Test
    fun itCannotBeClosedOrPressedTwiceWhileTheAnswerIsOut() = runTest {
        channelsApi.accept = { awaitCancellation() }
        val viewModel = shown()
        viewModel.accept()
        runCurrent()

        viewModel.accept()
        viewModel.dismiss()
        runCurrent()

        assertEquals(1, channelsApi.accepted.size)
        assertTrue(viewModel.state.value?.busy == true)
    }

    // Accepting.

    /** T8 */
    @Test
    fun anAcceptedInvitationOpensItsChannelInItsWorkspace() = runTest {
        val viewModel = accepted()

        assertEquals(listOf(Triple("other", idOf("secret"), idOf("invite"))), channelsApi.accepted)
        assertEquals(target, went)
        assertNull(viewModel.state.value)
        assertNull(pending.opened.value)
    }

    /** T9: used on another device, or before an answer that was lost. */
    @Test
    fun anInvitationUsedBeforeOpensTheChannel() = runTest {
        listed = listOf("secret")
        channelsApi.accept = { throw notFound("invite.not_found") }

        accepted()

        assertEquals(target, went)
    }

    /** T50: anybody in the workspace may read a public channel, and an invitation leads to a private one only. */
    @Test
    fun onlyAPrivateChannelMeansThatTheUserIsIn() = runTest {
        for (type in listOf("PUBLIC", "DIRECT", "GROUP")) {
            for (failure in listOf(notFound("invite.not_found"), IOException("lost"))) {
                listed = listOf("secret")
                channelsApi.byId = { channelDetails(type, id = it) }
                channelsApi.accept = { throw failure }

                assertEquals("$type, $failure", AcceptResult.UNAVAILABLE, accepted().result)
                assertNull(went)
                assertEquals("team", current.slug.value)
            }
        }
    }

    /** T10 */
    @Test
    fun aRevokedOneLeavesTheUserWhereTheyAre() = runTest {
        channelsApi.accept = { throw notFound("invite.not_found") }

        val viewModel = accepted()

        assertEquals(AcceptResult.UNAVAILABLE, viewModel.result)
        assertFalse(viewModel.state.value!!.canAccept)
        assertNull(went)
        assertEquals("team", current.slug.value)
    }

    /** UL-1077: the user was in it, and the channel itself says that it is over; one that is not on the device is no news. */
    @Test
    fun aRefusalOfTheChannelItselfIsTold() = runTest {
        val closed = ClosedChannels()
        val told = mutableListOf<Pair<String, Boolean>>()
        closed.onRefused = { id, _, _, onlyIfHere -> told += id to onlyIfHere }
        channelsApi.accept = { throw notFound("invite.not_found") }
        shown()
        val invites = ChannelInvites(SessionApi(channelsApi), conversations, workspaces, open, tokens.signIns, closed = closed)
        assertEquals(AcceptResult.UNAVAILABLE, invites.accept(link, tokens.signIns.current))
        assertEquals(listOf(link.channelId to true), told)
    }

    /** T11, T13, T14 */
    @Test
    fun aLostAnswerIsSettledByTheChannel() = runTest {
        channelsApi.accept = { throw IOException("lost") }
        val viewModel = accepted()
        assertEquals(AcceptResult.FAILED, viewModel.result)

        channelsApi.byId = { throw IOException("offline") }
        for (failure in listOf(IOException("lost"), httpError(502), httpError(408), httpError(404), bareError(403), bareError(404), notFound("invite.not_found"))) {
            channelsApi.accept = { throw failure }
            viewModel.accept()
            advanceUntilIdle()
            assertEquals("$failure", AcceptResult.UNCLEAR, viewModel.result)
        }

        channelsApi.byId = { channelDetails("PRIVATE", id = it) }
        channelsApi.accept = {
            listed = listOf("secret")
            throw IOException("lost")
        }
        viewModel.accept()
        advanceUntilIdle()
        assertEquals(target, went)
    }

    @Test
    fun anAnswerThatNeverComesIsALostOne() = runTest {
        channelsApi.accept = { awaitCancellation() }

        assertEquals(AcceptResult.FAILED, accepted().result)
    }

    /** T12 */
    @Test
    fun anExpiredOneCannotBePressedAgain() = runTest {
        channelsApi.accept = { throw httpError(410, """{"code":"invite.expired"}""") }

        val viewModel = accepted()
        viewModel.accept()
        advanceUntilIdle()

        assertEquals(AcceptResult.EXPIRED, viewModel.result)
        assertEquals(1, channelsApi.accepted.size)
        assertTrue(channelsApi.read.isEmpty())
    }

    @Test
    fun aRefusalForAnotherReasonAsksNothingMore() = runTest {
        channelsApi.accept = { throw httpError(429) }

        assertEquals(AcceptResult.FAILED, accepted().result)
        assertTrue(channelsApi.read.isEmpty())
    }

    /** T15 */
    @Test
    fun aWorkspaceJoinedSinceIsReadFirst() = runTest {
        joined = listOf("team")
        val viewModel = shown()
        joined = listOf("team", "other")

        viewModel.accept()
        advanceUntilIdle()

        assertEquals(target, went)
    }

    /** T51: only a used invitation leads to another workspace, also when the open one is in the list no more. */
    @Test
    fun aListWithoutTheOpenWorkspaceSwitchesNothing() = runTest {
        joined = listOf("team")
        val viewModel = shown()
        joined = listOf("fresh", "other")
        val answer = CompletableDeferred<Unit>()
        channelsApi.accept = {
            answer.await()
            throw notFound("invite.not_found")
        }

        viewModel.accept()
        runCurrent()
        assertEquals("team", workspaces.current.first()?.slug)
        answer.complete(Unit)
        advanceUntilIdle()

        assertEquals(AcceptResult.UNAVAILABLE, viewModel.result)
        assertEquals("team", workspaces.current.first()?.slug)
        assertEquals("team", current.slug.value)
        assertNull(went)
    }

    /** T51: the switch opens the workspace by the stored list. */
    @Test
    fun aWorkspaceFoundForAnInvitationIsStoredBesideTheOthers() = runTest {
        joined = listOf("team")
        val viewModel = shown()
        joined = listOf("team", "other")

        viewModel.accept()
        advanceUntilIdle()

        assertEquals("other", workspaces.slugOf(checkNotNull(went).workspaceId))
        assertEquals(listOf("team", "other"), workspaces.workspaces.first().map { it.slug })
    }

    /** T54: the first list had failed. No workspace is open, and nothing else would read the others. */
    @Test
    fun withoutAStoredListTheWholeListIsRead() = runTest {
        val answers = listOf<Pair<() -> Unit, AcceptResult?>>(
            { throw notFound("invite.not_found") } to AcceptResult.UNAVAILABLE,
            { throw IOException("lost") } to AcceptResult.FAILED,
            { listed = listOf("secret") } to null,
        )
        shell()
        for ((answer, result) in answers) {
            workspaces.onSignOut()
            listed = emptyList()
            channelsApi.accept = { answer() }
            pending.open(link)
            val viewModel = ChannelInviteViewModel(pending, ChannelInvites(SessionApi(channelsApi), conversations, workspaces, open, tokens.signIns), tokens.signIns, workspaces)
            advanceUntilIdle()

            viewModel.accept()
            advanceUntilIdle()

            assertEquals(result, viewModel.result)
            assertEquals("$result", listOf("team", "other"), workspaces.workspaces.first().map { it.slug })
            // As after a plain first load; only the opened channel switches.
            assertEquals("$result", "team", current.slug.value)
            assertEquals(if (result == null) target else null, went)
        }
    }

    /** T16 */
    @Test
    fun aWorkspaceTheUserIsNotInAsksForNothing() = runTest {
        joined = listOf("team")

        val viewModel = accepted()

        assertEquals(AcceptResult.UNAVAILABLE, viewModel.result)
        assertTrue(channelsApi.accepted.isEmpty())
        assertEquals("team", current.slug.value)
    }

    @Test
    fun aWorkspaceListThatFailsCanBeTriedAgain() = runTest {
        joined = listOf("team")
        val viewModel = shown()
        workspaceApi.list = { throw IOException("offline") }

        viewModel.accept()
        advanceUntilIdle()

        assertEquals(AcceptResult.FAILED, viewModel.result)
        assertTrue(channelsApi.accepted.isEmpty())
    }

    /** T17 */
    @Test
    fun aListThatFailsAfterTheJoinIsReadAgainWithoutASecondAccept() = runTest {
        val viewModel = shown()
        workspaceApi.projects = { throw IOException("offline") }
        viewModel.accept()
        advanceUntilIdle()
        assertEquals(AcceptResult.JOINED, viewModel.result)
        assertNull(went)

        workspaceApi.projects = { listOf(project("WEB")) }
        viewModel.accept()
        advanceUntilIdle()

        assertEquals(1, channelsApi.accepted.size)
        assertEquals(target, went)
    }

    /** T57: the dialog that was pressed showed [link]; another one is there by now. */
    @Test
    fun aPressIsForTheInvitationAndTheSignInThatWereShown() = runTest {
        val viewModel = shown()
        val seen = checkNotNull(viewModel.state.value)
        pending.open(link.copy(inviteId = idOf("newer").toString()))
        viewModel.accept(seen)
        viewModel.dismiss(seen)
        advanceUntilIdle()
        assertTrue(channelsApi.accepted.isEmpty())
        assertEquals(idOf("newer").toString(), viewModel.state.value?.link?.inviteId)

        // The same link of the same person, after another sign-in.
        pending.open(link)
        val before = checkNotNull(viewModel.state.value)
        tokens.save(null)
        tokens.signIn(ada)
        advanceUntilIdle()
        assertEquals(link, viewModel.state.value?.link)
        viewModel.accept(before)
        advanceUntilIdle()
        assertTrue(channelsApi.accepted.isEmpty())
    }

    /** T57 */
    @Test
    fun anInvitationIsAcceptedInItsOwnSignInOnly() = runTest {
        shown()
        val invites = ChannelInvites(SessionApi(channelsApi), conversations, workspaces, open, tokens.signIns)
        val before = tokens.signIns.current
        tokens.save(null)
        tokens.signIn(alan)

        assertEquals(AcceptResult.SIGN_IN_ENDED, invites.accept(link, before))
        assertEquals(AcceptResult.SIGN_IN_ENDED, invites.enter(link, before))
        assertTrue(channelsApi.accepted.isEmpty())
    }

    /** T56: the shell is covered by another invitation, or could not switch. */
    @Test
    fun aChannelTheChatsDidNotOpenIsOfferedAgain() = runTest {
        val viewModel = shown()
        isShellThere = false
        viewModel.accept()
        advanceUntilIdle()
        assertEquals(AcceptResult.JOINED, viewModel.result)
        assertNull("not later, out of nowhere", open.opening.value)

        isShellThere = true
        viewModel.accept()
        advanceUntilIdle()

        assertEquals(1, channelsApi.accepted.size)
        assertEquals(target, went)
        assertNull(viewModel.state.value)
    }

    /** T18 */
    @Test
    fun aChannelInNoListIsNotOpened() = runTest {
        channelsApi.accept = {}

        assertEquals(AcceptResult.UNAVAILABLE, accepted().result)
        assertNull(went)
    }
}
