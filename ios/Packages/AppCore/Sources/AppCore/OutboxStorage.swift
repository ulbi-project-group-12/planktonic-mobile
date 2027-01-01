import CryptoKit
import Foundation

/// An unsent message as the device keeps it (UL-809): what its request and its row need, no more.
public struct StoredMessage: Codable, Equatable, Sendable {
    /// A record of another version is neither shown nor deleted: the app that wrote it can read it
    /// again after a downgrade is undone. A sign-out deletes it with the rest.
    static let currentVersion = 1
    /// With files (UL-614). An app of before leaves such a record alone instead of sending the text
    /// without them.
    static let versionWithFiles = 2
    /// A reply in a thread (UL-1045). An app of before leaves such a record alone instead of sending the text into
    /// the channel.
    static let versionWithRoot = 3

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
    var failed: Bool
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
    /// From an ended sign-in, back with its author: when that one ended. If the channel is lost to them, the
    /// message is kept no longer than `Outbox.keptFor` from then on, whatever the search says.
    var keptSince: Date? = nil
    /// Uploaded already, in the order picked; nil without any. Only through `withFiles`.
    private(set) var attachments: [StoredAttachment]? = nil
    /// The server will never take the message with these files (`message.attachment_invalid`).
    private(set) var filesRefused: Bool? = nil
    /// Each `StoredDraft.id` that the draft this was made of may have on the device (UL-611): sent now, so it never
    /// shows in a composer again, also when the app ended before that draft was erased.
    var drafts: Set<String>? = nil
    /// The message whose thread this is a reply in; nil for a message of the channel. Only through `asReply`. A
    /// reply has none of the retry times, positions and files above.
    private(set) var rootId: String? = nil
    /// A reply that the server refused, or that could not be deleted: it goes only when it is itself retried, or
    /// never if [isFinal].
    var refused: Bool? = nil
    /// Its key is taken by another message: a retry would get the same refusal.
    var isFinal: Bool? = nil
    /// The slug of the channel's workspace (UL-1099): while that is refused, "not found" is no word about the channel.
    /// Nil when it was not known, and from before.
    var workspace: String? = nil
    /// The mentions in [body] by what the person picked: a text that goes with its channel is told without ids (UL-1105).
    var picks: [MentionPick]? = nil
    /// The server cannot have it: each request with it was refused, or there was none. Nil: it may. See `OutboxFiles.dropProof`.
    var isUnsent: Bool? = nil

    func asReply(to rootID: String) -> StoredMessage {
        var record = self
        record.version = Self.versionWithRoot
        record.rootId = rootID.lowercased()
        return record
    }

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
    var signIn: String
    var clientMsgIds: Set<String>
    /// Sign-ins that their person signed out of (UL-875): whatever was written in them goes, once it can be
    /// read. Only ones that can never be the current one again; nil without any.
    var signedOut: Set<String>? = nil
    /// Whose each sign-in was that may have written records here, by its key: a sign-out names all of the
    /// person's, also when a record cannot be read. Nil without any.
    var signIns: [String: String]? = nil

    static let none = RevokedMessages(signIn: "", clientMsgIds: [])
}

