import APIClient
import Foundation
import Observation
import OpenAPIRuntime
import Synchronization

/// One order for everything the saved state compares: reads, writes and access losses. The list,
/// the channels' stores and the channel lists each see only their own part of it. Not of the main actor: a request
/// takes its moment on its way out without waiting for a turn there.
enum SavedOrder {
    private static let last = Mutex(0)

    static func next() -> Int {
        last.withLock {
            $0 += 1
            return $0
        }
    }
}

/// Why a press on "Add to saved" or "Remove from saved" did not go through.
public enum SavedFailure: Error, Equatable {
    case failed
    case messageNotFound
    /// The answer was lost, and no read has told what became of it.
    case unclear
}

/// Which messages of one channel the user saved for themself (UL-250), behind the feed rows' marks and the menu. A
/// save is personal, so no socket event carries it: the ids are read when the channel opens, after a reconnect and
/// after every press.
///
/// The order of asking decides (`SavedOrder`, UL-1057). What is not known is a state of its own (`mark`). When a 403
/// or 404 of the channel is heard, all that is known goes, whichever was asked for first: the server may have answered
/// the later one before the access was lost. Only a read asked for from then on shows it again. One request is out for a message, and
/// the last wish goes after it. After a 429 no ids are asked for before the server's time, but a press still goes out.
@MainActor
@Observable
public final class ChannelSavedMessages {
    /// What is known of one message besides the ids. [saved]: nil after a lost answer, and while two answers disagree.
    private struct Word {
        let at: Int
        let saved: Bool?
        /// The removal was answered: its row does not come back for the moment until a read tells.
        var hidesRow = false
    }

    private struct Press {
        let wish: Bool
        let at: Int
        let end: CheckedContinuation<Void, any Error>
    }

    /// The request of a message that is out, or whose answer was lost, with the presses it is for.
    private struct Write {
        var wish: Bool
        var sent: Bool
        var at = 0
        /// A read asked for later tells what became of it.
        var lostAt: Int?
        var presses: [Press]
    }

    public private(set) var loadFailure: WorkspaceFailure?
    public let channelID: String
    /// Set when the session or workspace that owns this store ends (sign-out, another workspace).
    @ObservationIgnored public private(set) var retired = false

    private let client: Client
    private let clock: any PauseClock
    @ObservationIgnored private let pause: ListsPause
    @ObservationIgnored private weak var feed: MessageFeed?
    /// The newest list of ids, and when it was asked for.
    private var confirmed: (ids: Set<String>, at: Int)?
    /// Only those newer than `confirmed`.
    private var words: [String: Word] = [:]
    private var writes: [String: Write] = [:]
    /// When the newest refusal of the channel was heard, or the removal from it: nothing asked for up to then shows.
    private var bar = 0
    @ObservationIgnored private var removedAt = 0
    @ObservationIgnored private var reading: (askedAt: Int, task: Task<Void, Never>)?
    /// One more read once `reading` has ended or the pause is over.
    @ObservationIgnored private var isWanted = false
    @ObservationIgnored private var timer: Task<Void, Never>?
    @ObservationIgnored private var triesAfterRefusal = 0
    /// Those that were refused with the channel.
    @ObservationIgnored private var tries = RefusedTries()
    private static let triesLimit = 3
    /// For tests: requests that are out, and whether the end of a pause is waited for.
    @ObservationIgnored private(set) var out = 0
    var isWaiting: Bool { timer != nil }
    /// Nothing more goes out for the message now: the workspace list reads again, as on the web.
    @ObservationIgnored private let onWriteSettled: @MainActor (String) -> Void
    /// The channel was refused (false), or can be read again.
    @ObservationIgnored private let onAccess: @MainActor (Bool) -> Void
    /// The server refused the channel while it has no feed here: the directory hears it, and tells this store.
    @ObservationIgnored private let onRefused: (@MainActor (_ askedAt: Int) -> Void)?

    init(
        client: Client, channelID: String, clock: any PauseClock = SystemPauseClock(), pause: ListsPause = ListsPause(),
        onWriteSettled: @escaping @MainActor (String) -> Void = { _ in },
        onAccess: @escaping @MainActor (Bool) -> Void = { _ in },
        onRefused: (@MainActor (_ askedAt: Int) -> Void)? = nil
    ) {
        self.client = client
        self.channelID = channelID
        self.clock = clock
        self.pause = pause
        self.onWriteSettled = onWriteSettled
        self.onAccess = onAccess
        self.onRefused = onRefused
    }

    /// The feed that shows these marks: a refusal of either counts for both.
    func attach(to feed: MessageFeed) { self.feed = feed }

    // MARK: what is known

    /// Whether the message is saved; nil while that is not known, which is not "not saved".
    public func mark(of messageID: String) -> Bool? {
        if let write = writes[messageID], write.lostAt == nil { return write.wish }
        return known(messageID)?.saved
    }

    public func isSaved(_ messageID: String) -> Bool { mark(of: messageID) == true }

