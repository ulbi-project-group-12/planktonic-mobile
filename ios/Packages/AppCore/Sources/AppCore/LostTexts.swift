import Foundation
import Observation

/// What the person wrote and the server had not confirmed when they lost its channel (UL-1105), as the device keeps it. No name of
/// a channel, a project or a workspace is in it: the ids are for showing it in its own closed channel, and not twice beside it.
public struct LostText: Codable, Equatable, Identifiable, Sendable {
    struct Edit: Codable, Equatable, Sendable {
        let messageId: String
        /// As the server would have it, over [version], the one the person has seen.
        let body: String
        let version: Int

        /// A page from before the save may have the same text.
        func isIn(_ copy: FeedMessage) -> Bool {
            copy.id.caseInsensitiveCompare(messageId) == .orderedSame && copy.body == body && copy.version > version
        }
    }

    /// The `clientMsgId`, the id of a draft, or of a press on Save.
    let key: String
    /// Lowercased.
    let channelId: String
    /// Nil in the channel itself.
    var rootId: String? = nil
    /// `StoredSession.key` of the sign-in that lost it, or that it was given back to.
    var signIn: String
    /// As it was typed; blank when there were only files.
    public let text: String
    public var hasFiles = false
    var edit: Edit? = nil
    /// A request with it went out and got no clear answer. Otherwise it never left, or was refused.
    public internal(set) var mayBeSent = false
    /// The device had something here that could not be read, and it went unseen.
    public var isUnread = false
    var lostAt = Date.now

    public var id: String { key }
    public var isEdit: Bool { edit != nil }
    /// Enough for the few lines that the notice has room for.
    public var preview: String { String(text.drop(while: \.isWhitespace).prefix(600)) }