/// Where unsent messages are kept, of every person who has some on this device. Every call finishes
/// before it returns: what comes next may rely on it.
public protocol OutboxStorage: Sendable {
    /// Every record that can be read, and whether that is all of them. False: the system does not open some
    /// file or the folder now (a device not unlocked since its start), or a newer app wrote it.
    func scan() -> (records: [StoredMessage], complete: Bool)
    func save(_ message: StoredMessage) throws
    /// Succeeds also when there is no such record.
    func delete(_ clientMsgId: String) throws
    /// Nil when there are none; throws when they are there and cannot be read.
    func loadRevoked() throws -> RevokedMessages?
    func saveRevoked(_ revoked: RevokedMessages) throws
    /// Nil when there is none or it cannot be read: the server answers 429 again then.
    func loadLimit() -> SendLimit?
    func saveLimit(_ limit: SendLimit) throws
    /// Nil when there are none; throws when they are there and cannot be read.
    func loadLeaveNotes() throws -> StoredLeaveNotes?
    /// Nil: none are left.
    func saveLeaveNotes(_ notes: StoredLeaveNotes?) throws
    /// What the person lost with a channel (UL-1105). Nil when there is nothing; throws when it is there and cannot be read.
    func loadLost(of accountID: String) throws -> StoredLostTexts?
    /// Replaces what the same person had; without texts it is deleted.
    func saveLost(_ lost: StoredLostTexts) throws
    /// Everybody's that can be read, and whether that is all.
    func scanLost() -> (lost: [StoredLostTexts], complete: Bool)
    /// Nobody is signed in: removes what is no record (damaged and half-written files, the limit, the notes),
    /// and the marks once no record is left. A file that cannot be read stays.
    func tidy() throws
}

extension OutboxStorage {
    /// A storage without the limit and the notes (tests): they hold only while the app runs.
    public func loadLimit() -> SendLimit? { nil }
    public func saveLimit(_ limit: SendLimit) throws {}
    public func loadLeaveNotes() throws -> StoredLeaveNotes? { nil }
    public func saveLeaveNotes(_ notes: StoredLeaveNotes?) throws {}
    public func loadLost(of accountID: String) throws -> StoredLostTexts? { nil }
    public func saveLost(_ lost: StoredLostTexts) throws {}
    public func scanLost() -> (lost: [StoredLostTexts], complete: Bool) { ([], true) }
}

/// What the end of a session leaves (UL-875). A record names its author and its sign-in, so the end has
/// nothing to move, and the app may end at any point of it.
///
/// The one rule for deleting a record, whoever is signed in. It takes evidence about that record:
/// - its id is marked: deleted by its author, in a channel taken away, confirmed by the server, or there
///   when its author signed out; or it is owed a mark (`StoredLeaveNotes.owed`);
/// - it can be read and names a sign-in that its person signed out of (`RevokedMessages.signedOut`);
/// - it can be read and says that its sign-in ended 30 days ago (`Outbox.keptFor`).
/// No time says what a sign-out covers: a record of any later sign-in names another key, whatever the
/// clock says. Something that cannot be read (a record, the marks, the session in the Keychain) is no
/// evidence: the record stays, and the next start, sign-in or end of a session looks again.
extension OutboxStorage {
    func load() -> [StoredMessage] { scan().records }

    /// The person of [accountID], or of the sign-in [signIn] if nobody knows who it is, signs out: what
    /// they have written goes. Marked first, in one write: whatever ends the app or the session after that,
    /// nothing of it comes back. [known]: the messages in memory, whose records may not be readable now.
    /// For others that cannot be read the person's sign-ins are named, as far as each [isOver] for good:
    /// what is written after an interrupted sign-out is in the same sign-in, and must stay.
    func forget(signIn: String, accountID: String?, known: Set<String> = [], isOver: (String) -> Bool) {
        let (records, complete) = scan()
        let own = records.filter {
            accountID?.caseInsensitiveCompare($0.authorId).isSame ?? (($0.signIn ?? "") == signIn)
        }
        let ids = known.union(own.map(\.clientMsgId))
        defer { forgetLost(signIn: signIn, accountID: accountID, isOver: isOver) }
        guard !ids.isEmpty || !complete else { return }
        if let stored = try? marksToWriteOver() {
            let earlier = (stored.signIns ?? [:]).filter {
                accountID?.caseInsensitiveCompare($0.value).isSame ?? false
            }
            // Without a key (from before UL-822) it could be anybody's.
            let theirs = Set(earlier.keys).union(own.compactMap(\.signIn)).union([signIn])
            let over = theirs.filter { !$0.isEmpty && isOver($0) }
            var marks = stored
            marks.signIn = signIn
            marks.clientMsgIds.formUnion(ids)
            if !over.isEmpty { marks.signedOut = over.union(stored.signedOut ?? []) }
            if marks != stored { try? saveRevoked(marks) }
        }
        for id in ids { try? delete(id) }
    }

