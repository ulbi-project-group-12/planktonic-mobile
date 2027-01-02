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
    /// The workspace of the task or list was refused to any request (`TaskStore.isRefused`).
    case workspaceGone
    case offline
    case unavailable

    init(_ error: any Error) {
        guard let api = error.apiError else {
            self = error.isOffline ? .offline : .unavailable
            return
        }
        switch (api.status, api.code) {
        // Of the account: it says nothing of the project.
        case (403, _) where error.isOfAccount: self = .unavailable
        case (403, _): self = .forbidden
        case (404, "task.not_found"?): self = .taskGone
        case (404, _): self = .projectGone
        default: self = .unavailable
        }
    }

    /// The server took it from the reader: nothing of it is shown until a read succeeds.
    public var isLoss: Bool { self == .forbidden || self == .projectGone || self == .taskGone || self == .workspaceGone }

    /// Whether a loss that an answer about [route] told of is one of the task [key] too.
    func takes(_ key: String, with route: TaskRoute) -> Bool {
        self == .taskGone ? key == route.taskKey : key.hasPrefix("\(route.projectKey)-")
    }
}

extension Error {
    /// A 403 that is about the account, not about what was asked for, as in `MessageFeed.closesChannel`.
    var isOfAccount: Bool {
        guard let api = apiError, api.status == 403, let code = api.code else { return false }
        return ["auth.", "impersonation.", "platform."].contains(where: code.hasPrefix)
    }
}

