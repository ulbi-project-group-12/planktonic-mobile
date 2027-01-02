import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// A pinned message of a channel (UL-248), the newest pin first in the server's list.
public struct ChannelPin: Equatable, Identifiable, Sendable {
    public let channelID: String
    public let messageID: String
    public let pinnedByID: String
    public let pinnedAt: Date
    public var message: FeedMessage

    public var id: String { messageID }

    public init(channelID: String, messageID: String, pinnedByID: String, pinnedAt: Date, message: FeedMessage) {
        self.channelID = channelID
        self.messageID = messageID
        self.pinnedByID = pinnedByID
        self.pinnedAt = pinnedAt
        self.message = message
    }
}

/// How long the server wants no lists of pins, or of saved messages, after a 429 (UL-1050, UL-1057). The limit is the
/// user's: the feeds of one sign-in share the one of the pins through their `Outbox`, and `ChannelDirectory` keeps the
/// one of the saved messages.
@MainActor
final class ListsPause {
    private var until: ContinuousClock.Instant?

    /// The server's whole time, but never so short that lists would be asked for one after the other. False: not a 429.
    @discardableResult
    func hold(after error: any Error, on clock: any PauseClock) -> Bool {
        guard let api = error.apiError, api.status == 429 else { return false }
        hold(until: clock.now + max(api.limitedFor, .seconds(1)))
        return true
    }

    func hold(until time: ContinuousClock.Instant) { until = max(time, until ?? time) }

    func end(after now: ContinuousClock.Instant) -> ContinuousClock.Instant? {
        until.flatMap { $0 > now ? $0 : nil }
    }

    /// [action] at its end as it is now. It has to look again: another 429 can have made it longer.
    func whenOver(_ clock: any PauseClock, _ action: @escaping @MainActor () -> Void) -> Task<Void, Never> {
        Task {
            if let end = end(after: clock.now) { await clock.pause(until: end) }
            if !Task.isCancelled { action() }
        }
    }
}

/// The pins of one open channel: the panel's list and the ids behind the feed rows' pin marks.
/// Like the web's shared query, the list is patched for a live event at once and then fetched
/// again, because events can arrive out of order; only a list that loaded is patched.
///
/// The order of asking decides between reads, events and presses (`SavedOrder`, UL-1050). One read counts at a time and
/// at most one waits behind it; what was heard since it was asked for lies over its answer. After a 403 or 404, of
/// the pins or of the channel, nothing shows until a read asked for later succeeds. After a 429 no list is
/// asked for before the server's time, but a press still goes out: the reader is owed an answer now.
@MainActor
@Observable
public final class ChannelPins {
    /// Why a press changed nothing, or may not have; the window it was made in says it once.
    public enum Notice: Equatable, Sendable {
        case pinFailed, unpinFailed
        /// Nobody can pin here: archived meanwhile.
        case forbidden
        case messageNotFound
        /// The answer was lost, and no list has told what became of it.
        case unclear
    }

    /// Of one message, as heard last: nil when it is not pinned.
    struct Heard {
        let at: Int
        /// Of the answer to a press: when it was made. Between two answers the later press decides.
        let askedAt: Int
        let pin: ChannelPin?
    }

    private struct Reading {
        let askedAt: Int
        let task: Task<Void, Never>
    }

    @MainActor
    private final class Press {
        let messageID: String
        let on: Bool
        let at = SavedOrder.next()
        /// News of the message came since, an event or a list: the server may have done it already, so it cannot
        /// answer for another press. The news can be of somebody else's change: a lost answer is still told.
        var isDone = false
        /// A later press on the message has succeeded: what became of this one is no news.
        var isMoot = false
        /// When its answer was lost: a list asked for later tells what became of it.
        var lostAt: Int?
        /// When the message was pressed again: a list asked for after that does not tell which press it shows.
        var overtakenAt: Int?
        /// Where it was made, and made again while it was out.
        var windows: Set<UUID>

        init(_ messageID: String, on: Bool, in window: UUID) {
            (self.messageID, self.on, windows) = (messageID, on, [window])
        }

        var failure: Notice { on ? .pinFailed : .unpinFailed }
    }

    /// The server's list, newest pin first; nil until a load succeeds, and again after a refusal.
    public private(set) var pins: [ChannelPin]? {
        didSet { if pins == nil { unconfirmed.settle() } }
    }
    @ObservationIgnored private var unconfirmed = UnconfirmedRows()
    /// Without a connection no loss is heard.
    @ObservationIgnored var isConnected: @MainActor () -> Bool = { true }
    public private(set) var loading = false
    public private(set) var loadFailure: WorkspaceFailure?
    /// What was not told yet, by the window of the press.
    public internal(set) var notices: [UUID: [Notice]] = [:]

