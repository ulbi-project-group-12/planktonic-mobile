import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import APIClient

/// Decodes the shared `/auth/me` fixtures (packages/contracts/fixtures) through the generated
/// client: a stub transport answers the request with the fixture, so the generated request
/// building, response matching and JSON decoding all run. The contracts package checks the same
/// fixtures against its zod schema, so the three sides cannot drift apart.
struct AuthMeDecodingTests {
    /// The fixtures directory, found from this file: SwiftPM resources cannot reach outside the
    /// package.
    private static let fixtures = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()  // this file
        .deletingLastPathComponent()  // APIClientTests
        .deletingLastPathComponent()  // Tests
        .deletingLastPathComponent()  // APIClient
        .deletingLastPathComponent()  // Packages
        .deletingLastPathComponent()  // ios
        .appendingPathComponent("packages/contracts/fixtures")

    private struct FixtureTransport: ClientTransport {
        let body: Data

        func send(
            _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
        ) async throws -> (HTTPResponse, HTTPBody?) {
            #expect(request.method == .get)
            #expect(request.path == "/api/auth/me")
            var response = HTTPResponse(status: .ok)
            response.headerFields[.contentType] = "application/json"
            return (response, HTTPBody(self.body))
        }
    }

    private func me(fixture name: String) async throws -> Operations.AuthMe.Output.Ok.Body.JsonPayload {
        try await me(body: Data(contentsOf: Self.fixtures.appendingPathComponent(name)))
    }

    private func me(body data: Data) async throws -> Operations.AuthMe.Output.Ok.Body.JsonPayload {
        let client = Client(
            serverURL: URL(string: "https://api.example.invalid")!,
            transport: FixtureTransport(body: data)
        )
        return try await client.authMe().ok.body.json
    }

    @Test func decodesASignedInUser() async throws {
        let me = try await me(fixture: "auth-me.json")
        #expect(me.id == "0b5c3f4e-8d2a-4f6b-9c1e-7a3d5e9f2b10")
        #expect(me.name == "Ada Lovelace")
        #expect(me.email == "ada@example.com")
        #expect(me.tz == "Europe/Moscow")
        #expect(me.locale == "ru")
        #expect(me.emailVerified)
    }

    @Test func decodesANullLocale() async throws {
        let me = try await me(fixture: "auth-me.locale-null.json")
        #expect(me.locale == nil)
        #expect(!me.emailVerified)
    }

    /// An installed app must keep reading the profile after the API adds a field (UL-777).
    @Test func ignoresAFieldAddedLater() async throws {
        let data = try Data(contentsOf: Self.fixtures.appendingPathComponent("auth-me.json"))
        var json = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        json["addedLater"] = ["nested": [1, 2]]

        let me = try await me(body: JSONSerialization.data(withJSONObject: json))

        #expect(me.name == "Ada Lovelace")
    }

    /// An installed app must keep reading the profile after the API adds a language (UL-778).
    @Test func readsALanguageAddedLater() async throws {
        let data = try Data(contentsOf: Self.fixtures.appendingPathComponent("auth-me.json"))
        var json = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        json["locale"] = "de"

        let me = try await me(body: JSONSerialization.data(withJSONObject: json))

        #expect(me.locale == "de")
        #expect(me.name == "Ada Lovelace")
    }

    /// The variants of a union are still told apart when each carries an unknown field.
    @Test func unionVariantsStayDistinctWithUnknownFields() throws {
        typealias Scope = Components.Schemas.AiScope
        func scope(_ fields: String) throws -> Scope {
            try JSONDecoder().decode(Scope.self, from: Data("{\"workspaceSlug\":\"team\",\"addedLater\":1,\(fields)}".utf8))
        }
        let id = "0b5c3f4e-8d2a-4f6b-9c1e-7a3d5e9f2b10"

        guard case .case1 = try scope(#""type":"WORKSPACE""#) else { throw Mismatch() }
        guard case .case2 = try scope(#""type":"PROJECT","projectKey":"UL""#) else { throw Mismatch() }
        guard case .case3 = try scope("\"type\":\"CHANNEL\",\"channelId\":\"\(id)\"") else { throw Mismatch() }
        guard case .case4 = try scope("\"type\":\"THREAD\",\"channelId\":\"\(id)\",\"rootMessageId\":\"\(id)\"")
        else { throw Mismatch() }
    }

    private struct Mismatch: Error {}
}
