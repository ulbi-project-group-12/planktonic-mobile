import APIClient
import Foundation
import Observation

/// One task by its keys. Every way to a task goes through `AppNavigation.open(task:)` with one of these.
public struct TaskRoute: Hashable, Sendable {
    public let projectKey: String
    public let taskKey: String

    public init(projectKey: String, taskKey: String) {
        self.projectKey = projectKey.uppercased()
        self.taskKey = taskKey.uppercased()
    }
}

/// What a column's category says. A value added after this version is `unknown`.
public enum TaskStatusKind: Sendable {
    case todo, inProgress, review, done, unknown

    init(_ category: String) {
        switch category {
        case "TODO": self = .todo
        case "IN_PROGRESS": self = .inProgress
        case "REVIEW": self = .review
        case "DONE": self = .done
        default: self = .unknown
        }
    }

    /// The name the api seeds for the base column of this category.
    var seededName: String? {
        switch self {
        case .todo: "To do"
        case .inProgress: "In progress"
        case .review: "Review"
        case .done: "Done"
        case .unknown: nil
        }
    }
}

public enum TaskPriorityKind: Sendable {
    case low, medium, high, urgent, unknown

    public init(_ priority: String) {
        switch priority {
        case "LOW": self = .low
        case "MEDIUM": self = .medium
        case "HIGH": self = .high
        case "URGENT": self = .urgent
        default: self = .unknown
        }
    }
}

/// What a row and the head of a card show: what every answer about a task carries.
public struct TaskItem: Equatable, Identifiable, Sendable {
    public let id: String
    public let key: String
    public let number: Int
    public internal(set) var title: String
    public internal(set) var description: String
    public internal(set) var column: TaskColumn
    public let authorID: String
    public let authorName: String
    public internal(set) var assignee: TaskPerson?
    public internal(set) var priority: String
    public internal(set) var dueAt: Date?
    public let createdAt: Date
    public let version: Int

    public var statusKind: TaskStatusKind { column.statusKind }
    public var priorityKind: TaskPriorityKind { TaskPriorityKind(priority) }

    /// The deadline is an instant: no calendar day and no time zone. A finished task is never overdue.
    public func isOverdue(now: Date) -> Bool {
        guard let dueAt, statusKind != .done else { return false }
        return dueAt < now
    }
}

extension TaskItem {
    init(_ task: Operations.TaskList.Output.Ok.Body.JsonPayloadPayload) {
        self.init(
            id: task.id, key: task.key, number: task.number, title: task.title, description: task.description,
            column: TaskColumn(id: task.column.id, name: task.column.name, category: task.column.category),
            authorID: task.author.id, authorName: task.author.name,
            assignee: task.assignee.map { TaskPerson(id: $0.id, name: $0.name) }, priority: task.priority,
            dueAt: task.dueAt, createdAt: task.createdAt, version: task.version)
    }

    init(_ task: Operations.TaskGetByKey.Output.Ok.Body.JsonPayload) {
        self.init(
            id: task.id, key: task.key, number: task.number, title: task.title, description: task.description,
            column: TaskColumn(id: task.column.id, name: task.column.name, category: task.column.category),
            authorID: task.author.id, authorName: task.author.name,
            assignee: task.assignee.map { TaskPerson(id: $0.id, name: $0.name) }, priority: task.priority,
            dueAt: task.dueAt, createdAt: task.createdAt, version: task.version)
    }

    init(_ task: Operations.TaskCreate.Output.Created.Body.JsonPayload) {
        self.init(
            id: task.id, key: task.key, number: task.number, title: task.title, description: task.description,
            column: TaskColumn(id: task.column.id, name: task.column.name, category: task.column.category),
            authorID: task.author.id, authorName: task.author.name,
            assignee: task.assignee.map { TaskPerson(id: $0.id, name: $0.name) }, priority: task.priority,
            dueAt: task.dueAt, createdAt: task.createdAt, version: task.version)
    }

    init(_ task: Operations.TaskUpdate.Output.Ok.Body.JsonPayload) {
        self.init(
            id: task.id, key: task.key, number: task.number, title: task.title, description: task.description,
            column: TaskColumn(id: task.column.id, name: task.column.name, category: task.column.category),
            authorID: task.author.id, authorName: task.author.name,
            assignee: task.assignee.map { TaskPerson(id: $0.id, name: $0.name) }, priority: task.priority,
            dueAt: task.dueAt, createdAt: task.createdAt, version: task.version)
    }

    init(_ task: Operations.TaskUpdate.Output.Conflict.Body.JsonPayload.TaskPayload) {
        self.init(
            id: task.id, key: task.key, number: task.number, title: task.title, description: task.description,
            column: TaskColumn(id: task.column.id, name: task.column.name, category: task.column.category),
            authorID: task.author.id, authorName: task.author.name,
            assignee: task.assignee.map { TaskPerson(id: $0.id, name: $0.name) }, priority: task.priority,
            dueAt: task.dueAt, createdAt: task.createdAt, version: task.version)
    }
}

