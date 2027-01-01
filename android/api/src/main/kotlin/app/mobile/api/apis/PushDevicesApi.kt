package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate401Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.AuthAppleSignIn403Response
import app.mobile.api.models.PushDevice
import app.mobile.api.models.RegisterPushDeviceRequest

interface PushDevicesApi {
    /**
     * POST api/me/push-devices
     * Register this device for push notifications
     * Send after every sign-in, on launch and whenever APNs or FCM issues a new token. Repeating it is safe: it only refreshes &#x60;lastSeenAt&#x60;. Only a native session of the same platform may register. The device belongs to the current session and is removed when the session ends (sign-out or revoke). A token that a newer live sign-in has registered stays with it, and the older session gets 403.
     * Responses:
     *  - 200: Device registered
     *  - 400: Invalid platform, token or app version
     *  - 401: Authentication required
     *  - 403: Not a live session of this app (a web session, the other platform, or just ended), or a newer sign-in holds the token
     *
     * @param registerPushDeviceRequest 
     * @return [PushDevice]
     */
    @POST("api/me/push-devices")
    suspend fun pushDevicesRegister(@Body registerPushDeviceRequest: RegisterPushDeviceRequest): PushDevice

    /**
     * DELETE api/me/push-devices/{id}
     * Stop push notifications to a device
     * For when the user turns notifications off in the app without signing out.
     * Responses:
     *  - 204: Device removed
     *  - 400: Invalid device id
     *  - 401: Authentication required
     *  - 404: Device not found
     *
     * @param id 
     * @return [Unit]
     */
    @DELETE("api/me/push-devices/{id}")
    suspend fun pushDevicesRemove(@Path("id") id: java.util.UUID)

}
