import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// The filters of a message search (UL-364). `from` and `to` may be any instant of their chosen
/// local day; the API interval turns them into whole days.
public struct SearchFilters: Equatable, Sendable {
    public var projectID: String? {
        didSet {
            // A channel belongs to one project: another project cannot keep it.
            if projectID != oldValue { channelID = nil }
        }
    }
    public var channelID: String?
    public var authorID: String?
    public var from: Date?
    public var to: Date?

    public init(
        projectID: String? = nil, channelID: String? = nil, authorID: String? = nil,
        from: Date? = nil, to: Date? = nil
    ) {
        self.projectID = projectID
        self.channelID = channelID
        self.authorID = authorID
        self.from = from
        self.to = to
    }

    public var isEmpty: Bool {
        projectID == nil && channelID == nil && authorID == nil && from == nil && to == nil
    }

    /// Drops a project or channel that is no longer offered: the user lost it, and its id would
    /// only make every search come back empty. [available] is the directory's `filterChannels`.
    public mutating func keep(within available: [String: [ChannelSummary]]) {
        guard let projectID else { return }
        guard let channels = available[projectID] else {
            self.projectID = nil
            return
        }
        if let channelID, !channels.contains(where: { $0.id == channelID }) { self.channelID = nil }
    }

    /// The half-open API interval of the chosen days: `from` at the start of its day, `to` at the
    /// start of the next one, in [calendar]. Calendar arithmetic, never 86,400 seconds, because a
    /// daylight-saving day need not be 24 hours long. A backwards range means the same days.
    public func apiInterval(calendar: Calendar = .current) -> (from: Date?, to: Date?) {
        var first = from
        var last = to
        if let from, let to, from > to {
            first = to
            last = from
        }
        let startOfDay: (Date) -> Date = { calendar.startOfDay(for: $0) }
        return (
            first.map(startOfDay),
            last.map { calendar.date(byAdding: .day, value: 1, to: startOfDay($0)) ?? startOfDay($0) }
        )
    }
}

/// The query ready to send: no NULs (the server rejects them), trimmed, and at most as many
/// UTF-16 code units as the server's JavaScript length limit. The cut never splits a Character.
public func normalizeQuery(_ raw: String) -> String {
    let cleaned = raw.filter { $0 != "\0" }.trimmingCharacters(in: .whitespacesAndNewlines)
    var result = ""
    var length = 0
    for character in cleaned {
        let width = String(character).utf16.count
        guard length + width <= 200 else { break }
        result.append(character)
        length += width
    }
    return result
}

/// A piece of a hit's text; `match` marks a word the query matched.
public struct SearchFragment: Equatable, Sendable {
    public let text: String
    public let match: Bool

    public init(text: String, match: Bool) {
        self.text = text
        self.match = match
    }
}

/// One found message. `fragments` are plain text and `highlighted` concatenates them as such:
/// markup in a message stays visible text, never Markdown or HTML.
public struct SearchHit: Equatable, Identifiable, Sendable {
    public let id: String
    public let seq: Int64
    public let channelID: String
    public let kind: SavedMessage.ChannelKind
    /// The project channel's name; nil for a DM or a group.
    public let channelName: String?
    public let authorID: String
    public let authorName: String
    public let createdAt: Date
    public let editedAt: Date?
    public let text: String
    public let fragments: [SearchFragment]

    public init(
        id: String, seq: Int64, channelID: String, kind: SavedMessage.ChannelKind, channelName: String?,
        authorID: String, authorName: String, createdAt: Date, editedAt: Date?, text: String,
        fragments: [SearchFragment]
    ) {
        self.id = id
        self.seq = seq
        self.channelID = channelID
        self.kind = kind
        self.channelName = channelName
        self.authorID = authorID
        self.authorName = authorName
        self.createdAt = createdAt
        self.editedAt = editedAt
        self.text = text
        self.fragments = fragments
    }

    /// What the row shows; a hit whose server answer carried no fragments falls back to its text.
    public var shownFragments: [SearchFragment] {
        fragments.isEmpty ? [SearchFragment(text: text, match: false)] : fragments
    }

    /// The matched words, each once, in the order shown: VoiceOver cannot see the highlight.
    public var matchedWords: [String] {
        var seen: Set<String> = []
        return shownFragments.filter { $0.match && seen.insert($0.text.lowercased()).inserted }.map(\.text)
    }

    /// The fragments as one attributed string. Matched runs are strongly emphasized here; the
    /// screen adds its theme-aware highlight background as a SwiftUI attribute.
    public var highlighted: AttributedString {
        var result = AttributedString()
        for fragment in shownFragments {
            var run = AttributedString(fragment.text)
            if fragment.match { run.inlinePresentationIntent = .stronglyEmphasized }
            result.append(run)
        }
        return result
    }
}

