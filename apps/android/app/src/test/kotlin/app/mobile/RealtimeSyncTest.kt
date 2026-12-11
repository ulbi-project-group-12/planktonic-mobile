package app.mobile

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.RealtimeSync
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime

class RealtimeSyncTest {
    private val messageDao = FakeMessageDao()
    private val api = FakeMessagesApi(pageSize = 3)
    private val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team"), workspace("other")) } }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), workspaceApi, FakeInviteApi())
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(messageDao, api, workspaceApi, users, FakeSendScheduler(), Clock { 1_765_000_000_000L })
    private val conversationDao = FakeConversationDao()
    private val channelsApi = FakeChannelsApi()
    private val conversations = ConversationRepository(conversationDao, channelsApi, workspaceApi, users)
    private val sync = RealtimeSync(messages, conversations, workspaces)
    private val channel = CHANNEL.toString()

    private fun json(message: MessagesList200ResponseMessagesInner): JsonElement =
        buildJsonObject { put("message", Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), message)) }

    private suspend fun bodies() = messages.observe(channel).first().map { it.body }

    private suspend fun loaded(count: Int) {
        api.seed(count)
        messages.refreshLatest(channel)
    }

    @Test
    fun aLiveMessageJoinsALoadedFeed() = runTest {
        workspaces.refresh()
        loaded(2)
        val live = serverMessage(3)
        api.server += live

        sync.onEvent("message:new", json(live))

        assertEquals(listOf("m1", "m2", "m3"), bodies())
    }

    @Test
    fun aFeedNeverOpenedIgnoresLiveMessages() = runTest {
        sync.onEvent("message:new", json(serverMessage(1)))

        assertTrue(bodies().isEmpty())
    }

    @Test
    fun aMessageAboveAHoleCatchesUpTheMissedOnes() = runTest {
        loaded(2)
        api.server += (3L..5L).map { serverMessage(it) }

        // 3 and 4 were lost on the way: 5 shows the hole.
        sync.onEvent("message:new", json(api.server.last()))

        assertEquals(listOf("m1", "m2", "m3", "m4", "m5"), bodies())
    }

    @Test
    fun editsAndDeletesReplaceTheStoredCopyButNeverGoBack() = runTest {
        loaded(2)
        val edited = serverMessage(2).copy(body = "m2 edited", version = 2, editedAt = OffsetDateTime.parse("2026-12-02T10:00:00Z"))
        sync.onEvent("message:updated", json(edited))
        assertEquals(listOf("m1", "m2 edited"), bodies())

        // A late copy of version 1 does not undo the edit.
        sync.onEvent("message:updated", json(serverMessage(2)))
        assertEquals(listOf("m1", "m2 edited"), bodies())

        val deleted = edited.copy(body = "", version = 3, deletedAt = OffsetDateTime.parse("2026-12-03T10:00:00Z"))
        sync.onEvent("message:deleted", json(deleted))
        assertTrue(messages.observe(channel).first().last().deleted)

        // Nor does a copy from before the delete bring the message back.
        sync.onEvent("message:updated", json(edited.copy(version = 3)))
        assertTrue(messages.observe(channel).first().last().deleted)
    }

    @Test
    fun theSendersOwnLiveCopyAndPostAnswerAreOneRow() = runTest {
        loaded(1)
        messages.send(channel, "mine")
        val local = messages.observe(channel).first().last()
        val confirmed = serverMessage(2, author = ME, body = "mine", clientMsgId = java.util.UUID.fromString(local.clientMsgId))

        sync.onEvent("message:new", json(confirmed))

        assertEquals(listOf("m1", "mine"), bodies())
        assertEquals(listOf(1L, 2L), messages.observe(channel).first().map { it.seq })
    }

    @Test
    fun aRemovedChannelLeavesTheDevice() = runTest {
        loaded(2)
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general")) }
        conversations.refresh("team")

        sync.onEvent(
            "channel:removed",
            buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(channel)); add(JsonPrimitive(idOf("general").toString())) }) },
        )

        assertTrue(bodies().isEmpty())
        assertTrue(messageDao.history.value.isEmpty())
        assertTrue(conversations.observe("team").first().isEmpty())
    }

    @Test
    fun aChangedChannelListIsReadAgainForTheShownWorkspaceOnly() = runTest {
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general"), channel("new")) }

        sync.onEvent("channel:changed", buildJsonObject { put("workspaceSlug", "other"); put("channelId", "x") })
        assertTrue(conversations.observe("other").first().isEmpty())

        sync.onEvent("direct-messages:changed", buildJsonObject { put("workspaceSlug", "team"); put("channelId", "x") })
        assertEquals(listOf("general", "new"), conversations.observe("team").first().map { it.name })
    }

    @Test
    fun aReconnectCatchesUpWhatWasMissedWhileAway() = runTest {
        workspaces.refresh()
        loaded(3)
        api.server += (4L..5L).map { serverMessage(it) }

        sync.onConnected()

        assertEquals(listOf("m1", "m2", "m3", "m4", "m5"), bodies())
    }

    @Test
    fun missingMoreThanAPageResetsToTheNewestPage() = runTest {
        workspaces.refresh()
        loaded(3)
        api.server += (4L..10L).map { serverMessage(it) }

        sync.onConnected()

        // 4..6 then hasMore: the feed jumps to the newest page instead of paging forward.
        assertEquals(listOf("m8", "m9", "m10"), bodies())
        assertTrue(messages.observeHasMoreBefore(channel).first())
    }
}
