import APIClient
import Foundation
import Observation

/// A task of "My work" (UL-660): open, assigned to the reader, in one of their projects.
public struct MyTask: Equatable, Identifiable, Sendable {
    public let id: String
    public let key: String
    public let title: String
    public let column: TaskColumn
    public let priority: String
    public let dueAt: Date?
    public let projectKey: String
    public let projectName: String

    public var route: TaskRoute { TaskRoute(projectKey: projectKey, taskKey: key) }

    /// The rule of the task lists (`TaskItem.isOverdue`).
    public func isOverdue(now: Date) -> Bool {
        guard let dueAt, column.statusKind != .done else { return false }
        return dueAt < now
    }
}

/// The tasks of one project, in the server's order.
public struct MyTaskGroup: Equatable, Identifiable, Sendable {
    public let projectKey: String
    public let projectName: String
    public let tasks: [MyTask]

    public var id: String { projectKey }
}

/// A message that names the reader. A message can name them twice, so `id` is the mention's own.
public struct MyMention: Equatable, Identifiable, Sendable {
    /// `MY_MENTION_EXCERPT_LENGTH` in packages/contracts/src/mention.ts: the most code points an excerpt has.
    public static let excerptLength = 140

    public let id: String
    /// `USER` or `HERE`; a later value reads as a plain mention.
    let kind: String
    public let createdAt: Date
    public let messageID: String
    public let channelID: String
    public let channelKind: SavedMessage.ChannelKind
    /// Nil for a direct message or a group.
    public let channelName: String?
    /// Nil for a thread reply, which has no number in the channel.
    public let seq: Int64?
    public let threadRootID: String?
    public let authorName: String
    let excerpt: String

    public var isHere: Bool { kind == "HERE" }
    public var isInThread: Bool { threadRootID != nil }

    /// The server cuts without a mark: a text of the full length is taken as cut.
    public var shownExcerpt: String {
        excerpt.unicodeScalars.count >= Self.excerptLength ? excerpt + "\u{2026}" : excerpt
    }
}

/// "My work" of one workspace for one sign-in, in memory only (UL-660): the reader's open tasks of every
/// project and the messages that mention them. `TaskStore` owns it and passes on what takes things away
/// or changes them.
///
/// Each half has one read out at a time and at most one more waiting. A 403 or 404 of either, or of the
/// directory's lists, is one of the workspace: both halves go, and nothing shows again until a read asked after the
/// refusal succeeds.
///
/// What was lost, and when, is by the order of `SavedOrder`: a row shows only from a read asked after its channel or
/// project was last heard to be lost. Lists that lack it are such a word, also when nothing named it before; a read
/// asked after they came is newer than they are.
@MainActor
@Observable
public final class MyWorkStore {
    /// The longest a read holds its half of the screen, with all its pages.
    nonisolated static let limit: Duration = .seconds(30)

    /// Nil until a read succeeds, and again after a refusal.
    public private(set) var tasks: [MyTask]? {
        didSet { if tasks == nil { unconfirmedTasks.settle() } }
    }
    /// Of the last read. With `tasks` it was a refresh that failed.
    public private(set) var tasksFailure: TaskFailure?
    public private(set) var mentions: [MyMention]? {
        didSet { if mentions == nil { unconfirmedMentions.settle() } }
    }
    public private(set) var mentionsFailure: TaskFailure?
    /// The last "Show older" failed; the button stays as the retry.
    public private(set) var moreFailed = false
    public private(set) var loadingMore = false
    /// The workspace is gone or closed to the reader.
    public private(set) var isRefused = false
    /// A loss took rows, and no read has told since what is left.
    public private(set) var tasksAreCut = false
    private var mentionsAreCut = false
    private var nextCursor: String?

