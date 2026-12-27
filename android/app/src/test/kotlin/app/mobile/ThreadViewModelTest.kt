package app.mobile

import app.mobile.chats.LiveMessageKind
import app.mobile.chats.ThreadFailure
import app.mobile.chats.ThreadReply
import app.mobile.data.local.MemberEntity
import app.mobile.realtime.ConnectionState
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedNotice
import app.mobile.ui.feed.ThreadFollow
import app.mobile.ui.feed.ThreadViewModel
import app.mobile.ui.feed.initialsOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the thread's screen gets (UL-600), and who follows its end. */
class ThreadViewModelTest {
    private fun ThreadViewModel.bodies() = ui.value.replies.map { it.body }

    @Test
    fun theScreenHasTheRootTheRepliesAndWhoWroteThem() = threadWorld {
        base.dao.upsertMembers(listOf(MemberEntity("team", "$ADA", "Ada")))
        api.put(serverReply(4, author = ME))
        api.put(serverReply(2, version = 2, deleted = true))
        val model = shown()
        val ui = model.ui.value
        assertEquals("m1", ui.root?.body)
        assertEquals(listOf("Ada", "Ada", "Ada", null), ui.replies.map { it.authorName })
        assertEquals(listOf(false, false, false, true), ui.replies.map { it.own })
        assertEquals(listOf(false, true, false, false), ui.replies.map { it.deleted })
        assertEquals(4, ui.replyCount)
        assertTrue("no message of the channel", ui.replies.none { it.canReact || it.canStartThread || it.seq != null })
    }

    @Test
    fun theReaderAtTheEndIsFollowedAndSeesNoPill() = threadWorld {
        val model = shown()
        assertEquals("it opens at the message", false, model.ui.value.following)
        model.noteMoved(atEnd = true, back = false)
        replied(4)
        model.noteMoved(atEnd = false, back = false)
        replied(5)
        assertEquals(listOf(true, 0), listOf(model.ui.value.following, model.ui.value.newCount))
        assertEquals(replyBodies(1..5), model.bodies())
    }

    @Test
    fun aReaderWhoScrolledUpGetsAPillThatLeadsToTheEnd() = threadWorld {
        val model = shown()
        model.noteMoved(atEnd = true, back = false)
        model.noteMoved(atEnd = false, back = true)
        replied(4)
        replied(5, author = ME)
        replied(6)
        assertEquals(listOf(false, 2), listOf(model.ui.value.following, model.ui.value.newCount))
        model.goToEnd()
        now()
        assertEquals(listOf(true, 0), listOf(model.ui.value.following, model.ui.value.newCount))
    }

    @Test
    fun theEndOfThePagesLoadedIsNotTheEnd() = threadWorld(count = 120) {
        val model = shown()
        model.noteMoved(atEnd = true, back = false)
        assertEquals(false, model.ui.value.following)
        replied(121)
        assertEquals(1, model.ui.value.newCount)
        assertEquals("what was there is no news", 121, model.ui.value.replyCount)
        model.goToEnd()
        settle()
        assertEquals(replyBodies(1..121), model.bodies())
        assertEquals(listOf(true, 0), listOf(model.ui.value.following, model.ui.value.newCount))
    }

    /** They read on from where they are. */
    @Test
    fun aPageTheReaderAskedForDoesNotTakeThemToTheEnd() = threadWorld(count = 60) {
        val model = shown()
        model.goToEnd()
        settle()
        assertTrue(model.ui.value.following)
        val other = shown()
        // On the way to the end a page failed.
        api.failures += httpError(500)
        other.goToEnd()
        settle()
        assertEquals(listOf(50, true), listOf(other.ui.value.replies.size, other.ui.value.moreFailed))
        other.loadMore()
        settle()
        assertEquals(listOf(60, false), listOf(other.ui.value.replies.size, other.ui.value.following))
    }

    /** During a change of the layout the next screen may come before the last one goes. */
    @Test
    fun theThreadEndsWithItsLastScreen() = threadWorld {
        val model = shown()
        model.noteShown(base.channel, rootId)
        model.noteHidden(keeps = false)
        settle()
        assertEquals(3, model.bodies().size)
        assertEquals(1, api.asked.size)

        model.noteHidden(keeps = true)
        model.noteShown(base.channel, rootId)
        settle()
        assertEquals("a rotation", 1, api.asked.size)

        model.noteHidden(keeps = false)
        now()
        assertNull(model.ui.value.root)
        reconnect()
        settle()
        assertEquals(1, api.asked.size)

        model.noteShown(base.channel, rootId)
        settle()
        assertEquals(2, api.asked.size)
        assertEquals(3, model.bodies().size)
    }

