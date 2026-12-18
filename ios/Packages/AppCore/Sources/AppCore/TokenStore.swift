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

/// The stored pair and the sign-in it came from. Rotation keeps `signIn`, a new sign-in changes it,
/// so a late answer can tell its own session from one that replaced it.
public struct StoredSession: Equatable, Sendable {
    public let tokens: SessionTokens
    public let signIn: Int
}

/// Where the pair lives. Reads are synchronous and cheap (a cached value), so a middleware can read
/// the access token for every request.
public protocol TokenStore: AnyObject, Sendable {
    /// The pair with its sign-in, read together; nil when signed out.
    var session: StoredSession? { get }
    /// Starts a new sign-in with this pair; nil signs out.
    func save(_ tokens: SessionTokens?)
    /// The outcome of a refresh: replaces the pair within the same sign-in, or removes it with nil.
    /// Does nothing and returns false unless [refreshToken] is still the stored one.
    func rotate(from refreshToken: String, to tokens: SessionTokens?) -> Bool
}

extension TokenStore {
    public var tokens: SessionTokens? { session?.tokens }
}

/// The pair and the number of its sign-in; the number only has to differ within one launch.
private struct SessionSlot: Sendable {
    private(set) var tokens: SessionTokens?
    private var signIn = 0

    init(_ tokens: SessionTokens?) { self.tokens = tokens }

    var session: StoredSession? { tokens.map { StoredSession(tokens: $0, signIn: signIn) } }

    mutating func start(_ tokens: SessionTokens?) {
        self.tokens = tokens
        signIn += 1
    }

    mutating func rotate(from refreshToken: String, to tokens: SessionTokens?) -> Bool {
        guard self.tokens?.refreshToken == refreshToken else { return false }
        self.tokens = tokens
        return true
    }
}

/// For tests and previews: the pair in memory only.
public final class InMemoryTokenStore: TokenStore {
    private let state: Mutex<SessionSlot>
    private let saves = Mutex<[SessionTokens?]>([])

    public init(_ tokens: SessionTokens? = nil) {
        state = Mutex(SessionSlot(tokens))
    }

    public var session: StoredSession? { state.withLock { $0.session } }

    /// Every pair saved, in order: tests check that a rotated pair was stored once.
    public var history: [SessionTokens?] { saves.withLock { $0 } }

    public func save(_ tokens: SessionTokens?) {
        state.withLock { $0.start(tokens) }
        saves.withLock { $0.append(tokens) }
    }

    public func rotate(from refreshToken: String, to tokens: SessionTokens?) -> Bool {
        guard state.withLock({ $0.rotate(from: refreshToken, to: tokens) }) else { return false }
        saves.withLock { $0.append(tokens) }
        return true
    }
}

/// The pair in the Keychain: one generic-password item, readable only on this device and only after
/// the first unlock since boot (background refresh still works, a backup never carries it). The value
/// is cached after the first read, so the Keychain is touched once per launch and on every change.
public final class KeychainTokenStore: TokenStore {
    private let service: String
    private let account = "session"
    /// nil until the first read.
    private let cache = Mutex<SessionSlot?>(nil)

    /// [service] names the item; the app passes its bundle id, so dev, staging and prod builds
    /// installed side by side never share a session.
    public init(service: String) {
        self.service = service
    }

    public var session: StoredSession? {
        cache.withLock { cached in
            let slot = cached ?? SessionSlot(read())
            cached = slot
            return slot.session
        }
    }

    public func save(_ tokens: SessionTokens?) {
        cache.withLock { cached in
            var slot = cached ?? SessionSlot(nil)
            write(tokens)
            slot.start(tokens)
            cached = slot
        }
    }

    public func rotate(from refreshToken: String, to tokens: SessionTokens?) -> Bool {
        cache.withLock { cached in
            var slot = cached ?? SessionSlot(read())
            let rotated = slot.rotate(from: refreshToken, to: tokens)
            if rotated { write(tokens) }
            cached = slot
            return rotated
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
