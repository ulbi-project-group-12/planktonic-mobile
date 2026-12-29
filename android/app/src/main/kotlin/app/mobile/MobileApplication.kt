package app.mobile

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import app.mobile.auth.AccountCleanup
import app.mobile.files.AttachmentSessionCleanup
import app.mobile.push.ClosedChannelNotifications
import app.mobile.push.MessageNotifications
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import app.mobile.profile.ProfileLanguageSync
import app.mobile.push.PushRegistrar
import app.mobile.realtime.RealtimeService
import app.mobile.ui.feed.Drafts
import dagger.hilt.android.HiltAndroidApp
import okhttp3.OkHttpClient
import javax.inject.Inject

/**
 * WorkManager is set up here rather than by its startup initializer (removed in the manifest), so
 * that workers get their dependencies from Hilt (the send queue, UL-517). The realtime connection
 * (UL-518) starts with the process and follows it to the foreground and back. Push (UL-520) sets
 * Firebase up before FCM's service can run, and sends the token on every launch while signed in.
 */
@HiltAndroidApp
class MobileApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var realtime: RealtimeService

    @Inject
    lateinit var push: PushRegistrar

    @Inject
    lateinit var closedNotifications: ClosedChannelNotifications

    @Inject
    lateinit var languageSync: ProfileLanguageSync

    @Inject
    lateinit var accountCleanup: AccountCleanup

    @Inject
    lateinit var drafts: Drafts

    @Inject
    lateinit var attachmentCleanup: AttachmentSessionCleanup

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    /**
     * Coil fetches presigned storage URLs with its own bare client. In particular the session client's
     * bearer-token interceptor is not shared with it, so no app authorization header reaches storage.
     */
    override fun newImageLoader(context: android.content.Context): ImageLoader {
        val storageClient = OkHttpClient()
        return ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { storageClient })) }
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        accountCleanup.start()
        realtime.start()
        languageSync.start()
        MessageNotifications.createChannel(this)
        push.start()
        closedNotifications.start()
        attachmentCleanup.start()
        ProcessLifecycleOwner.get().lifecycle.addObserver(AppVisibility(push, drafts))
    }
}

/** The app comes to the front and leaves it. */
internal class AppVisibility(private val push: PushRegistrar, private val drafts: Drafts) : DefaultLifecycleObserver {
    override fun onStart(owner: LifecycleOwner) = push.onForeground()

    // The system may end the app from here on without a word.
    override fun onStop(owner: LifecycleOwner) = drafts.flush()
}
