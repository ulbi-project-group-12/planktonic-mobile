package app.mobile

import app.mobile.chats.ChannelAsk
import kotlinx.coroutines.flow.first
import app.mobile.ui.feed.EditProblem
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.infrastructure.Serializer
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelClosure
import app.mobile.chats.GroupMembership
import app.mobile.chats.LeaveResult
import app.mobile.chats.LostText
import app.mobile.chats.LostTexts
import app.mobile.data.Clock
import app.mobile.data.local.MemberEntity
import app.mobile.ui.chats.ChannelInfoViewModel
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.FeedViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.OffsetDateTime
import kotlin.coroutines.EmptyCoroutineContext

/** What the user has just sent into a channel they are out of is deleted with it (UL-889), but not without a word (UL-1055). */
@OptIn(ExperimentalCoroutinesApi::class)
class LostTextsTest {
    private class Feed(val world: SavedWorld, val model: FeedViewModel) {
        val lost: List<LostText> get() = model.lostTexts.value.orEmpty()
        val unsent get() = world.messageDao.messages.value.filter { it.id == null }.map { it.body }

        /** The server has dropped the reader, and no event came. */
        fun drop() {
            world.api.listFailure = ::noChannel
            world.api.accessAnswer = { noChannel() }
            world.api.createFailure = { noChannel() }
            world.channelsApi.channels = { emptyList() }
        }

        suspend fun send(text: String) {
            world.messages.send(world.channel, text)
            world.messages.drain(world.channel)
            settle()
        }

        suspend fun removed() {
            world.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", JsonArray(listOf(JsonPrimitive(world.channel)))) })
            settle()
        }

        fun settle() = world.later(100)
    }

