package app.mobile

import app.mobile.api.models.AdminAudit200ResponseEntriesInner
import app.mobile.api.models.AdminSettings200ResponseSettingsInner
import app.mobile.api.models.AdminUpdateSettingRequest
import app.mobile.api.models.HealthLive200Response
import app.mobile.di.apiJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** The answers with values of any JSON can be read (UL-1018): `kotlin.Any` has no serializer. */
class ApiAnyValuesTest {
    @Test
    fun readsTheDetailsOfAHealthAnswer() {
        val health = apiJson.decodeFromString<HealthLive200Response>(
            """{"status":"ok","instanceId":"a","info":{"db":{"status":"up"}},"error":{},"details":{"n":1}}""",
        )

        assertEquals(mapOf("db" to JsonObject(mapOf("status" to JsonPrimitive("up")))), health.info)
        assertEquals(emptyMap<String, Any>(), health.error)
        assertEquals(mapOf("n" to JsonPrimitive(1)), health.details)
    }

    @Test
    fun readsAnyValueOfAnAuditEntry() {
        val entry = auditEntry(after = """{"on":true}""", before = "[1]", meta = "\"cli\"")

        assertEquals(JsonObject(mapOf("on" to JsonPrimitive(true))), entry.after)
        assertEquals(JsonArray(listOf(JsonPrimitive(1))), entry.before)
        assertEquals(JsonPrimitive("cli"), entry.meta)
    }

    // A JSON null is a JsonNull here, not Kotlin's null, though the fields are nullable.
    @Test
    fun readsNullValuesOfAnAuditEntry() {
        val entry = auditEntry(after = "null", before = "null", meta = "null")

        assertEquals(JsonNull, entry.after)
        assertEquals(JsonNull, entry.before)
        assertEquals(JsonNull, entry.meta)
    }

    @Test
    fun readsAnyValueOfASetting() {
        val setting = setting(value = "7", defaultValue = """{"on":false}""")

        assertEquals(JsonPrimitive(7), setting.value)
        assertEquals(JsonObject(mapOf("on" to JsonPrimitive(false))), setting.defaultValue)
    }

    // The values are required, so a null is a JsonNull and not an absent one.
    @Test
    fun readsNullValuesOfASetting() {
        val setting = setting(value = "null", defaultValue = "null")

        assertEquals(JsonNull, setting.value)
        assertEquals(JsonNull, setting.defaultValue)
    }

    @Test
    fun sendsANullValueOfASetting() {
        val request = AdminUpdateSettingRequest(value = JsonNull)

        assertEquals("""{"value":null}""", apiJson.encodeToString(AdminUpdateSettingRequest.serializer(), request))
    }

    private fun auditEntry(after: String, before: String, meta: String) =
        apiJson.decodeFromString<AdminAudit200ResponseEntriesInner>(
            """{"action":"a","actorKind":"user","actorUserId":null,"after":$after,"before":$before,
               "createdAt":"2027-01-02T00:00:00Z","id":"00000000-0000-0000-0000-000000000001",
               "impersonationId":null,"ip":null,"meta":$meta,"reason":null,"requestId":null,"sessionId":null,
               "subjectUserId":null,"targetId":null,"targetType":null,"userAgent":null}""",
        )

    private fun setting(value: String, defaultValue: String) =
        apiJson.decodeFromString<AdminSettings200ResponseSettingsInner>(
            """{"category":"A","categoryName":"Registration","defaultValue":$defaultValue,"description":"d",
               "env":null,"isSet":true,"key":"k","lockedByEnv":false,"readOnly":false,"requiresReason":false,
               "secret":false,"source":"default","storage":"db","updatedAt":null,"updatedBy":null,
               "value":$value,"version":null}""",
        )
}
