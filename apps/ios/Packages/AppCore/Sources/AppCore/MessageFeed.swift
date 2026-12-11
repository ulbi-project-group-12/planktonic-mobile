import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// One message as the feed shows it: stored on the server, or still in this device's outbox.
public struct FeedMessage: Equatable, Identifiable, Sendable {
    public enum Delivery: Equatable, Sendable {
        /// Stored: the server answered.
        case sent
        /// In the outbox, the request is out.
        case sending
        /// In the outbox, the last attempt failed; a retry sends the same `clientMsgId`.
        case failed
    }

    /// The server id once stored; the `clientMsgId` while in the outbox.
    public let id: String
    public let clientMsgId: String
    /// The channel sequence number; nil in the outbox.
    public let seq: Int64?
    public let authorId: String
    public let body: String
    public let createdAt: Date
    public let editedAt: Date?
    public let deletedAt: Date?
    public let deletedByModerator: Bool
    public var delivery: Delivery
    /// The body parsed once, not on every redraw of the row.
    public let markdown: MessageMarkdown

    public init(
        id: String, clientMsgId: String, seq: Int64?, authorId: String, body: String, createdAt: Date,
        editedAt: Date? = nil, deletedAt: Date? = nil, deletedByModerator: Bool = false,
        delivery: Delivery = .sent
    ) {
        self.id = id
        self.clientMsgId = clientMsgId
        self.seq = seq
        self.authorId = authorId
        self.body = body
        self.createdAt = createdAt
        self.editedAt = editedAt
        self.deletedAt = deletedAt
        self.deletedByModerator = deletedByModerator
        self.delivery = delivery
        markdown = MessageMarkdown(deletedAt == nil ? body : "")
    }
}

/// A channel's feed (UL-505): the newest page, older pages on scrolling up (`beforeSeq`), and an
/// optimistic outbox. A message shows at once as "sending" and counts as sent only when the
/// server answers; a failed one stays in the outbox and is retried with the same `clientMsgId`,
/// so the server never stores it twice (the POST is idempotent on it).
///
/// The outbox lives in memory, per channel, for the life of the process (`ChannelDirectory`
/// keeps the feeds); live updates arrive with UL-506.
@MainActor
@Observable
public final class MessageFeed {
    /// Stored messages, oldest first, by `seq`.
    public private(set) var messages: [FeedMessage] = []
    /// The outbox, in the order written.
    public private(set) var outbox: [FeedMessage] = []
    /// Older messages exist before the first one shown.
    public private(set) var hasOlder = false
    public private(set) var loadedOnce = false
    public private(set) var loadingOlder = false
    /// The last attempt at an older page failed: the feed offers to try again.
    public private(set) var olderFailed = false
    public private(set) var loadFailure: WorkspaceFailure?
    /// Names by user id (the channel's members), for the author line.
    public private(set) var names: [String: String] = [:]
    /// What is typed in the composer, kept across a layout switch or a trip to another channel.
    public var draft = ""

    public let channelID: String
    private let workspaceSlug: String
    private let authorID: String
    private let client: Client
    /// A DM or group: its people's names came with the conversation list, and the members
    /// endpoint (project channels only) is not asked.
    private let isConversation: Bool
    private var namesRequested = false
    /// Bumped when the shown history is replaced: an older page asked for before is dropped.
    private var historyGeneration = 0

    public init(
        client: Client, workspaceSlug: String, channelID: String, authorID: String,
        conversationNames: [String: String]? = nil
    ) {
        self.client = client
        self.workspaceSlug = workspaceSlug
        self.channelID = channelID
        self.authorID = authorID
        isConversation = conversationNames != nil
        names = conversationNames ?? [:]
    }

    /// Everything to show, oldest first: the stored messages, then the outbox.
    public var timeline: [FeedMessage] { messages + outbox }

    /// The newest page (on open, and again on return). Keeps older pages already loaded when the
    /// new page overlaps them.
    public func loadLatest() async {
        do {
            let page = try await client.messagesList(path: .init(channelId: channelID)).ok.body.json
            let latest = page.messages.compactMap(Self.message)
            if let oldestNew = latest.first?.seq, let newestKept = contiguousEnd, oldestNew > newestKept + 1 {
                // A gap: what was shown is no longer contiguous with the newest page.
                historyGeneration += 1
                messages = []
                merge(latest)
                hasOlder = page.hasMore
            } else {
                let wasEmpty = messages.isEmpty
                merge(latest)
                if !loadedOnce || wasEmpty { hasOlder = page.hasMore }
            }
            loadedOnce = true
            loadFailure = nil
        } catch {
            if !Self.isCancellation(error) { loadFailure = WorkspaceFailure(error) }
        }
        if !isConversation, !namesRequested { await loadNames() }
    }

    /// The last `seq` of the unbroken run from the first message shown: a message sent here can
    /// land past messages not loaded yet.
    private var contiguousEnd: Int64? {
        guard var end = messages.first?.seq else { return nil }
        for message in messages.dropFirst() {
            guard let seq = message.seq, seq == end + 1 else { break }
            end = seq
        }
        return end
    }