/// The message a task was made from, as far as the reader may see it.
public struct TaskSource: Equatable, Sendable {
    /// Both ids are nil when the reader cannot read the channel; an older server sends them also then.
    let channelID: String?
    let messageID: String?
    let readable: Bool
    public let deleted: Bool
    public let authorName: String?
    public let preview: String?

    /// Where the message is. Nil when the reader cannot read its channel: then nothing of it is shown.
    public var place: (channelID: String, messageID: String)? {
        guard readable, let channelID, let messageID else { return nil }
        return (channelID, messageID)
    }
}

public enum TaskFailure: Equatable, Sendable {
    case forbidden
    case projectGone
    case taskGone
    case offline
    case unavailable

    init(_ error: any Error) {
        guard let api = error.apiError else {
            self = error.isOffline ? .offline : .unavailable
            return
        }
        switch (api.status, api.code) {
        case (403, _): self = .forbidden
        case (404, "task.not_found"?): self = .taskGone
        case (404, _): self = .projectGone
        default: self = .unavailable
        }
    }

    /// The server took it from the reader: nothing of it is shown until a read succeeds.
    public var isLoss: Bool { self == .forbidden || self == .projectGone || self == .taskGone }

    /// Whether a loss that an answer about [route] told of is one of the task [key] too.
    func takes(_ key: String, with route: TaskRoute) -> Bool {
        self == .taskGone ? key == route.taskKey : key.hasPrefix("\(route.projectKey)-")
    }
}

/// The tasks of one workspace for one sign-in, in memory only (UL-634): a list for each project that
/// was opened and a card for each task.
///
/// Reads of one list or card never overlap: one is out and at most one more waits. An answer is stored
/// only while the sign-in and the workspace are the ones it was asked in, and only when its project was
/// not lost since it was asked.
@MainActor
@Observable
public final class TaskStore {
    public struct ProjectList: Equatable, Sendable {
        /// Nil until a read succeeded, and again once the project is lost.
        public internal(set) var items: [TaskItem]?
        /// Of the last read. With `items` it was a refresh that failed.
        public internal(set) var failure: TaskFailure?
    }

    public struct Card: Equatable, Sendable {
        var item: TaskItem?
        /// Only a read of the task itself tells it: a list answer says nothing about it.
        var source: TaskSource?
        public internal(set) var failure: TaskFailure?
    }

    private enum Read: Hashable {
        case list(String)
        case card(TaskRoute)
        case columns(String)
        case people(String)
    }

    public let workspaceSlug: String
    /// By project key.
    public private(set) var lists: [String: ProjectList] = [:]
    /// By task key, which is unique in a workspace.
    public private(set) var cards: [String: Card] = [:]
    /// What the card's pickers offer, by project key.
    public private(set) var columns: [String: TaskChoices<TaskColumn>] = [:]
    public private(set) var people: [String: TaskChoices<TaskPerson>] = [:]
    /// The saves that run or failed, and what is typed (`TaskEditing.swift`). It was there before this
    /// store and stays after it.
    let unsaved: UnsavedTasks

    @ObservationIgnored private weak var directory: ChannelDirectory?
    @ObservationIgnored private let ticket: ChannelDirectory.RequestTicket
    /// The cards on screen, by the view that shows them.
    @ObservationIgnored private var shown: [UUID: (window: UUID, route: TaskRoute)] = [:]
    /// Grows when a project is lost: what was asked before says nothing about it any more.
    @ObservationIgnored private var epochs: [String: Int] = [:]
    @ObservationIgnored private var reading: [Read: Task<Void, Never>] = [:]
    @ObservationIgnored private var wanted: Set<Read> = []
    @ObservationIgnored private var retired = false
    /// The channels lost so far (lowercased ids) and when, counted: a card asked before says nothing of
    /// their messages.
    @ObservationIgnored private var channelLosses: [String: Int] = [:]
    @ObservationIgnored private var lossCount = 0
    /// The tasks the server said are not there, and when, by the same count: a list asked before says nothing
    /// of them.
    @ObservationIgnored private var taskLosses: [String: Int] = [:]

    init(directory: ChannelDirectory, ticket: ChannelDirectory.RequestTicket, unsaved: UnsavedTasks) {
        self.directory = directory
        self.ticket = ticket
        self.unsaved = unsaved
        workspaceSlug = ticket.slug
        unsaved.store = self
    }

    /// Signed out, or another workspace. What is not saved is the directory's to keep or to drop.
    func retire() {
        retired = true
        unsaved.leave(self)
        lists = [:]
        cards = [:]
        columns = [:]
        people = [:]
        shown = [:]
    }

