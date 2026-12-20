package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.chats.DrainResult
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MessageRepository
import app.mobile.chats.SendResult
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID

class MessageRepositoryTest {
    private val dao = FakeMessageDao()
    private val api = FakeMessagesApi(pageSize = 3)
    private val workspaceApi = FakeWorkspaceApi()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val scheduler = FakeSendScheduler()
    private var now = 1_765_000_000_000L
    private val repository = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, scheduler, Clock { now++ }, signedInStore().signIns)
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
    fun blankTooLongOrSignedOutIsNotQueued() = runTest {
        assertEquals(SendResult.Invalid, repository.send(channel, "  \n "))
        assertEquals(SendResult.Invalid, repository.send(channel, "x".repeat(MESSAGE_BODY_MAX_LENGTH + 1)))
        assertEquals(SendResult.Queued, repository.send(channel, "x".repeat(MESSAGE_BODY_MAX_LENGTH)))

        users.user.value = null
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
}
