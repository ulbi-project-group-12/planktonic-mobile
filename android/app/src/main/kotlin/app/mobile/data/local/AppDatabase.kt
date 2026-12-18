package app.mobile.data.local

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * The local store and the screens' source of truth (offline-first, UL-510): screens observe Room,
 * repositories write the network's answers into it. Each schema version is exported to
 * app/schemas; a change to an entity needs a new version and a migration.
 */
@Database(
    entities = [
        MobileConfigEntity::class, CurrentUserEntity::class, WorkspaceEntity::class,
        ConversationEntity::class, MessageEntity::class, ChannelHistoryEntity::class, MemberEntity::class,
    ],
    version = 6,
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
    }
}