    public let workspaceSlug: String
    @ObservationIgnored private weak var directory: ChannelDirectory?
    @ObservationIgnored private let ticket: ChannelDirectory.RequestTicket
    /// For tests.
    @ObservationIgnored var clock: any PauseClock = SystemPauseClock()
    @ObservationIgnored private var unconfirmedTasks = UnconfirmedRows()
    @ObservationIgnored private var unconfirmedMentions = UnconfirmedRows()
    /// A connect has put other reads in the place of those from before it.
    @ObservationIgnored private var connects = 0
    @ObservationIgnored private var retired = false
    /// For `TaskStore`: a read here, asked for then, was refused the workspace, or let the reader in.
    @ObservationIgnored var onRefused: ((Int) -> Void)?
    @ObservationIgnored var onLetIn: ((Int) -> Void)?
    /// A screen has read here: events and reconnects read again.
    @ObservationIgnored private var opened = false
    /// When the last refusal of the workspace was heard, and when its question was asked.
    @ObservationIgnored private var refusedAt = 0
    @ObservationIgnored private var refusalAskedAt = 0
    /// When the newest lists that came were asked for.
    @ObservationIgnored private var listedAskedAt = 0
    /// When the newest question with an answer in use was asked.
    @ObservationIgnored private var landed = 0
    /// A refusal that is older than an answer in use, or than the lists, is asked about once more.
    @ObservationIgnored private var asksAfterRefusal = true
    /// The newest lists of the directory, and when the last of them came.
    @ObservationIgnored private var listing: (projects: Set<String>, channels: Set<String>, at: Int)?
    @ObservationIgnored private var lostChannels: [String: Int] = [:]
    @ObservationIgnored private var lostProjects: [String: Int] = [:]
    @ObservationIgnored private var lostTasks: [String: Int] = [:]
    /// The messages edited or deleted while the mentions are being read: an older answer has them as they were.
    @ObservationIgnored private var changedMessages: [String: (at: Int, isDeleted: Bool)] = [:]
    /// When the rows were asked for, those of the mentions by id.
    @ObservationIgnored private var tasksAskedAt = 0
    @ObservationIgnored private var mentionsAskedAt: [String: Int] = [:]
    @ObservationIgnored private var tasksRun: Task<Void, Never>?
    @ObservationIgnored private var tasksWanted = false
    /// When the last read of each half was asked for.
    @ObservationIgnored private var tasksOut = 0
    @ObservationIgnored private var mentionsOut = 0
    /// Since when each half owes a read: a loss has cut its rows, or the reader is back in a project. Only the answer to a
    /// question asked later settles it, or the failure of one, which the screen shows.
    @ObservationIgnored private var tasksDue: Int?
    @ObservationIgnored private var mentionsDue: Int?
    /// The losses whose projects are being read: what they have cut is asked for after that (`holdCut`).
    @ObservationIgnored private var cutHolds = 0
    @ObservationIgnored private var mentionsRun: Task<Void, Never>?
    @ObservationIgnored private var mentionsWanted = false
    @ObservationIgnored private var moreWanted = false
    /// The pages on screen: a refresh reads as many again, so no row loses its place. Rows that `UnconfirmedRows` took away
    /// come back with all of them.
    @ObservationIgnored private var pages = 0

    init(directory: ChannelDirectory, ticket: ChannelDirectory.RequestTicket) {
        self.directory = directory
        self.ticket = ticket
        workspaceSlug = ticket.slug
    }

    private var isLive: Bool { !retired && directory?.isCurrent(ticket) == true }
    /// For tests.
    var isReading: Bool { tasksRun != nil || mentionsRun != nil }
    var wasOpened: Bool { opened }

    // MARK: what a screen shows

    /// Groups by project, in the order the server first names each.
    public var groups: [MyTaskGroup]? {
        guard let tasks else { return nil }
        var order: [String] = []
        var byProject: [String: [MyTask]] = [:]
        for task in tasks {
            if byProject[task.projectKey] == nil { order.append(task.projectKey) }
            byProject[task.projectKey, default: []].append(task)
        }
        return order.compactMap { key in
            byProject[key].map { MyTaskGroup(projectKey: key, projectName: $0[0].projectName, tasks: $0) }
        }
    }

    /// The mentions that may show: none of a channel the reader has lost or was refused.
    public var shownMentions: [MyMention]? {
        mentions?.filter { mayShow($0.channelID) }
    }

    private func mayShow(_ channelID: String) -> Bool {
        guard let directory else { return false }
        return directory.reaches(channelID) && !directory.isClosed(channelID)
    }

    public var hasMore: Bool { nextCursor != nil }

    public enum MentionsNote: Equatable, Sendable {
        case nobody
        /// What is loaded is all in channels that are closed to the reader.
        case allHidden
        /// A loss took all rows, and the read that tells what is left is on its way.
        case reading
    }

    /// What stands in place of the mentions. Nil: there are some, nothing is loaded yet, or an older page or a retry
    /// that can bring some is offered (with hidden ones the reader is told all the same).
    public var mentionsNote: MentionsNote? {
        guard let mentions, shownMentions?.isEmpty == true else { return nil }
        if !mentions.isEmpty { return .allHidden }
        if hasMore || mentionsFailure != nil { return nil }
        return mentionsAreCut ? .reading : .nobody
    }

