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
    public let channelID: String
    public let messageID: String
    public let readable: Bool
    public let deleted: Bool
    public let authorName: String?
    public let preview: String?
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
        for (key, card) in cards where card.source.map({ channels.contains($0.channelID.lowercased()) }) == true {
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
        struct Updated: Decodable {
            struct Changed: Decodable {
                let key: String
                let projectKey: String
            }
            let workspaceSlug: String
            let task: Changed
        }
        struct Membership: Decodable {
            let workspaceSlug: String
            let projectKey: String
        }
        guard isLive else { return }
        switch event.name {
        case "task:updated":
            guard let updated = try? event.argument(Updated.self), updated.workspaceSlug == workspaceSlug else { return }
            if lists[updated.task.projectKey] != nil { readList(updated.task.projectKey) }
            for route in shownRoutes where route.taskKey == updated.task.key { readCard(route) }
        case "project:added", "project:removed":
            guard let changed = try? event.argument(Membership.self), changed.workspaceSlug == workspaceSlug else { return }
            let project = changed.projectKey
            // Out of the project: its tasks show again only if the server still hands them out.
            if event.name == "project:removed" { return askAnew(project) }
            read(project)
        default:
            break
        }
    }

    private func read(_ projectKey: String) {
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
        do {
            let answer = try await client.taskList(path: .init(slug: workspaceSlug, key: projectKey)).ok.body.json
            guard isSame(projectKey, epoch) else { return askAgain(projectKey) }
            // The answer says which tasks there are; what is known newer than it stays as it is.
            let own = cards.compactMap { $0.key.hasPrefix("\(projectKey)-") ? $0.value.item : nil }
            let known = Dictionary(
                ((lists[projectKey]?.items ?? []) + own).map { ($0.id, $0) },
                uniquingKeysWith: { $0.version >= $1.version ? $0 : $1 })
            let items = answer.map(TaskItem.init).map { item in
                known[item.id].flatMap { $0.version > item.version ? $0 : nil } ?? item
            }
            lists[projectKey] = ProjectList(items: items)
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
        do {
            let answer = try await client.taskGetByKey(
                path: .init(slug: workspaceSlug, key: route.projectKey, taskKey: route.taskKey)
            ).ok.body.json
            guard isSame(route.projectKey, epoch) else { return }
            // It can be older than the answer to a save that went out after it was asked.
            let read = TaskItem(answer)
            let item = cards[route.taskKey]?.item.flatMap { $0.version > read.version ? $0 : nil } ?? read
            let source = answer.sourceMessage.map {
                TaskSource(
                    channelID: $0.channelId, messageID: $0.messageId, readable: $0.channelReadable,
                    deleted: $0.deleted, authorName: $0.authorName, preview: $0.preview)
            }
            if let source, channelLosses[source.channelID.lowercased(), default: 0] > losses {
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
            case .taskGone:
                refuseEdits { $0 == route.taskKey }
                cards[route.taskKey] = Card(failure: .taskGone)
                lists[route.projectKey]?.items?.removeAll { $0.key == route.taskKey }
            case let failure where failure.isLoss:
                cards[route.taskKey] = Card(failure: failure)
                drop(route.projectKey, failure: failure)
            // A refusal stands until a read succeeds: a failed retry says nothing against it.
            case let failure where cards[route.taskKey]?.failure?.isLoss != true:
                cards[route.taskKey]?.failure = failure
            default:
                break
            }
        }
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
        refuseEdits { $0.hasPrefix("\(projectKey)-") }
        columns[projectKey] = nil
        people[projectKey] = nil
        if lists[projectKey] != nil { lists[projectKey] = ProjectList(failure: failure) }
        for key in cards.keys where key.hasPrefix("\(projectKey)-") { cards[key] = Card(failure: failure) }
        // A project that is gone leaves the picker with the next list of projects.
        if failure == .projectGone, let directory { Task { await directory.reload() } }
    }

    /// A task the server has just made, put into its list, which is by number.
    func add(_ item: TaskItem, to projectKey: String) {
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
/// The POST has no idempotency key, so it is sent once per press. Without a clear answer the list is
/// read and searched for the task; when it is not there the sheet says that it may exist.
@MainActor
@Observable
public final class NewTask: Identifiable {
    /// `TASK_TITLE_MAX_LENGTH` and `TASK_DESCRIPTION_MAX_LENGTH` in packages/contracts, which count
    /// UTF-16 units.
    public nonisolated static let titleMax = 80
    public nonisolated static let descriptionMax = 1000
    /// The longest the sheet is held by the POST.
    private static let deadline: Duration = .seconds(30)

    public enum Failure: Equatable, Sendable {
        case titleRequired
        case titleTooLong
        case descriptionTooLong
        case forbidden
        case projectGone
        case refused
        case offline
        case mayHaveBeenCreated
    }

    public var title = ""
    public var details = ""
    public private(set) var submitting = false
    public private(set) var failure: Failure?
    public let projectKey: String

    private let store: TaskStore
    private let currentUserID: () -> String?
    private let clock: any PauseClock
    private var closed = false
    /// An earlier press has no say once there is a later one.
    private var presses = 0

    public init(
        store: TaskStore, projectKey: String, currentUserID: @escaping () -> String?,
        clock: any PauseClock = SystemPauseClock()
    ) {
        self.clock = clock
        self.store = store
        self.projectKey = projectKey.uppercased()
        self.currentUserID = currentUserID
    }

    /// The sheet went away: a late answer opens nothing.
    public func close() { closed = true }

    /// True when the sheet has nothing left to do: the task exists, was opened, and the form holds
    /// nothing else.
    public func submit(opening navigation: AppNavigation) async -> Bool {
        guard store.isLive, !submitting else { return false }
        let title = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let details = details.trimmingCharacters(in: .whitespacesAndNewlines)
        if title.isEmpty {
            failure = .titleRequired
        } else if title.utf16.count > Self.titleMax {
            failure = .titleTooLong
        } else if details.utf16.count > Self.descriptionMax {
            failure = .descriptionTooLong
        } else {
            failure = nil
        }
        guard failure == nil else { return false }
        // Without the list a task made by this press cannot be told from an older one.
        guard let rows = store.lists[projectKey]?.items else {
            failure = store.lists[projectKey]?.failure == .forbidden ? .forbidden : .refused
            return false
        }
        let highest = rows.map(\.number).max() ?? 0
        let epoch = store.epoch(of: projectKey)
        let moves = navigation.moves
        presses += 1
        let press = presses
        submitting = true
        // Once let go, `submitting` may be of the next press.
        defer { if press == presses { submitting = false } }
        let made: TaskItem
        do {
            made = try await create(title: title, details: details)
            guard store.isLive else { return false }
            // The project was lost meanwhile: nothing of it is stored or opened.
            guard store.epoch(of: projectKey) == epoch else { return holdsOnly(title: title, details: details) }
            store.add(made, to: projectKey)
        } catch {
            guard store.isLive else { return false }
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
            submitting = false
            await store.readList(projectKey).value
            guard store.isLive, press == presses else { return false }
            let me = currentUserID()?.lowercased()
            let found = store.lists[projectKey]?.items?.first {
                $0.number > highest && $0.authorID.lowercased() == me && $0.title == title && $0.description == details
            }
            guard let found else { return false }
            made = found
        }
        guard holdsOnly(title: title, details: details) else { return false }
        if !closed, navigation.moves == moves {
            navigation.open(task: TaskRoute(projectKey: projectKey, taskKey: made.key))
        }
        return true
    }

    /// The form can be typed in while a task is made and looked for. What was typed since is not in that
    /// task: the sheet stays with it, says that a task may exist, and nothing is opened.
    private func holdsOnly(title sentTitle: String, details sentDetails: String) -> Bool {
        if closed
            || (title.trimmingCharacters(in: .whitespacesAndNewlines) == sentTitle
                && details.trimmingCharacters(in: .whitespacesAndNewlines) == sentDetails)
        {
            return true
        }
        failure = .mayHaveBeenCreated
        return false
    }

    /// Sent once, and given up after `deadline`: without an answer the task may exist. The request is not
    /// waited for, as a group's in `NewConversation`: cancelled, it is not sent again after a token refresh.
    private func create(title: String, details: String) async throws -> TaskItem {
        let (client, slug, key, clock) = (store.client, store.workspaceSlug, projectKey, clock)
        let end = clock.now + Self.deadline
        let post = Task {
            TaskItem(
                try await client.taskCreate(
                    path: .init(slug: slug, key: key), body: .json(.init(description: details, title: title))
                ).created.body.json)
        }
        let timer = Task { await clock.pause(until: end) }
        defer {
            post.cancel()
            timer.cancel()
        }
        // The first of the two; the other one's word is dropped.
        let (answers, answer) = AsyncStream<Result<TaskItem, any Error>>.makeStream()
        Task { answer.yield(await post.result) }
        Task {
            await timer.value
            answer.yield(.failure(URLError(.timedOut)))
        }
        for await first in answers { return try first.get() }
        throw URLError(.timedOut)
    }
}

extension ChannelDirectory {
    /// The seq of a message the app already holds. A task names its source message by id only, and no
    /// route finds one by id, so the channel opens around it only then.
    public func loadedSeq(of messageID: String, in channelID: String) -> Int64? {
        keptFeed(channelID)?.messages.first { $0.id.caseInsensitiveCompare(messageID) == .orderedSame }?.seq
    }
}
