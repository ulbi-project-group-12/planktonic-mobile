package app.mobile.auth

import android.content.Intent
import app.mobile.config.AppConfiguration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One opened password reset link (UL-813). Its token is null when the link was [malformed], and once it
 * is spent, refused or not wanted. Not a data class: nothing may print the token.
 */
class ResetLink(token: String?) {
    val malformed = token == null

    var token: String? = token
        private set

    /** A new password is on its way with the token: only the answer says whether the link still works. */
    val busy = MutableStateFlow(false)

    fun forgetToken() {
        token = null
    }
}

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

    private val reset = MutableStateFlow<ResetLink?>(null)

    /** The password reset link whose screen is open, or is to open; in memory only. */
    val resetLink: StateFlow<ResetLink?> = reset.asStateFlow()

    /**
     * Keeps [url] when it is a sign-in or password reset link of this build's origin; true if it was.
     * The last link tapped wins, but the same reset link again keeps its screen and what was typed.
     */
    fun offer(url: String?): Boolean {
        val resetLink = EmailLink.resetLink(url, host)
        if (resetLink != null) {
            token.value = null
            if (resetLink.token == null || resetLink.token != reset.value?.token) replaceReset(resetLink)
            return true
        }
        val found = EmailLink.tokenFrom(url, host) ?: return false
        replaceReset(null)
        token.value = found
        return true
    }

    /**
     * [offer]s the link of a VIEW [intent], then clears it there: the activity keeps its intent, and a
     * recreated one would find the token again.
     */
    fun takeFrom(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        // Reopened from Recents, the system hands back the original link, whose token is spent.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (offer(intent.dataString)) intent.data = null
    }

    /** Closes [link]'s screen and forgets its token; a newer link stays. */
    fun closeReset(link: ResetLink) {
        link.forgetToken()
        reset.compareAndSet(link, null)
    }

    /** [link] as the browser takes it, without what was [malformed][ResetLink.malformed]; null once its token is gone. */
    fun resetUrl(link: ResetLink): String? {
        val page = "https://$host${EmailLink.RESET_PATH}"
        return if (link.malformed) page else link.token?.let { "$page#$it" }
    }

    private fun replaceReset(link: ResetLink?) {
        reset.value?.forgetToken()
        reset.value = link
    }

    /** The waiting token, removed so a recomposition or a second screen never spends it twice. */
    fun takeEmailLinkToken(): String? {
        while (true) {
            val current = token.value ?: return null
            if (token.compareAndSet(current, null)) return current
        }
    }
}
