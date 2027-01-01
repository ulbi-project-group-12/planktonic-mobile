package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit401Response
import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.AdminRestoreSettingRequest
import app.mobile.api.models.AdminSettings200Response
import app.mobile.api.models.AdminSettings200ResponseSettingsInner
import app.mobile.api.models.AdminUpdateSettingRequest

interface AdminSettingsApi {
    /**
     * POST api/admin/settings/restore
     * Restore a setting to the value before an audit record
     * 
     * Responses:
     *  - 200: The setting after the restore
     *  - 400: Invalid request, or a reason is required
     *  - 401: Authentication required
     *  - 403: Two-factor authentication or Admin Mode required
     *  - 409: Not a restorable settings record, or the key is locked
     *
     * @param adminRestoreSettingRequest 
     * @return [AdminSettings200ResponseSettingsInner]
     */
    @POST("api/admin/settings/restore")
    suspend fun adminRestoreSetting(@Body adminRestoreSettingRequest: AdminRestoreSettingRequest): AdminSettings200ResponseSettingsInner

    /**
     * GET api/admin/settings
     * List every system setting
     * 
     * Responses:
     *  - 200: Every key of the settings registry
     *  - 401: Authentication required
     *  - 403: Two-factor authentication or Admin Mode required
     *
     * @return [AdminSettings200Response]
     */
    @GET("api/admin/settings")
    suspend fun adminSettings(): AdminSettings200Response

    /**
     * PUT api/admin/settings/{key}
     * Change a system setting
     * 
     * Responses:
     *  - 200: The setting after the change
     *  - 400: Invalid value, or a reason is required
     *  - 401: Authentication required
     *  - 403: Two-factor authentication or Admin Mode required
     *  - 404: Unknown setting
     *  - 409: Set only in the environment, or locked by env
     *
     * @param key 
     * @param adminUpdateSettingRequest 
     * @return [AdminSettings200ResponseSettingsInner]
     */
    @PUT("api/admin/settings/{key}")
    suspend fun adminUpdateSetting(@Path("key") key: kotlin.String, @Body adminUpdateSettingRequest: AdminUpdateSettingRequest): AdminSettings200ResponseSettingsInner

}
