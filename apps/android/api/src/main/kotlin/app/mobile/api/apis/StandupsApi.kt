package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit400Response
import app.mobile.api.models.AdminAudit403Response
import app.mobile.api.models.AuthListSessions401Response
import app.mobile.api.models.StandupGetSettings200Response
import app.mobile.api.models.StandupListRuns200Response
import app.mobile.api.models.StandupRun
import app.mobile.api.models.StandupUpdateSettingsRequest

interface StandupsApi {
    /**
     * GET api/workspaces/{slug}/projects/{key}/standup/runs/{localDate}
     * Get one standup day of a project
     * 
     * Responses:
     *  - 200: The standup day
     *  - 400: Invalid workspace slug, project key or date
     *  - 401: Authentication required
     *  - 404: Project or standup day not found
     *
     * @param slug 
     * @param key 
     * @param localDate Local date of the standup day, &#x60;YYYY-MM-DD&#x60;.
     * @return [StandupRun]
     */
    @GET("api/workspaces/{slug}/projects/{key}/standup/runs/{localDate}")
    suspend fun standupGetRun(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("localDate") localDate: kotlin.String): StandupRun

    /**
     * GET api/workspaces/{slug}/projects/{key}/standup
     * Get the standup settings of a project
     * 
     * Responses:
     *  - 200: The settings, `config: null` before the first save
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [StandupGetSettings200Response]
     */
    @GET("api/workspaces/{slug}/projects/{key}/standup")
    suspend fun standupGetSettings(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String): StandupGetSettings200Response

    /**
     * GET api/workspaces/{slug}/projects/{key}/standup/runs
     * List the standup days of a project, newest first
     * 
     * Responses:
     *  - 200: One page of standup days
     *  - 400: Invalid workspace slug, project key or query
     *  - 401: Authentication required
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @param before Local date of the standup day, &#x60;YYYY-MM-DD&#x60;. (optional)
     * @param limit  (optional)
     * @return [StandupListRuns200Response]
     */
    @GET("api/workspaces/{slug}/projects/{key}/standup/runs")
    suspend fun standupListRuns(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Query("before") before: kotlin.String? = null, @Query("limit") limit: kotlin.String? = null): StandupListRuns200Response

    /**
     * PUT api/workspaces/{slug}/projects/{key}/standup
     * Create or replace the standup settings of a project
     * 
     * Responses:
     *  - 200: The saved settings
     *  - 400: Invalid settings, workspace slug or project key; or the channel is not an active public channel of the project
     *  - 401: Authentication required
     *  - 403: Standup settings change forbidden
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @param standupUpdateSettingsRequest 
     * @return [StandupGetSettings200Response]
     */
    @PUT("api/workspaces/{slug}/projects/{key}/standup")
    suspend fun standupUpdateSettings(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body standupUpdateSettingsRequest: StandupUpdateSettingsRequest): StandupGetSettings200Response

}
