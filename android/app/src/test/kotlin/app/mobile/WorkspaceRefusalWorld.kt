package app.mobile

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.api.apis.MessagesApi
import app.mobile.api.models.ChannelListDirectMessages200ResponseInner
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesList200Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.WorkspaceGetPresence200Response
import app.mobile.auth.SessionApi
import app.mobile.auth.SignedIn
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.MessageRepository
import app.mobile.chats.NewGroups
import app.mobile.chats.PendingRemovals
import app.mobile.chats.PresenceRepository
import app.mobile.data.Clock
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.push.PendingPushOpen
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskAttempts
import app.mobile.tasks.TaskRepository
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import java.io.IOException
import java.util.UUID
import kotlin.random.Random

/**
 * Two workspaces, "team" and "other", each with a project, two channels and a direct message, over the real Room and repositories (UL-1100). It
 * notes when a refusal of a workspace was heard and when what was let in since had been asked for.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WorkspaceRefusalWorld(private val test: TestScope, private val random: Random = Random(1), var isSlow: Boolean = false) {
    val slugs = listOf("team", "other")
    val channels = slugs.associateWith { slug -> listOf("one", "two", "dm").map { idOf("$slug $it") } }
    val all = channels.values.flatten()
    fun slugOf(id: UUID) = if (id == made) "team" else slugs.first { id in channels.getValue(it) }

    /** What "New message" and "New channel" make in "team" (UL-1110), and as what its lists name it. */
    val made: UUID = idOf("made")
    var madeListedAs: ConversationKind? = null

    private val dispatcher = StandardTestDispatcher(test.testScheduler)
    val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
        .allowMainThreadQueries().setQueryCoroutineContext(dispatcher).build()
    val tokens = signedInStore()
    val preferences = FakePreferences()
    val current = MemoryCurrentWorkspaceStore("team")
    private val savedState = androidx.lifecycle.SavedStateHandle()
    private val savedTexts = app.mobile.ui.feed.SavedTexts()

    // The server.
    val memberOf = slugs.toMutableSet()

    /** Channels that no list has, and that are refused by themselves. */
    val hidden = mutableSetOf<UUID>()
    val fake = FakeMessagesApi(pageSize = 20).apply { all.forEach { id -> server += (1L..3L).map { serverMessage(it, clientMsgId = idOf("client $id $it")).copy(id = idOf("$id $it"), channelId = id, body = "$id $it") } } }
    var trouble: (() -> Throwable)? = null
    var refusal: () -> Throwable = ::noWorkspace

    /** By the name of the request. */
    val asked = mutableMapOf<String, Int>()

    /** What this request gets instead of what the workspace says. */
    val answers = mutableMapOf<String, () -> Throwable>()

    /** Held before its answer is handed over: by the name of the request. */
    val gates = mutableMapOf<String, kotlinx.coroutines.CompletableDeferred<Unit>>()

    /** Requests about a channel that get a 500, by name. */
    val failing = mutableSetOf<String>()

    // The model.
    var clock = 0

    /** By slug, when the newest refusal was heard, whenever it had been asked for. */
    val refusedAt = mutableMapOf<String, Int>()

    val everRefused = mutableSetOf<String>()

    /** By slug, when the first refusal was heard since the workspace was open. */
    private val closedSince = mutableMapOf<String, Int>()

    /** Refused workspaces that the server's list of all lacked in an earlier process: the next one has only their channels, until a list has them again. */
    val forgotten = mutableSetOf<String>()
    private val goneNow = mutableSetOf<String>()

    /** Whether the server's list of all workspaces has only those of [memberOf]. */
    var dropsLeft = false

    /** Channels that were opened in their workspace, as the shell does it. The next process knows it of those that were closed with it. */
    private val opened = mutableSetOf<UUID>()

    /** The app knows of which workspace it is. */
    private suspend fun isPlaced(id: UUID) = id in opened || db.conversationDao().channelRows("$id").isNotEmpty()

    /** One read of the whole list: when its first request went out, and which of [LISTS] were let in. */
    private class Refresh(val at: Int) {
        val lists = mutableSetOf<String>()
    }

    /** By the work that asks: the lists of two reads are never one. */
    private val refreshes = java.util.IdentityHashMap<Any, Refresh>()

    /** By slug, when the newest read had been asked for that was let in with all of [LISTS]. */
    private val listedAt = mutableMapOf<String, Int>()
    private val pagedAt = mutableMapOf<UUID, Int>()

    /** When the newest "no such channel" was heard while its workspace was not refused, or nobody knew of which it is: the word on the channel itself, which may take its texts. */
    val lostAloneAt = mutableMapOf<UUID, Int>()

    /** Texts that the server took in a forgotten workspace, where the app knows of no refusal: the reader's own, and theirs to see. */
    val takenInForgotten = mutableSetOf<String>()

    /** Sent to a workspace that had been refused, by what the app had heard. */
    val leaked = mutableListOf<String>()

    /** No list of the workspace can have opened it. */
    fun mustBeClosed(slug: String): Boolean = refusedAt[slug]?.let { at -> (listedAt[slug] ?: 0) <= at } == true

    /** Nothing here tells the app of a forgotten one, and no screen leads to its channels. Whatever is left of it keeps it in the file. */
    private fun isKnown(slug: String) = slug !in forgotten || process.closed.isRefusedWorkspace(slug)

    /** Of a channel that nobody can place, its own page speaks until the workspace was open again: it is not asked about after each refusal. */
    suspend fun mustBeClosed(id: UUID): Boolean =
        mustBeClosed(slugOf(id)) && (pagedAt[id] ?: 0) <= (if (isPlaced(id)) refusedAt else closedSince).getValue(slugOf(id))

    /** False when the open workspace cannot be this one: the server's list lacked it. */
    suspend fun openFeed(id: UUID): Boolean {
        val slug = slugOf(id)
        if (db.workspaceDao().observeAll().first().none { it.slug == slug }) return false
        current.set(slug)
        // The shell opens it once the screens show that workspace.
        test.runCurrent()
        opened += id
        process.feed.open("$id")
        return true
    }

    private suspend fun <T> ofWorkspace(slug: String, name: String, block: () -> T): T {
        val at = ++clock
        asked.merge("$slug $name", 1, Int::plus)
        val signIn = tokens.signIns.current
        val app = process
        val refresh = if (name in LISTS) refreshes.getOrPut(currentCoroutineContext()[SignedIn]!!) { Refresh(at) } else null
        val failure = trouble?.invoke() ?: answers["$slug $name"]?.invoke() ?: if (slug in memberOf) null else refusal()
        val result = if (failure == null) block() else null
        gates["$slug $name"]?.await()
        if (isSlow) delay(random.nextLong(0, 4_000))
        if (signIn == tokens.signIns.current && app === process) {
            if (failure == null) {
                if (refresh != null && refresh.lists.add(name) && refresh.lists.containsAll(LISTS)) listedAt.merge(slug, refresh.at, ::maxOf)
            }
            else if (failure is retrofit2.HttpException && failure.code() in setOf(403, 404) && failure.response()?.errorBody()?.source()?.peek()?.readUtf8().orEmpty().let { "\"code\"" in it && "auth." !in it }) {
                val isNew = !mustBeClosed(slug)
                refusedAt[slug] = ++clock
                everRefused += slug
                if (isNew) closedSince[slug] = clock
            }
        }
        if (failure != null) throw failure
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private suspend fun <T> ofChannel(id: UUID, name: String, block: suspend () -> T): T {
        val at = ++clock
        asked.merge("$id $name", 1, Int::plus)
        val app = process
        val failure = trouble?.invoke() ?: if ("$id $name" in failing) httpError(500) else if (slugOf(id) in memberOf && id !in hidden) null else noChannel()
        val result = if (failure == null) block() else null
        gates["$id $name"]?.await()
        if (isSlow) delay(random.nextLong(0, 4_000))
        if (failure is retrofit2.HttpException && failure.code() == 404 && failure.response()?.errorBody()?.source()?.peek()?.readUtf8().orEmpty().contains("channel.not_found") && app === process && (if (isPlaced(id) || process.tasks.plaques.placeOf("$id") == slugOf(id)) !mustBeClosed(slugOf(id)) else slugs.none { mustBeClosed(it) && isKnown(it) })) lostAloneAt[id] = ++clock
        if (failure == null && app === process && name == "page") pagedAt.merge(id, at, ::maxOf)
        if (failure != null) throw failure
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private val messagesApi = object : MessagesApi by fake {
        override suspend fun messagesList(channelId: UUID, afterSeq: String?, beforeSeq: String?, aroundSeq: String?, aroundMessageId: UUID?, limit: String?): MessagesList200Response =
            ofChannel(channelId, "page") { fake.messagesList(channelId, afterSeq, beforeSeq, aroundSeq, aroundMessageId, limit) }

        override suspend fun messagesCreate(channelId: UUID, messagesCreateRequest: MessagesCreateRequest): MessagesList200ResponseMessagesInner {
            if (mustBeClosed(channelId) && (isPlaced(channelId) || isKnown(slugOf(channelId)))) leaked += messagesCreateRequest.body.orEmpty()
            return ofChannel(channelId, "send") {
                val key = messagesCreateRequest.clientMsgId
                val stored = fake.server.firstOrNull { it.clientMsgId == key } ?: run {
                    val seq = fake.server.filter { it.channelId == channelId }.maxOf { it.seq.toLong() } + 1
                    serverMessage(seq, author = ME, body = messagesCreateRequest.body.orEmpty(), clientMsgId = key)
                        .copy(id = idOf("$channelId $seq"), channelId = channelId).also { fake.server += it }
                }
                stored.copy(reactions = null, thread = null, tasks = null)
            }.also { if (slugOf(channelId) in forgotten) takenInForgotten += it.body }
        }
    }

    var personOf: (String) -> String = { "$it person" }

    /** Others in each workspace, beside that one. */
    var others = emptyList<String>()

    /** The key of each request for a group. */
    val groupKeys = mutableListOf<String>()

    private fun projectOf(slug: String) = slug.uppercase()
    private val workspaceApi = object : app.mobile.api.apis.WorkspaceApi by FakeWorkspaceApi() {
        override suspend fun workspaceList(): List<app.mobile.api.models.WorkspaceList200ResponseInner> {
            val at = ++clock
            asked.merge("workspaces", 1, Int::plus)
            val app = process
            trouble?.takeIf { dropsLeft }?.let { throw it() }
            val listed = slugs.filter { !dropsLeft || it in memberOf }
            if (isSlow && dropsLeft) delay(random.nextLong(0, 4_000))
            if (app === process) for (slug in slugs) {
                if (slug in listed) {
                    goneNow -= slug
                    if (forgotten.remove(slug)) refusedAt -= slug
                } else if (at > (refusedAt[slug] ?: Int.MAX_VALUE)) {
                    goneNow += slug
                }
            }
            return listed.map { workspace(it) }
        }

        override suspend fun projectList(slug: String) = ofWorkspace(slug, "projects") { listOf(project(projectOf(slug))) }
        override suspend fun workspaceListMembers(slug: String, includeBlocked: app.mobile.api.apis.WorkspaceApi.IncludeBlockedWorkspaceListMembers?) = ofWorkspace(slug, "members") { listOf(member(personOf(slug))) + others.map(::member) }
        override suspend fun workspaceGetPresence(slug: String) = ofWorkspace(slug, "presence") { WorkspaceGetPresence200Response(emptyList()) }
    }
    val channelsApi = object : app.mobile.api.apis.ChannelsApi by FakeChannelsApi() {
        override suspend fun channelList(slug: String, key: String) = ofWorkspace(slug, "channels") {
            channels.getValue(slug).take(2).filter { it !in hidden }.mapIndexed { index, id -> channel("$slug channel $index").copy(id = id) } + listOfNotNull(channel("made").copy(id = made).takeIf { slug == "team" && madeListedAs == ConversationKind.CHANNEL })
        }

        override suspend fun channelListDirectMessages(slug: String): List<ChannelListDirectMessages200ResponseInner> = ofWorkspace(slug, "directs") {
            listOf(directMessage("$slug friend").copy(channelId = channels.getValue(slug)[2])) +
                listOfNotNull(directMessage("made").copy(channelId = made).takeIf { slug == "team" && madeListedAs == ConversationKind.DIRECT })
        }

        override suspend fun channelOpenDirectMessage(slug: String, channelOpenDirectMessageRequest: app.mobile.api.models.ChannelOpenDirectMessageRequest): app.mobile.api.models.ChannelOpenDirectMessage200Response =
            ofWorkspace(slug, "open direct") { app.mobile.api.models.ChannelOpenDirectMessage200Response(made) }

        override suspend fun channelCreateGroupConversation(slug: String, channelCreateGroupConversationRequest: app.mobile.api.models.ChannelCreateGroupConversationRequest): app.mobile.api.models.ChannelOpenDirectMessage200Response {
            groupKeys += "${channelCreateGroupConversationRequest.clientRequestId}"
            return ofWorkspace(slug, "create group") { app.mobile.api.models.ChannelOpenDirectMessage200Response(made) }
        }

        override suspend fun channelListGroupConversations(slug: String) = ofWorkspace(slug, "groups") { listOfNotNull(groupConversation("made").copy(channelId = made).takeIf { slug == "team" && madeListedAs == ConversationKind.GROUP }) }
        override suspend fun channelCreate(slug: String, key: String, channelCreateRequest: app.mobile.api.models.ChannelCreateRequest): app.mobile.api.models.ChannelUpdate200Response =
            ofWorkspace(slug, "create") { app.mobile.api.models.ChannelUpdate200Response(archivedAt = null, description = "", id = made, name = channelCreateRequest.name, type = "PUBLIC") }

        override suspend fun channelListMembers(slug: String, channelId: UUID, includeBlocked: app.mobile.api.apis.ChannelsApi.IncludeBlockedChannelListMembers?) = ofChannel(channelId, "names") {
            val name = personOf(slug)
            app.mobile.api.models.ChannelListMembers200Response(
                canInvite = false, inviteCandidates = emptyList(),
                members = listOf(app.mobile.api.models.ChannelListMembers200ResponseMembersInner(canRemove = false, name = name, role = "MEMBER", userId = idOf("user:$name"))),
            )
        }

        override suspend fun channelGetById(slug: String, channelId: UUID) = ofChannel(channelId, "details") { channelDetails(id = channelId) }
    }

    lateinit var process: App

    inner class App {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val removals = PendingRemovals(preferences.file("channels"))
        val access = ChannelAccess()
        val departed = DepartedChats()
        val closed = ClosedChannels(preferences.file("closed"))
        val projects = ProjectRepository()
        private val tasksApi = FakeTasksApi()
        val tasks = TaskRepository(SessionApi(tasksApi), SessionApi(tasksApi), tokens.signIns, scope, attempts = TaskAttempts { test.testScheduler.currentTime })
        val scheduler = FakeSendScheduler()
        val messages = MessageRepository(
            db.messageDao(), SessionApi(messagesApi), SessionApi(workspaceApi), db.currentUserDao(), scheduler, Clock { test.testScheduler.currentTime },
            tokens.signIns, departed, removals, plaques = tasks.plaques, closedChannels = closed, tasks = tasks,
        )
        val presence = PresenceRepository(SessionApi(workspaceApi), tokens.signIns, scope, tasks)
        val conversations = ConversationRepository(
            db.conversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), db.currentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns,
            access, removals, projects, tasks, presence, closed,
        )
        val workspaces = WorkspaceRepository(
            db.workspaceDao(), current, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns, access, tasks = tasks, closed = closed,
        )
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, random = Random(1), removals = removals, tasks = tasks, presence = presence)
        val realtime = FakeRealtime(onState = messages::noteConnection)
        val feed = FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1L }, drafts = app.mobile.ui.feed.Drafts(messages, tokens.signIns, Clock { test.testScheduler.currentTime }, scope))
        val pushOpen = PendingPushOpen()
        val chats = ChatsViewModel(
            workspaces, conversations, realtime, pushOpen, tokens.signIns, NewGroups(SessionApi(channelsApi), tokens.signIns, closed = closed, tasks = tasks), departed, projects, closed,
        )

        val newChannel = app.mobile.ui.chats.NewChannelViewModel(
            workspaces, conversations, projects, app.mobile.chats.NewChannels(SessionApi(channelsApi), tokens.signIns, tasks), pushOpen, tokens.signIns,
            savedState, savedTexts, closed,
        )

        suspend fun start() {
            runCatching { workspaces.refresh() }
            begin()
            scope.launch { feed.items.collect {} }
            scope.launch { chats.list.collect {} }
            feed.noteShown()
        }

        suspend fun begin() = tokens.signIns.change {
            messages.onStart()
            sync.onStart()
        }

        suspend fun end() {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            feed.viewModelScope.cancel()
            chats.viewModelScope.cancel()
            newChannel.viewModelScope.cancel()
        }

        /** The names in the chat list, headings too. */
        fun names(): List<String> = chats.list.value?.let { list ->
            list.sections.flatMap { section -> listOfNotNull((section.title as? app.mobile.ui.chats.SectionTitle.Project)?.name) + section.rows.map { it.name } } + list.archived.map { it.name }
        }.orEmpty()
    }

    suspend fun start() {
        db.currentUserDao().replace(CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC"))
        process = App()
        process.start()
    }

    suspend fun restart() {
        process.end()
        preferences.restart()
        opened.retainAll { mustBeClosed(slugOf(it)) }
        forgotten += goneNow
        start()
    }

    /** Another account, or the same one again: nothing of before is known. */
    suspend fun signOutAndIn() {
        tokens.signIns.change {
            process.sync.onSignOut()
            process.presence.onSignOut()
            process.conversations.onSignOut()
            process.projects.onSignOut()
            process.tasks.onSignOut()
            process.messages.onSignOut()
            tokens.save(null)
        }
        // The first list of the next account may be refused before this returns.
        check(process.closed.ids.value.isEmpty() && process.closed.workspaces.value.isEmpty())
        for (all in listOf(refusedAt, closedSince, listedAt, pagedAt)) all.clear()
        opened.clear()
        for (all in listOf(goneNow, forgotten, everRefused)) all.clear()
        tokens.signIns.change { tokens.save(Tokens("next", "next")) }
        db.currentUserDao().replace(CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC"))
        runCatching { process.workspaces.refresh() }
        process.begin()
    }

    fun later(millis: Long) {
        test.advanceTimeBy(millis)
        test.runCurrent()
    }

    fun connect() {
        process.scope.launch {
            process.sync.onState(ConnectionState.SYNCING)
            runCatching { process.sync.onConnected() }
            process.sync.onState(ConnectionState.CONNECTED)
            process.realtime.state.value = ConnectionState.CONNECTED
        }
    }

    fun disconnect() {
        process.sync.onState(ConnectionState.RECONNECTING)
        process.realtime.state.value = ConnectionState.RECONNECTING
    }

    fun list(slug: String) = process.scope.launch { runCatching { process.conversations.refresh(slug) } }

    /** Asks for the workspace by something that is no list of its chats. */
    fun people(slug: String) = process.scope.launch { runCatching { process.conversations.members(slug) } }

    /** Room cannot say what is in a workspace while [block] runs. */
    fun withoutLookup(block: () -> Unit) {
        val sql = db.openHelper.writableDatabase
        sql.execSQL("ALTER TABLE conversations RENAME TO conversations_away")
        block()
        sql.execSQL("ALTER TABLE conversations_away RENAME TO conversations")
    }

    fun drain(id: UUID) = process.scope.launch { runCatching { process.messages.drain("$id") } }

    suspend fun rows(id: UUID) = db.messageDao().observe("$id").first()

    /** Everything was read once, and "team" with its first channel is open. */
    suspend fun open() {
        start()
        for (slug in slugs) process.conversations.refresh(slug)
        connect()
        later(10_000)
        for (id in all - hidden) runCatching { process.messages.refreshLatest("$id") }
        openFeed(channels.getValue("team")[0])
        later(10_000)
    }

    suspend fun close() {
        process.end()
        db.close()
    }

    companion object {
        /** What a list of the chats is made of. */
        val LISTS = listOf("projects", "channels", "directs", "groups")
        fun noWorkspace(): Throwable = httpError(404, """{"code":"workspace.not_found"}""")
        fun ofAccount(): Throwable = httpError(403, """{"code":"auth.email_not_verified"}""")
        fun offline(): Throwable = IOException("offline")
    }
}
