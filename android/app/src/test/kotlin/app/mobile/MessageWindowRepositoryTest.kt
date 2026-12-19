package app.mobile

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.LiveMessage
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

@OptIn(ExperimentalCoroutinesApi::class)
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

    /** Runs [meanwhile] while a join of 90..200 has read Room's run, 198..200, and not written yet. */
    private suspend fun TestScope.joinMeanwhile(meanwhile: suspend () -> Unit): Boolean {
        api.seed(200)
        messages.refreshLatest(channel)
        val rows = (90L..200L).map { messages.entityFromWire(serverMessage(it)) }
        val gate = CompletableDeferred<Unit>()
        var held = false
        dao.afterSeqs = {
            if (!held) {
                held = true
                gate.await()
            }
        }
        val join = async { messages.joinWindow(channel, rows, hasMoreBefore = true) }
        runCurrent()
        val other = launch { meanwhile() }
        runCurrent()
        gate.complete(Unit)
        other.join()
        return join.await()
    }

    private suspend fun assertOneRun(expected: LongRange) = assertEquals(expected.toList(), dao.seqs(channel))

    @Test
    fun aRefreshThatReplacesTheRunDuringAJoinLeavesNoHole() = runTest {
        joinMeanwhile {
            api.server += (201L..400L).map { serverMessage(it) }
            messages.refreshLatest(channel)
        }
        assertOneRun(398L..400L)
    }

    @Test
    fun aCatchUpThatResetsTheRunDuringAJoinLeavesNoHole() = runTest {
        joinMeanwhile {
            api.server += (201L..400L).map { serverMessage(it) }
            messages.catchUp(channel)
        }
        assertOneRun(398L..400L)
    }

    @Test
    fun aChannelRemovedDuringAJoinLeavesNothingBehind() = runTest {
        joinMeanwhile { messages.removeChannels(listOf(channel)) }
        assertTrue(dao.messages.value.isEmpty())
        assertNull(dao.history(channel))
    }

    @Test
    fun aSignOutDuringAJoinLeavesNothingBehind() = runTest {
        joinMeanwhile { messages.onSignOut() }
        assertTrue(dao.messages.value.isEmpty())
        assertNull(dao.history(channel))
    }

    @Test
    fun anAnswerStoredDuringARemovalOrASignOutLeavesNothingBehind() = runTest {
        val removals = listOf<suspend () -> Unit>({ messages.removeChannels(listOf(channel)) }, { messages.onSignOut() })
        for (removal in removals) {
            val row = messages.entityFromWire(serverMessage(90))
            dao.upsert(listOf(row))
            dao.afterFind = {
                dao.afterFind = {}
                launch { removal() }
                runCurrent()
            }
            messages.storeWindowAnswer(row.copy(body = "edited", version = row.version + 1))
            runCurrent()
            assertTrue(dao.messages.value.isEmpty())
        }
    }

    @Test
    fun aWindowReadBeforeItsChannelWasRemovedNeverJoins() = runTest {
        val rows = (90L..92L).map { messages.entityFromWire(serverMessage(it)) }
        val beforeRemoval = messages.removals(channel)
        messages.removeChannels(listOf(channel.uppercase()))
        assertFalse(messages.joinWindow(channel, rows, hasMoreBefore = true, removals = beforeRemoval))
        val beforeSignOut = messages.removals(channel)
        messages.onSignOut()
        assertFalse(messages.joinWindow(channel, rows, hasMoreBefore = true, removals = beforeSignOut))
        assertTrue(dao.messages.value.isEmpty())
        // Back in the channel, a window read since then joins again.
        assertTrue(messages.joinWindow(channel, rows, hasMoreBefore = true, removals = messages.removals(channel)))
    }

    @Test
    fun aLiveCopyWithAMalformedSeqReachesNobody() = runTest {
        val received = mutableListOf<LiveMessage>()
        backgroundScope.launch { messages.liveMessages.collect { received += it } }
        runCurrent()
        for (kind in LiveMessageKind.entries) messages.receiveLive(kind, serverMessage(5).copy(seq = "five"))
        messages.receiveLive(LiveMessageKind.UPDATED, serverMessage(6))
        runCurrent()
        assertEquals(listOf("6"), received.map { it.message.seq })
    }
}
