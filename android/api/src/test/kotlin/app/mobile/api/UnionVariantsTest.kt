package app.mobile.api

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.AiCitation
import app.mobile.api.models.AiRequestCreate429Response
import app.mobile.api.models.AiRequestCreateRequest
import app.mobile.api.models.AiScope
import app.mobile.api.models.AiScopeOneOf
import app.mobile.api.models.AiScopeOneOf1
import app.mobile.api.models.AiScopeOneOf2
import app.mobile.api.models.AiScopeOneOf3
import app.mobile.api.models.FilesSign200Response
import app.mobile.api.models.FilesSign200ResponseFilesInner
import app.mobile.api.models.TaskList200ResponseInnerThread
import app.mobile.api.models.TaskList200ResponseInnerThreadOneOf
import app.mobile.api.models.TaskList200ResponseInnerThreadOneOf1
import app.mobile.json.Nullable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime
import java.util.UUID

/** The variants of a union are separate types, and one added to the API later is `Unknown` (UL-782). */
class UnionVariantsTest {
    private val json = Serializer.kotlinxSerializationJson

    @Test
    fun tellsTheSignedFilesApart() {
        val files = json.decodeFromString<FilesSign200Response>(
            """{"expiresAt":"2027-01-01T00:00:00Z","files":[
                {"id":"$ID","status":"signed","url":"https://s3/a","thumbUrl":null,"previewUrl":null},
                {"id":"$ID","status":"unavailable"},
                {"id":"$ID","status":"quarantined","reason":"virus"}
            ]}""",
        ).files

        val signed = (files[0] as FilesSign200ResponseFilesInner.FilesSign200ResponseFilesInnerOneOfValue).value
        assertEquals("https://s3/a", signed.url.toString())
        assertNull(signed.thumbUrl)
        assertTrue(files[1] is FilesSign200ResponseFilesInner.FilesSign200ResponseFilesInnerOneOf1Value)
        val later: JsonObject = (files[2] as FilesSign200ResponseFilesInner.Unknown).value
        assertEquals("\"quarantined\"", later["status"].toString())
    }