    private func known(_ messageID: String) -> Word? {
        words[messageID] ?? confirmed.map { Word(at: $0.at, saved: $0.ids.contains(messageID)) }
    }

    /// Whether what was asked for at [moment] may still show.
    func isOpen(since moment: Int) -> Bool { moment > bar }

    /// Whether the "Saved" list may show its row of the message, from a page asked for at [moment].
    func showsRow(_ messageID: String, readAt moment: Int) -> Bool {
        isOpen(since: moment) && writes[messageID]?.wish != false
            && known(messageID).map { $0.saved != false && !$0.hidesRow } ?? true
    }

    /// A "Saved" list asked for at [moment] has the message.
    func noteListed(_ messageID: String, readAt moment: Int) {
        guard !retired, isOpen(since: moment), known(messageID)?.at ?? 0 < moment else { return }
        words[messageID] = Word(at: moment, saved: true)
    }

    /// [ids]: the whole "Saved" list, asked for at [moment]. True when it lacks a message that is saved here: that was
    /// removed elsewhere, or the channel is closed. The ids tell which.
    func noteWhole(_ ids: Set<String>, readAt moment: Int) -> Bool {
        let isMissing = (confirmed?.ids ?? []).union(words.keys).subtracting(ids).contains { id in
            known(id).map { $0.saved == true && $0.at < moment } ?? false
        }
        if isMissing { wantIfNeeded() }
        return isMissing
    }

    // MARK: reading

    /// Joins a read that is out, and returns when nothing is being read.
    func load() async {
        if reading == nil {
            renewTries()
            want()
        }
        await idle()
    }

    /// The channel opens, or the socket or the channel is back: an answer asked for before may be out of date.
    public func refetch() {
        guard !gaveUp else { return }
        triesAfterRefusal = 0
        // During a pause nothing could take its place now.
        if pauseEnd == nil { reading = nil }
        want()
    }

    /// The feed is on screen again after something only covered it.
    func noteShown() {
        if isWanted, reading == nil { want() }
    }

    /// Refused with the channel again and again while the pages were let in: nothing is asked for until `renewTries`.
    var gaveUp: Bool { tries.isUsedUp }

    func renewTries() { (triesAfterRefusal, tries) = (0, RefusedTries()) }

    /// Given up: no read comes that somebody still waited for.
    private func forgetWish() {
        isWanted = false
        endLost()
    }

    private func idle() async {
        while let reading { await reading.task.value }
    }

    private var pauseEnd: ContinuousClock.Instant? { pause.end(after: clock.now) }

    /// Off screen nothing needs a read, except a lost answer: the next visit reads anyway.
    private var isNeeded: Bool { feed?.isOnScreen ?? true }

    private func want() {
        guard !retired else { return }
        guard !gaveUp else { return forgetWish() }
        guard reading == nil else { return isWanted = true }
        guard pauseEnd == nil else {
            isWanted = true
            endLost()
            return waitForThePause()
        }
        read()
    }

    private func wantIfNeeded() {
        if isNeeded { want() } else { isWanted = true }
    }

    private func waitForThePause() {
        guard timer == nil else { return }
        timer = pause.whenOver(clock) { [weak self] in
            guard let self else { return }
            timer = nil
            if isWanted, reading == nil, isNeeded { want() }
        }
    }

    private func read() {
        isWanted = false
        let askedAt = SavedOrder.next()
        out += 1
        reading = (askedAt, Task { [feed] in
            defer { out -= 1 }
            // Replaced before it left.
            guard reading?.askedAt == askedAt else { return }
            // Another list or a press may have met the limit since this was queued.
            guard pauseEnd == nil else {
                reading = nil
                return want()
            }
            do {
                let answer = try await client.savedMessageListInChannel(path: .init(channelId: channelID)).ok.body.json
                land(Set(answer.messageIds), askedAt: askedAt)
            } catch {
                fail(error, askedAt: askedAt, toldTo: feed)
            }
        })
    }

    private func land(_ ids: Set<String>, askedAt: Int) {
        guard !retired, reading?.askedAt == askedAt else { return }
        reading = nil
        // The channel was refused while this was out.
        guard isOpen(since: askedAt) else { return want() }
        (confirmed, loadFailure) = ((ids, askedAt), nil)
        renewTries()
        words = words.filter { $0.value.at > askedAt }
        onAccess(true)
        endLost(before: askedAt) { id, wish in ids.contains(id) == wish ? nil : .failed }
        if isWanted { want() }
    }

    private func fail(_ error: any Error, askedAt: Int, toldTo asker: MessageFeed?) {
        // Also of a read that another one has replaced.
        let isLimited = pause.hold(after: error, on: clock)
        guard !retired else { return noteRefusal(error, askedAt: askedAt, toldTo: asker) }
        if reading?.askedAt == askedAt {
            (reading, loadFailure) = (nil, WorkspaceFailure(error))
            endLost(before: askedAt)
        }
        if MessageFeed.closesChannel(error) { tries.noteRefused() }
        noteRefusal(error, askedAt: askedAt, toldTo: asker)
        if isWanted || isLimited { want() }
    }