    public let channelID: String
    private let client: Client
    @ObservationIgnored private weak var feed: MessageFeed?
    @ObservationIgnored private var pause = ListsPause()
    @ObservationIgnored private var clock: any PauseClock
    @ObservationIgnored private var reading: Reading?
    /// One more read once `reading` has ended or the pause is over.
    @ObservationIgnored private var isWanted = false
    @ObservationIgnored private var timer: Task<Void, Never>?
    /// The newest list that came. A press that succeeded does not count: access can be lost after it.
    @ObservationIgnored private var answeredAt = 0
    @ObservationIgnored private var isRefused = false
    /// Reads made because the rest of the channel can be read after a refusal.
    @ObservationIgnored private var triesAfterRefusal = 0
    /// Those that were refused with the channel.
    @ObservationIgnored private var tries = RefusedTries()
    @ObservationIgnored private(set) var heard: [String: Heard] = [:]
    /// The newest copy of every message that came here, whatever brought it: an older one must not take its place.
    @ObservationIgnored private(set) var copies: [String: (message: FeedMessage, order: Int)] = [:]
    @ObservationIgnored private var copyCount = 0
    @ObservationIgnored private(set) var deleted: [String: Int] = [:]
    /// When something was last forgotten to keep the three above small, or a refusal was heard: an answer asked for
    /// before that may be older than what was known.
    @ObservationIgnored private var forgotAt = 0
    /// In the order they were made.
    @ObservationIgnored private var presses: [Press] = []
    @ObservationIgnored private var retired = false
    /// Requests made so far, and answers handled; tests wait on them.
    @ObservationIgnored private(set) var traffic = (asked: 0, answered: 0, outdated: 0)
    /// For tests: the end of a pause is waited for.
    var isWaiting: Bool { timer != nil }

    private static let triesLimit = 3
    /// Smaller in tests.
    @ObservationIgnored var copiesLimit = 1000
    /// Of `heard` and of `deleted`, as on Android.
    @ObservationIgnored var heardLimit = 500

    public init(client: Client, channelID: String, clock: any PauseClock = SystemPauseClock()) {
        self.client = client
        self.channelID = channelID
        self.clock = clock
    }

    /// The feed these pins belong to: refusals of either count for both.
    func attach(to feed: MessageFeed?, pause: ListsPause) { (self.feed, self.pause) = (feed, pause) }

    /// Ids of the pinned messages, for the row mark and the Pin/Unpin menu choice.
    public var pinnedIDs: Set<String> {
        Set((pins ?? []).map(\.messageID))
    }

    public var count: Int { pins?.count ?? 0 }

    public func isPinned(_ messageID: String) -> Bool {
        pins?.contains { $0.messageID == messageID } ?? false
    }

    // MARK: reading

    /// The reader asks: the panel opened, or "Try again". Joins a read that is out, and returns when nothing is
    /// being read. It goes on when the panel closes.
    public func load() async {
        if reading == nil {
            renewTries()
            want()
        }
        await idle()
    }

    /// Events may have been missed (a visit begins, the socket or the channel is back): an answer asked for before
    /// may lack them.
    public func refetch() {
        guard !gaveUp else { return }
        triesAfterRefusal = 0
        // During a pause nothing could take its place now.
        if pauseEnd == nil { drop() }
        want()
    }

    /// What was read before may name what was lost since (`UnconfirmedRows`). A read from before the connect says nothing,
    /// and may never end: another one takes its place. [reads]: the channel can be read now.
    func connected(reads: Bool) {
        guard !retired else { return }
        let goesNow = unconfirmed.connected(hasRows: pins != nil, isShown: reads && feed?.isOnScreen ?? true, on: clock) {
            [weak self] in self?.takeOut()
        }
        reading?.task.cancel()
        drop()
        if reads, !gaveUp {
            triesAfterRefusal = 0
            want()
        }
        if goesNow { takeOut() }
    }

    /// No read has confirmed the list. One that is out brings it back.
    private func takeOut() {
        pins = nil
        // Nothing is on its way that would end a spinner.
        if !loading, loadFailure == nil { loadFailure = .unavailable }
    }

    /// The feed is on screen again after something only covered it.
    func noteShown() {
        if isWanted, reading == nil { want() }
    }

