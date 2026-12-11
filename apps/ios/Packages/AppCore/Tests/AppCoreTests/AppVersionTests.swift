import Testing

@testable import AppCore

struct AppVersionTests {
    @Test(arguments: ["0.1.0", "1.4.0", "1.10.0", "999999999.0.0"])
    func acceptsTheApiShape(_ string: String) {
        #expect(AppVersion(string)?.description == string)
    }

    /// The same rule as APP_VERSION_PATTERN in packages/contracts: a value the api would answer
    /// with 400 never leaves the app.
    @Test(arguments: [
        "", "1", "1.4", "1.4.0.1", "v1.4.0", "1.4.0-beta", "01.4.0", "1.04.0", "1..0", " 1.4.0",
        "1.4.0 ", "1000000000.0.0", "-1.4.0", "1.4.x", "١.٤.٠",
    ])
    func rejectsAnythingElse(_ string: String) {
        #expect(AppVersion(string) == nil)
    }

    @Test func comparesPartsAsNumbers() throws {
        let older = try #require(AppVersion("1.9.0"))
        let newer = try #require(AppVersion("1.10.0"))
        #expect(older < newer)
        #expect(try #require(AppVersion("2.0.0")) > newer)
        #expect(try #require(AppVersion("1.10.1")) > newer)
        #expect(try #require(AppVersion("1.10.0")) == newer)
    }
}