    // MARK: refusals

    /// The whole channel closes, also when no more ids are asked for. [asker]: the feed when the request went out. It is
    /// kept until the answer, since both it and this store may be over by then while the channel has others.
    private func noteRefusal(_ error: any Error, askedAt: Int, toldTo asker: MessageFeed?) {
        guard MessageFeed.closesChannel(error) else { return }
        if let feed = feed ?? asker { return feed.noteRefused(askedAt: askedAt) }
        if let onRefused { onRefused(askedAt) } else { noteChannelRefused(askedAt: askedAt) }
    }

    /// All that is known goes. A read that is out goes on: its refusal counts, its success only asks for another one.
    private func close() {
        (bar, confirmed, words) = (SavedOrder.next(), nil, [:])
    }

    /// The server refused the channel to a request that was asked for at [moment].
    func noteChannelRefused(askedAt moment: Int) {
        guard !retired else { return }
        // A later one was let in, before the access was lost or after it came back: one more read tells.
        let isDoubtful = confirmed?.at ?? 0 > moment || words.values.contains { $0.at > moment }
        close()
        onAccess(false)
        if isDoubtful { wantIfNeeded() }
    }

    /// The channel could be read by a request asked for at [moment].
    func noteChannelGranted(askedAt moment: Int) {
        tries.noteLetIn()
        if gaveUp { forgetWish() }
        guard !retired, bar > confirmed?.at ?? 0 else { return }
        // An older one may have been answered before the access was lost. The ids asked for now tell.
        if isOpen(since: moment) { onAccess(true) }
        readAfterRefusal()
    }

    private func readAfterRefusal() {
        guard reading == nil, triesAfterRefusal < Self.triesLimit else { return }
        triesAfterRefusal += 1
        wantIfNeeded()
    }

    /// The reader was removed from the channel. What they pressed keeps its order for a return, but nothing is told.
    func noteRemoved() {
        guard !retired else { return }
        close()
        removedAt = bar
    }

    /// Ends the store with its session or workspace: nothing stays, nothing that waits is sent, and answers still on
    /// their way change nothing here.
    public func retire() {
        retired = true
        timer?.cancel()
        (timer, reading, confirmed, words, isWanted) = (nil, nil, nil, [:], false)
        let presses = writes.values.flatMap(\.presses)
        writes = [:]
        for press in presses { press.end.resume(throwing: CancellationError()) }
    }

    // MARK: the reader's presses

    /// Saves (`PUT`) or removes (`DELETE`) the message; both are idempotent on the server. The wish shows at once.
    /// Returns when the message's requests and the read after them are over. Throws a `SavedFailure` for the
    /// reader; a press that a later one has overtaken ends without a word.
    public func setSaved(_ saved: Bool, messageID: String) async throws {
        guard !retired else { throw CancellationError() }
        tries.allowOne()
        try await withCheckedThrowingContinuation { end in
            let press = Press(wish: saved, at: SavedOrder.next(), end: end)
            let before = writes[messageID]
            writes[messageID, default: Write(wish: saved, sent: saved, presses: [])].presses.append(press)
            writes[messageID]?.wish = saved
            // One request at a time; a lost one is over.
            if before == nil || before?.lostAt != nil { send(messageID) }
        }
        await idle()
    }

    /// Presses made since the request that is out; tests wait on it.
    var queuedWrites: Int { writes.values.reduce(0) { sum, write in sum + write.presses.count { $0.at > write.at } } }

    private func send(_ messageID: String) {
        guard var write = writes[messageID] else { return }
        let saved = write.wish
        (write.at, write.sent, write.lostAt) = (SavedOrder.next(), saved, nil)
        writes[messageID] = write
        let askedAt = write.at
        out += 1
        Task { [feed] in
            defer { out -= 1 }
            // Checked right before it goes out: by then the client may sign for another account.
            guard !retired else { return }
            do {
                if saved {
                    _ = try await client.savedMessageSave(path: .init(channelId: channelID, messageId: messageID)).noContent
                } else {
                    _ = try await client.savedMessageRemove(path: .init(channelId: channelID, messageId: messageID)).noContent
                }
                settle(messageID, nil)
            } catch {
                settle(messageID, error, askedAt: askedAt, toldTo: feed)
            }
        }
    }