    var isLive: Bool { !retired && directory?.isCurrent(ticket) == true }
    /// Also in another workspace.
    var isSameSignIn: Bool { directory?.isSameSignIn(ticket) == true }
    /// For tests.
    var isReading: Bool { !reading.isEmpty }
    var readsOut: Int { reading.count }

    var client: Client { ticket.client }

    // MARK: what a screen shows

    /// The head of a card, with the values that are being saved.
    public func item(_ route: TaskRoute) -> TaskItem? { server(route).map(overlaid) }

    /// The rows of a list, with the values that are being saved.
    public func rows(_ projectKey: String) -> [TaskItem]? {
        let items = lists[projectKey]?.items
        return edits.isEmpty ? items : items?.map(overlaid)
    }

    /// As the server sent it: the newer of what the card's own read and the project's list brought.
    func server(_ route: TaskRoute) -> TaskItem? {
        let card = cards[route.taskKey]
        // A lost project took its rows along; a list may still name a task that its own read did not find.
        if card?.failure == .taskGone { return nil }
        let row = lists[route.projectKey]?.items?.first { $0.key == route.taskKey }
        guard let own = card?.item else { return row }
        guard let row, row.version > own.version else { return own }
        return row
    }

    /// The source message. It goes with its channel until the card is read again.
    public func source(_ route: TaskRoute) -> TaskSource? {
        cards[route.taskKey]?.source
    }

    // MARK: what the directory says is gone

    /// The reader lost these channels (lowercased ids), by an event or by a list that lacks them.
    func channelsLost(_ channels: Set<String>) {
        guard !channels.isEmpty else { return }
        lossCount += 1
        for channel in channels { channelLosses[channel] = lossCount }
        for (key, card) in cards where card.source?.channelID.map({ channels.contains($0.lowercased()) }) == true {
            cards[key]?.source = nil
            for route in shownRoutes where route.taskKey == key { readCard(route) }
        }
    }

    /// A read of the projects succeeded and these are all of them. What is kept or asked of another one
    /// goes, and the server is asked again: the event of the removal may have been missed.
    func keepProjects(_ listed: Set<String>) {
        var held = Set(lists.filter { $0.value.items != nil }.keys)
        for (key, card) in cards where card.item != nil {
            held.insert(String(key.prefix { $0 != "-" }))
        }
        // Kept from an earlier visit to the workspace, and not read since.
        for key in edits.keys { held.insert(String(key.prefix { $0 != "-" })) }
        held.formUnion(unsaved.ledger.shownProjects)
        for read in reading.keys {
            switch read {
            case .list(let project): held.insert(project)
            case .card(let route): held.insert(route.projectKey)
            case .columns(let project), .people(let project): held.insert(project)
            }
        }
        for project in held.subtracting(listed) { askAnew(project) }
    }

    // MARK: reads

    /// Reads a project's list. The returned task ends when an answer that began after this call is in.
    @discardableResult
    public func readList(_ projectKey: String) -> Task<Void, Never> {
        let key = projectKey.uppercased()
        if isLive {
            var list = lists[key] ?? ProjectList()
            if list.items == nil, list.failure?.isLoss == false { list.failure = nil }
            lists[key] = list
        }
        return start(.list(key))
    }

    @discardableResult
    public func readCard(_ route: TaskRoute) -> Task<Void, Never> {
        if isLive {
            var card = cards[route.taskKey] ?? Card()
            if card.failure?.isLoss == false { card.failure = nil }
            cards[route.taskKey] = card
        }
        return start(.card(route))
    }

    /// A card opens: the task, and what its pickers offer.
    public func open(_ route: TaskRoute) {
        readCard(route)
        readColumns(route.projectKey)
        readPeople(route.projectKey)
    }

    @discardableResult
    public func readColumns(_ projectKey: String) -> Task<Void, Never> {
        if isLive { columns[projectKey, default: TaskChoices()].failure = nil }
        return start(.columns(projectKey))
    }

    @discardableResult
    public func readPeople(_ projectKey: String) -> Task<Void, Never> {
        if isLive { people[projectKey, default: TaskChoices()].failure = nil }
        return start(.people(projectKey))
    }

    /// A card appeared in the view [id], or went away (nil). Events and reconnects read the shown ones.
    public func show(_ route: TaskRoute?, in id: UUID, window: UUID) {
        let before = shown[id]?.route
        shown[id] = route.map { (window, $0) }
        if let before, !isShown(before) { closeUntouched(before.taskKey) }
    }

    func isShown(_ route: TaskRoute) -> Bool { shown.values.contains { $0.route == route } }

    /// The window is gone, and its screens may not have said so.
    func windowClosed(_ window: UUID) {
        shown = shown.filter { $0.value.window != window }
    }

