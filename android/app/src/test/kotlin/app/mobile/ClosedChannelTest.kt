package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.auth.SessionApi
import app.mobile.auth.SignOutNote
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAsk
import app.mobile.chats.ChannelClosure
import app.mobile.chats.ClosedChannels
import app.mobile.chats.MessageRepository
import app.mobile.chats.ReactionLedger
import app.mobile.data.Clock
import app.mobile.ui.feed.FeedViewModel
import java.io.IOException
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A channel that the server refuses shows nothing until a read asked for later works (UL-1055). */
@OptIn(ExperimentalCoroutinesApi::class)
class ClosedChannelTest {
    private class Feed(val world: SavedWorld, val model: FeedViewModel) {
        val api = world.api
        val seqs get() = model.items.value?.map { it.seq }
        val isOpen get() = model.closure.value == ChannelClosure.OPEN && model.items.value != null
        val isClosed get() = model.closure.value != ChannelClosure.OPEN && model.items.value == null
        val questions get() = api.accessQuestions.size

        fun refuses(error: () -> Throwable = ::noChannel) {
            api.listFailure = error
            api.accessAnswer = { error() }
        }

        fun allows() {
            api.listFailure = null
            api.accessAnswer = { null }
        }

        fun settle() = world.later(5_000)

        suspend fun read(): Throwable? = runCatching { world.messages.refreshLatest(world.channel) }.exceptionOrNull().also { world.now() }
    }

    /** Whoever reads the two one after the other may see a refusal in one of them only (UL-1077). */
    @Test
    fun theIdsAndTheirClosingsAreOfOneMoment() {
        val closed = ClosedChannels()
        val ledger = ReactionLedger(closing = closed)
        val end = System.nanoTime() + 300_000_000
        val writer = thread {
            while (System.nanoTime() < end) {
                ledger.refuse("a", ChannelAsk.PINS)
                ledger.take("a", emptyList(), ledger.nextMoment())
            }
        }
        var torn = 0
        while (writer.isAlive) closed.snapshot().let { if (it.ids != it.closings.keys) torn++ }
        writer.join()
        assertEquals(0, torn)
    }

