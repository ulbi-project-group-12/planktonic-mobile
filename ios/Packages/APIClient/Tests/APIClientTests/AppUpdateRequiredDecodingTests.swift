import Foundation
import Testing

@testable import APIClient

/// Decodes the shared 426 fixture of the minimum app version (UL-493) with the generated type. Any
/// route can answer it, so the app decodes it in one place, by `code`; the contracts package checks
/// the same fixture against its zod schema.
struct AppUpdateRequiredDecodingTests {
    private static let fixture = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()  // this file
        .deletingLastPathComponent()  // APIClientTests
        .deletingLastPathComponent()  // Tests
        .deletingLastPathComponent()  // APIClient
        .deletingLastPathComponent()  // Packages
        .deletingLastPathComponent()  // ios
        .appendingPathComponent("packages/contracts/fixtures/app-update-required.json")

    @Test func decodesTheUpdateRequiredBody() throws {
        let data = try Data(contentsOf: Self.fixture)
        let body = try JSONDecoder().decode(Components.Schemas.AppUpdateRequiredResponse.self, from: data)
        #expect(body.statusCode == 426)
        #expect(body.code == Components.Schemas.ErrorCode.app_updateRequired.rawValue)
        #expect(body.platform == Components.Schemas.MobilePlatform.ios.rawValue)
        #expect(body.minVersion == "1.10.0")
        #expect(body.storeUrl == "https://apps.apple.com/app/id0000000000")
    }
}
