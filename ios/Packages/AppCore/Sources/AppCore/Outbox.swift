import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// The unsent messages of one sign-in, in all its workspaces (UL-809). It outlives the feeds, which
/// show their channel's part of it, so a message goes out whatever is on screen. Like every store
/// of one sign-in it is retired, never reused: `SessionStore` makes and ends it.
///
/// A message is on the device before its request goes out and until the server's copy has come, so
/// the app may end at any point: the next start sends it again under the same `clientMsgId`, which
/// the server stores once.
@MainActor
@Observable
public final class Outbox {
    private struct Entry {
        let channelID: String
        var message: FeedMessage
        /// Written before this start, and not retried since: nobody is waiting for it on screen.
        var restored: Bool
        /// Failed for the network or the server, not refused: the app sends it again by itself at
        /// this time. Stored, so a restart goes on with it (UL-822).
        var retryAt: Date? = nil
        /// The failed attempts in a row of its channel when it failed, kept when the app sends it again
        /// by itself; 0 after a Retry.
        var attempts = 0
        /// `retryAt` is the server's: a Retry does not go before it.
        var serverWait = false
    }

    /// A channel's pause before its automatic retry. Nothing of the channel goes out meanwhile.
    private struct Wait {
        let task: Task<Void, Never>
        let deadline: ContinuousClock.Instant
        let server: Bool
    }

    private struct OpenFeed { weak var feed: MessageFeed? }

    public let accountID: String
    /// `StoredSession.key` of this sign-in: records written under another one are never sent.
    let signIn: String
    /// In the order written.
    private var entries: [Entry] = []
    private let client: Client
    /// nil: in memory only (tests, previews).
    private let storage: (any OutboxStorage)?
    private let clock: any PauseClock
    @ObservationIgnored private var feeds: [String: OpenFeed] = [:]
    /// One per channel at most: its messages go out one after another, in order.
    @ObservationIgnored private var senders: [String: Task<Void, Never>] = [:]
    @ObservationIgnored private var retired = false
    /// Messages never to send (`RevokedMessages`), as stored.
    @ObservationIgnored private var revoked: Set<String> = []
    /// The stored marks could not be read: they are never overwritten in this sign-in, and nothing
    /// restored is sent without the user.
    @ObservationIgnored private var marksUnreadable = false
    /// Per channel: the failed attempts in a row, since its last message went out or the user retried.
    @ObservationIgnored private var attempts: [String: Int] = [:]
    /// Per channel: the pending automatic retry.
    @ObservationIgnored private var waits: [String: Wait] = [:]
    /// The send limit is per user: after a 429 no channel sends before this.
    @ObservationIgnored private var limitedUntil: ContinuousClock.Instant?

    /// Answers about the message itself. After any other failure the next message may still go out.
    private static let refusals: Set<Int> = [400, 403, 404, 409, 413, 422]
    /// Attempts before the app gives up and leaves the retry to the user, as on Android (UL-822).
    static let maxAttempts = 8
    /// Doubled after every failed attempt, as on Android: about 20 minutes of trying in all.
    static let firstBackoff: Duration = .seconds(10)
    /// A 429 whose wait is no more than this is waited out with the message still "sending". A longer
    /// one shows it failed, retried later by itself.
    static let waitInPlace: Duration = .seconds(10)
    /// A server that asks for a longer wait is not retried by the app, only by the user.
    static let longestWait: Duration = .seconds(24 * 60 * 60)

