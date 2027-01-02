import APIClient
import Foundation
import Observation

/// The notification centre (UL-670): the reader's notifications from all their workspaces, in memory only and of one sign-in.
/// It is read when it comes on screen, when the reader asks, after a connect and when something that it names was lost or is
/// back: all pages that are here, swapped in at once.
///
/// A row names its channel, task or project only while the page that brought it was asked for after the last loss of that was
/// heard, as in "My work". One that was lost stays in its place without its text; one read follows, and only an answer asked
/// for later names it again. While the place is still closed on screen, a row that a later answer named does not show it either.
///
/// What was missed without a connection is unknown: after a connect the rows wait `confirmLimit` for a new answer, however
/// often the connection comes and goes meanwhile, then they go, and at once when that read fails or nobody looks. Without a
/// connection they stay until a read fails.
///
/// What is unread is the server's to say (UL-1004). The number is its own (`NotificationCount`). A row that was read once, here or
/// elsewhere, stays read whatever an older answer or a late event says. "Read all" goes by the server's moment, and the list
/// is read after it, since a notification from before that moment may have been committed after it.
@MainActor
@Observable
public final class NotificationCenterStore {
    /// `CONFIRM_LIMIT_MS` of the web (UL-1113).
    static let confirmLimit: Duration = .seconds(2)
    /// For one page.
    static let pageLimit: Duration = .seconds(30)

    private struct Row {
        let askedAt: Int
        let shown: NotificationRow
    }

    private struct Reading {
        let at: Int
        let isOlder: Bool
        /// The latest "Read all" heard since it began: its answer may not know of it.
        var readUpTo = Date.distantPast
        let run: Task<Void, Never>
    }

    /// What the lists of a workspace named, the last of them answered at `answeredAt`.
    private struct Listing {
        let projects: Set<String>
        /// Those the reader is in: only their tasks can be read.
        let joined: Set<String>
        let channels: Set<String>
        let answeredAt: Int

        func names(_ place: NotificationPlace) -> Bool {
            switch place {
            case .channel(let id, _, _): channels.contains(id)
            case .task(let project, _): joined.contains(project)
            case .standup(let project, _): projects.contains(project)
            case .repository: true
            }
        }
        /// What both name.
        func meet(_ other: Listing) -> Listing {
            Listing(
                projects: projects.intersection(other.projects), joined: joined.intersection(other.joined),
                channels: channels.intersection(other.channels), answeredAt: max(answeredAt, other.answeredAt))
        }
        func lacks(of earlier: Listing) -> Bool {
            !earlier.projects.isSubset(of: projects) || !earlier.joined.isSubset(of: joined)
                || !earlier.channels.isSubset(of: channels)
        }
    }

    private var loaded: [Row]?
    private var reading: Reading?
    /// The last read of the newest rows failed: what is here may be out of date.
    public private(set) var failed = false
    public private(set) var olderFailed = false
    private var cursor: String?
    private var pages = 0
    /// The windows that show it.
    private var screens: Set<UUID> = []
    private var isWanted = false
    /// The reader waits for that read: no pause holds it back.
    private var isAsked = false
    private var isOlderWanted = false
    /// The server has asked for it (429). No read goes out by itself meanwhile.
    private var pausedUntil: ContinuousClock.Instant?
    @ObservationIgnored private var pause: Task<Void, Never>?
    /// The rows are from before a connect; it ends `confirmLimit` after the first one since the last good read.
    @ObservationIgnored private var doubt: Task<Void, Never>?
    @ObservationIgnored private var isConnected = true
    private(set) var isLive = true

    // When each was last heard to be lost.
    /// Messages by id, and tasks as "slug/KEY".
    @ObservationIgnored private var subjectLosses: [String: Int] = [:]
    @ObservationIgnored private var channelLosses: [String: Int] = [:]
    @ObservationIgnored private var projectLosses: [String: [String: Int]] = [:]
    @ObservationIgnored private var workspaceLosses: [String: Int] = [:]
    /// Of anything that a pull request may be seen through.
    @ObservationIgnored private var repositoryLoss = 0
    /// The newest lists of each workspace, and the ones that came during a read or a lookup that is out.
    @ObservationIgnored private var listings: [String: [Listing]] = [:]
    /// When each lookup of a row that is being opened was asked for.
    @ObservationIgnored private var lookups: Set<Int> = []
    /// When the newest page that is here was asked for. What an event brings is shown no more than that page may be: it can have
    /// been written before a loss.
    @ObservationIgnored private var listedAt = 0
    /// What all lists of a workspace have named since `listedAt`: a place can be gone and back before an older event tells of it.
    @ObservationIgnored private var alwaysListed: [String: Listing] = [:]
    /// What events brought since the read that is out began: its answer may lack it.
    @ObservationIgnored private var heard: [NotificationRow] = []
    /// The places that rows were lost with.
    @ObservationIgnored private var cut: [NotificationPlace] = []

