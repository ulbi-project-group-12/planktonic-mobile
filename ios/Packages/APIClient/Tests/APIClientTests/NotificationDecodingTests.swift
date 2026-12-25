import Foundation
import Testing

@testable import APIClient

/// A server newer than this app may send notification types it does not know (UL-777).
struct NotificationDecodingTests {
    @Test func anUnknownTypeWithoutATaskDecodes() throws {
        let text = #"""
            {"items":[{"id":"0190f5c4-0000-7000-8000-000000000001","type":"something.new","entityType":"thing",
            "entityId":"x","payload":{},"groupKey":null,"createdAt":"2026-12-10T10:00:00Z","readAt":null,
            "actor":null,"message":null,"task":null}],"nextCursor":null}
            """#
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .iso8601
        let body = try decoder.decode(
            Operations.NotificationList.Output.Ok.Body.JsonPayload.self, from: Data(text.utf8))
        let item = try #require(body.items.first)
        #expect(item._type == "something.new")
        #expect(item.task == nil)
    }
}
