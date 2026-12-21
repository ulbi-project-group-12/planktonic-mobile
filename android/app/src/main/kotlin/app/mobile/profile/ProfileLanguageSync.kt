package app.mobile.profile

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.mobile.auth.AuthRepository
import app.mobile.di.ApplicationScope
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Watches returns to the foreground. A language picked for this app in the system settings is then
 * reconciled with the signed-in profile; the exact direction is AuthRepository's decision.
 */
@Singleton
class ProfileLanguageSync @Inject constructor(
    private val repository: AuthRepository,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private var started = false

    /** Called on the main thread. A return to the foreground while a sync is out leaves one more to do. */
    fun start(lifecycle: Lifecycle = ProcessLifecycleOwner.get().lifecycle) {
        if (started) return
        started = true
        val foregrounds = Channel<Unit>(Channel.CONFLATED)
        val first = repository.signIn
        scope.launch {
            // A sync of an ended sign-in is given up, so the next account's never waits for its request.
            repository.signIns.collectLatest { signIn ->
                // The former worker may have taken this account's return to the app with it.
                if (signIn != first) foregrounds.trySend(Unit)
                for (foreground in foregrounds) repository.syncSystemLanguage()
            }
        }
        lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    foregrounds.trySend(Unit)
                }
            },
        )
    }
}
