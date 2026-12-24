package app.mobile.di

import android.content.Context
import app.mobile.BuildConfig
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionRetrofit
import app.mobile.auth.SignOutHook
import app.mobile.push.FirebaseConfig
import app.mobile.push.FirebasePushTokenSource
import app.mobile.push.PushDevicesApi
import app.mobile.push.PushRegistrar
import app.mobile.push.PushTokenSource
import app.mobile.ui.push.NotificationPromptStore
import app.mobile.ui.push.PreferencesNotificationPromptStore
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object PushModule {
    @Provides
    @Singleton
    fun pushTokenSource(@ApplicationContext context: Context): PushTokenSource = FirebasePushTokenSource(
        context,
        FirebaseConfig(
            appId = BuildConfig.FIREBASE_APP_ID,
            apiKey = BuildConfig.FIREBASE_API_KEY,
            projectId = BuildConfig.FIREBASE_PROJECT_ID,
            senderId = BuildConfig.FIREBASE_SENDER_ID,
        ),
    )

    @Provides
    fun pushDevicesApi(retrofit: SessionRetrofit): SessionApi<PushDevicesApi> = retrofit.create(PushDevicesApi::class.java)
}

@Module
@InstallIn(SingletonComponent::class)
interface PushBindingsModule {
    @Binds
    @IntoSet
    fun pushSignOut(registrar: PushRegistrar): SignOutHook

    @Binds
    @IntoSet
    fun pushOpenSignOut(pending: app.mobile.push.PendingPushOpen): SignOutHook

    @Binds
    @IntoSet
    fun notificationsSignOut(shown: app.mobile.push.ShownNotifications): SignOutHook

    @Binds
    fun notificationPromptStore(store: PreferencesNotificationPromptStore): NotificationPromptStore
}
