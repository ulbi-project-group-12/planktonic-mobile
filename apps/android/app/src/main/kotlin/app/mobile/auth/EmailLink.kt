package app.mobile.auth

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

/**
 * Sign-in by the emailed link or code (UL-513). The letter links to `https://<web origin>/login/link#<token>`
 * (apps/api email-link.service.ts): the token is in the fragment, so it never reaches a server log.
 * The App Link opens this app instead of the browser once the site's assetlinks.json lists it (UL-494).
 *
 * Plain java.net parsing, not android.net.Uri, so the rules run in JVM unit tests.
 */
object EmailLink {
    /** The path of the sign-in link on the web origin. */
    const val PATH = "/login/link"

    // packages/contracts/src/auth/email-link.ts: EMAIL_LINK_CODE_PATTERN and EMAIL_LINK_TOKEN_PATTERN.
    private val CODE = Regex("""^\d{6}$""")
    private val TOKEN = Regex("""^[A-Za-z0-9_-]{43}$""")

    /** Whether [code] is the letter's 6-digit code (leading zeros count). */
    fun isCode(code: String): Boolean = CODE.matches(code.trim())

    /**
     * The token of a sign-in link, or null when [link] is not one: https only, the default port,
     * exactly [PATH], and the host this build talks to ([expectedHost], case-insensitive). The intent
     * filter already narrows what the system routes here; the check repeats it because the activity
     * is exported and any app may send it a VIEW intent.
     */
    fun tokenFrom(link: String?, expectedHost: String?): String? {
        if (link.isNullOrBlank() || expectedHost.isNullOrBlank()) return null
        val uri = try {
            URI(link.trim())
        } catch (_: URISyntaxException) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (!uri.host.equals(expectedHost, ignoreCase = true)) return null
        if (uri.port != -1 && uri.port != 443) return null
        if (uri.rawPath != PATH) return null
        return uri.rawFragment?.takeIf(TOKEN::matches)
    }

    /** The host of an http(s) base URL such as `https://app.example.com`, lowercased, or null. */
    fun hostOf(baseUrl: String): String? =
        try {
            URI(baseUrl).host?.lowercase()
        } catch (_: URISyntaxException) {
            null
        }
}

/**
 * Where a sign-in continues: the `next` the link was requested with (an in-app path of the web app,
 * e.g. `/invite/abc`), as a place in this app. Anything else, or a path the app does not know, is
 * [Home].
 */
sealed interface AppDestination {
    data object Home : AppDestination

    data class Invite(val token: String) : AppDestination

    data class ChannelInvite(val workspaceSlug: String, val channelId: String, val inviteId: String) : AppDestination

    data class Workspace(val slug: String) : AppDestination

    companion object {
        /**
         * [next] as a destination. Only a same-site path counts (`/…`, never `//host`, `/\host` or a
         * URL, as EMAIL_LINK_NEXT_PATTERN); each segment is decoded once, as apps/web routes.ts
         * encodes it.
         */
        fun parse(next: String?): AppDestination {
            val path = next?.takeIf { it.startsWith("/") && !it.startsWith("//") && !it.startsWith("/\\") && it.none(Char::isWhitespace) }
                ?: return Home
            val segments = path.substringBefore('#').substringBefore('?').split('/').drop(1).map { segment ->
                try {
                    // URLDecoder turns `+` into a space; a path keeps it as `+`. The String charset
                    // overload: the Charset one is API 33, above minSdk 26.
                    URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8")
                } catch (_: IllegalArgumentException) {
                    return Home
                }
            }
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) return Home
            return when {
                segments.size == 2 && segments[0] == "invite" -> Invite(segments[1])
                segments.size == 4 && segments[0] == "channel-invite" -> ChannelInvite(segments[1], segments[2], segments[3])
                segments.size >= 2 && segments[0] == "workspaces" -> Workspace(segments[1])
                else -> Home
            }
        }
    }
}