    // What was read.
    /// One by one, by id: that never changes back. Only the rows that the reader or another device opened, so nothing limits them.
    @ObservationIgnored private var reads: Set<String> = []
    /// On their way to the server; they show as read.
    private var marking: Set<String> = []
    private var failedMarks: Set<String> = []
    public private(set) var isReadingAll = false
    private var readAllFailed = false
    /// What the last "Read all" was about: a failure of it says nothing of what comes later.
    private struct ReadAll {
        /// The ids of the rows that were there are less than that, in the order of time. Nil if no rows were here.
        var end: String?
        /// The number told of more than the rows that were here.
        var hasMore: Bool
    }
    private var lastPress = ReadAll(hasMore: false)
    /// Grows with each failure to mark something that is to be told.
    public private(set) var readFailures = 0
    /// What the text that is shown was told for.
    @ObservationIgnored private var told: Set<String> = []
    /// The moment of the last "Read all": its answer and its event say the same.
    @ObservationIgnored private var lastReadAll: Date?
    private let count: NotificationCount

    let signIn: Int
    private let client: Client
    private let clock: any PauseClock
    /// The project of a channel, if the lists on screen tell, and whether the place is closed on screen now.
    private let projectOf: @MainActor (_ channelID: String) -> String?
    private let isShut: @MainActor (NotificationPlace) -> Bool

    init(
        signIn: Int, client: Client, clock: any PauseClock, projectOf: @escaping @MainActor (String) -> String?,
        isShut: @escaping @MainActor (NotificationPlace) -> Bool
    ) {
        (self.signIn, self.client, self.clock, self.projectOf, self.isShut) = (signIn, client, clock, projectOf, isShut)
        count = NotificationCount(client: client, clock: clock)
        count.isHeld = { [weak self] in self?.pausedUntil != nil }
        count.onLimit = { [weak self] in self?.hold(for: $0) }
        count.onAnswer = { [weak self] in self?.noteCount() }
    }

    /// The newest first; nil until a read succeeds.
    public var rows: [NotificationRow]? {
        loaded?.map { row in
            var shown = row.shown.place.map(isShut) == true ? row.shown.hidden : row.shown
            shown.isUnread = isUnread(row)
            return shown
        }
    }

    /// Of all workspaces, as the server said last; nil before it has.
    public var unreadCount: Int? { count.value }
    /// Here or further down.
    public var hasUnread: Bool { (count.value ?? 0) > 0 || loaded?.contains(where: isUnread) == true }
    /// Something that the reader wanted to mark as read is still unread, so "Try again" has something to do. It is looked at here
    /// and not where a marking fails: the row may have been read in another way before that or after it.
    public var readFailed: Bool {
        !shownFailures.isEmpty
    }

    /// The rows, and "" for a "Read all".
    private var shownFailures: Set<String> {
        let rows = loaded?.filter { isUnread($0) && failedMarks.contains($0.shown.id) } ?? []
        return Set(rows.map(\.shown.id) + (readAllFailed && isLeft ? [""] : []))
    }

    /// Whether something of what the last "Read all" was about is still unread.
    private var isLeft: Bool {
        guard let loaded else { return (count.value ?? 0) > 0 }
        return lastPress.hasMore || loaded.contains { row in isUnread(row) && lastPress.end.map { row.shown.id < $0 } == true }
    }

    private func isUnread(_ row: Row) -> Bool { row.shown.isUnread && !marking.contains(row.shown.id) }

    public var isReading: Bool { reading?.isOlder == false || (!screens.isEmpty && (isAsked || (isWanted && pausedUntil == nil))) }
    public var isReadingOlder: Bool { reading?.isOlder == true || isOlderWanted }
    public var hasOlder: Bool { cursor != nil }
    /// Nothing is here and nothing is on its way: the reader has to ask.
    public var couldNotLoad: Bool { loaded == nil && !isReading && (failed || pausedUntil != nil) }

    // MARK: the screen

    public func appear(in window: UUID) {
        guard isLive else { return }
        screens.insert(window)
        refresh()
    }

