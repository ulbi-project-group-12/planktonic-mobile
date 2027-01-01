package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.FileDownloadDisposition
import app.mobile.api.models.FilesCreateUploadUrl201Response
import app.mobile.api.models.FilesCreateUploadUrl201ResponseFile
import app.mobile.api.models.FilesCreateUploadUrlRequest
import app.mobile.api.models.FilesDownload200Response
import app.mobile.api.models.FilesSign200Response
import app.mobile.api.models.FilesSignRequest
import app.mobile.api.models.RateLimitedResponse

interface FilesApi {
    /**
     * POST api/files/{fileId}/complete
     * 
     * 
     * Responses:
     *  - 200: The READY file
     *  - 400: The file id failed its contract
     *  - 403: Uploading to this channel is no longer allowed
     *  - 404: No such file of the caller
     *  - 409: Not uploaded yet, another size than declared, or rejected earlier
     *  - 413: The stored object is over the limit
     *  - 415: The content is not of the declared type
     *
     * @param fileId 
     * @return [FilesCreateUploadUrl201ResponseFile]
     */
    @POST("api/files/{fileId}/complete")
    suspend fun filesComplete(@Path("fileId") fileId: java.util.UUID): FilesCreateUploadUrl201ResponseFile

    /**
     * POST api/files/upload-url
     * 
     * 
     * Responses:
     *  - 201: A PENDING file and the presigned PUT for its bytes
     *  - 400: The body failed its contract
     *  - 403: Uploading to this channel is forbidden
     *  - 404: No such channel
     *  - 413: The declared size is over the limit
     *  - 415: Files of the declared type are not allowed
     *  - 429: Over the per-user upload limit; `Retry-After` and `retryAfterMs` say when to retry
     *
     * @param filesCreateUploadUrlRequest 
     * @return [FilesCreateUploadUrl201Response]
     */
    @POST("api/files/upload-url")
    suspend fun filesCreateUploadUrl(@Body filesCreateUploadUrlRequest: FilesCreateUploadUrlRequest): FilesCreateUploadUrl201Response

    /**
     * GET api/files/{fileId}/download
     * 
     * 
     * Responses:
     *  - 200: A presigned GET of the file, valid for FILE_DOWNLOAD_URL_TTL_SECONDS
     *  - 400: The file id failed its contract
     *  - 403: The caller may not read the file's channel
     *  - 404: No such file attached to a live message
     *
     * @param fileId 
     * @param `as`  (optional)
     * @return [FilesDownload200Response]
     */
    @GET("api/files/{fileId}/download")
    suspend fun filesDownload(@Path("fileId") fileId: java.util.UUID, @Query("as") `as`: FileDownloadDisposition? = null): FilesDownload200Response

    /**
     * POST api/files/sign
     * 
     * 
     * Responses:
     *  - 200: Links for every requested file the caller may read; `unavailable` for the rest
     *  - 400: The body failed its contract (at most FILE_SIGN_MAX_IDS ids)
     *
     * @param filesSignRequest 
     * @return [FilesSign200Response]
     */
    @POST("api/files/sign")
    suspend fun filesSign(@Body filesSignRequest: FilesSignRequest): FilesSign200Response

}
