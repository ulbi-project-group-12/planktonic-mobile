import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import APIClient

/// A variant the API adds to a union later must not fail the whole response in an installed app
/// (UL-798): scripts/gen-mobile.mjs gives every generated `oneOf` the case `unknown`. The known
/// variants still read as before, and an unknown one keeps its JSON object.
struct UnknownUnionVariantTests {
    private static let id = "0b5c3f4e-8d2a-4f6b-9c1e-7a3d5e9f2b10"
    private static let threadId = "01937f6e-5c2a-7b3d-8e4f-5a6b7c8d9e0f"

    /// The case a decoded union landed in, e.g. `case2` or `unknown`.
    private func label(_ value: some Any) -> String? {
        Mirror(reflecting: value).children.first?.label
    }

    private func decode<T: Decodable>(_ type: T.Type, _ json: String) throws -> T {
        try JSONDecoder().decode(T.self, from: Data(json.utf8))
    }

    @Test func aCitationListKeepsItsOtherItems() throws {
        let id = Self.id
        let citations = try decode(
            [Components.Schemas.AiCitation].self,
            """
            [
              {"n":1,"sourceType":"MESSAGE","sourceId":"\(id)","state":"AVAILABLE","url":"/m/1","text":"Hi"},
              {"n":2,"sourceType":"MESSAGE","sourceId":"\(id)","state":"REDACTED","reason":"legal"},
              {"n":3,"sourceType":"MESSAGE","sourceId":"\(id)","state":"DELETED"},
              {"n":4,"sourceType":"TASK","sourceId":"\(id)","state":"NO_ACCESS"}
            ]
            """
        )

        #expect(citations.map(label) == ["case1", "unknown", "case2", "case3"])
        guard case let .case1(available) = citations[0] else { throw Mismatch() }
        #expect(available.text == "Hi")
    }

    @Test func anUnknownScopeIsKept() throws {
        let scopes = try decode(
            [Components.Schemas.AiScope].self,
            """
            [
              {"type":"WORKSPACE","workspaceSlug":"team"},
              {"type":"PROJECT","workspaceSlug":"team","projectKey":"UL"},
              {"type":"CHANNEL","workspaceSlug":"team","channelId":"\(Self.id)"},
              {"type":"THREAD","workspaceSlug":"team","channelId":"\(Self.id)","rootMessageId":"\(Self.id)"},
              {"type":"FOLDER","workspaceSlug":"team","folderId":"f1"}
            ]
            """
        )

        #expect(scopes.map(label) == ["case1", "case2", "case3", "case4", "unknown"])
    }

    @Test func aSignedFileListKeepsItsOtherItems() throws {
        typealias File = Operations.FilesSign.Output.Ok.Body.JsonPayload.FilesPayloadPayload
        let files = try decode(
            [File].self,
            """
            [
              {"id":"\(Self.id)","status":"signed","url":"https://cdn.example/a","thumbUrl":null,"previewUrl":null},
              {"id":"\(Self.id)","status":"scanning","retryAfter":5},
              {"id":"\(Self.id)","status":"unavailable"}
            ]
            """
        )

        #expect(files.map(label) == ["case1", "unknown", "case2"])
    }

    /// The whole `POST /files/sign` response, through the generated client and its date decoding.
    @Test func theSignResponseReadsWithAnUnknownFile() async throws {
        let body = """
            {"expiresAt":"2026-12-20T12:00:00Z","files":[
              {"id":"\(Self.id)","status":"signed","url":"https://cdn.example/a","thumbUrl":null,"previewUrl":null},
              {"id":"\(Self.id)","status":"scanning"}
            ]}
            """
        let client = Client(
            serverURL: URL(string: "https://api.example.invalid")!,
            transport: StubTransport(path: "/api/files/sign", body: Data(body.utf8))
        )

        let signed = try await client.filesSign(body: .json(.init(ids: [Self.id]))).ok.body.json

        #expect(signed.files.map(label) == ["case1", "unknown"])
    }

