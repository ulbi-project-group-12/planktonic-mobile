package app.mobile

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.models.ChannelCreateRequest
import app.mobile.api.models.ChannelList200ResponseInner
import app.mobile.api.models.ChannelUpdate200Response
import app.mobile.api.models.ProjectList200ResponseInner
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.NewChannels
import app.mobile.chats.NewGroups
import app.mobile.data.local.AppDatabase
import app.mobile.push.PendingPushOpen
import app.mobile.push.PushTarget
import app.mobile.tasks.ProjectRepository
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.ui.chats.NewChannelDrafts
import app.mobile.ui.chats.NewChannelViewModel
import app.mobile.ui.chats.ProjectAccess
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.feed.SavedTexts
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.coroutines.ContinuationInterceptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.UnknownHostException
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.random.Random

/**
 * "New channel" (UL-619) with everything that can come between, in random order: creation with lost and late answers, removals,
 * refusals, tapped notifications, workspace switches, other sheets, another account, and a shell that takes its time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NewChannelRandomTest {
    @After fun reset() = Dispatchers.resetMain()

    class Chan(val id: UUID, val name: String, val priv: Boolean, var archived: Boolean = false, var readable: Boolean = true)
    class Proj(val key: String, val name: String, var listed: Boolean = true, var member: Boolean = true, val chans: MutableList<Chan> = mutableListOf())
    class Srv(val who: String) {
        val ws = listOf("team", "other").associateWith { s -> listOf("CORE", "WEB", "OPS").map { Proj(it, "$who/$s/$it") } }
        fun all(slug: String) = ws.getValue(slug)
    }

    private fun run(seed: Int) = runTest(StandardTestDispatcher()) {
        val rnd = Random(seed)
        val disp = coroutineContext[ContinuationInterceptor.Key]!! as CoroutineDispatcher
        Dispatchers.setMain(disp)
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).allowMainThreadQueries().setQueryCoroutineContext(disp).build()
        val tokens = signedInStore()
        val servers = mutableMapOf<Int, Srv>()
        fun srv() = servers.getOrPut(tokens.signIns.current ?: -1) { Srv("u${tokens.signIns.current}") }
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        var calm = false
        suspend fun gate() { if (!calm) CompletableDeferred<Unit>().also { gates += it }.await() }
        var posts = 0; var out = 0; var n = 0
        val log = mutableListOf<String>()
        val made = mutableMapOf<String, Pair<String, String>>()
        // The model of the order: the step of the last wish, and the wish that each new channel came of.
        var step = 0
        var lastWish = 0
        val pressedAt = mutableMapOf<String, Int>()
        val wishOf = mutableMapOf<String, Int>()
        val removed = mutableSetOf<String>()
        val tapped = mutableListOf<PendingPushOpen.Opening>()
        val fakeC = FakeChannelsApi(); val fakeW = FakeWorkspaceApi()
        fakeW.list = { listOf(workspace("team"), workspace("other")) }
        val wApi = object : WorkspaceApi by fakeW {
            override suspend fun projectList(slug: String): List<ProjectList200ResponseInner> {
                val s = srv(); gate(); if (!calm && rnd.nextInt(6) == 0) { gate(); throw IOException("p") }
                val a = s.all(slug).filter { it.listed }.map { project(it.key, it.name).copy(canCreateChannel = it.member) }
                gate(); return a
            }
        }
        val cApi = object : ChannelsApi by fakeC {
            override suspend fun channelList(slug: String, key: String): List<ChannelList200ResponseInner> {
                val s = srv(); gate(); if (!calm && rnd.nextInt(8) == 0) throw IOException("c")
                val p = s.all(slug).single { it.key == key }
                if (!p.listed) throw httpError(404)
                val a = if (!p.member) emptyList() else p.chans.filter { it.readable }.map { channel(it.name, if (it.priv) "PRIVATE" else "PUBLIC", if (it.archived) OffsetDateTime.now() else null).copy(id = it.id) }
                gate(); return a
            }
            override suspend fun channelCreate(slug: String, key: String, channelCreateRequest: ChannelCreateRequest): ChannelUpdate200Response {
                val s = srv(); posts++; out++
                try {
                    if (rnd.nextInt(12) == 0) throw UnknownHostException()
                    gate()
                    if (rnd.nextInt(8) == 0) throw httpError(429, """{"retryAfterSeconds":5}""")
                    if (rnd.nextInt(8) == 0) throw IOException("lost before")
                    val p = s.all(slug).single { it.key == key }
                    if (!p.listed) { gate(); throw httpError(404) }
                    if (!p.member) { gate(); throw httpError(403) }
                    if (s.all(slug).any { q -> q.chans.any { it.name.equals(channelCreateRequest.name, true) } }) { gate(); throw httpError(409) }
                    val c = Chan(UUID(rnd.nextLong(), rnd.nextLong()), channelCreateRequest.name, channelCreateRequest.type == ChannelCreateRequest.Type.PRIVATE)
                    p.chans += c; made[c.id.toString()] = s.who to slug
                    wishOf[c.id.toString()] = pressedAt.getValue("${s.who}/$slug/$key")
                    log += "made ${c.name} in $slug/$key"
                    gate()
                    when (rnd.nextInt(4)) { 0 -> throw IOException("lost after"); 1 -> throw httpError(502) }
                    return ChannelUpdate200Response(null, "", c.id, c.name, if (c.priv) "PRIVATE" else "PUBLIC")
                } finally { out-- }
            }
        }
        val current = MemoryCurrentWorkspaceStore()
        val workspaces = WorkspaceRepository(db.workspaceDao(), current, PendingInvite(), SessionApi(wApi), SessionApi(FakeInviteApi()), tokens.signIns)
        val projects = ProjectRepository()
        val conv = ConversationRepository(db.conversationDao(), SessionApi(cApi), SessionApi(wApi), db.currentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns, projects = projects)
        val push = PendingPushOpen()
        val saved = SavedStateHandle()
        val chats = ChatsViewModel(workspaces, conv, FakeRealtime(), push, tokens.signIns, NewGroups(SessionApi(cApi), tokens.signIns), DepartedChats(), projects)
        val vm = NewChannelViewModel(workspaces, conv, projects, NewChannels(SessionApi(cApi), tokens.signIns), push, tokens.signIns, saved, SavedTexts())
        val job = launch { chats.list.collect {} }
        calm = true; workspaces.refresh(); current.set("team"); runCurrent(); calm = false
        val typed = mutableMapOf<String, String>()
        var presses = 0
        fun place() = "${tokens.signIns.current}/${current.slug.value}/${vm.state.value?.projectKey}"
        fun shellTakes(where: String) {
            val opening = chats.opened.value ?: return
            if (!chats.take(opening)) return
            val id = opening.channelId
            assertEquals("$where opened", "u${tokens.signIns.current}" to current.slug.value, made[id])
            if (opening.yields) {
                assertFalse("$where opened a removed one", id in removed)
                assertEquals("$where opened against a newer wish", lastWish, wishOf[id])
                log += "opened"
            } else {
                log += "notified"
            }
            // As the shell tells of its own change.
            chats.leave()
        }
        suspend fun checkNow(what: String) {
            val who = "u${tokens.signIns.current}"; val slug = current.slug.value
            val where = "seed $seed after $what\n${log.takeLast(25).joinToString("\n")}"
            assertEquals(where, presses, posts)
            vm.state.value?.let { s ->
                s.projectName?.let { assertTrue("$where: $it", it.startsWith("$who/$slug/")) }
                assertEquals("$where text", typed[place()].orEmpty(), s.name)
                if (s.access != ProjectAccess.OPEN) assertFalse(where, s.canSubmit)
            }
            vm.made.value?.let {
                assertEquals("$where told", who to slug, made[it.id])
                assertFalse("$where told of a removed one", it.id in removed)
            }
            val rows = db.conversationDao().listedChannels()
            assertEquals("$where removed, and listed", emptySet<String>(), rows.toSet() intersect removed)
            chats.list.value?.let { l -> l.sections.forEach { sec -> (sec.title as? SectionTitle.Project)?.let { assertTrue("$where section ${it.name}", it.name.startsWith(who)) } } }
            val ids = chats.list.value?.sections.orEmpty().flatMap { it.rows }.map { it.id }
            assertEquals(where, ids.size, ids.toSet().size)
        }
        try {
            repeat(160) {
                step++
                val s = srv(); val slug = current.slug.value ?: "team"
                val p = s.all(slug).random(rnd)
                val what: String
                val before = vm.state.value; val at = place()
                when (rnd.nextInt(54)) {
                    0, 1 -> { what = "start ${p.key}"; vm.start(p.key); if (vm.state.value != null && before == null && vm.state.value?.submitting == false) lastWish = step }
                    2, 3 -> { what = "type"; val t = "n${rnd.nextInt(6)}"; val st = vm.state.value; if (st != null && !st.submitting) typed[place()] = t; vm.updateName(t) }
                    4, 5, 6 -> { what = "press"; val b = vm.state.value; vm.submit(); val a = vm.state.value
                        if (b != null && !b.submitting && a?.submitting == true) { presses++; pressedAt["u${tokens.signIns.current}/$slug/${b.projectKey}"] = step; lastWish = step } }
                    7 -> { what = "dismiss"; val st = vm.state.value; if (st != null && !st.submitting) typed.remove(place()); vm.dismiss() }
                    8 -> { what = "right"; p.member = rnd.nextInt(5) > 0 }
                    9 -> { what = "listed"; p.listed = rnd.nextInt(5) > 0; if (!p.listed) p.member = false else p.member = true }
                    10 -> { what = "elsewhere"; if (p.chans.size < 6) p.chans += Chan(UUID(rnd.nextLong(), rnd.nextLong()), "e${n++}", rnd.nextBoolean()) }
                    11 -> { what = "archive"; p.chans.randomOrNull(rnd)?.let { it.archived = !it.archived } }
                    12, 13 -> { what = "refresh"; chats.refresh() }
                    14 -> { what = "workspace"; current.set(if (slug == "team") "other" else "team") }
                    15 -> { what = "openFound"; if (vm.state.value?.found != null && vm.state.value?.submitting == false) { typed.remove(place()); lastWish = step; wishOf[vm.state.value!!.found!!.id] = step }; vm.openFound() }
                    16 -> { what = "time"; advanceTimeBy(rnd.nextLong(1, 12_000)) }
                    17 -> if (rnd.nextInt(5) == 0) {
                        what = "account"
                        tokens.save(null); runCurrent()
                        assertNull(vm.state.value); assertNull(saved.get<String>(NewChannelDrafts.SAVED))
                        projects.onSignOut(); conv.onSignOut(); workspaces.onSignOut()
                        tokens.save(Tokens("a$n", "r${n++}")); launch { runCatching { workspaces.refresh() } }; current.set("team")
                    } else what = "-"
                    18, 19, 20 -> { what = "press"
                        if (vm.state.value == null) {
                            vm.start(p.key)
                            if (vm.state.value?.submitting == false) vm.updateName("m${n++}".also { typed[place()] = it })
                        }
                        val b = vm.state.value; vm.submit(); if (b != null && !b.submitting && vm.state.value?.submitting == true) { presses++; pressedAt["u${tokens.signIns.current}/$slug/${b.projectKey}"] = step; lastWish = step } }
                    21 -> { what = "notification"; s.ws.values.flatten().flatMap { it.chans }.filter { it.id.toString() in made }.randomOrNull(rnd)?.let { c ->
                        val place = made.getValue(c.id.toString()).second
                        lastWish = step
                        tapped += push.set(PushTarget(workspace(place).id.toString(), c.id.toString()))
                    } }
                    23, 24 -> { what = "removed"; p.chans.filter { it.readable }.randomOrNull(rnd)?.let { c ->
                        c.readable = false
                        launch { conv.removeChannels(listOf(c.id.toString())); removed += c.id.toString() }
                    } }
                    25 -> { what = "people"; chats.startNewMessage(); lastWish = step }
                    26 -> { what = "elsewhere in the shell"; chats.leave(); lastWish = step }
                    27 -> { what = "open the told one"; vm.made.value?.let { lastWish = step; wishOf[it.id] = step }; vm.openMade() }
                    22, 28, 29, 30, 31, 32 -> { what = "shell"; shellTakes("seed $seed\n${log.takeLast(25).joinToString("\n")}") }
                    else -> { what = "answer"; if (gates.isNotEmpty()) repeat(1 + rnd.nextInt(3)) { if (gates.isNotEmpty()) gates.removeAt(rnd.nextInt(gates.size)).complete(Unit) } }
                }
                log += what
                // The sheet that created goes with its text.
                val ran = rnd.nextInt(5) > 0 || what == "workspace" || what == "account" || what == "press"
                if (ran) runCurrent()
                if (before != null && vm.state.value == null && what != "workspace" && "$at" == "${tokens.signIns.current}/${current.slug.value}/${before.projectKey}") typed.remove(at)
                // A parked sheet's text goes when its answer says created.
                val savedNow = saved.get<String>(NewChannelDrafts.SAVED).orEmpty()
                typed.keys.toList().forEach { k -> val (a, b, c) = k.split("/"); if (a != "${tokens.signIns.current}" || (c != vm.state.value?.projectKey || b != current.slug.value) && !savedNow.contains("\"slug\":\"$b\",\"projectKey\":\"$c\"")) typed.remove(k) }
                log += "   -> ${current.slug.value} ran=$ran sheet=${vm.state.value?.run { "$projectKey '$name' sub=$submitting may=$mayExist f=$failure $access" }} typed=$typed saved=${savedNow.length}"
                if (ran && (place() == at || vm.state.value == null)) checkNow(what)
            }
            calm = true
            while (gates.isNotEmpty()) { gates.toList().also { gates.clear() }.forEach { it.complete(Unit) }; runCurrent() }
            advanceTimeBy(60_000); runCurrent()
            chats.refresh(); runCurrent(); advanceUntilIdle()
            shellTakes("seed $seed end"); runCurrent()
            assertNull("seed $seed", chats.opened.value)
            assertEquals("seed $seed: everybody who tapped was answered", emptyList<Any>(), tapped.filterNot { it.isOpen.isCompleted })
            checkNow("end")
            assertEquals(0, out)
            val slug = current.slug.value!!
            val truth = srv().all(slug).filter { it.listed }.map { q -> Triple(q.key, q.member, if (q.member) q.chans.filter { !it.archived && it.readable }.map { it.name }.sorted() else emptyList()) }
            val shown = chats.list.value!!.sections.map { q -> Triple(q.key.removePrefix("project:"), q.newChannelIn != null, q.rows.map { it.name }.sorted()) }
            assertEquals("seed $seed end\n${log.takeLast(40)}", truth, shown)
            assertFalse(vm.state.value?.submitting == true)
            stats[0] += posts; stats[1] += log.count { it == "opened" }; stats[3] += log.count { it == "notified" }; stats[2] += if (vm.state.value?.found != null) 1 else 0
        } finally {
            vm.viewModelScope.cancel(); chats.viewModelScope.cancel(); job.cancel(); runCurrent(); db.close()
        }
    }
    private val stats = IntArray(4)

    @Test fun random() {
        val from = System.getenv("RANDOM_SEED")?.toInt() ?: 0
        for (seed in from until from + (System.getenv("RANDOM_RUNS")?.toInt() ?: 100)) run(seed)
        assertTrue("posts, opened, found, notified: ${stats.toList()}", stats[0] > 100 && stats[1] > 15 && stats[3] > 15)
    }
}