    /// The lost texts of the person go too. If the device does not let them go, their sign-ins are marked as above.
    private func forgetLost(signIn: String, accountID: String?, isOver: (String) -> Bool) {
        let (all, complete) = scanLost()
        var own = all.filter { lost in
            accountID.map { lost.accountId == $0.lowercased() } ?? lost.texts.contains { $0.signIn == signIn }
        }
        // Also what cannot be read.
        if !complete, own.isEmpty, let accountID { own = [StoredLostTexts(accountId: accountID.lowercased(), texts: [])] }
        var left: Set<String> = []
        for lost in own where (try? saveLost(StoredLostTexts(accountId: lost.accountId, texts: []))) == nil {
            left.formUnion(lost.texts.map(\.signIn) + [signIn])
        }
        guard !left.isEmpty, var marks = try? marksToWriteOver() else { return }
        // What cannot be read may be of an earlier sign-in of the person.
        if let accountID { left.formUnion((marks.signIns ?? [:]).filter { $0.value.caseInsensitiveCompare(accountID).isSame }.keys) }
        left = left.filter { !$0.isEmpty && isOver($0) }
        guard !left.isEmpty, !left.isSubset(of: marks.signedOut ?? []) else { return }
        marks.signedOut = left.union(marks.signedOut ?? [])
        try? saveRevoked(marks)
    }

    /// The server has the message after all, and its sign-in is over. Another one may have read the file: it hears the same.
    func dropLost(_ key: String, of accountID: String) {
        guard var lost = try? loadLost(of: accountID), lost.texts.contains(where: { $0.key == key }) else { return }
        lost.texts.removeAll { $0.key == key }
        try? saveLost(lost)
    }

    /// The server has refused the only tries of it, and its sign-in is over.
    func refuseLost(_ key: String, of accountID: String) {
        guard var lost = try? loadLost(of: accountID), let index = lost.texts.firstIndex(where: { $0.key == key && $0.mayBeSent })
        else { return }
        lost.texts[index].mayBeSent = false
        try? saveLost(lost)
    }

    /// The lost texts by the rule above: gone after 30 days, or once their person has signed out. Returns the sign-ins of the rest.
    private func settleLost(signIn: String?, signedOut: Set<String>, now: Date) -> (signIns: [String: String], complete: Bool) {
        let (all, complete) = scanLost()
        var signIns: [String: String] = [:]
        for var lost in all {
            let before = lost.texts
            lost.texts.removeAll {
                now.timeIntervalSince($0.lostAt) >= Outbox.keptFor || ($0.signIn != signIn && signedOut.contains($0.signIn))
            }
            let isStored = lost.texts == before || (try? saveLost(lost)) != nil
            for text in isStored ? lost.texts : before { signIns[text.signIn] = lost.accountId }
        }
        return (signIns, complete)
    }

    /// None also when they are damaged for good. Throws when they cannot be read now.
    private func marksToWriteOver() throws -> RevokedMessages {
        do { return try loadRevoked() ?? .none } catch is DecodingError { return .none }
    }

    /// Marks messages as never to send or show, beside the marks there are.
    func mark(_ clientMsgIds: Set<String>, signIn: String) throws {
        var marks = try loadRevoked() ?? .none
        guard !clientMsgIds.isSubset(of: marks.clientMsgIds) else { return }
        marks.signIn = signIn
        marks.clientMsgIds.formUnion(clientMsgIds)
        try saveRevoked(marks)
    }

    /// The message is done with: deleted, or else marked.
    func drop(_ clientMsgId: String, signIn: String) {
        do { try delete(clientMsgId) } catch { try? mark([clientMsgId], signIn: signIn) }
    }