    /// Refused with the channel again and again while the pages were let in: nothing is asked for until `renewTries`.
    var gaveUp: Bool { tries.isUsedUp }

    func renewTries() { (triesAfterRefusal, tries) = (0, RefusedTries()) }

    /// Given up: no list comes that somebody still waited for.
    private func forgetWish() {
        isWanted = false
        tellLost()
    }

    /// Until no read is out.
    func idle() async {
        while let reading { await reading.task.value }
    }

    private var pauseEnd: ContinuousClock.Instant? { pause.end(after: clock.now) }

    private func want() {
        guard !retired else { return }
        guard !gaveUp else { return forgetWish() }
        guard reading == nil else { return isWanted = true }
        // It would be refused too, and close the channel for longer: `noteChannelGranted` asks.
        guard feed?.accessRefused != true else { return isWanted = true }
        guard pauseEnd == nil else {
            isWanted = true
            // Nothing is on its way that would end a spinner.
            if pins == nil, loadFailure == nil { loadFailure = .unavailable }
            tellLost()
            return waitForThePause()
        }
        read()
    }

    private func read() {
        isWanted = false
        let askedAt = SavedOrder.next()
        // Its own task: the panel that asked may close.
        traffic.asked += 1
        let task = Task { [feed] in
            // Replaced before it left: the later one tells more, and is not this one's to end.
            guard reading?.askedAt == askedAt else { return traffic.asked -= 1 }
            // Another channel or a press may have met the limit since this was queued.
            guard pauseEnd == nil else {
                traffic.asked -= 1
                drop()
                return want()
            }
            defer { traffic.answered += 1 }
            do {
                let answer = try await client.pinsList(path: .init(channelId: channelID)).ok.body.json
                land(answer.pins.compactMap(Self.pin), askedAt: askedAt)
            } catch {
                fail(error, askedAt: askedAt, toldTo: feed)
            }
        }
        reading = Reading(askedAt: askedAt, task: task)
        loading = true
    }

    /// Its answer changes nothing any more.
    private func drop() { (reading, loading) = (nil, false) }

    private func land(_ list: [ChannelPin], askedAt: Int) {
        guard reading?.askedAt == askedAt else { return }
        drop()
        answeredAt = max(answeredAt, askedAt)
        guard askedAt > forgotAt else {
            traffic.outdated += 1
            return want()
        }
        for press in presses where press.at < askedAt { press.isDone = true }
        // What is shown may be newer than the answer.
        for pin in (pins ?? []) + list { keep(pin.message) }
        var shown = list.compactMap(withNewestCopy)
        for (messageID, news) in heard where news.at > askedAt {
            shown = news.pin.flatMap(withNewestCopy).map { Self.withPin(shown, $0) }
                ?? shown.filter { $0.messageID != messageID }
        }
        pins = shown
        unconfirmed.settle()
        loadFailure = nil
        isRefused = false
        renewTries()
        trim()
        // By the server's rows alone: an event over them may be somebody else's.
        let pinned = Set(list.map(\.messageID))
        for press in lostPresses(before: askedAt) {
            end(press)
            if pinned.contains(press.messageID) != press.on {
                tell(press, press.overtakenAt.map { $0 < askedAt } ?? false ? .unclear : press.failure)
            }
        }
        if isWanted { want() }
    }

    /// [feed]: the one it was asked for. It may be over by now, and is kept until the answer.
    private func fail(_ error: any Error, askedAt: Int, toldTo feed: MessageFeed?) {
        // Also of a read that another one has replaced.
        hold(after: error)
        if MessageFeed.closesChannel(error) {
            tries.noteRefused()
            return loseChannel(askedAt: askedAt, toldTo: feed)
        }
        // Of the account too: this list alone is hidden then.
        let isRefusal = ChannelDirectory.isRefusal(error) || error.isOfAccount
        guard reading?.askedAt == askedAt else {
            // The later one may have been answered before the access was lost, so the list goes now. One that is out goes
            // on: its success asks for another one.
            if isRefusal { refuse(WorkspaceFailure(error), askedAt: askedAt) }
            // The pause is this channel's news too, also when the later one has ended already.
            if error.apiError?.status == 429 { want() }
            return
        }
        drop()
        if isRefusal {
            refuse(WorkspaceFailure(error), askedAt: askedAt)
        } else {
            loadFailure = WorkspaceFailure(error)
            if unconfirmed.failed(isConnected: isConnected()) { takeOut() }
        }
        tellLost(before: askedAt)
        // The list shown may be wrong, so one read follows the pause.
        if isWanted || error.apiError?.status == 429 { want() }
    }

