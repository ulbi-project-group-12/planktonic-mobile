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
    }

    private struct OpenFeed { weak var feed: MessageFeed? }

    public let accountID: String
    /// In the order written.
    private var entries: [Entry] = []
    private let client: Client
    /// nil: in memory only (tests, previews).
    private let storage: (any OutboxStorage)?
    private let clock: any PauseClock
    @ObservationIgnored private var feeds: [String: OpenFeed] = [:]
    /// One per channel at most: its messages go out one after another, in order.
    @ObservationIgnored private var senders: [String: Task<Void, Never>] = [:]
    @ObservationIgnored private var resuming: Task<Void, Never>?
    @ObservationIgnored private var retired = false

    /// The wait after a 429 that does not say how long: the server allows 5 messages in 5 seconds.
    private static let sendLimitPause = 5
    /// Answers about the message itself. After any other failure the next message may still go out.
    private static let refusals: Set<Int> = [400, 403, 404, 409, 413, 422]

    public init(
        client: Client, accountID: String, storage: (any OutboxStorage)? = nil,
        clock: any PauseClock = SystemPauseClock()
    ) {
        self.client = client
        self.accountID = accountID
        self.storage = storage
        self.clock = clock
        for kept in (storage?.load() ?? []).sorted(by: { $0.createdAt < $1.createdAt }) {
            guard kept.authorId.caseInsensitiveCompare(accountID) == .orderedSame else {
                // Its own sign-out could not delete it.
                try? storage?.delete(kept.clientMsgId)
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
                body: entry.message.body, createdAt: entry.message.createdAt,
                failed: entry.message.delivery == .failed))
    }

    /// Marks a failed message "sending" again; false when it is not failed (already on its way).
    func prepareRetry(_ clientMsgId: String) -> Bool {
        guard let index = entries.firstIndex(where: { $0.message.clientMsgId == clientMsgId }),
            entries[index].message.delivery == .failed
        else { return false }
        entries[index].message.delivery = .sending
        entries[index].restored = false
        // Not stored, it is only shown as failed again after a restart.
        try? save(entries[index])
        return true
    }

    /// Removes a failed message. One that the device cannot delete stays in sight: it would be back
    /// after a restart.
    func discard(_ clientMsgId: String) {
        guard
            let index = entries.firstIndex(where: {
                $0.message.clientMsgId == clientMsgId && $0.message.delivery == .failed
            })
        else { return }
        do { try storage?.delete(clientMsgId) } catch { return }
        entries.remove(at: index)
    }

    /// The server has these messages. A record that cannot be deleted now is sent again after a
    /// restart, gets the same answer and goes then.
    func confirm(_ clientMsgIds: Set<String>, in channelID: String) {
        remove { $0.channelID == channelID && clientMsgIds.contains($0.message.clientMsgId) }
    }

    /// Channels the user was removed from: nothing written there comes back, even with the access.
    func forget(channels: Set<String>) {
        remove { channels.contains($0.channelID) }
    }

    private func remove(where gone: (Entry) -> Bool) {
        guard entries.contains(where: gone) else { return }
        for entry in entries where gone(entry) { try? storage?.delete(entry.message.clientMsgId) }
        entries.removeAll(where: gone)
    }

    /// Sends what an earlier run of the app left, one request at a time.
    func resume() {
        var channels: [String] = []
        for entry in entries where entry.message.delivery == .sending && !channels.contains(entry.channelID) {
            channels.append(entry.channelID)
        }
        resuming = Task {
            for channelID in channels where !retired { await startSending(in: channelID).value }
        }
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
                // A retry may have been pressed, or the message confirmed or forgotten, meanwhile.
                confirm([key], in: channelID)
                if let message = MessageFeed.message(stored) {
                    feeds[channelID]?.feed?.showStored(message, restored: entry.restored)
                }
            } catch {
                guard !retired else { return }
                switch error.apiError?.status {
                case 429?:
                    let seconds = error.apiError?.retryAfterSeconds ?? Self.sendLimitPause
                    await clock.pause(until: clock.now + .seconds(max(1, seconds)))
                    guard !retired else { return }
                case let status? where Self.refusals.contains(status):
                    fail { $0.message.clientMsgId == key }
                default:
                    // Those behind it must not overtake it.
                    fail { $0.channelID == channelID }
                }
            }
        }
        senders[channelID] = nil
    }

    private func fail(where failed: (Entry) -> Bool) {
        for index in entries.indices where entries[index].message.delivery == .sending && failed(entries[index]) {
            entries[index].message.delivery = .failed
            // Not stored, it is sent once more after a restart.
            try? save(entries[index])
        }
    }

    /// The sign-in is over: nothing more is sent, shown or written. `SessionStore` wipes the storage.
    func retire() {
        retired = true
        entries = []
        resuming?.cancel()
        for sender in senders.values { sender.cancel() }
        senders = [:]
    }
}
