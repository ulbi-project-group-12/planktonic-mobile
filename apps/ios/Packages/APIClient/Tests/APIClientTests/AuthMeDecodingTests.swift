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
        .deletingLastPathComponent()  // apps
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
        let data = try Data(contentsOf: Self.fixtures.appendingPathComponent(name))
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
        #expect(me.locale == .ru)
        #expect(me.emailVerified)
    }

    @Test func decodesANullLocale() async throws {
        let me = try await me(fixture: "auth-me.locale-null.json")
        #expect(me.locale == nil)
        #expect(!me.emailVerified)
    }
}
