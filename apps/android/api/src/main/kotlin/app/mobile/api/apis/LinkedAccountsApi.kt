package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthCompleteGithubLink200Response
import app.mobile.api.models.AuthUnlinkGithub404Response
import app.mobile.api.models.AuthUnlinkGithub409Response

interface LinkedAccountsApi {
    /**
     * GET api/auth/linked-accounts
     * List linked external accounts
     * 
     * Responses:
     *  - 200: Every linked external account
     *
     * @return [kotlin.collections.List<AuthCompleteGithubLink200Response>]
     */
    @GET("api/auth/linked-accounts")
    suspend fun authListLinkedAccounts(): kotlin.collections.List<AuthCompleteGithubLink200Response>

    /**
     * DELETE api/auth/linked-accounts/github
     * Unlink the GitHub account
     * With configured mail this cannot lock the user out: a passwordless account still signs in with an email link. With mail disabled, an account without a password cannot unlink its last way in (409).
     * Responses:
     *  - 200: The link is removed
     *  - 404: No GitHub account is linked
     *  - 409: GitHub is the only way in: no password and email sign-in is unavailable
     *
     * @return [kotlin.Any]
     */
    @DELETE("api/auth/linked-accounts/github")
    suspend fun authUnlinkGithub(): kotlin.Any

}
