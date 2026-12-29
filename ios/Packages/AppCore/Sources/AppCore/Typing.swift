import Foundation
import Observation

/// How often the phone tells that its user types in one channel (`TYPING_SEND_INTERVAL_MS` in
/// packages/contracts/src/realtime.ts): a throttle, not a debounce, which would be silent while somebody types on.
struct TypingThrottle {
    static let interval: Duration = .seconds(3)

    private var attempts = 0
    /// The newest try, as long as it has no result.
    private var current: (number: Int, at: ContinuousClock.Instant)?
    /// When the last packet was written.
    private var writtenAt: ContinuousClock.Instant?
    /// The tries up to this one are of a message that is sent.
    private var settled = 0

    /// The user typed. A number: tell the server now, and say here what came of it.
    mutating func typed(at now: ContinuousClock.Instant) -> Int? {
        // Of a try that waits too, or every letter would begin another. After the interval a new one takes its place.
        for past in [writtenAt, current?.at] {
            if let past, now - past < Self.interval { return nil }
        }
        attempts += 1
        current = (attempts, now)
        return attempts
    }

    /// The packet of try [number] was written: the interval begins now, not at the key press. A try that began
    /// meanwhile would come too soon after it.
    mutating func written(_ number: Int, at now: ContinuousClock.Instant) {
        guard number > settled else { return }
        (current, writtenAt) = (nil, now)
    }

    /// The packet of try [number] did not go: the next letter tries again.
    mutating func failed(_ number: Int) {
        if isCurrent(number) { current = nil }
    }

    /// The message is sent: the next letter begins another.
    mutating func reset() { (current, writtenAt, settled) = (nil, nil, attempts) }

    func isCurrent(_ number: Int) -> Bool { current?.number == number }
}

/// Somebody typing in a channel, whose name is known.
public struct Typist: Equatable, Identifiable, Sendable {
    public let id: String
    public let name: String
}

/// What the line says: two names in full, then how many more, as on the web.
public enum TypingLine: Equatable, Sendable {
    case one(String)
    case two(String, String)
    case many(String, String, others: Int)

    /// nil: nobody.
    public init?(_ names: [String]) {
        switch names.count {
        case 0: return nil
        case 1: self = .one(names[0])
        case 2: self = .two(names[0], names[1])
        default: self = .many(names[0], names[1], others: names.count - 2)
        }
    }
}

/// Tells the server that the user types, over the connection it was made for. The question is asked right before the
/// packet goes; false: it did not go.
typealias SendTyping = @MainActor (_ isWanted: @escaping @MainActor @Sendable () -> Bool) async -> Bool

/// Typing in one channel, both ways (UL-986). Nothing of it is stored, read from the server or made up for after a
/// reconnect.
///
/// The others: `typing` shows a person for five seconds (`TYPING_EXPIRES_AFTER_MS`), a further one goes on from there,
/// and their `message:new` ends it. The feed decides when anything is heard at all.
///
/// The user: `TypingThrottle`, one for the channel's field and those of its threads, in every window.
@MainActor
@Observable
final class ChannelTyping {
    static let lifetime: Duration = .seconds(5)
    static let speechPause: Duration = .seconds(10)

    /// Lowercased, in the order they began: a repeat does not move a name under the reader's eyes.
    private(set) var ids: [String] = []
    @ObservationIgnored private var expiries: [String: ContinuousClock.Instant] = [:]
    @ObservationIgnored private var timer: Task<Void, Never>?
    /// When VoiceOver last named a person.
    @ObservationIgnored private var spoken: [String: ContinuousClock.Instant] = [:]
    @ObservationIgnored private var throttle = TypingThrottle()
    private let clock: any PauseClock

    init(clock: any PauseClock) { self.clock = clock }

    // MARK: the others

    func heard(_ userID: String) {
        let id = userID.lowercased()
        if expiries.updateValue(clock.now + Self.lifetime, forKey: id) == nil { ids.append(id) }
        // A new expiry is the latest of all, so a pause under way is never too long.
        if timer == nil { startTimer() }
    }

    /// Their message came.
    func wrote(_ userID: String) { remove([userID.lowercased()]) }

    func clear() { remove(ids) }

    private func remove(_ gone: [String]) {
        for id in gone { expiries[id] = nil }
        if ids.contains(where: gone.contains) { ids.removeAll(where: gone.contains) }
        guard ids.isEmpty else { return }
        timer?.cancel()
        timer = nil
    }

    private func startTimer() {
        guard let next = expiries.values.min() else { return }
        timer = Task { [weak self, clock] in
            await clock.pause(until: next)
            guard !Task.isCancelled, let self else { return }
            timer = nil
            let now = clock.now
            remove(expiries.filter { $0.value <= now }.map(\.key))
            startTimer()
        }
    }

    /// The names for VoiceOver when the line of [old] became that of [typists]: only if somebody joined it, and nobody
    /// twice in ten seconds, whichever window asks.
    func toSpeak(_ typists: [Typist], after old: [Typist]) -> [String] {
        let shown = Set(old.map(\.id))
        guard typists.contains(where: { !shown.contains($0.id) }) else { return [] }
        let now = clock.now
        spoken = spoken.filter { now - $0.value < Self.speechPause }
        let due = typists.filter { spoken[$0.id] == nil }
        for typist in due { spoken[typist.id] = now }
        return due.map(\.name)
    }

    // MARK: the user

    /// The user added text. [send] asks right before the packet goes whether it still should: not if [isAllowed] has
    /// become false, a message was sent or a newer packet took its place.
    func typed(
        while isAllowed: @escaping @MainActor @Sendable () -> Bool,
        send: @escaping SendTyping
    ) {
        guard isAllowed(), let number = throttle.typed(at: clock.now) else { return }
        Task {
            if await send({ self.throttle.isCurrent(number) && isAllowed() }) {
                throttle.written(number, at: clock.now)
            } else {
                throttle.failed(number)
            }
        }
    }

    func sent() { throttle.reset() }
}

extension MessageFeed {
    /// Who types here now, as far as their names are known. Nobody where nothing can be written.
    public var typists: [Typist] {
        guard canSend, !isClosed, !isArchived() else { return [] }
        return typing.ids.compactMap { id in
            let name = names[id] ?? names.first { $0.key.lowercased() == id }?.value
            return name.map { Typist(id: id, name: $0) }
        }
    }

    /// The names VoiceOver should say when the line changed from [old]: see `ChannelTyping.toSpeak`.
    public func typistsToSpeak(after old: [Typist]) -> [String] { typing.toSpeak(typists, after: old) }
}

extension ChannelDirectory {
    /// What the person entered in the field of [feed], or of a [thread] in it, and nothing else: a restored draft, a
    /// picked mention or a press on the formatting bar is not typing. [token] as in `setComposerText`.
    public func take(_ text: String, in feed: MessageFeed, thread: ThreadComposer? = nil, editing token: Int?) {
        let field: any ComposerDraft = thread ?? feed
        let previous = field.draft.utf16.count
        field.setComposerText(text, editing: token)
        // SwiftUI does not say what kind of input it was, so, as on the web in that case, a longer draft counts.
        guard field.draft.utf16.count > previous,
            // A closed channel ends this for good, also when it is open again.
            let opening = ChannelBound(true, over: feed), let send = typingSender(feed.channelID)
        else { return }
        // Asked now and right before the write: by then the field may be blank, or show an edit.
        feed.typing.typed(
            while: { [weak self] in
                opening.shown == true && field.changes.edit == nil && !field.draft.allSatisfy(\.isWhitespace)
                    && self?.takesTyping(feed) == true
            }, send: send)
    }
}
