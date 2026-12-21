package app.mobile.api

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.AiCitation
import app.mobile.api.models.AiRequestCreate429Response
import app.mobile.api.models.AiScope
import app.mobile.api.models.AuthAppleSignIn401Response
import app.mobile.api.models.AuthCompleteGithubNative400Response
import app.mobile.api.models.AuthGithubComplete400Response
import app.mobile.api.models.AuthGithubComplete401Response
import app.mobile.api.models.AuthPasskeyRegistrationOptions429Response
import app.mobile.api.models.AuthRevokeSession400Response
import app.mobile.api.models.AuthTwoFactorRecoveryCancel400Response
import app.mobile.api.models.AuthVerifyEmailLinkRequest
import app.mobile.api.models.FilesSign200ResponseFilesInner
import app.mobile.api.models.TaskList200ResponseInnerThread
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Every variant of every union (`oneOf`, `anyOf`) in openapi/openapi.json is read and written back
 * unchanged (UL-782): a field the client lost or asked for in vain shows as a difference. The
 * generator used to merge the variants into one class that required the fields of all of them.
 */
class UnionRoundTripTest {
    /** The configuration of the app's Retrofit converter (`apiJson` in the app's di/AppModule.kt). */
    private val json = Json(Serializer.kotlinxSerializationJson) { explicitNulls = false }

    private inline fun <reified T> roundTrips(vararg bodies: String) = roundTrips(json.serializersModule.serializer<T>(), bodies)

    private fun <T> roundTrips(serializer: KSerializer<T>, bodies: Array<out String>) {
        val failures = bodies.mapNotNull { body ->
            runCatching {
                val value = json.decodeFromString(serializer, body)
                // `Unknown` would write any object back unchanged.
                assertNotEquals("Unknown", (value as Any).javaClass.simpleName)
                assertEquals(json.parseToJsonElement(body), json.encodeToJsonElement(serializer, value))
            }.exceptionOrNull()?.let { "$body\n  ${it.message?.lineSequence()?.first()}" }
        }
        assertEquals("variants that did not survive", "", failures.joinToString("\n"))
    }

    @Test
    fun signedFiles() = roundTrips<FilesSign200ResponseFilesInner>(
        """{"id":"$ID","status":"signed","url":"https://s3/a","thumbUrl":"https://s3/t","previewUrl":"https://s3/p"}""",
        """{"id":"$ID","status":"unavailable"}""",
    )

    @Test
    fun citations() = roundTrips<AiCitation>(
        """{"n":1,"sourceType":"MESSAGE","sourceId":"$ID","state":"AVAILABLE","url":"/w/a/m/1","text":"Ship it"}""",
        """{"n":2,"sourceType":"TASK","sourceId":"$ID","state":"DELETED"}""",
        """{"n":3,"sourceType":"DECISION","sourceId":"$ID","state":"NO_ACCESS"}""",
    )

    @Test
    fun scopes() = roundTrips<AiScope>(
        """{"type":"WORKSPACE","workspaceSlug":"acme"}""",
        """{"type":"PROJECT","workspaceSlug":"acme","projectKey":"UL"}""",
        """{"type":"CHANNEL","workspaceSlug":"acme","channelId":"$ID"}""",
        """{"type":"THREAD","workspaceSlug":"acme","channelId":"$ID","rootMessageId":"$ID"}""",
    )

    @Test
    fun taskThreads() = roundTrips<TaskList200ResponseInnerThread>(
        """{"readable":true,"rootId":"$ID","channelId":"$ID"}""",
        """{"readable":false}""",
    )

    @Test
    fun emailLinkVerification() = roundTrips<AuthVerifyEmailLinkRequest>(
        """{"token":"abc"}""",
        """{"email":"ada@example.com","code":"123456"}""",
    )

    @Test
    fun aiRefusals() = roundTrips<AiRequestCreate429Response>(
        """{"statusCode":429,"code":"request.rate_limited","message":"m","error":"e","retryAfterMs":1000}""",
        """{"statusCode":429,"code":"ai.quota_exhausted","message":"m","error":"e","retryAfterMs":1000,"resetAt":"2027-01-01T00:00:00Z"}""",
    )

    @Test
    fun passkeyRefusals() = roundTrips<AuthPasskeyRegistrationOptions429Response>(
        """{"statusCode":429,"code":"auth.too_many_passkey_requests","message":"m","retryAfterSeconds":5}""",
        """{"statusCode":429,"code":"auth.too_many_two_factor_attempts","message":"m","error":"e","retryAfterSeconds":5}""",
    )

    @Test
    fun badRequests() {
        roundTrips<AuthRevokeSession400Response>(VALIDATION, error(400, "request.invalid"))
        roundTrips<AuthTwoFactorRecoveryCancel400Response>(VALIDATION, error(400, "request.invalid"))
        roundTrips<AuthGithubComplete400Response>(error(400, "auth.github_ticket_invalid"), VALIDATION)
        roundTrips<AuthCompleteGithubNative400Response>(
            error(400, "auth.github_state_invalid"),
            error(400, "app.version_invalid"),
            VALIDATION,
        )
    }

    @Test
    fun refusedSignIns() {
        roundTrips<AuthGithubComplete401Response>(TWO_FACTOR, error(401, "auth.unauthorized"))
        roundTrips<AuthAppleSignIn401Response>(
            error(401, "auth.external_token_invalid"),
            TWO_FACTOR,
            error(401, "auth.unauthorized"),
        )
    }

    private companion object {
        const val ID = "0b5c3f4e-8d2a-4f6b-9c1e-7a3d5e9f2b10"
        const val VALIDATION =
            """{"statusCode":400,"code":"validation.failed","message":"m","issues":[{"path":"name","code":"too_small","message":"m"}]}"""
        const val TWO_FACTOR =
            """{"statusCode":401,"code":"auth.two_factor_required","message":"Two-factor authentication required",""" +
                """"error":"Unauthorized","twoFactorTicket":"t"}"""

        fun error(status: Int, code: String) =
            """{"statusCode":$status,"code":"$code","params":{"minimum":8},"message":"m","error":"e"}"""
    }
}