    private func settle(
        _ messageID: String, _ error: (any Error)?, askedAt: Int = 0, toldTo asker: MessageFeed? = nil
    ) {
        if let error {
            pause.hold(after: error, on: clock)
            noteRefusal(error, askedAt: askedAt, toldTo: asker)
        }
        guard let write = writes[messageID] else { return }
        let api = error?.apiError
        let isGone = api?.status == 404 && api?.code == "message.not_found"
        let isLost = error.map { !$0.neverLeft && ($0.apiError.map { $0.status >= 500 || $0.status == 408 } ?? true) } ?? false
        // The server removes a save without a look at the message.
        let isDone = error == nil || isGone && !write.sent
        // Ids asked for after the press say otherwise: nobody knows which of the two the server handled last.
        let isDoubtful = isDone && confirmed.map { $0.at > write.at && $0.ids.contains(messageID) != write.sent } ?? false
        if isDone || isLost, isOpen(since: write.at) {
            words[messageID] = Word(at: SavedOrder.next(), saved: isLost || isDoubtful ? nil : write.sent, hidesRow: isDoubtful && !write.sent)
        }
        guard write.wish == write.sent else { return send(messageID) }
        if isLost {
            writes[messageID]?.lostAt = SavedOrder.next()
            return want()
        }
        end(messageID, isDone ? nil : isGone ? .messageNotFound : .failed)
        if isDoubtful { want() } else if error?.neverLeft != true { wantIfNeeded() }
    }

    /// Tells every press that wanted what was wanted last.
    private func end(_ messageID: String, _ failure: SavedFailure?) {
        guard let write = writes.removeValue(forKey: messageID) else { return }
        for press in write.presses {
            if let failure, press.wish == write.wish {
                press.end.resume(throwing: press.at < removedAt ? CancellationError() : failure)
            } else {
                press.end.resume()
            }
        }
        onWriteSettled(messageID)
    }

    /// The writes whose answers were lost before [end]. [outcome]: by what a read says.
    private func endLost(before end: Int = .max, _ outcome: (String, Bool) -> SavedFailure? = { _, _ in .unclear }) {
        for (id, write) in writes where write.lostAt ?? .max < end {
            self.end(id, outcome(id, write.wish))
        }
    }
}

/// One entry of the workspace's "Saved" list: the message as saved, and where it lives.
public struct SavedMessage: Equatable, Identifiable, Sendable {
    public enum ChannelKind: Equatable, Sendable {
        case publicChannel, privateChannel, direct, group
        /// A type added to the api after this version: shown in a general way, never dropped.
        case other

        init(serverType: String) {
            switch serverType {
            case "PUBLIC": self = .publicChannel
            case "PRIVATE": self = .privateChannel
            case "DM": self = .direct
            case "GROUP": self = .group
            default: self = .other
            }
        }
    }

    public let savedAt: Date
    public let channelID: String
    public let channelKind: ChannelKind
    /// The project channel's name; nil for a DM or a group.
    public let channelName: String?
    public let message: FeedMessage

    public var id: String { message.id }

    public init(
        savedAt: Date, channelID: String, channelKind: ChannelKind, channelName: String?, message: FeedMessage
    ) {
        self.savedAt = savedAt
        self.channelID = channelID
        self.channelKind = channelKind
        self.channelName = channelName
        self.message = message
    }

    /// The same entry with another copy of its message (a live edit or deletion).
    func replacingMessage(_ message: FeedMessage) -> SavedMessage {
        SavedMessage(
            savedAt: savedAt, channelID: channelID, channelKind: channelKind, channelName: channelName,
            message: message)
    }
}

/// The workspace's "Saved" screen (UL-250): the user's saved messages, newest save first, a page
/// at a time. The server already leaves out channels the user can no longer read and sends a
/// deleted message as a textless tombstone. While the screen lives, message and access events patch
/// the loaded pages; a reconnect or a settled write refetches the same page span without letting an
/// answer read before an event replace its newer copy.
@MainActor
@Observable
public final class SavedMessagesList {
    /// Loaded pages, in the server's order; nil until the first page loads, and after the workspace refused them.
    private var rows: [SavedMessage]? {
        didSet { if rows == nil { unconfirmed.settle() } }
    }
    @ObservationIgnored private var unconfirmed = UnconfirmedRows()
    /// Without a connection no loss is heard.
    @ObservationIgnored var isConnected: @MainActor () -> Bool = { true }
    /// By message, when the page of its row was asked for.
    @ObservationIgnored private var askedAt: [String: Int] = [:]
    /// The rows that may show: not those being removed or known to be removed, nor of a channel refused since.
    public var items: [SavedMessage]? {
        rows?.filter { channelSaves($0.channelID).showsRow($0.id, readAt: askedAt[$0.id] ?? 0) }
    }
    /// Channels whose rows are left out because the channel was refused: one read once it can be read again.
    private(set) var refused: Set<String> = []
    /// Channels with saved messages that the newest whole list lacks: their ids tell whether they were refused.
    @ObservationIgnored private var omitted: Set<String> = []
    /// Channels whose rows went with the access: one read once it is back.
    @ObservationIgnored private var lost: Set<String> = []
    public private(set) var nextCursor: String?
    public private(set) var loading = false
    public private(set) var loadingMore = false
    public private(set) var loadFailure: WorkspaceFailure?
    /// The last "Show older" failed; the button stays as the retry.
    public private(set) var moreFailed = false
    /// Workspace members' names by user id, for the author line.
    public private(set) var names: [String: String] = [:]
    /// Set when the session or workspace that owns this list ends. Answers already on their way
    /// are dropped with it, so they cannot reach another account's list.
    public private(set) var retired = false

