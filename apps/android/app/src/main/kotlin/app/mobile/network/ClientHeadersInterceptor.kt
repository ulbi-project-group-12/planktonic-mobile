package app.mobile.network

import app.mobile.version.AppVersion
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Marks every request as the Android app (UL-492, UL-493): `X-Client: android` gets refresh tokens
 * in the body instead of a cookie, and `X-App-Version` is checked against the server's minimum.
 */
class ClientHeadersInterceptor(private val version: AppVersion) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response =
        chain.proceed(
            chain.request().newBuilder()
                .header(CLIENT_HEADER, PLATFORM)
                .header(APP_VERSION_HEADER, version.toString())
                .build(),
        )

    companion object {
        // CLIENT_HEADER and APP_VERSION_HEADER in packages/contracts/src/mobile.ts.
        const val CLIENT_HEADER = "X-Client"
        const val APP_VERSION_HEADER = "X-App-Version"
        const val PLATFORM = "android"
    }
}