    private var shownRoutes: Set<TaskRoute> { Set(shown.values.map(\.route)) }

    /// After a reconnect: what was missed is unknown.
    func refresh() {
        for key in lists.keys { readList(key) }
        for route in shownRoutes { readCard(route) }
    }

    /// An event is a hint to read again. It starts the read and never waits for it: the realtime handler
    /// takes the next event meanwhile.
    func handle(_ event: SocketEvent) {
        /// Both events. `task:created` tells of a task made from a message, and of which one.
        struct Changed: Decodable {
            struct Plaque: Decodable {
                let key: String
                let projectKey: String
                let title: String
                let status: String
            }
            let workspaceSlug: String
            let task: Plaque
            let version: Int
            let channelId: String?
            let messageId: String?
        }
        struct Membership: Decodable {
            let workspaceSlug: String
            let projectKey: String
        }
        guard isLive else { return }
        switch event.name {
        case "task:created", "task:updated":
            guard let changed = try? event.argument(Changed.self), changed.workspaceSlug == workspaceSlug else { return }
            let task = MessageTask(
                key: changed.task.key, projectKey: changed.task.projectKey, title: changed.task.title,
                status: changed.task.status)
            unsaved.ledger.hear(task, version: changed.version)
            if event.name == "task:created", let channel = changed.channelId, let message = changed.messageId {
                directory?.keptFeed(channel)?.noteTask(task.key, madeFrom: message)
            }
            if lists[task.projectKey] != nil { readList(task.projectKey) }
            for route in shownRoutes where route.taskKey == task.key { readCard(route) }
        case "project:added", "project:removed":
            guard let changed = try? event.argument(Membership.self), changed.workspaceSlug == workspaceSlug else { return }
            let project = changed.projectKey
            // Out of the project: its tasks show again only if the server still hands them out.
            if event.name == "project:removed" { return askAnew(project) }
            unsaved.ledger.regained()
            read(project)
        default:
            break
        }
    }

    func read(_ projectKey: String) {
        if lists[projectKey] != nil { readList(projectKey) }
        for route in shownRoutes where route.projectKey == projectKey { readCard(route) }
    }

    private func askAnew(_ projectKey: String) {
        drop(projectKey, failure: nil)
        read(projectKey)
    }

    private func start(_ read: Read) -> Task<Void, Never> {
        if let task = reading[read] {
            wanted.insert(read)
            return task
        }
        let task = Task { [weak self] in
            repeat {
                guard let self else { return }
                self.wanted.remove(read)
                await self.perform(read)
            } while self?.wanted.contains(read) == true
            self?.reading[read] = nil
        }
        reading[read] = task
        return task
    }

    private func perform(_ read: Read) async {
        switch read {
        case .list(let projectKey): await performList(projectKey)
        case .card(let route): await performCard(route)
        case .columns(let projectKey):
            await performChoices(projectKey, \.columns) {
                try await $0.boardColumnList(path: .init(slug: $1, key: projectKey)).ok.body.json
                    .map { TaskColumn(id: $0.id, name: $0.name, category: $0.category) }
            }
        case .people(let projectKey):
            await performChoices(projectKey, \.people) {
                try await $0.taskListAssignees(path: .init(slug: $1, key: projectKey)).ok.body.json
                    .map { TaskPerson(id: $0.id, name: $0.name) }
            }
        }
    }

    private func isSame(_ projectKey: String, _ epoch: Int) -> Bool { isLive && self.epoch(of: projectKey) == epoch }

    func epoch(of projectKey: String) -> Int { epochs[projectKey] ?? 0 }

    private func performList(_ projectKey: String) async {
        guard isLive else { return }
        let epoch = epoch(of: projectKey)
        let losses = lossCount
        let asked = unsaved.ledger.tick()
        defer { unsaved.ledger.settle() }
        do {
            let answer = try await client.taskList(path: .init(slug: workspaceSlug, key: projectKey)).ok.body.json
            guard isSame(projectKey, epoch) else { return askAgain(projectKey) }
            // The answer says which tasks there are; what is known newer than it stays as it is.
            let listed = answer.map { TaskItem($0) }.filter { taskLosses[$0.key, default: 0] <= losses }
            lists[projectKey] = ProjectList(items: listed.map { unsaved.newest($0, asked: asked) })
            // A task was lost after the question: whether it is back is for a later answer to say.
            if listed.count < answer.count { wanted.insert(.list(projectKey)) }
            for key in edits.keys where key.hasPrefix("\(projectKey)-") { settle(key, in: projectKey) }
            forgetRefusals(projectKey)
        } catch {
            guard isSame(projectKey, epoch) else { return askAgain(projectKey) }
            let failure = TaskFailure(error)
            if failure.isLoss {
                drop(projectKey, failure: failure)
            } else if lists[projectKey]?.failure?.isLoss != true {
                lists[projectKey]?.failure = failure
            }
        }
    }

