package app.mobile

import app.mobile.api.models.ChannelCreateInvite201Response
import app.mobile.api.models.ChannelListInvites200ResponseInner
import app.mobile.api.models.ChannelListMembers200Response
import app.mobile.api.models.ChannelListMembers200ResponseInviteCandidatesInner
import app.mobile.api.models.ChannelListMembers200ResponseMembersInner
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelMembers
import app.mobile.chats.ConversationRepository
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.ui.chats.ChannelMembersState
import app.mobile.ui.chats.ChannelMembersViewModel
import app.mobile.ui.chats.MembersNotice
import java.io.IOException
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The people of a project channel and their invitations, against a server that keeps both (UL-621). */
@OptIn(ExperimentalCoroutinesApi::class)
class ChannelMembersTest {
    private val tokens = signedInStore()
    private val channelId = idOf("secret")
    private val people = mutableListOf("Ada", "Alan")
    private val pending = mutableListOf("Grace")
    private var isAdmin = true
    private var isListed = true

    private val workspaceApi = FakeWorkspaceApi().apply { projects = { listOf(project("WEB")) } }
    private var listReads = 0
    private val api = FakeChannelsApi().apply {
        channels = {
            listReads++
            if (isListed) listOf(channel("secret", type = "PRIVATE")) else emptyList()
        }
        roster = { answer() }
        invites = { pending.map { invitation(it) } }
        invite = { who ->
            val name = listOf("Grace", "Linus").first { user(it) == who }
            if (name !in pending) pending += name
            ChannelCreateInvite201Response(OffsetDateTime.parse("2027-01-01T00:00:00Z"), inviteId(name), who)
        }
        revoke = { id -> pending.removeAll { inviteId(it) == id } }
        remove = { id -> people.removeAll { user(it) == id } }
    }
    private val conversations = ConversationRepository(
        FakeConversationDao(), SessionApi(api), SessionApi(workspaceApi), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns,
    )
    private val viewModel by lazy {
        val members = ChannelMembers(SessionApi(api), tokens.signIns, AppConfiguration.Ready(AppEnvironment.PROD, "https://app.example.com"))
        ChannelMembersViewModel(members, conversations, tokens.signIns)
    }

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun user(name: String): UUID = idOf("user:$name")

    private fun inviteId(name: String): UUID = idOf("invite:$name")

    private fun invitation(name: String) = ChannelListInvites200ResponseInner(OffsetDateTime.parse("2027-01-01T00:00:00Z"), inviteId(name), user(name), name)

    private fun answer() = ChannelListMembers200Response(
        canInvite = isAdmin,
        inviteCandidates = if (isAdmin) (listOf("Grace", "Linus") - people.toSet()).map { ChannelListMembers200ResponseInviteCandidatesInner(it, user(it)) } else emptyList(),
        members = people.map { ChannelListMembers200ResponseMembersInner(canRemove = isAdmin && it != "Ada", name = it, role = if (it == "Ada") "ADMIN" else "MEMBER", userId = user(it)) },
    )

    private fun refusal(status: Int, code: String) = httpError(status, """{"code":"$code"}""")

    private val state: ChannelMembersState get() = viewModel.state.value
    private val names get() = state.roster?.people?.map { it.name }
    private val invited get() = state.invitations?.map { it.name }

    private fun TestScope.start() {
        viewModel.start("team", channelId.toString())
        runCurrent()
    }

    private fun assertNothingShown() {
        assertNull(state.roster)
        assertNull(state.invitations)
        assertNull(state.created)
        assertTrue(state.failed)
    }

    // Reading.

    @Test
    fun anAdminSeesPeopleCandidatesAndInvitationsWithTheirLinks() = runTest {
        start()

        assertEquals(listOf("Ada", "Alan"), names)
        assertEquals(listOf(true, false), state.roster?.people?.map { it.isAdmin })
        assertEquals(listOf(false, true), state.roster?.people?.map { it.canRemove })
        assertEquals("https://app.example.com/channel-invite/team/$channelId/${inviteId("Grace")}", state.invitations?.single()?.link)
        viewModel.stop()
    }

    /** T20 */
    @Test
    fun aMemberIsNotAskedForInvitations() = runTest {
        isAdmin = false
        start()

        assertEquals(listOf("Ada", "Alan"), names)
        assertFalse(state.roster!!.canInvite)
        assertEquals(0, api.invitesRead)
        viewModel.stop()
    }

