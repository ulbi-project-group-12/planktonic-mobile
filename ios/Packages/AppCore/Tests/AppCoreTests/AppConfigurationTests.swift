import Foundation
import Testing

@testable import AppCore

struct AppConfigurationTests {
    /// What Info.plist holds for each environment (Config/*.xcconfig).
    private func info(
        _ environment: String, domain: String = "", baseURL: String = "", version: String = "0.1.0"
    ) -> [String: Any] {
        [
            "AppEnvironment": environment,
            "AppDomain": domain,
            "APIBaseURL": baseURL,
            "CFBundleShortVersionString": version,
        ]
    }

    @Test func devTalksToTheLocalApi() throws {
        let configuration = try AppConfiguration(info: info("dev", baseURL: "http://localhost:3001"))
        #expect(configuration.environment == .dev)
        #expect(configuration.apiBaseURL.absoluteString == "http://localhost:3001")
        #expect(configuration.appVersion == AppVersion(major: 0, minor: 1, patch: 0))
    }

    @Test func stagingAndProdDeriveTheirHostFromTheDomain() throws {
        let staging = try AppConfiguration(info: info("staging", domain: "example.com"))
        #expect(staging.apiBaseURL.absoluteString == "https://staging.example.com")
        let prod = try AppConfiguration(info: info("prod", domain: "example.com"))
        #expect(prod.apiBaseURL.absoluteString == "https://app.example.com")
    }

    @Test func anExplicitAddressWins() throws {
        let configuration = try AppConfiguration(
            info: info("staging", domain: "example.com", baseURL: "https://api.test"))
        #expect(configuration.apiBaseURL.absoluteString == "https://api.test")
    }

    @Test func onlyDevTakesTheLaunchOverride() throws {
        let override = ["API_BASE_URL": "http://192.168.1.5:3001"]
        let dev = try AppConfiguration(
            info: info("dev", baseURL: "http://localhost:3001"), processEnvironment: override)
        #expect(dev.apiBaseURL.absoluteString == "http://192.168.1.5:3001")
        let prod = try AppConfiguration(
            info: info("prod", domain: "example.com"), processEnvironment: override)
        #expect(prod.apiBaseURL.absoluteString == "https://app.example.com")
    }

    @Test func aStoreBuildWithoutTheDomainFails() {
        #expect(throws: AppConfiguration.Failure.domainMissing(.prod)) {
            try AppConfiguration(info: info("prod"))
        }
        #expect(throws: AppConfiguration.Failure.domainMissing(.staging)) {
            try AppConfiguration(info: info("staging", domain: "  "))
        }
    }

    @Test func anUnknownEnvironmentFails() {
        #expect(throws: AppConfiguration.Failure.unknownEnvironment("")) {
            try AppConfiguration(info: [:])
        }
        #expect(throws: AppConfiguration.Failure.unknownEnvironment("production")) {
            try AppConfiguration(info: info("production", domain: "example.com"))
        }
    }

    @Test(arguments: ["localhost:3001", "ftp://example.com", "https://", "https://example.com/api",
                      "https://example.com?x=1", "https://staging."])
    func rejectsAnAddressThatIsNotAServerRoot(_ address: String) {
        #expect(throws: AppConfiguration.Failure.invalidBaseURL(address)) {
            try AppConfiguration(info: info("dev", baseURL: address))
        }
    }

    @Test func rejectsAVersionTheApiWouldRefuse() {
        #expect(throws: AppConfiguration.Failure.invalidVersion("1.0")) {
            try AppConfiguration(info: info("dev", baseURL: "http://localhost:3001", version: "1.0"))
        }
    }
}