    // MARK: what a screen asks for

    /// Both halves: on opening, on pull to refresh and on "Try again". The task ends when both have answered,
    /// or their time is over.
    @discardableResult
    public func refresh() -> Task<Void, Never> {
        asksAfterRefusal = true
        let tasks = readTasks()
        let mentions = readMentions()
        return Task {
            await tasks.value
            await mentions.value
        }
    }

    @discardableResult
    public func readTasks() -> Task<Void, Never> {
        guard isLive else { return Task {} }
        opened = true
        if tasks == nil { tasksFailure = nil }
        if let tasksRun {
            tasksWanted = true
            return tasksRun
        }
        let run = Task { [weak self, connects] in
            repeat {
                guard let self else { return }
                // It may have been replaced before it began.
                guard self.connects == connects else { break }
                self.tasksWanted = false
                await self.performTasks()
                guard self.connects == connects else { break }
                if self.tasksDue != nil, self.mayReadDue { self.tasksWanted = true }
            } while self?.tasksWanted == true
            // Whoever waits here waits for the read in its place.
            guard self?.connects == connects else { return await self?.tasksRun?.value ?? () }
            self?.tasksRun = nil
        }
        tasksRun = run
        return run
    }

    /// The pages on screen, from the newest.
    @discardableResult
    public func readMentions() -> Task<Void, Never> {
        guard isLive else { return Task {} }
        opened = true
        if mentions == nil { mentionsFailure = nil }
        mentionsWanted = true
        return runMentions()
    }

    @discardableResult
    public func showOlder() -> Task<Void, Never> {
        guard isLive, nextCursor != nil, !loadingMore else { return Task {} }
        loadingMore = true
        moreFailed = false
        moreWanted = true
        return runMentions()
    }

    private func runMentions() -> Task<Void, Never> {
        if let mentionsRun { return mentionsRun }
        let run = Task { [weak self, connects] in
            while let self, self.connects == connects {
                if self.mentionsWanted {
                    self.mentionsWanted = false
                    await self.performMentions()
                } else if self.moreWanted {
                    self.moreWanted = false
                    await self.performMore()
                } else {
                    break
                }
                if self.connects == connects, self.mentionsDue != nil, self.mayReadDue { self.mentionsWanted = true }
            }
            guard self?.connects == connects else { return await self?.mentionsRun?.value ?? () }
            self?.mentionsRun = nil
            self?.changedMessages = [:]
        }
        mentionsRun = run
        return run
    }

    // MARK: the ways out

    public func open(_ task: MyTask, in navigation: AppNavigation) {
        guard isLive, tasks?.contains(where: { $0.id == task.id }) == true else { return }
        navigation.open(task: task.route)
    }

    /// A message opens its channel around its number, a reply its thread. Once: a second tap of a list
    /// that is on its way out finds the reader elsewhere.
    public func open(_ mention: MyMention, in navigation: AppNavigation, userID: String?) {
        guard isLive, let directory, navigation.section == .tasks, mayShow(mention.channelID),
            mentions?.contains(where: { $0.id == mention.id }) == true
        else { return }
        let channel = mention.channelID
        if let root = mention.threadRootID {
            // The shell opens a thread only of a channel that has its feed.
            let feed = userID.flatMap { directory.feed(for: channel, authorID: $0) }
            navigation.open(channel: channel)
            if feed != nil { navigation.open(thread: root, in: channel) }
        } else if let seq = mention.seq {
            navigation.open(channel: channel, message: mention.messageID, seq: seq)
        } else {
            navigation.open(channel: channel)
        }
    }

    // MARK: what `TaskStore` passes on

    /// Signed out, or another workspace.
    func retire() {
        retired = true
        drop()
    }

    /// An event: only what a screen has read is read again.
    func changed() {
        guard opened else { return }
        asksAfterRefusal = true
        readTasks()
    }

    /// What was read before may name what was lost since (`UnconfirmedRows`). The reads from before the connect may never
    /// end: others take their place, also that of an older page that the reader has asked for.
    func connected() {
        guard opened, isLive else { return }
        _ = unconfirmedTasks.connected(hasRows: tasks != nil, on: pauses) { [weak self] in self?.takeOutTasks() }
        _ = unconfirmedMentions.connected(hasRows: mentions != nil, on: pauses) { [weak self] in self?.takeOutMentions() }
        connects += 1
        tasksRun?.cancel()
        mentionsRun?.cancel()
        (tasksRun, mentionsRun) = (nil, nil)
        moreWanted = loadingMore
        refresh()
    }

