package app.mobile.auth

import app.mobile.config.AppConfiguration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Links that opened the app (UL-513), from the activity to the screens. The activity offers each
 * VIEW intent's URL; a sign-in link's token waits here until the sign-in flow takes it, exactly once.
 */
@Singleton
class AppLinks @Inject constructor(configuration: AppConfiguration) {
    // The links of this build's own web origin only (the api and the web share it).
    private val host: String? = (configuration as? AppConfiguration.Ready)?.apiBaseUrl?.let(EmailLink::hostOf)

    private val token = MutableStateFlow<String?>(null)

    /** The sign-in token from the last link, until [takeEmailLinkToken]. Never logged or shown. */
    val emailLinkToken: StateFlow<String?> = token.asStateFlow()

    /** Keeps the token of [url] when it is a sign-in link of this build's origin; true if it was. */
    fun offer(url: String?): Boolean {
        val found = EmailLink.tokenFrom(url, host) ?: return false
        token.value = found
        return true
    }

    /** The waiting token, removed so a recomposition or a second screen never spends it twice. */
    fun takeEmailLinkToken(): String? {
        while (true) {
            val current = token.value ?: return null
            if (token.compareAndSet(current, null)) return current
        }
    }
}
