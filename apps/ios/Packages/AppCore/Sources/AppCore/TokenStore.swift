import Foundation
import Security
import Synchronization

/// The pair a sign-in returns (UL-499). The server rotates the refresh token on every refresh: the
/// new pair replaces the old one at once, and the old refresh token must never be sent again (reuse
/// revokes the whole session).
public struct SessionTokens: Codable, Equatable, Sendable {
    public let accessToken: String
    public let refreshToken: String

    public init(accessToken: String, refreshToken: String) {
        self.accessToken = accessToken
        self.refreshToken = refreshToken
    }
}

/// Where the pair lives. Reads are synchronous and cheap (a cached value), so a middleware can read
/// the access token for every request.
public protocol TokenStore: AnyObject, Sendable {
    var tokens: SessionTokens? { get }
    /// Replaces the pair; nil signs out.
    func save(_ tokens: SessionTokens?)
}

/// For tests and previews: the pair in memory only.
public final class InMemoryTokenStore: TokenStore {
    private let state: Mutex<SessionTokens?>
    private let saves = Mutex<[SessionTokens?]>([])

    public init(_ tokens: SessionTokens? = nil) {
        state = Mutex(tokens)
    }

    public var tokens: SessionTokens? { state.withLock { $0 } }

    /// Every pair saved, in order: tests check that a rotated pair was stored once.
    public var history: [SessionTokens?] { saves.withLock { $0 } }

    public func save(_ tokens: SessionTokens?) {
        state.withLock { $0 = tokens }
        saves.withLock { $0.append(tokens) }
    }
}

/// The pair in the Keychain: one generic-password item, readable only on this device and only after
/// the first unlock since boot (background refresh still works, a backup never carries it). The value
/// is cached after the first read, so the Keychain is touched once per launch and on every change.
public final class KeychainTokenStore: TokenStore {
    private let service: String
    private let account = "session"
    private let cache = Mutex<SessionTokens??>(nil)

    /// [service] names the item; the app passes its bundle id, so dev, staging and prod builds
    /// installed side by side never share a session.
    public init(service: String) {
        self.service = service
    }

    public var tokens: SessionTokens? {
        cache.withLock { cached in
            if let cached { return cached }
            let loaded = read()
            cached = .some(loaded)
            return loaded
        }
    }

    public func save(_ tokens: SessionTokens?) {
        cache.withLock { cached in
            write(tokens)
            cached = .some(tokens)
        }
    }

    private var query: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecUseDataProtectionKeychain as String: true,
        ]
    }

    private func read() -> SessionTokens? {
        var request = query
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(request as CFDictionary, &result) == errSecSuccess,
            let data = result as? Data
        else { return nil }
        // An item this version cannot read (a format change) counts as signed out.
        return try? JSONDecoder().decode(SessionTokens.self, from: data)
    }

    private func write(_ tokens: SessionTokens?) {
        SecItemDelete(query as CFDictionary)
        guard let tokens, let data = try? JSONEncoder().encode(tokens) else { return }
        var item = query
        item[kSecValueData as String] = data
        item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(item as CFDictionary, nil)
    }
}