    public let workspaceSlug: String
    private let client: Client
    private let clock: any PauseClock
    @ObservationIgnored private let pause: ListsPause
    /// Where a removal goes: the channel's own write queue, shared with its feed whether or not
    /// the feed exists.
    private let channelSaves: @MainActor (String) -> ChannelSavedMessages
    /// The queues there are so far.
    private let allSaves: @MainActor () -> [ChannelSavedMessages]
    /// Told of the channels of the entries, also when nobody needs those any more.
    @ObservationIgnored private let seen: @MainActor ([String]) -> Void
    private var generation = 0
    /// Lost channels by lowercased id: when `channel:removed` came, or the channel list without it.
    /// A read that started before that may still carry the channel's entries; one that starts after
    /// it is the server's truth again, so access regained can bring the entries back.
    @ObservationIgnored private var channelRemovedAt: [String: Int] = [:]
    /// Live edits and deletions of messages not shown, kept while a read is out so that it does not
    /// bring the old copy back.
    @ObservationIgnored private var pendingChanges: [String: FeedMessage] = [:]
    /// How many default-size pages the loaded span occupies. A catch-up refetches the same span,
    /// so older entries already on screen neither vanish nor lose their place.
    @ObservationIgnored private var loadedPages = 0
    private static let pageLimit = 50
    /// When the newest list that came was asked for.
    @ObservationIgnored private var landedAt = 0
    @ObservationIgnored private var isQueued = false
    /// The reads that are out, and the last one that was started by itself.
    @ObservationIgnored private var runs: [Int: Task<Void, Never>] = [:]
    @ObservationIgnored private var reread: Task<Void, Never>?
    /// For tests: reads that are out or about to go, and whether the end of a pause is waited for.
    @ObservationIgnored private(set) var out = 0
    var isWaiting: Bool { timer != nil }
    @ObservationIgnored private var timer: Task<Void, Never>?

    init(
        client: Client, workspaceSlug: String, clock: any PauseClock = SystemPauseClock(), pause: ListsPause = ListsPause(),
        channelSaves: @escaping @MainActor (String) -> ChannelSavedMessages,
        allSaves: @escaping @MainActor () -> [ChannelSavedMessages] = { [] },
        seen: @escaping @MainActor ([String]) -> Void = { _ in }
    ) {
        self.client = client
        self.clock = clock
        self.pause = pause
        self.seen = seen
        self.workspaceSlug = workspaceSlug
        self.channelSaves = channelSaves
        self.allSaves = allSaves
    }

    /// The server refused the workspace to a read asked for at this moment.
    @ObservationIgnored var onRefused: @MainActor (Int) -> Void = { _ in }
    /// While the workspace is refused nothing is asked for: no answer could show. `workspaceIsBack` asks then.
    @ObservationIgnored var watch = RefusalWatch()

    public var hasMore: Bool { nextCursor != nil }

    /// The first page, replacing what was loaded. Called each time the screen opens. In its own task: another window
    /// may wait for it when the one that asked closes.
    public func load() async { await run { await self.loadFirst() } }

    private func run(_ read: @escaping @MainActor () async -> Void) async {
        out += 1
        var connectedAt = unconfirmed.connectedAt
        let number = SavedOrder.next()
        let task = Task {
            await read()
            out -= 1
        }
        runs[number] = task
        await task.value
        runs[number] = nil
        // A connect has put another read in its place, and another connect another one.
        while connectedAt != unconfirmed.connectedAt {
            connectedAt = unconfirmed.connectedAt
            await reread?.value
        }
    }

    /// What was read before may name what was lost since (`UnconfirmedRows`). A read from before the connect says nothing, and
    /// may never end: another one takes its place.
    func connected() {
        guard !retired else { return }
        _ = unconfirmed.connected(hasRows: rows != nil, on: clock) { [weak self] in self?.takeOut() }
        generation += 1
        (loading, loadingMore) = (false, false)
        for run in runs.values { run.cancel() }
        refetch()
        // They were cancelled with the first page.
        if names.isEmpty, rows != nil || loadedPages > 1 { Task { await loadNames() } }
    }

    /// No read has confirmed the rows. One that is out brings them back.
    private func takeOut(_ failure: WorkspaceFailure? = nil) {
        (rows, nextCursor, moreFailed) = (nil, nil, false)
        // Nothing is on its way that would end a spinner.
        if !loading, loadFailure == nil { loadFailure = failure ?? .unavailable }
    }

    /// No page of a read that nobody asked for goes out during a pause of the server.
    private func mustWait(_ isAutomatic: Bool) -> Bool {
        guard isAutomatic, pause.end(after: clock.now) != nil else { return false }
        readAfterThePause()
        return true
    }

