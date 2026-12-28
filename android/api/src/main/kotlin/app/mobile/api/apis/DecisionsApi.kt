package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit400Response
import app.mobile.api.models.AdminAudit403Response
import app.mobile.api.models.AdminStats401Response
import app.mobile.api.models.DecisionCreateRequest
import app.mobile.api.models.DecisionList200ResponseInner
import app.mobile.api.models.DecisionSupersedeRequest

interface DecisionsApi {
    /**
     * POST api/workspaces/{slug}/projects/{key}/decisions
     * Save a message as a decision of the project
     * 
     * Responses:
     *  - 201: Decision saved, or the one already stored for this clientRequestId
     *  - 400: Invalid decision fields, workspace slug or project key
     *  - 401: Authentication required
     *  - 403: Saving decisions or this source message is forbidden
     *  - 404: Project not found
     *  - 409: clientRequestId was already used to save a decision with other content
     *
     * @param slug 
     * @param key 
     * @param decisionCreateRequest 
     * @return [DecisionList200ResponseInner]
     */
    @POST("api/workspaces/{slug}/projects/{key}/decisions")
    suspend fun decisionCreate(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body decisionCreateRequest: DecisionCreateRequest): DecisionList200ResponseInner

    /**
     * GET api/workspaces/{slug}/projects/{key}/decisions/{decisionId}
     * Get a decision by its id
     * 
     * Responses:
     *  - 200: The decision
     *  - 400: Invalid workspace slug, project key or decision id
     *  - 401: Authentication required
     *  - 403: Decision read forbidden
     *  - 404: Project or decision not found
     *
     * @param slug 
     * @param key 
     * @param decisionId 
     * @return [DecisionList200ResponseInner]
     */
    @GET("api/workspaces/{slug}/projects/{key}/decisions/{decisionId}")
    suspend fun decisionGetById(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("decisionId") decisionId: java.util.UUID): DecisionList200ResponseInner

    /**
     * GET api/workspaces/{slug}/projects/{key}/decisions
     * List the decisions of a project
     * 
     * Responses:
     *  - 200: Decisions, newest first
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 403: Decision list forbidden
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [kotlin.collections.List<DecisionList200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/projects/{key}/decisions")
    suspend fun decisionList(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String): kotlin.collections.List<DecisionList200ResponseInner>

    /**
     * POST api/workspaces/{slug}/projects/{key}/decisions/{decisionId}/supersede
     * Replace a decision with a new one and explain why
     * 
     * Responses:
     *  - 201: The new decision
     *  - 400: Invalid decision fields, reason, workspace slug, project key or decision id
     *  - 401: Authentication required
     *  - 403: Saving decisions is forbidden
     *  - 404: Project or decision not found
     *  - 409: The decision has already been replaced
     *
     * @param slug 
     * @param key 
     * @param decisionId 
     * @param decisionSupersedeRequest 
     * @return [DecisionList200ResponseInner]
     */
    @POST("api/workspaces/{slug}/projects/{key}/decisions/{decisionId}/supersede")
    suspend fun decisionSupersede(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("decisionId") decisionId: java.util.UUID, @Body decisionSupersedeRequest: DecisionSupersedeRequest): DecisionList200ResponseInner

}
