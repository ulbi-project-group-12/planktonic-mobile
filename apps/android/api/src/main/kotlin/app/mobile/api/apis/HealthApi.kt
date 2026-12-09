package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.HealthLive200Response
import app.mobile.api.models.HealthReady200Response
import app.mobile.api.models.HealthReady503Response

interface HealthApi {
    /**
     * GET api/health
     * 
     * 
     * Responses:
     *  - 200: API is alive
     *
     * @return [HealthLive200Response]
     */
    @GET("api/health")
    suspend fun healthLive(): HealthLive200Response

    /**
     * GET api/health/ready
     * 
     * 
     * Responses:
     *  - 200: The Health Check is successful
     *  - 503: The Health Check is not successful
     *
     * @return [HealthReady200Response]
     */
    @GET("api/health/ready")
    suspend fun healthReady(): HealthReady200Response

}
