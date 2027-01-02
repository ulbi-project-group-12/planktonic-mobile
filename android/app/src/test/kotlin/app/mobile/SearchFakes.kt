package app.mobile

import app.mobile.api.apis.SearchApi
import app.mobile.api.models.InviteList200ResponseInnerCreatedBy
import app.mobile.api.models.SavedMessageList200ResponseItemsInnerChannel
import app.mobile.api.models.SearchMessages200Response
import app.mobile.api.models.SearchMessages200ResponseItemsInner
import app.mobile.api.models.SearchMessages200ResponseItemsInnerFragmentsInner
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.DepartedChats
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.chats.ConversationRepository
import app.mobile.data.local.CurrentUserEntity
import app.mobile.search.SearchFilters
import app.mobile.search.SearchRepository
import app.mobile.search.SearchState
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.time.OffsetDateTime
import java.util.UUID

fun searchHit(n: Int, channel: String = "general", text: String = "note $n", match: String? = null, seq: String = "$n") = SearchMessages200ResponseItemsInner(
    author = InviteList200ResponseInnerCreatedBy(idOf("user:Ada"), "Ada"),
    channel = SavedMessageList200ResponseItemsInnerChannel(idOf(channel), channel, "WEB", "PUBLIC"),
    createdAt = OffsetDateTime.parse("2026-12-10T10:00:00Z"),
    editedAt = null,
    fragments = if (match == null) {
        listOf(SearchMessages200ResponseItemsInnerFragmentsInner(false, text))
    } else {
        listOf(SearchMessages200ResponseItemsInnerFragmentsInner(false, text), SearchMessages200ResponseItemsInnerFragmentsInner(true, match))
    },
    id = idOf("hit:$n"),
    seq = seq,
    text = text,
)

fun searchPage(vararg n: Int, next: String? = null, approximate: Boolean = false) = SearchMessages200Response(approximate, n.map { searchHit(it) }, next)

class FakeSearchApi : SearchApi {
    data class Asked(
        val slug: String,
        val q: String,
        val cursor: String?,
        val limit: String?,
        val projectId: UUID?,
        val channelIds: List<UUID>?,
        val authorId: UUID?,
        val from: OffsetDateTime?,
        val to: OffsetDateTime?,
    ) {
        val gate = CompletableDeferred<Unit>()
    }

    val asked = mutableListOf<Asked>()

    /** Answers wait for their gate. */
    var holds = false

    var answer: (Asked) -> SearchMessages200Response = { searchPage(1, 2) }

    override suspend fun searchMessages(
        slug: String, q: String, cursor: String?, limit: String?, projectId: UUID?, channelIds: List<UUID>?, authorId: UUID?, from: OffsetDateTime?, to: OffsetDateTime?,
    ): SearchMessages200Response {
        val one = Asked(slug, q, cursor, limit, projectId, channelIds, authorId, from, to).also { asked += it }
        val result = runCatching { answer(one) }
        if (holds) one.gate.await()
        return result.getOrThrow()
    }
}

/** One phone with the real lists of conversations under the search. Time passes only where a test says so. */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchWorld(val test: TestScope, val scope: CoroutineScope) {
    val tokens = signedInStore()
    val server = FakeSearchApi()

    /** The channels of the project WEB that the server lists. */
    var listed = listOf("general", "random")
    val channelsApi = FakeChannelsApi().apply { channels = { listed.map { channel(it) } } }
    val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team"), workspace("other")) }
        projects = { listOf(project("WEB")) }
    }
    val tasks = TaskRepository(SessionApi(FakeTasksApi()), SessionApi(FakeTasksApi()), tokens.signIns, scope)
    val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
    val conversationDao = FakeConversationDao()
    /** It is the one that closes what a refused workspace has. */
    private val messages = MessageRepository(
        FakeMessageDao(conversationDao), SessionApi(FakeMessagesApi(pageSize = 10)), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 0L }, tokens.signIns, DepartedChats(), tasks = tasks,
    )
    val closed = messages.closedChannels
    val projects = ProjectRepository()
    val conversations = ConversationRepository(
        conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
        access = ChannelAccess(), projects = projects, tasks = tasks, closed = closed,
    )
    val search = SearchRepository(SessionApi(server), tokens.signIns, conversations, closed, scope, tasks)

    val state: SearchState get() = search.state.value

    /** The numbers of the hits shown, null without hits. */
    fun hits(): List<Long?>? = state.hits?.map { it.seq }

    fun now() = test.runCurrent()

    fun later(millis: Long) {
        test.advanceTimeBy(millis)
        now()
    }

    fun submit(query: String) {
        search.submit(query)
        now()
    }

    fun type(text: String) {
        search.type(text)
        now()
    }

    fun apply(filters: SearchFilters) {
        search.applyFilters(filters)
        now()
    }

    fun answer(index: Int) {
        server.asked[index].gate.complete(Unit)
        now()
    }

    fun fail(error: Throwable) {
        server.answer = { throw error }
    }

    suspend fun list() {
        conversations.refresh("team")
        now()
    }

    suspend fun remove(name: String) {
        conversations.removeChannels(listOf("${idOf(name)}"))
        now()
    }

    /** As the realtime handler tells a connect, before its catch-up. */
    fun connect() {
        conversations.connected(scope, "team")
        now()
    }

    suspend fun signOut() {
        tokens.signIns.change {
            search.onSignOut()
            tokens.save(null)
        }
        now()
    }

    suspend fun signIn(name: String) {
        tokens.signIns.change { tokens.save(Tokens(name, name)) }
        now()
    }
}

/** With the screen of the workspace "team" open. */
fun searchWorld(test: suspend SearchWorld.() -> Unit) = runTest {
    val job = SupervisorJob()
    try {
        val world = SearchWorld(this, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
        world.search.openWorkspace("team")
        world.search.show()
        world.list()
        world.test()
    } finally {
        job.cancel()
    }
}

/** Another request hears that the workspace is refused. */
suspend fun TaskRepository.closeWorkspaceInWrite(slug: String, world: SearchWorld) {
    world.tokens.signIns.bound { write { closeWorkspace(slug, asking() ?: 0) } }
    world.now()
}
