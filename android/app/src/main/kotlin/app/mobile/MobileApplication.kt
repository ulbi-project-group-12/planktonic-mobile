package app.mobile

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import app.mobile.api.infrastructure.Serializer
import app.mobile.push.MessageNotifications
import app.mobile.profile.ProfileLanguageSync
import app.mobile.push.PushRegistrar
import app.mobile.realtime.RealtimeService
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

/**
 * WorkManager is set up here rather than by its startup initializer (removed in the manifest), so
 * that workers get their dependencies from Hilt (the send queue, UL-517). The realtime connection
 * (UL-518) starts with the process and follows it to the foreground and back. Push (UL-520) sets
 * Firebase up before FCM's service can run, and sends the token on every launch while signed in.
 */
@HiltAndroidApp
class MobileApplication : Application(), Configuration.Provider {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var realtime: RealtimeService

    @Inject
    lateinit var push: PushRegistrar

    @Inject
    lateinit var languageSync: ProfileLanguageSync

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        // Before anything can touch the generated client: zod's `.optional()` means absent, never
        // null, so a PATCH must not serialize the fields it does not change (the Swift client drops
        // them the same way). This object is shared app-wide, so this line precedes super.onCreate().
        Serializer.kotlinxSerializationJsonConfiguration = { explicitNulls = false }
        super.onCreate()
        realtime.start()
        languageSync.start()
        MessageNotifications.createChannel(this)
        push.start()
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) = push.onForeground()
            },
        )
    }
}
