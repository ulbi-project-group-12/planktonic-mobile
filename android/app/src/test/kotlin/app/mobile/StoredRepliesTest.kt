package app.mobile

import app.mobile.chats.Closing
import app.mobile.chats.ChannelAsk
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DrainResult
import app.mobile.chats.MessageRepository
import app.mobile.chats.SendLimit
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.ReplyFailure
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.ThreadComposers
import app.mobile.ui.feed.UnsentReply
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.OffsetDateTime
import kotlin.random.Random

/** Replies that an ended process left behind (UL-1046): what goes by itself, when, and what waits for the user. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class StoredRepliesTest {
    private var now = 1_000L

    /** One process of the app: everything but the disk, the server and the stored session. */
    private inner class Process(val world: ThreadWorld) {
        private val base = world.base
        val scope = CoroutineScope(SupervisorJob() + base.scope.coroutineContext.minusKey(Job))
        val scheduler = FakeSendScheduler()
        private val users = FakeCurrentUserDao().apply { user.value = app.mobile.data.local.CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
        val messages = MessageRepository(base.dao, SessionApi(base.api), SessionApi(base.workspaceApi), users, scheduler, base.clock { ++now }, base.tokens.signIns)
        val conversations = ConversationRepository(base.conversationDao, SessionApi(base.channelsApi), SessionApi(base.workspaceApi), users, SessionApi(FakeReadStateApi()), base.tokens.signIns, closed = messages.closedChannels)
        val composers = ThreadComposers(world.threads, messages, conversations, base.tokens.signIns, base.clock { ++now }, scope)
        val composer get() = composers.open(base.channel, world.rootId)!!

        init {
            world.now()
        }

        fun unsent(): List<UnsentReply> = composer.written.value.unsent

        /** `one…` is on its way, `one!` failed, `one!!` was refused, `one!!!` is final. */
        fun lines() = unsent().map { it.body + if (it.failure == null) "…" else "!".repeat(it.failure!!.ordinal + 1) }

        fun send(vararg texts: String) = texts.forEach {
            composer.draft.set(ComposerText(it))
            assertTrue(composer.send(composer.draft.take()))
            world.now()
        }

        fun key(text: String) = unsent().single { it.body == text }.clientMsgId

        fun retry(text: String) {
            composer.retry(key(text))
            world.now()
        }

        /** A list of this process is stored. */
        suspend fun list() {
            conversations.refresh("team")
            world.now()
        }

        fun pass(last: Boolean = false): DrainResult {
            val result = scope.async { composers.sendReplies(world.base.channel, last) }
            world.settle()
            return result.getCompleted()
        }

        fun end() = scope.cancel()
    }

    private var archivedAt: OffsetDateTime? = null
    private var isListed = true

    private fun world(test: suspend ThreadWorld.() -> Unit) = threadWorld {
        archivedAt = null
        isListed = true
        base.workspaceApi.projects = { listOf(project("CORE")) }
        base.channelsApi.channels = { if (isListed) listOf(channel("general", archivedAt = archivedAt).copy(id = CHANNEL)) else emptyList() }
        test()
    }

    private fun ThreadWorld.rows() = base.dao.drafts.value
    private fun ThreadWorld.failures() = rows().associate { it.text to it.failure }
    private fun ThreadWorld.bodies() = api.replies.getValue(1).map { it.body }.filterNot { it.startsWith("reply ") }
    private fun ThreadWorld.row(text: String, at: Long, failure: ReplyFailure? = null) =
        DraftEntity("$ME", base.channel, rootId, "${app.mobile.chats.Uuid7.generate(at)}", base.tokens.signIns.currentId!!, text, sentAt = at, failure = failure)

    private fun limited(ms: Long? = null) = httpError(429, if (ms == null) """{"code":"rate_limited"}""" else """{"code":"rate_limited","retryAfterMs":$ms}""")
    private fun fate(error: Throwable, isDone: Boolean = false) = FakeThreadsApi.Write(error, isDone)
    private fun noRight() = httpError(403, """{"code":"message.send_forbidden"}""")

    /** Killed with the request out, stored by the server or not. */
    @Test
    fun aReplyOnItsWayGoesOnceUnderTheSameKey() {
        for (isDone in listOf(false, true)) world {
            val first = Process(this)
            api.heldWrite = CompletableDeferred()
            if (!isDone) api.writes += fate(IOException("lost"))
            first.send("one", "two")
            assertEquals(1, first.scheduler.scheduledReplies.distinct().size)
            first.end()
            api.heldWrite = null

            val next = Process(this)
            settle()
            assertEquals("nothing before a list names the channel", 1, api.created.size)
            assertEquals(listOf("one…", "two…"), next.lines())
            next.list()
            assertEquals(listOf("one", "one", "two"), api.created.map { it.first })
            assertEquals("the same reply", api.created[0], api.created[1])
            assertEquals(listOf("one", "two"), bodies())
            settle()
            assertTrue(rows().isEmpty() && next.unsent().isEmpty())
            next.list()
            assertEquals("once", 3, api.created.size)
        }
    }

    /** Its workspace is refused when the process starts, and no list has had the channel (UL-1100). */
    @Test
    fun aReplyHeldByItsWorkspaceGoesOnTheReturnOrSaysThatItDidNot() {
        for (isNamed in listOf(true, false)) world {
            val first = Process(this)
            api.writes += fate(IOException("lost"))
            api.heldWrite = CompletableDeferred()
            first.send("one")
            first.end()
            api.heldWrite = null
            val answer = base.workspaceApi.projects
            base.workspaceApi.projects = { throw httpError(404, "{\"code\":\"workspace.not_found\"}") }
            val next = Process(this)
            next.messages.reactions.refuseWorkspace("team", listOf(base.channel))
            now()
            assertEquals(DrainResult.Retry, next.pass())
            assertEquals(listOf("one…") to 1, next.lines() to api.created.size)
            base.workspaceApi.projects = answer
            isListed = isNamed
            next.list()
            assertEquals(emptySet<String>(), next.messages.closedChannels.workspaces.value.keys)
            if (isNamed) {
                assertEquals(listOf("one"), bodies())
                assertTrue(next.unsent().isEmpty())
            } else {
                assertEquals(DrainResult.Done, next.pass(last = true))
                assertEquals("not on its way for ever", listOf("one!"), next.lines())
            }
        }
    }

    /** The worker has no attempt left while the workspace is refused, also when the disk was not read by then (UL-1100). */
    @Test
    fun theLastAttemptGivesNoReplyUpInARefusedWorkspace() {
        for ((isDiskSlow, isRefusedLate) in listOf(false to false, true to false, true to true)) world {
            base.dao.drafts.value = listOf(row("one", 1))
            val projects = base.workspaceApi.projects
            base.workspaceApi.projects = { throw httpError(404, "{\"code\":\"workspace.not_found\"}") }
            if (isDiskSlow) base.dao.draftFailure = IOException("busy")
            val next = Process(this)
            if (!isRefusedLate) next.messages.reactions.refuseWorkspace("team", listOf(base.channel))
            val pass = next.scope.async { next.composers.sendReplies(base.channel, last = true) }
            settle()
            assertEquals(DrainResult.Done, pass.getCompleted())
            if (isRefusedLate) next.messages.reactions.refuseWorkspace("team", listOf(base.channel))
            base.dao.draftFailure = null
            settle()
            base.workspaceApi.projects = projects
            assertEquals(listOf("one…") to 0, next.lines() to api.created.size)
            next.list()
            assertEquals(listOf("one"), bodies())
            assertTrue(next.unsent().isEmpty())
        }
    }

    /** Each failure is on the disk at once, and the next process shows it as it was. */
    @Test
    fun aFailedReplyComesBackWithItsKindOfFailure() {
        val kinds = listOf(
            IOException("offline") to ReplyFailure.STOPPED, httpError(500) to ReplyFailure.STOPPED, bareError(403) to ReplyFailure.STOPPED, bareError(404) to ReplyFailure.STOPPED, httpError(401) to ReplyFailure.STOPPED,
            limited(60_000) to ReplyFailure.STOPPED, httpError(400) to ReplyFailure.REFUSED, noRight() to ReplyFailure.REFUSED,
            httpError(409) to ReplyFailure.FINAL, noMessage() to ReplyFailure.FINAL, noChannel() to ReplyFailure.REFUSED,
        )
        for ((error, failure) in kinds) world {
            val first = Process(this)
            api.writes += fate(error)
            first.send("one")
            assertEquals("$error", mapOf("one" to failure), failures())
            first.end()
            api.created.clear()
            val next = Process(this)
            next.list()
            assertEquals("$error", DrainResult.Done, next.pass())
            assertEquals("$error", failure, next.unsent().single().failure)
            assertTrue("$error: not by itself", api.created.isEmpty())
            next.retry("one")
            assertEquals("$error", if (failure == ReplyFailure.FINAL) 0 else 1, api.created.size)
            if (failure == ReplyFailure.FINAL) next.composer.discard(next.key("one"))
            now()
            assertTrue("$error", rows().isEmpty())
        }
    }

    @Test
    fun aNewReplyTakesTheStoppedAlongAndNotTheRefused() = world {
        base.dao.drafts.value = listOf(row("stopped", 1, ReplyFailure.STOPPED), row("refused", 2, ReplyFailure.REFUSED), row("final", 3, ReplyFailure.FINAL))
        val next = Process(this)
        assertEquals(listOf("stopped!", "refused!!", "final!!!"), next.lines())
        next.send("new")
        assertEquals(listOf("stopped", "new"), api.created.map { it.first })
        assertEquals(listOf("refused!!", "final!!!"), next.lines())
        next.retry("refused")
        assertEquals("refused", api.created.last().first)
        settle()
        assertEquals(mapOf("final" to ReplyFailure.FINAL), failures())
    }

    /** The process may end between the marks of one failure. A refusal stops nobody. */
    @Test
    fun aReplyBehindAStoppedOneIsStoppedToo() = world {
        for (front in listOf(ReplyFailure.STOPPED, ReplyFailure.REFUSED)) {
            api.created.clear()
            base.dao.drafts.value = listOf(row("front", 1, front), row("behind", 2))
            val next = Process(this)
            next.list()
            val isStopped = front == ReplyFailure.STOPPED
            assertEquals(if (isStopped) emptyList<String>() else listOf("behind"), api.created.map { it.first })
            settle()
            assertEquals(if (isStopped) mapOf("front" to front, "behind" to front) else mapOf("front" to front), failures())
            next.end()
        }
    }

    /** One that goes takes along nothing that had failed. */
    @Test
    fun aHeldReplyLeavesAStoppedOneBehindIt() = world {
        base.dao.drafts.value = listOf(row("held", 1), row("stopped", 2, ReplyFailure.STOPPED))
        val next = Process(this)
        next.list()
        assertEquals(listOf("held"), api.created.map { it.first })
        assertEquals(listOf("stopped!"), next.lines())
    }

    @Test
    fun aPressDoesNotWaitForTheListAndTakesTheHeldAlong() = world {
        base.dao.drafts.value = listOf(row("held", 1))
        val next = Process(this)
        next.send("new")
        assertEquals(listOf("held", "new"), api.created.map { it.first })
        next.list()
        assertEquals(2, api.created.size)
    }

    @Test
    fun nothingGoesIntoAnArchive() = world {
        base.dao.drafts.value = listOf(row("one", 1), row("two", 2))
        archivedAt = OffsetDateTime.parse("2026-12-10T10:00:00Z")
        val next = Process(this)
        next.list()
        assertEquals(listOf("one!", "two!"), next.lines())
        assertEquals(DrainResult.Done, next.pass())
        assertTrue(api.created.isEmpty())
        assertEquals(setOf<ReplyFailure?>(ReplyFailure.STOPPED), failures().values.toSet())
        archivedAt = null
        next.list()
        assertTrue("it waits for the user now", api.created.isEmpty())
        next.retry("two")
        assertEquals(listOf("one", "two"), api.created.map { it.first })
    }

    /** Archived while the first is out. */
    @Test
    fun theArchiveIsAskedBeforeEach() = world {
        base.dao.drafts.value = listOf(row("one", 1), row("two", 2))
        val next = Process(this)
        val gate = CompletableDeferred<Unit>()
        api.heldWrite = gate
        next.list()
        archivedAt = OffsetDateTime.parse("2026-12-10T10:00:00Z")
        next.list()
        api.heldWrite = null
        gate.complete(Unit)
        now()
        assertEquals(listOf("one"), api.created.map { it.first })
        assertEquals(listOf("two!"), next.lines())
    }

    /** Also by the worker, up to its last attempt. */
    @Test
    fun aChannelThatNoListNamesHoldsItsReplies() = world {
        base.dao.drafts.value = listOf(row("one", 1))
        isListed = false
        val next = Process(this)
        next.list()
        assertEquals(DrainResult.Retry, next.pass())
        assertEquals(listOf("one…"), next.lines())
        assertEquals(DrainResult.Done, next.pass(last = true))
        assertEquals(listOf("one!"), next.lines())
        assertEquals(mapOf("one" to ReplyFailure.STOPPED), failures())
        assertTrue(api.created.isEmpty())
    }

    @Test
    fun aClosedChannelHoldsItsRepliesUntilItOpens() = world {
        base.dao.drafts.value = listOf(row("one", 1))
        val next = Process(this)
        next.messages.closedChannels.set(setOf(base.channel), mapOf(base.channel to Closing(1, pagesAt = 1)), emptySet())
        next.list()
        assertEquals(DrainResult.Retry, next.pass())
        assertTrue(api.created.isEmpty())
        next.messages.closedChannels.set(emptySet(), emptyMap(), emptySet())
        now()
        assertEquals(listOf("one"), api.created.map { it.first })
        // Closed after the press.
        val gate = CompletableDeferred<Unit>()
        api.heldWrite = gate
        next.send("two", "three")
        next.messages.closedChannels.set(setOf(base.channel), mapOf(base.channel to Closing(1, pagesAt = 1)), emptySet())
        gate.complete(Unit)
        now()
        assertEquals(listOf("one", "two"), api.created.map { it.first })
        assertEquals(listOf("three!"), next.lines())
    }

    /** The opening, the worker and an opening again: one request, and no attempt of the worker is needed (UL-1079). */
    @Test
    fun aHeldReplyGoesOnceWhenItsChannelOpens() = world {
        base.dao.drafts.value = listOf(row("one", 1), row("two", 2))
        val next = Process(this)
        next.messages.noteRefused(base.channel, ChannelAsk.Press)
        next.list()
        assertEquals(DrainResult.Retry, next.pass())
        assertTrue(api.created.isEmpty())
        val gate = CompletableDeferred<Unit>()
        api.heldWrite = gate
        next.messages.reactions.take(base.channel, emptyList(), next.messages.reactions.nextMoment())
        now()
        assertEquals("nobody waited for the worker", listOf("one"), api.created.map { it.first })
        val pass = next.scope.async { next.composers.sendReplies(base.channel, last = true) }
        now()
        assertTrue("it waits for what the opening has begun", pass.isActive)
        gate.complete(Unit)
        now()
        assertEquals(DrainResult.Done, pass.await())
        next.messages.noteRefused(base.channel, ChannelAsk.Press)
        next.messages.reactions.take(base.channel, emptyList(), next.messages.reactions.nextMoment())
        now()
        assertEquals(listOf("one", "two"), api.created.map { it.first })
        assertTrue(failures().isEmpty())
    }

    // The worker.

    /** UL-1077: no thread and no feed of the channel is there. */
    @Test
    fun aRefusedReplyClosesTheChannelWithoutAScreen() = world {
        base.dao.drafts.value = listOf(row("one", 1))
        val next = Process(this)
        api.writes += fate(noChannel())
        assertEquals(DrainResult.Done, next.pass())
        assertTrue(base.channel in next.messages.closedChannels)
        assertEquals(mapOf("one" to ReplyFailure.REFUSED), failures())
    }

    /** Nobody opens the app: the worker reads the list itself, sends, and waits for the end of it. */
    @Test
    fun theWorkerSendsWithoutAScreen() = world {
        base.dao.drafts.value = listOf(row("one", 1), row("two", 2))
        val next = Process(this)
        base.channelsApi.channels = { throw IOException("offline") }
        assertEquals(DrainResult.Retry, next.pass())
        assertTrue("kept on its way", api.created.isEmpty() && failures().values.all { it == null })
        base.channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
        val gate = CompletableDeferred<Unit>()
        api.heldWrite = gate
        val pass = next.scope.async { next.composers.sendReplies(base.channel, last = false) }
        settle()
        assertTrue("it waits for the answer", pass.isActive)
        api.heldWrite = null
        gate.complete(Unit)
        settle()
        assertEquals(DrainResult.Done, pass.getCompleted())
        assertEquals(listOf("one", "two"), bodies())
        assertTrue(rows().isEmpty())
        assertEquals(DrainResult.Done, next.pass())
        assertEquals(2, api.created.size)
    }

    /** With the app open the worker finds the reply on its way, and makes no second request. */
    @Test
    fun theWorkerJoinsWhatIsOnItsWay() = world {
        val process = Process(this)
        val gate = CompletableDeferred<Unit>()
        api.heldWrite = gate
        process.send("one")
        assertEquals(listOf(base.channel), process.scheduler.scheduledReplies)
        val passes = List(2) { process.scope.async { process.composers.sendReplies(base.channel, last = true) } }
        settle()
        assertTrue(passes.all { it.isActive })
        gate.complete(Unit)
        settle()
        assertEquals(listOf(DrainResult.Done, DrainResult.Done), passes.map { it.getCompleted() })
        assertEquals(1, api.created.size)
    }

    @Test
    fun aWorkerThatCannotReadTheDiskChangesNothing() = world {
        base.dao.drafts.value = listOf(row("one", 1))
        base.dao.draftFailure = IOException("busy")
        val next = Process(this)
        next.list()
        assertEquals(DrainResult.Retry, next.pass())
        assertEquals(DrainResult.Done, next.pass(last = true))
        assertEquals(mapOf("one" to null), failures())
        base.dao.draftFailure = null
        settle()
        assertEquals("read at last", listOf("one"), bodies())
    }

    /** With no worker for it the next start asks for one; a failed one needs none. */
    @Test
    fun aWaitingReplyGetsItsWorkerAtTheNextStart() = world {
        val kept = row("kept", 3).copy(channelId = "kept", keptAt = 5)
        base.dao.drafts.value = listOf(row("one", 1), row("two", 2, ReplyFailure.STOPPED).copy(channelId = "other"), kept)
        val next = Process(this)
        next.messages.resumeSending()
        assertEquals(listOf(base.channel), next.scheduler.resumedReplies)
    }

    /** Its last attempt found the disk unread: what is read later has the same answer, sent or "not sent". */
    @Test
    fun repliesReadAfterTheLastAttemptGetItsAnswer() {
        for (isOnline in listOf(true, false)) world {
            base.dao.drafts.value = listOf(row("one", 1), row("two", 2))
            base.dao.draftFailure = IOException("busy")
            if (!isOnline) base.channelsApi.channels = { throw IOException("offline") }
            val next = Process(this)
            assertEquals(DrainResult.Done, next.pass(last = true))
            base.dao.draftFailure = null
            settle()
            assertEquals("online $isOnline", if (isOnline) emptyList() else listOf("one!", "two!"), next.lines())
            assertEquals("online $isOnline", if (isOnline) listOf("one", "two") else emptyList(), bodies())
            assertEquals("online $isOnline", next.unsent().associate { it.body to it.failure }, failures())
        }
    }

    /** With attempts left they wait for the next one. */
    @Test
    fun repliesReadAfterAnEarlierAttemptWait() = world {
        base.dao.drafts.value = listOf(row("one", 1))
        base.dao.draftFailure = IOException("busy")
        val next = Process(this)
        assertEquals(DrainResult.Retry, next.pass())
        base.dao.draftFailure = null
        settle()
        assertEquals(listOf("one…"), next.lines())
        assertTrue(api.created.isEmpty())
        assertEquals(DrainResult.Done, next.pass())
        assertEquals(listOf("one"), bodies())
    }

    // The limit.

    /** Up to 10 s, or without a time: asked once more after it. */
    @Test
    fun aShortLimitIsWaitedOutOnce() {
        for (ms in listOf(4_000L, null)) world {
            val process = Process(this)
            api.writes += fate(limited(ms))
            process.send("one", "two")
            base.testAdvance((ms ?: SendLimit.UNNAMED_MS) - 1)
            assertEquals("$ms", listOf("one"), api.created.map { it.first })
            assertEquals("$ms", listOf("one…", "two…"), process.lines())
            base.testAdvance(1)
            assertEquals("$ms", listOf("one", "one", "two"), api.created.map { it.first })
            assertEquals("$ms", listOf("one", "two"), bodies())
        }
    }

    @Test
    fun aSecondLimitInARowStopsTheThread() = world {
        val process = Process(this)
        api.writes += listOf(fate(limited(4_000)), fate(limited(4_000)))
        process.send("one", "two")
        settle()
        assertEquals(listOf("one", "one"), api.created.map { it.first })
        assertEquals(listOf("one!", "two!"), process.lines())
    }

    /** Nothing goes out before its end, from any thread, whoever met it. */
    @Test
    fun aLongLimitHoldsAllReplies() = world {
        val process = Process(this)
        api.writes += fate(limited(60_000))
        process.send("one")
        assertEquals(listOf("one!"), process.lines())
        process.retry("one")
        val other = process.composers.open(base.channel, "${idOf("message:2")}")!!
        other.draft.set(ComposerText("there"))
        other.send(other.draft.take())
        now()
        assertEquals("no request", 1, api.created.size)
        assertEquals(ReplyFailure.STOPPED, other.written.value.unsent.single().failure)
        base.testAdvance(55_000)
        process.retry("one")
        assertEquals(1, api.created.size)
        base.testAdvance(5_000)
        assertEquals("the last seconds are waited out", listOf("one"), bodies())
    }

    @Test
    fun aLimitThatAMessageMetHoldsTheReplies() = world {
        val process = Process(this)
        base.api.createFailure = { limited(60_000) }
        process.messages.send(base.channel, "message")
        assertEquals(DrainResult.Retry, process.messages.drain(base.channel))
        process.send("one")
        assertTrue(api.created.isEmpty())
        assertEquals(listOf("one!"), process.lines())
        // It is the person's: the next one has none.
        process.messages.onSignOut()
        assertEquals(0, process.messages.sendLimit.left(base.testTime))
    }

    /** It begins while the app looks whether the channel still takes replies. */
    @Test
    fun aLimitMetDuringTheLookAtTheChannelCounts() {
        for (ms in listOf(60_000L, 4_000L)) world {
            val process = Process(this)
            val gate = CompletableDeferred<Unit>()
            base.conversationDao.beforeObserveChannel = { gate.await() }
            process.send("one")
            process.messages.sendLimit.note(ms, base.testTime)
            base.conversationDao.beforeObserveChannel = {}
            gate.complete(Unit)
            now()
            assertTrue("$ms", api.created.isEmpty())
            assertEquals("$ms", listOf(if (ms > SendLimit.SHORT_MS) "one!" else "one…"), process.lines())
            base.testAdvance(ms)
            assertEquals("$ms", if (ms > SendLimit.SHORT_MS) emptyList() else listOf("one"), bodies())
        }
    }

    /** The channel is closed or left during that look, also the one after a pause, and also for a held reply. */
    @Test
    fun aChannelThatClosesDuringTheLookGetsNoRequest() {
        for (what in listOf("closed", "left", "after a pause", "held")) world {
            if (what == "held") base.dao.drafts.value = listOf(row("one", 1))
            val process = Process(this)
            var gate = CompletableDeferred<Unit>()
            base.conversationDao.beforeObserveChannel = { gate.await() }
            if (what == "held") process.list() else process.send("one")
            if (what == "after a pause") {
                process.messages.sendLimit.note(4_000, base.testTime)
                val first = gate
                gate = CompletableDeferred()
                first.complete(Unit)
                base.testAdvance(4_000)
            }
            assertEquals(what, listOf("one…"), process.lines())
            // A leave that names nothing: the reply is still there.
            if (what == "left") process.messages.leaveChannel(base.channel) { _, delete -> delete(emptySet()).let { true } } else process.messages.noteRefused(base.channel, ChannelAsk.Page)
            gate.complete(Unit)
            now()
            assertTrue(what, api.created.isEmpty())
            assertEquals(what, listOf("one!"), process.lines())
            settle()
            assertTrue(what, api.created.isEmpty())
            assertEquals(what, mapOf("one" to ReplyFailure.STOPPED), failures())
        }
    }

    /** Room may refuse the end of a session: the limit is the person's all the same, and so is what is known of the channels. */
    @Test
    fun aSessionThatRoomCannotEndTakesItsLimitAlong() = world {
        val process = Process(this)
        base.api.listFailure = { IOException("offline") }
        runCatching { process.messages.refreshLatest(base.channel) }
        assertEquals(setOf(base.channel), process.messages.failing.value)
        api.writes += fate(limited(60_000))
        base.dao.draftFailure = IOException("full")
        process.send("one")
        base.tokens.signIns.change {
            base.tokens.save(null)
            assertTrue(runCatching { process.messages.onSignOut() }.isFailure)
        }
        assertEquals(0, process.messages.sendLimit.left(base.testTime))
        assertTrue(process.messages.failing.value.isEmpty())
    }

    @Test
    fun theLaterEndOfTwoLimitsCounts() {
        val limit = SendLimit()
        limit.note(60_000, now = 0)
        limit.note(null, now = 5_000)
        assertEquals(55_000, limit.left(5_000))
        limit.note(60_000, now = 5_000)
        assertEquals(listOf(60_000L, 1L, 0L, 0L), listOf(5_000L, 64_999, 65_000, 70_000).map(limit::left))
    }

    /** What happens during the pause counts: the server's copy, an archive, a removal. */
    @Test
    fun aPauseIsNoPromise() {
        for (what in listOf("copy", "archive", "removal")) world {
            val process = Process(this)
            process.list()
            api.writes += fate(limited(4_000), isDone = what == "copy")
            process.send("one")
            when (what) {
                "copy" -> hear(api.replies.getValue(1).last())
                "archive" -> {
                    archivedAt = OffsetDateTime.parse("2026-12-10T10:00:00Z")
                    process.list()
                }
                "removal" -> process.composers.removeChannel(base.channel)
            }
            settle()
            assertEquals(what, 1, api.created.size)
            assertEquals(what, listOfNotNull("one!".takeIf { what == "archive" }), process.lines())
        }
    }

    /** The one that waits turns out to be stored: those behind it go on. */
    @Test
    fun aCopyDuringThePauseStopsNobody() = world {
        val process = Process(this)
        api.writes += fate(limited(4_000), isDone = true)
        process.send("one", "two")
        hear(api.replies.getValue(1).last())
        settle()
        assertEquals(listOf("one", "two"), api.created.map { it.first })
        assertEquals(listOf("one", "two"), bodies())
        assertTrue(rows().isEmpty())
    }

    /** What was pressed before the disk was read does not take along what the disk had. */
    @Test
    fun aReplyReadWhileAnotherIsOutStillWaitsForTheList() = world {
        base.dao.drafts.value = listOf(row("held", 1))
        base.dao.draftFailure = IOException("busy")
        val next = Process(this)
        val gate = CompletableDeferred<Unit>()
        api.heldWrite = gate
        next.send("new")
        base.dao.draftFailure = null
        settle()
        assertEquals(listOf("held…", "new…"), next.lines())
        gate.complete(Unit)
        settle()
        assertEquals(listOf("new"), api.created.map { it.first })
        assertEquals(listOf("held…"), next.lines())
        next.list()
        assertEquals(listOf("new", "held"), bodies())
    }

    /** The clock was set back and the disk is read late: one that fails meanwhile was sent after those it had, and stops none of them. */
    @Test
    fun aReplyStoppedBeforeTheDiskIsReadIsTheLastOne() = world {
        base.dao.drafts.value = listOf(row("old", 100_000), row("older", 90_000))
        base.dao.draftFailure = IOException("busy")
        val first = Process(this)
        api.writes += fate(IOException("offline"))
        first.send("new")
        base.dao.draftFailure = null
        settle()
        assertEquals(listOf("older…", "old…", "new!"), first.lines())
        first.end()
        val next = Process(this)
        assertEquals(listOf("older…", "old…", "new!"), next.lines())
        next.list()
        assertEquals(listOf("older", "old"), bodies())
        assertEquals(listOf("new!"), next.lines())
    }

    // The end of a session and of a channel.

    /** As the messages: they come back to the same person as not sent, and none goes by itself. */
    @Test
    fun afterAnEndedSessionTheyWaitForTheUser() {
        for (isWritten in listOf(true, false)) world {
            val first = Process(this)
            api.heldWrite = CompletableDeferred()
            if (!isWritten) base.dao.draftFailure = IOException("full")
            first.send("one")
            api.heldWrite = null
            base.tokens.signIns.change {
                base.tokens.save(null)
                runCatching { first.messages.onSignOut() }
                first.composers.onSignOut()
            }
            base.dao.draftFailure = null
            first.scheduler.scheduledReplies.clear()
            settle()
            assertTrue("no worker for it", first.scheduler.scheduledReplies.isEmpty())
            first.end()
            val requests = api.created.size
            for (person in listOf("$ADA", "$ME")) {
                base.tokens.save(Tokens("access of $person", "refresh"))
                base.tokens.noteUser(person)
                val next = Process(this)
                next.list()
                settle()
                assertEquals("$isWritten $person", DrainResult.Done, next.pass())
                assertEquals("$isWritten $person", if (person == "$ME") listOf("one!") else emptyList(), next.lines())
                assertEquals("$isWritten $person", 1, rows().size)
                assertEquals("$isWritten $person", requests, api.created.size)
                next.end()
            }
        }
    }

    @Test
    fun aRemovalAndASignOutTakeTheHeldReplies() {
        for (end in listOf("removed", "signed out")) world {
            base.dao.drafts.value = listOf(row("one", 1), row("two", 2, ReplyFailure.REFUSED))
            val next = Process(this)
            if (end == "removed") {
                next.composers.removeChannel(base.channel)
                next.messages.removeChannels(listOf(base.channel))
            } else {
                base.tokens.noteSignOut()
                next.messages.onSignOutAsked()
                next.composers.onSignOutAsked()
            }
            next.list()
            settle()
            assertTrue(end, rows().isEmpty() && api.created.isEmpty())
        }
    }

    /** What the lists of one session named says nothing in the next. */
    @Test
    fun theEndOfASessionForgetsWhatItsListsNamed() = world {
        val process = Process(this)
        process.list()
        assertTrue(process.conversations.isNamed(base.channel))
        process.conversations.onSignOut()
        assertTrue(!process.conversations.isNamed(base.channel))
    }

    // The disk.

    /** The deletion does not wait for the next second, in which the process may end. */
    @Test
    fun whatIsOverIsOffTheDiskAtOnce() = world {
        val process = Process(this)
        api.writes += fate(IOException("offline"))
        process.send("one")
        process.composer.discard(process.key("one"))
        now()
        assertTrue(rows().isEmpty())
        process.send("two")
        assertTrue(rows().isEmpty())
    }

    /** A full disk: the request goes out all the same, and the next process has the text with its key. */
    @Test
    fun aFullDiskLosesAndDoublesNothing() = world {
        val first = Process(this)
        first.list()
        first.composer.draft.set(ComposerText("one"))
        settle()
        base.dao.draftFailure = IOException("full")
        api.writes += fate(IOException("answer lost"), isDone = true)
        assertTrue(first.composer.send(first.composer.draft.take()))
        now()
        assertEquals(listOf("one!"), first.lines())
        first.end()
        base.dao.draftFailure = null
        val next = Process(this)
        assertEquals("one", next.composer.draft.draft.text)
        next.send("one")
        assertEquals(1, api.created.map { it.second }.distinct().size)
        assertEquals(listOf("one"), bodies())
    }

    /** It is a reply as any other, and the field keeps its own text. */
    @Test
    fun anEditSentAsANewReplyIsStoredToo() = world {
        val first = Process(this)
        api.put(serverReply(4, author = ME, body = "old"))
        val model = app.mobile.ui.feed.ThreadViewModel(threads, first.messages, base.workspaces, base.realtime, first.composers, base.conversations, base.clock())
        model.noteShown(base.channel, rootId)
        settle()
        first.composer.draft.set(ComposerText("draft"))
        settle()
        model.startEdit(model.ui.value.replies.last())
        model.setEditText(ComposerText("new"))
        hear(serverReply(4, author = ME, version = 2, deleted = true))
        api.heldWrite = CompletableDeferred()
        api.writes += fate(IOException("lost"))
        model.sendEditAsNew(ComposerText("new"))
        now()
        assertEquals(setOf("draft" to false, "new" to true), rows().mapTo(mutableSetOf()) { it.text to it.isWaiting })
        assertTrue("the disk has it", first.composers.texts.value.isEmpty())
        first.end()
        api.heldWrite = null
        val next = Process(this)
        next.list()
        assertEquals("new", bodies().last())
        assertEquals(1, api.created.map { it.second }.distinct().size)
        assertEquals("draft", next.composer.draft.draft.text)
    }

    /**
     * Whatever happens, and wherever the process ends: the server has each text once at most and in the order sent as far as
     * nothing was refused or sent before the disk was read, nothing sent is lost, nothing goes before a list, and what is over never comes back.
     */
    @Test
    fun anyOrderKeepsTheRules() {
        for (seed in 1..80) world {
            val random = Random(seed)
            var process = Process(this)
            var isNamed = false
            var hasPressed = false
            var count = 0
            val sent = mutableListOf<String>()
            val over = mutableSetOf<String>()
            val refused = mutableSetOf<String>()
            val early = mutableSetOf<String>()
            val channels = base.channelsApi.channels
            val log = mutableListOf<String>()
            fun restart() {
                process.end()
                // The clock may be set back meanwhile.
                if (random.nextInt(3) == 0) now = random.nextLong(1, 100_000)
                process = Process(this)
                isNamed = false
                hasPressed = false
            }
            fun text() = "text ${++count}".also { sent += it }
            repeat(25) {
                val step = random.nextInt(15)
                log += "$step"
                val requests = api.created.size
                when (step) {
                    0, 1, 2 -> {
                        val text = text()
                        when (random.nextInt(8)) {
                            0 -> api.writes += fate(IOException("offline"))
                            1 -> api.writes += fate(IOException("answer lost"), isDone = true)
                            2 -> api.writes += fate(limited(random.nextLong(1, 20_000)))
                            3 -> api.writes += fate(noRight())
                            4, 5 -> {
                                // Killed with the request out, whether or not the server has it.
                                api.heldWrite = CompletableDeferred()
                                if (random.nextBoolean()) api.writes += fate(IOException("lost"))
                            }
                        }
                        process.send(text)
                        hasPressed = true
                        if (api.heldWrite != null || random.nextInt(4) == 0) {
                            process.end()
                            api.heldWrite = null
                            restart()
                        }
                        api.writes.clear()
                    }
                    3 -> process.unsent().filter { it.failure != null }.randomOrNull(random)?.let {
                        process.composer.retry(it.clientMsgId)
                        hasPressed = true
                        now()
                    }
                    4 -> process.unsent().filter { it.failure != null }.randomOrNull(random)?.let {
                        process.composer.discard(it.clientMsgId)
                        now()
                        over += it.body
                    }
                    5, 6 -> restart()
                    7 -> {
                        process.list()
                        isNamed = true
                    }
                    8 -> {
                        val hadHeld = process.composer.isHeld
                        assertEquals("seed $seed, $log", DrainResult.Done, process.pass(last = random.nextBoolean()))
                        isNamed = isNamed || hadHeld
                    }
                    9 -> settle()
                    10 -> {
                        // The disk refuses for a while, and the app goes on.
                        base.dao.draftFailure = IOException("busy")
                        base.testAdvance(3_000)
                        base.dao.draftFailure = null
                        settle()
                    }
                    11 -> {
                        // Sent before the disk is read, which may take them before it gives what it has.
                        base.dao.draftFailure = IOException("busy")
                        restart()
                        repeat(random.nextInt(1, 3)) {
                            if (random.nextInt(3) == 0) api.writes += fate(IOException("offline"))
                            if (random.nextBoolean()) base.dao.draftFailure = null
                            process.send(text().also { early += it })
                        }
                        hasPressed = true
                        api.writes.clear()
                        base.dao.draftFailure = null
                        settle()
                    }
                    12 -> {
                        // A limit during the look at the channel.
                        val gate = CompletableDeferred<Unit>()
                        base.conversationDao.beforeObserveChannel = { gate.await() }
                        process.send(text())
                        hasPressed = true
                        process.messages.sendLimit.note(random.nextLong(1, 20_000), base.testTime)
                        base.conversationDao.beforeObserveChannel = {}
                        gate.complete(Unit)
                        now()
                        assertEquals("seed $seed, $log: in the limit", requests, api.created.size)
                    }
                    13 -> {
                        // The server ends the session, and Room refuses its last writes for a while.
                        base.dao.draftFailure = IOException("full")
                        if (random.nextBoolean()) api.writes += fate(IOException("answer lost"), isDone = random.nextBoolean())
                        process.send(text())
                        api.writes.clear()
                        process.messages.sendLimit.note(60_000, base.testTime)
                        base.tokens.signIns.change {
                            base.tokens.save(null)
                            runCatching { process.messages.onSignOut() }
                            process.composers.onSignOut()
                        }
                        assertEquals("seed $seed, $log", 0, process.messages.sendLimit.left(base.testTime))
                        base.dao.draftFailure = null
                        settle()
                        base.tokens.save(Tokens("access $count", "refresh"))
                        base.tokens.noteUser("$ME")
                        restart()
                    }
                    14 -> {
                        // The last attempt of the worker finds the disk unread.
                        base.dao.draftFailure = IOException("busy")
                        restart()
                        isNamed = random.nextBoolean()
                        if (!isNamed) base.channelsApi.channels = { throw IOException("offline") }
                        assertEquals("seed $seed, $log", DrainResult.Done, process.pass(last = true))
                        base.channelsApi.channels = channels
                        base.dao.draftFailure = null
                        settle()
                        assertTrue("seed $seed, $log: no answer", process.unsent().none { it.failure == null })
                    }
                }
                refused += process.unsent().filter { it.failure == ReplyFailure.REFUSED }.map { it.body }
                val there = "seed $seed, $log"
                if (!isNamed && !hasPressed && step in 3..11) assertEquals("$there: no list yet", requests, api.created.size)
                assertEquals(there, bodies().distinct(), bodies())
                assertEquals("$there: one key each", api.created.distinct().size, api.created.map { it.first }.distinct().size)
                val shown = process.unsent().map { it.body }
                assertEquals("$there: lost", emptyList<String>(), sent - shown.toSet() - bodies().toSet() - over)
                assertTrue("$there: came back", shown.none { it in over })
                assertEquals("$there: order", sent.filter { it in shown }, shown)
                val inOrder = bodies().filter { it !in refused && it !in early }
                assertEquals("$there: order there", sent.filter { it in inOrder }, inOrder)
                assertEquals(there, "", process.composer.draft.draft.text)
            }
            settle()
            process.list()
            settle()
            assertTrue("seed $seed, $log: nothing hangs", process.unsent().none { it.failure == null })
            assertEquals("seed $seed, $log", process.unsent().associate { it.body to it.failure }, failures())
            process.end()
        }
    }
}