    private fun feedTest(test: suspend Feed.() -> Unit) {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            runTest {
                val world = SavedWorld(this, backgroundScope, 4)
                world.api.server += serverMessage(5, author = ME, body = "mine")
                world.listChannel()
                world.workspaceApi.projects = { listOf(project("CORE")) }
                world.channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
                world.workspaces.refresh()
                world.connect()
                val model = FeedViewModel(
                    world.messages, world.workspaces, FakeRealtime(onState = world.messages::noteConnection), world.conversations, world.tokens, Clock { 1L }, saved = world.saved,
                )
                try {
                    model.open(world.channel, "visit")
                    model.noteShown()
                    backgroundScope.launch { model.items.collect {} }
                    backgroundScope.launch { model.lostTexts.collect {} }
                    world.later(5_000)
                    Feed(world, model).test()
                } finally {
                    model.viewModelScope.cancel()
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aTextSentIntoALostChannelIsTold() = feedTest {
        world.messageDao.members.value = listOf(MemberEntity("team", "$ADA", "Ada Lovelace"))
        drop()
        send("ask <@$ADA> first")
        assertTrue("it is deleted all the same", unsent.isEmpty())
        assertTrue(model.closure.value != ChannelClosure.OPEN)
        assertEquals("as it was typed", listOf("ask @Ada Lovelace first"), lost.map { it.text })
        model.closeLost(lost.map { it.key })
        assertEquals(emptyList<LostText>(), lost)
    }

    /** The event may come before the answer to the message, or after it. */
    @Test
    fun anEventTellsItToo() = feedTest {
        world.api.createFailure = { IOException("offline") }
        send("my text")
        assertEquals(listOf("my text"), unsent)
        assertTrue(lost.isEmpty())
        removed()
        assertTrue(unsent.isEmpty())
        assertEquals(listOf("my text"), lost.map { it.text })
    }

    @Test
    fun aRetryIsAPressToo() = feedTest {
        world.api.createFailure = { httpError(400) }
        send("my text")
        val message = world.messageDao.messages.value.single { it.id == null }
        world.messages.retry(message.authorId, restart(message))
        removed()
        assertEquals(listOf("my text"), lost.map { it.text })
    }

    /** What an earlier process left was pressed there: nobody else would say that it is gone (UL-1103). */
    @Test
    fun anOldUnsentMessageIsTold() = feedTest {
        world.api.createFailure = { httpError(400) }
        send("old")
        restart(world.messageDao.messages.value.single { it.id == null })
        removed()
        assertTrue(unsent.isEmpty())
        assertEquals(listOf("old"), lost.map { it.text })
    }

    /** The same row under a key that this process has not seen. */
    private fun Feed.restart(message: app.mobile.data.local.MessageEntity): String {
        val old = message.copy(clientMsgId = idOf("old").toString())
        world.messageDao.messages.value = world.messageDao.messages.value - message + old
        return old.clientMsgId
    }

    @Test
    fun whatTheServerHasAfterAllIsNotTold() = feedTest {
        val answer = CompletableDeferred<Unit>()
        world.api.beforeAnswer = { answer.await() }
        world.messages.send(world.channel, "on its way")
        world.scope.launch { world.messages.drain(world.channel) }
        settle()
        drop()
        removed()
        assertEquals(listOf(true), lost.map { it.mayBeSent })
        answer.complete(Unit)
        settle()
        assertEquals(emptyList<LostText>(), lost)
    }

    private suspend fun Feed.leave() = GroupMembership(
        SessionApi(world.channelsApi), SessionApi(world.channelsApi), world.sync, world.messages, world.tokens.signIns, EmptyCoroutineContext,
    ).leave("team", world.channel).also { world.later(20_000) }

    /** The leave's own event may come before its 204, or after it. */
    @Test
    fun anOwnLeaveTellsNothingWhicheverComesFirst() {
        for (eventFirst in listOf(true, false)) feedTest {
            world.api.createFailure = { IOException("offline") }
            send("my text")
            world.channelsApi.leave = {
                drop()
                if (eventFirst) removed()
                assertEquals("not known yet", emptyList<LostText>(), lost)
            }
            world.channelsApi.byId = { throw noChannel() }
            leave()
            if (!eventFirst) removed()
            assertTrue(unsent.isEmpty())
            assertEquals("event first: $eventFirst", emptyList<LostText>(), world.messages.lostTexts.all.value)
            world.departed.closed(world.departed.ids.value)
            // Invited again: what goes now is a loss.
            world.api.listFailure = null
            world.api.accessAnswer = { null }
            world.channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
            world.workspaces.refresh()
            world.conversations.refresh("team")
            world.connect()
            world.api.createFailure = { IOException("offline") }
            send("later")
            assertEquals(listOf("later"), unsent)
            removed()
            assertEquals("event first: $eventFirst", listOf("later"), world.messages.lostTexts.all.value.map { it.text })
        }
    }

    /** Written while the request is out: the 204 takes it too, and says nothing of it. The leave's own event may come at any time, or never. */
    @Test
    fun whatIsSentWhileTheLeaveIsOutIsTold() {
        for (event in listOf("before the text", "before the 204", "after the 204", "never")) for (isEdit in if (event == "before the text") listOf(false) else listOf(false, true)) feedTest {
            world.api.createFailure = { IOException("offline") }
            world.api.changeFailure = { IOException("reset") }
            send("before the leave")
            world.channelsApi.leave = {
                if (event == "before the text") removed()
                if (isEdit) {
                    model.startEdit(model.items.value!!.first { it.canEdit })
                    assertTrue(model.saveEdit(ComposerText("during it")))
                    settle()
                } else {
                    send("during it")
                }
                drop()
                if (event == "before the 204") removed()
            }
            world.channelsApi.byId = { throw noChannel() }
            assertEquals(LeaveResult.LEFT, leave())
            if (event == "after the 204") removed()
            assertEquals(null, model.editing.value)
            assertTrue(unsent.isEmpty())
            assertEquals("event $event, edit: $isEdit", listOf("during it"), world.messages.lostTexts.all.value.map { it.text })
        }
    }

    /** Its event may also come after the 204, while the rows are still there. */
    @Test
    fun whatGoesAfterTheAnswerIsPartOfTheLeave() {
        val lost = LostTexts()
        lost.press("before")
        lost.noteLeave("$CHANNEL")
        lost.noteLeaveAnswer("$CHANNEL", isLeft = true)
        lost.add(listOf(text("before")))
        assertEquals(emptyList<LostText>(), lost.all.value)
        // Nor by a later leave that is not taken.
        lost.noteLeave("$CHANNEL")
        lost.noteLeaveAnswer("$CHANNEL", isLeft = false)
        assertEquals(emptyList<LostText>(), lost.all.value)
        lost.press("later")
        lost.add(listOf(text("later")))
        assertEquals(listOf("later"), lost.all.value.map { it.key })
    }

    private fun text(key: String, isEdit: Boolean = false) = LostText(key, "$CHANNEL", rootId = null, signIn = 1, key, isEdit = isEdit)

    /** The user was added again and wrote before the answer to the leave came: only what was there before goes with it. */
    @Test
    fun whatIsWrittenDuringALeaveIsNoPartOfIt() {
        for (isLeft in listOf(true, false)) for (isLostFirst in listOf(true, false)) {
            val lost = LostTexts()
            lost.press("before")
            lost.noteLeave("$CHANNEL")
            lost.press("after")
            if (isLostFirst) lost.add(listOf(text("before"), text("after")))
            if (isLostFirst) assertEquals(listOf("after"), lost.all.value.map { it.key })
            lost.noteLeaveAnswer("$CHANNEL", isLeft)
            if (!isLostFirst) lost.add(listOf(text("before"), text("after")))
            assertEquals("204: $isLeft, lost first: $isLostFirst", if (isLeft) listOf("after") else listOf("before", "after"), lost.all.value.map { it.key })
        }
    }

    /** Whenever the server's copy comes, and only by that very text. */
    @Test
    fun anEditIsClosedByItsOwnTextOnly() {
        val key = LostTexts.editKey("$ME", "m")
        for (isHeardFirst in listOf(true, false)) for (heard in listOf("A", "B")) {
            val lost = LostTexts()
            lost.press(key, LostText.Save("B", "B", version = 1))
            if (isHeardFirst) lost.hear("$ME", "m", heard, version = 2)
            lost.add(listOf(text(key, isEdit = true)))
            if (!isHeardFirst) lost.hear("$ME", "m", heard, version = 2)
            assertEquals("heard first: $isHeardFirst, $heard", if (heard == "A") 1 else 0, lost.all.value.size)
        }
    }

    /** The copy is heard from an event, and the answer to the save never comes. */
    @Test
    fun anEditHeardOfBeforeTheLossIsNotTold() = feedTest {
        val gate = CompletableDeferred<Unit>()
        world.api.changeFailure = { gate.await(); IOException("reset") }
        model.startEdit(model.items.value!!.first { it.canEdit })
        assertTrue(model.saveEdit(ComposerText("new words")))
        settle()
        world.messages.entityFromWire(world.api.server.last().copy(body = "new words", version = 2))
        drop()
        removed()
        world.later(20_000)
        assertEquals(ChannelClosure.LOST, model.closure.value)
        assertTrue(model.editing.value!!.saving)
        assertEquals(emptyList<LostText>(), lost)
        gate.complete(Unit)
        world.later(1_000)
        assertEquals(emptyList<LostText>(), world.messages.lostTexts.all.value)
    }

    /** The message was deleted by somebody: a problem of the editor, but no Save. */
    @Test
    fun aTypedEditOfADeletedMessageIsNotTold() = feedTest {
        // A save of an earlier edit is no save of this one.
        world.api.changeFailure = { httpError(400) }
        model.startEdit(model.items.value!!.first { it.canEdit })
        model.saveEdit(ComposerText("refused"))
        settle()
        model.cancelEdit()
        model.startEdit(model.items.value!!.first { it.canEdit })
        model.setEditText(ComposerText("half"))
        world.sync.onEvent("message:deleted", buildJsonObject { put("message", Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), world.api.server.last().copy(deletedAt = OffsetDateTime.now(), version = 2, body = ""))) })
        settle()
        assertEquals(EditProblem.GONE, model.editing.value?.problem)
        drop()
        removed()
        world.later(20_000)
        assertEquals(ChannelClosure.LOST, model.closure.value)
        assertEquals(emptyList<LostText>(), lost)
    }

    /** Told is the text that Save was pressed on, and only until the server has it; what was typed after it was never saved. */
    @Test
    fun whatWasTypedAfterTheSaveIsNotTold() = feedTest {
        val gate = CompletableDeferred<Unit>()
        model.startEdit(model.items.value!!.first { it.canEdit })
        world.api.changeFailure = { gate.await(); null }
        assertTrue(model.saveEdit(ComposerText("first")))
        model.setEditText(ComposerText("first and second"))
        drop()
        removed()
        world.later(20_000)
        assertEquals(listOf("first" to true), lost.map { it.text to it.mayBeSent })
        gate.complete(Unit)
        world.later(20_000)
        assertEquals("first", world.api.server.last().body)
        assertEquals(emptyList<String>(), lost.map { it.text })
    }

    /** Emptied after the save, the field is no word about it. What was never saved is not told, blank or not. */
    @Test
    fun aSavedTextIsToldAlsoWhenTheFieldIsEmpty() {
        for (isSaved in listOf(true, false)) feedTest {
            world.api.changeFailure = { IOException("reset") }
            model.startEdit(model.items.value!!.first { it.canEdit })
            if (isSaved) assertTrue(model.saveEdit(ComposerText("first")))
            settle()
            model.setEditText(ComposerText(""))
            drop()
            removed()
            world.later(20_000)
            assertEquals("saved: $isSaved", if (isSaved) listOf("first") else emptyList(), lost.map { it.text })
        }
    }

    /** The first request is out when the channel goes, and the server's clear no comes after that. */
    @Test
    fun aRefusalAfterTheLossSaysThatItWasNotSent() {
        for (isEdit in listOf(false, true)) for (state in listOf("told", "closed", "held")) for (error in listOf(httpError(400), IOException("reset"))) feedTest {
            val gate = CompletableDeferred<Unit>()
            val lateNo: suspend () -> Exception? = { gate.await(); error }
            world.messageDao.members.value = listOf(MemberEntity("team", "$ADA", "Ada Lovelace"))
            if (isEdit) {
                world.api.changeFailure = lateNo
                model.startEdit(model.items.value!!.first { it.canEdit })
                assertTrue(model.saveEdit(ComposerText("late")))
            } else {
                world.api.createFailure = { lateNo() }
                world.messages.send(world.channel, "late")
                world.scope.launch { world.messages.drain(world.channel) }
            }
            settle()
            world.api.listFailure = ::noChannel
            world.api.accessAnswer = { noChannel() }
            world.channelsApi.channels = { emptyList() }
            if (state == "held") world.messages.lostTexts.noteLeave(world.channel)
            removed()
            world.later(20_000)
            val all = world.messages.lostTexts.all
            if (state != "held") assertEquals(listOf("late" to true), all.value.map { it.text to it.mayBeSent })
            if (state == "closed") model.closeLost(all.value.map { it.key })
            gate.complete(Unit)
            world.later(1_000)
            if (state == "held") {
                assertEquals("it waits for the answer to the leave", emptyList<LostText>(), all.value)
                world.messages.lostTexts.noteLeaveAnswer(world.channel, isLeft = false)
            }
            val told = if (state == "closed") emptyList() else listOf("late" to (error is IOException))
            assertEquals("edit: $isEdit, $state, $error", told, all.value.map { it.text to it.mayBeSent })
        }
    }

    /** An earlier try of the same text had no answer: a clear no to a later one says nothing of that. */
    @Test
    fun aRefusalSaysNothingOfAnEarlierTry() {
        for (isEdit in listOf(false, true)) feedTest {
            val gate = CompletableDeferred<Unit>()
            var tries = 0
            val answers: suspend () -> Exception? = { if (tries++ == 0) IOException("reset") else { gate.await(); httpError(400) } }
            if (isEdit) {
                world.api.changeFailure = answers
                model.startEdit(model.items.value!!.first { it.canEdit })
                assertTrue(model.saveEdit(ComposerText("late")))
                settle()
                assertTrue(model.saveEdit(ComposerText("late")))
            } else {
                world.api.createFailure = { answers() }
                world.messages.send(world.channel, "late")
                world.messages.drain(world.channel)
                world.scope.launch { world.messages.drain(world.channel) }
            }
            settle()
            assertEquals(2, tries)
            world.api.listFailure = ::noChannel
            world.api.accessAnswer = { noChannel() }
            world.channelsApi.channels = { emptyList() }
            removed()
            world.later(20_000)
            gate.complete(Unit)
            world.later(1_000)
            assertEquals("edit: $isEdit", listOf("late" to true), world.messages.lostTexts.all.value.map { it.text to it.mayBeSent })
        }
    }

    /** The user came back and saved again before the no to the save of before arrived. */
    @Test
    fun aRefusalSaysNothingOfALaterSave() {
        val key = LostTexts.editKey("$ME", "m")
        for (isLostFirst in listOf(true, false)) {
            val lost = LostTexts()
            lost.press(key, LostText.Save("A", "A", version = 1))
            lost.press(key, LostText.Save("B", "B", version = 1))
            if (isLostFirst) lost.add(listOf(text(key, isEdit = true)))
            lost.refuse(key, LostText.Save("A", "A", version = 1))
            if (!isLostFirst) lost.add(listOf(text(key, isEdit = true)))
            assertEquals(listOf("B" to true), lost.all.value.map { it.text to it.mayBeSent })
        }
    }

    /** The no comes while Room is asked for the names in the text. */
    @Test
    fun aRefusalWhileTheWordIsPutTogetherCounts() = feedTest {
        val gate = CompletableDeferred<Unit>()
        world.api.createFailure = { gate.await(); httpError(400) }
        world.messages.send(world.channel, "ask <@$ADA>")
        world.scope.launch { world.messages.drain(world.channel) }
        settle()
        world.messageDao.onMembersOf = { gate.complete(Unit); delay(1_000) }
        drop()
        removed()
        world.later(5_000)
        assertEquals(listOf(false), world.messages.lostTexts.all.value.map { it.mayBeSent })
    }

    /** The user has seen a newer text and saves the older one again: a page of before is no word that the server has that. */
    @Test
    fun aPageFromBeforeTheSaveDoesNotCloseIt() = feedTest {
        world.api.server[world.api.server.lastIndex] = world.api.server.last().copy(body = "newer", version = 2)
        val old = world.api.server.last().copy(body = "mine", version = 1)
        world.messages.refreshLatest(world.channel)
        settle()
        world.api.changeFailure = { IOException("reset") }
        model.startEdit(model.items.value!!.first { it.canEdit })
        assertTrue(model.saveEdit(ComposerText("mine")))
        settle()
        world.messages.entityFromWire(old)
        drop()
        removed()
        world.later(20_000)
        assertEquals(listOf("mine"), lost.map { it.text })
        world.messages.entityFromWire(old)
        assertEquals(1, world.messages.lostTexts.all.value.size)
        world.messages.entityFromWire(old.copy(version = 3))
        assertEquals(0, world.messages.lostTexts.all.value.size)
    }

    /** A screen that was away through the change of the account: its first frame. */
    @Test
    fun theFirstLookOfTheNextAccountShowsNothingOfTheLast() = feedTest {
        world.api.createFailure = { IOException("offline") }
        send("my text")
        val idle = FeedViewModel(
            world.messages, world.workspaces, FakeRealtime(onState = world.messages::noteConnection), world.conversations, world.tokens, Clock { 1L },
        )
        try {
            idle.open(world.channel, "visit")
            val screen = world.scope.launch {
                launch { idle.lostTexts.collect {} }
                launch { idle.keepsText.collect {} }
            }
            settle()
            assertEquals(true, idle.keepsText.value)
            drop()
            removed()
            assertEquals(listOf("my text"), idle.lostTexts.value?.map { it.text })
            screen.cancel()
            world.later(60_000)
            world.signOut()
            assertEquals(null, idle.lostTexts.value)
            world.signIn("next")
            assertEquals(null, idle.lostTexts.value)
            assertEquals(null, idle.keepsText.value)
            assertEquals(emptyList<LostText>(), idle.lostTexts.first().orEmpty())
        } finally {
            idle.viewModelScope.cancel()
        }
    }

    /** Without a 204 the event was no sign of the leave. */
    @Test
    fun aLeaveThatWasNotTakenTellsTheLoss() {
        for (eventFirst in listOf(true, false)) for (answer in listOf(noChannel(), IOException("reset"))) feedTest {
            world.api.createFailure = { IOException("offline") }
            send("my text")
            world.channelsApi.leave = {
                drop()
                if (eventFirst) removed()
                assertEquals(emptyList<LostText>(), lost)
                throw answer
            }
            world.channelsApi.byId = { throw noChannel() }
            leave()
            if (!eventFirst) removed()
            assertTrue(unsent.isEmpty())
            assertEquals("event first: $eventFirst, $answer", listOf("my text"), world.messages.lostTexts.all.value.map { it.text })
        }
    }

    /** A 204, but the group is read as "in" at once: the leave has failed, and what goes later is a loss of its own. */
    @Test
    fun aLeaveThatEndsInTheGroupIsNoPartOfALaterLoss() = feedTest {
        world.api.createFailure = { IOException("offline") }
        send("my text")
        world.channelsApi.leave = { world.conversations.refresh("team") }
        world.channelsApi.byId = { channelDetails(id = it) }
        assertEquals(LeaveResult.FAILED, leave())
        assertEquals(listOf("my text"), unsent)
        drop()
        removed()
        assertTrue(unsent.isEmpty())
        assertEquals(listOf("my text"), world.messages.lostTexts.all.value.map { it.text })
    }

    /** After the 204 a list has the group again and nobody can say more; the background question then says "in". */
    @Test
    fun aLeaveThatTheLoopFindsToBeInTheGroupIsNoPartOfALaterLoss() = feedTest {
        world.api.createFailure = { IOException("offline") }
        send("my text")
        world.channelsApi.leave = { world.conversations.refresh("team") }
        world.channelsApi.byId = { throw IOException("offline") }
        assertEquals(LeaveResult.FAILED, leave())
        world.connect()
        world.later(20_000)
        assertEquals(listOf("my text"), unsent)
        drop()
        removed()
        assertTrue(unsent.isEmpty())
        assertEquals(listOf("my text"), world.messages.lostTexts.all.value.map { it.text })
    }

    /** The answer of a leave that is not a 204 closes the chat and its editor: the word stays, as that of a message does. */
    @Test
    fun aLeaveWithoutA204TakesNoWordOfAnEdit() {
        for (isTold in listOf(true, false)) feedTest {
            world.api.createFailure = { IOException("offline") }
            send("my text")
            world.api.changeFailure = { IOException("reset") }
            model.startEdit(model.items.value!!.first { it.canEdit })
            model.saveEdit(ComposerText("new words"))
            settle()
            if (isTold) {
                drop()
                removed()
                world.later(20_000)
                assertEquals(setOf("my text", "new words"), lost.map { it.text }.toSet())
            }
            world.channelsApi.leave = {
                drop()
                throw noChannel()
            }
            world.channelsApi.byId = { throw noChannel() }
            leave()
            assertEquals("the editor closes", null, model.editing.value)
            assertEquals("told before: $isTold", listOf("my text", "new words"), world.messages.lostTexts.all.value.map { it.text }.sorted())
        }
    }

    /** The user agreed to lose it, saved or not. */
    @Test
    fun aLeaveTellsNoEdit() = feedTest {
        world.api.changeFailure = { IOException("reset") }
        model.startEdit(model.items.value!!.first { it.canEdit })
        model.saveEdit(ComposerText("new words"))
        settle()
        world.channelsApi.leave = { drop() }
        world.channelsApi.byId = { throw noChannel() }
        leave()
        removed()
        assertEquals(null, model.editing.value)
        assertEquals(emptyList<LostText>(), world.messages.lostTexts.all.value)
    }

    /** What was told before the leave stays told. */
    @Test
    fun aLeaveTakesNoEarlierWord() = feedTest {
        world.api.createFailure = { IOException("offline") }
        send("my text")
        removed()
        assertEquals(1, lost.size)
        world.channelsApi.leave = { assertEquals(1, world.messages.lostTexts.all.value.size) }
        world.channelsApi.byId = { throw noChannel() }
        leave()
        assertEquals(1, world.messages.lostTexts.all.value.size)
    }

    /** Only what is known is said: a request without a clear answer may have been taken. */
    @Test
    fun whatMayHaveBeenSentIsToldSo() {
        suspend fun Feed.told() = lost.map { it.text to it.mayBeSent }
        feedTest {
            world.messages.send(world.channel, "never left")
            removed()
            assertEquals(listOf("never left" to false), told())
        }
        feedTest {
            drop()
            send("refused")
            assertEquals(listOf("refused" to false), told())
        }
        feedTest {
            world.api.lostResponse = true
            send("stored")
            drop()
            removed()
            assertEquals(listOf("stored" to true), told())
        }
        feedTest {
            world.api.lostResponse = true
            send("stored")
            // The refusal of the retry says nothing of the first request.
            drop()
            world.messages.drain(world.channel)
            settle()
            assertEquals(listOf("stored" to true), told())
        }
        feedTest {
            world.api.createFailure = { httpError(408) }
            send("no answer")
            removed()
            assertEquals(listOf("no answer" to true), told())
        }
        feedTest {
            world.api.createFailure = { httpError(429) }
            send("limited")
            world.api.lostResponse = true
            world.api.createFailure = null
            world.messages.drain(world.channel)
            settle()
            drop()
            removed()
            assertEquals(listOf("limited" to true), told())
        }
    }

    /** The channel is back, and its page has the message. */
    @Test
    fun theServersCopyClosesTheWord() = feedTest {
        world.api.lostResponse = true
        send("stored")
        world.api.createFailure = { httpError(400) }
        send("refused")
        drop()
        removed()
        assertEquals(listOf("stored", "refused"), lost.map { it.text })
        world.api.listFailure = null
        world.api.accessAnswer = { null }
        world.channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
        world.workspaces.refresh()
        world.connect()
        world.messages.refreshLatest(world.channel)
        world.later(20_000)
        assertEquals(ChannelClosure.OPEN, model.closure.value)
        assertEquals(listOf("refused"), lost.map { it.text })
    }

    /** The copy is heard of while the names of the mentions are asked for: then there is nothing to tell. */
    @Test
    fun aCopyThatComesBeforeTheWordCountsToo() = feedTest {
        world.api.lostResponse = true
        send("stored")
        val row = world.messageDao.messages.value.single { it.id == null }
        val text = LostText(row.clientMsgId, world.channel, rootId = null, signIn = world.tokens.signIns.current!!, "stored", mayBeSent = true)
        world.messages.entityFromWire(world.api.server.last())
        world.messages.tellLost(listOf(text))
        assertEquals(emptyList<LostText>(), lost)
    }

    /** The answer to the save was lost, and the feed is gone: the server's copy tells that it was taken. */
    @Test
    fun theServersCopyOfAnEditClosesItsWord() = feedTest {
        val own = model.items.value!!.first { it.canEdit }
        model.startEdit(own)
        world.api.changeFailure = { IOException("reset") }
        model.saveEdit(ComposerText("new words"))
        settle()
        drop()
        removed()
        world.later(20_000)
        assertEquals(listOf("new words" to true), lost.map { it.text to it.mayBeSent })
        model.viewModelScope.cancel()
        val copy = world.api.server.last()
        world.messages.entityFromWire(copy)
        assertEquals("the old text", 1, world.messages.lostTexts.all.value.size)
        world.messages.entityFromWire(copy.copy(body = "new words", version = 2))
        assertEquals(emptyList<LostText>(), world.messages.lostTexts.all.value)
    }

    /** The server takes the save after the loss is certain, also when the feed is gone by then. */
    @Test
    fun anEditThatIsTakenAfterAllIsNotTold() {
        for (closed in listOf(false, true)) feedTest {
            val gate = CompletableDeferred<Unit>()
            model.startEdit(model.items.value!!.first { it.canEdit })
            world.api.changeFailure = { gate.await(); null }
            assertTrue(model.saveEdit(ComposerText("new words")))
            settle()
            drop()
            removed()
            world.later(20_000)
            assertEquals(ChannelClosure.LOST, model.closure.value)
            assertEquals(listOf("new words" to true), lost.map { it.text to it.mayBeSent })
            if (closed) model.open(idOf("channel:other").toString(), "other")
            gate.complete(Unit)
            world.later(20_000)
            assertEquals("new words", world.api.server.last().body)
            assertEquals("elsewhere: $closed", emptyList<LostText>(), world.messages.lostTexts.all.value)
        }
    }

    @Test
    fun itIsNotForTheNextAccount() = feedTest {
        drop()
        send("my text")
        assertEquals(1, lost.size)
        val texts = lost
        world.signOut()
        assertEquals(emptyList<LostText>(), world.messages.lostTexts.all.value)
        // A removal that ends only now.
        world.messages.tellLost(texts)
        world.signIn("next")
        settle()
        assertEquals(emptyList<LostText>(), lost)
    }

    /** The edit stays in its editor, but once the loss is certain nobody gets back to that. */
    @Test
    fun aSavedEditIsToldOnceTheLossIsCertain() = feedTest {
        val own = model.items.value!!.first { it.canEdit }
        model.startEdit(own)
        drop()
        world.api.changeFailure = { noChannel() }
        assertTrue(model.saveEdit(ComposerText("new words")))
        world.later(5_000)
        assertEquals(ChannelClosure.LOST, model.closure.value)
        assertEquals(listOf("new words" to true), lost.map { it.text to it.isEdit })
        assertFalse("clearly refused", lost.single().mayBeSent)
        val keys = lost.map { it.key }
        model.closeLost(keys)
        // Away and back.
        model.open(idOf("channel:other").toString(), "other")
        world.later(1_000)
        model.open(world.channel, "again")
        world.later(30_000)
        assertEquals(ChannelClosure.LOST, model.closure.value)
        assertEquals("told once", emptyList<LostText>(), lost)
    }

    @Test
    fun anEditThatIsThereAgainIsNotTold() = feedTest {
        model.startEdit(model.items.value!!.first { it.canEdit })
        drop()
        world.api.changeFailure = { noChannel() }
        model.saveEdit(ComposerText("new words"))
        world.later(5_000)
        assertEquals(1, lost.size)
        world.api.listFailure = null
        world.api.accessAnswer = { null }
        world.channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
        world.messages.refreshLatest(world.channel)
        world.later(5_000)
        assertEquals(ChannelClosure.OPEN, model.closure.value)
        assertEquals(emptyList<LostText>(), lost)
        assertEquals("new words", model.editing.value?.text)
    }

    /** "About channel" offers "Try again" for as long as the feed does. */
    @Test
    fun aboutTheChannelKnowsThatTheLossIsCertain() = feedTest {
        val about = ChannelInfoViewModel(
            world.workspaces, GroupMembership(SessionApi(world.channelsApi), SessionApi(world.channelsApi), world.sync, world.messages, world.tokens.signIns, EmptyCoroutineContext),
            world.conversations, world.tokens.signIns, world.messages.closedChannels,
        )
        try {
            about.load(world.channel)
            settle()
            world.messages.noteRefused(world.channel, ChannelAsk.Page)
            assertEquals(true to false, about.state.value.let { it.isRefused to it.isLost })
            drop()
            runCatching { world.messages.refreshLatest(world.channel) }
            world.later(30_000)
            assertEquals(ChannelClosure.LOST, model.closure.value)
            assertEquals(true to true, about.state.value.let { it.isRefused to it.isLost })
        } finally {
            about.viewModelScope.cancel()
        }
    }

    /** Only typed: no Save was pressed. */
    @Test
    fun anOpenEditIsNotTold() = feedTest {
        model.startEdit(model.items.value!!.first { it.canEdit })
        model.setEditText(ComposerText("half"))
        drop()
        runCatching { world.messages.refreshLatest(world.channel) }
        world.later(5_000)
        assertEquals(ChannelClosure.LOST, model.closure.value)
        assertEquals(emptyList<LostText>(), lost)
    }
}
