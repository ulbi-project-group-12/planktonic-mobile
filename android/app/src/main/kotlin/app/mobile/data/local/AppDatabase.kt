package app.mobile.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * The local store and the screens' source of truth (offline-first, UL-510): screens observe Room,
 * repositories write the network's answers into it. Each schema version is exported to
 * app/schemas; a change to an entity needs a new version and a migration.
 */
@Database(
    entities = [
        MobileConfigEntity::class, CurrentUserEntity::class, WorkspaceEntity::class,
        ConversationEntity::class, MessageEntity::class, ChannelHistoryEntity::class, MemberEntity::class, KeptMessageEntity::class,
        DraftEntity::class, LostTextEntity::class,
    ],
    version = 13,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun mobileConfigDao(): MobileConfigDao

    abstract fun currentUserDao(): CurrentUserDao

    abstract fun workspaceDao(): WorkspaceDao

    abstract fun conversationDao(): ConversationDao

    abstract fun messageDao(): MessageDao

    companion object {
        /**
         * Versions before the first store release were only ever dev builds, and every table is a
         * cache of the server: their data is dropped rather than migrated. From the first release
         * on, each version gets a real migration.
         */
        val PRE_RELEASE_VERSIONS = intArrayOf(1, 2, 3, 4, 5)

        /**
         * Version 7 stores attachment metadata on each message row (UL-617). Rows cached before it
         * never had the metadata and would never gain it, so the server's copies and the loaded marks
         * go and are read again with attachments. The unsent outbox stays: it exists nowhere else.
         * Read positions and unread counts are unaffected; they live in the conversation list.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN attachmentsJson TEXT")
                db.execSQL("DELETE FROM messages WHERE status = 'SENT'")
                db.execSQL("DELETE FROM channel_history")
            }
        }

        /** Version 8 puts unsent messages aside when the server ends a session (UL-876). Nothing stored changes. */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN writtenAfterSeq INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN keptAt INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN signInId TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `kept_messages` (`authorId` TEXT NOT NULL, `clientMsgId` TEXT NOT NULL, " +
                        "`channelId` TEXT NOT NULL, `id` TEXT, `seq` INTEGER, `body` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "`editedAt` INTEGER, `deleted` INTEGER NOT NULL, `deletedByModerator` INTEGER NOT NULL, `version` INTEGER NOT NULL, " +
                        "`status` TEXT NOT NULL, `attachmentsJson` TEXT, `writtenAfterSeq` INTEGER, `keptAt` INTEGER, `signInId` TEXT, " +
                        "PRIMARY KEY(`authorId`, `clientMsgId`))",
                )
            }
        }

        /** Version 9 keeps archived channels, marked (UL-834): the next list read says which they are. */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Version 10 stores reactions, the thread, the forwarded message and the tasks on each row (UL-602). As with
         * [MIGRATION_6_7] the server's copies are read again, now with them. Unsent and kept messages stay as they are.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                for (table in listOf("messages", "kept_messages")) {
                    db.execSQL("ALTER TABLE $table ADD COLUMN reactionsJson TEXT")
                    db.execSQL("ALTER TABLE $table ADD COLUMN threadJson TEXT")
                    db.execSQL("ALTER TABLE $table ADD COLUMN threadReplyCount INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE $table ADD COLUMN forwardedJson TEXT")
                    db.execSQL("ALTER TABLE $table ADD COLUMN tasksJson TEXT")
                }
                db.execSQL("DELETE FROM messages WHERE status = 'SENT'")
                db.execSQL("DELETE FROM channel_history")
            }
        }

        /** Version 11 adds the drafts and the unconfirmed replies (UL-612). */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS drafts (authorId TEXT NOT NULL, channelId TEXT NOT NULL, slot TEXT NOT NULL DEFAULT ''," +
                        " id TEXT NOT NULL, signInId TEXT NOT NULL, text TEXT NOT NULL, picksJson TEXT, keptAt INTEGER, sentAt INTEGER," +
                        " PRIMARY KEY(authorId, channelId, slot, id))",
                )
            }
        }

        /** Version 12 stores why a reply was not sent (UL-1046). Version 11 did not know, and sent none of them by itself. */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drafts ADD COLUMN failure TEXT")
                db.execSQL("UPDATE drafts SET failure = 'REFUSED' WHERE sentAt IS NOT NULL")
            }
        }

        /** Version 13 keeps the texts that went with a lost channel (UL-1103). Nothing stored changes. */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `lost_texts` (`authorId` TEXT NOT NULL, `key` TEXT NOT NULL, `signInId` TEXT NOT NULL, " +
                        "`channelId` TEXT NOT NULL, `rootId` TEXT, `text` TEXT NOT NULL, `hasFiles` INTEGER NOT NULL, `isEdit` INTEGER NOT NULL, " +
                        "`mayBeSent` INTEGER NOT NULL, `savedBody` TEXT, `savedVersion` INTEGER, `lostAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`authorId`, `key`))",
                )
            }
        }
    }
}
