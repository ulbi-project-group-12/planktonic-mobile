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

/// The pins of one open channel: the panel's list and the ids behind the feed rows' pin marks.
/// Like the web's shared query, the list is patched for a live event at once and then fetched
/// again, because events can arrive out of order; only a list that loaded is patched.
@MainActor
@Observable
public final class ChannelPins {
    /// The server's list, newest pin first; nil until the first successful load.
    public private(set) var pins: [ChannelPin]?
    public private(set) var loading = false
    public private(set) var loadFailure: WorkspaceFailure?

    public let channelID: String
    private let client: Client
    /// An older answer never replaces the list a newer load fetched.
    private var loadGeneration = 0
    /// The newest copy of every message `message:updated` delivered, by id. A list answer read
    /// before an edit can arrive after it, and the first load can still be in flight when the edit
    /// comes: either way the answer must not put the older copy back. Versions only grow.
    @ObservationIgnored private var newestCopies: [String: FeedMessage] = [:]

    public init(client: Client, channelID: String) {
        self.client = client
        self.channelID = channelID
    }

    /// Ids of the pinned messages, for the row mark and the Pin/Unpin menu choice.
    public var pinnedIDs: Set<String> {
        Set((pins ?? []).map(\.messageID))
    }

    public var count: Int { pins?.count ?? 0 }

    public func isPinned(_ messageID: String) -> Bool {
        pins?.contains { $0.messageID == messageID } ?? false
    }

    /// Every pin of the channel. Called when the channel opens and its panel does, and after a
    /// reconnect or a pin event: the server's list is the truth once events may have been missed.
    public func load() async {
        loadGeneration += 1
        let started = loadGeneration
        loading = true
        defer {
            if started == loadGeneration { loading = false }
        }
        do {
            let answer = try await client.pinsList(path: .init(channelId: channelID)).ok.body.json
            guard started == loadGeneration else { return }
            pins = answer.pins.compactMap(Self.pin).map(withNewestCopy)
            loadFailure = nil
        } catch {
            guard started == loadGeneration, !Self.isCancellation(error) else { return }
            loadFailure = WorkspaceFailure(error)
        }
    }

    /// Pins the message (`PUT`, idempotent on the server). A loaded list takes the answer at once;
    /// the refetch after the write reconciles it with everyone else's changes.
    public func pin(messageID: String) async throws {
        do {
            let answer = try await client.pinsPin(path: .init(channelId: channelID, messageId: messageID)).ok.body.json
            if let pinned = Self.pin(answer), let current = pins {
                pins = Self.withPin(current, withNewestCopy(pinned))
            }
        } catch {
            await load()
            throw error
        }
        await load()
    }

    /// Removes the pin (`DELETE`, idempotent: an already unpinned message answers 204). A loaded
    /// list drops it at once and is then refetched like after a pin.
    public func unpin(messageID: String) async throws {
        do {
            _ = try await client.pinsUnpin(path: .init(channelId: channelID, messageId: messageID)).noContent
            if let current = pins {
                pins = Self.withoutPin(current, messageID: messageID)
            }
        } catch {
            await load()
            throw error
        }
        await load()
    }

    /// The list with [pin] first and no other copy of its message: the server orders newest first.
    public nonisolated static func withPin(_ list: [ChannelPin]?, _ pin: ChannelPin) -> [ChannelPin] {
        [pin] + (list ?? []).filter { $0.messageID != pin.messageID }
    }

    /// The list without the pin of [messageID]; nil stays nil, because only a loaded list is patched.
    public nonisolated static func withoutPin(_ list: [ChannelPin]?, messageID: String) -> [ChannelPin]? {
        list?.filter { $0.messageID != messageID }
    }

    /// `pin:added` for this channel. The patch makes the change instant, the refetch makes it right.
    /// The refetch runs on its own: the socket hands events over one at a time, and a slow list must
    /// not hold up the events behind this one. Returns the refetch, for tests to wait on.
    @discardableResult
    public func applyPinAdded(_ pin: ChannelPin) -> Task<Void, Never>? {
        guard pin.channelID.caseInsensitiveCompare(channelID) == .orderedSame else { return nil }
        if let current = pins { pins = Self.withPin(current, withNewestCopy(pin)) }
        return refetch()
    }

    /// `pin:removed` for this channel.
    @discardableResult
    public func applyPinRemoved(messageID: String) -> Task<Void, Never> {
        if let current = pins { pins = Self.withoutPin(current, messageID: messageID) }
        return refetch()
    }

    /// Fetches the list again without waiting for it; a newer load always wins over an older one.
    @discardableResult
    public func refetch() -> Task<Void, Never> {
        Task { await load() }
    }

    /// `message:updated`: the pinned copy is replaced in place, but a late event never replaces a
    /// newer copy (the version only grows). Edits are already in the pinned copy's own event stream,
    /// so unlike pin additions and removals this one needs no refetch.
    public func applyMessageUpdated(_ message: FeedMessage) {
        if message.version >= (newestCopies[message.id]?.version ?? 0) {
            // Bounded: only edits that race a list answer matter, and a channel is rarely edited
            // this much while it is open.
            if newestCopies.count >= 500 { newestCopies.removeAll() }
            newestCopies[message.id] = message
        }
        guard let current = pins else { return }
        pins = current.map { pin in
            guard pin.messageID == message.id, message.version >= pin.message.version else { return pin }
            var updated = pin
            updated.message = message
            return updated
        }
    }

    /// `message:deleted`: the server removes the pin in the delete transaction and sends no
    /// `pin:removed`, so the list drops it here and refetches.
    @discardableResult
    public func applyMessageDeleted(messageID: String) -> Task<Void, Never> {
        if let current = pins { pins = Self.withoutPin(current, messageID: messageID) }
        return refetch()
    }

    /// The pin with the newest known copy of its message.
    private func withNewestCopy(_ pin: ChannelPin) -> ChannelPin {
        guard let newer = newestCopies[pin.messageID], newer.version > pin.message.version else { return pin }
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

    private nonisolated static func isCancellation(_ error: any Error) -> Bool {
        if error is CancellationError { return true }
        if let error = error as? ClientError { return isCancellation(error.underlyingError) }
        return (error as? URLError)?.code == .cancelled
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
