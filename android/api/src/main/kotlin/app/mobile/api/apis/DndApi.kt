package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate401Response
import app.mobile.api.models.DndGet200Response
import app.mobile.api.models.DndSetRequest

interface DndApi {
    /**
     * DELETE api/users/me/dnd
     * Switch \&quot;do not disturb\&quot; off
     * 
     * Responses:
     *  - 200: \"Do not disturb\" is off
     *  - 401: Authentication required
     *
     * @return [DndGet200Response]
     */
    @DELETE("api/users/me/dnd")
    suspend fun dndClear(): DndGet200Response

    /**
     * GET api/users/me/dnd
     * Read \&quot;do not disturb\&quot; of the current user
     * 
     * Responses:
     *  - 200: When \"do not disturb\" ends, or null
     *  - 401: Authentication required
     *
     * @return [DndGet200Response]
     */
    @GET("api/users/me/dnd")
    suspend fun dndGet(): DndGet200Response

    /**
     * PUT api/users/me/dnd
     * Switch \&quot;do not disturb\&quot; on for a period
     * Telegram and push wait until the period ends; the in-app notification center fills as usual. \&quot;morning\&quot; is the next 09:00 in the user time zone. A new period replaces the current one.
     * Responses:
     *  - 200: When \"do not disturb\" ends
     *  - 400: Invalid period
     *  - 401: Authentication required
     *
     * @param dndSetRequest 
     * @return [DndGet200Response]
     */
    @PUT("api/users/me/dnd")
    suspend fun dndSet(@Body dndSetRequest: DndSetRequest): DndGet200Response

}