    private func loadFirst(isAutomatic: Bool = false) async {
        guard !retired else { return }
        guard !watch.isRefused() else {
            loadFailure = .workspaceNotFound
            return
        }
        guard !mustWait(isAutomatic) else { return }
        generation += 1
        let started = generation
        let readAt = SavedOrder.next()
        (loading, loadingMore) = (true, false)
        defer { if started == generation { loading = false } }
        async let members: Void = loadNames()
        do {
            let page = try await page(.init())
            guard started == generation, !retired else {
                await members
                return
            }
            show([(page.items, readAt)], isWhole: page.nextCursor == nil)
            nextCursor = page.nextCursor
            loadedPages = 1
            loadFailure = nil
            moreFailed = false
        } catch {
            fail(error, readAt: readAt, isNewest: started == generation)
        }
        await members
    }

    private func page(
        _ query: Operations.SavedMessageList.Input.Query
    ) async throws -> Operations.SavedMessageList.Output.Ok.Body.JsonPayload {
        let page = try await client.savedMessageList(path: .init(slug: workspaceSlug), query: query).ok.body.json
        seen(page.items.map(\.message.channelId))
        return page
    }

    /// The next, older page. A reload started meanwhile wins: its answer replaces this one.
    public func loadMore() async { await run { await self.loadNext() } }

    private func loadNext() async {
        // A refresh replaces the pages: a page read from the old cursor must not follow it.
        guard !retired, let cursor = nextCursor, !loadingMore, !loading, rows != nil else { return }
        let started = generation
        let readAt = SavedOrder.next()
        loadingMore = true
        // Not of a page that somebody asked for since.
        defer { if started == generation { loadingMore = false } }
        do {
            let page = try await page(.init(cursor: cursor))
            // `takeOut` may have taken the rows that this page follows.
            guard started == generation, !retired, nextCursor == cursor else { return }
            let older = liveAdjusted(page.items, readAt: readAt)
            rows = Self.appending(older, to: rows ?? [])
            for item in older { askedAt[item.id] = readAt }
            nextCursor = page.nextCursor
            loadedPages += 1
            moreFailed = false
        } catch {
            pause.hold(after: error, on: clock)
            if refuse(error, readAt: readAt), started == generation { loadFailure = WorkspaceFailure(error) }
            guard started == generation, !retired, nextCursor == cursor, !isCancellation(error) else { return }
            moreFailed = true
            if unconfirmed.failed(isConnected: isConnected()) { takeOut(WorkspaceFailure(error)) }
        }
    }

    /// Reads the span already on screen again: after a reconnect, when events may have been missed,
    /// after a settled write, or as the retry of a failed reload. A failure sets [loadFailure] and keeps
    /// the rows, if they are confirmed and the socket is connected.
    public func catchUp() async { await catchUp(isAutomatic: false) }

    private func catchUp(isAutomatic: Bool) async {
        guard !retired else { return }
        // Rows that `takeOut` took away come back with all their pages.
        if rows == nil, loadedPages < 2 {
            await run { await self.loadFirst(isAutomatic: isAutomatic) }
        } else {
            await run { await self.refreshLoadedPages(isAutomatic: isAutomatic) }
        }
    }

    /// Catches up by itself: once for all that asks in one turn, and after a pause of the server.
    func refetch() {
        guard !retired, !isQueued else { return }
        isQueued = true
        out += 1
        reread = Task {
            isQueued = false
            out -= 1
            await catchUp(isAutomatic: true)
        }
    }

    private func readAfterThePause() {
        guard !retired, timer == nil else { return }
        timer = pause.whenOver(clock) { [weak self] in
            self?.timer = nil
            self?.refetch()
        }
    }

    private func fail(_ error: any Error, readAt: Int, isNewest: Bool) {
        if pause.hold(after: error, on: clock) { readAfterThePause() }
        refuse(error, readAt: readAt)
        // A newer read reports its own outcome.
        guard isNewest, !retired, !isCancellation(error) else { return }
        loadFailure = WorkspaceFailure(error)
        if unconfirmed.failed(isConnected: isConnected()) { takeOut() }
    }

    /// After a 403 or 404 of the workspace nothing shows that was not read later.
    @discardableResult
    private func refuse(_ error: any Error, readAt: Int) -> Bool {
        guard MessageFeed.closesChannel(error) else { return false }
        // Also of an earlier visit.
        onRefused(readAt)
        guard !retired, landedAt < readAt else { return false }
        (rows, nextCursor, loadedPages) = (nil, nil, 0)
        return true
    }

    /// The server refused the workspace, to whatever request: the same, and an answer on its way is dropped.
    func workspaceWasRefused() {
        guard !retired else { return }
        // Not opened yet, it has nothing to read again.
        if rows != nil || loading || loadFailure != nil { loadFailure = .workspaceNotFound }
        generation += 1
        (rows, nextCursor, loadedPages, names) = (nil, nil, 0, [:])
        (loading, loadingMore, moreFailed) = (false, false, false)
    }

