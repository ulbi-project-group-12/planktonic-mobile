import Foundation

/// An unsent message as the device keeps it (UL-809): what its request and its row need, no more.
public struct StoredMessage: Codable, Equatable, Sendable {
    /// A record of another version is neither shown nor deleted: the app that wrote it can read it
    /// again after a downgrade is undone. A sign-out deletes it with the rest.
    static let currentVersion = 1
    /// With files (UL-614). An app of before leaves such a record alone instead of sending the text
    /// without them.
    static let versionWithFiles = 2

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
    /// The failed attempts in a row of its channel's current run of retries; nil after a success or a
    /// Retry. Also on a message still "sending", so a restart cannot buy more tries.
    var attempts: Int? = nil
    /// With `retryAt`: the time is the server's, which a Retry does not go before. Read only from
    /// records of before UL-823, which took the whole `retryAt` for the server's; still written, for
    /// an app of before.
    var serverWait: Bool? = nil
    /// The server's own time for this channel, apart from the app's backoff (UL-823): neither a Retry
    /// nor a restart sends before it, also when the message is "sending" again. `SendLimit.channels`
    /// has it since UL-824, also without a message; here for an app of UL-823 and its records.
    var serverUntil: Date? = nil
    /// With a time above: when this was written, as in `SendLimit`. Nil from before UL-824.
    var savedAt: Date? = nil
    /// The channel had messages up to here when this was written, so the server's copy comes later (UL-875).
    /// Nil when nothing of the channel was known.
    var afterSeq: Int64? = nil
    /// The server ended the sign-in that wrote it, heard of at this time (UL-875): it waits for its author,
    /// unseen, for `Outbox.keptFor`. Nil again once the author has signed in.
    var endedAt: Date? = nil
    /// From an ended sign-in, back with its author, and perhaps stored by the server with the answer lost:
    /// `Outbox.findStored` looks for it among the messages after `afterSeq` and up to this time.
    var searchUntil: Date? = nil
    /// Uploaded already, in the order picked; nil without any. Only through `withFiles`.
    private(set) var attachments: [StoredAttachment]? = nil
    /// The server will never take the message with these files (`message.attachment_invalid`).
    private(set) var filesRefused: Bool? = nil

    /// The record of a message with [files]; unchanged without any.
    func withFiles(_ files: [FeedAttachment], refused: Bool) -> StoredMessage {
        guard !files.isEmpty else { return self }
        var record = self
        record.version = Self.versionWithFiles
        record.attachments = files.map(StoredAttachment.init)
        record.filesRefused = refused ? true : nil
        return record
    }

    var files: [FeedAttachment] { (attachments ?? []).map(\.file) }
}

/// A file of an unsent message: its id for the request, the rest for the row.
public struct StoredAttachment: Codable, Equatable, Sendable {
    let fileId: String
    let name: String
    let mime: String
    let size: Int
    let status: String

    init(_ file: FeedAttachment) {
        (fileId, name, mime, size, status) = (file.fileId, file.name, file.mime, file.size, file.status.rawValue)
    }

    var file: FeedAttachment {
        FeedAttachment(fileId: fileId, name: name, mime: mime, size: size, status: .init(rawValue: status))
    }
}

/// The server's send limit is per user: after a 429 no channel of the sign-in sends before
/// `until` (UL-823), and a channel not before its own time, which may be later (UL-824). Kept apart
/// from the records, since the message that met it may be gone.
public struct SendLimit: Codable, Equatable, Sendable {
    /// `StoredSession.key`: the limit of another sign-in means nothing.
    let signIn: String
    /// In the past when only `channels` say anything.
    let until: Date
    /// By channel id; nil in a file of before UL-824.
    var channels: [String: Date]? = nil
    /// When this was written: no more than `until - savedAt` was left then, so a clock set back since
    /// cannot make a wait longer. Nil in a file of before UL-824.
    var savedAt: Date? = nil
}

/// Messages that must never be sent or shown, whatever their records say (UL-822): removed by the
/// user, by their sign-out, or in a channel taken away. Kept apart from the records, so a record that
/// the device could not delete still stays unsent. They hold whoever is signed in (UL-875).
public struct RevokedMessages: Codable, Equatable, Sendable {
    /// `StoredSession.key` of the last sign-in that wrote here: an app of before UL-875 asks for it.
    let signIn: String
    let clientMsgIds: Set<String>
}

/// Where unsent messages are kept, of every person who has some on this device. Every call finishes
/// before it returns: what comes next may rely on it.
public protocol OutboxStorage: Sendable {
    /// Every record that can be read. One that cannot never hides the others.
    func load() -> [StoredMessage]
    func save(_ message: StoredMessage) throws
    /// Succeeds also when there is no such record.
    func delete(_ clientMsgId: String) throws
    /// Nil when there are none; throws when they are there and cannot be read.
    func loadRevoked() throws -> RevokedMessages?
    func saveRevoked(_ revoked: RevokedMessages) throws
    /// Nil when there is none or it cannot be read: the server answers 429 again then.
    func loadLimit() -> SendLimit?
    func saveLimit(_ limit: SendLimit) throws
    /// Nobody is signed in: removes everything but the records that can be read, and their marks. A
    /// file the system does not open now (a device not unlocked since its start) stays as well, unless
    /// [locked].
    func tidy(locked: Bool) throws
}

