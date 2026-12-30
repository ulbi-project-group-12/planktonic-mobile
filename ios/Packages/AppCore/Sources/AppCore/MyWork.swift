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
/// Each half has one read out at a time and at most one more waiting. A 403 or 404 of either is one of the
/// workspace: both halves go, and nothing shows again until a read asked after the refusal succeeds.
@MainActor
@Observable
public final class MyWorkStore {
    /// The longest a read holds its half of the screen.
    nonisolated static let limit: Duration = .seconds(30)

    /// Nil until a read succeeds, and again after a refusal.
    public private(set) var tasks: [MyTask]?
    /// Of the last read. With `tasks` it was a refresh that failed.
    public private(set) var tasksFailure: TaskFailure?
    public private(set) var mentions: [MyMention]?
    public private(set) var mentionsFailure: TaskFailure?
    /// The last "Show older" failed; the button stays as the retry.
    public private(set) var moreFailed = false
    public private(set) var loadingMore = false
    /// The workspace is gone or closed to the reader.
    public private(set) var isRefused = false
    private var nextCursor: String?

    public let workspaceSlug: String
    @ObservationIgnored private weak var directory: ChannelDirectory?
    @ObservationIgnored private let ticket: ChannelDirectory.RequestTicket
    /// For tests.
    @ObservationIgnored var clock: any PauseClock = SystemPauseClock()
    @ObservationIgnored private var retired = false
    /// A screen has read here: events and reconnects read again.
    @ObservationIgnored private var opened = false
    /// Grows with each question and each loss, to tell which of two came first.
    @ObservationIgnored private var ticks = 0
    /// The last refusal of the workspace, and the last loss of a project (of the mentions only).
    @ObservationIgnored private var refusedAt = 0
    @ObservationIgnored private var mentionsDroppedAt = 0
    /// When the newest question with an answer in use was asked.
    @ObservationIgnored private var landed = 0
    /// A refusal that is older than an answer in use is asked about once more.
    @ObservationIgnored private var asksAfterRefusal = true
    @ObservationIgnored private var lostChannels: [String: Int] = [:]
    @ObservationIgnored private var lostProjects: [String: Int] = [:]
    @ObservationIgnored private var lostTasks: [String: Int] = [:]
    @ObservationIgnored private var tasksRun: Task<Void, Never>?
    @ObservationIgnored private var tasksWanted = false
    @ObservationIgnored private var mentionsRun: Task<Void, Never>?
    @ObservationIgnored private var mentionsWanted = false
    @ObservationIgnored private var moreWanted = false
    /// The pages on screen: a refresh reads as many again, so no row loses its place.
    @ObservationIgnored private var pages = 0

    init(directory: ChannelDirectory, ticket: ChannelDirectory.RequestTicket) {
        self.directory = directory
        self.ticket = ticket
        workspaceSlug = ticket.slug
    }

    private var isLive: Bool { !retired && directory?.isCurrent(ticket) == true }
    /// For tests.
    var isReading: Bool { tasksRun != nil || mentionsRun != nil }

