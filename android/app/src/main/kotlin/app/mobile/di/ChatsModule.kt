package app.mobile.di

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.MentionsApi
import app.mobile.api.apis.MessagesApi
import app.mobile.api.apis.PinsApi
import app.mobile.api.apis.ReactionsApi
import app.mobile.api.apis.ReadStateApi
import app.mobile.api.apis.SavedMessagesApi
import app.mobile.api.apis.SearchApi
import app.mobile.api.apis.ThreadsApi
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionRetrofit
import app.mobile.auth.SignOutHook
import app.mobile.chats.ConversationRepository
import app.mobile.chats.GroupAttempts
import app.mobile.chats.MentionRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.PinRepository
import app.mobile.chats.PresenceRepository
import app.mobile.chats.ReactionRepository
import app.mobile.chats.SavedRepository
import app.mobile.chats.ThreadRepository
import app.mobile.chats.ThreadWork
import app.mobile.chats.SendScheduler
import app.mobile.chats.TypingRepository
import app.mobile.chats.WorkManagerSendScheduler
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.ConversationDao
import app.mobile.data.local.MessageDao
import app.mobile.realtime.Realtime
import app.mobile.realtime.RealtimeService
import app.mobile.realtime.RealtimeSync
import app.mobile.search.SearchRepository
import app.mobile.ui.feed.ThreadComposers
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

@Module
@InstallIn(SingletonComponent::class)
object ChatsProvidersModule {
    @Provides
    fun conversationDao(database: AppDatabase): ConversationDao = database.conversationDao()

    @Provides
    fun channelsApi(retrofit: SessionRetrofit): SessionApi<ChannelsApi> = retrofit.create(ChannelsApi::class.java)

    @Provides
    @SingleShot
    fun singleShotChannelsApi(@SingleShot retrofit: SessionRetrofit): SessionApi<ChannelsApi> = retrofit.create(ChannelsApi::class.java)

    @Provides
    fun messageDao(database: AppDatabase): MessageDao = database.messageDao()

    @Provides
    fun messagesApi(retrofit: SessionRetrofit): SessionApi<MessagesApi> = retrofit.create(MessagesApi::class.java)

    @Provides
    @SingleShot
    fun singleShotMessagesApi(@SingleShot retrofit: SessionRetrofit): SessionApi<MessagesApi> = retrofit.create(MessagesApi::class.java)

    @Provides
    fun reactionsApi(retrofit: SessionRetrofit): SessionApi<ReactionsApi> = retrofit.create(ReactionsApi::class.java)

    @Provides
    fun pinsApi(retrofit: SessionRetrofit): SessionApi<PinsApi> = retrofit.create(PinsApi::class.java)

    @Provides
    fun savedMessagesApi(retrofit: SessionRetrofit): SessionApi<SavedMessagesApi> = retrofit.create(SavedMessagesApi::class.java)

    @Provides
    fun searchApi(retrofit: SessionRetrofit): SessionApi<SearchApi> = retrofit.create(SearchApi::class.java)

    @Provides
    fun mentionsApi(retrofit: SessionRetrofit): SessionApi<MentionsApi> = retrofit.create(MentionsApi::class.java)

    @Provides
    fun threadsApi(retrofit: SessionRetrofit): SessionApi<ThreadsApi> = retrofit.create(ThreadsApi::class.java)

    @Provides
    fun readStateApi(retrofit: SessionRetrofit): SessionApi<ReadStateApi> = retrofit.create(ReadStateApi::class.java)
}

@Module
@InstallIn(SingletonComponent::class)
interface ChatsBindingsModule {
    @Binds
    @IntoSet
    fun conversationSignOut(repository: ConversationRepository): SignOutHook

    @Binds
    @IntoSet
    fun groupAttemptsSignOut(attempts: GroupAttempts): SignOutHook

    @Binds
    @IntoSet
    fun presenceSignOut(repository: PresenceRepository): SignOutHook

    @Binds
    @IntoSet
    fun typingSignOut(repository: TypingRepository): SignOutHook

    @Binds
    @IntoSet
    fun messageSignOut(repository: MessageRepository): SignOutHook

    @Binds
    @IntoSet
    fun reactionSignOut(repository: ReactionRepository): SignOutHook

    @Binds
    @IntoSet
    fun pinSignOut(repository: PinRepository): SignOutHook

    @Binds
    @IntoSet
    fun savedSignOut(repository: SavedRepository): SignOutHook

    @Binds
    @IntoSet
    fun searchSignOut(repository: SearchRepository): SignOutHook

    @Binds
    @IntoSet
    fun mentionSignOut(repository: MentionRepository): SignOutHook

    @Binds
    @IntoSet
    fun threadSignOut(repository: ThreadRepository): SignOutHook

    @Binds
    @IntoSet
    fun threadComposersSignOut(composers: ThreadComposers): SignOutHook

    @Binds
    fun threadWork(composers: ThreadComposers): ThreadWork

    @Binds
    fun sendScheduler(scheduler: WorkManagerSendScheduler): SendScheduler

    @Binds
    @IntoSet
    fun realtimeSyncSignOut(sync: RealtimeSync): SignOutHook

    @Binds
    fun realtime(service: RealtimeService): Realtime
}