    /// At every start, sign-in and end of a session: applies the rule above, and notes the time on records
    /// whose sign-in is over. [signIn]: the current one, nil when signed out; never when that is not
    /// known. [accountID]: its person, once known. Returns the records that are left, from one reading, so
    /// that none is shown that the rule has not seen, whether they are all that could still go out, and whether
    /// there are marks that cannot be read. They are not all when a record could not be read, or when only the
    /// leave notes still say that one of them must go (UL-945).
    @discardableResult
    func settle(
        signIn: String?, accountID: String? = nil, now: Date = .now
    ) -> (records: [StoredMessage], complete: Bool, marksUnreadable: Bool) {
        var stored: RevokedMessages?
        var marksUnreadable = false
        do {
            stored = try loadRevoked()
        } catch {
            // Damaged for good, they are replaced once nobody is signed in. Whatever is left then shows as
            // not sent, for its author to decide.
            marksUnreadable = true
            if signIn == nil, error is DecodingError {
                stored = RevokedMessages.none
                try? saveRevoked(.none)
            }
        }
        var marks = stored ?? .none
        let owed = (try? loadLeaveNotes())?.owed ?? []
        marks.clientMsgIds.formUnion(owed)
        // A mark goes only once its record is gone: deleted now, or not there at all. A reading does not
        // name the records it could not read.
        marks.clientMsgIds = marks.clientMsgIds.filter { (try? delete($0)) == nil }
        let (records, complete) = scan()
        var left: [StoredMessage] = []
        /// By the sign-in that a record still on the device names.
        var authors: [String: String] = [:]
        for var record in records {
            let key = record.signIn ?? ""
            let current = key == signIn
            let age = current ? nil : record.endedAt.map(now.timeIntervalSince)
            let signedOut = !current && marks.signedOut?.contains(key) == true
            let expired = age.map { $0 >= Outbox.keptFor } ?? false
            if marks.clientMsgIds.contains(record.clientMsgId) || signedOut || expired {
                // Out of sight even if it cannot be deleted now.
                if (try? delete(record.clientMsgId)) == nil {
                    authors[key] = record.authorId
                    // Decided, whatever the clock says next time.
                    if expired { marks.clientMsgIds.insert(record.clientMsgId) }
                }
                continue
            }
            authors[key] = record.authorId
            if current, record.endedAt != nil {
                record.endedAt = nil
                try? save(record)
            } else if !current, age.map({ $0 < 0 }) ?? true {
                // Also when the clock has been set back since.
                record.endedAt = now
                try? save(record)
            }
            left.append(record)
        }
        let lost = settleLost(signIn: signIn, signedOut: marks.signedOut ?? [], now: now)
        authors.merge(lost.signIns) { known, _ in known }
        if stored != nil || !marksUnreadable {
            if let signIn { marks.signIn = signIn }
            var signIns = (marks.signIns ?? [:]).merging(authors) { known, _ in known }
            if let signIn, let accountID { signIns[signIn] = accountID }
            if complete, lost.complete {
                // Of a sign-in without a record nothing more has to be known.
                signIns = signIns.filter { $0.key == signIn || authors[$0.key] != nil }
                marks.signedOut = marks.signedOut?.filter { authors[$0] != nil }
            }
            signIns[""] = nil
            marks.signIns = signIns.isEmpty ? nil : signIns
            if marks.signedOut?.isEmpty == true { marks.signedOut = nil }
            if marks != stored ?? .none { try? saveRevoked(marks) }
        }
        // Only the notes still say that a record must go: nobody may give them up.
        let open = marks.clientMsgIds.intersection(owed)
        let isOwing = !open.isEmpty && !open.isSubset(of: (try? loadRevoked())?.clientMsgIds ?? [])
        if signIn == nil, !isOwing { try? tidy() }
        return (left, complete && !isOwing, marksUnreadable)
    }
}

