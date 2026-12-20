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
        /// Failed for the network or the server, not refused: the app sends it again by itself.
        var automatic = false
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
    /// Per channel: the failed attempts in a row, since its last message went out or the user retried.
    @ObservationIgnored private var attempts: [String: Int] = [:]
    /// Per channel: the pending automatic retry.
    @ObservationIgnored private var retries: [String: Task<Void, Never>] = [:]

    /// Answers about the message itself. After any other failure the next message may still go out.
    private static let refusals: Set<Int> = [400, 403, 404, 409, 413, 422]
    /// Attempts before the app gives up and leaves the retry to the user, as on Android (UL-822).
    static let maxAttempts = 8
    /// Doubled after every failed attempt, as on Android: about 20 minutes of trying in all.
    static let firstBackoff: Duration = .seconds(10)
    /// A 429 that asks for no more than this is waited out with the message still "sending": the
    /// server allows 5 messages in 5 seconds. A longer wait shows it failed, retried later by itself.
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
        let marks = storage?.loadRevoked()
        let revoked = marks?.signIn == signIn ? marks?.clientMsgIds ?? [] : []
        var undeleted: Set<String> = []
        for kept in (storage?.load() ?? []).sorted(by: { $0.createdAt < $1.createdAt }) {
            let ours =
                kept.authorId.caseInsensitiveCompare(accountID) == .orderedSame && (kept.signIn ?? "") == signIn
            guard ours, !revoked.contains(kept.clientMsgId) else {
                // Of another sign-in, whose end could not delete it, or never to be sent.
                do { try storage?.delete(kept.clientMsgId) } catch { if ours { undeleted.insert(kept.clientMsgId) } }
                continue
            }
            entries.append(
                Entry(
                    channelID: kept.channelId,
                    message: FeedMessage(
                        id: kept.clientMsgId, clientMsgId: kept.clientMsgId, seq: nil, authorId: accountID,
                        body: kept.body, createdAt: kept.createdAt, delivery: kept.failed ? .failed : .sending),
                    restored: true))
        }
        // A mark is needed only while its record is there.
        self.revoked = undeleted
        if let marks, marks != RevokedMessages(signIn: signIn, clientMsgIds: undeleted) {
            try? storage?.saveRevoked(RevokedMessages(signIn: signIn, clientMsgIds: undeleted))
        }
    }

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
                failed: entry.message.delivery == .failed))
    }

    /// Marks a failed message "sending" again; false when it is not failed (already on its way).
    func prepareRetry(_ clientMsgId: String) -> Bool {
        guard let index = entries.firstIndex(where: { $0.message.clientMsgId == clientMsgId }),
            entries[index].message.delivery == .failed
        else { return false }
        entries[index].message.delivery = .sending
        entries[index].restored = false
        entries[index].automatic = false
        // The user's own try starts a new count.
        attempts[entries[index].channelID] = nil
        // Not stored, it is only shown as failed again after a restart.
        try? save(entries[index])
        return true
    }

    /// Removes a failed message: marked as never to be sent, then deleted, so either is enough. False
    /// when the device could do neither: it stays in sight, since it would be back after a restart.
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
        guard marked || deleted else { return false }
        entries.remove(at: index)
        return true
    }

    private func revoke(_ clientMsgIds: Set<String>) throws {
        guard let storage, !clientMsgIds.isSubset(of: revoked) else { return }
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
    /// even if its record stays.
    func forget(channels: Set<String>) {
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
    /// slow one holds up only itself (UL-822).
    func resume() {
        var channels: [String] = []
        for entry in entries where entry.message.delivery == .sending && !channels.contains(entry.channelID) {
            channels.append(entry.channelID)
        }
        for channelID in channels { startSending(in: channelID) }
    }

    @discardableResult
    func startSending(in channelID: String) -> Task<Void, Never> {
        // A running one takes what was added since.
        if let running = senders[channelID] { return running }
        let sender = Task { await sendAll(in: channelID) }
        senders[channelID] = sender
        return sender
    }

    private func sendAll(in channelID: String) async {
        while let entry = entries.first(where: { $0.channelID == channelID && $0.message.delivery == .sending }) {
            let key = entry.message.clientMsgId
            // The channel was lost after the press.
            if let feed = feeds[channelID]?.feed, !feed.canSend {
                fail { $0.channelID == channelID }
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
                let wait = tries < Self.maxAttempts ? Self.wait(after: error, attempt: tries) : nil
                if let wait, error.apiError?.status == 429, wait <= Self.waitInPlace {
                    await clock.pause(until: clock.now + wait)
                    guard !retired else { return }
                    continue
                }
                // Those behind it must not overtake it.
                fail(automatic: wait != nil) { $0.channelID == channelID }
                if let wait { retry(in: channelID, after: wait) } else { attempts[channelID] = nil }
            }
        }
        senders[channelID] = nil
    }

    /// How long to wait before attempt [attempt] + 1: what the server asked for, else the backoff.
    /// nil: longer than the app waits by itself.
    static func wait(after error: any Error, attempt: Int) -> Duration? {
        guard let asked = error.apiError?.retryAfter else { return firstBackoff * (1 << (attempt - 1)) }
        let wait = Duration.milliseconds((min(asked, 1e9) * 1000).rounded(.up))
        return wait <= longestWait ? max(wait, .seconds(1)) : nil
    }

    private func retry(in channelID: String, after wait: Duration) {
        retries[channelID]?.cancel()
        let deadline = clock.now + wait
        retries[channelID] = Task { [weak self, clock] in
            await clock.pause(until: deadline)
            guard !Task.isCancelled else { return }
            self?.retryAutomatically(in: channelID)
        }
    }

    private func retryAutomatically(in channelID: String) {
        retries[channelID] = nil
        guard !retired else { return }
        var again = false
        for index in entries.indices
        where entries[index].channelID == channelID && entries[index].automatic
            && entries[index].message.delivery == .failed
        {
            entries[index].message.delivery = .sending
            entries[index].automatic = false
            try? save(entries[index])
            again = true
        }
        if again { startSending(in: channelID) }
    }

    private func fail(automatic: Bool = false, where failed: (Entry) -> Bool) {
        for index in entries.indices where entries[index].message.delivery == .sending && failed(entries[index]) {
            entries[index].message.delivery = .failed
            entries[index].automatic = automatic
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
        for retry in retries.values { retry.cancel() }
        retries = [:]
    }
}