    /** T22 */
    @Test
    fun aRefusalTakesEverythingUntilALaterReadWorks() = runTest {
        for (refused in listOf(httpError(403), refusal(404, "channel.not_found"))) {
            start()
            viewModel.invite(user("Linus").toString(), "Linus")
            runCurrent()
            assertNotNull(state.created)
            api.roster = { throw refused }
            viewModel.load()
            runCurrent()
            assertNothingShown()

            api.roster = { throw IOException("offline") }
            viewModel.load()
            runCurrent()
            assertNothingShown()

            api.roster = { answer() }
            viewModel.load()
            runCurrent()
            assertEquals(listOf("Ada", "Alan"), names)
            assertFalse(state.failed)
            viewModel.stop()
        }
    }

    /** T23 */
    @Test
    fun aRefusedInvitationListTakesTheRightsAndNotThePeople() = runTest {
        start()
        viewModel.invite(user("Linus").toString(), "Linus")
        runCurrent()
        api.invites = { throw refusal(403, "channel.invite_forbidden") }

        viewModel.load()
        runCurrent()

        assertEquals(listOf("Ada", "Alan"), names)
        assertFalse(state.roster!!.canInvite)
        assertTrue(state.roster!!.people.none { it.canRemove })
        assertEquals(emptyList<String>(), invited)
        assertNull(state.created)
        viewModel.stop()
    }

    @Test
    fun aMissingChannelInTheInvitationListTakesEverything() = runTest {
        start()
        api.invites = { throw refusal(404, "channel.not_found") }

        viewModel.load()
        runCurrent()

        assertNothingShown()
        viewModel.stop()
    }

    /** T24 */
    @Test
    fun aFailedReadKeepsWhatWasShown() = runTest {
        start()
        api.invites = { throw httpError(500) }
        viewModel.load()
        runCurrent()
        assertTrue(state.invitationsFailed)
        assertFalse(state.failed)
        assertEquals(listOf("Grace"), invited)

        api.roster = { throw httpError(500) }
        viewModel.load()
        runCurrent()
        assertTrue(state.failed)
        assertEquals(listOf("Ada", "Alan"), names)
        viewModel.stop()
    }

    // Inviting.

    /** T25, T26 */
    @Test
    fun anInvitationGivesItsLinkAndASecondPressSendsNothing() = runTest {
        start()
        val hold = CompletableDeferred<Unit>()
        val real = api.invite
        api.invite = {
            hold.await()
            real(it)
        }
        viewModel.invite(user("Linus").toString(), "Linus")
        viewModel.invite(user("Linus").toString(), "Linus")
        viewModel.remove(user("Alan").toString())
        hold.complete(Unit)
        runCurrent()

        assertEquals(1, api.invited.size)
        assertTrue(api.removed.isEmpty())
        assertEquals("https://app.example.com/channel-invite/team/$channelId/${inviteId("Linus")}", state.created?.link)
        assertEquals(listOf("Grace", "Linus"), invited)
        assertNull(state.busy)
        viewModel.stop()
    }

    /** T27 */
    @Test
    fun aRefusedInvitationSaysWhyAndReadsAgain() = runTest {
        start()
        for ((refused, notice) in listOf(
            refusal(409, "channel.invite_already_member") to MembersNotice.ALREADY_MEMBER,
            refusal(404, "channel.invite_recipient_not_found") to MembersNotice.NOT_IN_PROJECT,
            httpError(429) to MembersNotice.INVITE_FAILED,
        )) {
            api.invite = { throw refused }
            val reads = api.membersRead.size
            viewModel.invite(user("Linus").toString(), "Linus")
            runCurrent()
            assertEquals(notice, state.notice)
            assertNull(state.created)
            assertEquals(reads + 1, api.membersRead.size)
        }
        viewModel.stop()
    }

    /** T28 */
    @Test
    fun aLostRightGoesAtOnceForEveryChange() = runTest {
        for (change in listOf<() -> Unit>(
            { viewModel.invite(user("Linus").toString(), "Linus") },
            { viewModel.revoke(inviteId("Grace").toString()) },
            { viewModel.remove(user("Alan").toString()) },
        )) {
            isAdmin = true
            api.roster = { answer() }
            start()
            assertTrue(state.roster!!.canInvite)
            val forbidden = refusal(403, "channel.invite_forbidden")
            api.invite = { throw forbidden }
            api.revoke = { throw forbidden }
            api.remove = { throw forbidden }
            api.roster = { awaitCancellation() }

            change()
            runCurrent()

            assertFalse(state.roster!!.canInvite)
            assertTrue(state.roster!!.people.none { it.canRemove })
            assertEquals(emptyList<String>(), invited)
            assertTrue(state.notice in setOf(MembersNotice.INVITE_FORBIDDEN, MembersNotice.FORBIDDEN))
            viewModel.stop()
        }
    }

