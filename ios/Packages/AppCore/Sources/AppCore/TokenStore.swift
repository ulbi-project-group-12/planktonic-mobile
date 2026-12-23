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

    /// The user the access token names (its `sub`), not verified; nil when it cannot be read.
    var userID: String? {
        struct Claims: Decodable { let sub: String }
        let parts = accessToken.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 3 else { return nil }
        var payload = parts[1].replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        payload += String(repeating: "=", count: (4 - payload.count % 4) % 4)
        return Data(base64Encoded: payload).flatMap { try? JSONDecoder().decode(Claims.self, from: $0).sub }
    }
}

/// The stored pair and the sign-in it came from. Rotation keeps `signIn` and `key`, a new sign-in
/// changes them, so a late answer can tell its own session from one that replaced it.
public struct StoredSession: Equatable, Sendable {
    public let tokens: SessionTokens
    public let signIn: Int
    /// Names the sign-in across launches: kept with the pair, so it ends exactly when the pair does
    /// (UL-822). Records of unsent messages carry it. Empty for a pair stored before UL-822.
    public let key: String
}

/// Where the pair lives. Reads are synchronous and cheap (a cached value), so a middleware can read
/// the access token for every request.
public protocol TokenStore: AnyObject, Sendable {
    /// The pair with its sign-in, read together; nil when signed out.
    var session: StoredSession? { get }
    /// There may be a session that cannot be read now (a device not unlocked since its start): `session` is
    /// nil then, which does not mean signed out.
    var isUnreadable: Bool { get }
    /// The sign-in [key] can never be the current one again, in no later start either.
    func isOver(_ key: String) -> Bool
    /// Starts a new sign-in with this pair; nil signs out.
    func save(_ tokens: SessionTokens?)
    /// The outcome of a refresh: replaces the pair within the same sign-in, or removes it with nil.
    /// Does nothing and returns false unless [refreshToken] is still the stored one.
    func rotate(from refreshToken: String, to tokens: SessionTokens?) -> Bool
}

extension TokenStore {
    public var tokens: SessionTokens? { session?.tokens }
    public var isUnreadable: Bool { false }
    public func isOver(_ key: String) -> Bool { session?.key != key }
}

/// The pair, the number of its sign-in, which only has to differ within one launch, and its key,
/// which differs between any two sign-ins.
private struct SessionSlot: Sendable {
    private(set) var tokens: SessionTokens?
    private var signIn = 0
    private(set) var key: String
    /// The stored item could not be read; until a new sign-in replaces it.
    private(set) var unreadable = false

    init(_ tokens: SessionTokens?, key: String, unreadable: Bool = false) {
        (self.tokens, self.key, self.unreadable) = (tokens, key, unreadable)
    }

    var session: StoredSession? { tokens.map { StoredSession(tokens: $0, signIn: signIn, key: key) } }

    mutating func start(_ tokens: SessionTokens?) {
        self.tokens = tokens
        signIn += 1
        key = UUID().uuidString
        unreadable = false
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

    /// [key]: of the sign-in [tokens] belong to, as a restart reads it back.
    public init(_ tokens: SessionTokens? = nil, key: String = "") {
        state = Mutex(SessionSlot(tokens, key: key))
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
    private let copy: @Sendable (CFDictionary, UnsafeMutablePointer<CFTypeRef?>) -> OSStatus
    /// nil until the first read.
    private let cache = Mutex<SessionSlot?>(nil)

    /// [service] names the item; the app passes its bundle id, so dev, staging and prod builds
    /// installed side by side never share a session.
    public convenience init(service: String) {
        self.init(service: service) { SecItemCopyMatching($0, $1) }
    }

    /// [copy]: `SecItemCopyMatching`, but in tests.
    init(
        service: String,
        copy: @escaping @Sendable (CFDictionary, UnsafeMutablePointer<CFTypeRef?>) -> OSStatus
    ) {
        (self.service, self.copy) = (service, copy)
    }

    public var session: StoredSession? { slot.session }
    public var isUnreadable: Bool { slot.unreadable }

    /// Read again: a change of the item may have failed, and the next start finds what is there.
    public func isOver(_ key: String) -> Bool {
        cache.withLock { cached in
            let stored = read()
            return !stored.unreadable && cached?.session?.key != key && stored.session?.key != key
        }
    }

    private var slot: SessionSlot {
        cache.withLock { cached in
            let slot = cached ?? read()
            cached = slot
            return slot
        }
    }

    public func save(_ tokens: SessionTokens?) {
        cache.withLock { cached in
            var slot = cached ?? SessionSlot(nil, key: "")
            slot.start(tokens)
            write(slot)
            cached = slot
        }
    }

    public func rotate(from refreshToken: String, to tokens: SessionTokens?) -> Bool {
        cache.withLock { cached in
            var slot = cached ?? read()
            let rotated = slot.rotate(from: refreshToken, to: tokens)
            if rotated { write(slot) }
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

    /// The pair and the key of its sign-in in one item, so neither outlives the other. An older app
    /// reads the pair and ignores the key.
    private struct Item: Codable {
        let accessToken: String
        let refreshToken: String
        /// Missing in an item written before UL-822.
        let signIn: String?
    }

    private func read() -> SessionSlot {
        var request = query
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = copy(request as CFDictionary, &result)
        guard status == errSecSuccess, let data = result as? Data,
            // An item this version cannot read (a format change) needs a new sign-in too.
            let item = try? JSONDecoder().decode(Item.self, from: data)
        else { return SessionSlot(nil, key: "", unreadable: status != errSecItemNotFound) }
        return SessionSlot(
            SessionTokens(accessToken: item.accessToken, refreshToken: item.refreshToken), key: item.signIn ?? "")
    }

    private func write(_ slot: SessionSlot) {
        SecItemDelete(query as CFDictionary)
        guard let tokens = slot.tokens,
            let data = try? JSONEncoder().encode(
                Item(accessToken: tokens.accessToken, refreshToken: tokens.refreshToken, signIn: slot.key))
        else { return }
        var item = query
        item[kSecValueData as String] = data
        item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(item as CFDictionary, nil)
    }
}