    @Test
    fun tellsTheCitationsApart() {
        fun citation(state: String, more: String = "") =
            """{"n":1,"sourceType":"MESSAGE","sourceId":"$ID","state":"$state"$more}"""

        val citations = json.decodeFromString<List<AiCitation>>(
            "[${citation("AVAILABLE", ""","url":"/m/1","text":"Ship it"""")},${citation("DELETED")},${citation("NO_ACCESS")},${citation("ARCHIVED")}]",
        )

        assertEquals("Ship it", (citations[0] as AiCitation.AiCitationOneOfValue).value.text)
        assertTrue(citations[1] is AiCitation.AiCitationOneOf1Value)
        assertTrue(citations[2] is AiCitation.AiCitationOneOf2Value)
        assertTrue(citations[3] is AiCitation.Unknown)
    }

    @Test
    fun tellsTheTaskThreadsApart() {
        val readable = json.decodeFromString<TaskList200ResponseInnerThread>("""{"readable":true,"rootId":"$ID","channelId":"$ID"}""")
        val hidden = json.decodeFromString<TaskList200ResponseInnerThread>("""{"readable":false}""")

        assertEquals(id, (readable as TaskList200ResponseInnerThread.TaskList200ResponseInnerThreadOneOfValue).value.rootId)
        assertTrue(hidden is TaskList200ResponseInnerThread.TaskList200ResponseInnerThreadOneOf1Value)
    }

    /** `readable` decides, not the other fields (UL-799). */
    @Test
    fun readsATaskThreadByItsAccess() {
        val withoutIds = json.decodeFromString<TaskList200ResponseInnerThread>("""{"readable":true}""")
        val hiddenWithIds = json.decodeFromString<TaskList200ResponseInnerThread>("""{"readable":false,"rootId":"$ID","channelId":"$ID"}""")

        assertTrue(withoutIds is TaskList200ResponseInnerThread.Unknown)
        assertTrue(hiddenWithIds is TaskList200ResponseInnerThread.TaskList200ResponseInnerThreadOneOf1Value)
    }

    /** Each 429 of an AI request is read by its own variant, so a spent limit keeps `resetAt`. */
    @Test
    fun tellsTheAiRequestLimitsApart() {
        fun read(code: String, reset: Boolean = true): AiRequestCreate429Response {
            val more = if (reset) ""","resetAt":"2027-01-01T00:00:00Z"""" else ""
            return json.decodeFromString<AiRequestCreate429Response>(
                """{"statusCode":429,"code":"$code","message":"m","error":"e","retryAfterMs":5$more}""",
            )
        }
        val midnight = OffsetDateTime.parse("2027-01-01T00:00:00Z")

        val rate = (read("request.rate_limited", reset = false) as AiRequestCreate429Response.RateLimitedResponseValue).value
        assertEquals("request.rate_limited" to 5, rate.code.value to rate.retryAfterMs)

        val quota = (read("ai.quota_exhausted") as AiRequestCreate429Response.AiQuotaExhaustedResponseValue).value
        assertEquals("ai.quota_exhausted", quota.code.value)
        assertEquals(midnight to 5, quota.resetAt to quota.retryAfterMs)

        for (code in listOf("ai.token_budget_exhausted", "ai.workspace_token_budget_exhausted")) {
            val tokens = (read(code) as AiRequestCreate429Response.AiTokenBudgetExhaustedResponseValue).value
            assertEquals(code, tokens.code.value)
            assertEquals(midnight to 5, tokens.resetAt to tokens.retryAfterMs)
        }
        for (code in listOf("ai.daily_requests_exhausted", "ai.workspace_daily_requests_exhausted")) {
            val requests = (read(code) as AiRequestCreate429Response.AiDailyRequestsExhaustedResponseValue).value
            assertEquals(code, requests.code.value)
            assertEquals(midnight to 5, requests.resetAt to requests.retryAfterMs)
        }
        assertTrue(read("ai.later_limit") is AiRequestCreate429Response.Unknown)
    }

    /** No variant reads the other's object, so the order they are tried in does not matter (UL-799). */
    @Test
    fun aTaskThreadVariantRefusesTheOtherAccess() {
        val readable = """{"readable":true,"rootId":"$ID","channelId":"$ID"}"""
        assertThrows(IllegalArgumentException::class.java) { json.decodeFromString<TaskList200ResponseInnerThreadOneOf1>(readable) }
        assertThrows(IllegalArgumentException::class.java) { TaskList200ResponseInnerThreadOneOf1(readable = true) }
        assertThrows(IllegalArgumentException::class.java) { TaskList200ResponseInnerThreadOneOf(id, false, id) }
    }

    /** The request body holds the fields of its own scope only: the API refuses any other. */
    @Test
    fun sendsEachScopeWithItsOwnFields() {
        fun sent(scope: AiScope) = json.encodeToJsonElement(
            AiRequestCreateRequest.serializer(),
            AiRequestCreateRequest(clientRequestId = id, kind = AiRequestCreateRequest.Kind.QA, scope = scope, question = Nullable("?")),
        ).jsonObject["scope"]

        val expected = mapOf(
            AiScope.AiScopeOneOfValue(AiScopeOneOf(AiScopeOneOf.Type.WORKSPACE, "acme")) to
                """{"type":"WORKSPACE","workspaceSlug":"acme"}""",
            AiScope.AiScopeOneOf1Value(AiScopeOneOf1("UL", AiScopeOneOf1.Type.PROJECT, "acme")) to
                """{"type":"PROJECT","workspaceSlug":"acme","projectKey":"UL"}""",
            AiScope.AiScopeOneOf2Value(AiScopeOneOf2(id, AiScopeOneOf2.Type.CHANNEL, "acme")) to
                """{"type":"CHANNEL","workspaceSlug":"acme","channelId":"$ID"}""",
            AiScope.AiScopeOneOf3Value(AiScopeOneOf3(id, id, AiScopeOneOf3.Type.THREAD, "acme")) to
                """{"type":"THREAD","workspaceSlug":"acme","channelId":"$ID","rootMessageId":"$ID"}""",
        )
        for ((scope, body) in expected) {
            assertEquals(Json.parseToJsonElement(body), sent(scope))
            assertEquals(scope, json.decodeFromString<AiScope>(body))
        }
    }

    @Test
    fun keepsAnUnknownVariantAsItCame() {
        val body = """{"type":"GOAL","goalId":7}"""

        val scope = json.decodeFromString<AiScope>(body)

        assertTrue(scope is AiScope.Unknown)
        assertEquals(body, json.encodeToString(scope))
    }

    @Test
    fun refusesWhatIsNotAnObject() {
        assertThrows(SerializationException::class.java) { json.decodeFromString<AiScope>("\"WORKSPACE\"") }
    }

    private companion object {
        const val ID = "0b5c3f4e-8d2a-4f6b-9c1e-7a3d5e9f2b10"
        val id: UUID = UUID.fromString(ID)
    }
}
