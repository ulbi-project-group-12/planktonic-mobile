package app.mobile.network

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.AppUpdateRequiredResponse
import app.mobile.api.models.MobilePlatform
import app.mobile.version.MobileConfig
import kotlinx.serialization.SerializationException
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Any route may answer 426 `app.update_required` once the server raises its minimum (UL-493). The
 * body is read here, in one place, and handed to [onUpdateRequired], which stores it; the update
 * screen follows from the stored config. The response itself still reaches the caller unchanged.
 */
class UpdateRequiredInterceptor(
    private val onUpdateRequired: (MobileConfig) -> Unit,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.code == HTTP_UPGRADE_REQUIRED) {
            parse(response.peekBody(MAX_BODY_BYTES).string())?.let(onUpdateRequired)
        }
        return response
    }

    private fun parse(body: String): MobileConfig? =
        try {
            val answer = Serializer.kotlinxSerializationJson.decodeFromString<AppUpdateRequiredResponse>(body)
            // The server answers for the platform in X-Client; anything else is not about this app.
            if (answer.platform == MobilePlatform.ANDROID.value) MobileConfig(answer.minVersion, answer.storeUrl?.toString()) else null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    private companion object {
        const val HTTP_UPGRADE_REQUIRED = 426
        const val MAX_BODY_BYTES = 64L * 1024
    }
}
