package app.mobile

import app.mobile.chats.ClosedChannels
import app.mobile.chats.ChannelAsk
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
    private val closed = app.mobile.chats.ClosedChannels()
    private val ledger = app.mobile.chats.ReactionLedger(closing = closed)
    private val viewModel by lazy {
        val members = ChannelMembers(SessionApi(api), tokens.signIns, AppConfiguration.Ready(AppEnvironment.PROD, "https://app.example.com"))
        ChannelMembersViewModel(members, conversations, tokens.signIns, closed)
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
    private val joined get() = state.joinedMeanwhile.map { it.name }
    private val invited get() = state.invitations?.map { it.name }

    private fun TestScope.start() {
        viewModel.start("team", channelId.toString(), isPrivate = true)
        runCurrent()
    }

    private fun assertNothingShown() {
        assertNull(state.roster)
        assertNull(state.invitations)
        assertNull(state.created)
        assertTrue(state.failed)
    }

    // Reading.

    /** What was missed is unknown: the people go with a read that fails, and what is under way stays (UL-1122). */
    @Test
    fun aConnectThatCannotReadThePeopleTakesThemAndNotWhatIsUnderWay() = runTest {
        start()
        viewModel.invite(user("Linus").toString(), "Linus")
        runCurrent()
        val made = state.created
        assertNotNull(made)
        conversations.disconnected()
        // The invitations alone fail: the people are known, and those of before the connect are not told.
        api.invites = { throw IOException() }
        conversations.connected(backgroundScope, "team")
        runCurrent()
        assertEquals(listOf("Ada", "Alan"), names)
        assertNull(invited)
        assertTrue(state.invitationsFailed)
        api.roster = { throw IOException() }
        conversations.connected(backgroundScope, "team")
        runCurrent()
        assertEquals(listOf(null, null, true, made), listOf(names, invited, state.failed, state.created))
        // A change that is out when the connection comes back: no read is beside it, and the time of the rows runs.
        api.roster = { answer() }
        api.invites = { pending.map { invitation(it) } }
        viewModel.load()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        api.remove = { gate.await() }
        viewModel.remove(user("Alan").toString())
        runCurrent()
        val busy = state.busy
        conversations.connected(backgroundScope, "team")
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(listOf("Ada", "Alan"), names)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(null, false, busy), listOf(names, state.failed, state.busy))
        people -= "Alan"
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(listOf("Ada"), null), listOf(names, state.busy))
        viewModel.stop()
        conversations.connected(backgroundScope, "team")
        runCurrent()
        assertNull("nobody looks", names)
    }

    /** The server's time holds also for a read whose answer a connect has made worthless. */
    @Test
    fun aServerThatWantsToRestIsNotAskedAgainByAConnect() = runTest {
        start()
        val gate = CompletableDeferred<Unit>()
        var asked = 0
        api.revoke = { throw IOException() }
        api.roster = { asked++; gate.await(); throw httpError(429, """{"retryAfterMs":30000}""") }
        viewModel.revoke(inviteId("Grace").toString())
        runCurrent()
        conversations.connected(backgroundScope, "team")
        people -= "Alan"
        gate.complete(Unit)
        api.roster = { asked++; answer() }
        runCurrent()
        assertEquals(1, asked)
        assertEquals("the press is over", listOf(null, true), listOf(state.busy, state.failed))
        advanceTimeBy(2_000)
        runCurrent()
        assertNull("nobody has confirmed them", names)
        // The next connect asks no sooner.
        conversations.connected(backgroundScope, "team")
        advanceTimeBy(27_999)
        runCurrent()
        assertEquals(1, asked)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(2, listOf("Ada"), false), listOf(asked, names, state.failed))
        viewModel.stop()
    }

    /** The people are good, the invitations were refused for a time: a connect then asks nothing, and says so when the people go. */
    @Test
    fun peopleThatAreHiddenDuringTheRestSayThatTheyFailed() = runTest {
        start()
        api.invites = { throw httpError(429, """{"retryAfterMs":30000}""") }
        viewModel.load()
        runCurrent()
        assertEquals(listOf(listOf("Ada", "Alan"), false), listOf(names, state.failed))
        var asked = 0
        api.roster = { asked++; answer() }
        conversations.connected(backgroundScope, "team")
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf(0, null, true), listOf(asked, names, state.failed))
        advanceTimeBy(28_000)
        runCurrent()
        assertEquals(listOf(1, listOf("Ada", "Alan"), false), listOf(asked, names, state.failed))
        viewModel.stop()
    }

    /** A connect and a stored list both came during the pause: one read at its end is for both, and is not cut off for another. */
    @Test
    fun theEndOfARestReadsOnceForAConnectAndAList() = runTest {
        start()
        // The list that the screen started with has had its pause.
        advanceTimeBy(ChannelMembersViewModel.PAUSE_MS + 1)
        api.roster = { throw httpError(429, """{"retryAfterMs":30000}""") }
        viewModel.load()
        runCurrent()
        conversations.refresh("team")
        conversations.connected(backgroundScope, "team")
        runCurrent()
        var asked = 0
        val gate = CompletableDeferred<Unit>()
        api.roster = { asked++; gate.await(); answer() }
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(1, asked)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("Ada", "Alan"), names)
        // The next list is read as ever.
        advanceTimeBy(ChannelMembersViewModel.PAUSE_MS + 1)
        conversations.refresh("team")
        runCurrent()
        assertEquals(2, asked)
        viewModel.stop()
    }

    /** A press goes at once, and what it asks for is not asked again when the server's time is over. Nor is anything for a screen that is left. */
    @Test
    fun aPressDuringTheRestReadsOnceForAll() {
        for (isLeft in listOf(false, true)) runTest {
            start()
            var asked = 0
            api.roster = { asked++; throw httpError(429, """{"retryAfterMs":30000}""") }
            viewModel.load()
            runCurrent()
            conversations.connected(backgroundScope, "team")
            runCurrent()
            assertEquals(1, asked)
            if (isLeft) viewModel.stop()
            val gate = CompletableDeferred<Unit>()
            api.roster = { asked++; gate.await(); answer() }
            if (!isLeft) viewModel.load()
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(if (isLeft) 1 else 2, asked)
            gate.complete(Unit)
            runCurrent()
            if (!isLeft) assertEquals(listOf("Ada", "Alan"), names)
            viewModel.stop()
        }
    }

    /** The read that a change ends with is no answer either when a connect came since it was asked for. */
    @Test
    fun anAnswerAboutAChangeFromBeforeAConnectIsAskedForAgain() = runTest {
        start()
        val gate = CompletableDeferred<Unit>()
        val old = answer()
        api.revoke = { throw IOException() }
        api.roster = { gate.await(); old }
        viewModel.revoke(inviteId("Grace").toString())
        runCurrent()
        conversations.connected(backgroundScope, "team")
        people -= "Alan"
        api.roster = { answer() }
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("Ada"), names)
        viewModel.stop()
    }

    /** The people go at once, no read of theirs brings them back, and they are read again when the channel opens (UL-1055). */
    @Test
    fun aClosedChannelNamesNobody() = runTest {
        start()
        assertTrue("Ada" in names.orEmpty())
        ledger.refuse(channelId.toString(), ChannelAsk.Page)
        runCurrent()
        assertNull(state.roster)
        assertNull(state.invitations)
        var asked = 0
        api.roster = { asked++; answer() }
        viewModel.load()
        runCurrent()
        assertNull(state.roster)
        assertEquals("it is read when it opens", 0, asked)
        ledger.take(channelId.toString(), emptyList(), ledger.asking())
        runCurrent()
        assertTrue("Ada" in names.orEmpty())
    }

    /** The closed set does not change when the screen comes to a channel that is in it. */
    @Test
    fun aChannelThatIsClosedBeforeTheScreenIsReadWhenItOpens() = runTest {
        val other = idOf("other").toString()
        viewModel.start("team", other, isPrivate = true)
        runCurrent()
        assertTrue("Ada" in names.orEmpty())
        ledger.refuse(channelId.toString(), ChannelAsk.Page)
        runCurrent()
        assertTrue("another one was closed", "Ada" in names.orEmpty())
        start()
        assertNull("nobody of the one before", state.roster)
        ledger.take(channelId.toString(), emptyList(), ledger.asking())
        runCurrent()
        assertTrue("Ada" in names.orEmpty())
        viewModel.stop()
    }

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
        for (error in listOf(httpError(502), bareError(403))) {
            api.invite = {
                real(it)
                throw error
            }
            viewModel.invite(user("Linus").toString(), "Linus")
            runCurrent()
            assertNull("$error", state.notice)
            assertEquals("$error", inviteId("Linus").toString(), state.created?.id)
        }
        viewModel.stop()
    }

    /** The read after a change without an answer was asked for before the channel was refused, and comes when it is open again (UL-1100). */
    @Test
    fun theReadAfterALostAnswerIsNotOfBeforeARefusal() = runTest {
        for (isWorkspace in listOf(true, false)) {
            api.roster = { answer() }
            start()
            api.invite = { throw IOException("lost") }
            val old = CompletableDeferred<Unit>()
            var asked = 0
            api.roster = {
                val told = answer()
                if (++asked == 1) old.await()
                told
            }
            viewModel.invite(user("Linus").toString(), "Linus")
            runCurrent()
            assertEquals(1, asked)
            if (isWorkspace) ledger.refuseWorkspace("team", listOf(channelId.toString())) else ledger.refuse(channelId.toString(), ChannelAsk.Page)
            runCurrent()
            assertNull(state.roster)
            people += "Edsger"
            if (isWorkspace) ledger.listed("team", listOf(channelId.toString()), ledger.nextMoment()) else ledger.take(channelId.toString(), emptyList(), ledger.asking())
            runCurrent()
            assertFalse(channelId.toString() in closed)
            assertNull("nobody of before", state.roster)
            old.complete(Unit)
            runCurrent()
            assertEquals("one new read", 2, asked)
            assertTrue("Edsger" in names.orEmpty())
            assertNull(state.busy)
            people -= "Edsger"
            viewModel.stop()
        }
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

            assertEquals("$failure", listOf("Grace"), joined)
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
        assertEquals(emptyList<String>(), joined)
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
        assertEquals(emptyList<String>(), joined)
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
            assertEquals("$failure", listOf("Grace"), joined)
            assertNull("$failure", state.notice)

            // Once: the next change forgets it, and no later read says it again.
            api.remove = { throw httpError(500) }
            viewModel.remove(user("Alan").toString())
            runCurrent()
            loadAgain()
            assertEquals(emptyList<String>(), joined)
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
        assertEquals(emptyList<String>(), joined)
        viewModel.stop()
    }

    /** T43 */
    @Test
    fun anotherChangeInBetweenDoesNotLoseWhoAccepted() = runTest {
        revokeWithoutARead(refusal(404, "invite.not_found"))
        api.remove = { throw httpError(500) }
        viewModel.remove(user("Alan").toString())
        runCurrent()
        assertEquals(emptyList<String>(), joined)
        loadAgain()
        assertEquals(listOf("Grace"), joined)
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
            assertEquals("$refused", emptyList<String>(), joined)
            viewModel.stop()
        }

        revokeWithoutARead(gone)
        viewModel.leave()
        api.roster = { answer() }
        start()
        assertEquals("closed", emptyList<String>(), joined)
        viewModel.stop()
    }

    /** T45 */
    @Test
    fun aRevocationAnsweredAfterTheScreenIsLeftNamesNobody() = runTest {
        for (failure in listOf(refusal(404, "invite.not_found"), IOException("lost"))) {
            people.remove("Grace")
            pending.clear()
            pending += "Grace"
            start()
            val answered = CompletableDeferred<Unit>()
            api.revoke = {
                answered.await()
                throw failure
            }
            viewModel.revoke(inviteId("Grace").toString())
            runCurrent()
            viewModel.leave()
            pending.clear()
            people += "Grace"
            answered.complete(Unit)
            runCurrent()
            start()

            assertTrue("Grace" in names.orEmpty())
            assertEquals("$failure", emptyList<String>(), joined)
            assertNull(state.notice)
            viewModel.stop()
        }
    }

    /** T46: each of the two is said, once the members can be read. */
    @Test
    fun twoWhoAcceptedBeforeTheirRevocationsAreBothNamed() = runTest {
        pending += "Linus"
        start()
        api.revoke = { throw refusal(404, "invite.not_found") }
        api.roster = { throw IOException("offline") }
        people += pending
        pending.clear()
        for (name in listOf("Grace", "Linus")) {
            viewModel.revoke(inviteId(name).toString())
            runCurrent()
        }
        loadAgain()
        assertEquals(listOf("Grace", "Linus"), joined)

        // Removed by somebody else since: not "in the channel" any more.
        people.remove("Grace")
        viewModel.load()
        runCurrent()
        assertEquals(listOf("Linus"), joined)
        viewModel.stop()
    }

    /** T47: the members alone tell that the person is in. */
    @Test
    fun whoIsInLeavesNothingUnclearAlsoWithoutTheInvitations() = runTest {
        val invites = api.invites
        start()
        api.revoke = { throw IOException("lost") }
        api.invites = { throw httpError(500) }
        pending.clear()
        viewModel.revoke(inviteId("Grace").toString())
        runCurrent()
        assertEquals(MembersNotice.REVOKE_UNCLEAR, state.notice)
        // The invitation may still be there and be accepted later.
        people += "Grace"
        viewModel.load()
        runCurrent()
        assertNull(state.notice)
        assertEquals(listOf("Grace"), joined)

        api.invites = invites
        viewModel.load()
        runCurrent()
        assertNull(state.notice)
        assertEquals(listOf("Grace"), joined)
        viewModel.stop()
    }

    /** T47: in by another way, and the invitation is still there: it was neither accepted nor revoked. */
    @Test
    fun whoIsInWithTheInvitationStillThereHadNotAcceptedIt() = runTest {
        start()
        api.revoke = { throw IOException("lost") }
        people += "Grace"
        viewModel.revoke(inviteId("Grace").toString())
        runCurrent()

        assertEquals(MembersNotice.REVOKE_FAILED, state.notice)
        assertEquals(emptyList<String>(), joined)
        viewModel.stop()
    }

    // What ends a notice (table D).

    /** A lost answer and lists that cannot be read; then [then] happens on the server and the lists are read. */
    private fun TestScope.settledLater(change: () -> Unit, unclear: MembersNotice, then: () -> Unit) {
        people.clear()
        people += listOf("Ada", "Alan")
        pending.clear()
        pending += "Grace"
        isAdmin = true
        api.roster = { answer() }
        api.invites = { pending.map { invitation(it) } }
        start()
        api.invite = { throw IOException("lost") }
        api.revoke = { throw IOException("lost") }
        api.remove = { throw IOException("lost") }
        api.roster = { throw IOException("offline") }
        change()
        runCurrent()
        assertEquals(unclear, state.notice)
        viewModel.load()
        runCurrent()
        assertEquals("a failed read tells nothing", unclear, state.notice)

        then()
        api.roster = { answer() }
        if (unclear != MembersNotice.REMOVE_UNCLEAR) {
            api.invites = { throw httpError(500) }
            viewModel.load()
            runCurrent()
            assertEquals("the members alone do not tell", unclear, state.notice)
        }
        api.invites = { pending.map { invitation(it) } }
        viewModel.load()
        runCurrent()
    }

    /** T48 */
    @Test
    fun aLaterReadEndsWhatWasUnclear() = runTest {
        val revoke = { viewModel.revoke(inviteId("Grace").toString()) }
        val remove = { viewModel.remove(user("Alan").toString()) }
        val invite = { viewModel.invite(user("Linus").toString(), "Linus") }

        settledLater(revoke, MembersNotice.REVOKE_UNCLEAR) { pending.clear() }
        assertNull(state.notice)
        assertEquals(emptyList<String>(), joined)
        viewModel.stop()
        settledLater(revoke, MembersNotice.REVOKE_UNCLEAR) {}
        assertEquals(MembersNotice.REVOKE_FAILED, state.notice)
        viewModel.stop()

        settledLater(remove, MembersNotice.REMOVE_UNCLEAR) { people.remove("Alan") }
        assertNull(state.notice)
        viewModel.stop()
        settledLater(remove, MembersNotice.REMOVE_UNCLEAR) {}
        assertEquals(MembersNotice.REMOVE_FAILED, state.notice)
        viewModel.stop()

        settledLater(invite, MembersNotice.INVITE_UNCLEAR) { pending += "Linus" }
        assertNull(state.notice)
        assertEquals(inviteId("Linus").toString(), state.created?.id)
        viewModel.forgetInvite()
        viewModel.stop()
        settledLater(invite, MembersNotice.INVITE_UNCLEAR) {}
        assertEquals(MembersNotice.INVITE_FAILED, state.notice)
        viewModel.stop()
    }

    /** T48, T52: without the rights nobody says what became of it until they are back; or the person got in by another way. */
    @Test
    fun aLaterReadEndsWhatWasUnclearAlsoWithoutTheRights() = runTest {
        start()
        api.invite = { throw IOException("lost") }
        api.revoke = { throw IOException("lost") }
        for ((change, unclear, failed) in listOf<Triple<() -> Unit, MembersNotice, MembersNotice>>(
            Triple({ viewModel.invite(user("Linus").toString(), "Linus") }, MembersNotice.INVITE_UNCLEAR, MembersNotice.INVITE_FAILED),
            Triple({ viewModel.revoke(inviteId("Grace").toString()) }, MembersNotice.REVOKE_UNCLEAR, MembersNotice.REVOKE_FAILED),
        )) {
            isAdmin = true
            api.roster = { answer() }
            viewModel.load()
            runCurrent()
            api.roster = { throw IOException("offline") }
            change()
            runCurrent()
            isAdmin = false
            api.roster = { answer() }
            viewModel.load()
            runCurrent()
            assertEquals(unclear, state.notice)

            isAdmin = true
            viewModel.load()
            runCurrent()
            assertEquals(failed, state.notice)
        }
        api.roster = { throw IOException("offline") }
        viewModel.invite(user("Linus").toString(), "Linus")
        runCurrent()
        people += "Linus"
        api.roster = { answer() }
        viewModel.load()
        runCurrent()
        assertEquals(MembersNotice.ALREADY_MEMBER, state.notice)
        viewModel.stop()
    }

    /** T53: a rotation or the background: the same visit goes on. */
    @Test
    fun aPauseKeepsWhatWasSaidAndWhatIsStillToSettle() = runTest {
        revokeWithoutARead(IOException("lost"))
        viewModel.stop()
        assertEquals(MembersNotice.REVOKE_UNCLEAR, state.notice)
        api.roster = { answer() }
        start()
        assertNull(state.notice)
        assertEquals(listOf("Grace"), joined)
        viewModel.stop()
        start()
        assertEquals(listOf("Grace"), joined)

        // Out over the pause, and the person was faster.
        people.remove("Grace")
        pending += "Grace"
        viewModel.load()
        runCurrent()
        val answered = CompletableDeferred<Unit>()
        api.revoke = {
            answered.await()
            throw refusal(404, "invite.not_found")
        }
        viewModel.revoke(inviteId("Grace").toString())
        runCurrent()
        viewModel.stop()
        start()
        pending.clear()
        people += "Grace"
        answered.complete(Unit)
        runCurrent()
        assertEquals(listOf("Grace"), joined)
        viewModel.stop()
    }

    /** T48: the form is closed, so nothing of it comes back. */
    @Test
    fun aClosedInviteFormIsNotSettledLater() = runTest {
        start()
        api.invite = { throw IOException("lost") }
        api.roster = { throw IOException("offline") }
        viewModel.invite(user("Linus").toString(), "Linus")
        runCurrent()
        viewModel.forgetInvite()
        assertNull(state.notice)
        pending += "Linus"
        api.roster = { answer() }
        viewModel.load()
        runCurrent()

        assertNull(state.notice)
        assertNull(state.created)
        viewModel.stop()
    }

    /** T49: every notice, and the name of who accepted, against every end but the read. */
    @Test
    fun everyNoticeEndsWithTheVisitTheChannelTheAccountAndTheNextChange() = runTest {
        val realRemove = api.remove
        val invite = { viewModel.invite(user("Linus").toString(), "Linus") }
        val revoke = { viewModel.revoke(inviteId("Grace").toString()) }
        val remove = { viewModel.remove(user("Alan").toString()) }
        // Made anew for every answer: the body of one can be read once.
        fun answers(failure: () -> Exception, change: () -> Unit, isOffline: Boolean = false): () -> Unit = {
            api.invite = { throw failure() }
            api.revoke = { throw failure() }
            api.remove = { throw failure() }
            if (isOffline) api.roster = { throw IOException("offline") }
            change()
        }
        val lost = { IOException("lost") }
        val forbidden = { refusal(403, "channel.invite_forbidden") }
        val starts = mapOf(
            MembersNotice.ALREADY_MEMBER to answers({ refusal(409, "channel.invite_already_member") }, invite),
            MembersNotice.NOT_IN_PROJECT to answers({ refusal(404, "channel.invite_recipient_not_found") }, invite),
            MembersNotice.INVITE_FORBIDDEN to answers(forbidden, invite),
            MembersNotice.INVITE_FAILED to answers({ httpError(429) }, invite),
            MembersNotice.INVITE_UNCLEAR to answers(lost, invite, isOffline = true),
            MembersNotice.REVOKE_FAILED to answers({ httpError(429) }, revoke),
            MembersNotice.REVOKE_UNCLEAR to answers(lost, revoke, isOffline = true),
            MembersNotice.REMOVE_FAILED to answers({ httpError(429) }, remove),
            MembersNotice.REMOVE_UNCLEAR to answers(lost, remove, isOffline = true),
            MembersNotice.FORBIDDEN to answers(forbidden, revoke),
            null to {
                pending.clear()
                people += "Grace"
                answers({ refusal(404, "invite.not_found") }, revoke)()
            },
        )
        assertEquals(MembersNotice.entries.toSet(), starts.keys.filterNotNull().toSet())
        val ends = mapOf<String, () -> Unit>(
            "visit" to {
                viewModel.leave()
                api.roster = { answer() }
                viewModel.start("team", channelId.toString(), isPrivate = true)
            },
            "refusal" to {
                api.roster = { throw refusal(403, "auth.forbidden") }
                viewModel.load()
            },
            "account" to {
                tokens.save(null)
                tokens.save(Tokens("another", "refresh"))
            },
            "change" to {
                api.roster = { answer() }
                api.remove = realRemove
                viewModel.remove(user("Alan").toString())
            },
        )
        for ((notice, begin) in starts) {
            for ((end, finish) in ends) {
                people.clear()
                people += listOf("Ada", "Alan")
                pending.clear()
                pending += "Grace"
                api.roster = { answer() }
                start()
                begin()
                runCurrent()
                assertEquals("$notice", notice, state.notice)
                assertEquals("$notice", if (notice == null) listOf("Grace") else emptyList(), joined)
                // A read that works ends only what was unclear (T48).
                if (notice?.name?.endsWith("UNCLEAR") != true) {
                    viewModel.load()
                    runCurrent()
                    assertEquals("$notice", notice, state.notice)
                }

                finish()
                runCurrent()

                assertNull("$notice, $end", state.notice)
                assertEquals("$notice, $end", emptyList<String>(), joined)
                // Nor does it come back.
                api.roster = { answer() }
                viewModel.load()
                runCurrent()
                assertNull("$notice, $end, read again", state.notice)
                assertEquals("$notice, $end, read again", emptyList<String>(), joined)
                viewModel.stop()
            }
        }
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

    private fun limited() = retrofit2.HttpException(
        retrofit2.Response.error<Any>(
            okhttp3.ResponseBody.Companion.run { "{}".toResponseBody(null) },
            okhttp3.Response.Builder().code(429).message("").protocol(okhttp3.Protocol.HTTP_1_1).header("Retry-After", "30")
                .request(okhttp3.Request.Builder().url("https://app.example.com/").build()).build(),
        ),
    )

    /** T55: whichever read was refused, a stored list waits. */
    @Test
    fun aRateLimitOfAnyReadHoldsTheNextList() = runTest {
        val invites = api.invites
        for (refused in listOf({ api.roster = { throw limited() } }, { api.invites = { throw limited() } })) {
            refused()
            start()
            advanceTimeBy(1_000)
            conversations.refresh("team")
            val reads = api.membersRead.size

            advanceTimeBy(28_000)
            assertEquals(reads, api.membersRead.size)
            api.roster = { answer() }
            api.invites = invites
            advanceTimeBy(2_000)
            assertEquals(reads + 1, api.membersRead.size)
            assertEquals(listOf("Grace"), invited)
            viewModel.stop()
        }
    }

    /** T55: a read that was pressed for and worked ends the wait. */
    @Test
    fun aGoodReadEndsTheWaitAfterARateLimit() = runTest {
        api.roster = { throw limited() }
        start()
        conversations.refresh("team")
        runCurrent()
        assertEquals("the list waits", 1, api.membersRead.size)

        api.roster = { answer() }
        viewModel.load()
        runCurrent()

        assertEquals(3, api.membersRead.size)
        viewModel.stop()
    }

    @Test
    fun aRateLimitIsWaitedOut() = runTest {
        start()
        api.roster = { throw limited() }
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

    /** UL-619, from the gate of #109: a rate limit of the last account does not hold the next one's reads. */
    @Test
    fun aRateLimitEndsWithTheAccount() = runTest {
        api.roster = { throw limited() }
        start()
        tokens.save(null)
        tokens.save(Tokens("another", "refresh"))
        runCurrent()
        val hold = CompletableDeferred<Unit>()
        api.roster = {
            hold.await()
            answer()
        }
        start()
        val reads = api.membersRead.size

        conversations.refresh("team")
        runCurrent()

        assertEquals(reads + 1, api.membersRead.size)
        hold.complete(Unit)
        viewModel.stop()
    }
}
