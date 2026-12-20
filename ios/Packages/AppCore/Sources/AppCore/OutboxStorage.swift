import Foundation

/// An unsent message as the device keeps it (UL-809): what its request and its row need, no more.
public struct StoredMessage: Codable, Equatable, Sendable {
    /// A record of another version is neither shown nor deleted: the app that wrote it can read it
    /// again after a downgrade is undone. A sign-out deletes it with the rest.
    static let currentVersion = 1

    private(set) var version = Self.currentVersion
    let clientMsgId: String
    let channelId: String
    let authorId: String
    /// `StoredSession.key` of the sign-in that wrote it (UL-822); nil, read as "", from before.
    var signIn: String? = nil
    /// As the request sends it: mentions are already encoded.
    let body: String
    /// Also the order written: `Outbox` never gives two messages the same time.
    let createdAt: Date
    /// False: to be sent, or sent without the answer having been handled.
    let failed: Bool
    /// A failed one the app sends again by itself at this time (UL-822); nil: only the user does.
    var retryAt: Date? = nil
    /// The failed attempts in a row of its channel, with `retryAt`.
    var attempts: Int? = nil
    /// With `retryAt`: the time is the server's, which a Retry does not go before.
    var serverWait: Bool? = nil
}

/// Messages of one sign-in that must never be sent, whatever their records say (UL-822): removed by
/// the user, or in a channel taken away. Kept apart from the records, so a record that the device
/// could not delete still stays unsent.
public struct RevokedMessages: Codable, Equatable, Sendable {
    /// `StoredSession.key`: the marks of another sign-in mean nothing.
    let signIn: String
    let clientMsgIds: Set<String>
}

/// Where unsent messages are kept. Every call finishes before it returns: what comes next may rely
/// on it, and nothing can be written after a sign-out has wiped the rest.
public protocol OutboxStorage: Sendable {
    /// Every record that can be read. One that cannot never hides the others.
    func load() -> [StoredMessage]
    func save(_ message: StoredMessage) throws
    /// Succeeds also when there is no such record.
    func delete(_ clientMsgId: String) throws
    /// Nil when there are none; throws when they are there and cannot be read.
    func loadRevoked() throws -> RevokedMessages?
    func saveRevoked(_ revoked: RevokedMessages) throws
    /// Records and marks alike.
    func wipe() throws
}

/// One small JSON file per message, replaced atomically. Encrypted by the system until the first
/// unlock after a start, like the session in the Keychain: an answer may come while the device is
/// locked again. Never in a backup.
public struct OutboxFiles: OutboxStorage {
    private let directory: URL

    public init(directory: URL = .applicationSupportDirectory.appending(path: "outbox", directoryHint: .isDirectory)) {
        self.directory = directory
    }

    private func file(_ clientMsgId: String) -> URL {
        directory.appending(path: "\(clientMsgId).json", directoryHint: .notDirectory)
    }

    public func load() -> [StoredMessage] {
        let files = (try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)) ?? []
        return files.filter { $0.pathExtension == "json" }.compactMap { file in
            guard let data = try? Data(contentsOf: file),
                let message = try? JSONDecoder().decode(StoredMessage.self, from: data),
                message.version == StoredMessage.currentVersion,
                // Under another name it could never be deleted.
                message.clientMsgId == file.deletingPathExtension().lastPathComponent
            else { return nil }
            return message
        }
    }

    public func save(_ message: StoredMessage) throws {
        try write(JSONEncoder().encode(message), to: file(message.clientMsgId))
    }

    private func write(_ data: Data, to file: URL) throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        // Every time: the app can end between making the directory and marking it.
        var marked = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try marked.setResourceValues(values)
        try data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    public func delete(_ clientMsgId: String) throws {
        try remove(file(clientMsgId))
    }

    /// Not `.json`: `load` never reads it as a message.
    private var revokedFile: URL { directory.appending(path: "revoked.marks", directoryHint: .notDirectory) }

    public func loadRevoked() throws -> RevokedMessages? {
        let data: Data
        do {
            data = try Data(contentsOf: revokedFile)
        } catch CocoaError.fileReadNoSuchFile {
            return nil
        }
        return try JSONDecoder().decode(RevokedMessages.self, from: data)
    }

    public func saveRevoked(_ revoked: RevokedMessages) throws {
        try write(JSONEncoder().encode(revoked), to: revokedFile)
    }

    public func wipe() throws {
        try remove(directory)
    }

    private func remove(_ url: URL) throws {
        do {
            try FileManager.default.removeItem(at: url)
        } catch CocoaError.fileNoSuchFile {}
    }
}
