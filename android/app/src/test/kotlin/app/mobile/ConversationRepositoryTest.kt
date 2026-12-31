package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.Tokens
import app.mobile.chats.Conversation
import app.mobile.chats.ConversationRepository
import app.mobile.chats.Listed
import app.mobile.data.local.ConversationEntity
import app.mobile.chats.Member
import app.mobile.chats.OpenResult
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.OffsetDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationRepositoryTest {
    private val AT = java.time.OffsetDateTime.parse("2026-12-10T10:00:00Z")
    private val dao = FakeConversationDao()
    private val channelsApi = FakeChannelsApi()
    private val workspaceApi = FakeWorkspaceApi()
    private val users = FakeCurrentUserDao()
    private val repository = ConversationRepository(dao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), signedInStore().signIns)

    @Test
    fun channelsComeUnderTheirProjectsThenDirectMessagesThenGroups() = runTest {
        workspaceApi.projects = { listOf(project("CORE"), project("WEB")) }
        channelsApi.channels = { key ->
            when (key) {
                "CORE" -> listOf(channel("general"), channel("leads", "PRIVATE"))
                else -> listOf(channel("frontend"))
            }
        }
        channelsApi.directMessages = { listOf(directMessage("Ada"), directMessage("Grace", active = false)) }
        channelsApi.groups = { listOf(groupConversation("Ada", "Alan")) }

        repository.refresh("team")

        assertEquals(
            listOf(
                Conversation(idOf("general").toString(), ConversationKind.CHANNEL, "general", projectKey = "CORE", projectName = "Core", lastReadSeq = 0, unreadCount = 0, mentionCount = 0),
                Conversation(idOf("leads").toString(), ConversationKind.CHANNEL, "leads", isPrivate = true, projectKey = "CORE", projectName = "Core", lastReadSeq = 0, unreadCount = 0, mentionCount = 0),
                Conversation(idOf("frontend").toString(), ConversationKind.CHANNEL, "frontend", projectKey = "WEB", projectName = "Web", lastReadSeq = 0, unreadCount = 0, mentionCount = 0),
                Conversation(idOf("dm:Ada").toString(), ConversationKind.DIRECT, "Ada", lastReadSeq = 0, unreadCount = 0, mentionCount = 0),
                Conversation(idOf("dm:Grace").toString(), ConversationKind.DIRECT, "Grace", active = false, lastReadSeq = 0, unreadCount = 0, mentionCount = 0),
                Conversation(idOf("group:Ada, Alan").toString(), ConversationKind.GROUP, "Ada, Alan", lastReadSeq = 0, unreadCount = 0, mentionCount = 0),
            ),
            repository.observe("team").first(),
        )
    }

    @Test
    fun archivedChannelsAreMarkedAndStrayConversationTypesAreLeftOut() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general"), channel("old", archivedAt = OffsetDateTime.parse("2026-11-01T10:00:00Z")), channel("stray", "DM"), channel("later", "FORUM"))
        }

        repository.refresh("team")

        assertEquals(listOf("general" to false, "old" to true), repository.observe("team").first().map { it.name to it.archived })
    }

    @Test
    fun theServerReadStateIsStoredWithTheConversation() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general").copy(lastReadSeq = "7", unreadCount = 3, mentionCount = 2)) }

        repository.refresh("team")

        val stored = repository.observe("team").first().single()
        assertEquals(7L, stored.lastReadSeq)
        assertEquals(3, stored.unreadCount)
        assertEquals(2, stored.mentionCount)
    }

    /** A direct message that is opened again. */
    @Test
    fun aConversationThatIsListedAlreadyKeepsItsRow() = runTest {
        channelsApi.directMessages = { listOf(directMessage("Ada").copy(lastReadSeq = "7", unreadCount = 3, mentionCount = 2)) }
        repository.refresh("team")
        val before = repository.observe("team").first()
        assertEquals(3, before.single().unreadCount)

        repository.addCreated("team", idOf("dm:Ada").toString(), ConversationKind.DIRECT, "Ada")

        assertEquals(before, repository.observe("team").first())
    }

    /** The next account, or the same one, may be in it. */
    @Test
    fun aConversationRemovedBeforeASignOutIsListedAgainAfterIt() = runTest {
        channelsApi.directMessages = { listOf(directMessage("Ada")) }
        repeat(3) { repository.refresh("team") }
        repository.removeChannels(listOf(idOf("dm:Ada").toString()))
        repository.onSignOut()

        repository.refresh("team")

        assertEquals(listOf("Ada"), repository.observe("team").first().map { it.name })
    }

    /** Whether or not the list can be read again after `channel:removed`. */
    @Test
    fun aListAskedBeforeTheRemovalDoesNotBringTheChannelBackButALaterOneDoes() = runTest {
        lists("9", 3)
        repository.refresh("team")
        val answer = channelsApi.channels
        val held = CompletableDeferred<Unit>()
        channelsApi.channels = { key -> answer(key).also { held.await() } }
        val asked = async { repository.refresh("team") }
        runCurrent()

        repository.removeChannels(listOf(CHANNEL.toString()))
        held.complete(Unit)
        asked.await()
        assertTrue(repository.observe("team").first().isEmpty())

        // The access was given back.
        channelsApi.channels = answer
        repository.refresh("team")
        assertEquals(ChannelUnread(9, 3, 0), repository.observeUnread(CHANNEL.toString()).first())
    }

    @Test
    fun aReloadMergesAMessageThatArrivedWhileItWasInFlight() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general")) }
        repository.refresh("team")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        channelsApi.channels = {
            entered.complete(Unit)
            release.await()
            listOf(channel("general").copy(lastReadSeq = "4", unreadCount = 1))
        }

        val reload = async { repository.refresh("team") }
        entered.await()
        repository.applyMessage(idOf("general").toString(), 6, own = false)
        release.complete(Unit)
        reload.await()

        val stored = repository.observe("team").first().single()
        // The server's pointer moved to 4, but the live seq 6 keeps the unread tail long.
        assertEquals(4L, stored.lastReadSeq)
        assertEquals(2, stored.unreadCount)
    }

    @Test
    fun aReloadMergesAReadThatArrivedWhileItWasInFlight() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general").copy(unreadCount = 5)) }
        repository.refresh("team")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        channelsApi.channels = {
            entered.complete(Unit)
            release.await()
            listOf(channel("general").copy(unreadCount = 5))
        }

        val reload = async { repository.refresh("team") }
        entered.await()
        repository.applyRead(idOf("general").toString(), 5, unreadCount = 0, mentionCount = 0)
        release.complete(Unit)
        reload.await()

        val stored = repository.observe("team").first().single()
        assertEquals(5L, stored.lastReadSeq)
        assertEquals(0, stored.unreadCount)
    }

    @Test
    fun aRefreshReplacesTheWorkspaceListAndLeavesOthersAlone() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general"), channel("random")) }
        repository.refresh("team")
        repository.refresh("other")

        channelsApi.channels = { listOf(channel("general")) }
        repository.refresh("team")

        assertEquals(listOf("general"), repository.observe("team").first().map { it.name })
        assertEquals(listOf("general", "random"), repository.observe("other").first().map { it.name })
    }

    @Test
    fun conversationsOfALeftWorkspaceArePruned() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general")) }
        repository.refresh("gone")
        dao.joined = setOf("team")

        repository.refresh("team")

        assertTrue(repository.observe("gone").first().isEmpty())
    }

    @Test
    fun offlineTheStoredListStaysAndTheErrorReachesTheCaller() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general")) }
        repository.refresh("team")
        channelsApi.directMessages = { throw IOException("offline") }

        val failed = runCatching { repository.refresh("team") }

        assertTrue(failed.exceptionOrNull() is IOException)
        assertEquals(listOf("general"), repository.observe("team").first().map { it.name })
    }

    @Test
    fun membersLeaveOutTheUserAndAreSortedByName() = runTest {
        users.user.value = CurrentUserEntity(idOf("user:Me").toString(), "me@example.com", "Me", true, null, "UTC")
        workspaceApi.members = { listOf(member("grace"), member("Me"), member("Ada")) }

        assertEquals(
            listOf(Member(idOf("user:Ada").toString(), "Ada"), Member(idOf("user:grace").toString(), "grace")),
            repository.members("team"),
        )
    }

    @Test
    fun openingADirectMessageReturnsItsChannelWithoutWaitingForTheList() = runTest {
        val ada = idOf("user:Ada")
        workspaceApi.projects = { error("the list is the caller's to read") }

        val result = repository.openDirectMessage("team", ada.toString())

        assertEquals(OpenResult.Opened(idOf("dm:$ada").toString()), result)
        assertEquals(listOf("team" to ada), channelsApi.opened)
    }

    @Test
    fun openingFailuresAreTold() = runTest {
        val ada = idOf("user:Ada").toString()

        channelsApi.open = { throw httpError(403, """{"statusCode":403,"code":"channel.dm_self"}""") }
        assertEquals(OpenResult.Forbidden, repository.openDirectMessage("team", ada))

        channelsApi.open = { throw IOException("offline") }
        assertEquals(OpenResult.Offline, repository.openDirectMessage("team", ada))

        for (error in listOf(httpError(500), bareError(403), bareError(404))) {
            channelsApi.open = { throw error }
            assertEquals(OpenResult.Unavailable, repository.openDirectMessage("team", ada))
        }
    }

    @Test
    fun aListAnswerOfTheOldAccountIsNotStored() = runTest {
        val store = signedInStore()
        val repository = ConversationRepository(dao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), store.signIns)
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            store.save(Tokens("other-access", "other-refresh"))
            listOf(channel("general"))
        }

        val refused = runCatching { repository.refresh("team") }.exceptionOrNull()

        assertTrue("$refused", refused is SignInChangedException)
        assertTrue(dao.rows.value.isEmpty())
    }

    @Test
    fun anAccountChangeCannotInterleaveWithTheCheckedMarkWrite() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general")) }
        repository.refresh("team")
        val channelId = idOf("general").toString()
        val store = signedInStore()
        val reads = FakeReadStateApi()
        val lockedRepository = ConversationRepository(dao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(reads), store.signIns)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var first = true
        dao.beforeApplyRead = {
            if (first) {
                first = false
                entered.complete(Unit)
                release.await()
            }
        }
        val signIn = checkNotNull(store.session.value).signIn

        val mark = async { lockedRepository.markRead(channelId, 5, signIn) }
        entered.await()
        val order = mutableListOf<String>()
        val accountChange = async {
            store.signIns.change {
                order += "account"
                store.save(Tokens("other-access", "other-refresh"))
            }
        }
        runCurrent()

        // The write is inside the same lock, so the account change is still waiting.
        assertEquals(emptyList<String>(), order)
        assertEquals("access", store.tokens.value?.accessToken)

        release.complete(Unit)
        assertTrue(mark.await())
        accountChange.await()
        assertEquals(listOf("account"), order)
        assertEquals(5L, dao.rows.value.single().lastReadSeq)
    }

    @Test
    fun anArchivedChannelIsStoredMarkedAndKeepsItsReadState() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general", archivedAt = AT).copy(lastReadSeq = "4", unreadCount = 2, mentionCount = 1)) }

        repository.refresh("team")

        val id = idOf("general").toString()
        assertEquals(true, repository.observe("team").first().single().archived)
        assertEquals(Listed(ChannelUnread(4, 2, 1), archived = true), repository.observeListed(id).first())
        assertEquals(setOf(id), repository.countedChannels())
    }

    @Test
    fun aRestoredChannelLosesTheMark() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general", archivedAt = AT)) }
        repository.refresh("team")
        channelsApi.channels = { listOf(channel("general")) }
        repository.refresh("team")

        assertEquals(false, repository.observe("team").first().single().archived)
    }

    @Test
    fun aListAskedBeforeTheArchivingAndAnsweredAfterItNeverUnlistsTheChannel() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        val held = CompletableDeferred<Unit>()
        var asked = 0
        channelsApi.channels = {
            if (asked++ == 0) {
                listOf(channel("general")).also { held.await() }
            } else {
                listOf(channel("general", archivedAt = AT))
            }
        }
        val id = idOf("general").toString()
        dao.insert(listOf(ConversationEntity("team", id, ConversationKind.CHANNEL, "general", false, true, "CORE", "Core", 0, 0, 0, 0)))
        val older = async { repository.refresh("team") }
        runCurrent()
        repository.refresh("team")
        held.complete(Unit)
        older.await()

        assertEquals(true, repository.observe("team").first().single().archived)
        // Never gone from a list, so never listed anew.
        assertEquals(0, repository.listings(id))
    }

    @Test
    fun signingOutClearsEveryWorkspace() = runTest {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general").copy(unreadCount = 5, mentionCount = 2)) }
        repository.refresh("team")
        val id = idOf("general").toString()
        assertEquals(ChannelUnread(0, 5, 2), repository.observeUnread(id).first())

        repository.onSignOut()

        assertTrue(dao.rows.value.isEmpty())
        assertEquals(null, repository.observeUnread(id).first())
    }

    private fun lists(lastReadSeq: String, unreadCount: Int) {
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = lastReadSeq, unreadCount = unreadCount)) }
    }

    @Test
    fun aListThatCouldNotBeStoredDoesNotSupersedeAnOlderAnswer() = runTest {
        lists("9", 3)
        val held = CompletableDeferred<Unit>()
        var asked = 0
        val answer = channelsApi.channels
        channelsApi.channels = { key -> answer(key).also { if (asked++ == 0) held.await() } }
        val older = async { repository.refresh("team") }
        runCurrent()
        dao.beforeReplace = { throw IOException("disk full") }
        assertTrue(runCatching { repository.refresh("team") }.isFailure)
        assertTrue(dao.rows.value.isEmpty())

        dao.beforeReplace = {}
        held.complete(Unit)
        older.await()

        assertEquals(ChannelUnread(9, 3, 0), repository.observeUnread(CHANNEL.toString()).first())
    }

    @Test
    fun aReadThatCouldNotBeStoredIsStoredByTheNextTry() = runTest {
        lists("9", 3)
        repository.refresh("team")
        dao.beforeApplyRead = { throw IOException("disk full") }
        assertTrue(runCatching { repository.applyRead(CHANNEL.toString(), 10, unreadCount = 2, mentionCount = 0) }.isFailure)
        assertTrue(runCatching { repository.applyMessage(CHANNEL.toString(), 13, own = false) }.isFailure)
        assertTrue("the list may be the only one to tell it again", repository.needsSettling("team"))

        dao.beforeApplyRead = {}
        repository.applyRead(CHANNEL.toString(), 10, unreadCount = 2, mentionCount = 0)
        assertEquals(ChannelUnread(10, 2, 0), repository.observeUnread(CHANNEL.toString()).first())
        repository.applyMessage(CHANNEL.toString(), 13, own = false)
        assertEquals(ChannelUnread(10, 3, 0), repository.observeUnread(CHANNEL.toString()).first())
    }

    @Test
    fun aReadWaitingThroughASignOutDoesNotBringTheLastAccountsPointerBack() = runTest {
        lists("50", 0)
        repository.refresh("team")
        val clearing = CompletableDeferred<Unit>()
        dao.beforeClear = { clearing.await() }
        val signOut = async { repository.onSignOut() }
        runCurrent()
        val read = async { repository.applyRead(CHANNEL.toString(), 51) }
        runCurrent()
        clearing.complete(Unit)
        signOut.await()
        read.await()

        // The next account has read less of the same channel.
        lists("9", 3)
        repository.refresh("team")
        assertEquals(ChannelUnread(9, 3, 0), repository.observeUnread(CHANNEL.toString()).first())
    }

    @Test
    fun aChannelWhoseRemovalCouldNotBeStoredStillTakesReads() = runTest {
        lists("9", 3)
        repository.refresh("team")
        dao.beforeDelete = { throw IOException("disk full") }
        assertTrue(runCatching { repository.removeChannels(listOf(CHANNEL.toString())) }.isFailure)

        repository.applyRead(CHANNEL.toString(), 10, unreadCount = 2, mentionCount = 0)
        assertEquals(ChannelUnread(10, 2, 0), repository.observeUnread(CHANNEL.toString()).first())

        dao.beforeDelete = {}
        repository.removeChannels(listOf(CHANNEL.toString()))
        assertTrue(dao.rows.value.isEmpty())
    }

    /** Stored by an earlier process and not met in this one. The rows are gone by then: a failure would tell of a removal that did not happen. */
    @Test
    fun aRemovalReadsNothingAfterItsDeletion() = runTest {
        dao.insert(listOf(ConversationEntity("team", CHANNEL.toString(), ConversationKind.CHANNEL, "general", isPrivate = false, active = true, null, null, position = 0, lastReadSeq = 1, unreadCount = 0, mentionCount = 0)))
        dao.beforeChannelRows = { throw IOException("disk") }

        repository.removeChannels(listOf(CHANNEL.toString()))

        assertTrue(dao.rows.value.isEmpty())
    }
}
