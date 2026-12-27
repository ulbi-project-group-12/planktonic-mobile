import CryptoKit
import Foundation

/// Where a draft is written: the composer of a channel, or the reply field of one of its threads.
public struct DraftPlace: Hashable, Sendable {
    let channelID: String
    let rootID: String?

    init(channelID: String, rootID: String? = nil) {
        (self.channelID, self.rootID) = (channelID.lowercased(), rootID?.lowercased())
    }
}

/// A draft as the device keeps it (UL-611). Open edits and attached files are not in it.
public struct StoredDraft: Codable, Equatable, Sendable {
    /// A record of a later version is left alone.
    static let currentVersion = 1

    private(set) var version = Self.currentVersion
    /// Names this text from its first letter until it is sent or emptied: what is written next is another one.
    let id: String
    let authorId: String
    let channelId: String
    /// Of a thread's reply field.
    let rootId: String?
    /// `StoredSession.key` of the sign-in that wrote it.
    var signIn: String
    let text: String
    let picks: [MentionPick]
    /// The server ended that sign-in, heard of at this time: as in `StoredMessage`.
    var endedAt: Date? = nil

    init(id: String, authorID: String, place: DraftPlace, signIn: String, text: String, picks: [MentionPick]) {
        (self.id, authorId, channelId, rootId) = (id, authorID.lowercased(), place.channelID, place.rootID)
        (self.signIn, self.text, self.picks) = (signIn, text, picks)
    }

    var place: DraftPlace { DraftPlace(channelID: channelId, rootID: rootId) }
    var isBlank: Bool { text.allSatisfy(\.isWhitespace) }
}

/// Drafts that must never be shown again, whatever their records say: for a record that could not be deleted.
public struct DraftMarks: Codable, Equatable, Sendable {
    var ids: Set<String> = []
    /// Sign-ins that their person signed out of, never the current one: for records that could not be read.
    var signedOut: Set<String> = []
}

/// Where drafts are kept, of every person who has some on this device. Every call finishes before it returns.
public protocol DraftStorage: Sendable {
    /// Every record that can be read, and whether that is all of them.
    func scan() -> (records: [StoredDraft], complete: Bool)
    /// Replaces what the same person had in the same place.
    func save(_ draft: StoredDraft) throws
    /// Whatever the person of [draft] has in its place. Succeeds also when there is nothing.
    func delete(_ draft: StoredDraft) throws
    /// Everything of one person, or of theirs in [channelID], also what cannot be read.
    func deleteAll(of accountID: String, in channelID: String?) throws
    /// Whether the person has a draft in [channelID] that is not in one of [known], readable or not.
    func hasMore(than known: Set<DraftPlace>, of accountID: String, in channelID: String) throws -> Bool
    /// Nil when there are none; throws when they are there and cannot be read.
    func loadMarks() throws -> DraftMarks?
    /// Nil: none are left.
    func saveMarks(_ marks: DraftMarks?) throws
}

/// The rules are those of the unsent messages (`OutboxStorage`): a record is deleted for a mark, for its person's
/// sign-out, or 30 days after the server ended its sign-in, whoever is signed in. One that cannot be read stays.
extension DraftStorage {
    /// Deleted, or else written over with nothing. False: the device did neither.
    func erase(_ draft: StoredDraft) -> Bool {
        if (try? delete(draft)) != nil { return true }
        let nothing = StoredDraft(
            id: "", authorID: draft.authorId, place: draft.place, signIn: draft.signIn, text: "", picks: [])
        return (try? save(nothing)) != nil
    }

    /// Marks that are damaged for good say nothing any more. Throws when they cannot be read now.
    private func readMarks() throws -> DraftMarks {
        do { return try loadMarks() ?? DraftMarks() } catch is DecodingError { return DraftMarks() }
    }

    func mark(_ ids: Set<String>) throws {
        guard !ids.isEmpty else { return }
        var marks = try readMarks()
        marks.ids.formUnion(ids)
        try saveMarks(marks)
    }

    /// At every start, sign-in and end of a session. [signIn]: the current one, nil when signed out; never when
    /// that is not known. Returns what may be shown to its author, and whether that is all there is. While the
    /// marks cannot be read that is nothing: a sent text could be among the rest.
    @discardableResult
    func settle(signIn: String?, now: Date = .now) -> (records: [StoredDraft], complete: Bool) {
        guard let marks = try? readMarks() else { return ([], false) }
        let (records, complete) = scan()
        var (left, stuck) = ([StoredDraft](), Set<String>())
        for var record in records {
            let isCurrent = record.signIn == signIn
            let age = isCurrent ? nil : record.endedAt.map(now.timeIntervalSince)
            let isOver =
                marks.ids.contains(record.id) || (!isCurrent && marks.signedOut.contains(record.signIn))
                || age.map { $0 >= Outbox.keptFor } ?? false
            if record.isBlank || isOver {
                if !erase(record), !record.isBlank { stuck.insert(record.id) }
                continue
            }
            if isCurrent, record.endedAt != nil {
                record.endedAt = nil
                try? save(record)
            } else if !isCurrent, age.map({ $0 < 0 }) ?? true {
                // Also when the clock has been set back since.
                record.endedAt = now
                try? save(record)
            }
            left.append(record)
        }
        // A mark goes once its record is gone, which only a full reading shows.
        let next =
            complete ? DraftMarks(ids: stuck) : DraftMarks(ids: marks.ids.union(stuck), signedOut: marks.signedOut)
        if next != marks { try? saveMarks(next == DraftMarks() ? nil : next) }
        return (left, complete)
    }

