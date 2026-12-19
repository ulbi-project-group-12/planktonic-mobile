package app.mobile

import app.mobile.chats.MessageRepository
import app.mobile.chats.WindowChangeResult
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageWindowRepositoryTest {
    private val workspaceApi = FakeWorkspaceApi()
    private val api = FakeMessagesApi(pageSize = 3)
    private val dao = FakeMessageDao()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(dao, api, workspaceApi, users, FakeSendScheduler(), Clock { 1_765_000_000_000L })
    private val channel = CHANNEL.toString()

    @Test
    fun anAroundReadAnswersTheWindowWithoutTouchingRoom() = runTest {
        api.seed(200)

        val page = messages.readWindowAround(channel, 50, 20)

        assertEquals((40L..59L).toList(), page.messages.map { it.seq })
        assertTrue(page.hasMoreBefore)
        assertTrue(page.hasMoreAfter)
        assertNull(messages.seqRange(channel))
    }

    @Test
    fun anAbsentHasMoreAfterMeansUnknownNotTheLiveEnd() = runTest {
        api.seed(20)
        api.omitHasMoreAfter = true

        val page = messages.readWindowAround(channel, 20, 20)

        assertTrue(page.hasMoreAfter)
    }

    @Test
    fun onlyAWindowTouchingTheRunJoinsRoom() = runTest {
        api.seed(200)
        messages.refreshLatest(channel)
        assertEquals(198L..200L, messages.seqRange(channel)?.let { it.first..it.last })

        val detached = (190L..192L).map { messages.entityFromWire(serverMessage(it)) }
        assertFalse(messages.joinWindow(channel, detached, hasMoreBefore = true))
        assertEquals(listOf(198L, 199L, 200L), dao.seqs(channel))

        val adjacent = (195L..197L).map { messages.entityFromWire(serverMessage(it)) }
        assertTrue(messages.joinWindow(channel, adjacent, hasMoreBefore = true))
        assertEquals((195L..200L).toList(), dao.seqs(channel))
    }

    @Test
    fun aJoinInsideTheRunKeepsWhetherTheRunHasOlderMessages() = runTest {
        api.seed(200)
        messages.refreshLatest(channel)
        assertTrue(dao.history(channel)?.hasMoreBefore == true)
        val overlapping = (199L..200L).map { messages.entityFromWire(serverMessage(it)) }

        assertTrue(messages.joinWindow(channel, overlapping, hasMoreBefore = false))

        assertTrue(dao.history(channel)?.hasMoreBefore == true)
    }

    @Test
    fun aWindowWithAHoleInsideNeverJoinsRoom() = runTest {
        val rows = listOf(10L, 11L, 13L).map { messages.entityFromWire(serverMessage(it)) }

        assertFalse(messages.joinWindow(channel, rows, hasMoreBefore = true))
        assertNull(messages.seqRange(channel))
    }

    @Test
    fun aWindowEditAndDeleteUseTheServerCopy() = runTest {
        api.server += serverMessage(11, author = ME)
        val before = messages.entityFromWire(api.server.single())

        val edited = messages.editWindow(before, "edited")
        assertTrue(edited is WindowChangeResult.Done)
        assertEquals("edited", (edited as WindowChangeResult.Done).message?.body)
        assertEquals(2, edited.message?.version)

        val deleted = messages.deleteWindow(edited.message ?: before)
        assertTrue(deleted is WindowChangeResult.Done)
        assertTrue((deleted as WindowChangeResult.Done).message?.deleted == true)
    }
}