    /// Every response that carries a task's `thread`: the same union, generated once per answer.
    @Test func everyTaskThreadReadsAnUnknownVariant() throws {
        try checkThread(Operations.TaskList.Output.Ok.Body.JsonPayloadPayload.ThreadPayload.self)
        try checkThread(Operations.TaskCreate.Output.Created.Body.JsonPayload.ThreadPayload.self)
        try checkThread(Operations.TaskGetByKey.Output.Ok.Body.JsonPayload.ThreadPayload.self)
        try checkThread(Operations.TaskUpdate.Output.Ok.Body.JsonPayload.ThreadPayload.self)
        try checkThread(Operations.TaskUpdate.Output.Conflict.Body.JsonPayload.TaskPayload.ThreadPayload.self)
        try checkThread(Operations.TaskMove.Output.Ok.Body.JsonPayload.ThreadPayload.self)
        try checkThread(Operations.TaskMove.Output.Conflict.Body.JsonPayload.TaskPayload.ThreadPayload.self)
    }

    private func checkThread<T: Decodable>(_ type: T.Type) throws {
        let threads = try decode(
            [T].self,
            """
            [
              {"readable":true,"rootId":"\(Self.threadId)","channelId":"\(Self.threadId)"},
              {"readable":false},
              {"archivedAt":"2026-12-20T12:00:00Z"},
              {"readable":true},
              {"readable":false,"rootId":"\(Self.threadId)","channelId":"\(Self.threadId)"}
            ]
            """
        )
        #expect(threads.map(label) == ["case1", "case2", "unknown", "unknown", "case2"], "\(T.self)")
    }

    /// `readable` picks the variant (UL-826): a readable thread without its ids is unknown, never
    /// "no access".
    @Test func aReadableThreadWithoutItsIdsReadsAsUnknown() throws {
        let thread = try decode(
            Operations.TaskGetByKey.Output.Ok.Body.JsonPayload.ThreadPayload.self,
            #"{"readable":true}"#
        )
        #expect(label(thread) == "unknown")
    }

    /// Each variant refuses the other's `readable` by itself, so their order does not matter.
    @Test func aThreadVariantRefusesTheOtherAccess() throws {
        typealias Thread = Operations.TaskGetByKey.Output.Ok.Body.JsonPayload.ThreadPayload
        let ids = #""rootId":"\#(Self.threadId)","channelId":"\#(Self.threadId)""#

        #expect(try decode(Thread.Case1Payload.self, #"{"readable":true,\#(ids)}"#).readable)
        #expect(try !decode(Thread.Case2Payload.self, #"{"readable":false}"#).readable)
        #expect(throws: DecodingError.self) {
            try decode(Thread.Case1Payload.self, #"{"readable":false,\#(ids)}"#)
        }
        #expect(throws: DecodingError.self) {
            try decode(Thread.Case2Payload.self, #"{"readable":true,\#(ids)}"#)
        }
    }

    /// The unknown case writes back the object it read.
    @Test func anUnknownVariantEncodesItsObject() throws {
        let json = #"{"n":2,"reason":"legal","state":"REDACTED"}"#
        let citation = try decode(Components.Schemas.AiCitation.self, json)
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys

        #expect(String(decoding: try encoder.encode(citation), as: UTF8.self) == json)
    }

    /// Only an object can be a variant added later: anything else still fails.
    @Test func aValueThatIsNoObjectStillFails() {
        #expect(throws: DecodingError.self) {
            try decode(Components.Schemas.AiCitation.self, #""citation""#)
        }
        #expect(throws: DecodingError.self) {
            try decode(Components.Schemas.AiScope.self, "[1]")
        }
    }

    private struct StubTransport: ClientTransport {
        let path: String
        let body: Data

        func send(
            _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
        ) async throws -> (HTTPResponse, HTTPBody?) {
            #expect(request.path == self.path)
            var response = HTTPResponse(status: .ok)
            response.headerFields[.contentType] = "application/json"
            return (response, HTTPBody(self.body))
        }
    }

    private struct Mismatch: Error {}
}