    /** T29, T30 */
    @Test
    fun aLostAnswerToAnInvitationIsSettledByTheList() = runTest {
        start()
        val real = api.invite
        api.invite = { throw IOException("lost") }
        viewModel.invite(user("Linus").toString(), "Linus")
        runCurrent()
        assertEquals(MembersNotice.INVITE_FAILED, state.notice)

        api.roster = { throw IOException("offline") }
        viewModel.invite(user("Linus").toString(), "Linus")
        runCurrent()
        assertEquals(MembersNotice.INVITE_UNCLEAR, state.notice)

        api.roster = { answer() }
        api.invite = {
            real(it)
            throw httpError(502)
        }
        viewModel.invite(user("Linus").toString(), "Linus")
        runCurrent()
        assertNull(state.notice)
        assertEquals(inviteId("Linus").toString(), state.created?.id)
        viewModel.stop()
    }

    // Revoking and removing.

    /** T32 */
    @Test
    fun revokedAndRemovedRowsGoAtOnceAlsoWhenTheyWereGone() = runTest {
        for (gone in listOf(false, true)) {
            people.clear()
            people += listOf("Ada", "Alan")
            pending.clear()
            pending += "Grace"
            api.roster = { answer() }
            start()
            if (gone) {
                api.revoke = { throw refusal(404, "invite.not_found") }
                api.remove = { throw refusal(404, "channel.member_not_found") }
            }
            val read = CompletableDeferred<Unit>()
            api.roster = {
                read.await()
                answer()
            }

            viewModel.revoke(inviteId("Grace").toString())
            runCurrent()
            assertEquals(emptyList<String>(), invited)
            pending.clear()
            read.complete(Unit)
            runCurrent()
            api.roster = { awaitCancellation() }
            viewModel.remove(user("Alan").toString())
            runCurrent()

            assertEquals(emptyList<String>(), invited)
            assertEquals(listOf("Ada"), names)
            assertNull(state.notice)
            viewModel.stop()
        }
    }

    @Test
    fun theLinkOfARevokedInvitationGoesWithIt() = runTest {
        start()
        viewModel.invite(user("Linus").toString(), "Linus")
        runCurrent()

        viewModel.revoke(inviteId("Linus").toString())
        runCurrent()
        assertNull(state.created)

        // Accepted, or revoked by another admin: only a list tells.
        viewModel.invite(user("Linus").toString(), "Linus")
        runCurrent()
        pending.clear()
        viewModel.load()
        runCurrent()
        assertNull(state.created)
        viewModel.stop()
    }

    /** T38: the person was faster than the admin. */
    @Test
    fun whoAcceptedBeforeTheRevocationIsNamed() = runTest {
        for (failure in listOf(refusal(404, "invite.not_found"), IOException("lost"))) {
            people.remove("Grace")
            pending.clear()
            pending += "Grace"
            start()
            api.revoke = { throw failure }
            pending.clear()
            people += "Grace"

            viewModel.revoke(inviteId("Grace").toString())
            runCurrent()

            assertEquals("$failure", "Grace", state.joinedMeanwhile)
            assertNull(state.notice)
            assertNull(state.busy)
            viewModel.stop()
        }
        // Gone for another reason: nothing to say, and the next change forgets the name.
        people.remove("Grace")
        pending += "Grace"
        start()
        api.revoke = { throw refusal(404, "invite.not_found") }
        pending.clear()
        viewModel.revoke(inviteId("Grace").toString())
        runCurrent()
        assertNull(state.joinedMeanwhile)
        viewModel.stop()
    }

    /** Grace accepted, her invitation is revoked with [failure], and the members cannot be read after it. */
    private fun TestScope.revokeWithoutARead(failure: Exception) {
        api.roster = { answer() }
        people.remove("Grace")
        pending.clear()
        pending += "Grace"
        start()
        api.revoke = { throw failure }
        api.roster = { throw IOException("offline") }
        pending.clear()
        people += "Grace"
        viewModel.revoke(inviteId("Grace").toString())
        runCurrent()
        assertNull(state.joinedMeanwhile)
        assertNull(state.busy)
    }