    /// A list answer was dropped because its project was lost meanwhile: the list is read once more, as
    /// the loss may be older than the membership now. Not so for a card, or the two could drop each
    /// other's answers without end.
    private func askAgain(_ projectKey: String) {
        if isLive, lists[projectKey] != nil { wanted.insert(.list(projectKey)) }
    }

    /// The project can be read: what its cards were refused before says nothing now. The shown ones are
    /// read again.
    private func forgetRefusals(_ projectKey: String) {
        for (key, card) in cards
        where key.hasPrefix("\(projectKey)-") && (card.failure == .forbidden || card.failure == .projectGone) {
            cards[key] = Card()
            for route in shownRoutes where route.taskKey == key { readCard(route) }
        }
    }

    private func performCard(_ route: TaskRoute) async {
        guard isLive else { return }
        let epoch = epoch(of: route.projectKey)
        let losses = lossCount
        let asked = unsaved.ledger.tick()
        defer { unsaved.ledger.settle() }
        do {
            let answer = try await client.taskGetByKey(
                path: .init(slug: workspaceSlug, key: route.projectKey, taskKey: route.taskKey)
            ).ok.body.json
            guard isSame(route.projectKey, epoch) else { return }
            // A save found the task gone after the question: the shown card is asked again already.
            guard taskLosses[route.taskKey, default: 0] <= losses else { return }
            // It can be older than the answer to a save that went out after it was asked.
            let item = unsaved.newest(TaskItem(answer), asked: asked)
            let source = answer.sourceMessage.map {
                TaskSource(
                    channelID: $0.channelId, messageID: $0.messageId, readable: $0.channelReadable,
                    deleted: $0.deleted, authorName: $0.authorName, preview: $0.preview)
            }
            if let channel = source?.channelID, channelLosses[channel.lowercased(), default: 0] > losses {
                // Its channel was lost after the question: the words wait for an answer to a later one.
                cards[route.taskKey] = Card(item: item)
                wanted.insert(.card(route))
            } else {
                cards[route.taskKey] = Card(item: item, source: source)
            }
            put(item, in: route.projectKey)
            if isShown(route) { readMissingChoices(route.projectKey) }
        } catch {
            guard isSame(route.projectKey, epoch) else { return }
            switch TaskFailure(error) {
            case let failure where failure.isLoss:
                takeAway(route, failure)
            // A refusal stands until a read succeeds: a failed retry says nothing against it.
            case let failure where cards[route.taskKey]?.failure?.isLoss != true:
                cards[route.taskKey]?.failure = failure
            default:
                break
            }
        }
    }

    /// The server refused the task, or its project with it, to a read or a save.
    func takeAway(_ route: TaskRoute, _ loss: TaskFailure) {
        cards[route.taskKey] = Card(failure: loss)
        guard loss == .taskGone else { return drop(route.projectKey, failure: loss) }
        lossCount += 1
        taskLosses[route.taskKey] = lossCount
        unsaved.ledger.lose(route.taskKey)
        refuseEdits { loss.takes($0, with: route) }
        lists[route.projectKey]?.items?.removeAll { $0.key == route.taskKey }
    }

    /// A task as the server has it, for the card and the row that are not newer. What is not kept is not
    /// brought back.
    func put(_ item: TaskItem, in projectKey: String) {
        guard server(TaskRoute(projectKey: projectKey, taskKey: item.key)) != nil else { return }
        if cards[item.key] != nil, cards[item.key]?.item.map({ $0.version <= item.version }) != false {
            cards[item.key]?.item = item
        }
        if let index = lists[projectKey]?.items?.firstIndex(where: { $0.id == item.id }),
            let row = lists[projectKey]?.items?[index], row.version <= item.version
        {
            lists[projectKey]?.items?[index] = item
        }
        settle(item.key, in: projectKey)
    }

    /// They went with a lost project, or their read failed.
    private func readMissingChoices(_ projectKey: String) {
        if columns[projectKey] == nil || columns[projectKey]?.failure != nil { readColumns(projectKey) }
        if people[projectKey] == nil || people[projectKey]?.failure != nil { readPeople(projectKey) }
    }

    private func performChoices<Value>(
        _ projectKey: String, _ choices: ReferenceWritableKeyPath<TaskStore, [String: TaskChoices<Value>]>,
        ask: (Client, String) async throws -> [Value]
    ) async {
        guard isLive else { return }
        let epoch = epoch(of: projectKey)
        do {
            let items = try await ask(client, workspaceSlug)
            guard isSame(projectKey, epoch) else { return }
            self[keyPath: choices][projectKey] = TaskChoices(items: items)
        } catch {
            guard isSame(projectKey, epoch) else { return }
            let failure = TaskFailure(error)
            // Whether the task itself may be shown is for its own read to say.
            if failure.isLoss { self[keyPath: choices][projectKey]?.items = nil }
            self[keyPath: choices][projectKey]?.failure = failure
        }
    }