    private func tick() -> Int {
        ticks += 1
        return ticks
    }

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
        let run = Task { [weak self] in
            repeat {
                guard let self else { return }
                self.tasksWanted = false
                await self.performTasks()
            } while self?.tasksWanted == true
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
        let run = Task { [weak self] in
            while let self {
                if self.mentionsWanted {
                    self.mentionsWanted = false
                    await self.performMentions()
                } else if self.moreWanted {
                    self.moreWanted = false
                    await self.performMore()
                } else {
                    break
                }
            }
            self?.mentionsRun = nil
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

    /// An event or a reconnect: only what a screen has read is read again.
    func changed() {
        guard opened else { return }
        asksAfterRefusal = true
        readTasks()
    }

    func refreshIfOpened() {
        if opened { refresh() }
    }

    /// The reader lost these channels (lowercased ids), by an event or by a list that lacks them.
    func channelsLost(_ channels: Set<String>) {
        guard !channels.isEmpty else { return }
        let now = tick()
        for channel in channels { lostChannels[channel] = now }
        mentions?.removeAll { channels.contains($0.channelID.lowercased()) }
    }

    /// The project is lost or asked about anew. Its tasks go; the mentions do not say their project, so all of
    /// them go and are read again.
    func projectLost(_ projectKey: String) {
        let now = tick()
        lostProjects[projectKey] = now
        tasks?.removeAll { $0.projectKey.uppercased() == projectKey }
        mentionsDroppedAt = now
        dropMentions()
        refreshIfOpened()
    }

    func taskLost(_ taskKey: String) {
        lostTasks[taskKey] = tick()
        tasks?.removeAll { $0.key.uppercased() == taskKey }
    }

    /// The projects that have rows here.
    var projectKeys: Set<String> { Set((tasks ?? []).map { $0.projectKey.uppercased() }) }

    private func drop() {
        tasks = nil
        tasksFailure = nil
        dropMentions()
    }

    private func dropMentions() {
        mentions = nil
        mentionsFailure = nil
        nextCursor = nil
        pages = 0
        moreFailed = false
    }

    // MARK: reads

    nonisolated private static func isRefusal(_ error: any Error) -> Bool {
        ChannelDirectory.isRefusal(error)
    }

    /// What [work] says within `limit`. A refusal that comes later still counts.
    private func ask<Value: Sendable>(
        askedAt: Int, _ work: @escaping @Sendable () async throws -> Value
    ) async -> Result<Value, any Error> {
        let request = Task { try await work() }
        do {
            return .success(try await clock.result(of: request, within: Self.limit))
        } catch {
            // Only our limit throws a bare `URLError`; the client wraps its own.
            if error is URLError {
                Task { [weak self] in
                    if case .failure(let late) = await request.result, Self.isRefusal(late) {
                        self?.refuse(askedAt: askedAt)
                    }
                }
            }
            return .failure(error)
        }
    }

    private func refuse(askedAt: Int) {
        guard isLive else { return }
        let isOld = askedAt < landed
        refusedAt = tick()
        landed = 0
        isRefused = true
        drop()
        if isOld, asksAfterRefusal {
            asksAfterRefusal = false
            readTasks()
            readMentions()
        }
    }

    /// The answer to a question asked at [askedAt] is in use: a refusal from before it is over.
    private func letIn(_ askedAt: Int) {
        landed = max(landed, askedAt)
        isRefused = false
    }

    private func performTasks() async {
        guard isLive else { return }
        let askedAt = tick()
        let (client, slug) = (ticket.client, workspaceSlug)
        let result = await ask(askedAt: askedAt) {
            try await client.taskListMine(path: .init(slug: slug)).ok.body.json.map { MyTask($0) }
        }
        guard isLive else { return }
        switch result {
        case .success(let answer):
            guard askedAt > refusedAt else { return }
            let kept = answer.filter {
                lostProjects[$0.projectKey.uppercased(), default: 0] < askedAt
                    && lostTasks[$0.key.uppercased(), default: 0] < askedAt
            }
            // Something was lost after the question: whether it is back is for a later answer to say.
            if kept.count < answer.count { tasksWanted = true }
            var seen: Set<String> = []
            tasks = kept.filter { seen.insert($0.id).inserted }
            tasksFailure = nil
            let wasRefused = isRefused
            letIn(askedAt)
            if wasRefused, mentions == nil, mentionsRun == nil { readMentions() }
        case .failure(let error):
            if Self.isRefusal(error) { return refuse(askedAt: askedAt) }
            if !isRefused, askedAt > refusedAt { tasksFailure = TaskFailure(error) }
        }
    }

    private typealias Page = (items: [MyMention], nextCursor: String?)

    private func page(after cursor: String?, askedAt: Int) async -> Result<Page, any Error> {
        let (client, slug) = (ticket.client, workspaceSlug)
        return await ask(askedAt: askedAt) {
            let page = try await client.mentionListMine(path: .init(slug: slug), query: .init(cursor: cursor))
                .ok.body.json
            return (page.items.compactMap { MyMention($0) }, page.nextCursor)
        }
    }

    private func isCurrentQuestion(_ askedAt: Int) -> Bool {
        isLive && askedAt > refusedAt && askedAt > mentionsDroppedAt
    }

    /// The rows of an answer that no later loss has taken. One that was cut is asked again.
    private func kept(_ items: [MyMention], askedAt: Int) -> [MyMention] {
        let kept = items.filter { lostChannels[$0.channelID.lowercased(), default: 0] < askedAt }
        if kept.count < items.count { mentionsWanted = true }
        return kept
    }

    private func performMentions() async {
        guard isLive else { return }
        let askedAt = tick()
        var rows: [MyMention] = []
        var seen: Set<String> = []
        var cursor: String?
        var read = 0
        repeat {
            let result = await page(after: cursor, askedAt: askedAt)
            guard isLive else { return }
            switch result {
            case .success(let page):
                guard isCurrentQuestion(askedAt) else { return }
                rows += page.items.filter { seen.insert($0.id).inserted }
                cursor = page.nextCursor
                read += 1
            case .failure(let error):
                if Self.isRefusal(error) { return refuse(askedAt: askedAt) }
                if !isRefused, isCurrentQuestion(askedAt) { mentionsFailure = TaskFailure(error) }
                return
            }
        } while read < pages && cursor != nil
        mentions = kept(rows, askedAt: askedAt)
        nextCursor = cursor
        pages = read
        mentionsFailure = nil
        moreFailed = false
        let wasRefused = isRefused
        letIn(askedAt)
        if wasRefused, tasks == nil, tasksRun == nil { readTasks() }
    }

    private func performMore() async {
        defer { loadingMore = false }
        guard isLive, let cursor = nextCursor else { return }
        let askedAt = tick()
        let result = await page(after: cursor, askedAt: askedAt)
        guard isLive else { return }
        switch result {
        case .success(let page):
            // A loss since took the list this page would go after.
            guard isCurrentQuestion(askedAt), nextCursor == cursor, let loaded = mentions else { return }
            var seen = Set(loaded.map(\.id))
            mentions = loaded + kept(page.items, askedAt: askedAt).filter { seen.insert($0.id).inserted }
            nextCursor = page.nextCursor
            pages += 1
            letIn(askedAt)
        case .failure(let error):
            if Self.isRefusal(error) { return refuse(askedAt: askedAt) }
            if isCurrentQuestion(askedAt), nextCursor == cursor { moreFailed = true }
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