    public func disappear(in window: UUID) { screens.remove(window) }

    /// The reader asks for the newest rows.
    public func refresh() {
        // Whatever the events have missed.
        count.want(isAsked: true)
        // That one is on its way to them.
        guard isLive, reading?.isOlder != false else { return }
        isAsked = true
        if reading == nil { read(older: false) }
    }

    /// The same for a pull: it ends with the read.
    public func refreshed() async {
        refresh()
        while reading?.isOlder == false || isAsked, let run = reading?.run { await run.value }
    }

    public func showOlder() {
        guard isLive, cursor != nil, reading?.isOlder != true else { return }
        if reading == nil { read(older: true) } else { isOlderWanted = true }
    }

    // MARK: what the directory passes on

    /// Signed out, or another sign-in.
    func retire() {
        isLive = false
        drop()
        supersede()
        screens = []
        (isWanted, isAsked, failed) = (false, false, false)
        endPause()
        count.retire()
        (heard, reads, marking, failedMarks) = ([], [], [], [])
        (isReadingAll, readAllFailed, lastReadAll) = (false, false, nil)
    }

    /// The reader lost [places]. Every refusal comes here by itself (`RefusedPlaces`), and some again from whoever had asked:
    /// with [askedAt], the moment of that question, one that was heard since is not told twice.
    func lost(_ places: [LostPlace], askedAt: Int = .max) {
        guard isLive else { return }
        let new = places.filter { (self[lossOf: $0] ?? 0) <= askedAt }
        guard !new.isEmpty else { return }
        let now = SavedOrder.next()
        for place in new {
            self[lossOf: place] = now
            switch place {
            case .workspace, .project, .channel: repositoryLoss = now
            case .message, .task: break
            }
        }
        if takeLost() { want() }
    }

    private subscript(lossOf place: LostPlace) -> Int? {
        get {
            switch place {
            case .workspace(let slug): workspaceLosses[slug]
            case .project(let key, let slug): projectLosses[slug]?[key.uppercased()]
            case .channel(let id): channelLosses[id.lowercased()]
            case .message(let id): subjectLosses[id.lowercased()]
            case .task(let key, let slug): subjectLosses["\(slug)/\(key.uppercased())"]
            }
        }
        set {
            switch place {
            case .workspace(let slug): workspaceLosses[slug] = newValue
            case .project(let key, let slug): projectLosses[slug, default: [:]][key.uppercased()] = newValue
            case .channel(let id): channelLosses[id.lowercased()] = newValue
            case .message(let id): subjectLosses[id.lowercased()] = newValue
            case .task(let key, let slug): subjectLosses["\(slug)/\(key.uppercased())"] = newValue
            }
        }
    }

    /// A repository was disconnected, or others see it now.
    func repositoriesChanged() {
        guard isLive else { return }
        repositoryLoss = SavedOrder.next()
        // Those that are hidden may be seen again.
        let mayBeBack = reading != nil || loaded?.contains { $0.shown.text == .hiddenReview } == true
        if takeLost() || mayBeBack { want() }
    }

    /// The lists of the workspace have come, and let the reader in.
    func listed(_ slug: String, projects: Set<String>, joined: Set<String>, channels: Set<String>, answeredAt: Int) {
        guard isLive else { return }
        let listing = Listing(projects: projects, joined: joined, channels: channels, answeredAt: answeredAt)
        let before = listings[slug]?.last
        // A page on its way is compared with every one that came meanwhile, and so is the lookup of a tap.
        listings[slug] = (reading == nil && lookups.isEmpty ? [] : listings[slug] ?? []) + [listing]
        alwaysListed[slug] = alwaysListed[slug]?.meet(listing) ?? listing
        if let before, listing.lacks(of: before) { repositoryLoss = answeredAt }
        let isBack = cut.contains { $0.slug == slug && listing.names($0) }
        cut.removeAll { $0.slug == slug && listing.names($0) }
        let isMore = (isBack || before.map { $0.lacks(of: listing) } == true) && mayShowMore
        if takeLost() || isMore { want() }
    }

    /// The reader may see something again. An event is no answer: a read has to tell.
    func mayBeBack() {
        if isLive, mayShowMore { want() }
    }

    private var mayShowMore: Bool { reading != nil || loaded?.contains { $0.shown.text.isHidden } == true }

    /// Opening a row has shown that the list is out of date.
    func reread() { if isLive { want() } }

    func beginLookup(_ askedAt: Int) { lookups.insert(askedAt) }
    func endLookup(_ askedAt: Int) { lookups.remove(askedAt) }