    /// Everything kept of a project goes; [failure] says why, nil while it is asked again.
    private func drop(_ projectKey: String, failure: TaskFailure?) {
        epochs[projectKey, default: 0] += 1
        unsaved.ledger.lose(projectKey)
        refuseEdits { $0.hasPrefix("\(projectKey)-") }
        columns[projectKey] = nil
        people[projectKey] = nil
        if lists[projectKey] != nil { lists[projectKey] = ProjectList(failure: failure) }
        for key in cards.keys where key.hasPrefix("\(projectKey)-") { cards[key] = Card(failure: failure) }
        // A project that is gone leaves the picker with the next list of projects.
        if failure == .projectGone, let directory { Task { await directory.reload() } }
    }

    /// A task the server has just made, put into its list, which is by number. [asked]: the ledger's moment when
    /// the POST went out.
    func add(_ made: TaskItem, to projectKey: String, asked: Int) {
        // It can be edited before any read of it, and a read can have been faster than this answer.
        let item = unsaved.newest(made, asked: asked)
        cards[item.key] = Card(item: item)
        if let items = lists[projectKey]?.items, !items.contains(where: { $0.id == item.id }) {
            // Two windows can make tasks, and their answers can come in either order.
            let index = items.firstIndex { $0.number > item.number } ?? items.endIndex
            lists[projectKey]?.items?.insert(item, at: index)
        }
        // A read that is out may have been asked before the task existed.
        if reading[.list(projectKey)] != nil { readList(projectKey) }
    }
}

/// The "New task" sheet of one project.
///
/// The POST has no idempotency key, so it is sent once per press. Without a clear answer the sheet says that the
/// task may exist, and keeps its text. The list is read once and searched for a task that looks like it, but
/// nothing there says which request made a task (the same one can come from another device), so it is only named.
///
/// Made from a message (UL-642) it goes the same way. Then the project can be picked, nothing is sent once the
/// message or its channel is gone, and the reader stays with the messages.
@MainActor
@Observable
public final class NewTask: Identifiable {
    /// `TASK_TITLE_MAX_LENGTH` and `TASK_DESCRIPTION_MAX_LENGTH` in packages/contracts, which count
    /// UTF-16 units.
    public nonisolated static let titleMax = 80
    public nonisolated static let descriptionMax = 1000
    /// The longest the sheet is held by the POST, and the longest a list is waited for.
    private static let deadline: Duration = .seconds(30)

    public enum Failure: Equatable, Sendable {
        case projectRequired
        case titleRequired
        case titleTooLong
        case descriptionTooLong
        case forbidden
        case projectGone
        case refused
        case offline
        case mayHaveBeenCreated
        /// `task.source_message_forbidden`: the reader cannot read the message, or it is deleted.
        case sourceGone
        /// The message's channel was archived: as the menu there, nothing is made from it any more.
        case channelArchived

        /// About the picked project, not about what is written.
        fileprivate var isOfProject: Bool {
            switch self {
            case .projectRequired, .forbidden, .projectGone, .refused: true
            case .titleRequired, .titleTooLong, .descriptionTooLong, .offline, .mayHaveBeenCreated, .sourceGone,
                .channelArchived:
                false
            }
        }
    }

    /// The message the task is made from.
    private struct Source {
        let directory: ChannelDirectory
        let feed: MessageFeed
        let message: FeedMessage
        let draft: (title: String, details: String)

        /// Why nothing may be made from it now, by the newest copy the feed has had, also when it shows another
        /// part of the history.
        @MainActor var block: Failure? {
            if !feed.canSend || feed.accessRefused || (feed.heldCopy(id: message.id) ?? message).deletedAt != nil {
                return .sourceGone
            }
            return directory.isArchived(feed.channelID) ? .channelArchived : nil
        }
    }

    public var title = ""
    public var details = ""
    public private(set) var submitting = false
    /// "Create" was pressed before the project's list was here; nothing was sent yet.
    public private(set) var waiting = false
    public private(set) var failure: Failure?
    private var picked: String?

    private let source: Source?
    private let store: TaskStore
    private let currentUserID: () -> String?
    private let clock: any PauseClock
    private var closed = false
    /// The last press without a clear answer, and the highest number there was before it.
    private var unclear: (projectKey: String, title: String, details: String, highest: Int)?
    /// An earlier press has no say once there is a later one.
    private var presses = 0

    public init(
        store: TaskStore, projectKey: String, currentUserID: @escaping () -> String?,
        clock: any PauseClock = SystemPauseClock()
    ) {
        self.clock = clock
        self.store = store
        picked = projectKey.uppercased()
        source = nil
        self.currentUserID = currentUserID
    }

