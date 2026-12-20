package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.chats.ChangeResult
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Editing and deleting one's own messages (UL-519). */
class MessageEditTest {
    private val dao = FakeMessageDao()
    private val api = FakeMessagesApi(pageSize = 10)
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val repository = MessageRepository(dao, SessionApi(api), SessionApi(FakeWorkspaceApi()), users, FakeSendScheduler(), Clock { 1_765_000_000_000L }, signedInStore().signIns)
    private val channel = CHANNEL.toString()

    private suspend fun mine(): MessageEntity = repository.observe(channel).first().single { it.authorId == ME.toString() }

    /** One message by Ada (seq 1) and one by the user (seq 2), both on the server and stored. */
    private suspend fun feed() {
        api.server += serverMessage(1)
        api.server += serverMessage(2, author = ME, body = "mine")
        repository.refreshLatest(channel)
    }

    @Test
    fun anEditShowsAtOnceAndTakesTheServersVersion() = runTest {
        feed()
        var shownBeforeTheAnswer: String? = null
        api.changeFailure = {
            shownBeforeTheAnswer = mine().body
            null
        }

        val result = repository.edit(ME.toString(), mine().clientMsgId, "mine, edited")

        assertEquals("mine, edited", shownBeforeTheAnswer)
        assertEquals(ChangeResult.Done, result)
        assertEquals("mine, edited", mine().body)
        assertEquals(2, mine().version)
        assertNotNull(mine().editedAt)
        // The edit names the version it was made on, so a concurrent one is caught (409).
        assertEquals(1, api.updates.single().version)
    }

    @Test
    fun aRefusedEditGoesBack() = runTest {
        feed()
        api.changeFailure = { httpError(403) }

        assertEquals(ChangeResult.Forbidden, repository.edit(ME.toString(), mine().clientMsgId, "changed"))

        assertEquals("mine", mine().body)
        assertEquals(null, mine().editedAt)
    }

    @Test
    fun offlineTheEditGoesBackAndSaysSo() = runTest {
        feed()
        api.changeFailure = { IOException("offline") }

        assertEquals(ChangeResult.Offline, repository.edit(ME.toString(), mine().clientMsgId, "changed"))
        assertEquals("mine", mine().body)
    }

    @Test
    fun anEditMadeElsewhereFirstIsAConflictAndTheNewerTextShows() = runTest {
        feed()
        // Edited from the web meanwhile: the server is at version 2, the device still at 1.
        val index = api.server.indexOfFirst { it.authorId == ME }
        api.server[index] = api.server[index].copy(body = "edited on the web", version = 2)

        assertEquals(ChangeResult.Conflict, repository.edit(ME.toString(), mine().clientMsgId, "edited here"))

        assertEquals("edited on the web", mine().body)
        assertEquals(2, mine().version)
    }

    @Test
    fun aNewerLiveCopyIsNotRolledBack() = runTest {
        feed()
        val before = mine()
        // A live update (version 2) lands while the edit is refused.
        api.changeFailure = {
            dao.upsert(listOf(before.copy(body = "live", version = 2)))
            httpError(500)
        }

        assertEquals(ChangeResult.Unavailable, repository.edit(ME.toString(), before.clientMsgId, "mine 2"))

        assertEquals("live", mine().body)
    }

    @Test
    fun blankTooLongOrUnchangedSendsNothing() = runTest {
        feed()
        val id = mine().clientMsgId

        assertEquals(ChangeResult.Invalid, repository.edit(ME.toString(), id, " "))
        assertEquals(ChangeResult.Invalid, repository.edit(ME.toString(), id, "x".repeat(MESSAGE_BODY_MAX_LENGTH + 1)))
        assertEquals(ChangeResult.Done, repository.edit(ME.toString(), id, "mine"))
        assertTrue(api.updates.isEmpty())
    }

    @Test
    fun aDeleteLeavesATombstone() = runTest {
        feed()

        assertEquals(ChangeResult.Done, repository.delete(ME.toString(), mine().clientMsgId))

        assertTrue(mine().deleted)
        assertEquals("", mine().body)
        assertEquals(2, mine().version)
    }

    @Test
    fun aRefusedDeleteBringsTheMessageBack() = runTest {
        feed()
        api.changeFailure = { httpError(403) }

        assertEquals(ChangeResult.Forbidden, repository.delete(ME.toString(), mine().clientMsgId))

        assertFalse(mine().deleted)
        assertEquals("mine", mine().body)
    }

    @Test
    fun aMessageThatNeverWentOutIsDeletedOnTheDeviceOnly() = runTest {
        repository.send(channel, "unsent")
        val local = mine()

        assertEquals(ChangeResult.Done, repository.delete(ME.toString(), local.clientMsgId))

        assertTrue(repository.observe(channel).first().isEmpty())
        assertTrue(api.server.isEmpty())
    }

    @Test
    fun aMessageDeletedElsewhereIsGone() = runTest {
        feed()
        api.server.removeAll { it.authorId == ME }

        assertEquals(ChangeResult.Gone, repository.edit(ME.toString(), mine().clientMsgId, "changed"))
        assertEquals("mine", mine().body)
    }

    @Test
    fun theUserIdIsKnownForOwnership() = runTest {
        assertEquals(ME.toString(), repository.observeCurrentUserId().first())
        users.user.value = null
        runCurrent()
        assertEquals(null, repository.observeCurrentUserId().first())
    }
}