    /// Whether what [row] is about was lost after [moment].
    func isLost(_ row: NotificationRow, since moment: Int) -> Bool { isLost(Row(askedAt: moment, shown: row)) }

    private func isLost(_ row: Row) -> Bool {
        let at = row.askedAt
        guard let place = row.shown.place else { return false }
        if row.shown.subjects.contains(where: { at <= self[lossOf: $0] ?? 0 }) { return true }
        guard let slug = place.slug else { return at <= repositoryLoss }
        if at <= workspaceLosses[slug] ?? 0 { return true }
        if listings[slug]?.contains(where: { at <= $0.answeredAt && !$0.names(place) }) == true { return true }
        // Only a row that an event brought is as old as the list.
        if at == listedAt, alwaysListed[slug]?.names(place) == false { return true }
        let losses = projectLosses[slug] ?? [:]
        switch place {
        case .channel(let id, _, let isOfProject):
            if at <= channelLosses[id] ?? 0 { return true }
            guard isOfProject else { return false }
            // While nobody knows its project, it may be of any that is lost.
            guard let project = projectOf(id) else { return losses.values.contains { at <= $0 } }
            return at <= losses[project.uppercased()] ?? 0
        case .task(let project, _), .standup(let project, _): return at <= losses[project] ?? 0
        case .repository: return false
        }
    }

    /// Empties the rows whose place is lost. True: there were some, so the list is to be read.
    private func takeLost() -> Bool {
        guard let rows = loaded else { return false }
        let lost = Set(rows.filter(isLost).map(\.shown.id))
        guard !lost.isEmpty else { return false }
        for row in rows where lost.contains(row.shown.id) {
            if let place = row.shown.place, !cut.contains(place) { cut.append(place) }
        }
        loaded = rows.map { lost.contains($0.shown.id) ? Row(askedAt: $0.askedAt, shown: $0.shown.hidden) : $0 }
        return true
    }

    // MARK: what is unread

    /// The app shows the number from the sign-in on.
    public func openCount() { if count.value == nil { count.want(isAsked: true) } }

    /// The reader opens that row, or marks it. It shows as read at once, and as unread again if the server did not take it.
    public func markRead(_ id: String) {
        guard isLive, loaded?.contains(where: { $0.shown.id == id && isUnread($0) }) == true else { return }
        failedMarks.remove(id)
        marking.insert(id)
        tell()
        send({ _ = try await $0.notificationMarkRead(path: .init(id: id)).ok }) { store, answer in
            store.marking.remove(id)
            switch answer {
            case .success: store.noteRead(id)
            // It is not there any more, and the list will say so.
            case .failure(let error) where error.apiError?.code == "notification.not_found": store.want()
            case .failure:
                store.failedMarks.insert(id)
                store.tell()
            }
        }
    }

    /// All there are when the server hears it. What comes after that stays unread, so no row changes before the answer.
    public func readAll() {
        guard isLive, !isReadingAll, hasUnread else { return }
        (isReadingAll, readAllFailed, failedMarks, told) = (true, false, [], [])
        // No id is between that of the newest and this.
        lastPress = ReadAll(end: loaded.map { ($0.first?.shown.id ?? "") + "+" }, hasMore: isMoreThanHere)
        send({ try await $0.notificationMarkAllRead().ok.body.json.upTo }) { store, answer in
            store.isReadingAll = false
            switch answer {
            case .success(let upTo): store.noteReadAll(upTo)
            case .failure:
                store.readAllFailed = true
                // All may have been read in another way by now.
                store.endFailures()
            }
        }
    }

    /// What could not be marked, once more: nothing else repeats it.
    public func retryRead() { if readAllFailed { readAll() } else { failedMarks.forEach(markRead) } }

    private func send<Answer: Sendable>(
        _ request: @escaping @Sendable (Client) async throws -> Answer,
        then: @escaping @MainActor (NotificationCenterStore, Result<Answer, any Error>) -> Void
    ) {
        Task { [weak self, client, clock] in
            let answer: Result<Answer, any Error>
            do {
                answer = .success(try await clock.result(of: Task { try await request(client) }, within: Self.pageLimit))
            } catch {
                answer = .failure(error)
            }
            guard let self, isLive else { return }
            if case .failure(let error) = answer, let api = error.apiError, api.status == 429 { hold(for: api.limitedFor) }
            then(self, answer)
            // Also after a failure: the server may have done it.
            count.want(isAsked: true)
        }
    }

