import APIClient
import Foundation
import Observation

/// One chip under a message (`MessageReactionSchema` in packages/contracts/src/reaction.ts).
public struct Reaction: Equatable, Identifiable, Sendable {
    /// As the server sent it: with and without a variation selector are two reactions.
    public let emoji: String
    public let count: Int
    /// The reader is one of them.
    public let mine: Bool

    public var id: String { emoji }

    public init(emoji: String, count: Int, mine: Bool) {
        self.emoji = emoji
        self.count = count
        self.mine = mine
    }

    /// What the picker offers, the web's set in its order (`REACTION_EMOJIS`).
    public static let offered = [
        "👍", "👎", "❤️", "😂", "🎉", "🙏", "👀", "🔥", "🚀", "✅", "❌", "🤔", "😮", "😢", "👏", "💯",
    ]
}

extension [Reaction] {
    /// The chips after the reader puts [emoji] ([on]) or takes it back (the web's `toggleReaction`).
    /// Putting what is there and taking back what is not change nothing, as on the server.
    func toggling(_ emoji: String, on: Bool) -> [Reaction] {
        let index = firstIndex { $0.emoji == emoji }
        guard (index.map { self[$0].mine } ?? false) != on else { return self }
        guard let index else { return self + [Reaction(emoji: emoji, count: 1, mine: true)] }
        var chips = self
        let count = chips[index].count + (on ? 1 : -1)
        if count > 0 {
            chips[index] = Reaction(emoji: emoji, count: count, mine: on)
        } else {
            chips.remove(at: index)
        }
        return chips
    }

    /// Whether the reader has [emoji] here.
    func has(_ emoji: String) -> Bool { contains { $0.emoji == emoji && $0.mine } }

    fileprivate var counts: [ReactionCount] { map { ReactionCount(emoji: $0.emoji, count: $0.count) } }
}

/// A chip without `mine`, which `reaction:changed` does not know.
struct ReactionCount: Equatable, Sendable {
    let emoji: String
    let count: Int
}

/// `reaction:changed` (UL-247): somebody put or took back [emoji]; [counts] has every chip after it.
struct ReactionChange: Sendable {
    let messageID: String
    let actorID: String
    let emoji: String
    /// Whether the actor has [emoji], read together with the counts.
    let actorReacted: Bool
    let counts: [ReactionCount]
}

/// The reactions of one channel's messages (UL-601), owned by its `MessageFeed`.
///
/// They are kept apart from the messages: a reaction does not change the `version`, and only a history
/// read brings the chips. `confirmed` is what the server said last; the reader's taps without an answer
/// lie over it, so a refused one leaves nothing to take back. Taps go out one after another.
///
/// Answers and events race. Every change heard here has its moment, and an answer to a request sent
/// before it takes the change over its own chips (the web's rule of UL-903). Where the order cannot be
/// told, the feed reads the message again (`doubtful`).
@MainActor
@Observable
public final class ChannelReactions {
    public enum Notice: Equatable, Sendable {
        case failed
        /// Nobody can react here: archived meanwhile, or the other person of a direct message left.
        case forbidden
        case messageNotFound
    }

    private struct Toggle {
        let number: Int
        let messageID: String
        let emoji: String
        let on: Bool
        /// When its request went out; nil: it waits for its turn.
        var sentAt: Int?
        /// Another change of the message was heard while the request was out: which came first is not known.
        var disturbed = false
        /// The counts of its own `reaction:changed`, when that came before the answer.
        var echo: [ReactionCount]?
    }

    /// The last change heard of one message.
    private struct Heard {
        var at: Int
        var counts: [ReactionCount]
        /// The emoji whose request was out: whether the count has the reader in it is not known.
        var uncertain: String?
        /// What the reader has, as far as a change said so, and when.
        var own: [String: (at: Int, mine: Bool)] = [:]
    }

    /// Why a tap was not saved; the screen says it once.
    public var notice: Notice?

    /// Only messages whose own marks are known, from a read, an answer or their first moment. One that is
    /// not here shows no chips, since a tap goes by the mark.
    private var confirmed: [String: [Reaction]] = [:]
    private var queue: [Toggle] = []

    @ObservationIgnored private var heard: [String: Heard] = [:]
    /// Messages to be read again, by when that became known.
    @ObservationIgnored private var doubts: [String: Int] = [:]
    /// Counts the changes heard.
    @ObservationIgnored private(set) var moment = 0
    /// The last refusal, or the last time that changes were forgotten: a page asked for before it may
    /// lack what nobody remembers.
    @ObservationIgnored private var readableFrom = 0
    @ObservationIgnored private var toggles = 0
    @ObservationIgnored private var runner: Task<Void, Never>?
    @ObservationIgnored private var retired = false
    @ObservationIgnored weak var feed: MessageFeed?
    private let client: Client
    private let channelID: String
    private let readerID: String

