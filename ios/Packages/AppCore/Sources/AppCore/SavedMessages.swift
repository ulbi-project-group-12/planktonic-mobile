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
    /// The saved ids the feed shows: the server's set with the user's unsettled choices on top;
    /// nil until the first successful load.
    public private(set) var ids: Set<String>?
    public private(set) var loadFailure: WorkspaceFailure?

    public let channelID: String
    private let client: Client
    /// An answer read before a newer load or a write never replaces what they set.
    private var loadGeneration = 0
    /// What the server confirmed: the last list, plus every write that succeeded since. A failed
    /// write falls back to this, never to an earlier optimistic choice.
    @ObservationIgnored private var confirmed: Set<String>?
    /// Writes that succeeded while no list has loaded: the rest of the set is unknown, but these
    /// messages are known, until a list loads.
    @ObservationIgnored private var known: [String: Bool] = [:]
    /// The latest choice per message whose writes have not all settled.
    @ObservationIgnored private var choices: [String: Bool] = [:]
    /// Writes not settled yet: a list read meanwhile may predate them, so it is not applied and
    /// the last write to settle fetches again.
    @ObservationIgnored private var pendingWrites = 0
    /// The last write per message. A Remove tapped while its Save is still out must reach the
    /// server after it, or the message would stay saved against the user's last choice.
    @ObservationIgnored private var lastWrite: [String: Task<Void, any Error>] = [:]
    /// Set when the session or workspace that owns this store ends (sign-out, another workspace).
    /// The client is shared and signs each request with the tokens current when it goes out, so a
    /// write still queued then would carry this user's choice into the next account: it is dropped.
    @ObservationIgnored public private(set) var retired = false
    /// Writes waiting for an earlier write of the same message; tests wait on it.
    @ObservationIgnored private(set) var queuedWrites = 0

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
            confirmed = Set(answer.messageIds)
            known = [:]
            showConfirmedAndChoices()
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
    /// set flips at once; once the message's writes settle it shows what the server confirmed.
    /// Requests for one message go out in the order they were made; others do not wait.
    public func setSaved(_ saved: Bool, messageID: String) async throws {
        choices[messageID] = saved
        showConfirmedAndChoices()
        pendingWrites += 1
        // A list answer already on its way was read before this write.
        loadGeneration += 1
        let previous = lastWrite[messageID]
        let client = client
        let channelID = channelID
        let write = Task<Void, any Error> {
            // The earlier request's outcome is its own caller's business: this one runs either way.
            if let previous {
                self.queuedWrites += 1
                _ = await previous.result
                self.queuedWrites -= 1
            }
            // Checked on the main actor right before the request goes out, after the queue.
            guard !self.retired else { throw CancellationError() }
            if saved {
                _ = try await client.savedMessageSave(path: .init(channelId: channelID, messageId: messageID)).noContent
            } else {
                _ = try await client.savedMessageRemove(path: .init(channelId: channelID, messageId: messageID)).noContent
            }
            // Confirmed inside the queue, in the order the server applied the writes: the callers
            // resume in no guaranteed order, so a Save's caller must not undo a later Remove.
            self.confirm(saved, messageID: messageID)
        }
        lastWrite[messageID] = write
        let outcome = await write.result
        if lastWrite[messageID] == write {
            lastWrite[messageID] = nil
            choices[messageID] = nil
        }
        pendingWrites -= 1
        showConfirmedAndChoices()
        if pendingWrites == 0 { await load() }
        if case .failure(let error) = outcome { throw error }
    }

    private func confirm(_ saved: Bool, messageID: String) {
        if let current = confirmed {
            confirmed = Self.with(current, messageID: messageID, saved: saved)
        } else {
            known[messageID] = saved
        }
    }

    /// Ends the store with its session or workspace: writes not sent yet are never sent.
    public func retire() {
        retired = true
    }

    /// The server dropped the message from the saved list (removed from the "Saved" screen, or
    /// the message was deleted): the mark goes at once, the refetch confirms it.
    @discardableResult
    public func applyRemoved(messageID: String) -> Task<Void, Never> {
        if let current = confirmed {
            confirmed = Self.with(current, messageID: messageID, saved: false)
        } else {
            known[messageID] = false
        }
        showConfirmedAndChoices()
        return refetch()
    }

    /// Without a loaded list only the messages written here are known; the others count as not
    /// saved until a list loads, and the set stays nil when nothing is known at all.
    private func showConfirmedAndChoices() {
        let base: Set<String>?
        if let confirmed {
            base = confirmed
        } else if known.isEmpty, choices.isEmpty {
            base = nil
        } else {
            base = Set(known.filter(\.value).keys)
        }
        ids = base.map { set in
            choices.reduce(set) { Self.with($0, messageID: $1.key, saved: $1.value) }
        }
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
        /// A type added to the api after this version: shown in a general way, never dropped.
        case other

        init(serverType: String) {
            switch serverType {
            case "PUBLIC": self = .publicChannel
            case "PRIVATE": self = .privateChannel
            case "DM": self = .direct
            case "GROUP": self = .group
            default: self = .other
            }
        }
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
    /// Orders reads and removals: a read that started before a removal settled may still carry
    /// the entry and must not bring it back; a read that started after it is the truth (the
    /// message may have been saved again elsewhere).
    @ObservationIgnored private var clock = 0
    @ObservationIgnored private var pendingRemovals: Set<String> = []
    @ObservationIgnored private var removedAt: [String: Int] = [:]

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
        clock += 1
        let readAt = clock
        loading = true
        defer { if started == generation { loading = false } }
        async let members: Void = loadNames()
        do {
            let page = try await client.savedMessageList(path: .init(slug: workspaceSlug), query: .init()).ok.body.json
            guard started == generation else {
                await members
                return
            }
            items = page.items.compactMap(Self.item).filter { admits($0.id, readAt: readAt) }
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
        // A refresh replaces the pages: a page read from the old cursor must not follow it.
        guard let cursor = nextCursor, !loadingMore, !loading, items != nil else { return }
        let started = generation
        clock += 1
        let readAt = clock
        loadingMore = true
        defer { loadingMore = false }
        do {
            let page = try await client.savedMessageList(
                path: .init(slug: workspaceSlug), query: .init(cursor: cursor)
            ).ok.body.json
            guard started == generation else { return }
            // Appended to the list as it is now: a removal that failed meanwhile has put its entry back.
            let older = page.items.compactMap(Self.item).filter { admits($0.id, readAt: readAt) }
            items = Self.appending(older, to: items ?? [])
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
        pendingRemovals.insert(item.id)
        defer { pendingRemovals.remove(item.id) }
        do {
            if let saves = channelSaves(item.channelID) {
                try await saves.setSaved(false, messageID: item.message.id)
            } else {
                _ = try await client.savedMessageRemove(
                    path: .init(channelId: item.channelID, messageId: item.message.id)
                ).noContent
            }
            clock += 1
            removedAt[item.id] = clock
        } catch {
            if let index, var current = items, !current.contains(where: { $0.id == item.id }) {
                current.insert(item, at: min(index, current.count))
                items = current
            }
            throw error
        }
    }

    /// Whether an entry of a read that started at [readAt] may show: not while its removal is out,
    /// and not if its removal settled after the read began.
    private func admits(_ id: String, readAt: Int) -> Bool {
        if pendingRemovals.contains(id) { return false }
        if let settled = removedAt[id], settled > readAt { return false }
        return true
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
        return SavedMessage(
            savedAt: payload.savedAt, channelID: payload.channel.id, channelKind: .init(serverType: payload.channel._type),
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