    /// The server's whole time after a 429, of a list or of a press.
    private func hold(after error: any Error) {
        guard pause.hold(after: error, on: clock) else { return }
        // The list that would tell is far off now, unless it is out already.
        tellLost(after: reading?.askedAt ?? 0)
    }

    private func waitForThePause() {
        guard timer == nil else { return }
        timer = Task { [weak self, pause, clock] in
            if let end = pause.end(after: clock.now) { await clock.pause(until: end) }
            guard !Task.isCancelled, let self else { return }
            timer = nil
            // Off screen it waits for the return, or every channel opened so far would ask at once.
            // Another 429 can have made the pause longer: then `want` waits again.
            if isWanted, reading == nil, feed?.isOnScreen ?? true { want() }
        }
    }

    // MARK: refusals

    /// Nothing shows until a read asked for from now on succeeds.
    private func hide(_ failure: WorkspaceFailure) {
        isRefused = true
        forgotAt = SavedOrder.next()
        pins = nil
        loadFailure = failure
    }

    /// The list was refused, but not the channel. When the feed can still read, the pins try again. One read more at once
    /// when a list asked for later had come: the refusal may be the older news.
    private func refuse(_ failure: WorkspaceFailure, askedAt: Int) {
        hide(failure)
        tellLost()
        guard triesAfterRefusal < Self.triesLimit else { return }
        feed?.rereadAccess()
        if answeredAt > askedAt { readAfterRefusal() }
    }

    /// A list or a press was refused with the channel: the whole of it closes, also when no more lists are asked for.
    private func loseChannel(askedAt: Int, toldTo feed: MessageFeed?) {
        if let feed { feed.noteRefused(askedAt: askedAt) } else { noteChannelRefused() }
    }

    /// The server refused the channel to any request. A list that is out may be older than that. None is asked for until
    /// the channel is let in: those of a closed channel would be refused too, and each refusal closes it anew.
    func noteChannelRefused() {
        drop()
        hide(.workspaceNotFound)
        tellLost()
    }

    /// The channel can be read.
    func noteChannelGranted() {
        tries.noteLetIn()
        if gaveUp { forgetWish() } else if isRefused { readAfterRefusal() }
    }

    private func readAfterRefusal() {
        // News that came during a refused read is a reason of its own.
        guard reading == nil, isWanted || triesAfterRefusal < Self.triesLimit else { return }
        triesAfterRefusal += 1
        want()
    }

    /// The feed is over (sign-out, another workspace, the channel removed): nothing stays, and late answers change
    /// nothing.
    func retire() {
        retired = true
        drop()
        timer?.cancel()
        timer = nil
        isWanted = false
        (heard, copies, deleted, presses) = ([:], [:], [:], [])
        pins = nil
        // A panel that is still open has nothing to wait for.
        loadFailure = .unavailable
        notices = [:]
    }

    // MARK: the reader's presses

    /// Pins the message (`PUT`, idempotent on the server). A loaded list takes the answer at once;
    /// the refetch after the write reconciles it with everyone else's changes. `notices` tells what went wrong.
    public func pin(messageID: String, in window: UUID) async { await press(Press(messageID, on: true, in: window)) }

    /// Removes the pin (`DELETE`, idempotent: an already unpinned message answers 204). A loaded
    /// list drops it at once and is then refetched like after a pin.
    public func unpin(messageID: String, in window: UUID) async { await press(Press(messageID, on: false, in: window)) }

    /// What the window has to tell now; it is not told again.
    @discardableResult
    public func takeNotices(in window: UUID, first count: Int = .max) -> [Notice] {
        let all = notices.removeValue(forKey: window) ?? []
        if all.count > count { notices[window] = Array(all.dropFirst(count)) }
        return Array(all.prefix(count))
    }

    private func tell(_ press: Press, _ notice: Notice) {
        guard !press.isMoot else { return }
        for window in press.windows { notices[window, default: []].append(notice) }
    }

    private func press(_ press: Press) async {
        guard !retired else { return }
        tries.allowOne()
        let earlier = presses.filter { $0.messageID == press.messageID }
        // Only the newest press, still out and with no news since, can answer for this one too.
        if let out = earlier.last, out.on == press.on, out.overtakenAt == nil, out.lostAt == nil, !out.isDone {
            return out.windows.formUnion(press.windows)
        }
        for out in earlier where out.overtakenAt == nil { out.overtakenAt = press.at }
        presses.append(press)
        // Its own task: it goes on when the screen is left.
        traffic.asked += 1
        await Task { [feed] in
            defer { traffic.answered += 1 }
            do {
                done(press, try await send(press))
            } catch {
                fail(press, error, toldTo: feed)
            }
        }.value
        await idle()
    }