    private fun TestScope.loadAgain() {
        api.roster = { answer() }
        viewModel.load()
        runCurrent()
        assertTrue("Grace" in names.orEmpty())
    }

    /** T43 */
    @Test
    fun whoAcceptedBeforeTheRevocationIsNamedByTheFirstReadThatWorks() = runTest {
        for (failure in listOf(refusal(404, "invite.not_found"), IOException("lost"))) {
            revokeWithoutARead(failure)
            loadAgain()
            assertEquals("$failure", "Grace", state.joinedMeanwhile)
            assertNull("$failure", state.notice)

            // Once: the next change forgets it, and no later read says it again.
            api.remove = { throw httpError(500) }
            viewModel.remove(user("Alan").toString())
            runCurrent()
            loadAgain()
            assertNull(state.joinedMeanwhile)
            viewModel.stop()
        }
        // The first read that works does not have her: a later one that does is another story.
        revokeWithoutARead(refusal(404, "invite.not_found"))
        people.remove("Grace")
        api.roster = { answer() }
        viewModel.load()
        runCurrent()
        people += "Grace"
        loadAgain()
        assertNull(state.joinedMeanwhile)
        viewModel.stop()
    }

    /** T43 */
    @Test
    fun anotherChangeInBetweenDoesNotLoseWhoAccepted() = runTest {
        revokeWithoutARead(refusal(404, "invite.not_found"))
        api.remove = { throw httpError(500) }
        viewModel.remove(user("Alan").toString())
        runCurrent()
        assertNull(state.joinedMeanwhile)
        loadAgain()
        assertEquals("Grace", state.joinedMeanwhile)
        viewModel.stop()
    }

    /** T44 */
    @Test
    fun whoAcceptedBeforeTheRevocationIsForgottenWithTheChannelOrTheVisit() = runTest {
        val gone = refusal(404, "invite.not_found")
        for (refused in listOf(refusal(403, "auth.forbidden"), refusal(404, "channel.not_found"))) {
            revokeWithoutARead(gone)
            api.roster = { throw refused }
            viewModel.load()
            runCurrent()
            assertNothingShown()
            loadAgain()
            assertNull("$refused", state.joinedMeanwhile)
            viewModel.stop()
        }

        revokeWithoutARead(gone)
        viewModel.stop()
        api.roster = { answer() }
        start()
        assertNull("closed", state.joinedMeanwhile)
        viewModel.stop()
    }

    /** T45 */
    @Test
    fun aRevocationAnsweredAfterTheScreenIsLeftNamesNobody() = runTest {
        pending.clear()
        pending += "Grace"
        start()
        val answered = CompletableDeferred<Unit>()
        api.revoke = {
            answered.await()
            throw refusal(404, "invite.not_found")
        }
        viewModel.revoke(inviteId("Grace").toString())
        runCurrent()
        viewModel.stop()
        pending.clear()
        people += "Grace"
        answered.complete(Unit)
        runCurrent()
        start()

        assertTrue("Grace" in names.orEmpty())
        assertNull(state.joinedMeanwhile)
        viewModel.stop()
    }

    /** T31 */
    @Test
    fun aLostAnswerToARevocationOrRemovalIsSettledByTheLists() = runTest {
        start()
        val revoke = api.revoke
        val remove = api.remove
        api.revoke = { throw IOException("lost") }
        api.remove = { throw httpError(504) }
        viewModel.revoke(inviteId("Grace").toString())
        runCurrent()
        assertEquals(MembersNotice.REVOKE_FAILED, state.notice)
        viewModel.remove(user("Alan").toString())
        runCurrent()
        assertEquals(MembersNotice.REMOVE_FAILED, state.notice)

        api.roster = { throw IOException("offline") }
        viewModel.revoke(inviteId("Grace").toString())
        runCurrent()
        assertEquals(MembersNotice.REVOKE_UNCLEAR, state.notice)
        viewModel.remove(user("Alan").toString())
        runCurrent()
        assertEquals(MembersNotice.REMOVE_UNCLEAR, state.notice)

        api.roster = { answer() }
        api.revoke = {
            revoke(it)
            throw IOException("lost")
        }
        api.remove = {
            remove(it)
            throw IOException("lost")
        }
        viewModel.revoke(inviteId("Grace").toString())
        runCurrent()
        assertNull(state.notice)
        viewModel.remove(user("Alan").toString())
        runCurrent()
        assertNull(state.notice)
        assertEquals(listOf("Ada"), names)
        viewModel.stop()
    }

