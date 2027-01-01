package app.mobile

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.auth.SignOutNote
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.ChannelHistoryEntity
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.ReplyFailure
import app.mobile.data.local.KeptMessageEntity
import app.mobile.data.local.LostTextEntity
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.MessageTask
import app.mobile.data.local.SentDraft
import app.mobile.data.local.encodeTasks
import app.mobile.data.local.tasks
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** With the real Room: rows and their channel's history are written together or not at all (UL-780). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MessageDaoTransactionTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
    private val dao = db.messageDao()

    @After
    fun close() = db.close()

    private fun row(seq: Long) = MessageEntity("ada", "c$seq", "general", "m$seq", seq, "m$seq", seq, null, false, false, 1, MessageStatus.SENT)

    @Test
    fun rowsWhoseHistoryFailsAreNotStored() {
        val history = ChannelHistoryEntity("general", hasMoreBefore = true)
        runBlocking { dao.upsert(listOf(row(1))) }
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER refuse BEFORE INSERT ON channel_history BEGIN SELECT RAISE(ABORT, 'refused'); END",
        )
        assertThrows(SQLiteException::class.java) { runBlocking { dao.upsertWithHistory(listOf(row(2)), history) } }
        assertEquals(listOf(1L), runBlocking { dao.seqs("general") })
        assertThrows(SQLiteException::class.java) { runBlocking { dao.replaceSentUpTo(1, listOf(row(2)), history) } }
        assertEquals(listOf(1L), runBlocking { dao.seqs("general") })
    }

    /** The count of a thread's replies only grows; a refusal of the channel takes it with the reactions (UL-600). */
    @Test
    fun aThreadIsReplacedByOneWithMoreRepliesOnly() = runBlocking {
        suspend fun threads() = dao.observe("general").first().sortedBy { it.seq }.map { it.threadReplyCount to it.threadJson }
        dao.upsert(listOf(row(1).copy(reactionsJson = "[]"), row(2), row(3)))
        for (count in listOf(3, 2)) dao.mergeThread("m1", "$count", count)
        dao.mergeThread("m2", "1", 1)
        assertEquals(listOf(3 to "3", 1 to "1", 0 to null), threads())
        dao.mergeThread("m1", "newer", 3)
        assertEquals(setOf("m1", "m2"), dao.idsWithExtras("general").toSet())
        dao.clearThread("m2")
        assertEquals(listOf(3 to "newer", 0 to null, 0 to null), threads())
        dao.clearExtras(listOf("m1"))
        assertEquals(listOf(0 to null, 0 to null, 0 to null), threads())
        assertEquals(emptyList<String>(), dao.idsWithExtras("general"))
    }

    /** The rows whose plaques may change (UL-643). */
    @Test
    fun theTasksOfAMessageAreFoundAndWrittenAlone() = runBlocking {
        fun conversation(slug: String, id: String) = ConversationEntity(slug, id, ConversationKind.CHANNEL, id, false, true, null, null, 0, null, null, null)
        db.conversationDao().insert(listOf(conversation("team", "general"), conversation("other", "far")))
        dao.upsert(listOf(row(1).copy(reactionsJson = "[]"), row(2), row(3), row(4).copy(channelId = "far")))
        val (first, eleventh) = listOf("WEB-1", "WEB-11").map { encodeTasks(listOf(MessageTask(it, "WEB", "100% _done_", "DONE"))) }
        dao.setTasks("general", "m1", first)
        dao.setTasks("general", "m2", eleventh)
        dao.setTasks("far", "m4", first)
        dao.setTasks("far", "m3", first)
        assertEquals(listOf("m1", "m2", "m4"), dao.withTasks().map { it.id }.sortedBy { it })
        assertEquals(listOf("m3", "m4"), dao.findByIds(listOf("m3", "m4", "nothing")).map { it.id }.sortedBy { it })
        assertEquals(listOf("team", "other", null), listOf("general", "far", "nowhere").map { dao.workspaceOf(it) })
        assertEquals(listOf(1, "[]", "100% _done_"), dao.observeById("m1").first()?.let { listOf(it.version, it.reactionsJson, it.tasks().single().title) })
        dao.setTasks("general", "m1", null)
        assertEquals(listOf("m2", "m4"), dao.withTasks().map { it.id }.sortedBy { it })
        assertEquals(null, dao.observeById("nothing").first())
    }

    /** What `LostChannels` looks for; messages kept for their author are of no channel here (UL-889). */
    @Test
    fun theChannelsOnTheDeviceAreThoseOfMessagesAndFeeds() = runBlocking {
        fun unsent(channel: String, signIn: String?) =
            row(1).copy(clientMsgId = "to $channel", id = null, seq = null, channelId = channel, status = MessageStatus.FAILED, signInId = signIn)
        dao.upsertWithHistory(listOf(row(1), row(2)), ChannelHistoryEntity("general", hasMoreBefore = true))
        dao.upsertHistory(ChannelHistoryEntity("empty", hasMoreBefore = false))
        dao.upsert(listOf(unsent("mine", "now"), unsent("old", null), unsent("theirs", "before")))
        dao.upsertKept(listOf(KeptMessageEntity(unsent("kept", "before"))))

        assertEquals(setOf("general", "empty", "mine", "old", "theirs"), dao.storedChannels().toSet())
        assertEquals(listOf("theirs"), dao.channelsWithUnsentOfOthers("now"))
        dao.deleteChannelAndRow("kept", "now", null, 5)
        assertEquals(1, dao.allKept().size)
    }

    /** The loss is of one sign-in. What another one has not sent waits for its author, or everything stays (UL-889). */
    @Test
    fun aDeletedChannelPutsTheUnsentMessagesOfOthersAside() {
        fun unsent(id: String, signIn: String?, channel: String = "general") =
            row(1).copy(clientMsgId = id, id = null, seq = null, channelId = channel, status = MessageStatus.PENDING, signInId = signIn)
        val theirs = unsent("theirs", "before")
        val elsewhere = unsent("elsewhere", "before", channel = "another")
        runBlocking { dao.upsert(listOf(row(1), row(2).copy(signInId = "before"), theirs, elsewhere, unsent("mine", "now"), unsent("old", null))) }
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER refuse BEFORE INSERT ON kept_messages BEGIN SELECT RAISE(ABORT, 'refused'); END")

        assertThrows(SQLiteException::class.java) { runBlocking { dao.deleteChannel("general", "now", null, 5) } }
        assertEquals(4 to listOf(1L, 2L), runBlocking { dao.unsent().size to dao.seqs("general") })

        sql.execSQL("DROP TRIGGER refuse")
        runBlocking { dao.deleteChannel("general", "now", null, 5) }
        assertEquals(listOf(theirs.copy(status = MessageStatus.FAILED, keptAt = 5)), runBlocking { dao.allKept() }.map { it.message })
        assertEquals(listOf(elsewhere), runBlocking { dao.unsent() })
        assertEquals(emptyList<Long>(), runBlocking { dao.seqs("general") })
    }

    /** What is told of a loss goes in with the deletion, or both wait (UL-1103). */
    @Test
    fun aLostTextIsStoredWithTheDeletionOrNotAtAll() {
        val waiting = row(1).copy(clientMsgId = "mine", id = null, seq = null, status = MessageStatus.PENDING, signInId = "now")
        val draft = DraftEntity("ada", "general", "", "d", "now", "typed")
        val lost = listOf("mine", "d").mapIndexed { at, key -> LostTextEntity("ada", key, "now", "general", null, key, false, false, false, null, null, at + 1L) }
        runBlocking {
            dao.upsert(listOf(waiting))
            dao.putDraft(draft)
        }
        val sql = db.openHelper.writableDatabase
        suspend fun all() = Triple(dao.unsent(), dao.drafts("ada"), dao.lost("ada"))
        // The first step of the deletion that fails, and the last.
        for (refusal in listOf("INSERT ON lost_texts WHEN NEW.`key` = 'd'", "DELETE ON conversations")) {
            runBlocking { db.conversationDao().insert(listOf(ConversationEntity("team", "general", ConversationKind.CHANNEL, "general", false, true, null, null, 0, null, null, null))) }
            sql.execSQL("CREATE TRIGGER refuse BEFORE $refusal BEGIN SELECT RAISE(ABORT, 'refused'); END")
            assertThrows(SQLiteException::class.java) { runBlocking { dao.deleteChannelAndRow("general", "now", "ada", 5, lost = lost) } }
            assertEquals(refusal, Triple(listOf(waiting), listOf(draft), emptyList<LostTextEntity>()), runBlocking { all() })
            sql.execSQL("DROP TRIGGER refuse")
        }
        runBlocking { dao.deleteChannelAndRow("general", "now", "ada", 5, lost = lost) }
        assertEquals(Triple(emptyList<MessageEntity>(), emptyList<DraftEntity>(), lost), runBlocking { all() })
    }

    /** Of a deletion that is repeated: what this sign-in wrote since stays, and nothing else (UL-889). */
    @Test
    fun aDeletedChannelKeepsWhatIsNotNamed() = runBlocking {
        fun unsent(id: String, signIn: String?) =
            row(1).copy(clientMsgId = id, id = null, seq = null, status = MessageStatus.FAILED, signInId = signIn)
        val since = unsent("since", "now")
        dao.upsertWithHistory(
            listOf(row(1), unsent("named", "now"), since, unsent("theirs", "before")), ChannelHistoryEntity("general", hasMoreBefore = true),
        )

        dao.deleteChannelAndRow("general", "now", null, 5, only = setOf("named", "a file"))

        assertEquals(listOf(since), dao.observe("general").first())
        assertEquals(emptyList<String>(), dao.loadedChannels())
        assertEquals(listOf("theirs"), dao.allKept().map { it.message.clientMsgId })
    }

    /** A leave that could not delete everything keeps the unsent messages (UL-938). */
    @Test
    fun aChannelWhoseRowCannotBeDeletedKeepsItsMessages() {
        val conversations = db.conversationDao()
        suspend fun left() = Triple(dao.seqs("general"), dao.loadedChannels(), conversations.workspaceRows("team").map { it.id })
        runBlocking {
            dao.upsertWithHistory(listOf(row(1)), ChannelHistoryEntity("general", hasMoreBefore = true))
            conversations.insert(listOf(ConversationEntity("team", "general", ConversationKind.GROUP, "general", isPrivate = false, active = true, null, null, position = 0, lastReadSeq = 1, unreadCount = 0, mentionCount = 0)))
        }
        val everything = Triple(listOf(1L), listOf("general"), listOf("general"))
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER refuse BEFORE DELETE ON conversations BEGIN SELECT RAISE(ABORT, 'refused'); END")

        assertThrows(SQLiteException::class.java) { runBlocking { dao.deleteChannelAndRow("general", "now", null, 5) } }
        assertEquals(everything, runBlocking { left() })

        sql.execSQL("DROP TRIGGER refuse")
        runBlocking { dao.deleteChannelAndRow("general", "now", null, 5) }
        assertEquals(Triple(emptyList<Long>(), emptyList<String>(), emptyList<String>()), runBlocking { left() })
    }

    // Drafts (UL-612).

    private fun draft(id: String, author: String = "ada", channel: String = "general", slot: String = "", signIn: String = "now") =
        DraftEntity(author, channel, slot, id, signIn, "text of $id")

    private fun draftIds() = runBlocking { listOf("ada", "bob").flatMap { dao.drafts(it) }.map { it.id }.sorted() }

    /** One of the two is there at any moment. */
    @Test
    fun aMessageIsStoredAndItsDraftGoesTogether() = runBlocking {
        listOf(draft("a"), draft("reply", slot = "m1"), draft("far", channel = "far"), draft("b", author = "bob")).forEach { dao.upsertDraft(it) }
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER refuse BEFORE DELETE ON drafts BEGIN SELECT RAISE(ABORT, 'refused'); END")
        val sent = SentDraft("general", "", "a", setOf("a"))
        assertThrows(SQLiteException::class.java) { runBlocking { dao.upsertSent(row(1), sent) } }
        assertThrows(SQLiteException::class.java) { runBlocking { dao.upsertKeptSent(KeptMessageEntity(row(1)), sent) } }
        assertEquals(0, dao.observe("general").first().size + dao.allKept().size)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER refuse")
        dao.upsertSent(row(1), sent)
        assertEquals(listOf("b", "far", "reply"), draftIds())
        dao.upsertKeptSent(KeptMessageEntity(row(1)), SentDraft("far", "", "far", ids = null))
        assertEquals("whatever the field has", listOf("b", "reply"), draftIds())
    }

    /** As a kept message: of an ended session none goes by itself (UL-1046), also when its end was not written. */
    @Test
    fun onlyRepliesOfThisSignInGoByThemselves() = runBlocking {
        fun reply(id: String, signIn: String = "now", keptAt: Long? = null, failure: ReplyFailure? = null) =
            draft(id, channel = "of $id", slot = "m1", signIn = signIn).copy(sentAt = 5, keptAt = keptAt, failure = failure)
        listOf(
            reply("waits"), reply("kept", keptAt = 5), reply("earlier", signIn = "before"), reply("refused", keptAt = 5, failure = ReplyFailure.REFUSED),
            draft("typed", signIn = "before"), reply("other").copy(authorId = "bob"),
        ).forEach { dao.putDraft(it) }
        assertEquals(setOf("of waits", "of earlier"), dao.waitingReplyChannels("ada").toSet())
        val back = dao.restoreDrafts("ada", "now", emptySet(), 0)
        assertEquals(
            mapOf("waits" to null, "kept" to ReplyFailure.STOPPED, "earlier" to ReplyFailure.STOPPED, "refused" to ReplyFailure.REFUSED, "typed" to null),
            back.associate { it.id to it.failure },
        )
        assertEquals(listOf("of waits"), dao.waitingReplyChannels("ada"))
        assertEquals(listOf("of other"), dao.waitingReplyChannels("bob"))
    }

    /** The read may come before the clean-up of a start. */
    @Test
    fun draftsKeptForTooLongAreNotGivenBack() = runBlocking {
        dao.upsertDraft(draft("old").copy(keptAt = 5))
        dao.upsertDraft(draft("new", slot = "m1").copy(keptAt = 6))
        assertEquals(listOf("new"), dao.restoreDrafts("ada", "later", emptySet(), 5).map { it.id })
        assertEquals(listOf("new"), draftIds())
    }

    @Test
    fun aReplyTakesThePlaceOfItsDraftAndStaysBesideTheNextOne() = runBlocking {
        dao.upsertDraft(draft("a", slot = "m1"))
        dao.upsertDraft(draft("a", slot = "m1").copy(sentAt = 5))
        assertEquals(5L, dao.drafts("ada").single().sentAt)
        dao.upsertDraft(draft("b1", slot = "m1"))
        dao.upsertDraft(draft("b2", slot = "m1"))
        assertEquals(listOf("a", "b2"), draftIds())
        dao.deleteDraft("ada", "general", "m1")
        assertEquals(listOf("a"), draftIds())
    }

    /** Room may have failed to read them so far: they would be back after the loss. */
    @Test
    fun aDeletedChannelTakesTheDraftsOfAnEarlierSignInOfTheUser() = runBlocking {
        listOf(draft("d1", signIn = "before"), draft("d2", slot = "m1", signIn = "before"), draft("d3", author = "bob", signIn = "before")).forEach { dao.upsertDraft(it) }
        assertEquals(setOf("d1", "d2"), dao.draftIds("general", "now", "ada").toSet())
        assertEquals(listOf("general"), dao.draftChannels("ada"))
        assertEquals(emptyList<String>(), dao.draftChannels("eve"))
        dao.deleteChannel("general", "now", "ada", 5, only = setOf("d1", "d3"))
        assertEquals("only what is named", listOf("d2", "d3"), draftIds())
        dao.deleteChannel("general", "now", "ada", 5)
        assertEquals("another person's stay", listOf("d3"), draftIds())
    }

    @Test
    fun aDeletedChannelTakesTheDraftsOfItsSignIn() = runBlocking {
        val all = listOf(draft("a"), draft("reply", slot = "m1"), draft("far", channel = "far"), draft("b", author = "bob", signIn = "before"))
        all.forEach { dao.upsertDraft(it) }
        dao.deleteChannel("General", "now", null, 5, only = setOf("reply", "b"))
        assertEquals("only what is named", listOf("a", "b", "far"), draftIds())
        dao.deleteChannelAndRow("general", "now", null, 5)
        assertEquals(listOf("b", "far"), draftIds())
    }

    @Test
    fun draftsFollowTheSignInsAsUnsentMessagesDo() = runBlocking {
        val note = SignOutNote("now", "ada")
        dao.upsertDraft(draft("a"))
        dao.upsertDraft(draft("b", author = "bob", signIn = "before"))
        dao.keepUnsent(now = 5, notes = emptySet())
        assertEquals(listOf(5L, 5L), dao.drafts("ada").map { it.keptAt } + dao.drafts("bob").map { it.keptAt })
        val back = dao.restoreDrafts("ada", "later", emptySet(), 4).single()
        assertEquals("later" to null, back.signInId to back.keptAt)
        dao.putAsideOthers("third", now = 9)
        assertEquals(listOf(9L, 5L), dao.drafts("ada").map { it.keptAt } + dao.drafts("bob").map { it.keptAt })
        dao.deleteDraftsKeptUntil(5)
        assertEquals(listOf("a"), draftIds())
        dao.upsertDraft(draft("a"))
        dao.upsertDraft(draft("b", author = "bob", signIn = "before"))
        assertEquals("nothing of whoever signs out", emptyList<DraftEntity>(), dao.restoreDrafts("ada", "again", setOf(note), 0))
        assertEquals(listOf("b"), draftIds())
    }
}