    @Test
    fun aRefusalShowsNothingAndForgetsWhereTheReaderWas() = threadWorld {
        val model = shown()
        model.goToEnd()
        api.failure = ::noMessage
        reconnect()
        val ui = model.ui.value
        assertEquals(listOf(null, 0, 0, false, ThreadFailure.NOT_AVAILABLE), listOf(ui.root, ui.replies.size, ui.replyCount, ui.following, ui.failure))
        api.failure = null
        model.reload()
        settle()
        assertEquals(listOf(3, false), listOf(model.bodies().size, model.ui.value.following))
    }

    @Test
    fun aSignOutEmptiesTheScreen() = threadWorld {
        val model = shown()
        base.tokens.signIns.change {
            threads.onSignOut()
            base.messages.onSignOut()
            base.tokens.save(null)
        }
        settle()
        assertEquals(listOf(null, 0, 0), listOf(model.ui.value.root, model.bodies().size, model.ui.value.replyCount))
    }

    /** The root as its feed shows it. */
    @Test
    fun theRootFollowsItsMessage() = threadWorld {
        val model = shown()
        base.hearEdit(1)
        assertEquals("new", model.ui.value.root?.body)
        base.hearEdit(1, deleted = true)
        assertEquals(listOf(true, 3), listOf(model.ui.value.root?.deleted, model.bodies().size))
        assertEquals(3, LiveMessageKind.entries.size)
    }

    /** Before the server has answered. */
    @Test
    fun theReadersOwnEditOfTheRootShowsAtOnce() = threadWorld {
        base.api.server[0] = base.api.server[0].copy(authorId = ME)
        base.messages.refreshLatest(base.channel)
        val model = shown()
        val answer = kotlinx.coroutines.CompletableDeferred<Throwable?>()
        base.api.changeFailure = { answer.await() }
        val edit = base.begin { base.messages.edit("$ME", base.api.server[0].clientMsgId.toString(), "mine") }
        assertEquals("mine", model.ui.value.root?.body)
        answer.complete(httpError(403))
        edit.await()
        now()
        assertEquals("m1", model.ui.value.root?.body)
    }

    /** Asked for in the workspace that was left: it begins anew. */
    @Test
    fun anotherWorkspaceBeginsTheThreadAnew() = threadWorld {
        val model = shown()
        assertEquals(1, api.asked.size)
        base.workspaces.switchTo("other")
        settle()
        assertEquals(2, api.asked.size)
        assertEquals(3, model.bodies().size)
    }

    @Test
    fun aThreadThatFailedToLoadIsAskedForAgain() = threadWorld {
        api.failures += httpError(500)
        val model = shown()
        assertEquals(ThreadFailure.NOT_LOADED, model.ui.value.failure)
        model.reload()
        settle()
        assertEquals(3, model.bodies().size)
        connection(ConnectionState.OFFLINE)
        assertEquals(ConnectionState.OFFLINE, model.connection.value)
    }

    // Writing (UL-989); the rest is in ThreadComposerTest.

    private suspend fun ThreadWorld.moderator(): ThreadViewModel {
        base.workspaces.refresh()
        base.channelsApi.byId = { channelDetails(canManage = true) }
        return shown()
    }

    @Test
    fun aModeratorDeletesTheReplyOfSomebodyElse() = threadWorld {
        val model = moderator()
        val row = model.ui.value.replies.first()
        assertEquals(listOf(true, false), listOf(row.canDelete, row.canEdit))
        model.delete(row)
        now()
        val gone = model.ui.value.replies.first()
        assertEquals(listOf(true, true, false), listOf(gone.deleted, gone.deletedByModerator, gone.canDelete))
        assertEquals("the author's name is not mine to write as", false, shownWithoutRight().canDelete)
    }

    private fun ThreadWorld.shownWithoutRight(): FeedItem {
        base.channelsApi.byId = { channelDetails(canManage = false) }
        return shown().ui.value.replies[1]
    }

    @Test
    fun theRightToModerateGoesWithARefusal() = threadWorld {
        val model = moderator()
        base.open()
        assertTrue(model.ui.value.replies.first().canDelete && base.item(2).canDelete)
        base.channelsApi.byId = { channelDetails(canManage = false) }
        api.writes += FakeThreadsApi.Write(httpError(403, """{"code":"message.forbidden"}"""))
        model.delete(model.ui.value.replies.first())
        now()
        assertEquals(FeedNotice.FORBIDDEN, model.ui.value.notice)
        assertEquals("reply 1", model.ui.value.replies.first().body)
        assertTrue("in the thread and in the feed", !model.ui.value.replies.first().canDelete && !base.item(2).canDelete)
    }