/// A member offered in the author filter.
public struct SearchAuthor: Equatable, Identifiable, Sendable {
    public let id: String
    public let name: String

    public init(id: String, name: String) {
        self.id = id
        self.name = name
    }
}

/// One workspace's message search (UL-381, filters UL-364). A search is sent only when the field
/// is submitted, as on the web: each one is a ranked full-text query, not something to run per
/// letter. The directory keeps this value for the workspace, so a layout switch or leaving the
/// tab does not lose the field or the results.
@MainActor
@Observable
public final class MessageSearch {
    /// The search field as typed; `query` is the last submitted, normalized form of it.
    public var text = ""
    public private(set) var query = ""
    public private(set) var filters = SearchFilters()
    /// The loaded pages in the server's order; nil until the first answer of this search.
    public private(set) var hits: [SearchHit]? {
        didSet { if hits == nil { unconfirmedHits.settle() } }
    }
    /// True when the first page came from the server's similarity fallback.
    public private(set) var approximate = false
    public private(set) var nextCursor: String?
    public private(set) var loading = false
    public private(set) var loadingMore = false
    public private(set) var loadFailure: WorkspaceFailure?
    /// The last "Show more" failed; the shown hits stay and the button is the retry.
    public private(set) var moreFailed = false
    public private(set) var members: [SearchAuthor] = [] {
        didSet { if members.isEmpty { unconfirmedMembers.settle() } }
    }
    public private(set) var membersFailed = false

    public let workspaceSlug: String
    private let client: Client
    /// Which search is current. Together with cancelling the task it keeps a stale answer or
    /// error from replacing the newer search, however the two finish. It moves before every
    /// cancel here, so an error of the current search is always one to show.
    private var generation = 0
    private var membersGeneration = 0
    @ObservationIgnored private var searchTask: Task<Void, Never>?
    @ObservationIgnored private var moreTask: Task<Void, Never>?
    @ObservationIgnored private var membersTask: Task<Void, Never>?
    /// Channels the user lost during this search, lowercased: a page read before the loss must not
    /// bring them back. A new search starts afresh, since the access may have been given back.
    @ObservationIgnored private var forgottenChannels: Set<String> = []
    /// Set when the session or workspace that owns this search ends: a queued request must never go
    /// out afterwards.
    @ObservationIgnored public private(set) var retired = false

    /// Told of the channels of the hits, also when nobody needs those any more.
    @ObservationIgnored private let seen: @MainActor ([String]) -> Void
    /// The server refused the workspace to a request asked for at this moment.
    @ObservationIgnored var onRefused: @MainActor (Int) -> Void = { _ in }
    /// While the workspace is refused nothing is asked for: no answer could show. `workspaceIsBack` asks then.
    @ObservationIgnored var watch = RefusalWatch()

    @ObservationIgnored private var unconfirmedHits = UnconfirmedRows()
    @ObservationIgnored private var unconfirmedMembers = UnconfirmedRows()
    @ObservationIgnored var clock: any PauseClock = SystemPauseClock()
    /// Without a connection no loss is heard.
    @ObservationIgnored var isConnected: @MainActor () -> Bool = { true }
    /// The pages that `hits` are of, or are to be of once they are read: a connect asks for as many again.
    @ObservationIgnored private var pages = 0

    public init(client: Client, workspaceSlug: String, seen: @escaping @MainActor ([String]) -> Void = { _ in }) {
        self.client = client
        self.seen = seen
        self.workspaceSlug = workspaceSlug
    }

    public var hasMore: Bool { nextCursor != nil }

    /// Submits the field. An empty normalized query does nothing, so it cannot wipe out the
    /// results of the search still named by `query`.
    @discardableResult
    public func submit() -> Task<Void, Never>? {
        guard !retired else { return nil }
        let normalized = normalizeQuery(text)
        guard !normalized.isEmpty else { return nil }
        query = normalized
        return beginSearch()
    }

    /// Applies the filter sheet's draft. With no submitted query the filters are only kept for
    /// the next one; with a query a changed set starts the search again.
    @discardableResult
    public func applyFilters(_ next: SearchFilters) -> Task<Void, Never>? {
        guard !retired else { return nil }
        let changed = next != filters
        filters = next
        guard changed, !query.isEmpty else { return nil }
        return beginSearch()
    }

    /// Repeats the first page of the same search after its error.
    @discardableResult
    public func retry() -> Task<Void, Never>? {
        guard !retired, !query.isEmpty else { return nil }
        return beginSearch()
    }