    private fun feedTest(count: Int = 4, at: Long? = null, main: TestDispatcher = UnconfinedTestDispatcher(), test: suspend Feed.() -> Unit) {
        Dispatchers.setMain(main)
        try {
            runTest {
                val world = SavedWorld(this, backgroundScope, count)
                world.listChannel()
                world.workspaceApi.projects = { listOf(project("CORE")) }
                world.channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
                world.workspaces.refresh()
                world.connect()
                val model = FeedViewModel(
                    world.messages, world.workspaces, FakeRealtime(onState = world.messages::noteConnection), world.conversations, world.tokens, Clock { 1L }, saved = world.saved,
                )
                try {
                    val feed = Feed(world, model)
                    model.open(world.channel, "visit", at)
                    model.noteShown()
                    backgroundScope.launch { model.items.collect {} }
                    backgroundScope.launch { model.keepsText.collect {} }
                    feed.settle()
                    assertTrue(feed.isOpen)
                    feed.test()
                } finally {
                    model.viewModelScope.cancel()
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aRefusalHidesAtOnceAndTheNextReadThatWorksShows() {
        for (error in listOf(::noChannel, { httpError(403, """{"code":"channel.forbidden"}""") }, { httpError(404) })) feedTest {
            refuses(error)
            read()
            assertTrue("before any answer of the question", isClosed)
            assertEquals(ChannelClosure.REFUSED, model.closure.value)
            allows()
            world.later(30_000)
            assertTrue(isOpen)
            assertEquals(listOf(1L, 2L, 3L, 4L), seqs?.filterNotNull()?.sorted())
        }
    }

    @Test
    fun whatIsNoWordOnTheChannelHidesNothing() {
        val codes = listOf("message.not_found", "pin.not_found", "auth.required", "impersonation.forbidden", "platform.blocked")
        val errors = codes.flatMap { code -> listOf(403, 404).map { status -> { httpError(status, """{"code":"$code"}""") } } } +
            listOf(429, 500, 503, 408).map { status -> { httpError(status) } } + listOf(403, 404).map { status -> { bareError(status) } } + { IOException("offline") }
        feedTest {
            for (error in errors) {
                refuses(error)
                assertNotNull(read())
                assertTrue("${error()}", isOpen)
            }
        }
    }

    /** The order of asking decides: a page of before the refusal comes late, also one asked for between two refusals. */
    @Test
    fun aPageAskedForBeforeARefusalOpensNothing() = feedTest {
        fun hold(): CompletableDeferred<Unit> {
            val gate = CompletableDeferred<Unit>()
            api.afterList = { gate.await() }
            backgroundRead()
            api.afterList = null
            return gate
        }
        val first = hold()
        // Without a code: that is no certain loss, which would close the channel by itself.
        refuses { httpError(403) }
        read()
        api.listFailure = null
        val between = hold()
        api.listFailure = { httpError(403) }
        read()
        // A refusal of the feed's own next read would close it again at once.
        api.listFailure = { IOException("offline") }
        for (gate in listOf(first, between)) {
            gate.complete(Unit)
            world.now()
            assertTrue(isClosed)
        }
        allows()
        read()
        assertTrue(isOpen)
    }

    private fun Feed.backgroundRead() {
        world.scope.launch { runCatching { world.messages.refreshLatest(world.channel) } }
        world.now()
    }

    /** Nobody knows which answer the server gave last: the refusal closes the channel, and one read asked for from then on opens it (UL-1077). */
    @Test
    fun aRefusalCountsFromWhenItIsHeard() = feedTest {
        val gate = CompletableDeferred<Unit>()
        api.beforeList = { _, _, _ -> gate.await().also { throw noChannel() } }
        backgroundRead()
        api.beforeList = null
        read()
        val question = CompletableDeferred<Unit>()
        api.accessAnswer = { question.await().let { null } }
        gate.complete(Unit)
        world.now()
        assertTrue(isClosed)
        val questions = api.accessQuestions.size
        question.complete(Unit)
        world.now()
        assertTrue(isOpen)
        world.later(60_000)
        assertEquals("one read", questions, api.accessQuestions.size)
    }

    /** One loop with growing pauses, which asks nobody twice at a time. */
    @Test
    fun theLoopAsksWithGrowingPauses() = feedTest {
        refuses { httpError(403) }
        read()
        val start = questions
        val counts = listOf(9_000L, 2_000, 20_000, 40_000, 80_000).map {
            world.later(it)
            questions - start
        }
        assertEquals(listOf(0, 1, 2, 3, 4), counts)
        val lists = api.listArgs.size - questions
        world.later(3_600_000)
        assertTrue("${questions - start}", questions - start <= 12)
        assertEquals("the feed asks nothing itself", lists, api.listArgs.size - questions)
        allows()
        world.later(600_000)
        assertTrue(isOpen)
    }

    /** The time of a 429 is the server's; a press goes out all the same, and only one at a time. */
    @Test
    fun aPressGoesOutDuringTheTimeOfTheServer() = feedTest {
        refuses()
        api.accessAnswer = { httpError(429, """{"retryAfterSeconds":1800}""") }
        read()
        world.later(1_000)
        val asked = questions
        world.later(1_700_000)
        assertEquals("the loop waits", asked, questions)
        assertEquals(ChannelClosure.REFUSED, model.closure.value)
        allows()
        val gate = CompletableDeferred<Unit>()
        api.accessAnswer = { gate.await().let { null } }
        repeat(3) { world.messages.closedChannels.retry(world.channel) }
        world.now()
        assertEquals(asked + 1, questions)
        gate.complete(Unit)
        settle()
        assertTrue(isOpen)
    }

    /** The limit is the user's, whoever hears of it: the loop waits it out too. */
    @Test
    fun theLoopKeepsToTheTimeThatAPressWasTold() {
        for (named in listOf(true, false)) feedTest {
            refuses { httpError(403) }
            read()
            val asked = questions
            api.accessAnswer = { httpError(429, if (named) """{"retryAfterSeconds":1800}""" else "{}") }
            repeat(3) {
                world.messages.closedChannels.retry(world.channel)
                world.now()
            }
            assertEquals("each press goes out", asked + 3, questions)
            allows()
            world.later(if (named) 1_700_000 else 9_000)
            assertEquals(asked + 3, questions)
            assertTrue(isClosed)
            world.later(if (named) 110_000 else 2_000)
            assertTrue("no longer than that", isOpen)
        }
    }

    /** One press is told a long time and the next one a short one. */
    @Test
    fun aShorterLimitEndsNoLongerOne() = feedTest {
        refuses { httpError(403) }
        read()
        val asked = questions
        for (seconds in listOf(1800, 10)) {
            api.accessAnswer = { httpError(429, """{"retryAfterSeconds":$seconds}""") }
            world.messages.closedChannels.retry(world.channel)
            world.later(1_000)
        }
        allows()
        world.later(1_700_000)
        assertEquals("the loop waits", asked + 2, questions)
        world.later(110_000)
        assertTrue("no longer than that", isOpen)
    }

    /** "Try again" of the feed is the same question as everywhere, and its limit is known to all. */
    @Test
    fun theFeedAsksAsTheOthersDo() = feedTest {
        refuses { httpError(403) }
        read()
        val asked = questions
        val pages = api.listArgs.size
        val gate = CompletableDeferred<Unit>()
        api.accessAnswer = { gate.await(); httpError(429, """{"retryAfterSeconds":1800}""") }
        repeat(2) { model.refresh() }
        world.now()
        assertEquals("one at a time", asked + 1, questions)
        assertTrue(model.asking.value)
        gate.complete(Unit)
        world.now()
        assertFalse(model.asking.value)
        allows()
        world.later(1_700_000)
        assertEquals(asked + 1, questions)
        assertEquals("no page of its own", pages, api.listArgs.size - (questions - asked))
        assertTrue(isClosed)
        model.refresh()
        settle()
        assertTrue(isOpen)
    }

    /** The jump was refused: "Try again" goes to its message once the channel is open, and nobody else does. */
    @Test
    fun aRefusedJumpIsRepeatedOnceTheChannelOpens() {
        for (isPressed in listOf(true, false)) feedTest(count = 99) {
            refuses { httpError(403) }
            model.jumpTo(20)
            world.later(1_000)
            assertTrue(isClosed)
            if (isPressed) model.refresh()
            world.now()
            assertTrue(isClosed)
            val jump = model.jumpToken.value
            allows()
            world.later(20_000)
            assertTrue(isOpen)
            assertEquals("pressed: $isPressed", isPressed, model.jumpToken.value != jump && 20L in seqs.orEmpty())
        }
    }

    /** A removal that was noted takes what was written before it: what is newer stays, and nobody but the ledger closes it in the next process. */
    @Test
    fun whatARemovalLeavesBehindKeepsTheChannelClosedInTheNextProcess() {
        for (isAll in listOf(true, false)) feedTest {
            val preferences = FakePreferences()
            val messages = MessageRepository(
                world.messageDao, SessionApi(api), SessionApi(world.workspaceApi), world.users, FakeSendScheduler(), Clock { 1L },
                world.tokens.signIns, closedChannels = ClosedChannels(preferences.file("closed")),
            )
            api.createFailure = { IOException("offline") }
            messages.send(world.channel, "early")
            val early = world.messageDao.messages.value.single { it.id == null }.clientMsgId
            messages.send(world.channel, "late")
            messages.leaveChannel(world.channel, closesChat = { false }) { _, delete -> delete(if (isAll) null else setOf(early)).let { true } }
            assertEquals(if (isAll) emptyList() else listOf("late"), world.messageDao.messages.value.map { it.body })
            assertTrue(world.channel in messages.closedChannels)
            preferences.restart()
            assertEquals("all: $isAll", !isAll, world.channel in ClosedChannels(preferences.file("closed")))
            // Written after the removal: something is there again.
            messages.send(world.channel, "after it")
            preferences.restart()
            assertTrue(world.channel in ClosedChannels(preferences.file("closed")))
        }
    }

    /** Room fails while the feed that opened looks for its rows, and another account signs in. */
    @Test
    fun whatAnOpenedFeedStillLooksForIsNotReadForTheNextAccount() = feedTest(main = StandardTestDispatcher()) {
        refuses { httpError(403) }
        world.remove()
        assertTrue(isClosed)
        allows()
        world.server.readable += CHANNEL
        world.messageDao.beforeSeqs = { throw IOException("disk") }
        read()
        assertEquals(ChannelClosure.OPEN, model.closure.value)
        world.signOut()
        world.signIn("next")
        world.messageDao.beforeSeqs = {}
        val reads = api.listArgs.size
        world.later(60_000)
        assertEquals(reads, api.listArgs.size)
    }

    /** A reader of old messages comes back to the same ones; what waits to be sent is there again. */
    @Test
    fun theWindowAndTheTextAreThereAgain() = feedTest(count = 99, at = 40) {
        assertTrue(40L in seqs.orEmpty())
        val before = seqs?.filterNotNull()
        world.messages.send(world.channel, "unsent")
        settle()
        val jump = model.jumpToken.value
        refuses { httpError(403) }
        read()
        assertTrue(isClosed)
        assertEquals(true, model.keepsText.value)
        allows()
        world.later(10_000)
        assertTrue(isOpen)
        assertEquals("not moved to the end or the message again", jump, model.jumpToken.value)
        assertTrue("$before ${model.items.value?.map { it.seq }}", seqs.orEmpty().containsAll(before.orEmpty()))
        assertTrue(world.messageDao.messages.value.any { it.body == "unsent" })
    }

    /** An event of a removal is certain once a list lacks the channel; until then it can be tried. A read brings it back. */
    @Test
    fun aRemovedChannelIsClosedUntilARead() = feedTest {
        world.channelsApi.channels = { emptyList() }
        refuses()
        world.remove()
        assertTrue(isClosed)
        world.conversations.refresh("team")
        settle()
        assertEquals(ChannelClosure.LOST, model.closure.value)
        allows()
        read()
        assertTrue(isOpen)
    }

    @Test
    fun aNewMessageOfAClosedChannelDoesNotShow() = feedTest {
        refuses { httpError(403) }
        read()
        world.somebodyWrites(5)
        assertTrue(isClosed)
        allows()
        world.later(10_000)
        assertTrue(5L in seqs.orEmpty())
    }

    @Test
    fun theNextAccountIsRefusedNothing() = feedTest {
        refuses()
        read()
        assertTrue(world.channel in world.messages.closedChannels)
        world.signOut()
        assertEquals(emptySet<String>(), world.messages.closedChannels.ids.value)
    }

    /** The end of the sign-in opens the channel to nobody: nothing of it is asked for in the next one. */
    @Test
    fun theNextAccountAsksNothingAboutTheChannelsOfTheLast() = feedTest(main = StandardTestDispatcher()) {
        refuses { httpError(403) }
        read()
        world.now()
        assertTrue(isClosed)
        val behind = mutableListOf<Set<String>>()
        world.scope.launch { world.messages.behind.collect { behind += it } }
        world.now()
        behind.clear()
        val reads = api.listArgs.size
        world.signOut()
        world.signIn("next")
        settle()
        assertEquals(reads, api.listArgs.size)
        assertTrue("$behind", behind.all { it.isEmpty() })
    }

    /** The feed hears of both at once. */
    @Test
    fun aQuickChangeOfTheAccountIsNoReopening() = feedTest(main = StandardTestDispatcher()) {
        refuses { httpError(403) }
        read()
        world.now()
        assertTrue(isClosed)
        val reads = api.listArgs.size
        world.tokens.signIns.change {
            world.messages.onSignOut()
            world.tokens.save(null)
        }
        world.tokens.signIns.change { world.tokens.save(Tokens("next", "next")) }
        settle()
        assertEquals(reads, api.listArgs.size)
    }

    /** Its rows are still in Room while the sign-out puts away what is unsent. */
    @Test
    fun aSignOutOpensTheChannelOnlyAfterItsRowsAreGone() = runTest {
        val tokens = signedInStore()
        val closed = ClosedChannels()
        val seen = mutableListOf<Boolean>()
        val watched = object : FakeMessageDao() {
            override suspend fun keepUnsent(now: Long, notes: Set<SignOutNote>, signIn: String?) {
                seen += "$CHANNEL" in closed
                super.keepUnsent(now, notes, signIn)
            }
        }
        val messages = MessageRepository(watched, SessionApi(FakeMessagesApi()), SessionApi(FakeWorkspaceApi()), FakeCurrentUserDao(), FakeSendScheduler(), Clock { 0L }, tokens.signIns, closedChannels = closed)
        messages.noteRefused("$CHANNEL", ChannelAsk.Page)
        tokens.signIns.change {
            messages.onSignOut()
            tokens.save(null)
        }
        assertEquals(listOf(true), seen)
        assertFalse("$CHANNEL" in closed)
    }

    /** Room refuses the end of the session, so the rows are still there, also for the same person's next sign-in and the next process. */
    @Test
    fun aSignOutThatRoomRefusesLeavesTheChannelClosed() = runTest {
        val tokens = signedInStore()
        val preferences = FakePreferences()
        val closed = ClosedChannels(preferences.file("closed"))
        val full = object : FakeMessageDao() {
            override suspend fun keepUnsent(now: Long, notes: Set<SignOutNote>, signIn: String?) = throw IOException("disk")
        }
        val api = FakeMessagesApi().apply { seed(3) }
        val messages = MessageRepository(full, SessionApi(api), SessionApi(FakeWorkspaceApi()), FakeCurrentUserDao(), FakeSendScheduler(), Clock { 0L }, tokens.signIns, closedChannels = closed)
        messages.refreshLatest("$CHANNEL")
        messages.noteRefused("$CHANNEL", ChannelAsk.Page)
        tokens.signIns.change {
            assertTrue(runCatching { messages.onSignOut() }.exceptionOrNull() is IOException)
            tokens.save(null)
        }
        tokens.save(Tokens("again", "again"))
        tokens.noteUser("$ME")
        assertEquals(3, full.messages.value.size)
        assertTrue("$CHANNEL" in closed)
        preferences.restart()
        assertTrue("$CHANNEL" in ClosedChannels(preferences.file("closed")))
        api.listFailure = { IOException("offline") }
        assertTrue(runCatching { messages.refreshLatest("$CHANNEL") }.isFailure)
        assertTrue("$CHANNEL" in closed)
        api.listFailure = null
        messages.refreshLatest("$CHANNEL")
        assertFalse("a read opens it", "$CHANNEL" in closed)
    }

    /** The server is sure by now: the press does not wait for the end of a pause to have the channel removed. */
    @Test
    fun aPressThatHearsOfALossIsFollowedAtOnce() = feedTest {
        refuses { httpError(403) }
        read()
        assertTrue(world.messageDao.messages.value.isNotEmpty())
        refuses()
        world.channelsApi.channels = { emptyList() }
        world.messages.closedChannels.retry(world.channel)
        world.now()
        assertTrue(world.messageDao.messages.value.none { it.channelId == world.channel })
    }

    /** "No such channel" to a message that is sent closes it, and the text stays. */
    @Test
    fun aRefusedMessageClosesTheChannel() = feedTest {
        api.accessAnswer = { httpError(403) }
        api.listFailure = { IOException("offline") }
        api.createFailure = { noChannel() }
        world.messages.send(world.channel, "my text")
        world.messages.drain(world.channel)
        world.now()
        assertTrue(isClosed)
        assertTrue(world.messageDao.messages.value.any { it.body == "my text" })
    }

    // What the next process knows.

    /** Something was written there after the removal, so the next process has to know of it. */
    @Test
    fun aRemovedChannelWithANewMessageStaysClosed() {
        val preferences = FakePreferences()
        val ledger = ReactionLedger(closing = ClosedChannels(preferences.file("closed")))
        ledger.forget(listOf("a"))
        ledger.noteNew("a", "m")
        preferences.restart()
        assertTrue("a" in ClosedChannels(preferences.file("closed")))
    }

    @Test
    fun aRefusedChannelIsClosedInTheNextProcess() {
        val preferences = FakePreferences()
        val before = ReactionLedger(closing = ClosedChannels(preferences.file("closed")))
        before.refuse("a", ChannelAsk.Page)
        before.refuse("b", ChannelAsk.Page)
        before.forget(listOf("c"))
        val old = before.asking()
        before.take("b", emptyList(), old)
        preferences.restart()
        val closed = ClosedChannels(preferences.file("closed"))
        val next = ReactionLedger(closing = closed)
        assertEquals("the removed one has nothing on the device", setOf("a"), closed.ids.value)
        next.take("a", emptyList(), next.asking())
        assertFalse("a" in closed)
        preferences.restart()
        assertEquals(emptySet<String>(), ClosedChannels(preferences.file("closed")).ids.value)
    }

    /** A page asked for before the refusal, but after the removal, may still bring its messages. */
    @Test
    fun aRemovedChannelThatIsRefusedAfterwardsStaysClosed() {
        val preferences = FakePreferences()
        val ledger = ReactionLedger(closing = ClosedChannels(preferences.file("closed")))
        ledger.forget(listOf("a"))
        val old = ledger.asking()
        ledger.refuse("a", ChannelAsk.Page)
        ledger.take("a", emptyList(), old)
        preferences.restart()
        assertTrue("a" in ClosedChannels(preferences.file("closed")))
    }

    /** One that is told only now is as old as it was heard. */
    @Test
    fun anOlderRefusalMovesNoNewerOneBack() {
        val closed = ClosedChannels(FakePreferences().file("closed"))
        val ledger = ReactionLedger(closing = closed)
        val heardAt = ledger.nextMoment()
        val between = ledger.asking("a")
        ledger.refuse("a", ChannelAsk.Page)
        val newer = closed.closings.value.getValue("a")
        ledger.refuse("a", ChannelAsk.Page, heardAt)
        assertEquals(newer.at, closed.closings.value.getValue("a").at)
        assertEquals(newer.pagesAt, closed.closings.value.getValue("a").pagesAt)
        ledger.take("a", emptyList(), between)
        assertTrue("a" in closed)
    }

    @Test
    fun aWriteThatFailedIsRepeatedWithTheNextChange() {
        val preferences = FakePreferences().apply { failing = 1 }
        val ledger = ReactionLedger(closing = ClosedChannels(preferences.file("closed")))
        ledger.refuse("a", ChannelAsk.Page)
        ledger.refuse("a", ChannelAsk.Page)
        preferences.restart()
        assertEquals(setOf("a"), ClosedChannels(preferences.file("closed")).ids.value)
    }

    @Test
    fun rowsThatRoomCouldNotDeleteStayClosed() {
        val preferences = FakePreferences()
        val ledger = ReactionLedger(closing = ClosedChannels(preferences.file("closed")))
        ledger.forget(listOf("a"), isDeleted = false)
        preferences.restart()
        assertTrue("a" in ClosedChannels(preferences.file("closed")))
        assertNull(preferences.file("other").read())
    }
}