    public init(
        client: Client, accountID: String, signIn: String = "", storage: (any OutboxStorage)? = nil,
        clock: any PauseClock = SystemPauseClock()
    ) {
        self.client = client
        self.accountID = accountID
        self.signIn = signIn
        self.storage = storage
        self.clock = clock
        var marks: RevokedMessages?
        do { marks = try storage?.loadRevoked() } catch { marksUnreadable = true }
        let revoked = marks?.signIn == signIn ? marks?.clientMsgIds ?? [] : []
        // A mark goes only once its record is gone: deleted now, or not there at all. `load` does not
        // name the records it could not read.
        var kept: Set<String> = []
        for id in revoked {
            do { try storage?.delete(id) } catch { kept.insert(id) }
        }
        for record in (storage?.load() ?? []).sorted(by: { $0.createdAt < $1.createdAt }) {
            guard !revoked.contains(record.clientMsgId) else { continue }
            guard record.authorId.caseInsensitiveCompare(accountID) == .orderedSame, (record.signIn ?? "") == signIn
            else {
                // Of another sign-in, whose end could not delete it.
                try? storage?.delete(record.clientMsgId)
                continue
            }
            var entry = Entry(
                channelID: record.channelId,
                message: FeedMessage(
                    id: record.clientMsgId, clientMsgId: record.clientMsgId, seq: nil, authorId: accountID,
                    body: record.body, createdAt: record.createdAt, delivery: record.failed ? .failed : .sending),
                restored: true)
            if marksUnreadable {
                // It may have been removed: the user decides.
                entry.message.delivery = .failed
                try? save(entry)
            } else {
                // The count goes on after a restart, also for one already "sending" again.
                entry.attempts = record.attempts ?? 0
                if record.failed, let retryAt = record.retryAt {
                    (entry.retryAt, entry.serverWait) = (retryAt, record.serverWait ?? false)
                }
            }
            entries.append(entry)
        }
        self.revoked = kept
        if !marksUnreadable, let marks, marks != RevokedMessages(signIn: signIn, clientMsgIds: kept) {
            try? storage?.saveRevoked(RevokedMessages(signIn: signIn, clientMsgIds: kept))
        }
    }

    /// The channels in a pause before their automatic retry.
    var pausedChannels: Set<String> { Set(waits.keys) }

    func messages(in channelID: String) -> [FeedMessage] {
        entries.compactMap { $0.channelID == channelID ? $0.message : nil }
    }

    func attach(_ feed: MessageFeed) { feeds[feed.channelID] = OpenFeed(feed: feed) }

    func detach(_ feed: MessageFeed) {
        if feeds[feed.channelID]?.feed === feed { feeds[feed.channelID] = nil }
    }

    /// Stores [body] as "sending"; `startSending` then sends it.
    func add(_ body: String, to channelID: String, evenIfNotStored: Bool) -> MessageFeed.SendOutcome {
        guard !retired else { return .refused }
        let key = ClientMessageID.make()
        // The clock can stand still or go back between two messages.
        let createdAt = entries.last.map { max(.now, $0.message.createdAt.addingTimeInterval(0.001)) } ?? .now
        let entry = Entry(
            channelID: channelID,
            message: FeedMessage(
                id: key, clientMsgId: key, seq: nil, authorId: accountID, body: body, createdAt: createdAt,
                delivery: .sending),
            restored: false)
        do {
            try save(entry)
        } catch {
            // Whatever a failed write left must not be sent later: the text is still in the composer.
            try? storage?.delete(key)
            if !evenIfNotStored { return .notStored }
        }
        entries.append(entry)
        return .queued(id: key)
    }

    private func save(_ entry: Entry) throws {
        try storage?.save(
            StoredMessage(
                clientMsgId: entry.message.clientMsgId, channelId: entry.channelID, authorId: accountID,
                signIn: signIn, body: entry.message.body, createdAt: entry.message.createdAt,
                failed: entry.message.delivery == .failed, retryAt: entry.retryAt,
                attempts: entry.attempts > 0 ? entry.attempts : nil,
                serverWait: entry.retryAt == nil ? nil : entry.serverWait))
    }

    /// Marks a failed message "sending" again; false when it is not failed (already on its way). A
    /// wait the server asked for still holds; the app's own pause does not.
    func prepareRetry(_ clientMsgId: String) -> Bool {
        guard let index = entries.firstIndex(where: { $0.message.clientMsgId == clientMsgId }),
            entries[index].message.delivery == .failed
        else { return false }
        let channelID = entries[index].channelID
        // The user's own try starts a new count.
        attempts[channelID] = nil
        if let wait = waits[channelID], !wait.server {
            wait.task.cancel()
            waits[channelID] = nil
            rearm(channelID)
        }
        entries[index].message.delivery = .sending
        entries[index].restored = false
        entries[index].retryAt = nil
        entries[index].attempts = 0
        // Not stored, it is only shown as failed again after a restart.
        try? save(entries[index])
        return true
    }

