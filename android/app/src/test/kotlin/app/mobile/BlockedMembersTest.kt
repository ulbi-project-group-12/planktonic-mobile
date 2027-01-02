package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.ChannelsApi.IncludeBlockedChannelListMembers
import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.apis.WorkspaceApi.IncludeBlockedProjectListMembers
import app.mobile.api.apis.WorkspaceApi.IncludeBlockedWorkspaceListMembers
import app.mobile.api.models.ChannelListMembers200Response
import app.mobile.api.models.ChannelListMembers200ResponseMembersInner
import app.mobile.auth.SessionApi
import app.mobile.auth.TokenRefresher
import app.mobile.chats.ChannelMembers
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MembersRead
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.di.AppModule
import app.mobile.ui.chats.ChannelMembersViewModel
import app.mobile.ui.chats.MembersNotice
import app.mobile.workspace.MemberChange
import app.mobile.workspace.MemberProblem
import app.mobile.workspace.WorkspaceMembersState
import app.mobile.workspace.WorkspaceRole
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** People whose account is blocked: who asks for them, where they get to, and their removal (UL-1109). */
@OptIn(ExperimentalCoroutinesApi::class)
class BlockedMembersTest {
    // On the wire

    /** The api knows "true" and "false", and answers 400 to the name of a Kotlin constant. */
    @Test
    fun theParameterGoesOutAsTheServerKnowsIt() {
        val sent = mutableListOf<String>()
        val person = """{"userId":"$ME","name":"Eve","role":"MEMBER","avatarUrl":null,"canRemove":true,"blocked":true}"""
        val base = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            sent += "${url.encodedPath.substringAfter("/team/")}?${url.encodedQuery}"
            val body = if ("channels" in url.encodedPath) """{"canInvite":false,"inviteCandidates":[],"members":[$person]}""" else "[$person]"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val store = signedInStore()
        val configuration = AppConfiguration.Ready(AppEnvironment.DEV, "http://127.0.0.1")
        val session = AppModule.sessionRetrofit(configuration, base, store, TokenRefresher(store, AppModule.refreshApi(configuration, base)))
        val workspaces = session.create(WorkspaceApi::class.java)
        val channels = session.create(ChannelsApi::class.java)
        runBlocking {
            store.signIns.bound {
                assertEquals(listOf(true), workspaces { workspaceListMembers("team", IncludeBlockedWorkspaceListMembers.TRUE) }.map { it.blocked })
                assertEquals(listOf(true), workspaces { projectListMembers("team", "WEB", IncludeBlockedProjectListMembers.TRUE) }.map { it.blocked })
                assertEquals(listOf(true), channels { channelListMembers("team", ME, IncludeBlockedChannelListMembers.TRUE) }.members.map { it.blocked })
                workspaces { workspaceListMembers("team") }
            }
        }
        assertEquals(listOf("members?includeBlocked=true", "projects/WEB/members?includeBlocked=true", "channels/$ME/members?includeBlocked=true", "members?null"), sent)
    }

    // The workspace

    private val ann = userId("Ann")
    private val bob = userId("Bob")
    private val withBlocked = listOf("Me OWNER", "Ann ADMIN", "Bob MEMBER", "cid MEMBER")