    private func noteRead(_ id: String) {
        reads.insert(id)
        readWhere { $0.id == id }
    }

    /// Everything up to the server's moment [upTo] was read.
    private func noteReadAll(_ upTo: Date) {
        // Told once more: what is unread here by now came after it.
        guard upTo != lastReadAll else { return }
        // One of before the last may be news, but only the list says of what.
        if upTo > lastReadAll ?? .distantPast {
            lastReadAll = upTo
            reading?.readUpTo = upTo
            // What is further down is older than every row here.
            if let last = loaded?.last, last.shown.createdAt <= upTo { lastPress.hasMore = false }
            readWhere { $0.createdAt <= upTo }
        }
        want()
    }

    private func readWhere(_ isRead: (NotificationRow) -> Bool) {
        loaded = loaded?.map { isRead($0.shown) ? Row(askedAt: $0.askedAt, shown: $0.shown.read) : $0 }
        heard = heard.map { isRead($0) ? $0.read : $0 }
        endFailures()
    }

    /// After all that may show or end a failure. One more beside a shown one is not told. Without the rows nothing has ended: they
    /// bring it back.
    private func tell() {
        let shown = shownFailures
        if shown.isEmpty {
            if loaded != nil { told = [] }
            return
        }
        if told.isDisjoint(with: shown) { readFailures += 1 }
        told.formUnion(shown)
    }

    /// The number tells of unread ones that are not among the rows.
    private var isMoreThanHere: Bool { count.value.map { $0 > loaded?.count(where: \.shown.isUnread) ?? 0 } == true }

    private func noteCount() {
        // Never back to true: that would be something new.
        if !isMoreThanHere { lastPress.hasMore = false }
        endFailures()
    }

    /// All that it was about was read in another way: what comes later is no part of that failure. One that is being marked
    /// tells of its own.
    private func endFailures() {
        if !isLeft { readAllFailed = false }
        tell()
    }

    // MARK: the events

    /// `notification:new`; nil when this app cannot read it.
    func heardNew(_ row: NotificationRow?) {
        guard isLive else { return }
        count.want()
        guard let row else { return want() }
        if reading != nil { heard.append(row) }
        insert(row)
        if takeLost() { want() }
    }

    /// `notification:read` of one, on any device.
    func heardRead(_ id: String) {
        guard isLive else { return }
        count.want()
        noteRead(id.lowercased())
    }

    /// `notification:read` of all up to [upTo].
    func heardReadAll(upTo: Date) {
        guard isLive else { return }
        count.want()
        noteReadAll(upTo)
    }

    /// One that this app cannot read.
    func heardUnknownRead() {
        guard isLive else { return }
        count.want()
        want()
    }

    /// Where the server lists it. Not what is here already, nor what comes with an older page.
    private func insert(_ row: NotificationRow) {
        guard var rows = loaded else { return }
        // Ids are in the order of time.
        let index = rows.firstIndex { $0.shown.id <= row.id } ?? rows.endIndex
        if index == rows.endIndex ? cursor != nil : rows[index].shown.id == row.id { return }
        rows.insert(Row(askedAt: listedAt, shown: reads.contains(row.id) ? row.read : row), at: index)
        loaded = rows
    }

    // MARK: the connection

    /// An answer to what was asked for before the connect says nothing.
    func connected() {
        guard isLive else { return }
        isConnected = true
        count.connected()
        // The press for it is kept.
        if reading?.isOlder == true { isOlderWanted = true }
        supersede()
        guard !screens.isEmpty else { return drop() }
        // Another connect gives them no more time: only a good read does.
        if loaded != nil, doubt == nil {
            let end = clock.now + Self.confirmLimit
            doubt = Task { [weak self, clock] in
                await clock.pause(until: end)
                guard !Task.isCancelled, let self else { return }
                drop()
                // What waited for an older page that went with them.
                readOn()
            }
        }
        isWanted = true
        readOn()
    }

    func disconnected() {
        isConnected = false
        count.disconnected()
    }

    /// The server answers again, which the connect found failing: what failed here is read once more.
    func recovered() {
        guard isLive, isConnected else { return }
        count.recovered()
        if !screens.isEmpty, failed, reading == nil { want() }
    }

    // MARK: the reads

    /// Nothing more comes of the read that is out, and who waits for it goes on. Its request ends by itself: a refusal is heard then too.
    private func supersede() {
        reading?.run.cancel()
        reading = nil
    }