    private var pauses: any PauseClock { directory?.pauses ?? clock }

    /// No read has confirmed the rows. One that is out brings them back: it has not failed.
    private func takeOutTasks(_ failure: TaskFailure? = nil) {
        (tasks, tasksFailure, tasksAreCut) = (nil, failure, false)
    }

    private func takeOutMentions(_ failure: TaskFailure? = nil) {
        (mentions, mentionsFailure, mentionsAreCut) = (nil, failure, false)
        (nextCursor, moreFailed) = (nil, false)
    }

    private var isConnected: Bool { directory?.isOffline == false }

    /// An answer to what was asked for before the connect: only a refusal still says something.
    private func isOfBefore<Value>(
        _ rows: UnconfirmedRows, _ result: Result<Value, any Error>, askedAt: Int
    ) -> Bool {
        guard !rows.isConfirmed(by: askedAt) else { return false }
        if case .failure(let error) = result, Self.isRefusal(error) { refuse(askedAt: askedAt, isOfOwnRead: false) }
        return true
    }

    /// The directory's lists, asked for at [askedAt], have come, the last of them at [answeredAt]: these are all the
    /// projects the reader is in and all the channels there are. Rows of others go, unless they were asked for later.
    func listed(projects: Set<String>, channels: Set<String>, askedAt: Int, answeredAt: Int) {
        let projects = Set(projects.map { $0.uppercased() })
        let channels = Set(channels.map { $0.lowercased() })
        // What the lists before lacked was lost then, also if it is back by now.
        if let before = listing {
            for id in channels.subtracting(before.channels) { lostChannels[id] = max(lostChannels[id] ?? 0, before.at) }
            for key in projects.subtracting(before.projects) { lostProjects[key] = max(lostProjects[key] ?? 0, before.at) }
        }
        listing = (projects, channels, answeredAt)
        listedAskedAt = askedAt
        guard isRefused, askedAt > refusalAskedAt else { return takeLost() }
        // The reader is in the workspace, after all. A read here that fails now has failed for a reason of its own.
        isRefused = false
        if opened { refresh() }
    }

    /// The server refused the workspace to the lists, or to another read of it, asked for at [askedAt].
    func listsRefused(askedAt: Int) { refuse(askedAt: askedAt, isOfOwnRead: false) }

    /// The reader lost these channels (lowercased ids), by an event.
    func channelsLost(_ channels: Set<String>) {
        guard !channels.isEmpty else { return }
        let now = SavedOrder.next()
        for channel in channels { lostChannels[channel] = now }
        takeLost()
    }

    /// The project (uppercased key) is lost or asked about anew, by an event or by a refusal. Said again it changes
    /// nothing, unless there are new rows that may be of it. Without [rereads] the caller calls `readDue`. [askedAt]: of the
    /// question that was refused.
    func projectLost(_ projectKey: String, rereads: Bool = true, askedAt: Int = SavedOrder.next()) {
        lostProjects[projectKey.uppercased()] = SavedOrder.next()
        directory?.projectLost(projectKey, ticket, askedAt: askedAt)
        takeLost(rereads: rereads)
    }

    /// Asks what is owed. A half that is being read does so by itself when that read has ended and settled nothing.
    func readDue() {
        guard mayReadDue else { return }
        if tasksDue != nil, tasksRun == nil { readTasks() }
        if mentionsDue != nil, mentionsRun == nil { readMentions() }
    }

    private var mayReadDue: Bool { cutHolds == 0 && isLive }

    /// The reader is in a project again, or in a new one: both halves may have more of it. The caller calls `readDue`.
    /// [afterDoubt]: it was never closed. A half that has failed since the doubt is the reader's to repeat then.
    func projectBack(afterDoubt: Bool) {
        guard opened else { return }
        asksAfterRefusal = true
        let now = SavedOrder.next()
        if !afterDoubt || tasksFailure == nil || tasksRun != nil { tasksDue = now }
        if !afterDoubt || mentionsFailure == nil || mentionsRun != nil { mentionsDue = now }
    }

