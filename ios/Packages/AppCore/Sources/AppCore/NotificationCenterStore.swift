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
    /// The places that rows were lost with.
    @ObservationIgnored private var cut: [NotificationPlace] = []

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
    }

    /// The newest first; nil until a read succeeds.
    public var rows: [NotificationRow]? {
        loaded?.map { row in row.shown.place.map(isShut) == true ? row.shown.hidden : row.shown }
    }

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

    // MARK: the connection

    /// An answer to what was asked for before the connect says nothing.
    func connected() {
        guard isLive else { return }
        isConnected = true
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

    func disconnected() { isConnected = false }

    /// The server answers again, which the connect found failing: what failed here is read once more.
    func recovered() { if isLive, isConnected, !screens.isEmpty, failed, reading == nil { want() } }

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
                self?.land(answer, next: next, pages: read, older: older)
            } catch {
                self?.fail(error, at: at)
            }
        })
    }

    private func land(_ answer: [Row], next: String?, pages read: Int, older: Bool) {
        reading = nil
        // An id is in the order of time and the cursor is one: what came meanwhile moves no older page.
        var seen: Set<String> = []
        loaded = ((older ? loaded ?? [] : []) + answer).filter { seen.insert($0.shown.id).inserted }
        cursor = next
        pages = older ? pages + read : read
        olderFailed = false
        if !older {
            failed = false
            doubt?.cancel()
            doubt = nil
        }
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
        }
    }

    private func endPause() {
        pause?.cancel()
        (pause, pausedUntil) = (nil, nil)
    }
}