/// The tasks of one workspace for one sign-in, in memory only (UL-634): a list for each project that
/// was opened and a card for each task.
///
/// Reads of one list or card never overlap: one is out and at most one more waits. An answer is stored
/// only while the sign-in and the workspace are the ones it was asked in, and only when its project was
/// not lost since it was asked.
///
/// A refusal of the workspace or of a project can come from any request (UL-1092). It closes what is here of
/// it at once, and what is open is read again, once: a stray one takes nothing for longer than that read. One
/// asked before an answer that let the reader in closes nothing by itself: the same reads tell.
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

        var project: String {
            switch self {
            case .list(let project), .columns(let project), .people(let project): project
            case .card(let route): route.projectKey
            }
        }
    }

    public let workspaceSlug: String
    /// By project key.
    public private(set) var lists: [String: ProjectList] = [:]
    /// By task key, which is unique in a workspace.
    public private(set) var cards: [String: Card] = [:]
    /// What the card's pickers offer, by project key.
    public private(set) var columns: [String: TaskChoices<TaskColumn>] = [:]
    public private(set) var people: [String: TaskChoices<TaskPerson>] = [:]
    /// The server refused the workspace to some request, and nothing asked later has let the reader in.
    public var isRefused: Bool { unsaved.workspace.closure != nil }
    /// The saves that run or failed, and what is typed (`TaskEditing.swift`). It was there before this
    /// store and stays after it.
    let unsaved: UnsavedTasks
    /// "My work" (UL-660), made and retired with this store.
    public let myWork: MyWorkStore

    @ObservationIgnored private weak var directory: ChannelDirectory?
    @ObservationIgnored private let ticket: ChannelDirectory.RequestTicket
    /// The cards on screen, by the view that shows them.
    @ObservationIgnored private var shown: [UUID: (window: UUID, route: TaskRoute)] = [:]
    /// Grows when a project is lost: what was asked before says nothing about it any more.
    @ObservationIgnored private var epochs: [String: Int] = [:]
    /// The same for all of them: how often the workspace was refused.
    @ObservationIgnored private var refusals = 0
    /// When the newest question was asked whose answer let the reader into each project, by its own reads.
    @ObservationIgnored private var readAt: [String: Int] = [:]
    /// The same for its list alone.
    @ObservationIgnored private(set) var listReadAt: [String: Int] = [:]
    /// The projects the reader is in by the newest lists, and when those were asked for.
    @ObservationIgnored private var listing: (joined: Set<String>, askedAt: Int) = ([], 0)
    /// Read again by themselves after a refusal: not once more, until `begin`.
    @ObservationIgnored private var rechecked: Set<String> = []
    /// Found gone, and the lists were asked for it: not once more, until `begin`.
    @ObservationIgnored private var askedLists: Set<String> = []
    /// How often each read was refused the workspace while the reader was in it for all others, since `begin`. Twice, and it
    /// is not started by itself: the others would let the reader in and have it asked for again without end.
    @ObservationIgnored private var refusedReads: [Read: Int] = [:]
    /// The projects that were refused, also by a late word (`doubt`), and when that was heard. A later answer that lets the reader in ends it.
    @ObservationIgnored private var doubted: [String: Int] = [:]
    /// The lists that `askLists` waits for.
    @ObservationIgnored private var ownLists = 0
    @ObservationIgnored private var returns: [String: Int] = [:]
    @ObservationIgnored private var reading: [Read: Task<Void, Never>] = [:]
    /// The last one started of each: another one in its place ends it.
    @ObservationIgnored private var turns: [Read: Int] = [:]
    /// By project key, for `lists`.
    @ObservationIgnored private var unconfirmed: [String: UnconfirmedRows] = [:]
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
        myWork = MyWorkStore(directory: directory, ticket: ticket)
        unsaved.store = self
        myWork.onRefused = { [weak directory, weak self] askedAt in
            // Of an earlier visit: the one on screen has yet to hear it.
            directory?.workspaceRefused(to: ticket, askedAt: askedAt, by: self?.isLive == true ? .myWork : .other)
        }
        myWork.onLetIn = { [weak self] askedAt in self?.letIn(askedAt: askedAt) }
    }

    /// Signed out, or another workspace. What is not saved is the directory's to keep or to drop.
    func retire() {
        retired = true
        myWork.retire()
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
    /// For tests. The lists it asked the directory for are its own too.
    var isReading: Bool { !reading.isEmpty || ownLists > 0 }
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

    /// Why nothing of the card shows, or what its last read met.
    public func failure(_ route: TaskRoute) -> TaskFailure? {
        isRefused ? .workspaceGone : cards[route.taskKey]?.failure
    }

    /// Why nothing may be sent to the project now. Nil: the reader is in it, for all that is known.
    func block(of projectKey: String) -> TaskFailure? { unsaved.block(of: projectKey) }

    // MARK: what the directory says is gone

    /// The lists of the workspace, asked for at [askedAt], have come, the last of them at [answeredAt]. [joined]: the
    /// projects the reader is in. Only members read tasks, so another one is as good as gone, also if a workspace admin
    /// sees it. [channels]: all there are. [lost]: those (lowercased ids) that the lists before had.
    func listed(
        projects: Set<String>, joined: Set<String>, channels: Set<String>, lost: Set<String>, askedAt: Int, answeredAt: Int
    ) {
        dropSources(of: lost)
        let (before, isFirst) = (listing.joined, listing.askedAt == 0)
        listing = (joined, askedAt)
        // Those asked for here are a part of the round that asked for them, or it could go on without end.
        if ownLists == 0 { begin() }
        // Also one of which nothing is here: a new task can be meant for it.
        for project in held().union(before).subtracting(joined) where readAt[project, default: 0] < answeredAt {
            askAnew(project, reason: projects.contains(project) ? .forbidden : .projectGone, byLists: true)
        }
        let back = unsaved.closed.filter { joined.contains($0.key) && $0.value.heardAt < askedAt }.keys
        // Of the first lists nothing is new.
        let bringsProjects = !back.isEmpty || !isFirst && !joined.isSubset(of: before)
        for project in back { _ = unsaved.open(project) }
        let cleared = doubted.filter { joined.contains($0.key) && $0.value < askedAt }.keys
        for project in cleared { doubted[project] = nil }
        // Also what is empty because its read failed for a reason of its own.
        if !letIn(askedAt: askedAt) { for project in joined where unsaved.closed[project] == nil { readMissing(of: project) } }
        myWork.listed(projects: joined, channels: channels, askedAt: askedAt, answeredAt: answeredAt)
        guard bringsProjects || !cleared.isEmpty else { return }
        myWork.projectBack(afterDoubt: !bringsProjects)
        readMyWork(after: Set(back).union(cleared))
    }

    /// The server refused the workspace to a request asked for at [askedAt]: to the lists, or to any other read of it.
    func workspaceRefused(askedAt: Int) {
        guard isLive else { return }
        workspaceRefused(unsaved.workspace.refuse(askedAt: askedAt), askedAt: askedAt)
    }

    /// The same, already judged. "My work" has closed itself when it was the one that heard it.
    func workspaceRefused(_ word: WorkspaceAccess.Word, askedAt: Int, byMyWork: Bool = false) {
        guard isLive else { return }
        close(word)
        if !byMyWork { myWork.listsRefused(askedAt: askedAt) }
    }

    /// Nothing of the workspace shows until a read that is asked for from now on succeeds.
    private func close(_ word: WorkspaceAccess.Word) {
        guard case .new(let wasRefused) = word else {
            // The reader was let in later. What is shown stays, unless the reads say otherwise.
            if case .outdated = word, !isRefused { readOpen() }
            return
        }
        refusals += 1
        refuseEdits { _ in true }
        lists = lists.mapValues { _ in ProjectList() }
        cards = cards.mapValues { _ in Card() }
        (columns, people) = ([:], [:])
        unsaved.ledger.refuse(rereads: !wasRefused)
        if wasRefused {
            // They were asked before this refusal and tell nothing now.
            wanted.formUnion(reading.keys)
        } else {
            readOpen()
        }
    }

    /// An answer to a question asked at [askedAt] let the reader into the workspace. True when it was refused before:
    /// what is open is read then, as a read since may have failed for a reason of its own.
    @discardableResult
    private func letIn(askedAt: Int) -> Bool {
        guard unsaved.workspace.letIn(askedAt: askedAt) else { return false }
        unsaved.ledger.rereadRefused()
        for project in Set(lists.keys).union(shownRoutes.map(\.projectKey)) { readMissing(of: project) }
        return true
    }

    /// Everything opened so far.
    private func readOpen() {
        for key in lists.keys { askList(key) }
        for route in shownRoutes { askCard(route) }
    }

    /// What is open of the project and has nothing to show. A read that is out answers for itself.
    private func readMissing(of projectKey: String) {
        if let list = lists[projectKey], list.items == nil, reading[.list(projectKey)] == nil { askList(projectKey) }
        for route in shownRoutes where route.projectKey == projectKey {
            guard let card = cards[route.taskKey], card.item == nil, card.failure != .taskGone else { continue }
            if reading[.card(route)] == nil { askCard(route) }
        }
    }

    /// "Try again" of the refused workspace, or its screen appeared: some read has to tell. [projectKey]: the one the
    /// screen would show.
    public func reopen(_ projectKey: String?) {
        guard isLive, isRefused, reading.isEmpty else { return }
        if let projectKey, lists[projectKey] == nil { lists[projectKey] = ProjectList() }
        begin()
        readOpen()
    }

    /// The server refused the project to a request asked for at [askedAt] that was no read of a list or a card. Who may
    /// read tasks may also do all the rest there, so it is of the project. [listsFollow]: the caller reads the lists.
    func projectRefused(_ projectKey: String, _ failure: TaskFailure, askedAt: Int, listsFollow: Bool = false) {
        guard isLive else { return }
        if isOutdated(projectKey, askedAt: askedAt) { return readDoubted(projectKey, askedAt: askedAt) }
        askAnew(projectKey, reason: failure, askedAt: askedAt)
        rechecked.insert(projectKey)
        // Nothing is open of it: a read has to tell all the same.
        if reading[.list(projectKey)] == nil, !shownRoutes.contains(where: { $0.projectKey == projectKey }) {
            _ = start(.list(projectKey))
        }
        readMyWork(after: projectKey)
        if listsFollow { askedLists.insert(projectKey) } else if failure == .projectGone { askLists(for: projectKey) }
    }

    /// The refusal of a read or a save whose answer is not used, as the workspace was refused, or the project lost, after it was
    /// asked for. It still says that the reader is out of the project, unless something asked later let them in. The
    /// project can be open all the same, when only the task was lost. Of a read of an earlier visit the store on screen
    /// hears it: it has asked for everything later, so nothing closes.
    func refusedLate(_ projectKey: String, _ failure: TaskFailure, askedAt: Int) {
        guard failure.isLoss, failure != .taskGone else { return }
        guard isLive else {
            directory?.projectLost(projectKey, ticket, askedAt: askedAt)
            unsaved.store?.readDoubted(projectKey, askedAt: askedAt)
            return
        }
        guard isOutdated(projectKey, askedAt: askedAt) || block(of: projectKey) != nil else {
            return projectRefused(projectKey, failure, askedAt: askedAt)
        }
        doubt(projectKey, askedAt: askedAt)
        guard !isOutdated(projectKey, askedAt: askedAt) else { return }
        guard unsaved.shut(projectKey, reason: failure, askedAt: askedAt) else { return }
        // A read that is out was asked before this was heard: it does not take it back. The card asks for the pickers anew.
        epochs[projectKey, default: 0] += 1
        columns[projectKey] = refusedAgain(columns[projectKey], projectKey)
        people[projectKey] = refusedAgain(people[projectKey], projectKey)
    }

    /// A refusal of the project was heard that does not close it here, as something asked later let the reader in, or is
    /// closed already. Of two answers nobody knows which one the server gave last: "My work", which may be all there is of
    /// the project, shows its rows again from a later answer only (UL-1111). The caller has started the project's reads.
    func doubt(_ projectKey: String, askedAt: Int) {
        guard isLive else { return }
        doubted[projectKey] = SavedOrder.next()
        myWork.projectLost(projectKey, rereads: false, askedAt: askedAt)
        readMyWork(after: projectKey)
    }

    /// The same, and what is open of the project is read again, unless it is closed already.
    private func readDoubted(_ projectKey: String, askedAt: Int) {
        guard isLive else { return }
        if unsaved.closed[projectKey] == nil { read(projectKey) }
        doubt(projectKey, askedAt: askedAt)
    }

    /// True when the server refused the whole workspace to a request about a part of it: that closes all of it, also if
    /// the request was of an earlier visit.
    func isOfWorkspace(_ error: any Error, askedAt: Int) -> Bool {
        guard ChannelDirectory.namesWorkspace(error) else { return false }
        directory?.workspaceRefused(to: ticket, askedAt: askedAt)
        return true
    }

    /// The same of a read of this store. Of a workspace that is known to be refused it has told what it can, and ends: each
    /// such word has the other reads asked again, and they would go round.
    private func isOfWorkspace(_ error: any Error, askedAt: Int, by read: Read) -> Bool {
        guard ChannelDirectory.namesWorkspace(error) else { return false }
        let wasRefused = isRefused
        // Before it is told: that starts the reads.
        if !wasRefused { refusedReads[read, default: 0] += 1 }
        _ = isOfWorkspace(error, askedAt: askedAt)
        if wasRefused { wanted.remove(read) }
        return true
    }

    /// Whether the reader was let into the project by an answer to a question asked after [askedAt].
    func isOutdated(_ projectKey: String, askedAt: Int) -> Bool {
        askedAt < max(readAt[projectKey, default: 0], listing.joined.contains(projectKey) ? listing.askedAt : 0)
    }

    /// A read of the project's own, asked at [askedAt], succeeded.
    private func letIn(to projectKey: String, askedAt: Int) {
        readAt[projectKey] = max(readAt[projectKey, default: 0], askedAt)
        let wasClosed = unsaved.open(projectKey)
        if !letIn(askedAt: askedAt), wasClosed { readMissing(of: projectKey) }
        let wasDoubted = doubted[projectKey].map { $0 < askedAt } == true
        if wasDoubted { doubted[projectKey] = nil }
        guard wasClosed || wasDoubted else { return }
        // Not now: another read of the project may be out, and refuse it again.
        myWork.projectBack(afterDoubt: !wasClosed)
        readMyWork(after: projectKey)
    }

    /// The reader lost these channels (lowercased ids), by an event or by leaving them.
    func channelsLost(_ channels: Set<String>) {
        myWork.channelsLost(channels)
        dropSources(of: channels)
    }

    private func dropSources(of channels: Set<String>) {
        guard !channels.isEmpty else { return }
        lossCount += 1
        for channel in channels { channelLosses[channel] = lossCount }
        for (key, card) in cards where card.source?.channelID.map({ channels.contains($0.lowercased()) }) == true {
            cards[key]?.source = nil
            for route in shownRoutes where route.taskKey == key { askCard(route) }
        }
    }

    /// The projects of which something is kept or asked. Of one that the lists lack it goes, and the server is asked
    /// again: the event of the removal may have been missed.
    private func held() -> Set<String> {
        var held = Set(lists.filter { $0.value.items != nil }.keys)
        held.formUnion(columns.filter { $0.value.items != nil }.keys)
        held.formUnion(people.filter { $0.value.items != nil }.keys)
        for (key, card) in cards where card.item != nil {
            held.insert(String(key.prefix { $0 != "-" }))
        }
        // Kept from an earlier visit to the workspace, and not read since.
        for key in edits.keys { held.insert(String(key.prefix { $0 != "-" })) }
        held.formUnion(unsaved.createsIn)
        held.formUnion(unsaved.ledger.shownProjects)
        for read in reading.keys { held.insert(read.project) }
        return held
    }

    // MARK: reads

    /// The reader, an event or lists from elsewhere ask of the project, or of all of them: what is refused from now on
    /// has one more round of reads that start by themselves.
    private func begin(_ projectKey: String? = nil) {
        guard let projectKey else { return (rechecked, askedLists, refusedReads) = ([], [], [:]) }
        refusedReads = refusedReads.filter { $0.key.project != projectKey }
        rechecked.remove(projectKey)
        askedLists.remove(projectKey)
    }

    /// Reads a project's list. The returned task ends when an answer that began after this call is in.
    @discardableResult
    public func readList(_ projectKey: String) -> Task<Void, Never> {
        begin(projectKey.uppercased())
        return askList(projectKey)
    }

    @discardableResult
    private func askList(_ projectKey: String) -> Task<Void, Never> {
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
        begin(route.projectKey)
        return askCard(route)
    }

    @discardableResult
    func askCard(_ route: TaskRoute) -> Task<Void, Never> {
        if isLive {
            var card = cards[route.taskKey] ?? Card()
            if card.failure?.isLoss == false { card.failure = nil }
            cards[route.taskKey] = card
        }
        return start(.card(route))
    }

    /// Reads a task that the server has just named to the reader: an earlier refusal says nothing now.
    func readNamed(_ route: TaskRoute) -> Task<Void, Never> {
        if isLive, cards[route.taskKey]?.failure?.isLoss == true { cards[route.taskKey] = nil }
        return readCard(route)
    }

    /// A card opens: the task, and what its pickers offer.
    public func open(_ route: TaskRoute) {
        readCard(route)
        readColumns(route.projectKey)
        readPeople(route.projectKey)
    }

    @discardableResult
    public func readColumns(_ projectKey: String) -> Task<Void, Never> {
        begin(projectKey)
        return askColumns(projectKey)
    }

    @discardableResult
    func askColumns(_ projectKey: String) -> Task<Void, Never> {
        if isLive { columns[projectKey, default: TaskChoices()].failure = nil }
        return start(.columns(projectKey))
    }

    @discardableResult
    public func readPeople(_ projectKey: String) -> Task<Void, Never> {
        begin(projectKey)
        return askPeople(projectKey)
    }

    @discardableResult
    func askPeople(_ projectKey: String) -> Task<Void, Never> {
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

    /// The socket is connected, and what was missed is unknown. The rows of the lists may name what was lost since
    /// (`UnconfirmedRows`), and a read of them from before may never end: another one takes its place.
    func connected() {
        guard isLive, let directory else { return }
        begin()
        myWork.connected()
        for key in lists.keys {
            _ = unconfirmed[key, default: UnconfirmedRows()].connected(
                hasRows: lists[key]?.items != nil, on: directory.pauses
            ) { [weak self] in self?.takeOutRows(of: key) }
            if let old = reading.removeValue(forKey: .list(key)) {
                old.cancel()
                wanted.remove(.list(key))
            }
        }
        readOpen()
    }

    /// No read has confirmed the rows. One that is out brings them back: it has not failed.
    private func takeOutRows(of projectKey: String, _ failure: TaskFailure? = nil) {
        unconfirmed[projectKey]?.settle()
        guard lists[projectKey]?.items != nil else { return }
        // An open card can have nothing but its row, and the reader may be writing in it.
        for route in shownRoutes where route.projectKey == projectKey {
            if let item = server(route) { cards[route.taskKey, default: Card()].item = item }
        }
        lists[projectKey] = ProjectList(failure: failure)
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
            myWork.changed()
        case "project:added", "project:removed":
            guard let changed = try? event.argument(Membership.self), changed.workspaceSlug == workspaceSlug else { return }
            let project = changed.projectKey
            begin(project)
            // Out of the project: its tasks show again only if the server still hands them out.
            if event.name == "project:removed" {
                askAnew(project)
                return readMyWork(after: project)
            }
            returns[project, default: 0] += 1
            unsaved.ledger.regained()
            read(project)
            myWork.projectBack(afterDoubt: false)
            readMyWork(after: project)
        default:
            break
        }
    }

    func read(_ projectKey: String) {
        if lists[projectKey] != nil { askList(projectKey) }
        for route in shownRoutes where route.projectKey == projectKey { askCard(route) }
    }

    /// The caller calls `readMyWork`. Not so [byLists]: "My work" hears of them itself, with when they came.
    private func askAnew(
        _ projectKey: String, reason: TaskFailure = .projectGone, askedAt: Int = SavedOrder.next(), byLists: Bool = false
    ) {
        if !byLists {
            // Lists asked before this was heard may open the project again.
            doubted[projectKey] = SavedOrder.next()
            myWork.projectLost(projectKey, rereads: false, askedAt: askedAt)
        }
        drop(projectKey, failure: nil, reason: reason, askedAt: askedAt)
        read(projectKey)
    }

    /// The project's own reads may refuse it once more: "My work" is asked after them, or it would be asked twice.
    private func readMyWork(after projectKey: String) { readMyWork(after: [projectKey]) }

    private func readMyWork(after projects: Set<String>) {
        let reads = projects.flatMap(reads)
        guard !reads.isEmpty else { return myWork.readDue() }
        myWork.holdCut()
        Task { [weak self] in
            for read in reads { await read.value }
            self?.myWork.endHold()
        }
    }

    /// The reads of its list and its cards that are out.
    private func reads(of projectKey: String) -> [Task<Void, Never>] {
        reading.compactMap { read, task in
            switch read {
            case .list(projectKey): task
            case .card(let route) where route.projectKey == projectKey: task
            default: nil
            }
        }
    }

    /// A project that is gone leaves the picker with the next list of projects. Once: the lists can go on naming it, and
    /// without it they make what is still held of it be read again.
    private func askLists(for projectKey: String) {
        guard let directory, askedLists.insert(projectKey).inserted else { return }
        ownLists += 1
        Task {
            await directory.reload()
            ownLists -= 1
        }
    }

    private func start(_ read: Read) -> Task<Void, Never> {
        guard refusedReads[read, default: 0] < 2 else {
            giveUp(read)
            return Task {}
        }
        if let task = reading[read] {
            wanted.insert(read)
            return task
        }
        let turn = SavedOrder.next()
        turns[read] = turn
        let task = Task { [weak self] in
            // It may have been replaced before it began.
            while let self, self.turns[read] == turn {
                self.wanted.remove(read)
                await self.perform(read)
                guard self.turns[read] == turn, self.wanted.contains(read) else { break }
            }
            // Whoever waits here waits for the read in its place.
            guard self?.turns[read] == turn else { return await self?.reading[read]?.value ?? () }
            self?.reading[read] = nil
        }
        reading[read] = task
        return task
    }

    /// What it would bring is not loading any more: the screen offers to try again.
    private func giveUp(_ read: Read) {
        switch read {
        case .list(let project):
            if lists[project]?.failure == nil { lists[project]?.failure = .unavailable }
        case .card(let route):
            if cards[route.taskKey]?.failure == nil { cards[route.taskKey]?.failure = .unavailable }
        case .columns(let project): columns[project, default: TaskChoices()].failure = .unavailable
        case .people(let project): people[project, default: TaskChoices()].failure = .unavailable
        }
    }

    private func perform(_ read: Read) async {
        switch read {
        case .list(let projectKey): await performList(projectKey)
        case .card(let route): await performCard(route)
        case .columns(let projectKey):
            await performChoices(projectKey, \.columns, by: read) {
                try await $0.boardColumnList(path: .init(slug: $1, key: projectKey)).ok.body.json
                    .map { TaskColumn(id: $0.id, name: $0.name, category: $0.category) }
            }
        case .people(let projectKey):
            await performChoices(projectKey, \.people, by: read) {
                try await $0.taskListAssignees(path: .init(slug: $1, key: projectKey)).ok.body.json
                    .map { TaskPerson(id: $0.id, name: $0.name) }
            }
        }
    }

    private func isSame(_ projectKey: String, _ epoch: Int) -> Bool { isLive && self.epoch(of: projectKey) == epoch }

    /// Both only grow, so it is the same only when neither did.
    func epoch(of projectKey: String) -> Int { epochs[projectKey, default: 0] + refusals }

    /// How often the reader was let into the project.
    func returns(to projectKey: String) -> Int { returns[projectKey] ?? 0 }

    /// What was lost so far, to tell later whether an answer is older than a loss.
    func losses(of projectKey: String) -> (epoch: Int, count: Int) { (epoch(of: projectKey), lossCount) }

    /// Whether the task or its project was lost after [losses].
    func isLost(_ route: TaskRoute, since losses: (epoch: Int, count: Int)) -> Bool {
        epoch(of: route.projectKey) != losses.epoch || taskLosses[route.taskKey, default: 0] > losses.count
    }

    private func performList(_ projectKey: String) async {
        guard isLive else { return }
        let epoch = epoch(of: projectKey)
        let losses = lossCount
        let asked = unsaved.ledger.tick()
        let askedAt = SavedOrder.next()
        defer { unsaved.ledger.settle() }
        do {
            let answer = try await client.taskList(path: .init(slug: workspaceSlug, key: projectKey)).ok.body.json
            // Another read is in its place.
            guard isConfirmed(projectKey, by: askedAt) else { return }
            guard isSame(projectKey, epoch) else { return askAgain(projectKey) }
            // The answer says which tasks there are; what is known newer than it stays as it is.
            let listed = answer.map { TaskItem($0) }.filter { taskLosses[$0.key, default: 0] <= losses }
            lists[projectKey] = ProjectList(items: listed.map { unsaved.newest($0, asked: asked) })
            unconfirmed[projectKey]?.settle()
            // A task was lost after the question: whether it is back is for a later answer to say.
            if listed.count < answer.count { wanted.insert(.list(projectKey)) }
            for key in edits.keys where key.hasPrefix("\(projectKey)-") { settle(key, in: projectKey) }
            forgetRefusals(projectKey)
            listReadAt[projectKey] = askedAt
            letIn(to: projectKey, askedAt: askedAt)
        } catch {
            if isOfWorkspace(error, askedAt: askedAt, by: .list(projectKey)) { return }
            guard isConfirmed(projectKey, by: askedAt) else {
                return refusedLate(projectKey, TaskFailure(error), askedAt: askedAt)
            }
            guard isSame(projectKey, epoch) else {
                refusedLate(projectKey, TaskFailure(error), askedAt: askedAt)
                return askAgain(projectKey)
            }
            let failure = TaskFailure(error)
            if failure.isLoss {
                // The card was read later than this was asked.
                if isOutdated(projectKey, askedAt: askedAt) {
                    wanted.insert(.list(projectKey))
                    doubt(projectKey, askedAt: askedAt)
                } else {
                    drop(projectKey, failure: failure, askedAt: askedAt)
                }
            } else if lists[projectKey]?.failure?.isLoss != true {
                lists[projectKey]?.failure = failure
                if unconfirmed[projectKey, default: UnconfirmedRows()].failed(isConnected: directory?.isOffline == false) {
                    takeOutRows(of: projectKey, failure)
                }
            }
        }
    }

    private func isConfirmed(_ projectKey: String, by askedAt: Int) -> Bool {
        unconfirmed[projectKey]?.isConfirmed(by: askedAt) ?? true
    }

    /// A list answer was dropped because its project was lost meanwhile: the list is read once more, as
    /// the loss may be older than the membership now. Not so for a card, or the two could drop each
    /// other's answers without end.
    private func askAgain(_ projectKey: String) {
        if isLive, lists[projectKey] != nil { wanted.insert(.list(projectKey)) }
    }

    /// The same of a card that shows nothing, not even a reason: nobody else would ask.
    private func askAgain(_ route: TaskRoute) {
        guard isLive, isShown(route), let card = cards[route.taskKey], card.item == nil, card.failure == nil else { return }
        wanted.insert(.card(route))
    }

    /// The project can be read: what its cards were refused before says nothing now. The shown ones are
    /// read again.
    private func forgetRefusals(_ projectKey: String) {
        for (key, card) in cards
        where key.hasPrefix("\(projectKey)-") && (card.failure == .forbidden || card.failure == .projectGone) {
            cards[key] = Card()
            for route in shownRoutes where route.taskKey == key { askCard(route) }
        }
    }

    private func performCard(_ route: TaskRoute) async {
        guard isLive else { return }
        let epoch = epoch(of: route.projectKey)
        let losses = lossCount
        let asked = unsaved.ledger.tick()
        let askedAt = SavedOrder.next()
        defer { unsaved.ledger.settle() }
        do {
            let answer = try await client.taskGetByKey(
                path: .init(slug: workspaceSlug, key: route.projectKey, taskKey: route.taskKey)
            ).ok.body.json
            guard isSame(route.projectKey, epoch) else { return askAgain(route) }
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
            letIn(to: route.projectKey, askedAt: askedAt)
            if isShown(route) { readMissingChoices(route.projectKey) }
        } catch {
            if isOfWorkspace(error, askedAt: askedAt, by: .card(route)) { return }
            guard isSame(route.projectKey, epoch) else {
                let failure = TaskFailure(error)
                refusedLate(route.projectKey, failure, askedAt: askedAt)
                // Asked again after a refusal, the card and the list would drop each other's answers without end.
                // Not so when the project was let in since: this is the older news.
                guard failure.isLoss, failure != .taskGone, !isOutdated(route.projectKey, askedAt: askedAt) else {
                    return askAgain(route)
                }
                if cards[route.taskKey]?.item == nil, cards[route.taskKey]?.failure == nil { cards[route.taskKey]?.failure = failure }
                return
            }
            switch TaskFailure(error) {
            case let failure where failure.isLoss && failure != .taskGone && isOutdated(route.projectKey, askedAt: askedAt):
                wanted.insert(.card(route))
                doubt(route.projectKey, askedAt: askedAt)
            case let failure where failure.isLoss:
                let hadRows = lists[route.projectKey]?.items != nil
                takeAway(route, failure, askedAt: askedAt)
                // The rows went by the word of another read: their own tells, once.
                if failure != .taskGone, hadRows, rechecked.insert(route.projectKey).inserted { askList(route.projectKey) }
            // A refusal stands until a read succeeds: a failed retry says nothing against it.
            case let failure where cards[route.taskKey]?.failure?.isLoss != true:
                cards[route.taskKey]?.failure = failure
            default:
                break
            }
        }
    }

    /// The server refused the task, or its project with it, to a read or a save.
    func takeAway(_ route: TaskRoute, _ loss: TaskFailure, askedAt: Int = SavedOrder.next()) {
        cards[route.taskKey] = Card(failure: loss)
        guard loss == .taskGone else { return drop(route.projectKey, failure: loss, askedAt: askedAt) }
        lossCount += 1
        taskLosses[route.taskKey] = lossCount
        myWork.taskLost(route.taskKey)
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

    /// They went with a lost project, or their read failed. One that was refused again waits for `begin`.
    private func readMissingChoices(_ projectKey: String) {
        if isMissing(columns[projectKey], projectKey) { askColumns(projectKey) }
        if isMissing(people[projectKey], projectKey) { askPeople(projectKey) }
    }

    private func isMissing<Value>(_ choices: TaskChoices<Value>?, _ projectKey: String) -> Bool {
        choices == nil || choices?.failure != nil && refusedAgain(choices, projectKey) == nil
    }

    /// What is left of a picker that was refused after its project was read again: else the two pickers and the card
    /// could close the project in turns without end.
    private func refusedAgain<Value>(_ choices: TaskChoices<Value>?, _ projectKey: String) -> TaskChoices<Value>? {
        guard rechecked.contains(projectKey), let failure = choices?.failure, failure.isLoss else { return nil }
        return TaskChoices(failure: failure)
    }

    private func performChoices<Value>(
        _ projectKey: String, _ choices: ReferenceWritableKeyPath<TaskStore, [String: TaskChoices<Value>]>, by read: Read,
        ask: (Client, String) async throws -> [Value]
    ) async {
        guard isLive else { return }
        let epoch = epoch(of: projectKey)
        let askedAt = SavedOrder.next()
        do {
            let items = try await ask(client, workspaceSlug)
            guard isSame(projectKey, epoch) else { return }
            self[keyPath: choices][projectKey] = TaskChoices(items: items)
            letIn(to: projectKey, askedAt: askedAt)
        } catch {
            if isOfWorkspace(error, askedAt: askedAt, by: read) {
                // Let in later: what there is of the picker stays, and the next read of a card asks for it again.
                if !isRefused { self[keyPath: choices][projectKey]?.failure = .unavailable }
                return
            }
            guard isSame(projectKey, epoch) else { return refusedLate(projectKey, TaskFailure(error), askedAt: askedAt) }
            let failure = TaskFailure(error)
            if failure.isLoss { self[keyPath: choices][projectKey]?.items = nil }
            self[keyPath: choices][projectKey]?.failure = failure
            guard failure.isLoss else { return }
            projectRefused(projectKey, failure, askedAt: askedAt)
        }
    }

    /// Everything kept of a project goes; [failure] says why, nil while it is asked again. [askedAt]: of the question
    /// that the loss is the answer to.
    private func drop(_ projectKey: String, failure: TaskFailure?, reason: TaskFailure = .projectGone, askedAt: Int) {
        epochs[projectKey, default: 0] += 1
        unsaved.shut(projectKey, reason: failure ?? reason, askedAt: askedAt)
        if failure != nil { myWork.projectLost(projectKey, askedAt: askedAt) }
        unsaved.ledger.lose(projectKey)
        refuseEdits { $0.hasPrefix("\(projectKey)-") }
        columns[projectKey] = refusedAgain(columns[projectKey], projectKey)
        people[projectKey] = refusedAgain(people[projectKey], projectKey)
        if lists[projectKey] != nil { lists[projectKey] = ProjectList(failure: failure) }
        for key in cards.keys where key.hasPrefix("\(projectKey)-") { cards[key] = Card(failure: failure) }
        if failure == .projectGone { askLists(for: projectKey) }
    }

    /// A task the server has just made, put into its list, which is by number. [asked]: the ledger's moment when
    /// the POST went out. The answer to a repeat can bring one that is here already.
    func add(_ made: TaskItem, to projectKey: String, asked: Int) {
        // It can be edited before any read of it, and a read can have been faster than this answer.
        let item = unsaved.newest(made, asked: asked)
        if cards[item.key]?.item == nil { cards[item.key] = Card(item: item) }
        if let items = lists[projectKey]?.items, !items.contains(where: { $0.id == item.id }) {
            // Two windows can make tasks, and their answers can come in either order.
            let index = items.firstIndex { $0.number > item.number } ?? items.endIndex
            lists[projectKey]?.items?.insert(item, at: index)
        }
        put(item, in: projectKey)
        // A read that is out may have been asked before the task existed.
        if reading[.list(projectKey)] != nil { askList(projectKey) }
    }
}

/// What a task is made of, as it is sent: trimmed.
struct NewTaskContent: Equatable, Sendable {
    let projectKey: String
    let title: String
    let details: String
}

/// The new task of one form (UL-1062), kept by `UnsavedTasks`: longer than the form, for the sign-in only.
@MainActor
final class TaskCreation {
    let attempt = CreateAttempt<NewTaskContent>()
    /// A text, and the key it was last sent under; nil when it was not sent.
    struct Draft {
        let content: NewTaskContent
        var key: String?
    }

    /// What the next form starts with; the last one kept counts.
    ///
    /// Kept by a form that goes, if the reader has yet to learn what became of the text it sent last or took from
    /// here (`CreateAttempt.isOpen`), and by "Open", for the text that is in no task. The next form takes it out.
    /// Dropped when the reader is told that a task was made of this very text.
    var draft: Draft?
    /// The words of the message that its forms have started with, trimmed. After an edit of the message a draft
    /// can bring the older ones back.
    var messageTitles: Set<String> = []
    var messageDetails: Set<String> = []
}

/// The "New task" sheet of one project.
///
/// A task is created once also after a lost answer (UL-1062): `CreateAttempt` keeps the key of the request until it
/// is known what was made. As on the web there is one for each project's list and one for each message, whatever
/// project is picked for it. The form can be typed in while the request is out, so it is always compared with
/// what was sent.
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
    /// The longest the sheet is held by a request.
    private static let deadline: Duration = .seconds(30)

    public enum Failure: Equatable, Sendable {
        case projectRequired
        case titleRequired
        case titleTooLong
        case descriptionTooLong
        case forbidden
        case projectGone
        case workspaceGone
        case refused
        case offline
        /// The earlier task could not be read now.
        case notOpened
        case notOpenedOffline
        /// `task.source_message_forbidden`: the reader cannot read the message, or it is deleted.
        case sourceGone
        /// The message's channel was archived: as the menu there, nothing is made from it any more.
        case channelArchived

        /// About the picked project, not about what is written.
        fileprivate var isOfProject: Bool {
            switch self {
            case .projectRequired, .forbidden, .projectGone, .workspaceGone, .refused: true
            case .titleRequired, .titleTooLong, .descriptionTooLong, .offline, .notOpened, .notOpenedOffline,
                .sourceGone, .channelArchived:
                false
            }
        }
    }

    /// What is known of the tasks asked for earlier. An api from before the key ignores it, and nothing in its
    /// answers says so: the words for a lost answer promise no more than "should" and "may".
    public enum Notice: Hashable, Sendable {
        /// No clear answer to the POST of what the form holds.
        case mayHaveBeenCreated
        /// The same for something else: if that exists, this one is not made yet.
        case earlierMayExist
        /// The task with this key was made of something else.
        case earlierExists(String)
        /// The task with this key was made of what the form holds, here or in another window.
        case sameExists(String)
        /// A task was made, and the reader cannot read it now.
        case earlierHidden
    }

    /// The message the task is made from.
    private struct Source {
        let directory: ChannelDirectory
        let feed: MessageFeed
        let message: FeedMessage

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
    public private(set) var failure: Failure?
    private var picked: String?

    private let source: Source?
    private let store: TaskStore
    private let clock: any PauseClock
    private var closed = false
    /// Its task was made or opened, and it is going: it makes no other one.
    private var isDone = false
    /// The POST of this form is out.
    private var isPosting = false
    /// What this form sent last, or the one before it.
    private var sent: TaskCreation.Draft?
    private let creation: TaskCreation
    /// This stay of the form on screen, for `attempt`.
    private let opening: Int
    private var attempt: CreateAttempt<NewTaskContent> { creation.attempt }

    public init(
        store: TaskStore, projectKey: String, clock: any PauseClock = SystemPauseClock()
    ) {
        self.clock = clock
        self.store = store
        picked = projectKey.uppercased()
        source = nil
        creation = store.unsaved.creation("project:\(projectKey.uppercased())")
        opening = creation.attempt.open()
        takeDraft()
    }

    /// "Create task" of a message. Nil when it offers none.
    public init?(
        directory: ChannelDirectory, feed: MessageFeed, message: FeedMessage,
        clock: any PauseClock = SystemPauseClock()
    ) {
        guard let store = directory.tasks, directory.offersTask(from: message, in: feed) else { return nil }
        self.clock = clock
        self.store = store
        creation = store.unsaved.creation("message:\(message.id.lowercased())")
        opening = creation.attempt.open()
        let draft = taskDraft(fromMessage: message.body)
        source = Source(directory: directory, feed: feed, message: message)
        creation.messageTitles.insert(draft.title.trimmedAsOnServer)
        creation.messageDetails.insert(draft.details.trimmedAsOnServer)
        feed.hold(message)
        picked = directory.forwardPlace(of: feed.channelID)?.projectKey
        (title, details) = draft
        takeDraft()
    }

    /// The form starts with what an earlier one left. It is trimmed: words that are here already stay as they are.
    private func takeDraft() {
        guard let kept = creation.draft else { return }
        creation.draft = nil
        sent = kept
        if let key = kept.key { attempt.isShownAgain(key) }
        let draft = kept.content
        if source != nil { picked = draft.projectKey.isEmpty ? nil : draft.projectKey }
        if title.trimmedAsOnServer != draft.title { title = draft.title }
        if details.trimmedAsOnServer != draft.details { details = draft.details }
    }

    /// Where the task goes. Nil: the person has to pick one, or the picked one is not offered any more.
    public var projectKey: String? {
        guard source != nil else { return picked }
        return projects.contains { $0.key == picked } ? picked : nil
    }

    /// The projects a message's task can go to: those the reader is a member of. The server still decides.
    public var projects: [ProjectChannels] {
        guard let source, store.isLive, !store.isRefused else { return [] }
        return source.directory.projects.filter(\.canCreateChannel)
    }

    /// Those on offer. While the lists are hidden only the picked one: the form goes on with it.
    public var offeredProjects: [ProjectChannels] {
        source?.directory.listsAreHidden == true ? projects.filter { $0.key == picked } : projects
    }

    /// The projects are being read again, and none is picked yet.
    public var isLoadingProjects: Bool { source?.directory.listsAreHidden == true && offeredProjects.isEmpty }

    /// Why they could not be read.
    public var projectsFailure: WorkspaceFailure? { isLoadingProjects ? source?.directory.loadFailure : nil }

    public func reloadProjects() async { await source?.directory.reload() }

    public func pick(_ projectKey: String?) {
        guard source != nil, !isLocked, projectKey != picked else { return }
        picked = projectKey
        if failure?.isOfProject == true { failure = nil }
    }

    /// "Task from message".
    public var isFromMessage: Bool { source != nil }

    /// The message cannot be read any more, or its channel was archived: nothing is sent, and what is typed
    /// stays. It ends with its reason. Not while a task may exist: the server looks for it before it looks at the
    /// message, so a repeat finds it all the same. The project or the workspace that was refused (UL-1092) blocks
    /// also then, but not the button: a press asks for the project first.
    public var block: Failure? { lostPlace ?? sourceBlock }
    private var sourceBlock: Failure? { attempt.unanswered.isEmpty ? source?.block : nil }

    /// The reader has lost where the task would go.
    private var lostPlace: Failure? { loss(of: projectKey ?? "") }

    private func loss(of projectKey: String) -> Failure? {
        switch store.block(of: projectKey) {
        case nil: nil
        case .workspaceGone?: .workspaceGone
        case .forbidden?: .forbidden
        default: .projectGone
        }
    }

    /// The channel is closed, and the text is still the message's. What the reader has written stays.
    public var hidesTitle: Bool {
        source?.feed.isClosed == true && creation.messageTitles.contains(title.trimmedAsOnServer)
    }
    public var hidesDetails: Bool {
        source?.feed.isClosed == true && creation.messageDetails.contains(details.trimmedAsOnServer)
    }

    /// `block` says already why nothing is created. It says nothing about "Open".
    public var shownFailure: Failure? {
        switch failure {
        case .notOpened, .notOpenedOffline: failure
        default: block == nil ? failure : nil
        }
    }

    /// A press is under way: the project and the texts of a message's task stay as they are.
    public var isLocked: Bool { source != nil && submitting }

    /// The reader cannot close the sheet while its POST is out: nothing else would tell them what came of it.
    /// The screens can still take it away: another workspace, the end of the sign-in.
    public var canClose: Bool { !isPosting }

    /// A task of this form is being created, here, in another window, or by an earlier sheet that went with a
    /// workspace switch.
    public var isCreating: Bool { attempt.isSending }

    public var canSubmit: Bool { !submitting && !isCreating && !isDone && sourceBlock == nil }

    /// What the form holds, as it would be sent.
    private var content: NewTaskContent {
        NewTaskContent(
            projectKey: projectKey ?? "", title: title.trimmedAsOnServer, details: details.trimmedAsOnServer)
    }

    private var earlier: CreateAttempt<NewTaskContent>.Earlier? {
        isDone ? nil : attempt.earlier(in: opening, holding: content)
    }

    /// It forbids nothing.
    public var notice: Notice? {
        let content = content
        if let earlier {
            guard let key = earlier.id else { return .earlierHidden }
            return earlier.content == content ? .sameExists(key) : .earlierExists(key)
        }
        guard !isDone, !isCreating, !attempt.unanswered.isEmpty else { return nil }
        return attempt.unanswered.allSatisfy { $0 == content } ? .mayHaveBeenCreated : .earlierMayExist
    }

    /// The key of the task that `notice` says exists, to be opened with `openEarlier`.
    public var earlierKey: String? { earlier?.id }

    /// The sheet went away: a late answer opens nothing. What may exist, or was not told, is for the next one.
    public func close() {
        closed = true
        if !isDone, let sent, let key = sent.key, attempt.isOpen(key) {
            creation.draft = sent
        } else {
            attempt.close(opening)
        }
    }

    /// On screen, in the workspace it was opened in.
    private func isShown(in navigation: AppNavigation) -> Bool {
        !closed && store.isLive && !navigation.hasLeft(workspace: store.workspaceSlug)
    }

    /// True when the sheet has nothing left to do: the task exists, was opened, and the form holds
    /// nothing else.
    ///
    /// A press sends one request, and nothing is sent without one. It repeats the key while an earlier answer is
    /// missing: the server then answers with the task it has made. In a project the reader has lost it reads the list
    /// first, and goes on only if that lets them in: what is written never goes to a lost project.
    public func submit(opening navigation: AppNavigation) async -> Bool {
        guard isShown(in: navigation), canSubmit else { return false }
        if lostPlace != nil, let projectKey = projectKey ?? picked {
            failure = nil
            submitting = true
            let pressedAt = SavedOrder.next()
            let read = store.readList(projectKey)
            _ = try? await clock.result(of: read, within: Self.deadline)
            submitting = false
            // Another read may have let the reader in while this one failed.
            guard store.listReadAt[projectKey, default: 0] > pressedAt else { return false }
            guard isShown(in: navigation), canSubmit, lostPlace == nil else { return false }
        }
        failure = invalid
        let content = content
        guard failure == nil, let sending = attempt.begin(content, in: opening, now: clock.now) else { return false }
        let projectKey = content.projectKey
        let place = navigation.place
        let losses = store.losses(of: projectKey)
        let asked = store.unsaved.ledger.tick()
        let askedAt = SavedOrder.next()
        sent = TaskCreation.Draft(content: content, key: sending.key)
        (submitting, isPosting) = (true, true)
        defer { (submitting, isPosting) = (false, false) }
        let route: TaskRoute
        do {
            let made = try await create(content, key: sending.key)
            route = TaskRoute(projectKey: projectKey, taskKey: made.key)
            // Lost meanwhile: nothing of it is stored or opened. What the server says now is for the next press.
            let isKept = store.isLive && !store.isLost(route, since: losses)
            if isKept {
                store.add(made, to: projectKey, asked: asked)
                if let source { source.feed.noteTask(made.key, madeFrom: source.message.id, asked: asked) }
                store.unsaved.ledger.settle()
            }
            let isTold = isKept && isShown(in: navigation)
            // What was typed since is not in that task: the form stays with it.
            let stays = self.content != content
            isDone = isTold && !stays
            if isTold, creation.draft?.content == content { creation.draft = nil }
            attempt.made(
                made.key, by: sending, isShown: isTold, keeper: stays ? opening : nil, now: clock.now)
            guard isDone else { return false }
        } catch {
            let outcome = CreateFailure(error, keyUsed: "task.client_request_id_reused", naming: "taskKey")
            // When only the draft can be the one that exists, somebody is told, and no form starts with it again.
            // It was not this content, unless the task cannot be read.
            if case .keyUsed(let made) = outcome, let draft = creation.draft?.content, draft != content,
                attempt.unanswered.filter({ made == nil || $0 != content }) == [draft]
            {
                creation.draft = nil
            }
            attempt.failed(outcome, sending, isShown: isShown(in: navigation), now: clock.now)
            guard store.isLive else {
                // The reader is elsewhere, or back: who shows the workspace now hears of the loss all the same.
                if case .refused = outcome { _ = hearLoss(error, of: projectKey, askedAt: askedAt) }
                return false
            }
            switch outcome {
            case .keyUsed: break
            // The task may be there. Nobody waits for it.
            case .lost: if store.lists[projectKey] != nil { store.readList(projectKey) }
            case .refused: refused(error, in: projectKey, askedAt: askedAt)
            }
            return false
        }
        if source != nil {
            navigation.madeTask = route
        } else if navigation.place == place {
            navigation.open(task: route)
        }
        return true
    }

    /// This request made nothing.
    private func refused(_ error: any Error, in projectKey: String, askedAt: Int) {
        if error.isHeldBack {
            // The first sending was refused for its token. `block` says why there was no other one, unless that is
            // over already, or was of a project that is not offered any more.
            failure = block == nil ? loss(of: projectKey) ?? .refused : nil
        } else if error.apiError?.code == "task.source_message_forbidden" {
            failure = .sourceGone
        } else if error.apiError != nil {
            switch hearLoss(error, of: projectKey, askedAt: askedAt) {
            case nil: failure = .refused
            case .forbidden?: failure = .forbidden
            default: failure = .projectGone
            }
        } else {
            failure = .offline
        }
    }

    /// What the refusal of a new task says of its project, told to the store that shows the workspace. Nil: nothing, or
    /// it is of the whole workspace, and `block` says that one.
    private func hearLoss(_ error: any Error, of projectKey: String, askedAt: Int) -> TaskFailure? {
        guard !store.isOfWorkspace(error, askedAt: askedAt), let api = error.apiError,
            api.code != "task.source_message_forbidden"
        else { return nil }
        let loss: TaskFailure? = api.status == 404 ? .projectGone : api.status == 403 && !error.isOfAccount ? .forbidden : nil
        if let loss { store.unsaved.store?.projectRefused(projectKey, loss, askedAt: askedAt) }
        return loss
    }

    /// The button of a notice that a task exists already. True when it opened: the sheet has nothing left to do.
    ///
    /// A task that is here opens at once. Another one is asked for itself: only its refusal says that the reader
    /// cannot read it. What the form holds is not in that task: the next form starts with it.
    public func openEarlier(in navigation: AppNavigation) async -> Bool {
        guard isShown(in: navigation), !submitting, let earlier, let key = earlier.id else { return false }
        submitting = true
        defer { submitting = false }
        failure = nil
        let route = TaskRoute(projectKey: String(key.prefix { $0 != "-" }), taskKey: key)
        if store.server(route) == nil {
            let place = navigation.place
            let returns = store.returns(to: route.projectKey)
            let read = store.readNamed(route)
            _ = try? await clock.result(of: read, within: Self.deadline)
            guard isShown(in: navigation), earlierKey == key, navigation.place == place else { return false }
            guard store.server(route) != nil else {
                let refusal = store.cards[route.taskKey]?.failure
                // Let into a project since the question: the refusal may be the older news.
                if refusal?.isLoss == true, store.returns(to: route.projectKey) == returns {
                    attempt.earlierIsGone()
                } else {
                    failure = refusal == .offline ? .notOpenedOffline : .notOpened
                }
                return false
            }
        }
        let content = content
        if content != earlier.content, !content.title.isEmpty || !content.details.isEmpty {
            creation.draft = TaskCreation.Draft(content: content)
        }
        // As after a creation: a tap on the sheet while it goes makes nothing.
        isDone = true
        navigation.open(task: route)
        return true
    }

    private var invalid: Failure? {
        if projectKey == nil { return .projectRequired }
        if title.trimmedAsOnServer.isEmpty { return .titleRequired }
        if title.trimmedAsOnServer.utf16.count > Self.titleMax { return .titleTooLong }
        return details.trimmedAsOnServer.utf16.count > Self.descriptionMax ? .descriptionTooLong : nil
    }

    /// Sent once, and given up after `deadline`: without an answer the task may exist. The request is not
    /// waited for, as a group's in `NewConversation`: cancelled, it is not sent again after a token refresh.
    /// Nor is it with a message that went meanwhile: that is asked right before each sending.
    private func create(_ content: NewTaskContent, key: String) async throws -> TaskItem {
        let (client, slug, message) = (store.client, store.workspaceSlug, source?.message.id)
        // Without a message it leaves also after a switch of the workspace: the person pressed it. Not for a project that
        // was lost in this visit or a later one. It is the one that was sent to: the form has none once that is not offered.
        let mayLeave: @Sendable () async -> Bool = { @MainActor in
            self.store.block(of: content.projectKey) == nil && self.sourceBlock == nil
                && (self.source == nil || self.store.isLive)
        }
        let post = Departure.$mayLeave.withValue(mayLeave) {
            RefusedPlaces.$unnamed.withValue(message.map { [.message($0)] } ?? []) {
                Task {
                    TaskItem(
                        try await client.taskCreate(
                            path: .init(slug: slug, key: content.projectKey),
                            body: .json(
                                .init(
                                    clientRequestId: .value(key), description: content.details, sourceMessageId: message,
                                    title: content.title))
                        ).created.body.json)
                }
            }
        }
        defer { post.cancel() }
        return try await clock.result(of: post, within: Self.deadline)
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
