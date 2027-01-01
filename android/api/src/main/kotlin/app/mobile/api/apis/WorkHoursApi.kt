package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate401Response
import app.mobile.api.models.WorkHoursGet200Response
import app.mobile.api.models.WorkHoursSetRequest

interface WorkHoursApi {
    /**
     * GET api/users/me/work-hours
     * Read the working hours of the current user
     * 
     * Responses:
     *  - 200: Working hours, or null when not set
     *  - 401: Authentication required
     *
     * @return [WorkHoursGet200Response]
     */
    @GET("api/users/me/work-hours")
    suspend fun workHoursGet(): WorkHoursGet200Response

    /**
     * PUT api/users/me/work-hours
     * Set or clear the working hours of the current user
     * Times are wall-clock times in the user time zone. Outside them Telegram and push wait; the in-app notification center fills as usual. null clears them (\&quot;always allowed\&quot;).
     * Responses:
     *  - 200: Stored working hours
     *  - 400: Invalid working hours
     *  - 401: Authentication required
     *
     * @param workHoursSetRequest 
     * @return [WorkHoursGet200Response]
     */
    @PUT("api/users/me/work-hours")
    suspend fun workHoursSet(@Body workHoursSetRequest: WorkHoursSetRequest): WorkHoursGet200Response

}
