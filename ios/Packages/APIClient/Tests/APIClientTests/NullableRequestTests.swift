import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import APIClient

/// What the generated client sends for a field that may be null (UL-879): nothing, null or the value.
/// scripts/gen-mobile.mjs gives such a field the type `Nullable`. The tests compare the sent JSON, never
/// the objects.
struct NullableRequestTests {
    private static let id = "01937f6e-5c2a-7b3d-8e4f-5a6b7c8d9e0f"

    private struct Sent: Error {}

    /// Keeps the body of the request and answers nothing.
    private actor RecordingTransport: ClientTransport {
        private(set) var body = ""

        func send(
            _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
        ) async throws -> (HTTPResponse, HTTPBody?) {
            if let body { self.body = try await String(collecting: body, upTo: 1 << 20) }
            throw Sent()
        }
    }

    /// The JSON `call` sends, with sorted keys and without spaces.
    private func sent(_ call: (Client) async throws -> Void) async throws -> String {
        let transport = RecordingTransport()
        let client = Client(serverURL: try #require(URL(string: "http://localhost")), transport: transport)
        await #expect(throws: ClientError.self) { try await call(client) }
        let object = try JSONSerialization.jsonObject(with: Data(await transport.body.utf8))
        let data = try JSONSerialization.data(withJSONObject: object, options: [.sortedKeys, .withoutEscapingSlashes])
        return String(decoding: data, as: UTF8.self)
    }

    private func update(_ body: Operations.TaskUpdate.Input.Body.JsonPayload) async throws -> String {
        try await sent {
            _ = try await $0.taskUpdate(path: .init(slug: "acme", key: "UL", taskKey: "UL-1"), body: .json(body))
        }
    }

    @Test func anOptionalFieldIsAbsentNullOrItsValue() async throws {
        #expect(try await update(.init(version: 1)) == #"{"version":1}"#)
        #expect(try await update(.init(assigneeId: .null, version: 1)) == #"{"assigneeId":null,"version":1}"#)
        #expect(
            try await update(.init(assigneeId: .value(Self.id), version: 1))
                == #"{"assigneeId":"\#(Self.id)","version":1}"#)
        #expect(
            try await update(.init(blockedReason: .null, dueAt: .null, version: 1))
                == #"{"blockedReason":null,"dueAt":null,"version":1}"#)
    }

    @Test func aDateIsWrittenAsEverywhereElse() async throws {
        let due = Date(timeIntervalSince1970: 1_798_761_600)
        #expect(
            try await update(.init(dueAt: Nullable(due), version: 1))
                == #"{"dueAt":"2027-01-01T00:00:00Z","version":1}"#)
    }

    @Test func aRequiredFieldIsSentAsNull() async throws {
        let move = try await sent {
            _ = try await $0.taskMove(
                path: .init(slug: "acme", key: "UL", taskKey: "UL-1"),
                body: .json(.init(afterId: .null, beforeId: .null, toColumnId: Self.id, version: 1)))
        }
        #expect(move == #"{"afterId":null,"beforeId":null,"toColumnId":"\#(Self.id)","version":1}"#)

        let off = try await sent { _ = try await $0.workHoursSet(body: .json(.init(workHours: .null))) }
        #expect(off == #"{"workHours":null}"#)
    }

    @Test func anObjectIsSentAsNullOrWhole() async throws {
        func answer(_ base: Operations.StandupSubmitAnswer.Input.Body.JsonPayload.BasePayload?) async throws -> String {
            try await sent {
                _ = try await $0.standupSubmitAnswer(
                    path: .init(slug: "acme", key: "UL", localDate: "2027-01-01"),
                    body: .json(.init(answers: [], base: Nullable(base))))
            }
        }
        #expect(try await answer(nil) == #"{"answers":[],"base":null}"#)
        #expect(
            try await answer(.init(messageId: Self.id, version: 2))
                == #"{"answers":[],"base":{"messageId":"\#(Self.id)","version":2}}"#)
    }

    @Test func readsBackWhatItWrites() throws {
        let values: [Nullable<Int>] = [.null, .value(1), Nullable(nil), Nullable(2)]
        let json = try JSONEncoder().encode(values)
        #expect(String(decoding: json, as: UTF8.self) == "[null,1,null,2]")
        #expect(try JSONDecoder().decode([Nullable<Int>].self, from: json) == values)
    }
}