    /// The person signs out: as `OutboxStorage.forget`. Marked first, so that nothing comes back whatever ends the app.
    func forget(signIn: String, accountID: String?, known: Set<String>, isOver: (String) -> Bool) {
        let (records, complete) = scan()
        let own = records.filter { $0.authorId == accountID?.lowercased() || (accountID == nil && $0.signIn == signIn) }
        let ids = known.union(own.map(\.id))
        guard !ids.isEmpty || !complete else { return }
        if var marks = try? readMarks() {
            marks.ids.formUnion(ids)
            marks.signedOut.formUnion(Set(own.map(\.signIn)).union([signIn]).filter { !$0.isEmpty && isOver($0) })
            try? saveMarks(marks)
        }
        for record in own { _ = erase(record) }
        if let accountID { try? deleteAll(of: accountID, in: nil) }
    }
}

/// One small JSON file per draft, protected like the unsent messages (`PrivateFolder`). Its name says whose it is
/// and in which channel without being read, and only as hashes.
public struct DraftFiles: DraftStorage {
    private let folder: PrivateFolder

    public init(directory: URL = .applicationSupportDirectory.appending(path: "drafts", directoryHint: .isDirectory)) {
        folder = PrivateFolder(directory: directory)
    }

    private static func hash(_ text: String) -> String {
        SHA256.hash(data: Data(text.utf8)).prefix(16).map { String(format: "%02x", $0) }.joined()
    }

    /// What the names of the person's files begin with, or of those in [channelID].
    private static func prefix(_ accountID: String, _ channelID: String?) -> String {
        "\(hash(accountID.lowercased()))-" + (channelID.map { "\(hash($0.lowercased()))-" } ?? "")
    }

    private static func name(_ accountID: String, _ place: DraftPlace) -> String {
        "\(prefix(accountID, place.channelID))\(hash(place.rootID ?? "")).json"
    }

    private func file(_ draft: StoredDraft) -> URL { folder.file(Self.name(draft.authorId, draft.place)) }

    public func scan() -> (records: [StoredDraft], complete: Bool) {
        struct Version: Decodable { let version: Int }
        guard let files = try? folder.files() else { return ([], false) }
        var (records, complete) = ([StoredDraft](), true)
        for file in files where file.pathExtension == "json" {
            guard let data = try? Data(contentsOf: file) else {
                complete = false
                continue
            }
            if let draft = try? JSONDecoder().decode(StoredDraft.self, from: data),
                draft.version == StoredDraft.currentVersion
            {
                // Under another name it could never be deleted.
                if self.file(draft).lastPathComponent == file.lastPathComponent { records.append(draft) }
            } else if let version = try? JSONDecoder().decode(Version.self, from: data).version,
                version > StoredDraft.currentVersion
            {
                complete = false
            }
        }
        return (records, complete)
    }

    public func save(_ draft: StoredDraft) throws { try folder.write(JSONEncoder().encode(draft), to: file(draft)) }

    public func delete(_ draft: StoredDraft) throws { try folder.remove(file(draft)) }

    private func files(of accountID: String, in channelID: String?) throws -> [URL] {
        let prefix = Self.prefix(accountID, channelID)
        return try folder.files().filter { $0.lastPathComponent.hasPrefix(prefix) }
    }

    public func deleteAll(of accountID: String, in channelID: String?) throws {
        for file in try files(of: accountID, in: channelID) { try folder.remove(file) }
    }

    public func hasMore(than known: Set<DraftPlace>, of accountID: String, in channelID: String) throws -> Bool {
        let names = Set(known.map { Self.name(accountID, $0) })
        return try files(of: accountID, in: channelID).contains { !names.contains($0.lastPathComponent) }
    }

    private var marksFile: URL { folder.file("over.marks") }

    public func loadMarks() throws -> DraftMarks? { try folder.stored(DraftMarks.self, in: marksFile) }

    public func saveMarks(_ marks: DraftMarks?) throws {
        guard let marks else { return try folder.remove(marksFile) }
        try folder.write(JSONEncoder().encode(marks), to: marksFile)
    }
}
