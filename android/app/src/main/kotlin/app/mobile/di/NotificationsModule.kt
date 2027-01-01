package app.mobile.di

import app.mobile.api.apis.DndApi
import app.mobile.api.apis.NotificationsApi
import app.mobile.api.apis.WorkHoursApi
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionRetrofit
import app.mobile.auth.SignOutHook
import app.mobile.notifications.NotificationCenter
import app.mobile.notifications.QuietTime
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/** The routes of the notification settings (UL-675) and of the notification centre (UL-671): the caller's own rows, by the session. */
@Module
@InstallIn(SingletonComponent::class)
object NotificationsModule {
    @Provides
    fun dndApi(retrofit: SessionRetrofit): SessionApi<DndApi> = retrofit.create(DndApi::class.java)

    @Provides
    fun workHoursApi(retrofit: SessionRetrofit): SessionApi<WorkHoursApi> = retrofit.create(WorkHoursApi::class.java)

    @Provides
    fun notificationsApi(retrofit: SessionRetrofit): SessionApi<NotificationsApi> = retrofit.create(NotificationsApi::class.java)
}

@Module
@InstallIn(SingletonComponent::class)
interface NotificationsBindingsModule {
    @Binds
    @IntoSet
    fun quietTimeSignOut(quietTime: QuietTime): SignOutHook

    @Binds
    @IntoSet
    fun notificationCenterSignOut(center: NotificationCenter): SignOutHook
}