    public var hasText: Bool { !text.allSatisfy(\.isWhitespace) }
    private var trimmed: String { text.trimmingCharacters(in: .whitespacesAndNewlines) }
    func isSame(as other: String, in place: DraftPlace) -> Bool {
        channelId == place.channelID && rootId == place.rootID
            && trimmed == other.trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

/// Those of one person, in the order they were lost.
public struct StoredLostTexts: Codable, Equatable, Sendable {
    /// Lowercased.
    let accountId: String
    var texts: [LostText]
}

/// Something that goes with a channel, before it is known whether the person is told.
struct LostWork {
    var text: LostText
    /// Of `SavedOrder`: when the person last wrote, sent or retried it. 0: in an earlier run.
    var writtenAt = 0
    /// Only typed.
    var isDraft = false
}

/// The texts that went with a lost channel, until the person copies them, closes the notice or sends them again, or the server
/// turns out to have them (UL-1105; Android: UL-1103). `Outbox.forget` adds them before it deletes what they were, under the
/// same keys: what is stored here is no longer waiting, whatever the device still has of it. So the app can end at any point,
/// and the text is either still waiting or told, once.
///
/// What was written before the person pressed "Leave" goes with the leave: while its answer is out it is stored, but hidden, as the
/// leave's own `channel:removed` may come first. A 204 deletes it. A text that was told before is no part of that.
@MainActor
@Observable
public final class LostTexts {
    nonisolated static let maxCount = 50
    /// In all, in UTF-16 units as on Android. One longer text stays in memory and takes no room.
    nonisolated static let maxLength = 200_000

    /// What to tell, the oldest first.
    public private(set) var shown: [LostText] = []
    /// What became of the last copy, and where it was pressed: in a closed channel, or nil in the list. Until it is closed or another
    /// text comes.
    public private(set) var copied: (isDone: Bool, channelID: String?)?

    /// Something was lost in this run, and is not only still there from an earlier one.
    @ObservationIgnored public private(set) var isNews = false
    @ObservationIgnored private var texts: [LostText] = []
    /// When those that wait for the end of a leave were written, by key.
    @ObservationIgnored private var held: [String: Int] = [:]
    /// When each leave that is out was pressed, by channel.
    @ObservationIgnored private var leaves: [String: [Int]] = [:]
    /// What the device has, as far as is known; nil: it could not be read, and nothing is written over it.
    @ObservationIgnored private var stored: [LostText]?
    /// What the device had when it was read: none of that waits any more, also if it is not told.
    @ObservationIgnored private(set) var found: Set<String> = []
    /// What was done with before that, for the texts found then.
    @ObservationIgnored private var over: [(LostText) -> Bool] = []
    /// Refused for good by an answer to an earlier sign-in, for the texts read later.
    @ObservationIgnored private var refused: Set<String> = []
    /// Sent again while those could not be read: the server may have them, whatever is stored of the older try.
    @ObservationIgnored private var asked: Set<String> = []
    /// What this sign-in told when it ended. Nobody can have sent one of these again.
    @ObservationIgnored private var toldAtTheEnd: Set<String> = []
    @ObservationIgnored private(set) var retired = false
    /// The device has all that it should have.
    @ObservationIgnored var onStored: @MainActor () -> Void = {}
    /// What the device has could be read only now.
    @ObservationIgnored var onRead: @MainActor () -> Void = {}
    /// The server has these, and this sign-in is over: see `hear`.
    @ObservationIgnored var onHeardLate: @MainActor (Set<String>) -> Void = { _ in }
    /// The server has refused this, and this sign-in is over: see `refuse`. False: a later sign-in has sent it again.
    @ObservationIgnored var onRefusedLate: @MainActor (String) -> Bool = { _ in true }
    /// See `noteAsked`; then true once the server has refused it.
    @ObservationIgnored var onAsked: @MainActor (_ key: String, _ isRefused: Bool) -> Void = { _, _ in }
    private let storage: (any OutboxStorage)?
    private let signIn: String
    private let accountID: String

    /// [carried]: what an ended sign-in of the same person could not store. [heard]: what the server turned out to have since.
    /// [refused]: what it turned out not to have. [asked]: what was sent again since.
    init(
        storage: (any OutboxStorage)?, signIn: String, accountID: String, carried: [LostText] = [], heard: Set<String> = [],
        refused: Set<String> = [], asked: Set<String> = []
    ) {
        (self.refused, self.asked) = (refused, asked)
        (self.storage, self.signIn, self.accountID) = (storage, signIn, accountID.lowercased())
        if !heard.isEmpty { over = [{ heard.contains($0.key) }] }
        texts = carried.filter { !heard.contains($0.key) }.map(own)
        read()
        change {}
    }

    private func own(_ text: LostText) -> LostText {
        var text = text
        text.signIn = signIn
        if refused.contains(text.key) { text.mayBeSent = false } else if asked.contains(text.key) { text.mayBeSent = true }
        // The clock may have been set back.
        text.lostAt = min(text.lostAt, .now)
        return text
    }

    /// What was lost since the start comes after what the device has.
    private func read() {
        guard let storage else { return stored = [] }
        let found: [LostText]
        do { found = try storage.loadLost(of: accountID)?.texts ?? [] } catch is DecodingError { found = [] } catch { return }
        stored = found
        self.found = Set(found.map(\.key))
        // The sign-out could not delete them.
        let signedOut = (try? storage.loadRevoked())?.signedOut ?? []
        let known = keys
        texts = found.filter { text in
            !known.contains(text.key) && (text.signIn == signIn || !signedOut.contains(text.signIn))
                && !over.contains { $0(text) }
        }.map(own) + texts
        over = []
    }

    private func change(_ body: () -> Void) {
        body()
        publish()
        save()
    }

    /// The limits, whatever the texts came from, and what is shown of the rest.
    private func publish() {
        let before = Set(shown.map(\.key))
        texts.removeAll { -$0.lostAt.timeIntervalSinceNow >= Outbox.keptFor }
        // What is hidden takes no room from what is told: a 204 may delete it.
        let kept = [true, false].reduce(into: Set<String>()) { kept, isHeld in
            var length = 0
            let newest = texts.filter { (held[$0.key] != nil) == isHeld }.suffix(Self.maxCount).reversed()
            kept.formUnion(newest.prefix { text in
                if text.fits { length += text.text.utf16.count }
                return length <= Self.maxLength
            }.map(\.key))
        }
        if kept.count < texts.count { texts.removeAll { !kept.contains($0.key) } }
        let keys = kept
        held = held.filter { keys.contains($0.key) }
        let now = texts.filter { held[$0.key] == nil }
        if now.contains(where: { !before.contains($0.key) }) { copied = nil }
        if now != shown { shown = now }
    }

    /// Also tries again what the device refused. False: it still does.
    @discardableResult
    func save() -> Bool {
        guard !retired else { return false }
        if stored == nil {
            read()
            guard stored != nil else { return false }
            publish()
            onRead()
        }
        let now = texts.filter(\.fits)
        if now != stored {
            guard (try? storage?.saveLost(StoredLostTexts(accountId: accountID, texts: now))) != nil || storage == nil
            else { return false }
            stored = now
        }
        onStored()
        return true
    }

    /// What is told is older than this run knows by the clock alone.
    func expire() { if !retired { change {} } }

    /// What these keys name is told, or was: nothing of it waits any more.
    var keys: Set<String> { Set(texts.map(\.key)) }

    // MARK: the loss

    /// These go with their channel. [leftAt]: it was left, confirmed by a 204, and the leave was pressed then: what was written
    /// before that is not told. Returns what the device could not store.
    func add(_ work: [LostWork], leftAt: Int? = nil) -> Set<String> {
        change {
            for item in work {
                let text = item.text
                guard text.hasText || text.hasFiles || text.isUnread, leftAt.map({ item.writtenAt >= $0 }) ?? true,
                    !texts.contains(where: { $0.key == text.key })
                else { continue }
                let place = DraftPlace(channelID: text.channelId, rootID: text.rootId)
                // The same words typed again say nothing new.
                if item.isDraft, text.hasText, !text.hasFiles,
                    texts.contains(where: { held[$0.key] == nil && !$0.isEdit && $0.isSame(as: text.text, in: place) })
                { continue }
                if let edit = text.edit { texts.removeAll { $0.edit?.messageId == edit.messageId && $0.text == text.text } }
                texts.append(text)
                isNews = true
                if leaves[text.channelId]?.contains(where: { item.writtenAt < $0 }) == true { held[text.key] = item.writtenAt }
            }
        }
        return notStored
    }

    /// What the device still has to take.
    var notStored: Set<String> {
        guard let stored else { return keys }
        return Set(texts.filter(\.fits).map(\.key)).subtracting(stored.map(\.key))
    }

    /// "Leave" was pressed at [moment].
    func leaveBegan(_ channelID: String, at moment: Int) { leaves[channelID.lowercased(), default: []].append(moment) }

    /// The end of that leave. [isLeft]: a 204, and nothing says that the person is in the channel after all.
    func leaveEnded(_ channelID: String, at moment: Int, isLeft: Bool) {
        let id = channelID.lowercased()
        leaves[id]?.removeAll { $0 == moment }
        if leaves[id]?.isEmpty == true { leaves[id] = nil }
        let waiting = texts.filter { $0.channelId == id && held[$0.key] != nil }
        guard !waiting.isEmpty else { return }
        change {
            for text in waiting {
                guard let writtenAt = held[text.key] else { continue }
                if isLeft, writtenAt < moment {
                    texts.removeAll { $0.key == text.key }
                } else if leaves[id]?.contains(where: { writtenAt < $0 }) != true {
                    held[text.key] = nil
                }
            }
        }
    }

    // MARK: out of the list

    /// The server has these messages, replies and saves. Also after the end of this sign-in: the device forgets them, and the
    /// person's next sign-in hears of them.
    func hear(_ keys: Set<String>) {
        guard !keys.isEmpty else { return }
        guard !retired else {
            for key in keys { storage?.dropLost(key, of: accountID) }
            return onHeardLate(keys)
        }
        drop { keys.contains($0.key) }
    }

    /// The server's copies of the person's own messages: they may have the text of an edit.
    func hear(_ copies: [FeedMessage]) {
        guard !copies.isEmpty else { return }
        drop { text in text.edit.map { edit in copies.contains(where: edit.isIn) } == true }
    }

    /// The server said a clear no to this, after the loss, and has it from no earlier try. Also after the end of this sign-in, as in
    /// `hear`, but only of what was told by then: anything else the next sign-in may have sent again.
    func refuse(_ key: String) {
        guard !retired else {
            guard toldAtTheEnd.contains(key), onRefusedLate(key) else { return }
            return storage?.refuseLost(key, of: accountID) ?? ()
        }
        // A newer try has taken back the word of an older one (`noteAsked`): its own answer replaces it.
        if stored == nil || asked.contains(key) {
            refused.insert(key)
            onAsked(key, true)
        }
        guard texts.contains(where: { $0.key == key && $0.mayBeSent }) else { return }
        change { for index in texts.indices where texts[index].key == key { texts[index].mayBeSent = false } }
    }

    /// A request with it goes out. While the texts cannot be read, one of them may still wait in its record, and be sent again.
    /// What was refused in that time is forgotten also later: the next sign-in would believe it.
    func noteAsked(_ key: String) {
        guard stored == nil || refused.contains(key), !retired else { return }
        refused.remove(key)
        asked.insert(key)
        onAsked(key, false)
    }

    /// The person has sent the same text there again. Without a text nobody knows that it is the same.
    func noteSentAgain(_ text: String, in place: DraftPlace) {
        guard !text.allSatisfy(\.isWhitespace) else { return }
        drop { !$0.isEdit && $0.isSame(as: text, in: place) }
    }

    private func drop(_ isOver: @escaping (LostText) -> Bool) {
        guard !retired else { return }
        if stored == nil { over.append(isOver) }
        guard texts.contains(where: isOver) else { return }
        change { texts.removeAll(where: isOver) }
    }

    /// The person has read of them.
    public func close(_ texts: [LostText]) {
        copied = nil
        hear(Set(texts.map(\.key)))
    }

    /// Hands the texts of [texts] to [copy], which is false when the device refuses them: then they stay. What had no text stays too.
    public func copy(_ texts: [LostText], in channelID: String?, _ copy: (String) -> Bool) {
        let typed = texts.filter(\.hasText)
        guard !typed.isEmpty else { return }
        let isDone = copy(typed.map(\.text).joined(separator: "\n\n"))
        if isDone { hear(Set(typed.map(\.key))) }
        copied = (isDone, channelID?.lowercased())
    }

    /// The word about the copy has been read.
    public func closeCopied() { copied = nil }

    /// The word about a copy that belongs to this place.
    public func copied(in channelID: String?) -> Bool? {
        copied.flatMap { $0.channelID == channelID?.lowercased() ? $0.isDone : nil }
    }

    /// The sign-in is over: nothing more is shown or written. Returns what the device lacks.
    @discardableResult
    func retire() -> [LostText] {
        if !retired { toldAtTheEnd = keys }
        defer { (retired, texts, shown, held, copied) = (true, [], [], [:], nil) }
        let last = stored ?? []
        return retired ? [] : texts.filter { !last.contains($0) }
    }
}

/// The sentences that say what became of lost texts.
public struct LostTextsWords: Equatable, Sendable {
    public enum Outcome: Sendable { case not, maybe }
    /// How many messages and replies were not sent, and how many may not have been.
    public private(set) var notSent = 0
    public private(set) var maySent = 0
    /// Nil when there were none. What may have worked wins: nobody is told a "not" that is not sure.
    public private(set) var files: Outcome?
    public private(set) var edit: Outcome?
    public private(set) var hasUnread = false

    public init(_ texts: [LostText]) {
        for text in texts {
            let outcome: Outcome = text.mayBeSent ? .maybe : .not
            if text.isUnread { hasUnread = true }
            if text.isEdit {
                edit = edit == .maybe ? .maybe : outcome
            } else if text.hasText {
                if text.mayBeSent { maySent += 1 } else { notSent += 1 }
            }
            if text.hasFiles { files = files == .maybe ? .maybe : outcome }
        }
    }
}

extension LostText {
    fileprivate var fits: Bool { text.utf16.count <= LostTexts.maxLength }
}
