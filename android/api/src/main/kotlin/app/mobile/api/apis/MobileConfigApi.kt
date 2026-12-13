package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.MobileConfigResponse

interface MobileConfigApi {
    /**
     * GET api/config/mobile
     * Minimum version and store page of each native app
     * 
     * Responses:
     *  - 200: Per-platform minimum version and store page
     *
     * @return [MobileConfigResponse]
     */
    @GET("api/config/mobile")
    suspend fun configMobile(): MobileConfigResponse

}