extension ComparisonResult {
    fileprivate var isSame: Bool { self == .orderedSame }
}

/// What the person wrote, in small files replaced atomically. Encrypted by the system until the first
/// unlock after a start, like the session in the Keychain: an answer may come while the device is
/// locked again. Never in a backup.
struct PrivateFolder: Sendable {
    let directory: URL

    func file(_ name: String) -> URL { directory.appending(path: name, directoryHint: .notDirectory) }

    func files() throws -> [URL] {
        do {
            return try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        } catch CocoaError.fileReadNoSuchFile {
            return []
        }
    }

    func write(_ data: Data, to file: URL) throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        // Every time: the app can end between making the directory and marking it.
        var marked = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try marked.setResourceValues(values)
        try data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    /// For a file's name.
    static func hash(_ text: String) -> String {
        SHA256.hash(data: Data(text.utf8)).prefix(16).map { String(format: "%02x", $0) }.joined()
    }

    /// Nil when there is no such file.
    func stored<Content: Decodable>(_ type: Content.Type, in file: URL) throws -> Content? {
        let data: Data
        do {
            data = try Data(contentsOf: file)
        } catch CocoaError.fileReadNoSuchFile {
            return nil
        }
        return try JSONDecoder().decode(type, from: data)
    }

    /// Decoded: the folder is in "Application Support".
    static func has(_ file: URL) -> Bool { FileManager.default.fileExists(atPath: file.path(percentEncoded: false)) }

    /// Succeeds also when it is not there.
    func remove(_ url: URL) throws {
        do {
            try FileManager.default.removeItem(at: url)
        } catch CocoaError.fileNoSuchFile {}
    }
}

/// One file per message.
public struct OutboxFiles: OutboxStorage {
    private let folder: PrivateFolder

    public init(directory: URL = .applicationSupportDirectory.appending(path: "outbox", directoryHint: .isDirectory)) {
        folder = PrivateFolder(directory: directory)
    }

    private func file(_ clientMsgId: String) -> URL {
        folder.file("\(clientMsgId).json")
    }

    private enum Content {
        case record(StoredMessage)
        /// The system does not open it now, or a newer app wrote it: whose it is is not known here.
        case unknown
        /// No record, or none that anybody could ever see.
        case damaged
    }

    private static func content(of file: URL) -> Content {
        struct Version: Decodable { let version: Int }
        guard file.pathExtension == "json" else { return .damaged }
        guard let data = try? Data(contentsOf: file) else { return .unknown }
        if let version = try? JSONDecoder().decode(Version.self, from: data).version,
            version > StoredMessage.versionWithRoot
        {
            return .unknown
        }
        guard let message = try? JSONDecoder().decode(StoredMessage.self, from: data),
            (StoredMessage.currentVersion...StoredMessage.versionWithRoot).contains(message.version),
            // Anything else could send a reply into the channel.
            (message.version == StoredMessage.versionWithRoot) == (message.rootId != nil), message.rootId != "",
            // Under another name it could never be deleted.
            message.clientMsgId == file.deletingPathExtension().lastPathComponent
        else { return .damaged }
        return .record(message)
    }

    public func scan() -> (records: [StoredMessage], complete: Bool) {
        guard let files = try? folder.files() else { return ([], false) }
        var records: [StoredMessage] = []
        var complete = true
        for file in files {
            switch Self.content(of: file) {
            case .record(var record):
                if record.isUnsent == true, !PrivateFolder.has(proof(record.clientMsgId)) { record.isUnsent = nil }
                records.append(record)
            case .unknown: complete = false
            case .damaged: break
            }
        }
        return (records, complete)
    }

    public func save(_ message: StoredMessage) throws {
        let id = message.clientMsgId
        if message.isUnsent != true { dropProof(id) }
        try folder.write(JSONEncoder().encode(message), to: file(id))
        if message.isUnsent == true { try? folder.write(Data(), to: proof(id)) }
    }

