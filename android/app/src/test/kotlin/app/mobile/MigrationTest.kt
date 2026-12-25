package app.mobile

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.auth.SignOutNote
import app.mobile.data.local.AppDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * archived until the next list read says otherwise.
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
            .addMigrations(AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9)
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
    fun migration78KeepsEveryRow() = runBlocking {
        create(7) {
            execSQL(insertMessage("sent1", "SENT", withServerId = true))
            execSQL(insertMessage("pending1", "PENDING", withServerId = false))
            execSQL("UPDATE messages SET attachmentsJson = '[]'")
            execSQL("INSERT INTO channel_history(channelId, hasMoreBefore) VALUES('general', 1)")
        }

        val room = migrated()
        try {
            val dao = room.messageDao()
            val sent = checkNotNull(dao.find("ada", "sent1"))
            assertEquals(listOf("id-sent1", "[]", null, null, null), listOf(sent.id, sent.attachmentsJson, sent.writtenAfterSeq, sent.keptAt, sent.signInId))
            assertEquals("general", dao.pendingChannels("ada").single())
            assertNotNull(dao.history("general"))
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

    private companion object {
        const val DB_NAME = "migration-test.db"
    }
}
