import Foundation
import Testing

/// What the screens of two-factor authentication (UL-716) must not lose. Read from the source, since the app
/// target has no tests.
struct TwoFactorScreensTests {
    private static let ios = (0..<5).reduce(URL(fileURLWithPath: #filePath)) { url, _ in url.deletingLastPathComponent() }
    private static let files = ["ReauthSheet", "SecurityView", "TwoFactorSetupView", "RecoveryCodesView"]

    private static func screen(_ name: String) throws -> String {
        try String(contentsOf: ios.appending(path: "App/Screens/\(name).swift"), encoding: .utf8)
    }

    @Test func bothSheetsAreCoveredInTheAppSwitcher() throws {
        #expect(try Self.screen("SecurityView").contains(".coveredInAppSwitcher()"))
        let reauth = try Self.screen("ReauthSheet")
        #expect(reauth.contains("        .coveredInAppSwitcher()\n"))
        #expect(reauth.contains("if scenePhase != .active {"))
    }

    @Test func theSheetAsksTheStoreWhetherASwipeMayCloseIt() throws {
        let screen = try Self.screen("SecurityView")
        #expect(screen.contains(".interactiveDismissDisabled(!state.sheetCanBeSwiped)"))
        // Only the buttons under the codes close them.
        #expect(screen.components(separatedBy: "closeCodes").count == 2)
        #expect(try Self.screen("RecoveryCodesView").contains(".disabled(!saved)"))
    }

    @Test func theKeyTheQrAndTheCodesAreHiddenWhileTheScreenIsCaptured() throws {
        #expect(try Self.screen("TwoFactorSetupView").components(separatedBy: ".hiddenWhileCaptured()").count == 3)
        #expect(try Self.screen("RecoveryCodesView").components(separatedBy: ".hiddenWhileCaptured()").count == 2)
    }

    /// The pasteboard is written in one place, by a press, for a time, and for this device only. Nothing is
    /// logged, stored with the scene or selectable, which would copy without the time.
    @Test func secretsGoNowhereByThemselves() throws {
        var writes = 0
        for file in Self.files {
            let screen = try Self.screen(file)
            writes += screen.components(separatedBy: "UIPasteboard").count - 1
            for way in ["print(", "Logger", "os_log", "SceneStorage", "AppStorage", "textSelection", "UserDefaults"] {
                #expect(!screen.contains(way), "\(file): \(way)")
            }
        }
        #expect(writes == 1)
        let setup = try Self.screen("TwoFactorSetupView")
        #expect(setup.contains("options: [.localOnly: true, .expirationDate: Date.now.addingTimeInterval(120)])"))
        for file in ["TwoFactorSettings", "Reauthentication", "QRCode"] {
            let source = try String(
                contentsOf: Self.ios.appending(path: "Packages/AppCore/Sources/AppCore/\(file).swift"), encoding: .utf8)
            for way in ["print(", "Logger", "os_log", "UserDefaults"] { #expect(!source.contains(way)) }
        }
    }

    /// A long key wraps in large type, and each code is a stop of its own for VoiceOver.
    @Test func theKeyWrapsAndTheCodesAreReadOneByOne() throws {
        let setup = try Self.screen("TwoFactorSetupView")
        #expect(setup.contains(".fixedSize(horizontal: false, vertical: true)"))
        #expect(!setup.contains("lineLimit") && !setup.contains("minimumScaleFactor"))
        let codes = try Self.screen("RecoveryCodesView")
        #expect(codes.contains(#".accessibilityLabel("Code \(index + 1): \(RecoveryCodes.spelled(code))")"#))
        #expect(codes.contains(".accessibilityElement(children: .contain)"))
    }

    /// Every text of the four screens is in the catalog in Russian.
    @Test func everyTextHasItsRussian() throws {
        let data = try Data(contentsOf: Self.ios.appending(path: "App/Localizable.xcstrings"))
        let catalog = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        let strings = try #require(catalog["strings"] as? [String: Any])
        var found = 0
        for file in Self.files {
            let code = try Self.screen(file).split(separator: "\n")
                .filter { !$0.trimmingCharacters(in: .whitespaces).hasPrefix("//") }.joined(separator: "\n")
            for match in code.matches(of: /"((?:[^"\\\n]|\\\([^\n]*?\)(?=[ :"]))+)"/) {
                let text = String(match.1)
                // Names of symbols and samples are not for translation.
                guard text.first?.isUppercase == true, !text.hasPrefix("Apple Passwords") else { continue }
                let key = text
                    .replacing(/\\\(RecoveryCodes[^\n]*\)$/, with: "%@")
                    .replacing(/\\\([^\n]*?\)(?=[ :]|$)/, with: "%lld")
                let entry = strings[key] as? [String: Any]
                let ru = (entry?["localizations"] as? [String: Any])?["ru"] as? [String: Any]
                #expect(((ru?["stringUnit"] as? [String: Any])?["value"] as? String)?.isEmpty == false, "\(file): \(key)")
                found += 1
            }
        }
        #expect(found > 80)
    }
}
