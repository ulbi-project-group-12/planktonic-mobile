import Foundation
import Testing

@testable import AppCore

/// `UserDefaults` that keep what is set in memory (not for `register` or `setPersistentDomain`).
/// A suite with a random name leaves a file in `~/Library/Preferences` on every run, also after
/// `removePersistentDomain`, and many thousands of them stop the settings service of the whole Mac.
final class InMemoryDefaults: UserDefaults, @unchecked Sendable {
    private let lock = NSLock()
    private var values: [String: Any] = [:]

    init() {
        // The standard search list. Nothing is read from it or written to it: see the overrides.
        super.init(suiteName: nil)!
    }

    override func object(forKey key: String) -> Any? { lock.withLock { values[key] } }
    override func set(_ value: Any?, forKey key: String) { lock.withLock { values[key] = value } }
    override func removeObject(forKey key: String) { lock.withLock { values[key] = nil } }

    // Foundation does not promise that these go through the three above.
    override func string(forKey key: String) -> String? { object(forKey: key) as? String }
    override func array(forKey key: String) -> [Any]? { object(forKey: key) as? [Any] }
    override func stringArray(forKey key: String) -> [String]? { object(forKey: key) as? [String] }
    override func dictionary(forKey key: String) -> [String: Any]? { object(forKey: key) as? [String: Any] }
    override func data(forKey key: String) -> Data? { object(forKey: key) as? Data }
    override func url(forKey key: String) -> URL? { object(forKey: key) as? URL }
    override func bool(forKey key: String) -> Bool { object(forKey: key) as? Bool ?? false }
    override func integer(forKey key: String) -> Int { object(forKey: key) as? Int ?? 0 }
    override func float(forKey key: String) -> Float { object(forKey: key) as? Float ?? 0 }
    override func double(forKey key: String) -> Double { object(forKey: key) as? Double ?? 0 }
    override func set(_ value: Bool, forKey key: String) { set(value as Any?, forKey: key) }
    override func set(_ value: Int, forKey key: String) { set(value as Any?, forKey: key) }
    override func set(_ value: Float, forKey key: String) { set(value as Any?, forKey: key) }
    override func set(_ value: Double, forKey key: String) { set(value as Any?, forKey: key) }
    override func set(_ url: URL?, forKey key: String) { set(url as Any?, forKey: key) }
}

struct InMemoryDefaultsTests {
    @Test func whatIsWrittenStaysInTheObject() {
        let key = "InMemoryDefaultsTests"
        let defaults = InMemoryDefaults()
        defaults.set("text", forKey: key)
        #expect(defaults.string(forKey: key) == "text")
        defaults.set(["ru"], forKey: key)
        #expect(defaults.stringArray(forKey: key) == ["ru"])
        defaults.set(true, forKey: key)
        #expect(defaults.bool(forKey: key))
        defaults.set(7, forKey: key)
        #expect(defaults.integer(forKey: key) == 7)

        #expect(InMemoryDefaults().object(forKey: key) == nil)
        #expect(UserDefaults.standard.object(forKey: key) == nil)

        defaults.removeObject(forKey: key)
        #expect(defaults.object(forKey: key) == nil)
    }

    /// Every store of a test gets its settings from the test: with the default ones it writes a file.
    @Test func noTestUsesSettingsOnTheDisk() throws {
        let folder = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        let files = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "swift" && $0.lastPathComponent != "InMemoryDefaults.swift" }
        #expect(files.count > 50)
        for file in files {
            let text = try String(contentsOf: file, encoding: .utf8)
            #expect(Self.settingsOnTheDisk(in: text) == [], "\(file.lastPathComponent)")
        }
    }

    @Test func theCheckKnowsEveryWayToTheDisk() {
        for bad in [
            #"UserDefaults(suiteName: "a")"#, #"UserDefaults.init(suiteName: "a")"#, "UserDefaults.standard",
            "let defaults: UserDefaults = .standard", "SessionStore(client: api)", "SessionStore.init(client: api)",
            "let store: SessionStore = .init(client: api, tokens: tokens())", "WorkspaceStore(client: api)",
            "WorkspaceStore\n    .init(client: api)", "ProfileLanguage.apply(.ru)",
        ] {
            #expect(!Self.settingsOnTheDisk(in: bad).isEmpty, "\(bad)")
        }
        for good in [
            "SessionStore(client: api(), defaults: InMemoryDefaults())",
            "SessionStore.init(client: api, defaults: defaults)",
            "let store: WorkspaceStore = .init(client: api, defaults: defaults)",
            "ProfileLanguage.apply(.ru, defaults: defaults)", "func make() -> SessionStore { shared }",
        ] {
            #expect(Self.settingsOnTheDisk(in: good) == [], "\(good)")
        }
    }

    /// What in a test's source would write settings to the disk.
    private static func settingsOnTheDisk(in text: String) -> [String] {
        var found = text.matches(of: /suiteName:|\.standard\b|UserDefaults\s*[.(]/).map { String($0.output) }
        let calls = /(?:SessionStore|WorkspaceStore)(?:\s*=)?(?:\s*\.init)?\(|ProfileLanguage\.apply\(/
        for call in text.matches(of: calls) {
            // The arguments, up to the end of the call's nested brackets.
            var depth = 1
            let arguments = text[call.range.upperBound...].prefix {
                depth += $0 == "(" ? 1 : $0 == ")" ? -1 : 0
                return depth > 0
            }
            if !arguments.contains("defaults:") { found.append("\(call.output)\(arguments))") }
        }
        return found
    }
}
