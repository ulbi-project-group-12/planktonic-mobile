import Foundation
import Observation

/// What one sign-in has typed and not sent, in all its channels and their threads (UL-611): the text the
/// composers show, and its copy on the device. The `Outbox` has it, so it outlives the feeds.
///
/// Written at most once a second while somebody types, at once by `flush`. A failed write is silent: the text
/// here still stands, and the next write tries again. A sent text is erased at once; `StoredMessage.drafts` makes up
/// for an app that ends in between, and a mark for a record that cannot be erased.
@MainActor
@Observable
final class DraftStore {
    private struct Draft {
        /// As in `StoredDraft`.
        var id = UUID().uuidString
        var text = ""
        var picks: [MentionPick] = []
        /// As the device had it at the start.
        var isUntouched = false
        /// When it was last typed in, of `SavedOrder`.
        var writtenAt = 0

        var isBlank: Bool { text.allSatisfy(\.isWhitespace) }
    }

    static let writePause: Duration = .seconds(1)

    private var drafts: [DraftPlace: Draft] = [:]
    /// The device does not have these as they are here.
    @ObservationIgnored private var unsaved: Set<DraftPlace> = []
    /// The drafts the device may have, by place.
    @ObservationIgnored private var stored: [DraftPlace: Set<String>] = [:]
    /// Something on the device could not be read yet.
    @ObservationIgnored private var isIncomplete = true
    /// Written here before everything was read: what the device has there is dropped unseen.
    @ObservationIgnored private var written: Set<DraftPlace> = []
    /// The same for whole channels, lost meanwhile.
    @ObservationIgnored private var lost: Set<String> = []
    /// Lost, but what is told of them is not on the device yet: what it has there stays until then (UL-1105).
    @ObservationIgnored private var spared: Set<DraftPlace> = []
    /// The drafts that the unsent messages found at the start were made of, and those told as lost.
    private let sent: Set<String>
    /// Told as lost, but not stored as such at the start.
    private let notStored: Set<String>
    @ObservationIgnored private var timer: Task<Void, Never>?
    /// Before the next write. It doubles up to a minute while the device refuses a text.
    @ObservationIgnored private var pause = writePause
    @ObservationIgnored private var retired = false
    /// nil: in memory only (tests, previews).
    private let storage: (any DraftStorage)?
    private let signIn: String
    private let accountID: String
    private let clock: any PauseClock

    init(
        storage: (any DraftStorage)?, signIn: String, accountID: String, sent: Set<String>,
        sparing notStored: Set<String> = [], clock: any PauseClock
    ) {
        (self.storage, self.signIn, self.accountID) = (storage, signIn, accountID.lowercased())
        (self.sent, self.notStored, self.clock) = (sent, notStored, clock)
        read()
    }

    private func read() {
        guard let storage else { return isIncomplete = false }
        let (records, complete) = storage.settle(signIn: signIn)
        for record in records where record.authorId == accountID {
            let place = record.place
            guard drafts[place]?.id != record.id else { continue }
            stored[place, default: []].insert(record.id)
            if notStored.contains(record.id) {
                spared.insert(place)
                unsaved.insert(place)
            } else if sent.contains(record.id) || lost.contains(place.channelID) || written.contains(place) {
                unsaved.insert(place)
            } else if drafts[place]?.isBlank ?? true {
                drafts[place] = Draft(id: record.id, text: record.text, picks: record.picks, isUntouched: true)
                // From an ended sign-in: it is of this one from now on.
                if record.signIn != signIn { unsaved.insert(place) }
            }
        }
        isIncomplete = !complete
        if complete { (written, lost) = ([], []) }
        flush()
    }

    // MARK: the text

    func text(at place: DraftPlace) -> String { drafts[place]?.text ?? "" }
    func picks(at place: DraftPlace) -> [MentionPick] { drafts[place]?.picks ?? [] }
    /// Of all that the device may have there: also of an older text when a write failed.
    func ids(at place: DraftPlace) -> Set<String> { stored[place] ?? [] }

    /// The body the server would get; nil when nothing is written.
    func body(at place: DraftPlace) -> String? {
        guard let draft = drafts[place], !draft.isBlank else { return nil }
        return encodeMentions(draft.text, picks: keepPresentPicks(draft.text, picks: draft.picks))
    }

    /// The bodies of the reply fields of [channelID], by root.
    func replies(in channelID: String) -> [String: String] {
        let id = channelID.lowercased()
        return drafts.keys.reduce(into: [:]) { bodies, place in
            if place.channelID == id, let root = place.rootID { bodies[root] = body(at: place) }
        }
    }

    /// Something of [channelID] is on the device and not here, also after another try to read it.
    func hasUnread(in channelID: String) -> Bool {
        retry()
        guard isIncomplete, !lost.contains(channelID), let storage else { return false }
        return (try? storage.hasMore(than: Set(stored.keys), of: accountID, in: channelID)) ?? true
    }

    func setText(_ text: String, at place: DraftPlace) {
        guard !retired, text != self.text(at: place) else { return }
        var draft = drafts[place] ?? Draft()
        // The first letter begins another draft: the one emptied before may be marked. So does the first change of
        // a stored one: a message that could not be read yet may have been made of that.
        if draft.isBlank || draft.isUntouched { (draft.id, draft.isUntouched) = (UUID().uuidString, false) }
        (draft.text, draft.writtenAt) = (text, SavedOrder.next())
        change(place, to: draft)
    }

