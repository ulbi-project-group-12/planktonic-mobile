package app.mobile

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MentionPeople
import app.mobile.chats.MentionPick
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.CurrentUserEntity
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.EditProblem
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.feed.MentionRoster
import app.mobile.ui.feed.SavedTexts
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
import org.junit.Test

/** Mentions in the composer and the edit, and what becomes of the draft that the view model holds (UL-596). */
@OptIn(ExperimentalCoroutinesApi::class)
class MentionComposerTest {
    private val tokens = signedInStore()
    private val annId = idOf("user:Ann").toString()
    private val channel = CHANNEL.toString()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ann"), member("Bob")) }
    }
    private val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
    private val api = FakeMessagesApi(pageSize = 10).apply { server += serverMessage(1, author = ME, body = "hi <@$annId>, <!here>") }
    private val dao = FakeMessageDao()
    private val scheduler = FakeSendScheduler()
    private val departed = DepartedChats()
    private var elapsed = 0L
    private val clock = object : Clock {
        override fun now() = 1_765_000_000_000L
        override fun elapsedRealtime() = elapsed
    }
    private val messages = MessageRepository(
        dao, SessionApi(api), SessionApi(workspaceApi), users, scheduler, clock, tokens.signIns, departed = departed,
    )
    private val workspaces = WorkspaceRepository(
        FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns,
    )
    private val channelsApi = FakeChannelsApi().apply {
        byId = { channelDetails() }
        members = { listOf("Ann", "Bob") }
    }
    private val conversationDao = FakeConversationDao()
    private val access = ChannelAccess()
    private val conversations = ConversationRepository(
        conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns, access,
    )
    private val savedState = SavedStateHandle()
    private val savedTexts = SavedTexts()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun TestScope.opened(saved: SavedStateHandle = savedState, savedTexts: SavedTexts = this@MentionComposerTest.savedTexts): FeedViewModel {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        workspaces.refresh()
        val model = FeedViewModel(
            messages, workspaces, FakeRealtime(), conversations, tokens, clock,
            // Not the default one: its threads would outlive the test.
            applicationScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), savedState = saved, savedTexts = savedTexts,
        )
        model.open(channel)
        backgroundScope.launch { model.items.collect {} }
        advanceUntilIdle()
        return model
    }

    private suspend fun row(kind: ConversationKind) = conversationDao.insert(
        listOf(ConversationEntity("team", channel, kind, "general", false, true, null, null, 0, 0, 0, 0)),
    )

    private val ann = listOf(MentionPick("Ann", annId))

    private fun TestScope.asked(model: FeedViewModel): MentionPeople? {
        model.askMentionable()
        advanceUntilIdle()
        return model.mentionable.value
    }

    private suspend fun bodies() = messages.observe(channel).first().filter { it.seq == null }.map { it.body }

    // Sending.

    @Test
    fun sendingEncodesOnlyPickedMentions() = runTest {
        val model = opened()

        assertTrue(model.send(ComposerText("@Ann and @Bob", ann)))
        advanceUntilIdle()

        assertEquals(listOf("<@$annId> and @Bob"), bodies())
    }

    @Test
    fun theLimitCountsTheEncodedBody() = runTest {
        val model = opened()
        val token = "<@$annId>".length

        assertFalse(model.send(ComposerText("@Ann " + "x".repeat(MESSAGE_BODY_MAX_LENGTH - token), ann)))
        assertTrue(model.send(ComposerText("@Ann " + "x".repeat(MESSAGE_BODY_MAX_LENGTH - token - 1), ann)))
        advanceUntilIdle()
        assertEquals(MESSAGE_BODY_MAX_LENGTH, bodies().single().length)
    }

    /** A leave takes everything; what was written there does not wait for whoever comes back. */
    @Test
    fun aRefusedMessageDoesNotComeBackAfterALeave() = runTest {
        val model = opened()
        val stored = CompletableDeferred<Unit>()
        dao.afterUpsert = { stored.await(); throw IOException("disk") }
        assertTrue(model.send(ComposerText("before")))
        advanceUntilIdle()
        departed.add(channel)
        advanceUntilIdle()
        stored.complete(Unit)
        advanceUntilIdle()
        dao.afterUpsert = {}
        assertEquals("left while it was on its way", "", model.draftOf(channel))

        assertTrue(model.send(ComposerText("after")))
        advanceUntilIdle()
        assertEquals("the chat was not closed yet", "", model.draftOf(channel))

        departed.closed(setOf(channel))
        advanceUntilIdle()
        dao.upsertFailure = IOException("disk")
        assertTrue(model.send(ComposerText("back again")))
        advanceUntilIdle()
        assertEquals("back again", model.draftOf(channel))
    }

    @Test
    fun aRefusedMessageComesBackAfterARemovalThatIsNoLeave() = runTest {
        val model = opened()
        assertTrue(model.send(ComposerText("@Ann hello", ann)))
        messages.removeChannels(listOf(channel))
        advanceUntilIdle()

        assertTrue((bodies() + model.composer(channel).draft.body).contains("<@$annId> hello"))
    }

    @Test
    fun aRefusedMessageComesBackWithItsMentions() = runTest {
        val model = opened()
        dao.upsertFailure = IOException("disk")

        assertTrue(model.send(ComposerText("@Ann hello", ann)))
        advanceUntilIdle()

        assertEquals("@Ann hello", model.draftOf(channel))
        assertEquals("<@$annId> hello", model.composer(channel).draft.body)
    }

    // The draft.

    private fun stored() = dao.drafts.value.map { it.text }

    /** The disk follows the field, and the message takes the draft along (UL-612). */
    @Test
    fun theDraftIsOnTheDiskUntilItIsSent() = runTest {
        val model = opened()
        model.composer(channel).set(ComposerText("hello"))
        advanceUntilIdle()
        assertEquals(listOf("hello"), stored())
        var there: List<String>? = null
        dao.afterUpsert = { there = stored() }
        assertTrue(model.send(model.composer(channel).take()))
        advanceUntilIdle()
        assertEquals("not before the message is there", listOf("hello"), there)
        assertEquals(emptyList<String>(), stored())
        assertEquals(listOf("hello"), bodies())
    }

    @Test
    fun aRefusedMessageOfAClosedFeedIsKeptOnTheDisk() = runTest {
        val store = ViewModelStore()
        val model = opened().also { store.put("feed", it) }
        val refused = CompletableDeferred<Unit>()
        dao.afterUpsert = { refused.await(); throw IOException("disk") }
        model.composer(channel).set(ComposerText("late"))
        assertTrue(model.send(model.composer(channel).take()))
        advanceUntilIdle()
        store.clear()
        refused.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("late"), stored())
    }

    /** The model lives on for another channel, and with the app. */
    @Test
    fun aHiddenFeedWritesItsDraftAtOnce() = runTest {
        val model = opened()
        model.noteShown()
        model.composer(channel).set(ComposerText("hello"))
        model.noteHidden()
        runCurrent()
        assertEquals(listOf("hello"), stored())
    }

    /** The saved state of a version that had the drafts there: for its sign-in only. */
    @Test
    fun anUpdateOfTheAppKeepsTheDrafts() = runTest {
        fun state(signIn: String?) = SavedStateHandle(mapOf(FeedViewModel.SAVED_DRAFTS to """{"signIn":"$signIn","drafts":{"$channel":{"text":"@Ann hi","picks":[{"label":"Ann","userId":"$annId"}],"start":1,"end":1}}}"""))
        val other = state("another")
        assertEquals("", opened(other).composer(channel).draft.text)
        val mine = state(tokens.session.value?.signInId)
        assertEquals("<@$annId> hi", opened(mine).composer(channel).draft.body)
        assertTrue(mine.keys().isEmpty() && other.keys().isEmpty())
        advanceUntilIdle()
        assertEquals(listOf("@Ann hi"), stored())
    }

    /** The system gives the same saved state again until a new one is saved, and what is on the disk by then is newer. */
    private fun adoptedOver(disk: String?, expected: String) = runTest {
        val signIn = tokens.session.value!!.signInId
        dao.drafts.value = listOfNotNull(disk?.let { DraftEntity("$ME", channel, "", "d", signIn, it) })
        dao.draftFailure = IOException("busy")
        val state = SavedStateHandle(mapOf(FeedViewModel.SAVED_DRAFTS to """{"signIn":"$signIn","drafts":{"$channel":{"text":"old","picks":[],"start":1,"end":1}}}"""))
        var saved = 0
        // By itself: a disk that refuses for ever is asked for ever.
        backgroundScope.launch {
            delay(10_000)
            saved = state.keys().size
            dao.draftFailure = null
        }
        val model = opened(state)
        advanceTimeBy(120_000)
        assertEquals("the process may end before the disk is read", 1, saved)
        assertEquals(expected, model.composer(channel).draft.text)
        assertEquals(listOf(expected), stored())
        assertTrue(state.keys().isEmpty())
    }

    @Test
    fun aDraftOfTheSavedStateWaitsForTheDisk() = adoptedOver(disk = null, expected = "old")

    @Test
    fun aNewerDraftOnTheDiskWinsOverTheSavedState() = adoptedOver(disk = "newer", expected = "newer")

    @Test
    fun aFeedThatIsClosedWritesItsDraftAtOnce() = runTest {
        val store = ViewModelStore()
        val model = opened().also { store.put("feed", it) }
        model.composer(channel).set(ComposerText("hello"))
        store.clear()
        runCurrent()
        assertEquals(listOf("hello"), stored())
    }

    @Test
    fun startingAnEditKeepsTheDraftAndEndingItBringsItBack() = runTest {
        val model = opened()
        val draft = ComposerText("@Ann draft", ann)
        model.composer(channel).set(draft)

        model.startEdit(model.items.value!!.single())
        model.setEditText("other")
        assertEquals(draft, model.composer(channel).draft)
        model.cancelEdit()

        assertNull(model.editing.value)
        assertEquals(draft, model.composer(channel).draft)
    }

    @Test
    fun theNextAccountSeesAnEmptyField() = runTest {
        val model = opened()
        model.composer(channel).set(ComposerText("@Ann private", ann))
        model.composer("another").set(ComposerText("private too"))

        tokens.save(null)
        advanceUntilIdle()
        assertEquals("gone with the sign-out", ComposerText(), model.composer(channel).draft)
        tokens.save(Tokens("next", "next"))
        tokens.noteUser("next")
        advanceUntilIdle()

        assertEquals(ComposerText(), model.composer(channel).draft)
        assertEquals("", model.draftOf("another"))
    }

    @Test
    fun aChatThatWasLeftTakesTheDraftAndTheEditWithIt() = runTest {
        val model = opened()
        model.composer(channel).set(ComposerText("draft"))
        model.composer("another").set(ComposerText("stays"))
        model.startEdit(model.items.value!!.single())

        departed.add(channel)
        advanceUntilIdle()

        assertEquals("", model.draftOf(channel))
        assertNull(model.editing.value)
        assertEquals("stays", model.draftOf("another"))
    }

    /** `channel:removed` and a lost access: what was written stays in the open chat as not sent. */
    @Test
    fun aLostChannelKeepsTheDraft() = runTest {
        row(ConversationKind.CHANNEL)
        val model = opened()
        model.composer(channel).set(ComposerText("@Ann draft", ann))

        conversationDao.rows.value = emptyList()
        messages.removeChannels(listOf(channel))
        advanceUntilIdle()

        assertEquals("<@$annId> draft", model.composer(channel).draft.body)
    }

    @Test
    fun anArchivedChannelKeepsTheDraftAndOffersNobody() = runTest {
        conversationDao.insert(listOf(ConversationEntity("team", channel, ConversationKind.CHANNEL, "general", false, true, null, null, 0, 0, 0, 0, true)))
        val model = opened()
        model.composer(channel).set(ComposerText("draft"))

        assertNull(asked(model))
        assertTrue(channelsApi.membersRead.isEmpty())
        assertEquals("draft", model.draftOf(channel))
    }

    // Edits.

    @Test
    fun anUntouchedEditOfAMessageWithAMentionIsUnchanged() = runTest {
        val model = opened()
        model.startEdit(model.items.value!!.single())
        val edit = model.editing.value!!
        assertEquals("hi @Ann, @here", edit.text)
        assertEquals("hi <@$annId>, <!here>", edit.body)

        assertTrue(model.saveEdit(edit.field()))
        advanceUntilIdle()

        assertNull(model.editing.value)
        assertTrue("nothing went out", api.updates.isEmpty())
    }

    @Test
    fun anEditSendsTheMentionsItKept() = runTest {
        val model = opened()
        model.startEdit(model.items.value!!.single())
        val field = model.editing.value!!.field()

        assertTrue(model.saveEdit(field.typed(TextFieldValue("well, @Ann, @here"))))
        advanceUntilIdle()

        assertEquals("well, <@$annId>, <!here>", api.updates.single().body)
        assertNull(model.editing.value)
    }

    @Test
    fun aSaveThatWasLostAndConfirmedByEventStillMatches() = runTest {
        val model = opened()
        model.startEdit(model.items.value!!.single())
        api.changeFailure = {
            api.server[0] = api.server[0].copy(body = api.updates.last().body, version = 2)
            IOException("timeout")
        }

        model.saveEdit(model.editing.value!!.field().typed(TextFieldValue("@Ann, @here!")))
        advanceUntilIdle()
        assertEquals(EditProblem.OFFLINE, model.editing.value?.problem)
        messages.applyLive(api.server[0])
        advanceUntilIdle()

        assertNull("the server has that very text", model.editing.value)
    }

    @Test
    fun theEditComesBackAfterTheProcessWithItsPicksAndCaret() = runTest {
        val model = opened()
        model.startEdit(model.items.value!!.single())
        val field = model.editing.value!!.field().typed(TextFieldValue("@Ann, more", TextRange(3)))
        val writings = messages.writings(channel)
        model.setEditText(field)
        assertTrue(messages.writings(channel) > writings)
        val typed = messages.writings(channel)
        model.setEditText(field.typed(field.value.copy(selection = TextRange(5))))
        assertEquals("a caret that moved writes nothing", typed, messages.writings(channel))
        model.setEditText(model.editing.value!!.field().copy(picks = emptyList()))
        assertEquals("who is meant does", typed + 1, messages.writings(channel))
        model.setEditText(field.typed(field.value.copy(selection = TextRange(5))))

        val restored = opened().editing.value!!
        assertEquals("<@$annId>, more", restored.body)
        assertEquals(TextRange(5), restored.field().value.selection)
    }

    // Whom an `@` offers.

    @Test
    fun theReaderIsNotOffered() = runTest {
        row(ConversationKind.CHANNEL)
        channelsApi.members = { listOf("Ann", "Me") }
        users.user.value = CurrentUserEntity(idOf("user:Me").toString().uppercase(), "me@example.com", "Me", true, null, "UTC")
        val found = asked(opened())!!

        assertEquals(listOf("Ann"), found.people.map { it.name })
        assertTrue(found.offersHere)
    }

    @Test
    fun noHereInADirectMessage() = runTest {
        row(ConversationKind.DIRECT)
        channelsApi.byId = { channelDetails(type = "DM").copy(directMessagePeer = peer("Ann")) }

        val found = asked(opened())!!

        assertEquals(listOf("Ann"), found.people.map { it.name })
        assertFalse(found.offersHere)
        assertTrue(channelsApi.membersRead.isEmpty())
    }

    @Test
    fun aGroupOffersWhoeverIsStillThere() = runTest {
        row(ConversationKind.GROUP)
        channelsApi.byId = { channelDetails(type = "GROUP").copy(groupParticipants = listOf(peer("Ann"), peer("Gone", active = false))) }

        val found = asked(opened())!!

        assertEquals(listOf("Ann"), found.people.map { it.name })
        assertTrue(found.offersHere)
    }

    /** Opened from a notification, before the list knows what it is. */
    @Test
    fun aChannelTheListDoesNotKnowIsAskedForItsType() = runTest {
        assertEquals(listOf("Ann", "Bob"), asked(opened())!!.people.map { it.name })
    }

    @Test
    fun aRefusedRosterShowsNoList() = runTest {
        row(ConversationKind.CHANNEL)
        val model = opened()
        assertNotNull(asked(model))
        for (code in listOf(403, 404)) {
            channelsApi.members = { throw httpError(code) }
            elapsed += MentionRoster.FRESH_MS
            assertNull("$code", asked(model))
            assertNull(model.notice.value)
        }
    }

    @Test
    fun aFailureKeepsTheLastListAndTheNextAtAsksAgain() = runTest {
        row(ConversationKind.CHANNEL)
        val model = opened()
        asked(model)
        asked(model)
        assertEquals("fresh for a minute", 1, channelsApi.membersRead.size)

        elapsed += MentionRoster.FRESH_MS
        channelsApi.members = { throw IOException("offline") }
        assertEquals(2, asked(model)?.people?.size)
        channelsApi.members = { listOf("Ann") }
        assertEquals(1, asked(model)?.people?.size)
        assertEquals(3, channelsApi.membersRead.size)
    }

    @Test
    fun aLateRosterOfThePreviousAccountIsDropped() = runTest {
        row(ConversationKind.CHANNEL)
        val model = opened()
        val answer = CompletableDeferred<Unit>()
        channelsApi.members = { answer.await(); listOf("Ann") }
        asked(model)

        tokens.save(null)
        tokens.save(Tokens("next", "next"))
        tokens.noteUser("next")
        advanceUntilIdle()
        answer.complete(Unit)
        advanceUntilIdle()

        assertNull(model.mentionable.value)
    }

    @Test
    fun theNextAccountDoesNotSeeTheListOfTheLastOne() = runTest {
        row(ConversationKind.CHANNEL)
        val model = opened()
        assertNotNull(asked(model))

        tokens.save(null)
        tokens.save(Tokens("next", "next"))
        tokens.noteUser("next")
        advanceUntilIdle()

        assertNull(model.mentionable.value)
    }

    @Test
    fun anotherChannelHasItsOwnList() = runTest {
        row(ConversationKind.CHANNEL)
        val model = opened()
        assertNotNull(asked(model))

        model.open(idOf("another").toString())

        advanceUntilIdle()
        assertNull(model.mentionable.value)
    }

    // A lost channel: nobody of it is offered until a new read succeeds.

    /** Each way a loss is heard of, alone. */
    private val losses: Map<String, suspend () -> Unit> = mapOf(
        "it left the list" to { conversationDao.rows.value = emptyList() },
        "its messages were removed" to { messages.removeChannels(listOf(channel)) },
        "it was removed" to { access.noteRemoved(channel.uppercase()) },
        "a request was refused" to { access.noteRefused(channel.uppercase()) },
    )

    @Test
    fun aLossTakesTheListAwayUntilAReadSucceeds() = runTest {
        for ((loss, happen) in losses) {
            conversationDao.rows.value = emptyList()
            row(ConversationKind.CHANNEL)
            channelsApi.members = { listOf("Ann", "Bob") }
            val model = opened()
            assertNotNull(loss, asked(model))

            happen()
            advanceUntilIdle()
            assertNull(loss, model.mentionable.value)
            channelsApi.members = { throw IOException("offline") }
            channelsApi.byId = { throw IOException("offline") }
            assertNull("$loss, the read fails", asked(model))
            channelsApi.byId = { channelDetails() }
            channelsApi.members = { throw httpError(404) }
            assertNull("$loss, refused", asked(model))

            // Back at once: no minute to wait for.
            channelsApi.members = { listOf("Ann") }
            assertEquals(loss, listOf("Ann"), asked(model)?.people?.map { it.name })
        }
    }

    /** Opened from a notification: no list has had it. */
    @Test
    fun aLossOfAChannelThatWasNeverListedTakesTheListAway() = runTest {
        for ((loss, happen) in losses - "it left the list") {
            val model = opened()
            assertNotNull(loss, asked(model))
            happen()
            advanceUntilIdle()
            assertNull(loss, model.mentionable.value)
        }
    }

    @Test
    fun anAnswerAskedForBeforeALossDoesNotFillTheList() = runTest {
        for ((loss, happen) in losses) {
            conversationDao.rows.value = emptyList()
            row(ConversationKind.CHANNEL)
            val model = opened()
            val answer = CompletableDeferred<Unit>()
            channelsApi.members = { answer.await(); listOf("Ann") }
            asked(model)

            happen()
            advanceUntilIdle()
            answer.complete(Unit)
            advanceUntilIdle()

            assertNull(loss, model.mentionable.value)
        }
    }

    @Test
    fun theLossOfAnotherChannelChangesNothing() = runTest {
        row(ConversationKind.CHANNEL)
        val model = opened()
        assertNotNull(asked(model))

        access.noteRefused(idOf("another").toString())
        messages.removeChannels(listOf(idOf("another").toString()))
        advanceUntilIdle()

        assertNotNull(model.mentionable.value)
    }

    // The size of the saved state.

    private fun FeedViewModel.edit(text: String) {
        if (editing.value == null) startEdit(items.value!!.single())
        setEditText(text)
    }

    private fun SavedStateHandle.hasEdit() = get<String>(FeedViewModel.SAVED_EDIT) != null

    @Test
    fun aHugeEditStaysInMemoryOnlyAndIsSavedOnceItFits() = runTest {
        val model = opened()
        val huge = "x".repeat(SavedTexts.MAX_LENGTH)
        model.composer(channel).set(ComposerText(huge))
        model.edit("short")
        assertTrue("a draft takes no room there", savedState.hasEdit())

        model.edit(huge)
        assertFalse(savedState.hasEdit())
        assertEquals(huge, model.editing.value?.text)

        model.edit("short")
        assertTrue(savedState.hasEdit())
    }

    /** Each channel has a view model of its own, and one saved state is made of all. */
    @Test
    fun theEditsOfAllChannelsShareTheRoomAndTheNewestComeFirst() = runTest {
        val large = "x".repeat(SavedTexts.MAX_LENGTH / 2)
        val states = List(3) { SavedStateHandle() }
        val models = states.map { opened(it) }
        fun saved() = states.map { it.hasEdit() }

        models[0].edit(large)
        models[1].edit(large)
        assertEquals("the newest", listOf(false, true, false), saved())
        models[2].edit("short")
        assertEquals(listOf(false, true, true), saved())
        assertEquals(large, models[0].editing.value?.text)

        models[0].edit(large + "!")
        assertEquals("changed last", listOf(true, false, true), saved())
        models[1].edit(large + "!")
        assertEquals(listOf(false, true, true), saved())

        models[1].cancelEdit()
        assertEquals("room again", listOf(true, false, true), saved())

        // After the process: a restored edit takes its room too.
        val next = SavedTexts()
        val restored = opened(states[0], next)
        opened(SavedStateHandle(), next).edit(large)
        assertFalse(states[0].hasEdit())
        assertEquals(large + "!", restored.editing.value?.text)
    }

    @Test
    fun aClearedFeedGivesItsRoomBack() = runTest {
        val large = "x".repeat(SavedTexts.MAX_LENGTH / 2)
        val other = SavedStateHandle()
        opened(other).edit(large)
        val store = ViewModelStore()
        opened().also { store.put("feed", it) }.edit(large)
        assertFalse(other.hasEdit())

        store.clear()

        assertTrue(other.hasEdit())
    }

    @Test
    fun aMovedCaretIsSavedButMakesNoTextNewer() = runTest {
        val large = "x".repeat(SavedTexts.MAX_LENGTH / 2)
        val other = SavedStateHandle()
        val model = opened()
        val newer = opened(other)
        model.edit(large)
        newer.edit(large)
        fun saved() = listOf(savedState.hasEdit(), other.hasEdit())
        assertEquals(listOf(false, true), saved())

        model.setEditText(model.editing.value!!.field().let { it.typed(it.value.copy(selection = TextRange(3))) })
        assertEquals("the other was written later", listOf(false, true), saved())
        model.setEditText(ComposerText(large, ann))
        assertEquals("who is meant is a change", listOf(true, false), saved())
    }
}