    /// "Create task" of a message. Nil when it offers none.
    public init?(
        directory: ChannelDirectory, feed: MessageFeed, message: FeedMessage, currentUserID: @escaping () -> String?,
        clock: any PauseClock = SystemPauseClock()
    ) {
        guard let store = directory.tasks, directory.offersTask(from: message, in: feed) else { return nil }
        self.clock = clock
        self.store = store
        self.currentUserID = currentUserID
        let draft = taskDraft(fromMessage: message.body)
        source = Source(directory: directory, feed: feed, message: message, draft: draft)
        feed.hold(message)
        picked = directory.forwardPlace(of: feed.channelID)?.projectKey
        (title, details) = draft
    }

    /// Where the task goes. Nil: the person has to pick one, or the picked one is not offered any more.
    public var projectKey: String? {
        guard source != nil else { return picked }
        return projects.contains { $0.key == picked } ? picked : nil
    }

    /// The projects a message's task can go to: those the reader is a member of. The server still decides.
    public var projects: [ProjectChannels] {
        guard let source, store.isLive else { return [] }
        return source.directory.projects.filter(\.canCreateChannel)
    }

    public func pick(_ projectKey: String?) {
        guard source != nil, !isLocked, projectKey != picked else { return }
        picked = projectKey
        if failure?.isOfProject == true { failure = nil }
    }

    /// "Task from message".
    public var isFromMessage: Bool { source != nil }

    /// The message cannot be read any more, or its channel was archived: nothing is sent, and what is typed
    /// stays. It ends with its reason.
    public var block: Failure? { source?.block }

    /// The channel is closed, and the text is still the message's. What the reader has written stays.
    public var hidesTitle: Bool { source.map { $0.feed.isClosed && title == $0.draft.title } ?? false }
    public var hidesDetails: Bool { source.map { $0.feed.isClosed && details == $0.draft.details } ?? false }

    /// A press is under way: the project and the texts of a message's task stay as they are.
    public var isLocked: Bool { source != nil && (submitting || waiting) }

    /// The sheet went away: a late answer opens nothing.
    public func close() { closed = true }

    /// The key of the one new task of the person with the text of an unclear press, while the form holds that
    /// text: it may be the task of that press. The list can bring it later than its first read.
    public var lookalike: String? {
        guard let unclear, unclear.projectKey == projectKey, holds(title: unclear.title, details: unclear.details)
        else { return nil }
        let me = currentUserID()?.lowercased()
        let found = (store.lists[unclear.projectKey]?.items ?? []).filter {
            $0.number > unclear.highest && $0.authorID.lowercased() == me && $0.title == unclear.title
                && $0.description == unclear.details
        }
        return found.count == 1 ? found[0].key : nil
    }

    /// True when the sheet has nothing left to do: the task exists, was opened, and the form holds
    /// nothing else.
    public func submit(opening navigation: AppNavigation) async -> Bool {
        guard store.isLive, !submitting, !waiting, block == nil else { return false }
        presses += 1
        let press = presses
        unclear = nil
        failure = invalid
        guard failure == nil, let projectKey else { return false }
        let moves = navigation.moves
        // Without the list a task made by this press cannot be told from an older one.
        if store.lists[projectKey]?.items == nil {
            guard await waitForList(of: projectKey) else { return false }
            // The form stayed open for typing meanwhile. Whether the message is gone is asked at the departure.
            failure = invalid
            guard failure == nil, self.projectKey == projectKey else { return false }
        }
        let (title, details) = (title.trimmedAsOnServer, details.trimmedAsOnServer)
        let highest = store.lists[projectKey]?.items?.map(\.number).max() ?? 0
        let epoch = store.epoch(of: projectKey)
        let asked = store.unsaved.ledger.tick()
        submitting = true
        // Once let go, `submitting` may be of the next press.
        defer { if press == presses { submitting = false } }
        let made: TaskItem
        do {
            made = try await create(title: title, details: details, in: projectKey)
            guard store.isLive else { return false }
            // The project was lost meanwhile: nothing of it is stored or opened.
            guard store.epoch(of: projectKey) == epoch else { return holdsOnly(title: title, details: details) }
            store.add(made, to: projectKey, asked: asked)
            if let source { source.feed.noteTask(made.key, madeFrom: source.message.id, asked: asked) }
            store.unsaved.ledger.settle()
        } catch {
            guard store.isLive else { return false }
            if error.isHeldBack {
                // The first sending was refused for its token, so no task exists. `block` says why there was no
                // other one, unless that is over already.
                failure = block == nil ? .refused : nil
                return false
            }
            if error.apiError?.code == "task.source_message_forbidden" {
                failure = .sourceGone
                return false
            }
            if let status = error.apiError?.status, status != 408, (400..<500).contains(status) {
                failure = status == 403 ? .forbidden : status == 404 ? .projectGone : .refused
                if status == 404 { store.readList(projectKey) }
                return false
            }
            if error.neverLeft {
                failure = .offline
                return false
            }
            // The POST is over: the list's read holds nobody.
            failure = .mayHaveBeenCreated
            unclear = (projectKey, title, details, highest)
            submitting = false
            await readList(of: projectKey)
            return false
        }
        guard holdsOnly(title: title, details: details) else { return false }
        let route = TaskRoute(projectKey: projectKey, taskKey: made.key)
        if source != nil {
            if !closed { navigation.madeTask = route }
        } else if !closed, navigation.moves == moves {
            navigation.open(task: route)
        }
        return true
    }