    func setPicks(_ picks: [MentionPick], at place: DraftPlace) {
        guard !retired, picks != self.picks(at: place) else { return }
        var draft = drafts[place] ?? Draft()
        draft.picks = picks
        change(place, to: draft)
    }

    private func change(_ place: DraftPlace, to draft: Draft) {
        // A field that was empty and is again says nothing about a draft that nobody has seen.
        if isIncomplete, !draft.isBlank || drafts[place]?.isBlank == false { written.insert(place) }
        drafts[place] = draft.text.isEmpty && draft.picks.isEmpty ? nil : draft
        guard storage != nil else { return }
        unsaved.insert(place)
        schedule()
    }

    private func schedule() {
        guard timer == nil else { return }
        let due = clock.now + pause
        timer = Task { [weak self, clock] in
            await clock.pause(until: due)
            guard !Task.isCancelled else { return }
            self?.flush()
        }
    }

    /// The text is sent: it leaves the field and the device now.
    func clear(_ place: DraftPlace) {
        guard !retired else { return }
        drafts[place] = nil
        if isIncomplete { written.insert(place) }
        write(place)
    }

    /// The message made of this draft was not kept, though the device may have a part of it: the text stays,
    /// and that message no longer speaks for it.
    func renew(_ place: DraftPlace) {
        guard !retired, var draft = drafts[place] else { return }
        draft.id = UUID().uuidString
        change(place, to: draft)
    }

    // MARK: the device

    /// Writes what is not on the device yet. A text that the device refuses is tried again, ever more rarely.
    func flush() {
        guard !retired else { return }
        timer?.cancel()
        timer = nil
        for place in unsaved { write(place) }
        guard unsaved.contains(where: { drafts[$0]?.isBlank == false }) else { return pause = Self.writePause }
        pause = min(pause * 2, .seconds(60))
        schedule()
    }

    /// Once more what the device refused to read or to erase.
    func retry() {
        guard !retired else { return }
        if isIncomplete { read() }
        for place in unsaved where drafts[place]?.isBlank ?? true { write(place) }
    }

    private func write(_ place: DraftPlace) {
        guard let storage else { return }
        unsaved.insert(place)
        let draft = drafts[place] ?? Draft()
        if draft.isBlank, spared.contains(place) { return }
        // The device may have a draft here that nobody has seen.
        if isIncomplete, draft.isBlank, !written.contains(place), stored[place] == nil { return }
        let record = StoredDraft(
            id: draft.id, authorID: accountID, place: place, signIn: signIn, text: draft.text, picks: draft.picks)
        if !record.isBlank {
            // Noted first: a write that fails can have left the record.
            stored[place, default: []].insert(draft.id)
            guard (try? storage.save(record)) != nil else { return }
            stored[place] = [draft.id]
            // The older text is in memory only now, and told from there.
            spared.remove(place)
        } else {
            guard storage.erase(record) || (try? storage.mark(stored[place] ?? [])) != nil else { return }
            stored[place] = nil
        }
        unsaved.remove(place)
    }

    /// Channels that are lost for certain: nothing written there comes back. Marked together first, so the app can
    /// end between two of the deletions. Those of [notStored], the ids of drafts, stay on the device until `forgetSpared`.
    func forget(channels: Set<String>, sparing notStored: Set<String> = []) {
        guard !retired else { return }
        // One that is emptied already and could not be erased is tried again by `retry`.
        let all = drafts.keys.filter { channels.contains($0.channelID) }
        let places = all.filter { place in drafts[place].map { !notStored.contains($0.id) } ?? true }
        for place in all where !places.contains(place) {
            drafts[place] = nil
            spared.insert(place)
            unsaved.insert(place)
        }
        try? storage?.mark(places.reduce(into: []) { $0.formUnion(stored[$1] ?? []) })
        for place in places {
            drafts[place] = nil
            write(place)
        }
        guard isIncomplete else { return }
        lost.formUnion(channels)
        // What cannot be read goes by its name: the app may end before the next try.
        for id in channels where !spared.contains(where: { $0.channelID == id }) { try? storage?.deleteAll(of: accountID, in: id) }
    }

    /// These were lost in an earlier run.
    func forget(told ids: Set<String>) {
        for place in drafts.filter({ ids.contains($0.value.id) }).keys {
            drafts[place] = nil
            write(place)
        }
    }

    /// What is told of them is on the device.
    func forgetSpared() {
        guard !retired, !spared.isEmpty else { return }
        let places = spared
        spared = []
        for place in places where drafts[place]?.isBlank ?? true { write(place) }
    }

    /// The texts of [channelID], for telling the person that they are lost.
    func work(in channelID: String, signIn: String) -> [LostWork] {
        drafts.filter { $0.key.channelID == channelID && !$0.value.isBlank }
            .sorted { $0.key.rootID ?? "" < $1.key.rootID ?? "" }
            .map { place, draft in
                LostWork(
                    text: LostText(
                        key: draft.id, channelId: channelID, rootId: place.rootID, signIn: signIn, text: draft.text),
                    writtenAt: draft.writtenAt, isDraft: true)
            }
    }

    /// All that the device may have, for the marks of a sign-out.
    var ids: Set<String> { stored.values.reduce(into: []) { $0.formUnion($1) } }

    /// The sign-in is over: nothing more is shown or written.
    func retire() {
        retired = true
        timer?.cancel()
        timer = nil
        drafts = [:]
    }
}