    /** Neither a failure without that answer nor the refusal of an own reply is about the right. */
    @Test
    fun theRightToModerateOutlivesOtherFailures() = threadWorld {
        api.put(serverReply(4, author = ME, body = "mine"))
        val model = moderator()
        base.open()
        base.channelsApi.byId = { channelDetails(canManage = false) }
        api.writes += FakeThreadsApi.Write(httpError(500))
        model.delete(model.ui.value.replies.first())
        now()
        assertEquals(FeedNotice.UNAVAILABLE, model.ui.value.notice)
        api.writes += FakeThreadsApi.Write(httpError(403, """{"code":"message.forbidden"}"""))
        model.delete(model.ui.value.replies.last())
        now()
        assertEquals(FeedNotice.FORBIDDEN, model.ui.value.notice)
        assertTrue("in the thread and in the feed", model.ui.value.replies.first().canDelete && base.item(2).canDelete)
    }

    /** The deletion of somebody else came first: the reply is gone, and the right too. */
    @Test
    fun theRightGoesWithARefusalOfADeletedReplyToo() = threadWorld {
        val model = moderator()
        base.open()
        base.channelsApi.byId = { channelDetails(canManage = false) }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>().also { api.heldWrite = it }
        api.writes += FakeThreadsApi.Write(httpError(403, """{"code":"message.forbidden"}"""))
        model.delete(model.ui.value.replies.first())
        now()
        hear(serverReply(1, version = 2, deleted = true))
        api.heldWrite = null
        gate.complete(Unit)
        now()
        assertEquals(null, model.ui.value.notice)
        assertTrue(model.ui.value.replies.first().deleted)
        assertTrue("in the thread and in the feed", !model.ui.value.replies[1].canDelete && !base.item(2).canDelete)
    }

    /** The question was open when the right went. */
    @Test
    fun aDeletionWithoutTheRightIsNotAskedFor() = threadWorld {
        val model = moderator()
        val row = model.ui.value.replies.first()
        base.channelsApi.byId = { channelDetails(canManage = false) }
        base.messages.noteModerationRefused(base.channel)
        settle()
        model.delete(row)
        now()
        assertEquals(FeedNotice.FORBIDDEN, model.ui.value.notice)
        assertTrue(api.changed.isEmpty())
    }

    // By themselves.

    private fun reply(n: Int, author: String = "ada") = ThreadReply("r$n", n, author, "k$n", "", 0, edited = false, deleted = false, deletedByModerator = false, version = 1)

    @Test
    fun newRepliesAreCountedFromWhatWasThereAndWithoutOwnOnes() {
        val opened = ThreadFollow().shown(loadedThrough = 50, newestKnown = 80)
        assertEquals(0, opened.newCount(emptyList(), 80, "me"))
        assertEquals(3, opened.newCount(emptyList(), 83, "me"))
        assertEquals("own ones in any case", 1, opened.newCount(listOf(reply(81, "ME"), reply(82, "me"), reply(83)), 83, "me"))
        assertEquals("nobody is known", 3, opened.newCount(listOf(reply(81)), 83, null))
        assertEquals("nothing goes back", 0, opened.goToEnd().shown(83, 83).shown(80, 83).newCount(emptyList(), 83, "me"))
        assertEquals("not opened yet", 0, ThreadFollow().newCount(emptyList(), 9, "me"))
    }

    @Test
    fun initialsAreOfTwoWords() {
        assertEquals(listOf("AL", "Р", "A", "😀", "JP", ""), listOf("Ada Lovelace", "роман", " ada ", "😀 ", "Jean Paul Marat", "").map(::initialsOf))
    }

    @Test
    fun onlySentMessagesHaveAThread() {
        val item = FeedItem(
            authorId = "ada", clientMsgId = "k", authorName = null, body = "", createdAt = 0, edited = false, deleted = false, deletedByModerator = false,
            status = app.mobile.data.local.MessageStatus.SENT, seq = 1, id = "m",
        )
        val line = app.mobile.ui.feed.FeedThread(1, 0, listOf(null))
        assertEquals(listOf(true, false, false), listOf(item, item.copy(deleted = true), item.copy(id = null, seq = null)).map { it.canStartThread })
        assertEquals("its line is there to tap", listOf(true, false), listOf(item.copy(deleted = true, thread = line), item).map { it.hasThread })
        assertEquals(false, item.copy(thread = line).canStartThread)
    }
}
