package app.mobile.auth

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import app.mobile.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Receives the browser flows' redirects (`<scheme>:/oauth/github?…` for GitHub sign-in, UL-514, and linking, UL-721;
 * `<scheme>:/oauth/apple?…` for Apple, UL-525), hands them to [OAuthRedirects] and brings the app's
 * activity back over the Custom Tab, which closes it. Nothing is checked here: each provider accepts
 * only the redirect of the flow it started.
 */
@AndroidEntryPoint
class OAuthRedirectActivity : ComponentActivity() {
    @Inject
    lateinit var redirects: OAuthRedirects

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The manifest filter has no host, so Android ignores its paths: check them here, or any
        // `<scheme>:` link would bring the app forward and end a sign-in in progress.
        if (intent?.data?.path !in REDIRECT_PATHS) {
            finish()
            return
        }
        intent?.dataString?.let(redirects::deliver)
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }

    private companion object {
        val REDIRECT_PATHS = setOf("/oauth/github", "/oauth/apple")
    }
}