    private func send(_ press: Press) async throws -> ChannelPin? {
        let (channelID, messageID) = (channelID, press.messageID)
        guard press.on else {
            _ = try await client.pinsUnpin(path: .init(channelId: channelID, messageId: messageID)).noContent
            return nil
        }
        return Self.pin(try await client.pinsPin(path: .init(channelId: channelID, messageId: messageID)).ok.body.json)
    }

    private func end(_ press: Press) {
        presses.removeAll { $0 === press }
    }

    private func done(_ press: Press, _ pin: ChannelPin?) {
        end(press)
        for older in presses where older.messageID == press.messageID && older.at < press.at { older.isMoot = true }
        // Of an event heard since the press nobody knows whether it came before; the read tells.
        let isOvertaken = max(heard[press.messageID]?.askedAt ?? 0, forgotAt) > press.at
        // News of now: a list asked for since the press may have been read before the change.
        if !isOvertaken, pin != nil || !press.on { hear(press.messageID, pin, askedAt: press.at) }
        want()
    }

    private func fail(_ press: Press, _ error: any Error, toldTo feed: MessageFeed?) {
        hold(after: error)
        if MessageFeed.closesChannel(error) {
            end(press)
            if !retired { tell(press, press.failure) }
            return loseChannel(askedAt: press.at, toldTo: feed)
        }
        guard !retired else { return }
        let (status, code) = (error.apiError?.status, error.apiError?.code ?? "")
        if !error.neverLeft, status.map({ $0 >= 500 || $0 == 408 }) ?? true {
            // The server may have done it all the same.
            press.lostAt = SavedOrder.next()
            return want()
        }
        end(press)
        switch status {
        case 403? where code.hasPrefix("pin."): tell(press, .forbidden)
        case 404? where code == "message.not_found": tell(press, .messageNotFound)
        default:
            tell(press, press.failure)
            // Without a connection nothing would come.
            if status == nil { return }
        }
        want()
    }

    private func lostPresses(after start: Int = 0, before end: Int = .max) -> [Press] {
        presses.filter { press in press.lostAt.map { $0 > start && $0 < end } ?? false }
    }

    /// No list will tell what became of them.
    private func tellLost(after start: Int = 0, before end: Int = .max) {
        for press in lostPresses(after: start, before: end) {
            self.end(press)
            tell(press, .unclear)
        }
    }

    // MARK: what the channel tells

    /// The list with [pin] in its place, the newest first, and no other copy of its message.
    public nonisolated static func withPin(_ list: [ChannelPin], _ pin: ChannelPin) -> [ChannelPin] {
        var others = list.filter { $0.messageID != pin.messageID }
        others.insert(pin, at: others.firstIndex { $0.pinnedAt <= pin.pinnedAt } ?? others.count)
        return others
    }

    /// `pin:added` for this channel. The patch makes the change instant, the refetch makes it right. The socket
    /// hands events over one at a time, so nothing here waits for the read.
    public func applyPinAdded(_ pin: ChannelPin) {
        guard pin.channelID.caseInsensitiveCompare(channelID) == .orderedSame else { return }
        applyEvent(pin.messageID, pin)
    }

    /// `pin:removed` for this channel.
    public func applyPinRemoved(messageID: String) {
        applyEvent(messageID, nil)
    }

    private func applyEvent(_ messageID: String, _ pin: ChannelPin?) {
        for press in presses where press.messageID == messageID { press.isDone = true }
        hear(messageID, pin)
        renewTries()
        want()
    }

    private func hear(_ messageID: String, _ pin: ChannelPin?, askedAt: Int? = nil) {
        defer { trim() }
        let now = SavedOrder.next()
        heard[messageID] = Heard(at: now, askedAt: askedAt ?? now, pin: pin)
        for shown in pins ?? [] where shown.messageID == messageID { keep(shown.message) }
        if let pin { keep(pin.message) }
        guard let current = pins else { return }
        pins = pin.flatMap(withNewestCopy).map { Self.withPin(current, $0) }
            ?? current.filter { $0.messageID != messageID }
    }