    init(client: Client, channelID: String, readerID: String) {
        self.client = client
        self.channelID = channelID
        self.readerID = readerID
    }

    /// The chips of a message with the reader's taps over them.
    func shown(_ messageID: String) -> [Reaction] {
        queue.reduce(confirmed[messageID] ?? []) { chips, toggle in
            toggle.messageID == messageID ? chips.toggling(toggle.emoji, on: toggle.on) : chips
        }
    }

    // MARK: the reader's taps

    /// Puts [emoji] on the message, or takes it back if the reader has it.
    func toggle(_ emoji: String, on messageID: String) {
        guard !retired else { return }
        toggles += 1
        queue.append(
            Toggle(number: toggles, messageID: messageID, emoji: emoji, on: !shown(messageID).has(emoji)))
        guard runner == nil else { return }
        runner = Task {
            while let next = queue.first {
                await perform(next)
                if !doubtful.isEmpty { feed?.rereadDoubtful() }
            }
            runner = nil
        }
    }

    private func perform(_ toggle: Toggle) async {
        guard let feed, feed.takesReactions else {
            queue = []
            notice = .forbidden
            return
        }
        guard feed.confirmed(toggle.messageID)?.deletedAt == nil else {
            queue.removeFirst()
            return
        }
        let sentAt = moment
        queue[0].sentAt = sentAt
        let access = feed.accessMoment
        let answer: Result<[Reaction], any Error>
        do { answer = .success(try await send(toggle)) } catch { answer = .failure(error) }
        // Retired or refused meanwhile: the queue was dropped.
        guard let sent = queue.first, sent.number == toggle.number else {
            // The chips are gone, but the channel may be closed for longer than was known.
            if case .failure(let error) = answer, MessageFeed.closesChannel(error) { feed.noteRefused(askedAt: access) }
            return
        }
        queue.removeFirst()
        switch answer {
        case .success(let chips): land(chips, of: sent, sentAt: sentAt)
        case .failure(let error): fail(error, of: sent, access: access)
        }
    }

    private func send(_ toggle: Toggle) async throws -> [Reaction] {
        if toggle.on {
            let answer = try await client.reactionsAdd(
                path: .init(channelId: channelID, messageId: toggle.messageID, emoji: toggle.emoji)
            ).ok.body.json
            return answer.reactions.map { Reaction(emoji: $0.emoji, count: $0.count, mine: $0.mine) }
        }
        let answer = try await client.reactionsRemove(
            path: .init(channelId: channelID, messageId: toggle.messageID, emoji: toggle.emoji)
        ).ok.body.json
        return answer.reactions.map { Reaction(emoji: $0.emoji, count: $0.count, mine: $0.mine) }
    }

    private func land(_ answer: [Reaction], of toggle: Toggle, sentAt: Int) {
        let id = toggle.messageID
        var known = heard[id]?.own ?? [:]
        for emoji in Set(answer.map(\.emoji) + [toggle.emoji]) where known[emoji].map({ $0.at <= sentAt }) ?? true {
            known[emoji] = (moment + 1, answer.has(emoji))
        }
        var chips = answer
        let inOrder = !toggle.disturbed && (toggle.echo ?? answer.counts) == answer.counts
        if !inOrder {
            // The other chips stay as the event told them, or they would blink until the read. The answer
            // knows whose they are.
            chips = confirmed[id] ?? (heard[id]?.counts ?? answer.counts).map { chip in
                Reaction(emoji: chip.emoji, count: chip.count, mine: known[chip.emoji]?.mine ?? false)
            }
            let index = chips.firstIndex { $0.emoji == toggle.emoji }
            let own = answer.first { $0.emoji == toggle.emoji }
            if let index { chips.remove(at: index) }
            if let own { chips.insert(own, at: index ?? chips.count) }
        }
        moment += 1
        let kept = hear(Heard(at: moment, counts: chips.counts, own: known), of: id)
        if !kept { feed?.noteForgottenChanges() }
        confirm(chips, of: id)
        if inOrder { settleDoubt(id, askedAt: sentAt) } else { doubt(id) }
    }

    /// [access]: when the request went out.
    private func fail(_ error: any Error, of toggle: Toggle, access: [Int]) {
        let api = error.apiError
        switch (api?.status, api?.code) {
        case (404?, "message.not_found"?):
            doubt(toggle.messageID)
            if feed?.confirmed(toggle.messageID)?.deletedAt == nil { notice = .messageNotFound }
            return
        case (403?, let code?) where code.hasPrefix("message."):
            // About the channel: those behind it would hear the same.
            queue = []
            notice = .forbidden
        case (403?, _), (404?, _):
            notice = .failed
            guard MessageFeed.closesChannel(error) else { break }
            if feed?.noteRefused(askedAt: access) == true { return }
            doubt(toggle.messageID)
            feed?.noteOldRefusal()
        default:
            notice = .failed
            // No answer, one that cannot be read, or a server error: it may be stored all the same.
            if api.map({ $0.status >= 500 || $0.status == 408 }) ?? true { doubt(toggle.messageID) }
        }
        if toggle.disturbed { doubt(toggle.messageID) }
    }

