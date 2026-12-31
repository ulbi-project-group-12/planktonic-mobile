import Foundation
import Observation

/// A task made from a message, as the message shows it (`MessageTaskSchema` in packages/contracts).
public struct MessageTask: Equatable, Identifiable, Sendable {
    public let key: String
    public let projectKey: String
    public let title: String
    /// The category of its column.
    public let status: String

    public init(key: String, projectKey: String, title: String, status: String) {
        self.key = key.uppercased()
        self.projectKey = projectKey.uppercased()
        self.title = title
        self.status = status
    }

    init(_ task: TaskItem) {
        self.init(
            key: task.key, projectKey: String(task.key.prefix { $0 != "-" }), title: task.title,
            status: task.column.category)
    }

    public var id: String { key }
    public var statusKind: TaskStatusKind { TaskStatusKind(status) }
    public var route: TaskRoute { TaskRoute(projectKey: projectKey, taskKey: key) }

    fileprivate var number: Int { key.split(separator: "-").last.flatMap { Int($0) } ?? .max }
}

/// What the server said of the tasks of one workspace during a sign-in, for the plaques under the messages
/// (UL-642): the newest version known of each, and what was lost.
///
/// `moment` counts what is asked and what is heard. Every history page and every task request takes the next one
/// (`tick`) when it goes out, and of two answers the one asked later counts. An event counts as asked when it is
/// heard: a page asked after it already has it.
@MainActor
@Observable
public final class TaskLedger {
    private struct Known {
        var version: Int
        var task: MessageTask
        var asked: Int
        /// When it was heard.
        var told: Int
    }

    private struct Loss {
        let at: Int
        /// A read asked for later had it again. What was asked before stays hidden all the same.
        var isOver = false
    }

    private var known: [String: Known] = [:]
    /// By project key and by task key: a project key has no "-".
    private var losses: [String: Loss] = [:]
    /// When the workspace was refused last: what was asked before shows nothing.
    fileprivate private(set) var refusedAt = 0
    @ObservationIgnored private(set) var moment = 0
    @ObservationIgnored private let channels = NSHashTable<ChannelTasks>.weakObjects()

    init() {}

    func attach(_ channel: ChannelTasks) { channels.add(channel) }
    func detach(_ channel: ChannelTasks) { channels.remove(channel) }

    /// The next moment, for a request that goes out or something heard.
    func tick() -> Int {
        moment += 1
        return moment
    }

    /// An event.
    func hear(_ task: MessageTask, version: Int) {
        moment += 1
        take(task, version: version, asked: moment)
    }

    /// An answer to a request that went out at [asked].
    func learn(_ item: TaskItem, asked: Int) {
        let task = MessageTask(item)
        take(task, version: item.version, asked: asked)
        endLosses(of: task, asked: asked)
    }

    private func take(_ task: MessageTask, version: Int, asked: Int) {
        guard let old = known[task.key] else {
            known[task.key] = Known(version: version, task: task, asked: asked, told: tick())
            return
        }
        guard version >= old.version else { return }
        // The same version can bring a column that was changed. The one asked later says.
        let task = version == old.version && asked < old.asked ? old.task : task
        guard version > old.version || asked > old.asked || task != old.task else { return }
        known[task.key] = Known(version: version, task: task, asked: max(asked, old.asked), told: tick())
    }

    /// A read asked for at [asked] had the task.
    fileprivate func endLosses(of task: MessageTask, asked: Int) {
        for scope in [task.projectKey, task.key] {
            if let loss = losses[scope], !loss.isOver, asked >= loss.at { losses[scope]?.isOver = true }
        }
    }

    /// Whether [task] may show as something asked for at [asked] told it.
    func shows(_ task: MessageTask, asked: Int) -> Bool {
        [task.projectKey, task.key].allSatisfy { scope in
            losses[scope].map { $0.isOver && asked >= $0.at } ?? true
        }
    }

    func task(_ key: String) -> MessageTask? { known[key]?.task }

    /// [task] of a page asked for at [asked], or what was asked later.
    fileprivate func newest(_ task: MessageTask, asked: Int) -> MessageTask {
        guard let known = known[task.key], known.asked > asked else { return task }
        return known.task
    }

    /// An answer asked for before the page came in after the page was asked, with something else: which one
    /// is newer is not known. The page's plaque has no version.
    fileprivate func contradicts(_ task: MessageTask, asked: Int) -> Bool {
        guard let known = known[task.key] else { return false }
        return known.asked <= asked && known.told > asked && known.task != task && shows(task, asked: asked)
    }

    /// The projects that some message shows a task of.
    var shownProjects: Set<String> {
        channels.allObjects.reduce(into: []) { $0.formUnion($1.shownProjects) }
    }

    /// The reader lost a project, or a task alone: [scope] is its key. The rows that showed it are read again,
    /// as the word of the loss may be wrong or old.
    func lose(_ scope: String) {
        let rows = channels.allObjects.map { ($0, $0.rows(of: scope)) }
        losses[scope] = Loss(at: tick())
        for (channel, ids) in rows { channel.feed?.rereadTasks(of: ids) }
    }

    /// The workspace was refused: no message shows a task until a page asked for later has it.
    func refuse(rereads: Bool) {
        refusedAt = tick()
        if rereads { rereadRefused() }
    }

    /// Reads the rows again that the refusal of the workspace left without their tasks.
    func rereadRefused() {
        for channel in channels.allObjects { channel.feed?.rereadTasks(of: channel.rows(askedBefore: refusedAt)) }
    }

