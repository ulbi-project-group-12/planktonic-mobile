package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.data.local.WorkspaceEntity
import app.mobile.workspace.InvitePreview
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.Workspace
import app.mobile.workspace.WorkspaceRepository
import app.mobile.workspace.WorkspaceResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class WorkspaceRepositoryTest {
    private val dao = FakeWorkspaceDao()
    private val current = MemoryCurrentWorkspaceStore()
    private val pending = PendingInvite()
    private val workspaceApi = FakeWorkspaceApi()
    private val inviteApi = FakeInviteApi()
    private val repository = WorkspaceRepository(dao, current, pending, SessionApi(workspaceApi), SessionApi(inviteApi), signedInStore().signIns)
    private val token = "invite-token-0123456789"

    @Test
    fun refreshStoresTheListAndPicksTheFirstWhenNothingIsStored() = runTest {
        workspaceApi.list = { listOf(workspace("core"), workspace("mobile")) }
        repository.refresh()

        assertEquals(listOf(Workspace("core", "Core"), Workspace("mobile", "Mobile")), repository.workspaces.first())
        assertEquals("core", current.slug.value)
        assertEquals(Workspace("core", "Core"), repository.current.first())
    }

    @Test
    fun theStoredWorkspaceIsRestoredWhileTheUserStillBelongsToIt() = runTest {
        current.set("mobile")
        workspaceApi.list = { listOf(workspace("core"), workspace("mobile")) }
        repository.refresh()

        assertEquals("mobile", repository.current.first()?.slug)
    }

    @Test
    fun aStoredWorkspaceTheUserLeftFallsBackToTheFirst() = runTest {
        current.set("gone")
        workspaceApi.list = { listOf(workspace("core")) }
        repository.refresh()

        assertEquals("core", current.slug.value)
    }

    @Test
    fun offlineTheStoredListStillShows() = runTest {
        workspaceApi.list = { listOf(workspace("core")) }
        repository.refresh()
        workspaceApi.list = { throw IOException("offline") }

        try {
            repository.refresh()
        } catch (_: IOException) {
        }
        assertEquals(listOf(Workspace("core", "Core")), repository.workspaces.first())
    }

    @Test
    fun switchingChecksAccessAndA403ResetsToTheFirst() = runTest {
        workspaceApi.list = { listOf(workspace("core"), workspace("mobile")) }
        repository.refresh()

        assertEquals(WorkspaceResult.Success("mobile"), repository.select("mobile"))
        assertEquals("mobile", current.slug.value)

        workspaceApi.get = { throw httpError(403) }
        workspaceApi.list = { listOf(workspace("core")) }
        assertEquals(WorkspaceResult.Forbidden, repository.select("mobile"))
        assertEquals("core", current.slug.value)
    }

    @Test
    fun aRefusalWithoutACodeChangesNoChoice() = runTest {
        workspaceApi.list = { listOf(workspace("core"), workspace("mobile")) }
        repository.refresh()
        repository.select("mobile")
        for (status in listOf(403, 404)) {
            workspaceApi.get = { throw bareError(status) }
            assertEquals(WorkspaceResult.Unavailable, repository.select("mobile"))
            assertEquals("mobile", current.slug.value)
        }
    }

    /** Another choice was made while the refused one was asked about, or while the list was read after it. */
    @Test
    fun aLateRefusalChangesNothingOnceTheChoiceIsNotWanted() = runTest {
        workspaceApi.list = { listOf(workspace("core"), workspace("mobile"), workspace("design")) }
        repository.refresh()
        for (status in listOf(403, 404)) {
            var isWanted = true
            workspaceApi.get = {
                repository.switchTo("mobile")
                isWanted = false
                throw httpError(status)
            }
            repository.select("design") { isWanted }
            assertEquals("mobile", current.slug.value)
        }
        workspaceApi.get = { throw httpError(403) }
        workspaceApi.list = {
            runBlocking { repository.switchTo("mobile") }
            throw IOException("offline")
        }
        repository.select("design")
        assertEquals("mobile", current.slug.value)
        workspaceApi.list = { throw IOException("offline") }
        repository.select("design")
        assertEquals("nobody chose meanwhile", "core", current.slug.value)
    }

    @Test
    fun aCreatedWorkspaceIsStoredAndOpened() = runTest {
        workspaceApi.list = { listOf(workspace("core")) }
        repository.refresh()

        assertEquals(WorkspaceResult.Success("design"), repository.create(" Design ", "design"))
        assertEquals(listOf("core", "design"), repository.workspaces.first().map { it.slug })
        assertEquals("design", current.slug.value)
    }

    @Test
    fun creationErrorsMapToResults() = runTest {
        workspaceApi.create = {
            throw httpError(409, """{"statusCode":409,"code":"workspace.slug_taken","issues":[{"path":"slug","code":"workspace.slug_taken"}]}""")
        }
        assertEquals(WorkspaceResult.SlugTaken, repository.create("Core", "core"))

        workspaceApi.create = {
            throw httpError(400, """{"statusCode":400,"code":"validation.failed","issues":[{"path":"slug","code":"workspace.slug_reserved"}]}""")
        }
        assertEquals(WorkspaceResult.Invalid("workspace.slug_reserved"), repository.create("Create", "create"))

        workspaceApi.create = { throw IOException("offline") }
        assertEquals(WorkspaceResult.Offline, repository.create("Core", "core"))
        assertNull(current.slug.value)
    }

    @Test
    fun anInvitationIsPreviewedThenAcceptedAndOpened() = runTest {
        pending.set(token)
        val (preview, result) = repository.previewInvite(token)
        assertEquals(InvitePreview("Mobile team", "mobile", admin = false), preview)
        assertEquals(WorkspaceResult.Success("mobile"), result)

        workspaceApi.list = { listOf(workspace("core"), workspace("mobile")) }
        assertEquals(WorkspaceResult.Success("mobile"), repository.acceptInvite(token))

        assertEquals(listOf(token), inviteApi.accepted)
        assertNull("the token is forgotten once used", pending.token.value)
        assertEquals("mobile", current.slug.value)
    }

    @Test
    fun aUsedOrExpiredInvitationSaysWhich() = runTest {
        inviteApi.get = { throw httpError(410, """{"statusCode":410,"code":"invite.consumed"}""") }
        assertEquals(WorkspaceResult.InviteGone("invite.consumed"), repository.previewInvite(token).second)

        inviteApi.accept = { throw httpError(404, """{"statusCode":404,"code":"invite.not_found"}""") }
        assertEquals(WorkspaceResult.NotFound, repository.acceptInvite(token))
    }

    @Test
    fun signOutClearsTheAccountsWorkspacesButKeepsAPendingInvitation() = runTest {
        workspaceApi.list = { listOf(workspace("core")) }
        repository.refresh()
        pending.set(token)

        repository.onSignOut()

        assertEquals(emptyList<Workspace>(), repository.workspaces.first())
        assertNull(current.slug.value)
        assertEquals(token, pending.token.value)
    }

    /** UL-621: the first load of the app answers while the list for an invitation is on its way. */
    @Test
    fun aListForAnInvitationLeavesTheWorkspaceOpenedMeanwhile() = runTest {
        workspaceApi.list = {
            dao.rows.value = listOf(WorkspaceEntity("team", "1", "Team", 0))
            current.set("team")
            listOf(workspace("fresh"), workspace("other"))
        }

        assertEquals(workspace("other").id.toString(), repository.find("other"))

        assertEquals("team", current.slug.value)
        assertEquals("team", repository.current.first()?.slug)
    }
}