    // Order.

    /** T21 */
    @Test
    fun aReadAskedBeforeAChangeIsNotShownAfterIt() = runTest {
        start()
        val old = answer()
        val held = CompletableDeferred<Unit>()
        api.roster = {
            held.await()
            old
        }
        viewModel.load()
        runCurrent()
        api.roster = { answer() }
        // Lost, so the change reads for itself and starts no other read that would stop the old one.
        val real = api.remove
        api.remove = {
            real(it)
            throw IOException("lost")
        }

        viewModel.remove(user("Alan").toString())
        runCurrent()
        held.complete(Unit)
        runCurrent()

        assertEquals(listOf("Ada"), names)
        viewModel.stop()
    }

    /** T33 */
    @Test
    fun aChannelLostDuringAChangeIsTakenOffTheList() = runTest {
        conversations.refresh("team")
        start()
        isListed = false
        api.remove = { throw refusal(404, "channel.not_found") }

        viewModel.remove(user("Alan").toString())
        runCurrent()

        assertNothingShown()
        assertNull(state.busy)
        assertEquals(2, listReads)
        viewModel.stop()
    }

    /** T33, T34: a list that still has a channel nobody may read does not go round with its refusal. */
    @Test
    fun aRefusalAndAListDoNotGoRound() = runTest {
        api.roster = {
            delay(10) // The answer comes when the screen follows the lists already.
            throw refusal(404, "channel.not_found")
        }
        start()
        advanceTimeBy(11)
        assertEquals(1, listReads)

        advanceTimeBy(60_000)
        // First, or two that do go round would never let the test end.
        viewModel.stop()

        assertEquals(1, listReads)
        assertEquals(2, api.membersRead.size)
    }

    /** T34 */
    @Test
    fun storedListsReadThePeopleAgainWithAPause() = runTest {
        start()
        repeat(5) {
            conversations.refresh("team")
            runCurrent()
        }
        assertEquals(2, api.membersRead.size)
        isAdmin = false

        advanceTimeBy(ChannelMembersViewModel.PAUSE_MS + 1)

        assertEquals(3, api.membersRead.size)
        assertFalse(state.roster!!.canInvite)
        advanceTimeBy(60_000)
        assertEquals(3, api.membersRead.size)
        viewModel.stop()
    }

    @Test
    fun aRateLimitIsWaitedOut() = runTest {
        start()
        val limited = retrofit2.HttpException(
            retrofit2.Response.error<Any>(
                okhttp3.ResponseBody.Companion.run { "{}".toResponseBody(null) },
                okhttp3.Response.Builder().code(429).message("").protocol(okhttp3.Protocol.HTTP_1_1).header("Retry-After", "30")
                    .request(okhttp3.Request.Builder().url("https://app.example.com/").build()).build(),
            ),
        )
        api.roster = { throw limited }
        conversations.refresh("team")
        runCurrent()
        conversations.refresh("team")
        val reads = api.membersRead.size

        advanceTimeBy(20_000)
        assertEquals(reads, api.membersRead.size)
        advanceTimeBy(11_000)
        assertEquals(reads + 1, api.membersRead.size)
        viewModel.stop()
    }

    /** T36 */
    @Test
    fun nothingIsReadAfterTheScreenIsLeftButAChangeGoesOn() = runTest {
        start()
        val hold = CompletableDeferred<Unit>()
        val real = api.remove
        api.remove = {
            hold.await()
            real(it)
        }
        viewModel.remove(user("Alan").toString())
        viewModel.stop()
        val reads = api.membersRead.size
        hold.complete(Unit)
        conversations.refresh("team")
        advanceUntilIdle()

        assertEquals(reads, api.membersRead.size)
        assertEquals(listOf("Ada"), names)
        assertNull(state.busy)
    }

    /** T35 */
    @Test
    fun aSignOutTakesEverythingAndLateAnswersAreDropped() = runTest {
        start()
        val hold = CompletableDeferred<Unit>()
        val real = api.invite
        api.invite = {
            hold.await()
            real(it)
        }
        viewModel.invite(user("Linus").toString(), "Linus")
        runCurrent()

        tokens.save(null)
        tokens.save(Tokens("another", "refresh"))
        hold.complete(Unit)
        runCurrent()

        assertEquals(ChannelMembersState(), state)
    }
}