    public func delete(_ clientMsgId: String) throws {
        dropProof(clientMsgId)
        try folder.remove(file(clientMsgId))
    }

    /// `StoredMessage.isUnsent` holds only with this empty file beside the record. A full disk takes no new record before a Retry
    /// goes out, but lets this go: without it nobody is told "was not sent" (UL-1105).
    private static let proofExtension = "unsent"
    private func proof(_ clientMsgId: String) -> URL { folder.file("\(clientMsgId).\(Self.proofExtension)") }
    func dropProof(_ clientMsgId: String) { try? folder.remove(proof(clientMsgId)) }

    /// Not `.json`: `load` never reads it as a message.
    private var revokedFile: URL { folder.file("revoked.marks") }

    public func loadRevoked() throws -> RevokedMessages? { try folder.stored(RevokedMessages.self, in: revokedFile) }

    public func saveRevoked(_ revoked: RevokedMessages) throws {
        try folder.write(JSONEncoder().encode(revoked), to: revokedFile)
    }

    /// Not `.json` either.
    private var limitFile: URL { folder.file("limit.wait") }

    public func loadLimit() -> SendLimit? {
        guard let data = try? Data(contentsOf: limitFile) else { return nil }
        return try? JSONDecoder().decode(SendLimit.self, from: data)
    }

    public func saveLimit(_ limit: SendLimit) throws {
        try folder.write(JSONEncoder().encode(limit), to: limitFile)
    }

    /// Not `.json` either.
    private var notesFile: URL { folder.file("leaves.notes") }

    public func loadLeaveNotes() throws -> StoredLeaveNotes? {
        try folder.stored(StoredLeaveNotes.self, in: notesFile)
    }

    public func saveLeaveNotes(_ notes: StoredLeaveNotes?) throws {
        guard let notes else { return try folder.remove(notesFile) }
        try folder.write(JSONEncoder().encode(notes), to: notesFile)
    }

    /// Not `.json` either. One for each person: a sign-out only has to delete it.
    private static let lostExtension = "lost"
    private func lostFile(_ accountID: String) -> URL {
        folder.file("\(PrivateFolder.hash(accountID.lowercased())).\(Self.lostExtension)")
    }

    public func loadLost(of accountID: String) throws -> StoredLostTexts? {
        try folder.stored(StoredLostTexts.self, in: lostFile(accountID))
    }

    public func saveLost(_ lost: StoredLostTexts) throws {
        let file = lostFile(lost.accountId)
        if lost.texts.isEmpty { try folder.remove(file) } else { try folder.write(JSONEncoder().encode(lost), to: file) }
    }

    public func scanLost() -> (lost: [StoredLostTexts], complete: Bool) {
        guard let files = try? folder.files() else { return ([], false) }
        var (all, complete) = ([StoredLostTexts](), true)
        for file in files where file.pathExtension == Self.lostExtension {
            do {
                let lost: StoredLostTexts? = try folder.stored(StoredLostTexts.self, in: file)
                if let lost { all.append(lost) }
            } catch is DecodingError {
                // Nobody can ever see it.
                try? folder.remove(file)
            } catch { complete = false }
        }
        return (all, complete)
    }

    public func tidy() throws {
        var left = false
        var failure: (any Error)?
        for file in try folder.files() where file.lastPathComponent != revokedFile.lastPathComponent {
            // They wait for their person, as the records do.
            if file.pathExtension == Self.lostExtension {
                left = true
                continue
            }
            // It stays with its record.
            if file.pathExtension == Self.proofExtension,
                PrivateFolder.has(self.file(file.deletingPathExtension().lastPathComponent))
            { continue }
            guard case .damaged = Self.content(of: file) else {
                left = true
                continue
            }
            do { try folder.remove(file) } catch { (left, failure) = (true, error) }
        }
        // The marks are of use only while a record is there.
        if !left { try folder.remove(folder.directory) }
        if let failure { throw failure }
    }
}