extension OutboxStorage {
    /// A storage without the limit (tests): it holds only while the app runs.
    public func loadLimit() -> SendLimit? { nil }
    public func saveLimit(_ limit: SendLimit) throws {}
}

/// UL-875: whose a record is and whether it still counts is read from the record, so the end of a
/// session has nothing to move, and the app may end at any point of it.
extension OutboxStorage {
    /// [accountID] signs out: their messages go, those of the sign-in [signIn] and any that waited for
    /// them. First as marks, in one write: whatever ends the app or the session after that, none comes
    /// back. [known]: messages in memory, whose records may not be readable now.
    func forget(signIn: String, accountID: String?, known: Set<String> = []) {
        let own = load().filter {
            ($0.signIn ?? "") == signIn || accountID?.caseInsensitiveCompare($0.authorId) == .orderedSame
        }
        let ids = known.union(own.map(\.clientMsgId))
        guard !ids.isEmpty else { return }
        // Marks that cannot be read are not written over: the deletion has to do.
        if let marks = try? loadRevoked()?.clientMsgIds ?? [], !ids.isSubset(of: marks) {
            try? saveRevoked(RevokedMessages(signIn: signIn, clientMsgIds: marks.union(ids)))
        }
        for id in ids { try? delete(id) }
    }

    /// At every start, sign-in and end of a session. Deletes what is marked, and what has waited too long
    /// for its author; notes the time on records whose sign-in is over. [signIn]: the current one, nil
    /// when signed out. Returns the marks still needed, and whether there are some that cannot be read.
    @discardableResult
    func settle(signIn: String?, now: Date = .now, locked: Bool = false) -> (revoked: Set<String>, unreadable: Bool) {
        var marks: RevokedMessages?
        var unreadable = false
        do {
            marks = try loadRevoked()
        } catch {
            unreadable = true
            // Damaged for good. Whatever is left now shows as not sent, for its author to decide.
            if signIn == nil, error is DecodingError {
                try? saveRevoked(RevokedMessages(signIn: "", clientMsgIds: []))
            }
        }
        // A mark goes only once its record is gone: deleted now, or not there at all. `load` does not
        // name the records it could not read.
        var kept: Set<String> = []
        for id in marks?.clientMsgIds ?? [] {
            do { try delete(id) } catch { kept.insert(id) }
        }
        if let marks {
            let left = RevokedMessages(signIn: signIn ?? marks.signIn, clientMsgIds: kept)
            if left != marks { try? saveRevoked(left) }
        }
        for var record in load() where !kept.contains(record.clientMsgId) {
            if (record.signIn ?? "") == signIn {
                // The app could not read the session at some start, and took it for ended.
                guard record.endedAt != nil else { continue }
                record.endedAt = nil
                try? save(record)
            } else if let endedAt = record.endedAt, endedAt <= now {
                if now.timeIntervalSince(endedAt) >= Outbox.keptFor { try? delete(record.clientMsgId) }
            } else {
                // Also when the clock has been set back since.
                record.endedAt = now
                try? save(record)
            }
        }
        if signIn == nil { try? tidy(locked: locked) }
        return (kept, unreadable)
    }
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
        return files.compactMap { file in (try? Data(contentsOf: file)).flatMap { Self.message($0, in: file) } }
    }

    /// Nil for a damaged record, one of another version, and any other file.
    private static func message(_ data: Data, in file: URL) -> StoredMessage? {
        guard file.pathExtension == "json",
            let message = try? JSONDecoder().decode(StoredMessage.self, from: data),
            [StoredMessage.currentVersion, StoredMessage.versionWithFiles].contains(message.version),
            // Under another name it could never be deleted.
            message.clientMsgId == file.deletingPathExtension().lastPathComponent
        else { return nil }
        return message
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

    /// Not `.json` either.
    private var limitFile: URL { directory.appending(path: "limit.wait", directoryHint: .notDirectory) }

    public func loadLimit() -> SendLimit? {
        guard let data = try? Data(contentsOf: limitFile) else { return nil }
        return try? JSONDecoder().decode(SendLimit.self, from: data)
    }

    public func saveLimit(_ limit: SendLimit) throws {
        try write(JSONEncoder().encode(limit), to: limitFile)
    }

    public func tidy(locked: Bool) throws {
        let files: [URL]
        do {
            files = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        } catch CocoaError.fileReadNoSuchFile {
            return
        }
        var left = false
        var failure: (any Error)?
        for file in files where file.lastPathComponent != revokedFile.lastPathComponent {
            if file.pathExtension == "json" {
                let data = try? Data(contentsOf: file)
                if data.map({ Self.message($0, in: file) != nil }) ?? !locked {
                    left = true
                    continue
                }
            }
            do { try remove(file) } catch { (left, failure) = (true, error) }
        }
        // The marks are of use only while a record is there.
        if !left { try remove(directory) }
        if let failure { throw failure }
    }

    private func remove(_ url: URL) throws {
        do {
            try FileManager.default.removeItem(at: url)
        } catch CocoaError.fileNoSuchFile {}
    }
}