    /// `message:updated`: the pinned copy is replaced in place, but a late event never replaces a
    /// newer copy (the version only grows). An edit changes no pin, so nothing is read.
    public func applyMessageUpdated(_ message: FeedMessage) { learn([message]) }

    /// `message:deleted`: the server removes the pin in the delete transaction and sends no
    /// `pin:removed`, so the list drops it here and refetches.
    public func applyMessageDeleted(messageID: String) {
        noteDeleted(messageID)
        showNewestCopies(of: [messageID])
        trim()
    }

    /// Copies the server gave of messages of this channel: a page of the feed, an event, an answer.
    func learn(_ messages: [FeedMessage]) {
        for message in messages { keep(message) }
        showNewestCopies(of: Set(messages.map(\.id)))
        trim()
    }

    private func noteDeleted(_ messageID: String) {
        copyCount += 1
        deleted[messageID] = copyCount
    }

    private func showNewestCopies(of ids: Set<String>) {
        guard let current = pins, current.contains(where: { ids.contains($0.messageID) }) else { return }
        let next = current.compactMap(withNewestCopy)
        if next != current { pins = next }
        if next.count < current.count { want() }
    }

    private func keep(_ message: FeedMessage) {
        if message.deletedAt != nil { noteDeleted(message.id) }
        if let known = copies[message.id], known.message.version >= message.version { return }
        copyCount += 1
        copies[message.id] = (message, copyCount)
    }

    /// Only what races an answer matters: of too many the older half goes. The copies in the list stay there.
    private func trim() {
        func cut<Value>(_ all: inout [String: Value], to limit: Int, by order: (Value) -> Int) {
            guard all.count > limit else { return }
            let middle = all.values.map(order).sorted()[all.count / 2]
            all = all.filter { order($0.value) > middle }
            forgotAt = SavedOrder.next()
        }
        cut(&copies, to: copiesLimit) { $0.order }
        cut(&deleted, to: heardLimit) { $0 }
        cut(&heard, to: heardLimit) { $0.at }
    }

    /// The pin with the newest known copy of its message; nil when that one is deleted, which is final.
    private func withNewestCopy(_ pin: ChannelPin) -> ChannelPin? {
        guard deleted[pin.messageID] == nil, pin.message.deletedAt == nil else { return nil }
        guard let newer = copies[pin.messageID]?.message, newer.version > pin.message.version else { return pin }
        guard newer.deletedAt == nil else { return nil }
        var updated = pin
        updated.message = newer
        return updated
    }

    private nonisolated static func pin<P: RESTPin>(_ payload: P) -> ChannelPin? {
        guard let seq = Int64(payload.message.seq) else { return nil }
        let message = FeedMessage(
            id: payload.message.id, clientMsgId: payload.message.clientMsgId.lowercased(), seq: seq,
            authorId: payload.message.authorId, body: payload.message.body, createdAt: payload.message.createdAt,
            editedAt: payload.message.editedAt, deletedAt: payload.message.deletedAt,
            deletedByModerator: payload.message.deletedByModerator, version: payload.message.version,
            forwarded: ForwardedOriginal(payload.message.forwarded))
        return ChannelPin(
            channelID: payload.channelId, messageID: payload.messageId, pinnedByID: payload.pinnedById,
            pinnedAt: payload.pinnedAt, message: message)
    }
}

/// The message fields every generated pin payload shares. The generator makes a separate type per
/// operation; the small protocol lets the store convert the list and the pin answer the same way.
private protocol RESTPinMessage {
    associatedtype Forwarded: RESTForwarded
    var forwarded: Forwarded? { get }
    var id: String { get }
    var clientMsgId: String { get }
    var seq: String { get }
    var authorId: String { get }
    var body: String { get }
    var createdAt: Date { get }
    var editedAt: Date? { get }
    var deletedAt: Date? { get }
    var deletedByModerator: Bool { get }
    var version: Int { get }
}

private protocol RESTPin {
    associatedtype Message: RESTPinMessage
    var channelId: String { get }
    var messageId: String { get }
    var pinnedById: String { get }
    var pinnedAt: Date { get }
    var message: Message { get }
}

extension Operations.PinsList.Output.Ok.Body.JsonPayload.PinsPayloadPayload.MessagePayload: RESTPinMessage {}
extension Operations.PinsList.Output.Ok.Body.JsonPayload.PinsPayloadPayload: RESTPin {}
extension Operations.PinsPin.Output.Ok.Body.JsonPayload.MessagePayload: RESTPinMessage {}
extension Operations.PinsPin.Output.Ok.Body.JsonPayload: RESTPin {}
