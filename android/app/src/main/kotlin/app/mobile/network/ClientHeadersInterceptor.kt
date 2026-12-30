package app.mobile.network

import android.os.Build
import app.mobile.version.AppVersion
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Marks every request as the Android app (UL-492, UL-493): `X-Client: android` gets refresh tokens
 * in the body instead of a cookie, and `X-App-Version` is checked against the server's minimum. The
 * `User-Agent` names the system: a new session is listed under it on every device of the account (UL-715).
 */
class ClientHeadersInterceptor(private val version: AppVersion, release: String? = Build.VERSION.RELEASE) : Interceptor {
    private val userAgent = userAgent(version, release)

    override fun intercept(chain: Interceptor.Chain): Response =
        chain.proceed(
            chain.request().newBuilder()
                .header(CLIENT_HEADER, PLATFORM)
                .header(APP_VERSION_HEADER, version.toString())
                .header("User-Agent", userAgent)
                .build(),
        )

    companion object {
        // CLIENT_HEADER and APP_VERSION_HEADER in packages/contracts/src/mobile.ts.
        const val CLIENT_HEADER = "X-Client"
        const val APP_VERSION_HEADER = "X-App-Version"
        const val PLATFORM = "android"

        /**
         * The server reads `Android` and a whole number (`parseUserAgent` in the api's session-issuer.ts) and
         * keeps nothing else, so nothing else about the device is sent, like its model. A system that names
         * its release in another way is not guessed.
         */
        internal fun userAgent(version: AppVersion, release: String?): String {
            val major = release?.let { Regex("^[0-9]+").find(it)?.value }
            return "app/$version (${if (major == null) "Android" else "Android $major"})"
        }
    }
}
