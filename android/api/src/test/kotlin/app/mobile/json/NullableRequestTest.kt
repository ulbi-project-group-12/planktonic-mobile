package app.mobile.json

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.StandupSubmitAnswerRequest
import app.mobile.api.models.StandupSubmitAnswerRequestBase
import app.mobile.api.models.TaskMoveRequest
import app.mobile.api.models.TaskUpdateRequest
import app.mobile.api.models.WorkHoursSetRequest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.OffsetDateTime
import java.util.UUID

/**
 * What the generated client sends for a field that may be null (UL-879): nothing, null or the value.
 * scripts/gen-mobile.mjs gives such a field the type [Nullable]. The tests compare the JSON, never the
 * objects.
 */
class NullableRequestTest {
    /** The configuration of the app's Retrofit converter (`apiJson` in the app's di/AppModule.kt). */
    private val json = Json(Serializer.kotlinxSerializationJson) { explicitNulls = false }

    private inline fun <reified T> assertSent(expected: String, request: T) = assertEquals(expected, json.encodeToString(request))

    @Test
    fun anOptionalFieldIsAbsentNullOrItsValue() {
        assertSent("""{"version":1}""", TaskUpdateRequest(version = 1))
        assertSent("""{"version":1,"assigneeId":null}""", TaskUpdateRequest(version = 1, assigneeId = Nullable(null)))
        assertSent("""{"version":1,"assigneeId":"$ID"}""", TaskUpdateRequest(version = 1, assigneeId = Nullable(id)))
        assertSent(
            """{"version":1,"blockedReason":null,"dueAt":null}""",
            TaskUpdateRequest(version = 1, blockedReason = Nullable(null), dueAt = Nullable(null)),
        )
        assertSent(
            """{"version":1,"dueAt":"2027-01-01T10:00:00Z"}""",
            TaskUpdateRequest(version = 1, dueAt = Nullable(OffsetDateTime.parse("2027-01-01T10:00:00Z"))),
        )
    }

    @Test
    fun aRequiredFieldIsSentAsNull() {
        assertSent(
            """{"afterId":null,"beforeId":null,"toColumnId":"$ID","version":1}""",
            TaskMoveRequest(afterId = Nullable(null), beforeId = Nullable(null), toColumnId = id, version = 1),
        )
        assertSent("""{"workHours":null}""", WorkHoursSetRequest(Nullable(null)))
    }

    @Test
    fun anObjectIsSentAsNullOrWhole() {
        assertSent("""{"answers":[],"base":null}""", StandupSubmitAnswerRequest(emptyList(), Nullable(null)))
        assertSent(
            """{"answers":[],"base":{"messageId":"$ID","version":2}}""",
            StandupSubmitAnswerRequest(emptyList(), Nullable(StandupSubmitAnswerRequestBase(id, 2))),
        )
    }

    @Test
    fun readsBackWhatItWrites() {
        val values = listOf(Nullable(null), Nullable(1))
        assertEquals("[null,1]", json.encodeToString(values))
        assertEquals(values, json.decodeFromString<List<Nullable<Int>>>("[null,1]"))
    }

    private companion object {
        const val ID = "0b5c3f4e-8d2a-4f6b-9c1e-7a3d5e9f2b10"
        val id: UUID = UUID.fromString(ID)
    }
}