    /// The form can be typed in while a task is made and looked for. What was typed since is not in that
    /// task: the sheet stays with it, says that a task may exist, and nothing is opened.
    private func holdsOnly(title sentTitle: String, details sentDetails: String) -> Bool {
        if closed || holds(title: sentTitle, details: sentDetails) { return true }
        failure = .mayHaveBeenCreated
        return false
    }

    private func holds(title sentTitle: String, details sentDetails: String) -> Bool {
        title.trimmedAsOnServer == sentTitle && details.trimmedAsOnServer == sentDetails
    }

    private var invalid: Failure? {
        if projectKey == nil { return .projectRequired }
        if title.trimmedAsOnServer.isEmpty { return .titleRequired }
        if title.trimmedAsOnServer.utf16.count > Self.titleMax { return .titleTooLong }
        return details.trimmedAsOnServer.utf16.count > Self.descriptionMax ? .descriptionTooLong : nil
    }

    /// The project was lost while the sheet was open, say, and is asked again. False when nothing may be sent;
    /// `failure` says why.
    private func waitForList(of projectKey: String) async -> Bool {
        waiting = true
        defer { waiting = false }
        await readList(of: projectKey)
        guard !closed, store.isLive else { return false }
        let list = store.lists[projectKey]
        if list?.items != nil { return true }
        failure =
            switch list?.failure {
            case .forbidden: .forbidden
            case .projectGone: .projectGone
            case .offline: .offline
            case .taskGone, .unavailable, nil: .refused
            }
        return false
    }

    /// Ends with the read, or after `deadline`: events can prolong it.
    private func readList(of projectKey: String) async {
        let read = store.readList(projectKey)
        _ = try? await inTime(Task { await read.value })
    }

    /// Sent once, and given up after `deadline`: without an answer the task may exist. The request is not
    /// waited for, as a group's in `NewConversation`: cancelled, it is not sent again after a token refresh.
    /// Nor is it with a message that went meanwhile: that is asked right before each sending.
    private func create(title: String, details: String, in projectKey: String) async throws -> TaskItem {
        let (client, slug, message) = (store.client, store.workspaceSlug, source?.message.id)
        let mayLeave: (@Sendable () async -> Bool)? =
            source == nil ? nil : { @MainActor in self.store.isLive && self.block == nil }
        let post = Departure.$mayLeave.withValue(mayLeave) {
            Task {
                TaskItem(
                    try await client.taskCreate(
                        path: .init(slug: slug, key: projectKey),
                        body: .json(.init(description: details, sourceMessageId: message, title: title))
                    ).created.body.json)
            }
        }
        defer { post.cancel() }
        return try await inTime(post)
    }

    /// What [work] says within `deadline`, else a timeout. The work itself goes on.
    private func inTime<Value: Sendable, Failure>(_ work: Task<Value, Failure>) async throws -> Value {
        let clock = clock
        let end = clock.now + Self.deadline
        let timer = Task { await clock.pause(until: end) }
        defer { timer.cancel() }
        // The first of the two; the other one's word is dropped.
        let (answers, answer) = AsyncStream<Result<Value, any Error>>.makeStream()
        Task { answer.yield((await work.result).mapError { $0 }) }
        Task {
            await timer.value
            answer.yield(.failure(URLError(.timedOut)))
        }
        for await first in answers { return try first.get() }
        throw URLError(.timedOut)
    }
}

extension ChannelDirectory {
    /// Whether the menu offers "Create task": a stored message, not deleted, of a channel that is not archived.
    public func offersTask(from message: FeedMessage, in feed: MessageFeed) -> Bool {
        offersForward(message, from: feed) && !isArchived(feed.channelID)
    }

    /// The seq of a message the app already holds. A task names its source message by id only, and no
    /// route finds one by id, so the channel opens around it only then.
    public func loadedSeq(of messageID: String, in channelID: String) -> Int64? {
        keptFeed(channelID)?.messages.first { $0.id.caseInsensitiveCompare(messageID) == .orderedSame }?.seq
    }
}
