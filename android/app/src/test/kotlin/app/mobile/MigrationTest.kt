package app.mobile

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.auth.SignOutNote
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.LostTextEntity
import app.mobile.data.local.ReplyFailure
import app.mobile.data.local.MessageStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Migration 6→7 (UL-617): rows cached before attachments existed carry no metadata and never would,
 * so the migration drops the server's copies (they are read again with attachments) and the loaded
 * marks, while the user's unsent outbox and the read state in the conversation list survive.
 * Migration 7→8 (UL-876) adds a table and changes no row. 8→9 (UL-834) marks every listed channel as not
 * archived until the next list read says otherwise. 9→10 (UL-602) drops the server's copies again, now for the
 * reactions, and keeps every unsent and kept message as it was.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun create(version: Int, rows: SQLiteDatabase.() -> Unit) {
        val file = context.getDatabasePath(DB_NAME)
        file.parentFile?.mkdirs()
        file.delete()
        val schema = Json.parseToJsonElement(
            File("schemas/app.mobile.data.local.AppDatabase/$version.json").readText(),
        ).jsonObject["database"]!!.jsonObject
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            for (entity in schema["entities"]!!.jsonArray) {
                val table = entity.jsonObject["tableName"]!!.jsonPrimitive.content
                db.execSQL(entity.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity.jsonObject["indices"]?.jsonArray?.forEach {
                    db.execSQL(it.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema["setupQueries"]!!.jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
            db.rows()
            db.version = version
        }
    }

    private fun migrated(): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13)
            .allowMainThreadQueries()
            .build()

    private fun insertMessage(clientMsgId: String, status: String, withServerId: Boolean): String {
        val serverId = if (withServerId) "'id-$clientMsgId'" else "NULL"
        return "INSERT INTO messages(authorId, clientMsgId, channelId, id, seq, body, createdAt, editedAt, deleted, deletedByModerator, version, status)" +
            " VALUES('ada', '$clientMsgId', 'general', $serverId, NULL, 'body', 1, NULL, 0, 0, 1, '$status')"
    }

    @Test
    fun migration67DropsSentRowsAndHistoryButKeepsTheOutboxAndReadState() = runBlocking {
        create(6) {
            execSQL(insertMessage("sent1", "SENT", withServerId = true))
            execSQL(insertMessage("pending1", "PENDING", withServerId = false))
            execSQL(insertMessage("failed1", "FAILED", withServerId = false))
            execSQL("INSERT INTO channel_history(channelId, hasMoreBefore) VALUES('general', 1)")
            execSQL(
                "INSERT INTO conversations(workspaceSlug, id, kind, name, isPrivate, active, position, lastReadSeq, unreadCount, mentionCount)" +
                    " VALUES('team', 'general', 'CHANNEL', 'general', 0, 1, 0, 42, 3, 1)",
            )
        }

        val room = migrated()
        try {
            assertNull(room.messageDao().find("ada", "sent1"))
            assertNotNull(room.messageDao().find("ada", "pending1"))
            assertNotNull(room.messageDao().find("ada", "failed1"))
            assertNull(room.messageDao().history("general"))

            // The read position and unread counts live in the conversation list and survive.
            val conversation = room.conversationDao().observe("team").first().single { it.id == "general" }
            assertEquals(42L, conversation.lastReadSeq)
            assertEquals(3, conversation.unreadCount?.toInt())
        } finally {
            room.close()
        }
    }

    @Test
    fun migration67AddsTheAttachmentsColumn() = runBlocking {
        create(6) {
            execSQL(insertMessage("pending1", "PENDING", withServerId = false))
        }

        val room = migrated()
        try {
            val row = room.messageDao().find("ada", "pending1")
            assertNotNull(row)
            assertNull(row!!.attachmentsJson)
        } finally {
            room.close()
        }
    }

    @Test
    fun migration78KeepsTheUnsentRows() = runBlocking {
        create(7) {
            execSQL(insertMessage("pending1", "PENDING", withServerId = false))
            execSQL("UPDATE messages SET attachmentsJson = '[]'")
        }

        val room = migrated()
        try {
            val dao = room.messageDao()
            val pending = checkNotNull(dao.find("ada", "pending1"))
            assertEquals(listOf("[]", null, null, null), listOf(pending.attachmentsJson, pending.writtenAfterSeq, pending.keptAt, pending.signInId))
            assertEquals("general", dao.pendingChannels("ada").single())
            // The new table takes and gives back a message.
            dao.keepUnsent(5, setOf(SignOutNote("signed out", null)))
            assertEquals(listOf("pending1" to 5L), dao.restoreKept("ada", "now", setOf(SignOutNote("signed out", null))).map { it.clientMsgId to it.keptAt })
            assertEquals("now", dao.find("ada", "pending1")?.signInId)
        } finally {
            room.close()
        }
    }

    @Test
    fun migration89KeepsTheListAndMarksNothingArchived() = runBlocking {
        create(8) {
            execSQL(
                "INSERT INTO conversations(workspaceSlug, id, kind, name, isPrivate, active, position, lastReadSeq, unreadCount, mentionCount)" +
                    " VALUES('team', 'general', 'CHANNEL', 'general', 0, 1, 0, 42, 3, 1)",
            )
        }

        val room = migrated()
        try {
            val row = room.conversationDao().observe("team").first().single()
            assertEquals(listOf("general", false, 42L, 3, 1), listOf(row.id, row.archived, row.lastReadSeq, row.unreadCount, row.mentionCount))
        } finally {
            room.close()
        }
    }

    @Test
    fun from9To10KeepsUnsentAndKeptRowsAndDropsSentOnes() = runBlocking {
        val extra = "attachmentsJson, writtenAfterSeq, keptAt, signInId"
        fun insert(table: String, id: String, status: String, seq: String = "NULL") =
            "INSERT INTO $table(authorId, clientMsgId, channelId, id, seq, body, createdAt, editedAt, deleted, deletedByModerator, version, status, $extra)" +
                " VALUES('ada', '$id', 'general', NULL, $seq, 'text of $id', 7, NULL, 0, 0, 1, '$status', '[]', 41, 5, 'in1')"
        create(9) {
            execSQL(insert("messages", "sent1", "SENT", seq = "42"))
            execSQL(insert("messages", "pending1", "PENDING"))
            execSQL(insert("messages", "failed1", "FAILED"))
            execSQL(insert("kept_messages", "kept1", "FAILED"))
            execSQL("INSERT INTO channel_history(channelId, hasMoreBefore) VALUES('general', 1)")
        }

        val room = migrated()
        try {
            val dao = room.messageDao()
            assertNull(dao.find("ada", "sent1"))
            assertNull(dao.history("general"))
            val rows = listOf("pending1", "failed1").map { checkNotNull(dao.find("ada", it)) } + dao.kept("ada").single().message
            assertEquals(listOf("pending1", "failed1", "kept1"), rows.map { it.clientMsgId })
            assertEquals(listOf(MessageStatus.PENDING, MessageStatus.FAILED, MessageStatus.FAILED), rows.map { it.status })
            for (row in rows) {
                assertEquals(
                    listOf("text of ${row.clientMsgId}", 7L, "[]", 41L, 5L, "in1"),
                    listOf(row.body, row.createdAt, row.attachmentsJson, row.writtenAfterSeq, row.keptAt, row.signInId),
                )
                assertEquals(listOf(null, null, 0, null, null), listOf(row.reactionsJson, row.threadJson, row.threadReplyCount, row.forwardedJson, row.tasksJson))
            }
            // The server may have it after all: the feed still looks for it past seq 41.
            assertEquals(listOf("failed1", "pending1"), dao.unsettled("general").map { it.clientMsgId }.sorted())
            assertEquals(listOf("kept1"), dao.restoreKept("ada", "in2", emptySet()).map { it.clientMsgId })
            assertEquals(3, dao.unsent().size)
        } finally {
            room.close()
        }
    }

    /** Only a table more (UL-612). */
    @Test
    fun from10To11AddsTheDraftsAndKeepsTheRest() = runBlocking {
        create(10) {
            execSQL(insertMessage("sent1", "SENT", withServerId = true))
            execSQL(insertMessage("pending1", "PENDING", withServerId = false))
        }
        val draft = DraftEntity("ada", "general", "", "d1", "in1", "typed", null)
        val room = migrated()
        try {
            val dao = room.messageDao()
            assertEquals(2, dao.observe("general").first().size)
            dao.upsertDraft(draft)
            assertEquals(listOf(draft), dao.drafts("ada"))
        } finally {
            room.close()
        }
    }

    /** What version 11 showed as "not sent" it could not explain: each waits for its own retry (UL-1046). From 10 there is nothing yet. */
    @Test
    fun from11To12NoReplyGoesByItself() = runBlocking {
        val replies = listOf("d1", "r1").map { DraftEntity("ada", "general", "root", it, "in1", "text of $it", keptAt = 5, sentAt = 7L.takeIf { _ -> it == "r1" }) }
        for (version in listOf(11, 10)) {
            create(version) {
                execSQL(insertMessage("pending1", "PENDING", withServerId = false))
                if (version == 11) {
                    for (row in replies) execSQL("INSERT INTO drafts(authorId, channelId, slot, id, signInId, text, keptAt, sentAt) VALUES('ada', 'general', 'root', '${row.id}', 'in1', '${row.text}', 5, ${row.sentAt})")
                }
            }
            val room = migrated()
            try {
                val dao = room.messageDao()
                val expected = if (version == 11) replies.map { it.copy(failure = ReplyFailure.REFUSED.takeIf { _ -> it.sentAt != null }) } else emptyList()
                assertEquals(expected, dao.drafts("ada").sortedBy { it.id })
                assertEquals(1, dao.unsent().size)
                val reply = DraftEntity("ada", "general", "root", "r2", "in1", "new", sentAt = 8, failure = ReplyFailure.FINAL)
                dao.putDraft(reply)
                assertTrue(reply in dao.drafts("ada"))
            } finally {
                room.close()
            }
        }
    }

    /** Only a table more (UL-1103), and what is not sent is as it was. */
    @Test
    fun from12To13AddsTheLostTexts() = runBlocking {
        val draft = DraftEntity("ada", "general", "", "d1", "in1", "typed", null)
        create(12) {
            execSQL(insertMessage("pending1", "PENDING", withServerId = false))
            execSQL("INSERT INTO drafts(authorId, channelId, slot, id, signInId, text) VALUES('ada', 'general', '', 'd1', 'in1', 'typed')")
        }
        val room = migrated()
        try {
            val dao = room.messageDao()
            assertEquals(listOf("pending1"), dao.unsent().map { it.clientMsgId })
            assertEquals(listOf(draft), dao.drafts("ada"))
            assertEquals(emptyList<LostTextEntity>(), dao.lost("ada"))
            val texts = listOf(LostTextEntity("ada", "k1", "in1", "general", null, "text", true, false, true, null, null, 7), LostTextEntity("ada", "k2", "in1", "general", "root", "text", false, true, false, "body", 3, 8))
            dao.putLost(texts.reversed())
            assertEquals(texts, dao.lost("ada"))
        } finally {
            room.close()
        }
    }

    /** As after `adb install -d` of an older app: it does not start its database, and what is in the file waits for the newer one. */
    @Test
    fun aFileOfANewerVersionIsNotWiped() {
        migrated().run {
            runBlocking { messageDao().upsertDraft(DraftEntity("ada", "general", "", "d1", "in1", "typed", null)) }
            close()
        }
        val path = context.getDatabasePath(DB_NAME).path
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version += 1 }
        val room = migrated()
        assertThrows(IllegalStateException::class.java) { runBlocking { room.messageDao().drafts("ada") } }
        room.close()
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT text FROM drafts", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("typed", it.getString(0))
            }
        }
    }

    /** A migration that fails throws, and leaves the file as it was: a wipe is only for versions from before the first test build. */
    @Test
    fun aFailedMigrationWipesNothing() {
        create(9) {
            execSQL(insertMessage("pending1", "PENDING", withServerId = false))
            // What the migration is about to add.
            execSQL("ALTER TABLE kept_messages ADD COLUMN reactionsJson TEXT")
        }
        val room = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13)
            .fallbackToDestructiveMigrationFrom(true, *AppDatabase.PRE_RELEASE_VERSIONS)
            .allowMainThreadQueries()
            .build()

        assertThrows(Exception::class.java) { runBlocking { room.messageDao().unsent() } }
        room.close()

        SQLiteDatabase.openDatabase(context.getDatabasePath(DB_NAME).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals(9, db.version)
            db.rawQuery("SELECT clientMsgId FROM messages", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("pending1", it.getString(0))
            }
        }
    }

    private companion object {
        const val DB_NAME = "migration-test.db"
    }
}
