package app.mobile.profile

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import app.mobile.auth.AuthRepository
import app.mobile.di.ApplicationScope
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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

    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        if (started) return
        started = true
        scope.launch {
            ProcessLifecycleOwner.get().lifecycle.currentStateFlow
                .map { it.isAtLeast(Lifecycle.State.STARTED) }
                .distinctUntilChanged()
                .collect { foreground -> if (foreground) repository.syncSystemLanguage() }
        }
    }
}