    /// The next page, behind the cursor the last answer returned. Only one page of the current
    /// search loads at a time; a new search resets the flag at once, so it need not wait for the
    /// cancelled page of the old one to finish settling.
    @discardableResult
    public func loadMore() -> Task<Void, Never>? {
        guard !retired, let cursor = nextCursor, !loading, !loadingMore, hits != nil else { return nil }
        let started = generation
        let query = query
        let filters = filters
        loadingMore = true
        moreFailed = false
        let task = Task<Void, Never> {
            await self.runNextPage(generation: started, query: query, filters: filters, cursor: cursor)
        }
        moreTask = task
        return task
    }

    /// The members the author filter offers. The sheet retries this after a failure.
    @discardableResult
    public func loadMembers() -> Task<Void, Never>? {
        guard !retired else { return nil }
        membersGeneration += 1
        let started = membersGeneration
        membersTask?.cancel()
        guard !watch.isRefused() else {
            membersFailed = true
            return nil
        }
        membersFailed = false
        let task = Task<Void, Never> {
            guard !self.retired else { return }
            let askedAt = SavedOrder.next()
            do {
                let answer = try await self.client.workspaceListMembers(path: .init(slug: self.workspaceSlug)).ok.body.json
                guard started == self.membersGeneration, !self.retired else { return }
                self.members = answer.map { SearchAuthor(id: $0.userId, name: $0.name) }
                self.unconfirmedMembers.settle()
                self.membersFailed = false
            } catch {
                if ChannelDirectory.isRefusal(error) { self.onRefused(askedAt) }
                guard started == self.membersGeneration, !self.retired else { return }
                self.membersFailed = true
                if self.unconfirmedMembers.failed(isConnected: self.isConnected()) { self.members = [] }
            }
        }
        membersTask = task
        return task
    }

    /// The hits of before a connect may name what was lost since (`UnconfirmedRows`), and so may the people. Both are read
    /// again, the hits with as many pages as there were or were asked for. What is typed and picked stays.
    func connected() {
        guard !retired else { return }
        if membersTask != nil {
            _ = unconfirmedMembers.connected(hasRows: !members.isEmpty, on: clock) { [weak self] in self?.members = [] }
            loadMembers()
        }
        guard !query.isEmpty else { return }
        _ = unconfirmedHits.connected(hasRows: hits != nil, on: clock) { [weak self] in self?.takeOut() }
        readPages(pages + (loadingMore ? 1 : 0))
    }

    /// No read has confirmed the hits. One that is out brings them back: it has not failed.
    private func takeOut(_ failure: WorkspaceFailure? = nil) {
        (hits, nextCursor, approximate, moreFailed) = (nil, nil, false, false)
        loadFailure = failure
    }

    /// Channels the user can no longer read (`channel:removed`): their hits go, and an answer
    /// read before the event filters them too rather than bringing them back.
    public func forget(channels: [String]) {
        guard !retired else { return }
        let dropped = Set(channels.map { $0.lowercased() })
        forgottenChannels.formUnion(dropped)
        hits?.removeAll { dropped.contains($0.channelID.lowercased()) }
    }

    /// The projects and channels on offer changed. A filter that lost its project or channel goes,
    /// and a search it narrowed runs again: neither its hits nor its cursor fit the wider one.
    @discardableResult
    public func keepFilters(within available: [String: [ChannelSummary]]) -> Task<Void, Never>? {
        var next = filters
        next.keep(within: available)
        return applyFilters(next)
    }

    /// The server refused the workspace. What was found goes, and so does an answer on its way. What the reader typed and
    /// picked stays.
    func workspaceWasRefused() {
        guard !retired else { return }
        generation += 1
        membersGeneration += 1
        searchTask?.cancel()
        moreTask?.cancel()
        membersTask?.cancel()
        (hits, nextCursor, approximate, loading, loadingMore, moreFailed) = (nil, nil, false, false, false, false)
        if membersTask != nil { (members, membersFailed) = ([], true) }
        if !query.isEmpty { loadFailure = .workspaceNotFound }
    }

    /// The reader is let in again: what was on screen is asked for anew.
    func workspaceIsBack() {
        if membersFailed { loadMembers() }
        if hits == nil, !loading { retry() }
    }

    /// Ends the search with its session or workspace: cancel everything, clear it, and never
    /// send another request or apply another answer.
    public func retire() {
        retired = true
        generation += 1
        membersGeneration += 1
        searchTask?.cancel()
        moreTask?.cancel()
        membersTask?.cancel()
        text = ""
        query = ""
        filters = SearchFilters()
        hits = nil
        approximate = false
        nextCursor = nil
        loading = false
        loadingMore = false
        loadFailure = nil
        moreFailed = false
        members = []
        membersFailed = false
        forgottenChannels = []
    }

    /// Waits for the first page on its way, whoever started it; tests use it.
    func settle() async { await searchTask?.value }