    /** Ann and Bob are blocked, and the reader, [role], has the list on screen. */
    private fun world(role: String = "OWNER", test: suspend TestScope.(MembersWorld) -> Unit) = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val world = MembersWorld(scope)
            world.roles["Me"] = role
            world.blocked += setOf("Ann", "Bob")
            world.workspaces.refresh()
            world.connect()
            runCurrent()
            world.members.show(world.team)
            runCurrent()
            world.asked.clear()
            test(world)
        } finally {
            scope.cancel()
        }
    }

    private val MembersWorld.marked get() = state.people?.filter { it.isBlocked }?.map { it.name }

    @Test
    fun theListHasWhomTheServerNames() {
        for ((role, marked) in listOf("OWNER" to listOf("Ann", "Bob"), "ADMIN" to listOf("Bob"), "MEMBER" to emptyList())) world(role) { world ->
            assertEquals(role, marked, world.marked)
            assertEquals("asked whatever the role", listOf(IncludeBlockedWorkspaceListMembers.TRUE), world.blockedAsked.toList())
        }
    }

    /** What the mentions, the assignees, the authors and "New message" read, after the screen has had the blocked. */
    @Test
    fun nobodyBlockedGetsToAnotherList() = world { world ->
        assertEquals(listOf("Ann", "Bob"), world.marked)
        assertEquals("the screen stores no name", emptyMap<String, String>(), world.messages.observeMemberNames("team").first())
        world.blockedAsked.clear()
        world.messages.refreshMembers("team")
        assertEquals(setOf("Me", "cid"), world.messages.observeMemberNames("team").first().values.toSet())
        assertEquals(listOf("cid"), world.conversations.members("team").map { it.name })
        assertEquals("neither asks for them", listOf(null, null), world.blockedAsked.toList())
        world.members.refresh(world.team)
        runCurrent()
        assertEquals(listOf("Ann", "Bob"), world.marked)
        assertEquals(setOf("Me", "cid"), world.messages.observeMemberNames("team").first().values.toSet())
    }

    /** UL-679 takes the authors it offers from this repository, as anybody would who does not ask for the blocked by name. */
    @Test
    fun theAuthorsOfASearchHaveNobodyBlocked() = world { world ->
        val seen = mutableListOf<WorkspaceMembersState>()
        val watching = launch { world.members.state(world.team).collect { seen += it } }
        runCurrent()
        world.blocked += "cid"
        world.members.refresh(world.team)
        runCurrent()
        world.signOut()
        runCurrent()
        watching.cancel()
        assertEquals(listOf(listOf("Me", "cid"), listOf("Me"), null), seen.map { state -> state.people?.map { it.name } }.distinct())
    }

    /** The mentions of a channel have a request of their own. */
    @Test
    fun theMentionsOfAChannelAskForNobodyBlocked() = runTest {
        val api = FakeChannelsApi().apply {
            channels = { listOf(channel("secret", type = "PRIVATE")) }
            members = { listOf("Ada") }
        }
        val conversations = ConversationRepository(
            FakeConversationDao(), SessionApi(api), SessionApi(FakeWorkspaceApi().apply { projects = { listOf(project("WEB")) } }), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), signedInStore().signIns,
        )
        conversations.refresh("team")
        assertEquals(listOf("Ada"), conversations.mentionable("team", "${idOf("secret")}")?.people?.map { it.name })
        assertEquals(listOf(null), api.blockedAsked.toList())
    }

    @Test
    fun somebodyBlockedGetsNoRoleAndNoWorkspace() = world { world ->
        world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
        world.members.setRole(world.team, ann, WorkspaceRole.MEMBER)
        world.members.transfer(world.team, bob)
        world.members.transfer(world.team, ann)
        runCurrent()
        assertEquals(emptyList<String>(), world.asked.map { it.name })
        assertNull(world.state.busy)
    }

    @Test
    fun anAdminDoesNotRemoveABlockedOwner() = world("ADMIN") { world ->
        world.roles["Ann"] = "OWNER"
        world.members.refresh(world.team)
        runCurrent()
        assertEquals(listOf("Ann", "Bob"), world.marked)
        world.members.remove(world.team, ann)
        runCurrent()
        assertEquals(0, world.count("remove"))
    }

    @Test
    fun aRemovalTakesTheRowAfterTheAnswer() = world { world ->
        world.held += "remove"
        world.members.remove(world.team, bob)
        runCurrent()
        assertEquals("nothing before it", withBlocked, world.rows())
        assertEquals(MemberChange.Remove(bob, "Bob", blockedAs = WorkspaceRole.MEMBER), world.state.busy)
        world.release("remove")
        runCurrent()
        assertEquals(withBlocked - "Bob MEMBER", world.rows())
        assertNull(world.state.notice)
    }

    @Test
    fun aRemovalThatFindsNobodyIsDoneAndReadsOnce() = world { world ->
        world.roles -= "Bob"
        world.members.remove(world.team, bob)
        runCurrent()
        assertEquals(withBlocked - "Bob MEMBER", world.rows())
        assertEquals(MemberProblem.LEFT, world.state.notice?.problem)
        assertEquals(1, world.count("people"))
    }

    @Test
    fun aLostAnswerEndsInWhatIsTrue() = world { world ->
        // Not done: they are still there, which a list without the blocked would not say.
        world.fail("remove", IOException("reset"))
        world.members.remove(world.team, bob)
        runCurrent()
        assertEquals(withBlocked, world.rows())
        assertEquals(MemberProblem.UNKNOWN, world.state.notice?.problem)
        assertEquals(1, world.count("people"))
        // Done.
        world.lose("remove", IOException("reset"))
        world.members.remove(world.team, bob)
        runCurrent()
        assertEquals(withBlocked - "Bob MEMBER", world.rows())
        assertNull(world.state.notice)
        // Done after the list was read: the repeat finds nobody.
        world.fail("remove", httpError(503))
        world.members.remove(world.team, ann)
        runCurrent()
        world.roles -= "Ann"
        world.members.remove(world.team, ann)
        runCurrent()
        assertEquals(listOf("Me OWNER", "cid MEMBER"), world.rows())
        assertNull(world.state.notice)
    }

    /** The server names nobody blocked to them any more: that Ann is missing does not say that she was removed. */
    @Test
    fun aListForALesserRightDoesNotSettleALostRemoval() = world { world ->
        world.held += "people"
        world.fail("remove", IOException("reset"))
        world.members.remove(world.team, ann)
        world.roles["Me"] = "ADMIN"
        // The other answer of the read is of the moment before.
        world.ownRole = "OWNER"
        runCurrent()
        world.release("people")
        runCurrent()
        assertEquals(listOf("Me ADMIN", "Bob MEMBER", "cid MEMBER"), world.rows())
        assertEquals(MemberProblem.UNKNOWN, world.state.notice?.problem)
        world.ownRole = null
        // With the right again the list is an answer.
        world.roles["Me"] = "OWNER"
        world.roles -= "Ann"
        world.members.refresh(world.team)
        runCurrent()
        assertNull(world.state.notice)
    }

    @Test
    fun aRefusedRemovalReadsOnce() = world { world ->
        for ((error, problem) in listOf(refusal(403, "workspace.member_remove_forbidden") to MemberProblem.FORBIDDEN, refusal(409, "workspace.member_changed") to MemberProblem.CHANGED)) {
            world.asked.clear()
            world.fail("remove", error)
            world.members.remove(world.team, bob)
            runCurrent()
            assertEquals(problem, world.state.notice?.problem)
            assertEquals(1, world.count("people"))
            assertEquals(withBlocked, world.rows())
        }
    }

    @Test
    fun anAnswerAfterASwitchOrASignOutShowsNobody() {
        for (signsOut in listOf(false, true)) world { world ->
            world.held += "people"
            world.members.refresh(world.team)
            runCurrent()
            if (signsOut) world.signOut() else world.workspaces.select("other")
            world.release("people")
            runCurrent()
            if (signsOut) assertEquals(WorkspaceMembersState(), world.state)
            assertNull(world.rows(world.other))
        }
    }

    // A channel

    /** A server that keeps the rules of channels.repository.ts: Ada is the reader, Alan is blocked. */
    private class Channel {
        val people = mutableListOf("Ada", "Alan", "Ken")
        var isAdmin = true
        var isArchived = false
        val api = FakeChannelsApi().apply {
            channels = { listOf(channel("secret", type = "PRIVATE")) }
            invites = { emptyList() }
            remove = { id -> if (!people.removeAll { idOf("user:$it") == id }) throw refusal(404, "channel.member_not_found") }
        }
        val tokens = signedInStore()
        val members = ChannelMembers(SessionApi(api), tokens.signIns, AppConfiguration.Ready(AppEnvironment.PROD, "https://app.example.com"))
        val model = ChannelMembersViewModel(
            members,
            ConversationRepository(
                FakeConversationDao(), SessionApi(api), SessionApi(FakeWorkspaceApi().apply { projects = { listOf(project("WEB")) } }), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns,
            ),
            tokens.signIns,
        )
        val state get() = model.state.value
        val names get() = state.roster?.people?.map { if (it.isBlocked) "${it.name} blocked" else it.name }

        init {
            api.roster = {
                val isAsked = api.blockedAsked.last() == IncludeBlockedChannelListMembers.TRUE
                ChannelListMembers200Response(
                    canInvite = isAdmin && !isArchived, inviteCandidates = emptyList(),
                    members = people.filter { it != "Alan" || isAsked && isAdmin }.map {
                        ChannelListMembers200ResponseMembersInner(
                            canRemove = isAdmin && it != "Ada", name = it, role = if (it == "Ada" && isAdmin) "ADMIN" else "MEMBER", userId = idOf("user:$it"), blocked = true.takeIf { _ -> it == "Alan" },
                        )
                    },
                )
            }
        }

        fun remove(name: String) = model.remove("${idOf("user:$name")}")
    }

    private fun channel(isPrivate: Boolean = true, before: Channel.() -> Unit = {}, test: suspend TestScope.(Channel) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val channel = Channel().apply(before)
        try {
            channel.model.start("team", "${idOf("secret")}", isPrivate)
            runCurrent()
            test(channel)
        } finally {
            channel.model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onlyAPrivateChannelAsksForTheBlocked() {
        channel { channel ->
            assertEquals(listOf(IncludeBlockedChannelListMembers.TRUE), channel.api.blockedAsked.toList())
            assertEquals(listOf("Ada", "Alan blocked", "Ken"), channel.names)
        }
        channel(isPrivate = false) { channel ->
            assertEquals(listOf(null), channel.api.blockedAsked.toList())
            assertEquals(listOf("Ada", "Ken"), channel.names)
        }
        channel(before = { isAdmin = false }) { channel ->
            assertEquals(listOf(IncludeBlockedChannelListMembers.TRUE), channel.api.blockedAsked.toList())
            assertEquals(listOf("Ada", "Ken"), channel.names)
        }
    }

    @Test
    fun somebodyBlockedIsRemovedFromAChannel() {
        for (isGone in listOf(false, true)) channel { channel ->
            if (isGone) channel.people -= "Alan"
            val gate = CompletableDeferred<Unit>()
            val remove = channel.api.remove
            channel.api.remove = { gate.await(); remove(it) }
            channel.remove("Alan")
            runCurrent()
            assertEquals(listOf("Ada", "Alan blocked", "Ken"), channel.names)
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf("Ada", "Ken"), channel.names)
            assertNull(channel.state.notice)
            assertEquals("one read after it", 2, channel.api.blockedAsked.size)
        }
    }

    @Test
    fun aLostAnswerOfAChannelEndsInWhatIsTrue() {
        for (isArchived in listOf(false, true)) channel(before = { this.isArchived = isArchived }) { channel ->
            val remove = channel.api.remove
            channel.api.remove = { throw IOException("lost") }
            channel.remove("Alan")
            runCurrent()
            assertEquals(MembersNotice.REMOVE_FAILED, channel.state.notice)
            assertTrue("Alan blocked" in channel.names!!)
            channel.api.remove = { remove(it); throw IOException("lost") }
            channel.remove("Alan")
            runCurrent()
            assertNull(channel.state.notice)
            assertEquals(listOf("Ada", "Ken"), channel.names)
        }
        // Nobody else is left.
        channel(before = { people -= "Ken"; isArchived = true }) { channel ->
            val remove = channel.api.remove
            channel.api.remove = { remove(it); throw IOException("lost") }
            channel.remove("Alan")
            runCurrent()
            assertNull(channel.state.notice)
            assertEquals(listOf("Ada"), channel.names)
        }
    }

    @Test
    fun aRosterWithoutTheRightDoesNotSettleALostRemoval() = channel { channel ->
        channel.api.remove = { channel.isAdmin = false; throw IOException("lost") }
        channel.remove("Alan")
        runCurrent()
        assertEquals(listOf("Ada", "Ken"), channel.names)
        assertEquals(MembersNotice.REMOVE_UNCLEAR, channel.state.notice)
        // Somebody who is not blocked would be there.
        channel.isAdmin = true
        channel.model.load()
        runCurrent()
        channel.remove("Ken")
        channel.people -= "Ken"
        runCurrent()
        assertNull(channel.state.notice)
    }

    /** 403: the right goes at once, and the blocked with it. */
    @Test
    fun theBlockedGoWithTheRight() = channel { channel ->
        channel.api.remove = { throw refusal(403, "channel.forbidden") }
        channel.api.roster = { throw IOException("offline") }
        channel.remove("Alan")
        runCurrent()
        assertEquals(MembersNotice.FORBIDDEN, channel.state.notice)
        assertEquals(listOf("Ada", "Ken"), channel.names)
        // The same for a right that is lost between the two reads.
        val other = Channel()
        other.api.invites = { throw refusal(403, "channel.forbidden") }
        val read = other.members.read("team", "${idOf("secret")}", isPrivate = true) as MembersRead.Loaded
        assertEquals(listOf("Ada", "Ken"), read.roster.people.map { it.name })
        assertFalse(read.roster.canInvite)
        other.model.viewModelScope.cancel()
    }
}
