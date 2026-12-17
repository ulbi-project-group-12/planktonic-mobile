import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// Which messages of one open channel the user saved for themself (UL-250), behind the feed rows'
/// marks and the Save / Remove menu choice. A save is personal, so no socket event carries it:
/// opening the channel and every settled write fetch the ids again, as the web does on focus.
@MainActor
@Observable
public final class ChannelSavedMessages {
    /// The saved ids of the channel; nil until the first successful load.
    public private(set) var ids: Set<String>?
    public private(set) var loadFailure: WorkspaceFailure?

    public let channelID: String
    private let client: Client
    /// An answer read before a newer load or a write never replaces what they set.
    private var loadGeneration = 0
    /// Writes not settled yet: a list read meanwhile may predate them, so it is not applied and
    /// the last write to settle fetches again.
    @ObservationIgnored private var pendingWrites = 0
    /// The last write per message. A Remove tapped while its Save is still out must reach the
    /// server after it, or the message would stay saved against the user's last choice.
    @ObservationIgnored private var lastWrite: [String: Task<Void, any Error>] = [:]

    public init(client: Client, channelID: String) {
        self.client = client
        self.channelID = channelID
    }

    public func isSaved(_ messageID: String) -> Bool {
        ids?.contains(messageID) ?? false
    }

    public func load() async {
        loadGeneration += 1
        let started = loadGeneration
        do {
            let answer = try await client.savedMessageListInChannel(path: .init(channelId: channelID)).ok.body.json
            guard started == loadGeneration, pendingWrites == 0 else { return }
            ids = Set(answer.messageIds)
            loadFailure = nil
        } catch {
            guard started == loadGeneration, !isCancellation(error) else { return }
            loadFailure = WorkspaceFailure(error)
        }
    }

    /// Fetches the ids again without waiting for them.
    @discardableResult
    public func refetch() -> Task<Void, Never> {
        Task { await load() }
    }

    /// Saves (`PUT`) or removes (`DELETE`) the message; both are idempotent on the server. A loaded
    /// set flips at once and the message goes back to its earlier state if the request fails.
    /// Requests for one message go out in the order they were made; others do not wait.
    public func setSaved(_ saved: Bool, messageID: String) async throws {
        let wasSaved = isSaved(messageID)
        if let current = ids { ids = Self.with(current, messageID: messageID, saved: saved) }
        pendingWrites += 1
        // A list answer already on its way was read before this write.
        loadGeneration += 1
        let previous = lastWrite[messageID]
        let client = client
        let channelID = channelID
        let write = Task<Void, any Error> {
            // The earlier request's outcome is its own caller's business: this one runs either way.
            _ = await previous?.result
            if saved {
                _ = try await client.savedMessageSave(path: .init(channelId: channelID, messageId: messageID)).noContent
            } else {
                _ = try await client.savedMessageRemove(path: .init(channelId: channelID, messageId: messageID)).noContent
            }
        }
        lastWrite[messageID] = write
        let outcome = await write.result
        if lastWrite[messageID] == write { lastWrite[messageID] = nil }
        pendingWrites -= 1
        if case .failure = outcome, let current = ids {
            ids = Self.with(current, messageID: messageID, saved: wasSaved)
        }
        if pendingWrites == 0 { await load() }
        if case .failure(let error) = outcome { throw error }
    }

    /// The server dropped the message from the saved list (removed from the "Saved" screen, or
    /// the message was deleted): the mark goes at once, the refetch confirms it.
    @discardableResult
    public func applyRemoved(messageID: String) -> Task<Void, Never> {
        if let current = ids { ids = Self.with(current, messageID: messageID, saved: false) }
        return refetch()
    }

    public nonisolated static func with(_ ids: Set<String>, messageID: String, saved: Bool) -> Set<String> {
        var next = ids
        if saved { next.insert(messageID) } else { next.remove(messageID) }
        return next
    }
}

/// One entry of the workspace's "Saved" list: the message as saved, and where it lives.
public struct SavedMessage: Equatable, Identifiable, Sendable {
    public enum ChannelKind: Equatable, Sendable {
        case publicChannel, privateChannel, direct, group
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
}

/// The workspace's "Saved" screen (UL-250): the user's saved messages, newest save first, a page
/// at a time. The server already leaves out channels the user can no longer read and sends a
/// deleted message as a textless tombstone; this only pages, names authors and removes.
@MainActor
@Observable
public final class SavedMessagesList {
    /// Loaded pages, in the server's order; nil until the first page loads.
    public private(set) var items: [SavedMessage]?
    public private(set) var nextCursor: String?
    public private(set) var loading = false
    public private(set) var loadingMore = false
    public private(set) var loadFailure: WorkspaceFailure?
    /// The last "Show older" failed; the button stays as the retry.
    public private(set) var moreFailed = false
    /// Workspace members' names by user id, for the author line.
    public private(set) var names: [String: String] = [:]