    private func beginSearch() -> Task<Void, Never>? {
        takeOut()
        return readPages(1)
    }

    /// From the first one. The hits there are stay until they have come.
    @discardableResult
    private func readPages(_ count: Int) -> Task<Void, Never>? {
        generation += 1
        let started = generation
        pages = count
        searchTask?.cancel()
        moreTask?.cancel()
        forgottenChannels = []
        (loadingMore, moreFailed, loadFailure) = (false, false, nil)
        guard !watch.isRefused() else {
            loadFailure = .workspaceNotFound
            return nil
        }
        loading = true
        let query = query
        let filters = filters
        let task = Task<Void, Never> {
            await self.runPages(count, generation: started, query: query, filters: filters)
        }
        searchTask = task
        return task
    }

    private func runPages(_ count: Int, generation started: Int, query: String, filters: SearchFilters) async {
        defer {
            if started == generation { loading = false }
        }
        guard !retired else { return }
        do {
            let first = try await page(query, cursor: nil, filters: filters)
            var (found, cursor, read) = (first.items.compactMap(Self.hit), first.nextCursor, 1)
            while read < count, let next = cursor, started == generation {
                let page = try await page(query, cursor: next, filters: filters)
                found = Self.appending(page.items.compactMap(Self.hit), to: found)
                (cursor, read) = (page.nextCursor, read + 1)
            }
            guard started == generation, !retired else { return }
            hits = found.filter(admits)
            unconfirmedHits.settle()
            approximate = first.approximate
            (nextCursor, pages) = (cursor, read)
            loadFailure = nil
            moreFailed = false
        } catch {
            guard started == generation, !retired else { return }
            // Hits that are still there are of before a connect.
            takeOut(WorkspaceFailure(error))
        }
    }

    private func runNextPage(generation started: Int, query: String, filters: SearchFilters, cursor: String) async {
        defer {
            // Only the page of the current search owns the flag: a stale page may still be
            // settling after a new search has already started paging.
            if started == generation { loadingMore = false }
        }
        guard !retired else { return }
        do {
            let page = try await page(query, cursor: cursor, filters: filters)
            guard started == generation, !retired else { return }
            hits = Self.appending(page.items.compactMap(Self.hit).filter(admits), to: hits ?? [])
            (nextCursor, pages) = (page.nextCursor, pages + 1)
            moreFailed = false
        } catch {
            guard started == generation, !retired else { return }
            moreFailed = true
            if unconfirmedHits.failed(isConnected: isConnected()) { takeOut(WorkspaceFailure(error)) }
        }
    }

    private func page(
        _ query: String, cursor: String?, filters: SearchFilters
    ) async throws -> Operations.SearchMessages.Output.Ok.Body.JsonPayload {
        let askedAt = SavedOrder.next()
        do {
            let page = try await client.searchMessages(
                path: .init(slug: workspaceSlug), query: Self.requestQuery(query, cursor: cursor, filters: filters)
            ).ok.body.json
            seen(page.items.map(\.channel.id))
            return page
        } catch {
            if ChannelDirectory.isRefusal(error) { onRefused(askedAt) }
            throw error
        }
    }

    private func admits(_ hit: SearchHit) -> Bool {
        !forgottenChannels.contains(hit.channelID.lowercased())
    }

    /// [page] after [list], without a second copy of a hit already shown: ranking shifts as
    /// messages are edited while the user pages.
    public nonisolated static func appending(_ page: [SearchHit], to list: [SearchHit]) -> [SearchHit] {
        let shown = Set(list.map(\.id))
        return list + page.filter { !shown.contains($0.id) }
    }

    private nonisolated static func requestQuery(
        _ query: String, cursor: String?, filters: SearchFilters
    ) -> Operations.SearchMessages.Input.Query {
        let interval = filters.apiInterval()
        return .init(
            q: query, cursor: cursor, limit: "20", projectId: filters.projectID,
            channelIds: filters.channelID.map { .init(value1: $0) }, authorId: filters.authorID,
            from: interval.from, to: interval.to)
    }

    private nonisolated static func hit(
        _ payload: Operations.SearchMessages.Output.Ok.Body.JsonPayload.ItemsPayloadPayload
    ) -> SearchHit? {
        guard let seq = Int64(payload.seq) else { return nil }
        return SearchHit(
            id: payload.id, seq: seq, channelID: payload.channel.id, kind: .init(serverType: payload.channel._type),
            channelName: payload.channel.name, authorID: payload.author.id, authorName: payload.author.name,
            createdAt: payload.createdAt, editedAt: payload.editedAt, text: payload.text,
            fragments: payload.fragments.map { SearchFragment(text: $0.text, match: $0.match) })
    }
}