    /// A project is lost, and its own reads are out: they may refuse it once more. Until `endHold` an answer here that lacks
    /// something for a loss asks for no other one.
    func holdCut() { cutHolds += 1 }

    func endHold() {
        cutHolds -= 1
        readDue()
    }

    func taskLost(_ taskKey: String) {
        lostTasks[taskKey] = SavedOrder.next()
        tasks?.removeAll { $0.key.uppercased() == taskKey }
    }

    /// A message, or a reply in a thread, was edited or deleted. Only the server knows the words and the mentions of an
    /// edited one.
    func messageChanged(_ messageID: String, isDeleted: Bool) {
        let id = messageID.lowercased()
        if mentionsRun != nil {
            changedMessages[id] = (SavedOrder.next(), isDeleted || changedMessages[id]?.isDeleted == true)
        }
        guard mentions?.contains(where: { $0.messageID.lowercased() == id }) == true else { return }
        if isDeleted { mentions?.removeAll { $0.messageID.lowercased() == id } } else { readMentions() }
    }

    /// Takes the rows that something said since has taken from the reader, and asks what is left.
    private func takeLost(rereads: Bool = true) {
        if let rows = tasks {
            let left = rows.filter { !isLost($0, since: tasksAskedAt) }
            if left.count < rows.count {
                (tasks, tasksAreCut) = (left, true)
                if rereads { readTasks() } else { tasksDue = SavedOrder.next() }
            }
        }
        if let rows = mentions {
            let left = rows.filter { !isLost($0, since: mentionsAskedAt[$0.id] ?? 0) }
            if left.count < rows.count {
                (mentions, mentionsAreCut) = (left, true)
                if rereads { readMentions() } else { mentionsDue = SavedOrder.next() }
            }
        }
    }

    private func isLost(_ task: MyTask, since askedAt: Int) -> Bool {
        let project = task.projectKey.uppercased()
        if let listing, listing.at > askedAt, !listing.projects.contains(project) { return true }
        return lostProjects[project, default: 0] > askedAt || lostTasks[task.key.uppercased(), default: 0] > askedAt
    }

    private func isLost(_ mention: MyMention, since askedAt: Int) -> Bool {
        let channel = mention.channelID.lowercased()
        if let listing, listing.at > askedAt, !listing.channels.contains(channel) { return true }
        if lostChannels[channel, default: 0] > askedAt { return true }
        let projects = lostProjects.filter { $0.value > askedAt }.keys
        return !projects.isEmpty && mayBe(mention, in: projects)
    }

    /// A mention does not name its project. It is of another one only if the lists say so: whoever is not in a project
    /// reads none of its channels.
    private func mayBe(_ mention: MyMention, in projects: Dictionary<String, Int>.Keys) -> Bool {
        if mention.channelKind == .direct || mention.channelKind == .group { return false }
        return directory?.projectKey(of: mention.channelID).map { projects.contains($0.uppercased()) } ?? true
    }

    private func drop() {
        tasks = nil
        tasksFailure = nil
        tasksAreCut = false
        mentions = nil
        mentionsFailure = nil
        mentionsAreCut = false
        (tasksDue, mentionsDue) = (nil, nil)
        mentionsAskedAt = [:]
        nextCursor = nil
        pages = 0
        moreFailed = false
    }

    // MARK: reads

    nonisolated private static func isRefusal(_ error: any Error) -> Bool {
        ChannelDirectory.isRefusal(error)
    }

    /// What [work] says by [end]. A refusal that comes later still counts.
    private func ask<Value: Sendable>(
        askedAt: Int, by end: ContinuousClock.Instant, _ work: @escaping @Sendable () async throws -> Value
    ) async -> Result<Value, any Error> {
        let request = Task { try await work() }
        do {
            return .success(try await clock.result(of: request, within: end - clock.now))
        } catch {
            // Only our limit throws a bare `URLError`; the client wraps its own.
            if error is URLError {
                // The store may be gone by then, with its visit.
                Task { [weak self, onRefused] in
                    if case .failure(let late) = await request.result, Self.isRefusal(late) {
                        onRefused?(askedAt)
                        self?.refuse(askedAt: askedAt, isOfOwnRead: false)
                    }
                }
            }
            return .failure(error)
        }
    }

