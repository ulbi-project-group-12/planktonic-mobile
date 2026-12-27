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

/// How long the server wants no lists of pins after a 429 (UL-1050). The limit is the user's, so the feeds of one
/// sign-in share it through their `Outbox`.
@MainActor
final class PinsPause {
    private var until: ContinuousClock.Instant?

    func hold(until time: ContinuousClock.Instant) { until = max(time, until ?? time) }

    func end(after now: ContinuousClock.Instant) -> ContinuousClock.Instant? {
        until.flatMap { $0 > now ? $0 : nil }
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
    /// Why a press changed nothing, or may not have; the screen says it once.
    public enum Notice: Equatable, Sendable {
        case pinFailed, unpinFailed
        /// Nobody can pin here: archived meanwhile.
        case forbidden
        case messageNotFound
        /// The answer was lost, and no list has told what became of it.
        case unclear
    }

    /// Of one message, as heard last: nil when it is not pinned.
    private struct Heard {
        let at: Int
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
        /// An event says what was asked for, so the reader may press again. It can be somebody else's: a lost
        /// answer is still told.
        var isDone = false
        /// When its answer was lost: a list asked for later tells what became of it.
        var lostAt: Int?

        init(_ messageID: String, on: Bool) { (self.messageID, self.on) = (messageID, on) }

        var failure: Notice { on ? .pinFailed : .unpinFailed }
    }

    /// The server's list, newest pin first; nil until a load succeeds, and again after a refusal.
    public private(set) var pins: [ChannelPin]?
    public private(set) var loading = false
    public private(set) var loadFailure: WorkspaceFailure?
    public var notice: Notice?

    public let channelID: String
    private let client: Client
    @ObservationIgnored private weak var feed: MessageFeed?
    @ObservationIgnored private var pause = PinsPause()
    @ObservationIgnored private var clock: any PauseClock
    @ObservationIgnored private var reading: Reading?
    /// One more read once `reading` has ended or the pause is over.
    @ObservationIgnored private var isWanted = false
    @ObservationIgnored private var timer: Task<Void, Never>?
    /// When the list shown was asked for, and the newest request that the server answered in full.
    @ObservationIgnored private var listAt = 0
    @ObservationIgnored private var answeredAt = 0
    @ObservationIgnored private var isRefused = false
    /// Reads made because the rest of the channel can be read after a refusal.
    @ObservationIgnored private var triesAfterRefusal = 0
    @ObservationIgnored private var heard: [String: Heard] = [:]
    /// The newest copy of every message that came here, whatever brought it: an older one must not take its place.
    @ObservationIgnored private var copies: [String: (message: FeedMessage, order: Int)] = [:]
    @ObservationIgnored private var copyCount = 0
    @ObservationIgnored private var deleted: Set<String> = []
    @ObservationIgnored private var presses: [String: Press] = [:]
    @ObservationIgnored private var retired = false
    /// Requests made so far, and answers handled; tests wait on them.
    @ObservationIgnored private(set) var traffic = (asked: 0, answered: 0)
    /// For tests: the end of a pause is waited for.
    var isWaiting: Bool { timer != nil }

    private static let triesLimit = 3
    /// Smaller in tests.
    @ObservationIgnored var copiesLimit = 1000

    public init(client: Client, channelID: String, clock: any PauseClock = SystemPauseClock()) {
        self.client = client
        self.channelID = channelID
        self.clock = clock
    }

    /// The feed these pins belong to: refusals of either count for both.
    func attach(to feed: MessageFeed?, pause: PinsPause) { (self.feed, self.pause) = (feed, pause) }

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
            triesAfterRefusal = 0
            want()
        }
        await idle()
    }

    /// Events may have been missed (a visit begins, the socket or the channel is back): an answer asked for before
    /// may lack them.
    public func refetch() {
        triesAfterRefusal = 0
        // During a pause nothing could take its place now.
        if pauseEnd == nil { drop() }
        want()
    }

    /// The feed is on screen again after something only covered it.
    func noteShown() {
        if isWanted, reading == nil { want() }
    }

    /// Until no read is out.
    func idle() async {
        while let reading { await reading.task.value }
    }

    private var pauseEnd: ContinuousClock.Instant? { pause.end(after: clock.now) }

    private func want() {
        guard !retired else { return }
        guard reading == nil else { return isWanted = true }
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
        let (askedAt, access) = (SavedOrder.next(), feed?.accessMoment)
        // Its own task: the panel that asked may close.
        traffic.asked += 1
        let task = Task {
            defer { traffic.answered += 1 }
            do {
                let answer = try await client.pinsList(path: .init(channelId: channelID)).ok.body.json
                land(answer.pins.compactMap(Self.pin), askedAt: askedAt)
            } catch {
                fail(error, askedAt: askedAt, access: access)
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
        // What is shown may be newer than the answer.
        for pin in (pins ?? []) + list { keep(pin.message) }
        heard = heard.filter { $0.value.at > askedAt }
        var shown = list.compactMap(withNewestCopy)
        for (messageID, news) in heard {
            shown = news.pin.flatMap(withNewestCopy).map { Self.withPin(shown, $0) }
                ?? shown.filter { $0.messageID != messageID }
        }
        pins = shown
        loadFailure = nil
        (isRefused, triesAfterRefusal) = (false, 0)
        listAt = askedAt
        answeredAt = max(answeredAt, askedAt)
        // By the server's rows alone: an event over them may be somebody else's.
        let pinned = Set(list.map(\.messageID))
        for press in lostPresses(before: askedAt) {
            end(press)
            if pinned.contains(press.messageID) != press.on { notice = press.failure }
        }
        if isWanted { want() }
    }

    private func fail(_ error: any Error, askedAt: Int, access: [Int]?) {
        // Also of a read that another one has replaced.
        hold(after: error)
        guard reading?.askedAt == askedAt else { return }
        drop()
        if ChannelDirectory.isRefusal(error), answeredAt < askedAt {
            refuse(WorkspaceFailure(error), access: access)
        } else {
            loadFailure = WorkspaceFailure(error)
        }
        tellLost(before: askedAt)
        if isWanted { want() }
    }

    /// The server's whole time after a 429, of a list or of a press.
    private func hold(after error: any Error) {
        guard let api = error.apiError, api.status == 429 else { return }
        pause.hold(until: clock.now + api.limitedFor)
        // The list that would tell is far off now, unless it is out already.
        tellLost(after: reading?.askedAt ?? 0)
    }

    private func waitForThePause() {
        guard timer == nil else { return }
        timer = Task { [weak self, pause, clock] in
            // Another 429 can make it longer.
            while let end = pause.end(after: clock.now), !Task.isCancelled { await clock.pause(until: end) }
            guard !Task.isCancelled, let self else { return }
            timer = nil
            // Off screen it waits for the return, or every channel opened so far would ask at once.
            if isWanted, reading == nil, feed?.isOnScreen ?? true { want() }
        }
    }

    // MARK: refusals

    /// Nothing shows until a read asked for from now on succeeds.
    private func hide(_ failure: WorkspaceFailure) {
        isRefused = true
        pins = nil
        loadFailure = failure
        tellLost()
    }

    /// The pins, or a press on them, were refused: the rest of the channel hears it once, and its own read decides.
    private func refuse(_ failure: WorkspaceFailure, access: [Int]?) {
        let wasReading = reading != nil
        drop()
        hide(failure)
        let isOld = triesAfterRefusal == 0 && feed?.noteRefused(askedAt: access ?? []) == false
        if wasReading || isOld { readAfterRefusal() }
    }

    /// The server refused the channel to its feed, a mark, a reaction or a thread. Nobody knows here when that was
    /// asked for: a list that is out or shown may be newer, so one more read decides.
    func noteChannelRefused() {
        guard !retired else { return }
        let mayBeNewer = reading != nil || pins != nil
        drop()
        hide(.workspaceNotFound)
        if mayBeNewer { want() }
    }

    /// The channel can be read.
    func noteChannelGranted() {
        if isRefused { readAfterRefusal() }
    }

    private func readAfterRefusal() {
        guard reading == nil, triesAfterRefusal < Self.triesLimit else { return }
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
        (heard, copies, deleted, presses) = ([:], [:], [], [:])
        pins = nil
        // A panel that is still open has nothing to wait for.
        loadFailure = .unavailable
        notice = nil
    }

    // MARK: the reader's presses

    /// Pins the message (`PUT`, idempotent on the server). A loaded list takes the answer at once;
    /// the refetch after the write reconciles it with everyone else's changes. `notice` tells what went wrong.
    public func pin(messageID: String) async { await press(Press(messageID, on: true)) }

    /// Removes the pin (`DELETE`, idempotent: an already unpinned message answers 204). A loaded
    /// list drops it at once and is then refetched like after a pin.
    public func unpin(messageID: String) async { await press(Press(messageID, on: false)) }

    private func press(_ press: Press) async {
        guard !retired else { return }
        if let out = presses[press.messageID], out.on == press.on, !out.isDone { return }
        presses[press.messageID] = press
        let access = feed?.accessMoment
        // Its own task: it goes on when the screen is left.
        traffic.asked += 1
        await Task {
            defer { traffic.answered += 1 }
            do {
                done(press, try await send(press))
            } catch {
                fail(press, error, access: access)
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
        if presses[press.messageID] === press { presses[press.messageID] = nil }
    }

    private func done(_ press: Press, _ pin: ChannelPin?) {
        guard !retired else { return }
        end(press)
        answeredAt = max(answeredAt, press.at)
        // Of a list asked for or an event heard since the press nobody knows whether it came before; the read tells.
        let isOvertaken = max(listAt, heard[press.messageID]?.at ?? 0) > press.at
        if !isOvertaken, pin != nil || !press.on { hear(press.messageID, pin, at: press.at) }
        want()
    }

    private func fail(_ press: Press, _ error: any Error, access: [Int]?) {
        hold(after: error)
        guard !retired else { return }
        let (status, code) = (error.apiError?.status, error.apiError?.code ?? "")
        if !error.neverLeft, status.map({ $0 >= 500 || $0 == 408 }) ?? true {
            // The server may have done it all the same.
            press.lostAt = SavedOrder.next()
            return want()
        }
        end(press)
        switch status {
        case 403? where code.hasPrefix("pin."): notice = .forbidden
        case 404? where code == "message.not_found": notice = .messageNotFound
        case 403?, 404?:
            notice = press.failure
            if answeredAt < press.at { return refuse(WorkspaceFailure(error), access: access) }
        default:
            notice = press.failure
            // After a 429 nothing is asked for, and without a connection nothing would come.
            if status == 429 || status == nil { return }
        }
        want()
    }

    private func lostPresses(after start: Int = 0, before end: Int = .max) -> [Press] {
        presses.values.filter { press in press.lostAt.map { $0 > start && $0 < end } ?? false }
    }

    /// No list will tell what became of them.
    private func tellLost(after start: Int = 0, before end: Int = .max) {
        for press in lostPresses(after: start, before: end) {
            self.end(press)
            notice = .unclear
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
        guard !retired, pin.channelID.caseInsensitiveCompare(channelID) == .orderedSame else { return }
        applyEvent(pin.messageID, pin)
    }

    /// `pin:removed` for this channel.
    public func applyPinRemoved(messageID: String) {
        if !retired { applyEvent(messageID, nil) }
    }

    private func applyEvent(_ messageID: String, _ pin: ChannelPin?) {
        if let press = presses[messageID], press.on == (pin != nil) { press.isDone = true }
        hear(messageID, pin, at: SavedOrder.next())
        want()
    }

    private func hear(_ messageID: String, _ pin: ChannelPin?, at moment: Int) {
        heard[messageID] = Heard(at: moment, pin: pin)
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
        guard !retired else { return }
        deleted.insert(messageID)
        showNewestCopies(of: [messageID])
    }

    /// Copies the server gave of messages of this channel: a page of the feed, an event, an answer.
    func learn(_ messages: [FeedMessage]) {
        guard !retired else { return }
        for message in messages { keep(message) }
        showNewestCopies(of: Set(messages.map(\.id)))
    }

    private func showNewestCopies(of ids: Set<String>) {
        guard let current = pins, current.contains(where: { ids.contains($0.messageID) }) else { return }
        let next = current.compactMap(withNewestCopy)
        if next != current { pins = next }
        if next.count < current.count { want() }
    }

    private func keep(_ message: FeedMessage) {
        if message.deletedAt != nil { deleted.insert(message.id) }
        if let known = copies[message.id], known.message.version >= message.version { return }
        copyCount += 1
        copies[message.id] = (message, copyCount)
        guard copies.count > copiesLimit else { return }
        // Only what races an answer matters: the older half goes. Those in the list are kept there too.
        let middle = copies.values.map(\.order).sorted()[copies.count / 2]
        copies = copies.filter { $0.value.order > middle }
    }

    /// The pin with the newest known copy of its message; nil when that one is deleted, which is final.
    private func withNewestCopy(_ pin: ChannelPin) -> ChannelPin? {
        guard !deleted.contains(pin.messageID), pin.message.deletedAt == nil else { return nil }
        guard let newer = copies[pin.messageID]?.message, newer.version > pin.message.version else { return pin }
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
