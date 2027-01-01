package app.mobile

import android.app.Application
import app.mobile.data.local.ConversationKind
import app.mobile.ui.chats.GroupNotice
import app.mobile.ui.chats.NewMessageState
import app.mobile.ui.chats.SheetPeople
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What was asked for before the last refusal of the workspace adds and opens no conversation when it is answered (UL-1110), and the names of the
 * authors are read again after a read that failed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LateConversationTest {
    @After fun reset() = Dispatchers.resetMain()

    private fun world(block: suspend WorkspaceRefusalWorld.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val world = WorkspaceRefusalWorld(this)
        try {
            world.others = listOf("Ada")
            world.open()
            world.disconnect()
            world.block()
        } finally {
            world.close()
        }
    }

    /** What the user sees of the workspace when the old answer comes. */
    private enum class Then { REFUSED, BACK, BACK_UNSEEN }

    private val WorkspaceRefusalWorld.sheet get() = process.chats.newMessage.value as NewMessageState.Ready
    private val WorkspaceRefusalWorld.opening get() = process.pushOpen.openings.waiting.value
    private suspend fun WorkspaceRefusalWorld.isListed() = process.conversations.isListed("team", "$made")
    private fun request(kind: ConversationKind) = if (kind == ConversationKind.GROUP) "team create group" else "team open direct"

    private fun WorkspaceRefusalWorld.refuse() {
        memberOf -= "team"
        people("team")
        later(1)
        assertTrue(process.closed.isRefusedWorkspace("team"))
    }

    private fun WorkspaceRefusalWorld.comeBack() {
        memberOf += "team"
        list("team")
        later(1)
        assertFalse(process.closed.isRefusedWorkspace("team"))
    }

    private fun WorkspaceRefusalWorld.happen(then: Then) {
        if (then == Then.BACK_UNSEEN) {
            process.messages.reactions.refuseWorkspace("team", emptyList())
            process.closed.onWorkspaceListed("team", emptyList(), process.closed.nextMoment())
        } else {
            refuse()
            if (then == Then.BACK) comeBack()
        }
    }

    /** The sheet has one person ticked, or two for a group, and something typed. */
    private fun WorkspaceRefusalWorld.pick(kind: ConversationKind): Set<String> {
        process.chats.startNewMessage()
        later(1)
        sheet.members.take(if (kind == ConversationKind.GROUP) 2 else 1).forEach { process.chats.togglePerson(it.userId) }
        process.chats.searchPeople("a")
        return sheet.picked
    }

    private fun WorkspaceRefusalWorld.press(request: String, press: () -> Unit): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        gates[request] = gate
        press()
        later(1)
        assertEquals(1, asked[request])
        gates -= request
        return gate
    }

    private val kinds = listOf(ConversationKind.DIRECT, ConversationKind.GROUP)

    @Test
    fun anOldAnswerAddsNothingAndOpensNothing() {
        for (kind in kinds) for (then in Then.entries) world {
            val case = "$kind, $then"
            val picked = pick(kind)
            val old = press(request(kind)) { process.chats.submitNewMessage() }
            happen(then)
            val seen = process.access.count("$made")
            asked.clear()
            old.complete(Unit)
            later(1)
            assertFalse(case, isListed())
            assertNull(case, opening)
            assertEquals("the list is read again, but not of a refused workspace: $case", if (then == Then.REFUSED) null else 1, asked["team groups"])
            assertEquals(case, listOf(picked, "a", null, false), sheet.run { listOf(this.picked, query, failed, opening) })
            assertEquals("no news of the channel: $case", seen, process.access.count("$made"))
            // The group exists, and the next press asks for the same one.
            assertEquals(case, GroupNotice.MayExist.takeIf { kind == ConversationKind.GROUP }, sheet.notice)

            madeListedAs = kind
            if (then == Then.REFUSED) comeBack() else list("team")
            later(1)
            assertTrue("a later list names it: $case", isListed())
            assertNull("it opens nothing by itself: $case", opening)
            assertEquals(case, SheetPeople.Read, sheet.people)
            process.chats.submitNewMessage()
            later(1)
            assertEquals(case, "$made", opening?.channelId)
            assertNull(case, process.chats.newMessage.value)
            if (kind == ConversationKind.GROUP) assertEquals("one group: $case", 1, groupKeys.toSet().size)
            assertTrue(case, process.chats.take(opening!!))
        }
    }

    /** The workspace is open, and its list of after the refusal has the conversation: that is no old news. */
    @Test
    fun whatAFreshListNamesOpens() {
        for (kind in kinds) world {
            pick(kind)
            val old = press(request(kind)) { process.chats.submitNewMessage() }
            madeListedAs = kind
            happen(Then.BACK)
            old.complete(Unit)
            later(1)
            assertEquals("$kind", "$made", opening?.channelId)
            assertNull("$kind", process.chats.newMessage.value)
            assertTrue("$kind", process.chats.take(opening!!))
        }
    }

    /** That list names it no more once the workspace is refused again, although its row is still there. */
    @Test
    fun aListOfBeforeTheRefusalOpensNothing() {
        for (kind in kinds) world {
            madeListedAs = kind
            list("team")
            later(1)
            assertTrue(isListed())
            pick(kind)
            val old = press(request(kind)) { process.chats.submitNewMessage() }
            happen(Then.REFUSED)
            old.complete(Unit)
            later(1)
            assertNull("$kind", opening)
            assertEquals("$kind", if (kind == ConversationKind.GROUP) 2 else 1, sheet.picked.size)
        }
    }

    /** "It exists, the list brings it" is not said of an old answer. */
    @Test
    fun anOldAnswerOpensNothingWhenRoomFailsToo() {
        for (kind in kinds) world {
            pick(kind)
            val old = press(request(kind)) { process.chats.submitNewMessage() }
            happen(Then.BACK)
            withoutLookup {
                old.complete(Unit)
                later(1)
                assertNull("$kind", opening)
                assertFalse("$kind", sheet.opening)
            }
        }
    }

    /** It was good when it came, and is not when the shell takes it. */
    @Test
    fun aRefusalBeforeTheShellTakesItOpensNothing() {
        for (kind in kinds) world {
            pick(kind)
            process.chats.submitNewMessage()
            later(1)
            val waiting = opening!!
            refuse()
            assertFalse("$kind", process.chats.take(waiting))
        }
    }

    /** "Open conversation" of a group that exists already, by the word of the server. */
    @Test
    fun anOldAnswerAboutAnEarlierGroupAddsNothing() {
        for (then in Then.entries) world {
            val picked = pick(ConversationKind.GROUP)
            answers["team create group"] = { usedKey(made) }
            process.chats.submitNewMessage()
            later(1)
            answers.clear()
            assertTrue("$then", sheet.canOpenEarlier)
            val old = press("$made details") { process.chats.openEarlierGroup() }
            happen(then)
            old.complete(Unit)
            later(1)
            assertFalse("$then", isListed())
            assertNull("$then", opening)
            assertEquals("$then", picked to false, sheet.picked to sheet.opening)
        }
    }

    private fun usedKey(made: java.util.UUID) = httpError(409, """{"code":"channel.client_request_id_reused","channelId":"$made"}""")

    @Test
    fun anOldWordOnAnEarlierGroupIsNoNewsOfIt() {
        for (then in Then.entries) world {
            val picked = pick(ConversationKind.GROUP)
            answers["team create group"] = { usedKey(made) }
            val old = press("team create group") { process.chats.submitNewMessage() }
            happen(then)
            val seen = process.access.count("$made")
            old.complete(Unit)
            later(1)
            assertEquals("$then", seen, process.access.count("$made"))
            assertEquals("$then", picked to false, sheet.picked to sheet.opening)
        }
    }

    @Test
    fun anEarlierGroupIsNotTakenAfterARefusal() = world {
        madeListedAs = ConversationKind.GROUP
        list("team")
        later(1)
        pick(ConversationKind.GROUP)
        answers["team create group"] = { usedKey(made) }
        process.chats.submitNewMessage()
        later(1)
        process.chats.openEarlierGroup()
        later(1)
        val waiting = opening!!
        assertEquals("$made", waiting.channelId)
        refuse()
        assertFalse(process.chats.take(waiting))
    }

    private fun WorkspaceRefusalWorld.typeChannel() {
        process.newChannel.start("TEAM")
        process.newChannel.updateName("made")
        process.newChannel.updateDescription("what it is for")
        later(1)
    }

    /** The answer is as good as lost: the text stays, and the sheet names the channel once a list does. */
    @Test
    fun anOldAnswerAddsNoChannelAndKeepsTheText() {
        for (then in Then.entries) world {
            typeChannel()
            val old = press("team create") { process.newChannel.submit() }
            happen(then)
            old.complete(Unit)
            later(1)
            assertFalse("$then", isListed())
            assertNull("$then", opening)
            assertNull("$then", process.newChannel.made.value)
            val kept = process.newChannel.state.value
            assertEquals("$then", listOf("made", "what it is for", false, true), kept?.run { listOf(name, description, submitting, mayExist) })
            madeListedAs = ConversationKind.CHANNEL
            if (then == Then.REFUSED) comeBack() else list("team")
            later(1)
            assertTrue("$then", isListed())
            assertNull("$then", opening)
            assertEquals("$then", "$made", process.newChannel.state.value?.found?.id)
            process.newChannel.openFound()
            assertEquals("$then", "$made", opening?.channelId)
            assertTrue("$then", process.chats.take(opening!!))
        }
    }

    @Test
    fun aChannelThatAFreshListNamesOpens() = world {
        typeChannel()
        val old = press("team create") { process.newChannel.submit() }
        madeListedAs = ConversationKind.CHANNEL
        happen(Then.BACK)
        old.complete(Unit)
        later(1)
        assertNull(process.newChannel.state.value)
        assertTrue(process.chats.take(opening!!))
    }

    /** The refusal comes while the channel is being stored: the sheet has gone by then, and the next one has the text. */
    @Test
    fun aRefusalWhileTheChannelIsStoredKeepsTheText() {
        for (isRoomWell in listOf(true, false)) world {
            typeChannel()
            process.scope.launch(Dispatchers.Unconfined) {
                process.newChannel.state.first { it == null }
                process.messages.reactions.refuseWorkspace("team", emptyList())
            }
            if (isRoomWell) {
                process.newChannel.submit()
                later(1)
                assertFalse(isListed())
            } else {
                withoutLookup {
                    process.newChannel.submit()
                    later(1)
                }
            }
            assertNull(opening)
            assertNull(process.newChannel.state.value)
            comeBack()
            process.newChannel.start("TEAM")
            later(1)
            assertEquals(listOf("made", "what it is for", true), process.newChannel.state.value?.run { listOf(name, description, mayExist) })
        }
    }

    /** The shell takes it after a refusal that is over already: only a list says that the channel is the reader's. */
    @Test
    fun aChannelOfBeforeARefusalIsNotTaken() {
        for (isNamed in listOf(false, true)) world {
            typeChannel()
            // The read after the answer fails: only the answer itself lists the channel.
            if (!isNamed) answers["team groups"] = { httpError(500) }
            process.newChannel.submit()
            later(1)
            val waiting = opening!!
            assertTrue("$isNamed", isNamed || isListed())
            if (isNamed) madeListedAs = ConversationKind.CHANNEL
            happen(if (isNamed) Then.BACK else Then.BACK_UNSEEN)
            assertEquals("$isNamed", isNamed, process.chats.take(waiting))
        }
    }

    // The names of the authors.

    private val WorkspaceRefusalWorld.names get() = process.feed.memberNames.value.values

    @Test
    fun namesThatCouldNotBeReadAreReadWithTheNextList() = world {
        personOf = { "$it renamed" }
        answers["team members"] = { httpError(500) }
        refuseByTheList()
        comeBack()
        assertFalse("team renamed" in names)
        asked.clear()
        later(600_000)
        assertNull("not by itself", asked["team members"])
        list("other")
        later(1)
        assertNull("another workspace says nothing of this one", asked["team members"])
        list("team")
        later(60_000)
        assertEquals("once for a list", 1, asked["team members"])
        answers.clear()
        list("team")
        later(1)
        assertTrue("team renamed" in names)
        asked.clear()
        list("team")
        later(60_000)
        assertNull("nothing is owed any more", asked["team members"])
    }

    /** As [refuse], by a request that is none for the people. */
    private fun WorkspaceRefusalWorld.refuseByTheList() {
        memberOf -= "team"
        list("team")
        later(1)
        assertTrue(process.closed.isRefusedWorkspace("team"))
    }

    @Test
    fun namesAreNotAskedForWhileTheWorkspaceIsRefused() = world {
        answers["team members"] = { httpError(500) }
        refuseByTheList()
        comeBack()
        // A list of before the refusal is stored after it, and opens nothing.
        val old = CompletableDeferred<Unit>()
        gates["team groups"] = old
        list("team")
        later(1)
        gates.clear()
        refuseByTheList()
        asked.clear()
        old.complete(Unit)
        later(1)
        assertTrue(process.closed.isRefusedWorkspace("team"))
        assertNull(asked["team members"])
        answers.clear()
        personOf = { "$it renamed" }
        comeBack()
        assertEquals(1, asked["team members"])
        assertTrue("team renamed" in names)
    }

    /** At the start of the app there was no refusal at all. */
    @Test
    fun namesThatFailedAtTheStartAreReadWithTheNextList() = world {
        answers["team members"] = { httpError(500) }
        personOf = { "$it renamed" }
        restart()
        later(1)
        assertNotNull(asked["team members"])
        assertFalse("team renamed" in names)
        answers.clear()
        list("team")
        later(1)
        assertTrue("team renamed" in names)
    }
}
