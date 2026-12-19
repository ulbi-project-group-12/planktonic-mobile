package app.mobile

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.ChannelHistoryEntity
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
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
}