    private func drop() {
        doubt?.cancel()
        doubt = nil
        // It goes on from rows that are not here any more, and would stand alone.
        if reading?.isOlder == true { supersede() }
        (loaded, cursor, pages, cut) = (nil, nil, 0, [])
        (olderFailed, isOlderWanted) = (false, false)
    }

    private func want() {
        // Off screen nothing is asked: `appear` reads.
        isWanted = true
        if !screens.isEmpty, reading == nil, isAsked || pausedUntil == nil { read(older: false) }
    }

    /// What waited for the read that has ended.
    private func readOn() {
        if isWanted || isAsked { want() }
        if reading == nil, isOlderWanted { cursor == nil ? isOlderWanted = false : read(older: true) }
    }

    /// Reads the next older page, or again all pages that are here: one request after the other, and what is lost meanwhile
    /// joins the next pass. There is no limit to them, as each page was asked for by a press of the reader, and a part read
    /// again would leave lost rows without text, or a list that is shorter than where the reader is.
    private func read(older: Bool) {
        if older { (isOlderWanted, olderFailed) = (false, false) } else { (isWanted, isAsked) = (false, false) }
        heard = []
        let at = SavedOrder.next()
        let most = older ? 1 : max(pages, 1)
        var next = older ? cursor : nil
        reading = Reading(at: at, isOlder: older, run: Task { [weak self, client, clock] in
            var answer: [Row] = []
            var read = 0
            do {
                repeat {
                    let (from, askedAt) = (next, SavedOrder.next())
                    let request = Task { try await client.notificationList(query: .init(cursor: from)).ok.body.json }
                    let page = try await clock.result(of: request, within: Self.pageLimit)
                    answer += page.items.map { Row(askedAt: askedAt, shown: NotificationRow($0)) }
                    (next, read) = (page.nextCursor, read + 1)
                    guard let self, reading?.at == at else { return }
                } while next != nil && read < most
                self?.land(answer, next: next, pages: read, older: older, askedAt: at)
            } catch {
                self?.fail(error, at: at)
            }
        })
    }

    private func land(_ answer: [Row], next: String?, pages read: Int, older: Bool, askedAt: Int) {
        let readUpTo = reading?.readUpTo ?? .distantPast
        reading = nil
        let answer = answer.map { row in
            let isRead = reads.contains(row.shown.id) || row.shown.createdAt <= readUpTo
            return isRead ? Row(askedAt: row.askedAt, shown: row.shown.read) : row
        }
        // An id is in the order of time and the cursor is one: what came meanwhile moves no older page.
        var seen: Set<String> = []
        loaded = ((older ? loaded ?? [] : []) + answer).filter { seen.insert($0.shown.id).inserted }
        cursor = next
        if lastPress.end == nil, isReadingAll { lastPress.end = (loaded?.first?.shown.id ?? "") + "+" }
        // From here on the rows tell. And with none of then among them, what is further down may have come later too.
        if next == nil || lastPress.end.map({ end in loaded?.last.map { $0.shown.id >= end } == true }) != false { lastPress.hasMore = false }
        pages = older ? pages + read : read
        olderFailed = false
        if !older {
            (failed, listedAt) = (false, askedAt)
            alwaysListed = listings.compactMapValues { all in
                all.filter { $0.answeredAt > askedAt }.reduce(nil) { $0?.meet($1) ?? $1 }
            }
            doubt?.cancel()
            doubt = nil
        }
        heard.forEach(insert)
        // The number may have come first.
        noteCount()
        // First: what was lost meanwhile is asked for by the same next read as what waited.
        if takeLost() { isWanted = true }
        readOn()
    }

    private func fail(_ error: any Error, at: Int) {
        guard let reading, reading.at == at else { return }
        self.reading = nil
        if let api = error.apiError, api.status == 429 { hold(for: api.limitedFor) }
        if doubt != nil || !isConnected {
            // Either read was to tell whether the rows still hold.
            drop()
            failed = true
        } else if reading.isOlder {
            olderFailed = true
        } else {
            failed = true
        }
        readOn()
    }

    private func hold(for wait: Duration) {
        let end = max(pausedUntil ?? clock.now, clock.now + wait)
        pausedUntil = end
        pause?.cancel()
        pause = Task { [weak self, clock] in
            await clock.pause(until: end)
            guard !Task.isCancelled, let self else { return }
            endPause()
            if isWanted { want() }
            count.released()
        }
    }

    private func endPause() {
        pause?.cancel()
        (pause, pausedUntil) = (nil, nil)
    }
}