    /// The reader came into a project: messages may have tasks that no page brought before.
    func regained() {
        for channel in channels.allObjects { channel.feed?.rereadAllTasks() }
    }

    /// Reads the rows again whose order the answers did not tell.
    func settle() {
        for channel in channels.allObjects where !channel.doubtful.isEmpty { channel.feed?.rereadDoubtful() }
    }

    /// The sign-in is over.
    func clear() {
        known = [:]
        losses = [:]
    }
}

/// The tasks made from the messages of one channel, owned by its `MessageFeed`. They are kept apart from the
/// messages: a task does not change a message's `version`, and only a history page has all of them. The answer
/// to a send or an edit leaves them out, which tells nothing.
@MainActor
@Observable
final class ChannelTasks {
    private struct Page {
        let asked: Int
        let tasks: [MessageTask]
    }

    /// A task that an event or the answer to its creation told of.
    private struct Added {
        var asked: Int
        var told: Int
    }

    /// By message id in lower case, as `added`. A message that is not here shows no tasks yet.
    private var pages: [String: Page] = [:]
    /// By task key. Also of messages not loaded: their page may be on its way from before the event. An
    /// entry stays until a page asked later comes.
    private var added: [String: [String: Added]] = [:]
    /// Of a page asked for before it nothing is taken.
    @ObservationIgnored private var readableFrom = 0
    /// When the newest page was asked for.
    @ObservationIgnored private var readAt = 0
    /// Since when the channel is readable, as far as known: the last refusal of it, or of the workspace.
    private var openFrom: Int { max(readableFrom, ledger.refusedAt) }
    @ObservationIgnored weak var feed: MessageFeed?
    let ledger: TaskLedger

    init(ledger: TaskLedger) {
        self.ledger = ledger
        ledger.attach(self)
    }

    func shown(_ messageID: String) -> [MessageTask] {
        let id = messageID.lowercased()
        // Also for what an event has added since: only a page says that the reader may see it.
        guard let page = pages[id], page.asked >= ledger.refusedAt else { return [] }
        var tasks: [String: MessageTask] = [:]
        for task in page.tasks where ledger.shows(task, asked: page.asked) {
            tasks[task.key] = ledger.newest(task, asked: page.asked)
        }
        for (key, one) in added[id] ?? [:] where tasks[key] == nil {
            guard let task = ledger.task(key), ledger.shows(task, asked: one.asked) else { continue }
            tasks[key] = task
        }
        return tasks.values.sorted { ($0.number, $0.key) < ($1.number, $1.key) }
    }

    /// The tasks of a message in a history page asked for at [asked]. None there: it has none.
    func take(_ tasks: [MessageTask], of messageID: String, asked: Int) {
        let id = messageID.lowercased()
        guard asked >= readableFrom, asked >= pages[id]?.asked ?? 0 else { return }
        for task in tasks { ledger.endLosses(of: task, asked: asked) }
        pages[id] = Page(asked: asked, tasks: tasks)
        if let left = added[id]?.filter({ $0.value.told > asked }) { added[id] = left.isEmpty ? nil : left }
    }

    /// The task [key] was made from the message. [asked]: when its creation went out; nil for an event.
    func add(_ key: String, to messageID: String, asked: Int?) {
        let told = ledger.tick()
        let id = messageID.lowercased()
        let old = added[id]?[key]
        added[id, default: [:]][key] = Added(asked: max(asked ?? told, old?.asked ?? 0), told: told)
    }

    /// A message that came by itself, not in a page: it is new, so every task made from it was heard of. False
    /// after a refusal, until a page: the message may be one from before, and only a page says what may show.
    @discardableResult
    func begin(_ messageID: String) -> Bool {
        guard readAt >= openFrom else { return false }
        let id = messageID.lowercased()
        if pages[id] == nil { pages[id] = Page(asked: openFrom, tasks: []) }
        return true
    }

    /// A history page came, whatever messages it has.
    func noteRead(asked: Int) {
        readAt = max(readAt, asked)
    }

    /// The message was read before the workspace was refused, and not since.
    func awaitsPage(_ messageID: String) -> Bool {
        pages[messageID.lowercased()].map { $0.asked < ledger.refusedAt } ?? false
    }

    /// The rows are these now.
    func keep(_ ids: Set<String>) {
        let ids = Set(ids.map { $0.lowercased() })
        if pages.contains(where: { !ids.contains($0.key) }) { pages = pages.filter { ids.contains($0.key) } }
    }

    /// The channel was refused, or is not listed: nothing shows until a page asked for later.
    func refuse() {
        readableFrom = ledger.tick()
        pages = [:]
        added = [:]
    }

    func retire() {
        refuse()
        ledger.detach(self)
    }

    /// Messages to be read again.
    var doubtful: Set<String> {
        Set(pages.filter { _, page in page.tasks.contains { ledger.contradicts($0, asked: page.asked) } }.keys)
    }

    fileprivate var shownProjects: Set<String> {
        Set(pages.keys.flatMap { shown($0).map(\.projectKey) })
    }

    fileprivate func rows(askedBefore moment: Int) -> Set<String> {
        Set(pages.filter { id, page in page.asked < moment && !(page.tasks.isEmpty && added[id] == nil) }.keys)
    }

    fileprivate func rows(of scope: String) -> Set<String> {
        Set(pages.keys.filter { shown($0).contains { $0.projectKey == scope || $0.key == scope } })
    }
}
