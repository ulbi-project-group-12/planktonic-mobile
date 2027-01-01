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
import app.mobile.api.models.AiRequestCreate429Response
import app.mobile.api.models.StandupAnswer
import app.mobile.api.models.StandupGetSettings200Response
import app.mobile.api.models.StandupListRuns200Response
import app.mobile.api.models.StandupRunDetail
import app.mobile.api.models.StandupSubmitAnswerRequest
import app.mobile.api.models.StandupSummary
import app.mobile.api.models.StandupUpdateSettingsRequest

interface StandupsApi {
    /**
     * POST api/workspaces/{slug}/projects/{key}/standup/runs/{localDate}/summary
     * Summarize a standup day with AI, or join the summary that is being made
     * 
     * Responses:
     *  - 202: The summary as it is now, usually `PENDING`
     *  - 400: Invalid workspace slug, project key or date
     *  - 401: Authentication required
     *  - 403: Only project members may ask for a summary
     *  - 404: Project or standup day not found, or the caller cannot read the standup channel
     *  - 409: The day has no answers (`standup.summary_no_answers`), or its channel is archived (`standup.summary_unavailable`)
     *  - 429: One of the limits of `POST /ai/requests`, with the same codes
     *  - 503: The platform admin has switched the assistant off (`ai.disabled`), or its queue is unavailable (`service.unavailable`)
     *
     * @param slug 
     * @param key 
     * @param localDate Local date of the standup day, &#x60;YYYY-MM-DD&#x60;.
     * @return [StandupSummary]
     */
    @POST("api/workspaces/{slug}/projects/{key}/standup/runs/{localDate}/summary")
    suspend fun standupGenerateSummary(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("localDate") localDate: kotlin.String): StandupSummary

    /**
     * GET api/workspaces/{slug}/projects/{key}/standup/runs/{localDate}
     * Get one standup day of a project
     * 
     * Responses:
     *  - 200: The standup day and the answer of the caller
     *  - 400: Invalid workspace slug, project key or date
     *  - 401: Authentication required
     *  - 404: Project or standup day not found
     *
     * @param slug 
     * @param key 
     * @param localDate Local date of the standup day, &#x60;YYYY-MM-DD&#x60;.
     * @return [StandupRunDetail]
     */
    @GET("api/workspaces/{slug}/projects/{key}/standup/runs/{localDate}")
    suspend fun standupGetRun(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("localDate") localDate: kotlin.String): StandupRunDetail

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
     * GET api/workspaces/{slug}/projects/{key}/standup/runs/{localDate}/summary
     * Get the AI summary of a standup day
     * 
     * Responses:
     *  - 200: The summary; `NONE` when there is none, and always for a caller who cannot read the standup channel
     *  - 400: Invalid workspace slug, project key or date
     *  - 401: Authentication required
     *  - 404: Project or standup day not found
     *
     * @param slug 
     * @param key 
     * @param localDate Local date of the standup day, &#x60;YYYY-MM-DD&#x60;.
     * @return [StandupSummary]
     */
    @GET("api/workspaces/{slug}/projects/{key}/standup/runs/{localDate}/summary")
    suspend fun standupGetSummary(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("localDate") localDate: kotlin.String): StandupSummary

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
     * PUT api/workspaces/{slug}/projects/{key}/standup/runs/{localDate}/answer
     * Answer a standup day, or rewrite the own answer
     * 
     * Responses:
     *  - 200: The stored answer
     *  - 400: Invalid answers or path, a question that was not asked that day, or answers too long for one message
     *  - 401: Authentication required
     *  - 403: Not a project member, or may not send to the standup channel
     *  - 404: Project or standup day not found
     *  - 409: The day takes no answers, or the own answer changed since `base`
     *  - 429: Too many messages
     *
     * @param slug 
     * @param key 
     * @param localDate Local date of the standup day, &#x60;YYYY-MM-DD&#x60;.
     * @param standupSubmitAnswerRequest 
     * @return [StandupAnswer]
     */
    @PUT("api/workspaces/{slug}/projects/{key}/standup/runs/{localDate}/answer")
    suspend fun standupSubmitAnswer(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("localDate") localDate: kotlin.String, @Body standupSubmitAnswerRequest: StandupSubmitAnswerRequest): StandupAnswer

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