    public let workspaceSlug: String
    private let client: Client
    /// Where a removal goes when the message's channel is open: its own ids then flip with the
    /// list, and its writes stay in order. nil sends the request from here.
    private let channelSaves: @MainActor (String) -> ChannelSavedMessages?
    private var generation = 0

    public init(
        client: Client, workspaceSlug: String,
        channelSaves: @escaping @MainActor (String) -> ChannelSavedMessages? = { _ in nil }
    ) {
        self.client = client
        self.workspaceSlug = workspaceSlug
        self.channelSaves = channelSaves
    }

    public var hasMore: Bool { nextCursor != nil }

    /// The first page, replacing what was loaded. Called each time the screen opens.
    public func load() async {
        generation += 1
        let started = generation
        loading = true
        defer { if started == generation { loading = false } }
        async let members: Void = loadNames()
        do {
            let page = try await client.savedMessageList(path: .init(slug: workspaceSlug), query: .init()).ok.body.json
            guard started == generation else {
                await members
                return
            }
            items = page.items.compactMap(Self.item)
            nextCursor = page.nextCursor
            loadFailure = nil
            moreFailed = false
        } catch {
            if started == generation, !isCancellation(error) { loadFailure = WorkspaceFailure(error) }
        }
        await members
    }

    /// The next, older page. A reload started meanwhile wins: its answer replaces this one.
    public func loadMore() async {
        guard let cursor = nextCursor, !loadingMore, let current = items else { return }
        let started = generation
        loadingMore = true
        defer { loadingMore = false }
        do {
            let page = try await client.savedMessageList(
                path: .init(slug: workspaceSlug), query: .init(cursor: cursor)
            ).ok.body.json
            guard started == generation else { return }
            items = Self.appending(page.items.compactMap(Self.item), to: current)
            nextCursor = page.nextCursor
            moreFailed = false
        } catch {
            guard started == generation, !isCancellation(error) else { return }
            moreFailed = true
        }
    }

    /// Removes the message from the saved list. It leaves the screen at once and comes back where
    /// it was if the request fails.
    public func remove(_ item: SavedMessage) async throws {
        let index = items?.firstIndex { $0.id == item.id }
        items?.removeAll { $0.id == item.id }
        do {
            if let saves = channelSaves(item.channelID) {
                try await saves.setSaved(false, messageID: item.message.id)
            } else {
                _ = try await client.savedMessageRemove(
                    path: .init(channelId: item.channelID, messageId: item.message.id)
                ).noContent
            }
        } catch {
            if let index, var current = items, !current.contains(where: { $0.id == item.id }) {
                current.insert(item, at: min(index, current.count))
                items = current
            }
            throw error
        }
    }

    /// [page] after [list], without a second copy of a message already shown: a save made while
    /// paging shifts the pages by one.
    public nonisolated static func appending(_ page: [SavedMessage], to list: [SavedMessage]) -> [SavedMessage] {
        let shown = Set(list.map(\.id))
        return list + page.filter { !shown.contains($0.id) }
    }

    private func loadNames() async {
        guard
            let members = try? await client.workspaceListMembers(path: .init(slug: workspaceSlug)).ok.body.json
        else { return }
        names = Dictionary(members.map { ($0.userId, $0.name) }, uniquingKeysWith: { first, _ in first })
    }

    private nonisolated static func item(
        _ payload: Operations.SavedMessageList.Output.Ok.Body.JsonPayload.ItemsPayloadPayload
    ) -> SavedMessage? {
        let message = payload.message
        guard let seq = Int64(message.seq) else { return nil }
        let kind: SavedMessage.ChannelKind =
            switch payload.channel._type {
            case ._public: .publicChannel
            case ._private: .privateChannel
            case .dm: .direct
            case .group: .group
            }
        return SavedMessage(
            savedAt: payload.savedAt, channelID: payload.channel.id, channelKind: kind,
            channelName: payload.channel.name,
            message: FeedMessage(
                id: message.id, clientMsgId: message.clientMsgId.lowercased(), seq: seq, authorId: message.authorId,
                body: message.body, createdAt: message.createdAt, editedAt: message.editedAt,
                deletedAt: message.deletedAt, deletedByModerator: message.deletedByModerator,
                version: message.version))
    }
}

private func isCancellation(_ error: any Error) -> Bool {
    if error is CancellationError { return true }
    if let error = error as? ClientError { return isCancellation(error.underlyingError) }
    return (error as? URLError)?.code == .cancelled
}