    func workspaceIsBack() {
        if rows == nil, loadFailure != nil { refetch() }
    }

    /// The channel was refused, or can be read again. A read asked for from now on tells whether its rows may show.
    func noteAccess(_ channelID: String, isOpen: Bool) {
        let id = channelID.lowercased()
        let isOmitted = omitted.remove(id) != nil
        if isOpen {
            let wasLost = lost.remove(id) != nil
            if refused.remove(id) != nil || wasLost { refetch() }
        } else if isOmitted || rows?.contains(where: { $0.channelID.lowercased() == id }) == true {
            leaveOut(id)
        }
    }

    private func leaveOut(_ channelID: String) {
        refused.insert(channelID)
        refetch()
    }

    private typealias Page = (items: [Operations.SavedMessageList.Output.Ok.Body.JsonPayload.ItemsPayloadPayload], readAt: Int)

    /// The pages in the place of the rows. [isWhole]: they are all that is saved.
    private func show(_ pages: [Page], isWhole: Bool) {
        let started = pages.first?.readAt ?? 0
        if isWhole {
            let ids = Set(pages.flatMap(\.items).map(\.message.id))
            omitted = Set(allSaves().filter {
                !lost.contains($0.channelID.lowercased()) && $0.noteWhole(ids, readAt: started)
            }.map { $0.channelID.lowercased() })
        }
        // Everything since the first page is part of the list now; adjust the whole span at once.
        var (new, moments): ([SavedMessage], [String: Int]) = ([], [:])
        for page in pages {
            let batch = liveAdjusted(page.items, readAt: page.readAt)
            for item in batch { moments[item.id] = page.readAt }
            new = Self.appending(batch, to: new)
        }
        (rows, askedAt, landedAt) = (new, moments, started)
        unconfirmed.settle()
    }

    /// The message queue's latest write settled. As on the web, the workspace list is read again
    /// after either outcome: a failed removal returns to the server's state, and a message saved
    /// again takes the place its new `savedAt` gives it.
    func savedWriteSettled() {
        refetch()
    }

    /// Refetches as many default-size pages as are on screen, replacing them only when the whole
    /// span answers. Row identities stay stable, so the scroll position and the older-page state
    /// survive; the version-aware merge keeps copies newer than the answer.
    private func refreshLoadedPages(isAutomatic: Bool) async {
        guard !retired, !mustWait(isAutomatic) else { return }
        generation += 1
        let started = generation
        var readAt = SavedOrder.next()
        let pageCount = max(loadedPages, 1)
        // Paging from a cursor of the span being replaced would load the wrong page; the button
        // stays disabled for this short read instead of spending a request that must be dropped.
        (loading, loadingMore) = (true, false)
        defer { if started == generation { loading = false } }
        var pages: [Page] = []
        var cursor: String?
        do {
            while pages.count < pageCount {
                if !pages.isEmpty {
                    // A 429 of another list may have come with the page before.
                    if mustWait(isAutomatic) { return }
                    readAt = SavedOrder.next()
                }
                let page = try await page(.init(cursor: cursor, limit: String(Self.pageLimit)))
                guard started == generation, !retired else { return }
                pages.append((page.items, readAt))
                cursor = page.nextCursor
                if cursor == nil { break }
            }
            show(pages, isWhole: cursor == nil)
            nextCursor = cursor
            loadedPages = pages.count
            loadFailure = nil
            moreFailed = false
        } catch {
            fail(error, readAt: readAt, isNewest: started == generation)
        }
    }

    /// Removes the message from the saved list. It leaves the screen at once and comes back where it was if the
    /// request did not go through, or nobody knows whether it did.
    public func remove(_ item: SavedMessage) async throws {
        guard !retired else { throw CancellationError() }
        try await channelSaves(item.channelID).setSaved(false, messageID: item.message.id)
    }

    /// An edit or a deletion that arrived live: the loaded copy is replaced in place; one not
    /// loaded yet is remembered for the page already on its way. Deleted messages stay in the
    /// list as tombstones, exactly as the server returns them.
    public func applyMessage(_ message: FeedMessage) {
        guard !retired else { return }
        if var current = rows, let index = current.firstIndex(where: { $0.id == message.id }) {
            if current[index].message.version < message.version {
                current[index] = current[index].replacingMessage(message)
                rows = current
            }
            return
        }
        rememberPendingChange(message)
    }

    /// Channels the user can no longer read: their entries leave the list at once. A page read
    /// before the event cannot bring them back; a read started after it is trusted again.
    public func forget(channels: [String]) {
        let now = SavedOrder.next()
        drop(channels: Dictionary(channels.map { ($0, now) }, uniquingKeysWith: { first, _ in first }))
    }

    /// The same for channels a channel list no longer named, each with the moment that answer came.
    /// The list is applied later: entries read again in between stay. A read that overlaps the
    /// answer may be the older of the two, so there the loss wins, and one read, started after the
    /// answer, settles it: it brings the rows back if access has returned. Only rows really taken
    /// off cost that read, so a list that names the same losses again asks for nothing.
    func forget(channels lost: [String: Int]) {
        if drop(channels: lost) { refetch() }
    }