    // MARK: what the server tells

    /// `reaction:changed`. False when more messages have changed than are kept: a page on its way may be
    /// from before them.
    func apply(_ change: ReactionChange) -> Bool {
        let id = change.messageID
        let own = change.actorID.caseInsensitiveCompare(readerID) == .orderedSame
        moment += 1
        var known = heard[id]?.own ?? [:]
        if own { known[change.emoji] = (moment, change.actorReacted) }

        let held = confirmed[id] ?? []
        var chips = change.counts.map { chip in
            let mine = own && chip.emoji == change.emoji ? change.actorReacted : held.has(chip.emoji)
            return Reaction(emoji: chip.emoji, count: chip.count, mine: mine)
        }
        var uncertain: String?
        if let index = queue.firstIndex(where: { $0.messageID == id && $0.sentAt != nil }) {
            let sent = queue[index]
            if own, change.emoji == sent.emoji, change.actorReacted == sent.on {
                queue[index].echo = change.counts
            } else {
                queue[index].disturbed = true
            }
            if !(own && change.emoji == sent.emoji) {
                uncertain = sent.emoji
                chips = chips.keeping(sent.emoji, of: held)
            }
        }
        let kept = hear(Heard(at: moment, counts: change.counts, uncertain: uncertain, own: known), of: id)
        // Else it waits for a read, which knows what is the reader's.
        if confirmed[id] != nil { confirm(chips, of: id) }
        return kept
    }

    /// The chips of a message in a history read asked for at [askedAt]. None there: it has none.
    func take(_ page: [Reaction], of id: String, askedAt: Int) {
        guard askedAt >= readableFrom else { return }
        var chips = page
        if let heard = heard[id], heard.at > askedAt {
            chips = heard.counts.map { chip in
                let own = heard.own[chip.emoji].flatMap { $0.at > askedAt ? $0.mine : nil }
                return Reaction(emoji: chip.emoji, count: chip.count, mine: own ?? page.has(chip.emoji))
            }
            if let emoji = heard.uncertain { chips = chips.keeping(emoji, of: page) }
        }
        confirm(chips, of: id)
        settleDoubt(id, askedAt: askedAt)
    }

    /// A message that came by itself, not in a page: it is new, so all its changes were heard.
    func begin(_ id: String) {
        confirm(
            (heard[id]?.counts ?? []).map { chip in
                Reaction(emoji: chip.emoji, count: chip.count, mine: heard[id]?.own[chip.emoji]?.mine ?? false)
            }, of: id)
    }

    /// The rows are these now. What was heard of others waits for their page.
    func keep(_ ids: Set<String>) {
        if confirmed.contains(where: { !ids.contains($0.key) }) {
            confirmed = confirmed.filter { ids.contains($0.key) }
        }
        doubts = doubts.filter { ids.contains($0.key) }
    }

    /// Messages to read again. Not while a tap of theirs waits: its answer may tell enough.
    var doubtful: Set<String> { Set(doubts.keys).subtracting(queue.map(\.messageID)) }

    /// A read asked for at [askedAt] answers what was doubted before it.
    func settleDoubt(_ id: String, askedAt: Int) {
        if let since = doubts[id], since <= askedAt { doubts[id] = nil }
    }

    /// The server refused the channel: nothing shows until it is read again, and nothing more goes out.
    func refuse() {
        moment += 1
        readableFrom = moment
        queue = []
        confirmed = [:]
        heard = [:]
        doubts = [:]
    }

    /// The feed is over: what waits is never sent, and late answers change nothing.
    func retire() {
        retired = true
        refuse()
        notice = nil
    }

    private func confirm(_ chips: [Reaction], of id: String) {
        if confirmed[id] != chips { confirmed[id] = chips }
    }

    /// False: what was heard of the other messages is forgotten.
    private func hear(_ change: Heard, of id: String) -> Bool {
        var kept = true
        if heard[id] == nil, heard.count >= feed?.pendingChangesLimit ?? .max {
            heard = [:]
            readableFrom = moment
            kept = false
        }
        heard[id] = change
        return kept
    }

    private func doubt(_ id: String) {
        moment += 1
        doubts[id] = moment
    }
}

extension [Reaction] {
    /// These chips, but [emoji] as [other] has it.
    fileprivate func keeping(_ emoji: String, of other: [Reaction]) -> [Reaction] {
        let index = firstIndex { $0.emoji == emoji }
        var chips = self
        if let index { chips.remove(at: index) }
        if let kept = other.first(where: { $0.emoji == emoji }) { chips.insert(kept, at: index ?? chips.count) }
        return chips
    }
}
