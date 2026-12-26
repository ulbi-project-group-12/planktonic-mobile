package app.mobile

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MentionPeople
import app.mobile.chats.MentionPick
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.EditProblem
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.feed.MentionRoster
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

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
    private val conversations = ConversationRepository(
        conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
    )
    private val savedState = SavedStateHandle()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun TestScope.opened(saved: SavedStateHandle = savedState): FeedViewModel {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        workspaces.refresh()
        val model = FeedViewModel(
            messages, workspaces, FakeRealtime(), conversations, tokens, clock,
            // Not the default one: its threads would outlive the test.
            applicationScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), savedState = saved,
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
    fun theDraftComesBackAfterTheProcessWithItsPicksAndCaret() = runTest {
        val field = ComposerText(TextFieldValue("@Ann draft", TextRange(2, 4)), ann)
        opened().composer(channel).set(field)

        assertEquals(field, opened().composer(channel).draft)
    }

    /** The saved state may outlive a sign-out during which no view model was there to see it. */
    @Test
    fun theDraftOfThePreviousSignInIsNotRestored() = runTest {
        opened().composer(channel).set(ComposerText("private"))
        val left = SavedStateHandle(mapOf(FeedViewModel.SAVED_DRAFTS to savedState.get<String>(FeedViewModel.SAVED_DRAFTS)))
        assertNotNull(left.get<String>(FeedViewModel.SAVED_DRAFTS))
        tokens.save(null)
        tokens.save(Tokens("next", "next"))
        tokens.noteUser("next")

        assertEquals("", opened(left).draftOf(channel))
        assertNull(left.get<String>(FeedViewModel.SAVED_DRAFTS))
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
        assertNull(savedState.get<String>(FeedViewModel.SAVED_DRAFTS))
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
}
