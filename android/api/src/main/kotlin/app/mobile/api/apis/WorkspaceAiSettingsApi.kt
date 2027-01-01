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
import app.mobile.api.models.WorkspaceAiSettingsGet200Response
import app.mobile.api.models.WorkspaceAiSettingsSaveRequest

interface WorkspaceAiSettingsApi {
    /**
     * GET api/workspaces/{slug}/ai-settings
     * Get the own AI provider of a workspace, without its access key
     * Only stored for now: AI requests of the workspace still go to the shared provider of the server.
     * Responses:
     *  - 200: AI settings
     *  - 400: Invalid workspace slug
     *  - 401: Authentication required
     *  - 403: Not an owner or admin of the workspace
     *  - 404: Workspace not found
     *
     * @param slug 
     * @return [WorkspaceAiSettingsGet200Response]
     */
    @GET("api/workspaces/{slug}/ai-settings")
    suspend fun workspaceAiSettingsGet(@Path("slug") slug: kotlin.String): WorkspaceAiSettingsGet200Response

    /**
     * DELETE api/workspaces/{slug}/ai-settings
     * Remove the own AI provider of a workspace and its access key
     * 
     * Responses:
     *  - 204: Removed, or there was none
     *  - 400: Invalid workspace slug
     *  - 401: Authentication required
     *  - 403: Not an owner or admin of the workspace
     *  - 404: Workspace not found
     *
     * @param slug 
     * @return [Unit]
     */
    @DELETE("api/workspaces/{slug}/ai-settings")
    suspend fun workspaceAiSettingsRemove(@Path("slug") slug: kotlin.String)

    /**
     * PUT api/workspaces/{slug}/ai-settings
     * Save the own AI provider of a workspace
     * Only stored for now: AI requests of the workspace still go to the shared provider of the server. Without &#x60;apiKey&#x60; the stored key stays, for the same &#x60;baseUrl&#x60; only.
     * Responses:
     *  - 200: Saved AI settings
     *  - 400: Invalid field, an address that is not allowed (`ai.provider_url_not_allowed`), or a key that has to be entered (`validation.required`, `ai.provider_key_required`)
     *  - 401: Authentication required
     *  - 403: Not an owner or admin of the workspace
     *  - 404: Workspace not found
     *  - 409: Other settings were stored since `base`
     *  - 503: This server takes no provider of a workspace
     *
     * @param slug 
     * @param workspaceAiSettingsSaveRequest 
     * @return [WorkspaceAiSettingsGet200Response]
     */
    @PUT("api/workspaces/{slug}/ai-settings")
    suspend fun workspaceAiSettingsSave(@Path("slug") slug: kotlin.String, @Body workspaceAiSettingsSaveRequest: WorkspaceAiSettingsSaveRequest): WorkspaceAiSettingsGet200Response

}
