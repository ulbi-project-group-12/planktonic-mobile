import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// One order for everything the saved state compares: reads, writes and access losses. The list,
/// the channels' stores and the channel lists each see only their own part of it.
@MainActor
enum SavedOrder {
    private static var last = 0

    static func next() -> Int {
        last += 1
        return last
    }
}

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
    /// Messages whose queue still runs and whose mark it has already taken off on the server, with
    /// the moment of that. A failed write behind it leaves this state, whoever sent the one that
    /// succeeded, unless a later read shows the message saved again.
    @ObservationIgnored private var removedInQueue: [String: Int] = [:]
    /// The last write per message. A Remove tapped while its Save is still out must reach the
    /// server after it, or the message would stay saved against the user's last choice.
    @ObservationIgnored private var lastWrite: [String: Task<Void, any Error>] = [:]
    /// Set when the session or workspace that owns this store ends (sign-out, another workspace).
    /// A write still queued then is dropped.
    @ObservationIgnored public private(set) var retired = false
    /// Writes waiting for an earlier write of the same message; tests wait on it.
    @ObservationIgnored private(set) var queuedWrites = 0
    /// The latest write of one message has settled (successfully or not): the workspace list
    /// refetches, as the web invalidates it after either outcome.
    @ObservationIgnored private let onWriteSettled: @MainActor (String) -> Void

    public init(
        client: Client, channelID: String,
        onWriteSettled: @escaping @MainActor (String) -> Void = { _ in }
    ) {
        self.client = client
        self.channelID = channelID
        self.onWriteSettled = onWriteSettled
    }

    public func isSaved(_ messageID: String) -> Bool {
        ids?.contains(messageID) ?? false
    }

    public func load() async {
        guard !retired else { return }
        loadGeneration += 1
        let started = loadGeneration
        do {
            let answer = try await client.savedMessageListInChannel(path: .init(channelId: channelID)).ok.body.json
            guard !retired, started == loadGeneration, pendingWrites == 0 else { return }
            confirmed = Set(answer.messageIds)
            known = [:]
            showConfirmedAndChoices()
            loadFailure = nil
        } catch {
            guard !retired, started == loadGeneration, !isCancellation(error) else { return }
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
    /// [settled] runs in that order right after each request, before the ids refetch: true when
    /// the server applied the write.
    public func setSaved(
        _ saved: Bool, messageID: String, settled: (@MainActor (Bool) -> Void)? = nil
    ) async throws {
        guard !retired else {
            settled?(false)
            throw CancellationError()
        }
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
            do {
                // Checked on the main actor right before the request goes out, after the queue.
                guard !self.retired else { throw CancellationError() }
                if saved {
                    _ = try await client.savedMessageSave(path: .init(channelId: channelID, messageId: messageID)).noContent
                } else {
                    _ = try await client.savedMessageRemove(path: .init(channelId: channelID, messageId: messageID)).noContent
                }
            } catch {
                settled?(false)
                throw error
            }
            // Confirmed inside the queue, in the order the server applied the writes: the callers
            // resume in no guaranteed order, so a Save's caller must not undo a later Remove.
            self.confirm(saved, messageID: messageID)
            self.removedInQueue[messageID] = saved ? nil : SavedOrder.next()
            settled?(true)
        }
        lastWrite[messageID] = write
        let outcome = await write.result
        let latestForMessage = lastWrite[messageID] == write
        if latestForMessage {
            lastWrite[messageID] = nil
            choices[messageID] = nil
            removedInQueue[messageID] = nil
        }
        pendingWrites -= 1
        showConfirmedAndChoices()
        // Only the end of the message's queue is the server's final answer to the user's taps:
        // an earlier write settling while another waits behind it says nothing about that end.
        if latestForMessage, !retired { onWriteSettled(messageID) }
        if pendingWrites == 0 { await load() }
        if case .failure(let error) = outcome { throw error }
    }

    /// Whether the message's running queue has already taken the mark off on the server.
    func queueRemoved(_ messageID: String) -> Bool { removedInQueue[messageID] != nil }

    /// A list read started at [readAt] carried the message. After the queue's removal that means it
    /// was saved again elsewhere; an earlier read says nothing about the removal.
    func noteListed(_ messageID: String, readAt: Int) {
        if let removed = removedInQueue[messageID], readAt > removed { removedInQueue[messageID] = nil }
    }

    private func confirm(_ saved: Bool, messageID: String) {
        guard !retired else { return }
        if let current = confirmed {
            confirmed = Self.with(current, messageID: messageID, saved: saved)
        } else {
            known[messageID] = saved
        }
    }

    /// Ends the store with its session or workspace: writes not sent yet are never sent, and
    /// answers still on their way change nothing here.
    public func retire() {
        retired = true
    }

    /// The server dropped the message from the saved list (removed from the "Saved" screen, or
    /// the message was deleted): the mark goes at once, the refetch confirms it.
    @discardableResult
    public func applyRemoved(messageID: String) -> Task<Void, Never> {
        guard !retired else { return Task {} }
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
        guard !retired else { return }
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

    /// The same entry with another copy of its message (a live edit or deletion).
    func replacingMessage(_ message: FeedMessage) -> SavedMessage {
        SavedMessage(
            savedAt: savedAt, channelID: channelID, channelKind: channelKind, channelName: channelName,
            message: message)
    }
}

/// The workspace's "Saved" screen (UL-250): the user's saved messages, newest save first, a page
/// at a time. The server already leaves out channels the user can no longer read and sends a
/// deleted message as a textless tombstone. While the screen lives, message and access events patch
/// the loaded pages; a reconnect or a settled write refetches the same page span without letting an
/// answer read before an event replace its newer copy.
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
    /// Set when the session or workspace that owns this list ends. Answers already on their way
    /// are dropped with it, so they cannot reach another account's list.
    public private(set) var retired = false

    public let workspaceSlug: String
    private let client: Client
    /// Where a removal goes: the channel's own write queue, shared with its feed whether or not
    /// the feed exists.
    private let channelSaves: @MainActor (String) -> ChannelSavedMessages
    /// Told of the channels of the entries, also when nobody needs those any more.
    @ObservationIgnored private let seen: @MainActor ([String]) -> Void
    private var generation = 0
    /// When each removal settled, in [SavedOrder]: a read that started before that may still carry
    /// the entry and must not bring it back; a read that started after it is the truth (the
    /// message may have been saved again elsewhere).
    @ObservationIgnored private var removedAt: [String: Int] = [:]
    /// Removals still out, counted by message: a message saved again can be removed a second time.
    @ObservationIgnored private var pendingRemovals: [String: Int] = [:]
    /// The rows that removals still out took off the screen, with their places. A second removal of
    /// the same message finds no row, so the one that settles last puts back this one.
    @ObservationIgnored private var hiddenRows: [String: HiddenRow] = [:]
    /// Lost channels by lowercased id: when `channel:removed` came, or the channel list without it.
    /// A read that started before that may still carry the channel's entries; one that starts after
    /// it is the server's truth again, so access regained can bring the entries back.
    @ObservationIgnored private var channelRemovedAt: [String: Int] = [:]
    /// The start of the newest read that carried a channel's entries, by lowercased id: a loss
    /// from before it is over.
    @ObservationIgnored private var channelReadAt: [String: Int] = [:]
    /// Live edits and deletions of messages not shown, kept while a read or a removal is out so
    /// that neither brings the old copy back.
    @ObservationIgnored private var pendingChanges: [String: FeedMessage] = [:]
    /// How many default-size pages the loaded span occupies. A catch-up refetches the same span,
    /// so older entries already on screen neither vanish nor lose their place.
    @ObservationIgnored private var loadedPages = 0
    private static let pageLimit = 50

    private struct HiddenRow {
        var item: SavedMessage
        let index: Int
        let removalStartedAt: Int
    }

    public init(
        client: Client, workspaceSlug: String,
        channelSaves: @escaping @MainActor (String) -> ChannelSavedMessages,
        seen: @escaping @MainActor ([String]) -> Void = { _ in }
    ) {
        self.client = client
        self.seen = seen
        self.workspaceSlug = workspaceSlug
        self.channelSaves = channelSaves
    }

    public var hasMore: Bool { nextCursor != nil }

    /// The first page, replacing what was loaded. Called each time the screen opens.
    public func load() async {
        guard !retired else { return }
        generation += 1
        let started = generation
        let readAt = SavedOrder.next()
        loading = true
        defer { if started == generation { loading = false } }
        async let members: Void = loadNames()
        do {
            let page = try await page(.init())
            guard started == generation, !retired else {
                await members
                return
            }
            items = liveAdjusted(page.items, readAt: readAt, current: items ?? [])
            nextCursor = page.nextCursor
            loadedPages = 1
            loadFailure = nil
            moreFailed = false
        } catch {
            if started == generation, !retired, !isCancellation(error) { loadFailure = WorkspaceFailure(error) }
        }
        await members
    }

    private func page(
        _ query: Operations.SavedMessageList.Input.Query
    ) async throws -> Operations.SavedMessageList.Output.Ok.Body.JsonPayload {
        let page = try await client.savedMessageList(path: .init(slug: workspaceSlug), query: query).ok.body.json
        seen(page.items.map(\.message.channelId))
        return page
    }

    /// The next, older page. A reload started meanwhile wins: its answer replaces this one.
    public func loadMore() async {
        // A refresh replaces the pages: a page read from the old cursor must not follow it.
        guard !retired, let cursor = nextCursor, !loadingMore, !loading, items != nil else { return }
        let started = generation
        let readAt = SavedOrder.next()
        loadingMore = true
        defer { loadingMore = false }
        do {
            let page = try await page(.init(cursor: cursor))
            guard started == generation, !retired else { return }
            // Appended to the list as it is now: a removal that failed meanwhile has put its entry back.
            let older = liveAdjusted(page.items, readAt: readAt, current: items ?? [])
            items = Self.appending(older, to: items ?? [])
            nextCursor = page.nextCursor
            loadedPages += 1
            moreFailed = false
        } catch {
            guard started == generation, !retired, !isCancellation(error) else { return }
            moreFailed = true
        }
    }

    /// Reads the span already on screen again: after a reconnect, when events may have been missed,
    /// after a settled write, or as the retry of a failed reload. A failure keeps the rows and
    /// sets [loadFailure].
    public func catchUp() async {
        guard !retired else { return }
        if items == nil { await load() } else { await refreshLoadedPages() }
    }

    /// Catches up without waiting for it.
    func refetch() {
        Task { await catchUp() }
    }

    /// The message queue's latest write settled. As on the web, the workspace list is read again
    /// after either outcome: a failed removal returns to the server's state, and a message saved
    /// again takes the place its new `savedAt` gives it.
    func savedWriteSettled() {
        refetch()
    }

    /// Refetches as many default-size pages as are on screen, replacing them only when the whole
    /// span answers. Row identities stay stable, so the scroll position and the older-page state
    /// survive; the version-aware merge keeps copies newer than the answer.
    private func refreshLoadedPages() async {
        generation += 1
        let started = generation
        let readAt = SavedOrder.next()
        let pageCount = max(loadedPages, 1)
        // Paging from a cursor of the span being replaced would load the wrong page; the button
        // stays disabled for this short read instead of spending a request that must be dropped.
        loading = true
        defer { if started == generation { loading = false } }
        var rawPages: [[Operations.SavedMessageList.Output.Ok.Body.JsonPayload.ItemsPayloadPayload]] = []
        var cursor: String?
        var endCursor: String?
        var fetchedPages = 0
        do {
            while fetchedPages < pageCount {
                let page = try await page(.init(cursor: cursor, limit: String(Self.pageLimit)))
                guard started == generation, !retired else { return }
                rawPages.append(page.items)
                cursor = page.nextCursor
                endCursor = page.nextCursor
                fetchedPages += 1
                if page.nextCursor == nil { break }
            }
            // Everything since the first page is part of the list now; adjust the whole span at once.
            var refreshed: [SavedMessage] = []
            for payloads in rawPages {
                let batch = liveAdjusted(payloads, readAt: readAt, current: items ?? [])
                refreshed = Self.appending(batch, to: refreshed)
            }
            items = refreshed
            nextCursor = endCursor
            loadedPages = max(1, fetchedPages)
            loadFailure = nil
            moreFailed = false
        } catch {
            // A newer read reports its own outcome.
            guard started == generation, !retired, !isCancellation(error) else { return }
            loadFailure = WorkspaceFailure(error)
        }
    }

    /// Removes the message from the saved list. It leaves the screen at once and comes back where
    /// it was if the request fails.
    public func remove(_ item: SavedMessage) async throws {
        guard !retired else { throw CancellationError() }
        if let shown = items, let index = shown.firstIndex(where: { $0.id == item.id }) {
            hiddenRows[item.id] = HiddenRow(item: shown[index], index: index, removalStartedAt: SavedOrder.next())
            items?.remove(at: index)
        }
        pendingRemovals[item.id, default: 0] += 1
        let saves = channelSaves(item.channelID)
        // Handled when the request settles, not when the ids refetch after it ends: by then the
        // message may have been saved or removed again, or read from the server.
        try await saves.setSaved(false, messageID: item.message.id) { [weak self] applied in
            guard let self else { return }
            let others = pendingRemovals[item.id, default: 1] - 1
            pendingRemovals[item.id] = others > 0 ? others : nil
            guard !retired else { return }
            if applied {
                removedAt[item.id] = SavedOrder.next()
            }
            guard others == 0, let hidden = hiddenRows.removeValue(forKey: item.id) else { return }
            // An earlier write of the queue, from here or from the feed, may have removed the mark.
            if !applied, !saves.queueRemoved(item.message.id) { restore(hidden) }
        }
    }

    private func restore(_ hidden: HiddenRow) {
        let item = hidden.item
        // Access, not the personal mark, decides whether the row may be shown. A settled write
        // refetches the list, so regained access still brings the server's row back.
        guard !isLost(item.channelID), var current = items, !current.contains(where: { $0.id == item.id }) else { return }
        var restored = item
        if let change = pendingChanges[item.id], change.version > restored.message.version {
            restored = restored.replacingMessage(change)
        }
        current.insert(restored, at: min(hidden.index, current.count))
        items = current
    }

    /// An edit or a deletion that arrived live: the loaded copy is replaced in place; one not
    /// loaded yet is remembered for the page already on its way. Deleted messages stay in the
    /// list as tombstones, exactly as the server returns them.
    public func applyMessage(_ message: FeedMessage) {
        guard !retired else { return }
        if var current = items, let index = current.firstIndex(where: { $0.id == message.id }) {
            if current[index].message.version < message.version {
                current[index] = current[index].replacingMessage(message)
                items = current
            }
            return
        }
        rememberPendingChange(message)
    }

    /// Channels the user can no longer read: their entries leave the list at once. A page read
    /// before the event cannot bring them back; a read started after it is trusted again.
    public func forget(channels: [String]) {
        let now = SavedOrder.next()
        drop(channels: Dictionary(channels.map { ($0, now) }, uniquingKeysWith: { first, _ in first }))
    }

    /// The same for channels a channel list no longer named, each with the moment that answer came.
    /// The list is applied later: entries read again in between stay. A read that overlaps the
    /// answer may be the older of the two, so there the loss wins, and one read, started after the
    /// answer, settles it: it brings the rows back if access has returned. Only rows really taken
    /// off cost that read, so a list that names the same losses again asks for nothing.
    func forget(channels lost: [String: Int]) {
        if drop(channels: lost) { refetch() }
    }

    /// Whether any shown row went.
    @discardableResult
    private func drop(channels lost: [String: Int]) -> Bool {
        guard !retired, !lost.isEmpty else { return false }
        for (channelID, lostAt) in lost {
            let id = channelID.lowercased()
            channelRemovedAt[id] = max(lostAt, channelRemovedAt[id] ?? 0)
        }
        guard let shown = items else { return false }
        let left = shown.filter { !isLost($0.channelID) }
        guard left.count < shown.count else { return false }
        items = left
        return true
    }

    private func isLost(_ channelID: String) -> Bool {
        let id = channelID.lowercased()
        guard let lostAt = channelRemovedAt[id] else { return false }
        return lostAt > channelReadAt[id] ?? 0
    }

    /// Ends the list with its session or workspace: reads and removals already on their way drop
    /// their answers instead of touching the next account's state.
    public func retire() {
        retired = true
        generation += 1
    }

    private func rememberPendingChange(_ message: FeedMessage) {
        guard loading || loadingMore || !pendingRemovals.isEmpty else {
            // The next read starts after these changes and brings them itself.
            pendingChanges.removeAll()
            return
        }
        if let kept = pendingChanges[message.id], kept.version >= message.version { return }
        pendingChanges[message.id] = message
    }

    /// The server's page items as the list may admit them now, with live changes that arrived
    /// while the request was out and with any newer copy already on screen kept over a stale read.
    private func liveAdjusted(
        _ payloads: [Operations.SavedMessageList.Output.Ok.Body.JsonPayload.ItemsPayloadPayload],
        readAt: Int, current: [SavedMessage]
    ) -> [SavedMessage] {
        let shown = Dictionary(current.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        let read = payloads.compactMap(Self.item)
        for item in read {
            channelReadAt[item.channelID.lowercased()] = readAt
            channelSaves(item.channelID).noteListed(item.id, readAt: readAt)
            // Not shown while its removal is out, but a failed removal must not bring back an older
            // copy. A read that started after the removal also has the newer `savedAt` and channel.
            guard let hidden = hiddenRows[item.id] else { continue }
            let kept = hidden.item.message
            guard readAt > hidden.removalStartedAt || item.message.version > kept.version else { continue }
            hiddenRows[item.id]?.item = kept.version > item.message.version ? item.replacingMessage(kept) : item
        }
        return read.filter { admits($0, readAt: readAt) }.map { item in
            var item = item
            if let change = pendingChanges[item.id], change.version > item.message.version {
                item = item.replacingMessage(change)
            }
            if let existing = shown[item.id], existing.message.version > item.message.version {
                item = item.replacingMessage(existing.message)
            }
            return item
        }
    }

    /// Whether an entry of a read that started at [readAt] may show: not while its removal is out,
    /// not if its removal settled after the read began, and not if its channel was lost after the
    /// read began.
    private func admits(_ item: SavedMessage, readAt: Int) -> Bool {
        if pendingRemovals[item.id] != nil { return false }
        if let settled = removedAt[item.id], settled > readAt { return false }
        if let lost = channelRemovedAt[item.channelID.lowercased()], lost > readAt { return false }
        return true
    }

    /// [page] after [list], without a second copy of a message already shown: a save made while
    /// paging shifts the pages by one. When the shifted copy is the newer one, it updates the row
    /// already shown instead of disappearing with the duplicate.
    public nonisolated static func appending(_ page: [SavedMessage], to list: [SavedMessage]) -> [SavedMessage] {
        var result = list
        var positions = Dictionary(list.enumerated().map { ($0.element.id, $0.offset) }, uniquingKeysWith: { first, _ in first })
        for item in page {
            if let index = positions[item.id] {
                if item.message.version > result[index].message.version { result[index] = item }
            } else {
                positions[item.id] = result.count
                result.append(item)
            }
        }
        return result
    }

    private func loadNames() async {
        guard
            let members = try? await client.workspaceListMembers(path: .init(slug: workspaceSlug)).ok.body.json
        else { return }
        guard !retired else { return }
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
                version: message.version, forwarded: ForwardedOriginal(message.forwarded)))
    }
}

private func isCancellation(_ error: any Error) -> Bool {
    if error is CancellationError { return true }
    if let error = error as? ClientError { return isCancellation(error.underlyingError) }
    return (error as? URLError)?.code == .cancelled
}