    /// Removes a failed message: marked as never to be sent, then deleted, so either is enough. False
    /// when the device could do neither: it stays in sight, since it would be back after a restart,
    /// and is no longer sent by itself.
    @discardableResult
    func discard(_ clientMsgId: String) -> Bool {
        guard
            let index = entries.firstIndex(where: {
                $0.message.clientMsgId == clientMsgId && $0.message.delivery == .failed
            })
        else { return true }
        let marked = (try? revoke([clientMsgId])) != nil
        var deleted = true
        do { try storage?.delete(clientMsgId) } catch { deleted = false }
        guard marked || deleted else {
            // The user asked for it not to go: only a Retry sends it now.
            entries[index].retryAt = nil
            try? save(entries[index])
            return false
        }
        entries.remove(at: index)
        return true
    }

    private func revoke(_ clientMsgIds: Set<String>) throws {
        guard let storage, !clientMsgIds.isSubset(of: revoked) else { return }
        struct Unreadable: Error {}
        // Writing would replace marks that could not be read.
        guard !marksUnreadable else { throw Unreadable() }
        let marked = revoked.union(clientMsgIds)
        try storage.saveRevoked(RevokedMessages(signIn: signIn, clientMsgIds: marked))
        revoked = marked
    }

    /// The server has these messages. A record that cannot be deleted now is sent again after a
    /// restart, gets the same answer and goes then.
    func confirm(_ clientMsgIds: Set<String>, in channelID: String) {
        remove { $0.channelID == channelID && clientMsgIds.contains($0.message.clientMsgId) }
    }

    /// Channels the user was removed from: nothing written there comes back, even with the access,
    /// even if its record stays. Not if both the mark and the delete fail: such a record comes back
    /// after a restart (UL-823).
    func forget(channels: Set<String>) {
        for channelID in channels {
            waits.removeValue(forKey: channelID)?.task.cancel()
            attempts[channelID] = nil
        }
        let lost = Set(entries.filter { channels.contains($0.channelID) }.map(\.message.clientMsgId))
        guard !lost.isEmpty else { return }
        try? revoke(lost)
        remove { lost.contains($0.message.clientMsgId) }
    }

    private func remove(where gone: (Entry) -> Bool) {
        guard entries.contains(where: gone) else { return }
        for entry in entries where gone(entry) { try? storage?.delete(entry.message.clientMsgId) }
        entries.removeAll(where: gone)
    }

    /// Sends what an earlier run of the app left: every channel at once, each in its order, so a
    /// slow one holds up only itself (UL-822). A channel that was waiting goes on waiting, up to the
    /// time stored.
    func resume() {
        var channels: [String] = []
        for entry in entries where !channels.contains(entry.channelID) {
            if entry.message.delivery == .sending || entry.retryAt != nil { channels.append(entry.channelID) }
        }
        for channelID in channels {
            let waiting = entries.filter { $0.channelID == channelID && $0.retryAt != nil }
            let counted = entries.filter { $0.channelID == channelID }.map(\.attempts).max() ?? 0
            if counted > 0 { attempts[channelID] = counted }
            if let retryAt = waiting.compactMap(\.retryAt).max() {
                let left = min(max(0, retryAt.timeIntervalSinceNow), Self.seconds(Self.longestWait))
                pause(channelID, for: .milliseconds((left * 1000).rounded(.up)), server: waiting.contains(where: \.serverWait))
            } else {
                startSending(in: channelID)
            }
        }
    }

    /// Does nothing while the channel waits: its pause ends by sending all of it, in order.
    @discardableResult
    func startSending(in channelID: String) -> Task<Void, Never> {
        if waits[channelID] != nil { return Task {} }
        // A running one takes what was added since.
        if let running = senders[channelID] { return running }
        let sender = Task { await sendAll(in: channelID) }
        senders[channelID] = sender
        return sender
    }