    /// [isOfOwnRead]: of a read that is waited for here. Asking after an old one could go on without end then, as the
    /// new read can be refused in the same way.
    private func refuse(askedAt: Int, isOfOwnRead: Bool = true) {
        guard isLive else { return }
        if isOfOwnRead { onRefused?(askedAt) }
        let isOld = askedAt < max(landed, listedAskedAt)
        if isOld, !opened { return }
        (refusedAt, refusalAskedAt, landed) = (SavedOrder.next(), askedAt, 0)
        isRefused = true
        drop()
        guard isOld, asksAfterRefusal || !isOfOwnRead else { return }
        if isOfOwnRead { asksAfterRefusal = false }
        readTasks()
        readMentions()
    }

    /// False: the answer is of an earlier visit, and is not used. If it refuses the workspace, the visit on screen hears that.
    private func isHeard<Value>(_ answer: Result<Value, any Error>, askedAt: Int) -> Bool {
        if isLive { return true }
        if case .failure(let error) = answer, Self.isRefusal(error) { onRefused?(askedAt) }
        return false
    }

    /// The reader was let in by an answer to a question asked at [askedAt], but a refusal was heard before it came. If
    /// that was of an older question the access may be back: a later read tells.
    private func isDoubtful(_ askedAt: Int) -> Bool { askedAt > refusalAskedAt && askedAt < refusedAt }

    /// The answer to a question asked at [askedAt] is in use: a refusal from before it is over.
    private func letIn(_ askedAt: Int) {
        landed = max(landed, askedAt)
        isRefused = false
        onLetIn?(askedAt)
    }

    private func performTasks() async {
        guard isLive else { return }
        let askedAt = SavedOrder.next()
        tasksOut = askedAt
        let (client, slug) = (ticket.client, workspaceSlug)
        let result = await ask(askedAt: askedAt, by: clock.now + Self.limit) {
            try await client.taskListMine(path: .init(slug: slug)).ok.body.json.map { MyTask($0) }
        }
        guard isHeard(result, askedAt: askedAt), !isOfBefore(unconfirmedTasks, result, askedAt: askedAt) else { return }
        if let due = tasksDue, askedAt > due { tasksDue = nil }
        switch result {
        case .success(let answer):
            guard askedAt > refusedAt else {
                if tasks == nil, isDoubtful(askedAt) { tasksWanted = true }
                return
            }
            let kept = answer.filter { !isLost($0, since: askedAt) }
            // Something was lost after the question: whether it is back is for a later answer to say.
            if kept.count < answer.count { tasksDue = SavedOrder.next() }
            tasksAreCut = tasksDue != nil
            tasksAskedAt = askedAt
            var seen: Set<String> = []
            tasks = kept.filter { seen.insert($0.id).inserted }
            tasksFailure = nil
            unconfirmedTasks.settle()
            let wasRefused = isRefused
            letIn(askedAt)
            // A read that is out and older than the refusal brings nothing.
            if wasRefused, mentions == nil, mentionsRun == nil || mentionsOut < refusedAt { readMentions() }
        case .failure(let error):
            if Self.isRefusal(error) { return refuse(askedAt: askedAt) }
            guard !isRefused, askedAt > refusedAt else { return }
            tasksFailure = TaskFailure(error)
            if unconfirmedTasks.failed(isConnected: isConnected) { takeOutTasks(tasksFailure) }
        }
    }

    private typealias Page = (items: [MyMention], nextCursor: String?)

    private func page(after cursor: String?, askedAt: Int, by end: ContinuousClock.Instant) async -> Result<Page, any Error> {
        let (client, slug) = (ticket.client, workspaceSlug)
        return await ask(askedAt: askedAt, by: end) {
            let page = try await client.mentionListMine(path: .init(slug: slug), query: .init(cursor: cursor))
                .ok.body.json
            return (page.items.compactMap { MyMention($0) }, page.nextCursor)
        }
    }

    private func isCurrentQuestion(_ askedAt: Int) -> Bool {
        isLive && askedAt > refusedAt
    }

    /// The rows of an answer that nothing said since has taken. One that a loss has cut, or an edit has made old, is
    /// asked for again.
    private func kept(_ items: [MyMention], askedAt: Int) -> [MyMention] {
        var kept: [MyMention] = []
        for item in items {
            if isLost(item, since: askedAt) {
                (mentionsAreCut, mentionsDue) = (true, SavedOrder.next())
                continue
            }
            if let change = changedMessages[item.messageID.lowercased()], change.at > askedAt {
                if change.isDeleted { continue }
                mentionsWanted = true
            }
            kept.append(item)
            mentionsAskedAt[item.id] = askedAt
        }
        return kept
    }

