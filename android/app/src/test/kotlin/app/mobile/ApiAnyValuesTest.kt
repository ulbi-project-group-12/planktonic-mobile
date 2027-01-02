package app.mobile

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.AdminAudit200ResponseEntriesInner
import app.mobile.api.models.HealthLive200Response
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** The answers with values of any JSON can be read (UL-1018): `kotlin.Any` has no serializer. */
class ApiAnyValuesTest {
    private val json = Serializer.kotlinxSerializationJson

    @Test
    fun readsTheDetailsOfAHealthAnswer() {
        val health = json.decodeFromString<HealthLive200Response>(
            """{"status":"ok","instanceId":"a","info":{"db":{"status":"up"}},"error":{},"details":{"n":1}}""",
        )

        assertEquals(mapOf("db" to JsonObject(mapOf("status" to JsonPrimitive("up")))), health.info)
        assertEquals(emptyMap<String, Any>(), health.error)
        assertEquals(mapOf("n" to JsonPrimitive(1)), health.details)
    }

    @Test
    fun readsAnyValueOfAnAuditEntry() {
        val entry = json.decodeFromString<AdminAudit200ResponseEntriesInner>(
            """{"action":"a","actorKind":"user","actorUserId":null,"after":{"on":true},"before":null,
               "createdAt":"2027-01-02T00:00:00Z","id":"00000000-0000-0000-0000-000000000001",
               "impersonationId":null,"ip":null,"meta":"cli","reason":null,"requestId":null,"sessionId":null,
               "subjectUserId":null,"targetId":null,"targetType":null,"userAgent":null}""",
        )

        assertEquals(JsonObject(mapOf("on" to JsonPrimitive(true))), entry.after)
        assertEquals(JsonNull, entry.before ?: JsonNull)
        assertEquals(JsonPrimitive("cli"), entry.meta)
    }
}