    /// The page before the first message shown (scrolling up).
    public func loadOlder() async {
        guard hasOlder, !loadingOlder, let first = messages.first?.seq else { return }
        loadingOlder = true
        defer { loadingOlder = false }
        let started = historyGeneration
        do {
            let page = try await client.messagesList(
                path: .init(channelId: channelID), query: .init(beforeSeq: String(first))
            ).ok.body.json
            guard started == historyGeneration else { return }
            merge(page.messages.compactMap(Self.message))
            hasOlder = page.hasMore
            olderFailed = false
        } catch {
            if !Self.isCancellation(error) { olderFailed = true }
        }
    }

    /// Sends [text]: into the outbox at once, then to the server. Returns false for an empty text.
    @discardableResult
    public func send(_ text: String) -> Bool {
        guard let key = enqueue(text) else { return false }
        Task { await deliver(key) }
        return true
    }

    /// Puts [text] into the outbox as "sending"; returns its `clientMsgId`, or nil for a text that
    /// cannot be sent. `send` then delivers it.
    func enqueue(_ text: String) -> String? {
        let body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard Self.fits(body) else { return nil }
        let key = ClientMessageID.make()
        outbox.append(
            FeedMessage(
                id: key, clientMsgId: key, seq: nil, authorId: authorID, body: body, createdAt: .now,
                delivery: .sending))
        return key
    }

    /// Sends a failed message again, with its own `clientMsgId`.
    public func retry(_ clientMsgId: String) {
        guard prepareRetry(clientMsgId) else { return }
        Task { await deliver(clientMsgId) }
    }

    /// Marks a failed message "sending" again; false when it is not failed (already on its way).
    func prepareRetry(_ clientMsgId: String) -> Bool {
        guard let index = outbox.firstIndex(where: { $0.clientMsgId == clientMsgId }),
            outbox[index].delivery == .failed
        else { return false }
        outbox[index].delivery = .sending
        return true
    }

    /// Drops a failed message from the outbox.
    public func discard(_ clientMsgId: String) {
        outbox.removeAll { $0.clientMsgId == clientMsgId && $0.delivery == .failed }
    }

    /// Longest body (MESSAGE_BODY_MAX_LENGTH), counted as the server counts: UTF-16 units.
    public static let maxLength = 4000

    public static func fits(_ text: String) -> Bool {
        let body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return !body.isEmpty && body.utf16.count <= maxLength
    }

    func deliver(_ clientMsgId: String) async {
        guard let pending = outbox.first(where: { $0.clientMsgId == clientMsgId }) else { return }
        do {
            let stored = try await client.messagesCreate(
                path: .init(channelId: channelID),
                body: .json(.init(body: pending.body, clientMsgId: clientMsgId))
            ).created.body.json
            outbox.removeAll { $0.clientMsgId == clientMsgId }
            guard let message = Self.message(stored), let seq = message.seq else { return }
            let joins = contiguousEnd.map { seq <= $0 + 1 } ?? true
            merge([message])
            // Others wrote in between: fetch the newest page so no hole is left above the message.
            if !joins { await loadLatest() }
        } catch {
            if let index = outbox.firstIndex(where: { $0.clientMsgId == clientMsgId }) {
                outbox[index].delivery = .failed
            }
        }
    }

    private func loadNames() async {
        namesRequested = true
        guard
            let members = try? await client.channelListMembers(
                path: .init(slug: workspaceSlug, channelId: channelID)
            ).ok.body.json.members
        else { return }
        names = Dictionary(members.map { ($0.userId, $0.name) }, uniquingKeysWith: { first, _ in first })
    }

    /// Adds [incoming] by `seq`, a stored message replacing its older copy (same id).
    private func merge(_ incoming: [FeedMessage]) {
        guard !incoming.isEmpty else { return }
        var byID = Dictionary(messages.map { ($0.id, $0) }, uniquingKeysWith: { _, new in new })
        for message in incoming { byID[message.id] = message }
        messages = byID.values.sorted { ($0.seq ?? 0) < ($1.seq ?? 0) }
        // A message stored from another attempt (or seen in a page first) leaves the outbox.
        let stored = Set(incoming.map(\.clientMsgId))
        outbox.removeAll { stored.contains($0.clientMsgId) }
    }

    private nonisolated static func message(
        _ payload: Operations.MessagesList.Output.Ok.Body.JsonPayload.MessagesPayloadPayload
    ) -> FeedMessage? {
        guard let seq = Int64(payload.seq) else { return nil }
        return FeedMessage(
            id: payload.id, clientMsgId: payload.clientMsgId.lowercased(), seq: seq, authorId: payload.authorId,
            body: payload.body, createdAt: payload.createdAt, editedAt: payload.editedAt,
            deletedAt: payload.deletedAt, deletedByModerator: payload.deletedByModerator)
    }

    private nonisolated static func message(
        _ payload: Operations.MessagesCreate.Output.Created.Body.JsonPayload
    ) -> FeedMessage? {
        guard let seq = Int64(payload.seq) else { return nil }
        return FeedMessage(
            id: payload.id, clientMsgId: payload.clientMsgId.lowercased(), seq: seq, authorId: payload.authorId,
            body: payload.body, createdAt: payload.createdAt, editedAt: payload.editedAt,
            deletedAt: payload.deletedAt, deletedByModerator: payload.deletedByModerator)
    }

    private nonisolated static func isCancellation(_ error: any Error) -> Bool {
        if error is CancellationError { return true }
        if let error = error as? ClientError { return isCancellation(error.underlyingError) }
        return (error as? URLError)?.code == .cancelled
    }
}
