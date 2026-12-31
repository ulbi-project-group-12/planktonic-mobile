package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.DrainResult
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MessageRepository
import app.mobile.chats.SendResult
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class MessageRepositoryTest {
    private val dao = FakeMessageDao()
    private val api = FakeMessagesApi(pageSize = 3)
    private val workspaceApi = FakeWorkspaceApi()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val scheduler = FakeSendScheduler()
    private var now = 1_765_000_000_000L
    private val tokens = signedInStore()
    private val repository = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, scheduler, Clock { now++ }, tokens.signIns)
    private val channel = CHANNEL.toString()

    private suspend fun stored() = repository.observe(channel).first()

    private suspend fun seqs() = stored().map { it.seq }

    @Test
    fun theFirstOpenStoresTheNewestPage() = runTest {
        api.seed(7)

        repository.refreshLatest(channel)

        assertEquals(listOf(5L, 6L, 7L), seqs())
        assertTrue(repository.observeHasMoreBefore(channel).first())
    }

    @Test
    fun historyLoadsUpwardUntilTheStart() = runTest {
        api.seed(7)
        repository.refreshLatest(channel)

        repository.loadOlder(channel)
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L, 7L), seqs())
        assertTrue(repository.observeHasMoreBefore(channel).first())

        repository.loadOlder(channel)
        assertEquals((1L..7L).toList(), seqs())
        assertFalse(repository.observeHasMoreBefore(channel).first())
    }

    @Test
    fun aRefreshThatOverlapsKeepsTheOlderMessages() = runTest {
        api.seed(7)
        repository.refreshLatest(channel)
        repository.loadOlder(channel)
        api.server += serverMessage(8)

        repository.refreshLatest(channel)

        assertEquals((2L..8L).toList(), seqs())
    }

    @Test
    fun aRefreshThatDoesNotReachTheStoredOnesReplacesThem() = runTest {
        api.seed(3)
        repository.refreshLatest(channel)
        api.server += (4L..10L).map { serverMessage(it) }

        repository.refreshLatest(channel)

        // 8..10 does not reach 3: keeping 1..3 would leave a hole of 4..7 in the feed.
        assertEquals(listOf(8L, 9L, 10L), seqs())
        assertTrue(repository.observeHasMoreBefore(channel).first())
    }

    @Test
    fun offlineTheStoredFeedStays() = runTest {
        api.seed(3)
        repository.refreshLatest(channel)
        api.listFailure = { IOException("offline") }

        assertTrue(runCatching { repository.refreshLatest(channel) }.exceptionOrNull() is IOException)
        assertEquals(listOf(1L, 2L, 3L), seqs())
    }

    @Test
    fun sendingWritesAPendingMessageWithAV7IdAndQueuesTheChannel() = runTest {
        assertEquals(SendResult.Queued, repository.send(channel, "hello"))

        val message = stored().single()
        assertEquals(MessageStatus.PENDING, message.status)
        assertNull(message.seq)
        assertEquals(ME.toString(), message.authorId)
        assertEquals(7, UUID.fromString(message.clientMsgId).version())
        assertEquals(message.clientMsgId.lowercase(), message.clientMsgId)
        assertEquals(listOf(channel), scheduler.scheduled)
        assertTrue(api.createRequests.isEmpty())
    }

    @Test
    fun theQueueSendsInOrderAndTheServerCopyReplacesTheLocalOne() = runTest {
        api.seed(2)
        repository.refreshLatest(channel)
        repository.send(channel, "first")
        repository.send(channel, "second")

        assertEquals(DrainResult.Done, repository.drain(channel))

        assertEquals(listOf("first", "second"), api.createRequests.map { it.body })
        val messages = stored()
        assertEquals(listOf("m1", "m2", "first", "second"), messages.map { it.body })
        assertTrue(messages.all { it.status == MessageStatus.SENT })
        assertEquals(listOf(1L, 2L, 3L, 4L), messages.map { it.seq })
    }

    @Test
    fun aNetworkFailureKeepsTheMessagePendingAndTheRetryUsesTheSameClientMsgId() = runTest {
        repository.send(channel, "hello")
        api.createFailure = { IOException("offline") }

        assertEquals(DrainResult.Retry, repository.drain(channel))
        assertEquals(MessageStatus.PENDING, stored().single().status)

        api.createFailure = null
        assertEquals(DrainResult.Done, repository.drain(channel))

        assertEquals(1, api.createRequests.map { it.clientMsgId }.distinct().size)
        assertEquals(MessageStatus.SENT, stored().single().status)
    }

    @Test
    fun aLostAnswerDoesNotDuplicateTheMessage() = runTest {
        repository.send(channel, "hello")
        api.lostResponse = true

        assertEquals(DrainResult.Retry, repository.drain(channel))
        assertEquals(DrainResult.Done, repository.drain(channel))

        assertEquals(1, api.server.size)
        assertEquals(listOf("hello"), stored().map { it.body })
        assertEquals(MessageStatus.SENT, stored().single().status)
    }

    @Test
    fun aRefusedMessageFailsAndTheRestStillGoOut() = runTest {
        repository.send(channel, "refused")
        repository.send(channel, "fine")
        api.createFailure = { request -> if (request.body == "refused") httpError(403) else null }

        assertEquals(DrainResult.Done, repository.drain(channel))

        assertEquals(
            listOf("fine" to MessageStatus.SENT, "refused" to MessageStatus.FAILED),
            stored().map { it.body to it.status },
        )
    }

    @Test
    fun aServerErrorStopsThePassSoTheOrderHolds() = runTest {
        repository.send(channel, "first")
        repository.send(channel, "second")
        api.createFailure = { httpError(503) }

        assertEquals(DrainResult.Retry, repository.drain(channel))

        assertEquals(listOf("first"), api.createRequests.map { it.body })
        assertTrue(stored().all { it.status == MessageStatus.PENDING })
    }

    @Test
    fun aFailedMessageIsSentAgainWithItsClientMsgId() = runTest {
        repository.send(channel, "hello")
        api.createFailure = { httpError(403) }
        repository.drain(channel)
        val failed = stored().single()
        assertEquals(MessageStatus.FAILED, failed.status)

        api.createFailure = null
        repository.retry(failed.authorId, failed.clientMsgId)
        assertEquals(MessageStatus.PENDING, stored().single().status)
        assertEquals(listOf(channel, channel), scheduler.scheduled)
        repository.drain(channel)

        assertEquals(listOf(failed.clientMsgId, failed.clientMsgId), api.createRequests.map { it.clientMsgId.toString() })
        assertEquals(MessageStatus.SENT, stored().single().status)
    }

    /** Of a proxy: the message waits as after a 5xx. */
    @Test
    fun aRefusalWithoutACodeFailsNoMessage() = runTest {
        repository.send(channel, "hello")
        for (status in listOf(403, 404)) {
            api.createFailure = { bareError(status) }
            assertEquals(DrainResult.Retry, repository.drain(channel))
            assertEquals(MessageStatus.PENDING, stored().single().status)
        }
        api.createFailure = null
        repository.drain(channel)
        assertEquals(MessageStatus.SENT, stored().single().status)
    }

    @Test
    fun givingUpMarksWhatIsLeftAsNotSent() = runTest {
        repository.send(channel, "hello")

        api.createFailure = { IOException("offline") }
        assertEquals(DrainResult.Retry, repository.drain(channel))
        assertEquals(MessageStatus.PENDING, stored().single().status)
        assertEquals(DrainResult.Done, repository.drain(channel, last = true))

        assertEquals(MessageStatus.FAILED, stored().single().status)
    }

    @Test
    fun aCheckThatFailsAtTheLastAttemptLeavesTheMessageToRetry() = runTest {
        repository.send(channel, "hello")

        tokens.checkFailure = IllegalStateException("keys")
        assertEquals(DrainResult.Retry, repository.drain(channel))
        assertEquals(MessageStatus.PENDING, stored().single().status)
        assertEquals(DrainResult.Done, repository.drain(channel, last = true))
        assertEquals(MessageStatus.FAILED, stored().single().status)

        tokens.checkFailure = null
        repository.drain(channel)
        assertEquals("not by itself", emptyList<Any>(), api.createRequests)
        repository.retry(stored().single().authorId, stored().single().clientMsgId)
        repository.drain(channel)
        assertEquals(1, api.createRequests.size)
        assertEquals(MessageStatus.SENT, stored().single().status)
    }

    @Test
    fun anOpenFeedFollowsWhoIsSignedIn() = runTest {
        repository.send(channel, "mine")
        val shown = mutableListOf<List<String?>>()
        backgroundScope.launch { repository.observe(channel).collect { rows -> shown += rows.map { it.body } } }
        runCurrent()
        tokens.save(null)
        runCurrent()
        tokens.save(Tokens("a", "r"))
        tokens.noteUser("$ME")
        runCurrent()
        assertEquals(listOf(listOf("mine"), emptyList(), listOf("mine")), shown)
    }

    @Test
    fun blankTooLongOrSignedOutIsNotQueued() = runTest {
        assertEquals(SendResult.Invalid, repository.send(channel, "  \n "))
        assertEquals(SendResult.Invalid, repository.send(channel, "x".repeat(MESSAGE_BODY_MAX_LENGTH + 1)))
        assertEquals(SendResult.Queued, repository.send(channel, "x".repeat(MESSAGE_BODY_MAX_LENGTH)))

        tokens.noteSignOut()
        assertEquals(SendResult.SignedOut, repository.send(channel, "hello"))
        assertEquals(1, stored().size)
    }

    @Test
    fun authorNamesComeFromTheWorkspaceMembers() = runTest {
        workspaceApi.members = { listOf(member("Ada"), member("Me")) }

        repository.refreshMembers("team")

        assertEquals(
            mapOf(idOf("user:Ada").toString() to "Ada", ME.toString() to "Me"),
            repository.observeMemberNames("team").first(),
        )
    }

    @Test
    fun signingOutClearsTheFeedsAndStopsTheQueue() = runTest {
        api.seed(3)
        repository.refreshLatest(channel)
        repository.send(channel, "unsent")

        repository.onSignOut()

        assertTrue(stored().isEmpty())
        assertEquals(1, scheduler.cancelled)
    }

    /** The first of 1..7 that was not read since the connection came up, then the next one, and so on. */
    private fun unverified() = (1L..7L).filter { repository.unverifiedAt(channel, listOf(it)) != null }

    @Test
    fun pagesReadOnAConnectionAreCheckedUntilItDrops() = runTest {
        api.seed(7)
        repository.refreshLatest(channel)
        repository.noteConnection(ConnectionState.CONNECTED)
        assertEquals("read before it", (1L..7L).toList(), unverified())

        repository.refreshLatest(channel)
        assertEquals((1L..4L).toList(), unverified())
        repository.loadOlder(channel)
        assertEquals(listOf(1L), unverified())

        repository.noteConnection(ConnectionState.OFFLINE)
        repository.noteConnection(ConnectionState.CONNECTED)
        assertEquals((1L..7L).toList(), unverified())
    }

    @Test
    fun aPageThatWasOutAcrossADropIsNotChecked() = runTest {
        api.seed(7)
        repository.noteConnection(ConnectionState.CONNECTED)
        api.afterList = {
            repository.noteConnection(ConnectionState.RECONNECTING)
            repository.noteConnection(ConnectionState.CONNECTED)
        }

        repository.refreshLatest(channel)
        repository.loadOlder(channel)

        assertEquals((2L..7L).toList(), seqs())
        assertEquals((1L..7L).toList(), unverified())
    }

    @Test
    fun aWindowPageCountsOnlyOnceItIsNoted() = runTest {
        api.seed(7)
        repository.noteConnection(ConnectionState.CONNECTED)
        val removals = repository.removals(channel)
        val page = repository.readWindowAround(channel, 4, 2)
        assertEquals((1L..7L).toList(), unverified())

        repository.noteRead(channel, page, removals)
        assertEquals(listOf(1L, 2L, 5L, 6L, 7L), unverified())

        repository.removeChannels(listOf(channel))
        repository.noteRead(channel, page, removals)
        assertEquals("the channel was removed", (1L..7L).toList(), unverified())
    }

    /** [channel] was read on this connection, and could not be read since. */
    private suspend fun readAndBehind() {
        api.seed(3)
        repository.noteConnection(ConnectionState.CONNECTED)
        repository.refreshLatest(channel)
        api.listFailure = { IOException("offline") }
        assertTrue(runCatching { repository.catchUp(channel) }.isFailure)
        assertEquals(setOf(channel), repository.behind.value)
        assertEquals(setOf(channel), repository.caughtUp.value.keys)
    }

    @Test
    fun aChannelDeletedBeforeAnotherFailsIsForgotten() = runTest {
        readAndBehind()
        dao.afterClear = { dao.deleteChannelFailure = IOException("disk") }

        assertTrue(runCatching { repository.removeChannels(listOf(channel, "another")) }.isFailure)

        assertTrue(stored().isEmpty())
        assertTrue(repository.behind.value.isEmpty())
        assertTrue(repository.caughtUp.value.isEmpty())
    }

    @Test
    fun aChannelThatWasLeftIsForgottenOnlyOnceItIsDeleted() = runTest {
        readAndBehind()
        dao.deleteChannelFailure = IOException("disk")
        assertTrue(runCatching { repository.leaveChannel(channel) { _, delete ->
                delete(null)
                true
            } }.isFailure)
        assertEquals(setOf(channel), repository.behind.value)

        dao.deleteChannelFailure = null
        assertTrue(repository.leaveChannel(channel) { _, delete ->
                delete(null)
                true
            })

        assertTrue(repository.behind.value.isEmpty())
        assertTrue(repository.caughtUp.value.isEmpty())
    }

    @Test
    fun aRemovalAndASignOutForgetWhatWasChecked() = runTest {
        api.seed(3)
        repository.noteConnection(ConnectionState.CONNECTED)
        for (end in listOf<suspend () -> Unit>({ repository.removeChannels(listOf(channel)) }, { repository.onSignOut() })) {
            repository.refreshLatest(channel)
            assertEquals((4L..7L).toList(), unverified())

            end()

            assertEquals((1L..7L).toList(), unverified())
        }
    }

    @Test
    fun anEventThatRoomDidNotTakeMakesItsChannelDoubtful() = runTest {
        api.seed(3)
        repository.noteConnection(ConnectionState.CONNECTED)
        repository.refreshLatest(channel)
        dao.afterUpsert = { throw IOException("disk") }

        val change = api.server[1].copy(body = "", version = 2)
        assertTrue(runCatching { repository.applyLive(change) }.isFailure)

        assertEquals((1L..7L).toList(), unverified())
    }

    @Test
    fun anAnswerFromBeforeADoubtIsNotChecked() = runTest {
        api.seed(3)
        repository.noteConnection(ConnectionState.CONNECTED)
        api.afterList = { repository.doubt(channel) }
        repository.refreshLatest(channel)
        assertEquals("a page", (1L..7L).toList(), unverified())
        api.afterList = null
        repository.refreshLatest(channel)

        repository.send(channel, "mine")
        api.createFailure = {
            repository.doubt(channel)
            null
        }
        repository.drain(channel)
        assertEquals(listOf(1L, 2L, 3L, 4L), seqs())
        assertEquals("an own send", (1L..7L).toList(), unverified())
    }
}
