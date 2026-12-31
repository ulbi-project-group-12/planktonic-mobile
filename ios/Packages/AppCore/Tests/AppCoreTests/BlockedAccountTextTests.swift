import Foundation
import Testing

/// What a blocked account reads at sign-in (UL-1101): the web's words. Read from the source, since
/// the app target has no tests.
struct BlockedAccountTextTests {
    private static let ios = (0..<5).reduce(URL(fileURLWithPath: #filePath)) { url, _ in url.deletingLastPathComponent() }
    private static let english = "This account is blocked. Contact support."

    @Test func theScreenSaysItInEnglish() throws {
        let screen = try String(contentsOf: Self.ios.appending(path: "App/Screens/AuthFlowView.swift"), encoding: .utf8)
        let shown = try #require(screen.range(of: "case .accountDeactivated:"))
        let line = screen[shown.upperBound...].split(separator: "\n").first?.trimmingCharacters(in: .whitespaces)
        #expect(line == "return \"\(Self.english)\"")
    }

    @Test func theCatalogHasItInRussian() throws {
        let data = try Data(contentsOf: Self.ios.appending(path: "App/Localizable.xcstrings"))
        let catalog = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        let strings = try #require(catalog["strings"] as? [String: Any])
        let entry = try #require(strings[Self.english] as? [String: Any])
        let localizations = try #require(entry["localizations"] as? [String: Any])
        let ru = try #require(localizations["ru"] as? [String: Any])
        let unit = try #require(ru["stringUnit"] as? [String: Any])
        #expect(unit["value"] as? String == "Аккаунт заблокирован. Напишите в поддержку.")
    }
}
