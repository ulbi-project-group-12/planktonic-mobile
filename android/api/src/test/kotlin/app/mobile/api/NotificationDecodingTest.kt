package app.mobile.api

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.NotificationList200Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A server newer than this app may send notification types it does not know (UL-777). */
class NotificationDecodingTest {
    @Test
    fun anUnknownTypeWithoutATaskDecodes() {
        val text = """{"items":[{"id":"0190f5c4-0000-7000-8000-000000000001","type":"something.new","entityType":"thing",
            "entityId":"x","payload":{},"groupKey":null,"createdAt":"2026-12-10T10:00:00Z","readAt":null,
            "actor":null,"message":null,"task":null,"pullRequest":null}],"nextCursor":null}"""
        val item = Serializer.kotlinxSerializationJson.decodeFromString<NotificationList200Response>(text).items.single()

        assertEquals("something.new", item.type)
        assertNull(item.task)
    }
}