    private func settleMentions(_ askedAt: Int) {
        if let due = mentionsDue, askedAt > due { mentionsDue = nil }
    }

    private func performMentions() async {
        guard isLive else { return }
        let askedAt = SavedOrder.next()
        mentionsOut = askedAt
        var rows: [MyMention] = []
        var seen: Set<String> = []
        var cursor: String?
        var read = 0
        let end = clock.now + Self.limit
        repeat {
            let result = await page(after: cursor, askedAt: askedAt, by: end)
            guard isHeard(result, askedAt: askedAt), !isOfBefore(unconfirmedMentions, result, askedAt: askedAt) else { return }
            if case .failure = result { settleMentions(askedAt) }
            switch result {
            case .success(let page):
                guard isCurrentQuestion(askedAt) else {
                    if mentions == nil, isDoubtful(askedAt) { mentionsWanted = true }
                    return
                }
                rows += page.items.filter { seen.insert($0.id).inserted }
                cursor = page.nextCursor
                read += 1
            case .failure(let error):
                if Self.isRefusal(error) { return refuse(askedAt: askedAt) }
                guard !isRefused, isCurrentQuestion(askedAt) else { return }
                mentionsFailure = TaskFailure(error)
                if unconfirmedMentions.failed(isConnected: isConnected) { takeOutMentions(mentionsFailure) }
                return
            }
        } while read < pages && cursor != nil
        settleMentions(askedAt)
        (mentionsAreCut, mentionsAskedAt) = (mentionsDue != nil, [:])
        mentions = kept(rows, askedAt: askedAt)
        nextCursor = cursor
        pages = read
        mentionsFailure = nil
        moreFailed = false
        unconfirmedMentions.settle()
        let wasRefused = isRefused
        letIn(askedAt)
        if wasRefused, tasks == nil, tasksRun == nil || tasksOut < refusedAt { readTasks() }
    }

    private func performMore() async {
        let connects = connects
        // Else another run has the press.
        defer { if self.connects == connects { loadingMore = false } }
        guard isLive, let cursor = nextCursor else { return }
        let askedAt = SavedOrder.next()
        mentionsOut = askedAt
        let result = await page(after: cursor, askedAt: askedAt, by: clock.now + Self.limit)
        guard isHeard(result, askedAt: askedAt), !isOfBefore(unconfirmedMentions, result, askedAt: askedAt) else { return }
        switch result {
        case .success(let page):
            // A loss since took the list this page would go after.
            guard isCurrentQuestion(askedAt) else {
                if mentions == nil, isDoubtful(askedAt) { mentionsWanted = true }
                return
            }
            guard nextCursor == cursor, let loaded = mentions else { return }
            var seen = Set(loaded.map(\.id))
            mentions = loaded + kept(page.items.filter { seen.insert($0.id).inserted }, askedAt: askedAt)
            nextCursor = page.nextCursor
            pages += 1
            letIn(askedAt)
        case .failure(let error):
            if Self.isRefusal(error) { return refuse(askedAt: askedAt) }
            guard isCurrentQuestion(askedAt), nextCursor == cursor else { return }
            moreFailed = true
            if unconfirmedMentions.failed(isConnected: isConnected) { takeOutMentions(TaskFailure(error)) }
        }
    }
}

extension MyTask {
    init(_ task: Operations.TaskListMine.Output.Ok.Body.JsonPayloadPayload) {
        self.init(
            id: task.id, key: task.key, title: task.title,
            column: TaskColumn(id: task.column.id, name: task.column.name, category: task.column.category),
            priority: task.priority, dueAt: task.dueAt, projectKey: task.project.key, projectName: task.project.name)
    }
}

extension MyMention {
    /// Nil for a number that is none: such a row could not be opened where it says.
    init?(_ item: Operations.MentionListMine.Output.Ok.Body.JsonPayload.ItemsPayloadPayload) {
        let seq = item.message.seq.flatMap { Int64($0) }
        if item.message.seq != nil, seq == nil { return nil }
        self.init(
            id: item.id, kind: item.kind, createdAt: item.createdAt, messageID: item.message.id,
            channelID: item.message.channelId,
            channelKind: SavedMessage.ChannelKind(serverType: item.channel._type), channelName: item.channel.name,
            seq: seq, threadRootID: item.message.threadRootId, authorName: item.message.author.name,
            excerpt: item.message.excerpt)
    }
}