    /// Whether any shown row went.
    @discardableResult
    private func drop(channels lost: [String: Int]) -> Bool {
        guard !retired, !lost.isEmpty else { return false }
        for (channelID, lostAt) in lost {
            let id = channelID.lowercased()
            channelRemovedAt[id] = max(lostAt, channelRemovedAt[id] ?? 0)
        }
        guard let current = rows else { return false }
        let left = current.filter { askedAt[$0.id] ?? 0 > channelRemovedAt[$0.channelID.lowercased()] ?? 0 }
        guard left.count < current.count else { return false }
        let kept = Set(left.map(\.id))
        self.lost.formUnion(current.filter { !kept.contains($0.id) }.map { $0.channelID.lowercased() })
        rows = left
        return true
    }

    /// Ends the list with its session or workspace: reads and removals already on their way drop
    /// their answers instead of touching the next account's state.
    public func retire() {
        retired = true
        generation += 1
        timer?.cancel()
        (rows, nextCursor, refused, omitted, lost) = (nil, nil, [], [], [])
    }

    private func rememberPendingChange(_ message: FeedMessage) {
        guard loading || loadingMore else {
            // The next read starts after these changes and brings them itself.
            pendingChanges.removeAll()
            return
        }
        if let kept = pendingChanges[message.id], kept.version >= message.version { return }
        pendingChanges[message.id] = message
    }

    /// The server's page items as the list may admit them now, with live changes that arrived
    /// while the request was out and with any newer copy already on screen kept over a stale read.
    private func liveAdjusted(
        _ payloads: [Operations.SavedMessageList.Output.Ok.Body.JsonPayload.ItemsPayloadPayload],
        readAt: Int
    ) -> [SavedMessage] {
        let shown = Dictionary((rows ?? []).map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        return payloads.compactMap(Self.item).filter { item in
            channelRemovedAt[item.channelID.lowercased()] ?? 0 <= readAt
        }.map { item in
            let (saves, id) = (channelSaves(item.channelID), item.channelID.lowercased())
            lost.remove(id)
            saves.noteListed(item.id, readAt: readAt)
            if saves.isOpen(since: readAt) { refused.remove(id) } else { leaveOut(id) }
            var item = item
            if let change = pendingChanges[item.id], change.version > item.message.version {
                item = item.replacingMessage(change)
            }
            if let existing = shown[item.id], existing.message.version > item.message.version {
                item = item.replacingMessage(existing.message)
            }
            return item
        }
    }

    /// [page] after [list], without a second copy of a message already shown: a save made while
    /// paging shifts the pages by one. When the shifted copy is the newer one, it updates the row
    /// already shown instead of disappearing with the duplicate.
    public nonisolated static func appending(_ page: [SavedMessage], to list: [SavedMessage]) -> [SavedMessage] {
        var result = list
        var positions = Dictionary(list.enumerated().map { ($0.element.id, $0.offset) }, uniquingKeysWith: { first, _ in first })
        for item in page {
            if let index = positions[item.id] {
                if item.message.version > result[index].message.version { result[index] = item }
            } else {
                positions[item.id] = result.count
                result.append(item)
            }
        }
        return result
    }

    private func loadNames() async {
        // It starts beside a page, and the refusal can be heard before it does.
        guard !watch.isRefused() else { return }
        let askedAt = SavedOrder.next()
        do {
            let members = try await client.workspaceListMembers(path: .init(slug: workspaceSlug)).ok.body.json
            guard !retired, watch.maySpeak(askedAt) else { return }
            names = Dictionary(members.map { ($0.userId, $0.name) }, uniquingKeysWith: { first, _ in first })
        } catch {
            if ChannelDirectory.isRefusal(error) { onRefused(askedAt) }
        }
    }

    private nonisolated static func item(
        _ payload: Operations.SavedMessageList.Output.Ok.Body.JsonPayload.ItemsPayloadPayload
    ) -> SavedMessage? {
        let message = payload.message
        guard let seq = Int64(message.seq) else { return nil }
        return SavedMessage(
            savedAt: payload.savedAt, channelID: payload.channel.id, channelKind: .init(serverType: payload.channel._type),
            channelName: payload.channel.name,
            message: FeedMessage(
                id: message.id, clientMsgId: message.clientMsgId.lowercased(), seq: seq, authorId: message.authorId,
                body: message.body, createdAt: message.createdAt, editedAt: message.editedAt,
                deletedAt: message.deletedAt, deletedByModerator: message.deletedByModerator,
                version: message.version, forwarded: ForwardedOriginal(message.forwarded)))
    }
}

private func isCancellation(_ error: any Error) -> Bool {
    if error is CancellationError { return true }
    if let error = error as? ClientError { return isCancellation(error.underlyingError) }
    return (error as? URLError)?.code == .cancelled
}