    private func sendAll(in channelID: String) async {
        while waits[channelID] == nil,
            let entry = entries.first(where: { $0.channelID == channelID && $0.message.delivery == .sending })
        {
            let key = entry.message.clientMsgId
            // The channel was lost after the press.
            if let feed = feeds[channelID]?.feed, !feed.canSend {
                fail { $0.channelID == channelID }
                continue
            }
            // The send limit is the user's, not the channel's.
            if let limit = limitedUntil, clock.now < limit {
                await clock.pause(until: limit)
                guard !retired else { return }
                continue
            }
            do {
                let stored = try await client.messagesCreate(
                    path: .init(channelId: channelID), body: .json(.init(body: entry.message.body, clientMsgId: key))
                ).created.body.json
                guard !retired else { return }
                attempts[channelID] = nil
                // A retry may have been pressed, or the message confirmed or forgotten, meanwhile.
                confirm([key], in: channelID)
                if let message = MessageFeed.message(stored) {
                    feeds[channelID]?.feed?.showStored(message, restored: entry.restored)
                }
            } catch {
                guard !retired else { return }
                // Forgotten or confirmed meanwhile: the answer says nothing about what waits now.
                guard entries.contains(where: { $0.message.clientMsgId == key && $0.message.delivery == .sending })
                else { continue }
                if let status = error.apiError?.status, Self.refusals.contains(status) {
                    fail { $0.message.clientMsgId == key }
                    continue
                }
                let tries = attempts[channelID, default: 0] + 1
                attempts[channelID] = tries
                let server = error.apiError?.retryAfter != nil
                let wait = tries < Self.maxAttempts ? Self.wait(after: error, attempt: tries) : nil
                // Only the server's own wait: this channel's backoff is no reason for the others to wait.
                // Also when the app gives up or the wait is too long to retry by itself: a Retry waits
                // for it too, up to a day.
                if error.apiError?.status == 429, let asked = error.apiError?.retryAfter {
                    let until = clock.now + min(.milliseconds((min(asked, 1e9) * 1000).rounded(.up)), Self.longestWait)
                    limitedUntil = max(limitedUntil ?? until, until)
                }
                if let wait, error.apiError?.status == 429, wait <= Self.waitInPlace {
                    await clock.pause(until: clock.now + wait)
                    guard !retired else { return }
                    continue
                }
                // Those behind it must not overtake it.
                if let wait {
                    let retryAt = Date.now.addingTimeInterval(Self.seconds(wait))
                    fail(retryAt: retryAt, attempts: tries, serverWait: server) { $0.channelID == channelID }
                    pause(channelID, for: wait, server: server)
                } else {
                    attempts[channelID] = nil
                    fail { $0.channelID == channelID }
                }
            }
        }
        senders[channelID] = nil
    }

    /// How long to wait before attempt [attempt] + 1: the backoff, or what the server asked for if
    /// that is longer. nil: longer than the app waits by itself.
    static func wait(after error: any Error, attempt: Int) -> Duration? {
        let backoff = firstBackoff * (1 << (attempt - 1))
        guard let asked = error.apiError?.retryAfter else { return backoff }
        let wait = Duration.milliseconds((min(asked, 1e9) * 1000).rounded(.up))
        return wait <= longestWait ? max(wait, backoff) : nil
    }

    private static func seconds(_ duration: Duration) -> Double {
        Double(duration.components.seconds) + Double(duration.components.attoseconds) / 1e18
    }

    /// One pause per channel; a later one never ends it sooner.
    private func pause(_ channelID: String, for wait: Duration, server: Bool) {
        var deadline = clock.now + wait
        var server = server
        if let current = waits[channelID] {
            deadline = max(deadline, current.deadline)
            server = server || current.server
            current.task.cancel()
        }
        let task = Task { [weak self, clock] in
            await clock.pause(until: deadline)
            guard !Task.isCancelled else { return }
            self?.endPause(channelID)
        }
        waits[channelID] = Wait(task: task, deadline: deadline, server: server)
    }

    private func endPause(_ channelID: String) {
        waits[channelID] = nil
        guard !retired else { return }
        rearm(channelID)
        startSending(in: channelID)
    }

    /// What failed for the network or the server is "sending" again, in its place.
    private func rearm(_ channelID: String) {
        for index in entries.indices
        where entries[index].channelID == channelID && entries[index].retryAt != nil
            && entries[index].message.delivery == .failed
        {
            entries[index].message.delivery = .sending
            entries[index].retryAt = nil
            try? save(entries[index])
        }
    }

    private func fail(
        retryAt: Date? = nil, attempts: Int = 0, serverWait: Bool = false, where failed: (Entry) -> Bool
    ) {
        for index in entries.indices where entries[index].message.delivery == .sending && failed(entries[index]) {
            entries[index].message.delivery = .failed
            (entries[index].retryAt, entries[index].attempts, entries[index].serverWait) =
                (retryAt, attempts, serverWait)
            // Not stored, it is sent once more after a restart.
            try? save(entries[index])
        }
    }

    /// The sign-in is over: nothing more is sent, shown or written. `SessionStore` wipes the storage.
    func retire() {
        retired = true
        entries = []
        for sender in senders.values { sender.cancel() }
        senders = [:]
        for wait in waits.values { wait.task.cancel() }
        waits = [:]
    }
}
