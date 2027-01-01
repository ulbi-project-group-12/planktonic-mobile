import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let me = "00000000-0000-4000-8000-00000000000a"
private let grace = "00000000-0000-4000-8000-000000000002"
private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let messageID = "0190f5c4-0000-7000-9000-000000000001"

/// What becomes of one POST of a task.
private enum Fate: Equatable {
    case answered
    /// The server handles it, and the answer does not come: no connection any more, or this status instead.
    case answerLost(status: Int? = nil)
    /// The server gets it only when the test says so (`deliverLate`), after the app has given up.
    case late
    /// Refused before anything is looked up.
    case refused(Int)
    case neverLeft
    /// Handled, with an answer nobody can read.
    case unreadable
}

/// The api of UL-1022: the same key, project, text and message get the task of the first call, as it is now. The
/// same key with anything else, or for a task its author cannot read, is a 409. The look comes before the checks.
private actor KeyedServer {
    struct Post: Equatable {
        let slug: String
        let author: String
        let key: String?
        let project: String
        var title: String
        var details: String
        let message: String?
    }
    struct Made {
        let number: Int
        let post: Post
        var version = 1
        var key: String { "\(post.project)-\(number)" }
    }

    private(set) var tasks: [Made] = []
    private(set) var posts: [Post] = []
    private(set) var reads: [String] = []
    /// Projects the reader is out of, by "slug/KEY".
    private var closed: Set<String> = []
    private var messageIsGone = false
    private var isArchived = false
    private var ignoresKeys = false
    private var fates: [Fate] = []
    private var late: [Post] = []
    private var holds = false
    private var gates: [Flag] = []
    let arrived = Flag()
    /// Instead of what is true of a card.
    private var cardStatus: Int?
    private var cardGate: (arrived: Flag, release: Flag)?

    func next(_ fates: Fate...) { self.fates += fates }
    func ignoreKeys() { ignoresKeys = true }
    func leave(_ project: String) { closed.insert(project) }
    func enter(_ project: String) { closed.remove(project) }
    func deleteMessage() { messageIsGone = true }
    func archive() { isArchived = true }
    func answerCard(_ status: Int?) { cardStatus = status }
    private var listStatus: Int?
    func answerList(_ status: Int?) { listStatus = status }
    func rename(_ key: String, to title: String) {
        for index in tasks.indices where tasks[index].key == key {
            titles[key] = title
            tasks[index].version += 1
        }
    }
    private var titles: [String: String] = [:]
    func holdPosts() { holds = true }
    func releasePosts() async {
        holds = false
        for gate in gates { await gate.raise() }
        gates = []
    }
    func release(post index: Int, as fate: Fate) async {
        decided[index] = fate
        await gates[index].raise()
    }
    private var decided: [Int: Fate] = [:]
    /// Tasks their author cannot read any more.
    private var hidden: Set<String> = []
    func hide(_ key: String) { hidden.insert(key) }
    func isHidden(_ key: String) -> Bool { hidden.contains(key) }
    func holdCard() -> (arrived: Flag, release: Flag) {
        let gate = (arrived: Flag(), release: Flag())
        cardGate = gate
        return gate
    }
    /// The lost requests arrive after all.
    func deliverLate() {
        for post in late { _ = handle(post) }
        late = []
    }

    private func refusal(_ status: Int, _ code: String = "request.failed", extra: String = "") -> (Int, String) {
        (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"No"\#(extra)}"#)
    }

    private func json(_ task: Made) -> String {
        let id = String(format: "0190f5c4-0000-7000-a000-%012d", task.number)
        // As `toDetailedResponse`: the ids are null once the channel cannot be read.
        let ids = messageIsGone ? (#"null"#, "null") : (#""\#(task.post.message ?? "")""#, #""\#(channel)""#)
        let source =
            task.post.message == nil
            ? ""
            : #","sourceMessage":{"messageId":\#(ids.0),"channelId":\#(ids.1),"channelReadable":\#(!messageIsGone),"deleted":false,"authorName":null,"preview":null}"#
        return
            #"{"id":"\#(id)","key":"\#(task.key)","number":\#(task.number),"title":"\#(titles[task.key] ?? task.post.title)","description":"\#(task.post.details)","status":"TODO","column":{"id":"0190f5c4-0000-7000-b000-000000000001","name":"To do","category":"TODO"},"author":{"id":"\#(me)","name":"Ada"},"assignee":null,"version":\#(task.version),"createdAt":"2026-12-10T10:00:00.000Z","priority":"MEDIUM","dueAt":null,"blockedReason":null\#(source)}"#
    }

    func answer(_ path: String, _ authorization: String?, _ body: String) async -> (Int, String) {
        let parts = (path.split(separator: "?").first ?? "").split(separator: "/").map(String.init)
        if path.contains("/messages") {
            let at = messageIsGone ? #""2026-12-10T10:05:00.000Z""# : "null"
            return (200, #"{"messages":[\#(Self.message(deletedAt: at))],"hasMore":false}"#)
        }
        guard parts.count >= 4, parts[1] == "workspaces" else { return (200, "{}") }
        let slug = parts[2]
        if body.isEmpty { reads.append(path) }
        if parts[3] == "projects", parts.count == 4 {
            let rows = [("a1", "Web", "WEB"), ("a2", "Ops", "OPS")].filter { !closed.contains("\(slug)/\($0.2)") }.map {
                #"{"id":"0190f5c4-0000-7000-8000-0000000000\#($0.0)","name":"\#($0.1)","key":"\#($0.2)","description":"","canCreateChannel":true}"#
            }
            return (200, "[\(rows.joined(separator: ","))]")
        }
        guard parts.count >= 6 else {
            return (200, parts.last == "pins" ? #"{"pins":[]}"# : "[]")
        }
        let project = parts[4]
        if parts[5] == "channels", slug == "team", project == "WEB" {
            let at = isArchived ? #""2026-12-10T10:00:00.000Z""# : "null"
            return (
                200,
                #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":\#(at),"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
            )
        }
        guard parts[5] == "tasks" else { return (200, "[]") }
        if !body.isEmpty {
            let sent = (try? JSONSerialization.jsonObject(with: Data(body.utf8))) as? [String: Any]
            return await take(
                Post(
                    slug: slug, author: authorization ?? "", key: sent?["clientRequestId"] as? String, project: project,
                    title: sent?["title"] as? String ?? "", details: sent?["description"] as? String ?? "",
                    message: sent?["sourceMessageId"] as? String))
        }
        let isOut = closed.contains("\(slug)/\(project)")
        let own = tasks.filter { $0.post.slug == slug && $0.post.project == project }
        guard parts.count == 7 else {
            if let listStatus { return refusal(listStatus) }
            return isOut ? refusal(403, "task.read_forbidden") : (200, "[\(own.map(json).joined(separator: ","))]")
        }
        var answer = refusal(404, "task.not_found")
        if isOut { answer = refusal(404, "project.not_found") } else if let task = own.first(where: { $0.key == parts[6] && !hidden.contains($0.key) }) {
            answer = (200, json(task))
        }
        if let cardStatus { answer = refusal(cardStatus) }
        if let gate = cardGate {
            cardGate = nil
            await gate.arrived.raise()
            await gate.release.untilRaised()
        }
        return answer
    }

    static func message(deletedAt: String = "null") -> String {
        #"{"id":"\#(messageID)","seq":"1","channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"\#(messageID)","body":"Fix","createdAt":"2026-12-10T10:00:00.000Z","version":\#(deletedAt == "null" ? 1 : 2),"editedAt":null,"deletedAt":\#(deletedAt),"deletedByModerator":false}"#
    }

    private func take(_ post: Post) async -> (Int, String) {
        let index = posts.count
        posts.append(post)
        let gate = Flag()
        gates.append(gate)
        await arrived.raise()
        if holds { await gate.untilRaised() }
        switch decided[index] ?? (fates.isEmpty ? .answered : fates.removeFirst()) {
        case .answered: return handle(post)
        case .answerLost(let status):
            _ = handle(post)
            return (status ?? 599, "{}")
        case .late:
            late.append(post)
            return (599, "")
        case .refused(let status): return refusal(status)
        case .neverLeft: return (598, "")
        case .unreadable:
            _ = handle(post)
            return (201, "{}")
        }
    }

    private func handle(_ post: Post) -> (Int, String) {
        let isOut = closed.contains("\(post.slug)/\(post.project)")
        if !ignoresKeys, let key = post.key, let made = tasks.first(where: { $0.post.author == post.author && $0.post.key == key }) {
            let isReadable = !hidden.contains(made.key) && made.post.slug == post.slug && !closed.contains("\(made.post.slug)/\(made.post.project)")
            if isReadable, made.post == post { return (201, json(made)) }
            let name = isReadable ? #""\#(made.key)""# : "null"
            return refusal(409, "task.client_request_id_reused", extra: #","taskKey":\#(name)"#)
        }
        if isOut { return refusal(404, "project.not_found") }
        if post.message != nil, messageIsGone { return refusal(403, "task.source_message_forbidden") }
        tasks.append(Made(number: tasks.count + 1, post: post))
        return (201, json(tasks.last!))
    }
}

/// 598 and 599 of the script are no answers.
private struct LossyTransport: ClientTransport {
    let base: ScriptedTransport

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        try Task.checkCancellation()
        let (response, answer) = try await base.send(request, body: body, baseURL: baseURL, operationID: operationID)
        switch response.status.code {
        case 599: throw URLError(.networkConnectionLost)
        case 598: throw URLError(.notConnectedToInternet)
        default: return (response, answer)
        }
    }
}

@MainActor
private final class OnceWorld {
    let server = KeyedServer()
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let directory: ChannelDirectory
    let realtime: RealtimeStore
    let navigation = AppNavigation()
    let clock = ManualClock()

    init() async {
        let server = server
        let transport = ScriptedTransport { await server.answer($0, $1, $2) }
        directory = ChannelDirectory(client: client(LossyTransport(base: transport), tokens), clock: ManualClock())
        realtime = RealtimeStore(
            apiBaseURL: configuration.apiBaseURL, directory: directory, currentUserID: { me }, token: { nil },
            refreshToken: {})
        navigation.shows(workspace: "team")
        await directory.load(workspace: "team")
        await store.readList("WEB").value
    }

    var store: TaskStore { directory.tasks! }
    var made: [String] { get async { await server.tasks.map(\.key) } }
    var keys: [String?] { get async { await server.posts.map(\.key) } }

    /// "New task" of a project's list.
    func form(_ title: String = "", _ details: String = "", in project: String = "WEB") -> NewTask {
        let form = NewTask(store: store, projectKey: project, clock: clock)
        if !title.isEmpty { (form.title, form.details) = (title, details) }
        return form
    }

    /// "Task from message", whose text is "Fix".
    func messageForm() async throws -> NewTask {
        let feed = try #require(directory.feed(for: channel, authorID: me))
        if feed.messages.isEmpty { await feed.beginVisit(unread: nil) }
        let message = try #require(feed.messages.first)
        return try #require(NewTask(directory: directory, feed: feed, message: message, clock: clock))
    }

    func hear(_ name: String, _ argument: String) async {
        await realtime.handle(SocketEvent(payload: #"["\#(name)",\#(argument)]"#)!)
    }

    /// The reader is out of the project, or in it again, and the app hears it.
    func membership(_ project: String, _ isIn: Bool) async {
        if isIn { await server.enter("team/\(project)") } else { await server.leave("team/\(project)") }
        await hear(isIn ? "project:added" : "project:removed", #"{"workspaceSlug":"team","projectKey":"\#(project)"}"#)
    }

    /// Somebody edits the message, whose text was "Fix".
    func editMessage(_ body: String, version: Int = 2) async {
        let edited = KeyedServer.message().replacingOccurrences(of: #""body":"Fix""#, with: #""body":"\#(body)""#)
            .replacingOccurrences(of: #""version":1"#, with: #""version":\#(version)"#)
        await hear("message:updated", #"{"message":\#(edited)}"#)
    }

    func archive() async {
        await server.archive()
        await directory.reload()
    }

    func deleteMessage() async {
        await server.deleteMessage()
        await hear("message:deleted", #"{"message":\#(KeyedServer.message(deletedAt: #""2026-12-10T10:05:00.000Z""#))}"#)
    }

    /// As the shell does. The sheet goes with its workspace.
    func go(_ slug: String, from form: NewTask? = nil) async {
        navigation.shows(workspace: slug)
        form?.close()
        await directory.load(workspace: slug)
        await store.readList("WEB").value
    }

    func signIn(_ token: String, in slug: String = "team") async {
        directory.reset()
        tokens.save(SessionTokens(accessToken: token, refreshToken: "r"))
        await directory.load(workspace: slug)
    }

    func reads(_ key: String) async -> Int { await server.reads.count { $0.hasSuffix("/tasks/\(key)") } }

    /// As the screens do: a form that is done goes.
    @discardableResult func press(_ form: NewTask) async -> Bool {
        let isDone = await form.submit(opening: navigation)
        if isDone { form.close() }
        return isDone
    }

    /// A later press, not the second tap of a double one.
    @discardableResult func pressLater(_ form: NewTask) async -> Bool {
        clock.advance(by: .seconds(1))
        return await press(form)
    }
}

private let first = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")

@MainActor
struct TaskOnceTests {
    /// The ticket: the answer is lost, "Create" is pressed again, and the task that exists opens.
    @Test func theRepeatOpensTheTaskThatExists() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix", "Steps")
        await world.server.next(.answerLost())
        #expect(await world.press(form) == false)
        #expect(world.navigation.tasksPath.isEmpty)

        #expect(await world.pressLater(form))
        #expect(await world.made == ["WEB-1"])
        #expect(world.navigation.tasksPath == [first])
        let keys = await world.keys
        #expect(keys.count == 2)
        #expect(keys[0] != nil && keys[0] == keys[1])
    }

    /// Lowercase, as the api compares it, and a new one for each task.
    @Test func aTaskIsAskedForWithAKey() async throws {
        let world = await OnceWorld()
        for _ in 0..<2 { #expect(await world.press(world.form("Fix"))) }
        let keys = await world.keys.compactMap { $0 }
        #expect(Set(keys).count == 2)
        for key in keys { #expect(key.wholeMatch(of: /[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}/) != nil) }
        #expect(await world.made == ["WEB-1", "WEB-2"])
    }

    @Test(arguments: [
        .answerLost(), .answerLost(status: 408), .answerLost(status: 500), .answerLost(status: 502),
        .answerLost(status: 504), .answerLost(status: 426), .unreadable, .late,
    ] as [Fate])
    private func aLostAnswerKeepsTheKey(fate: Fate) async throws {
        let world = await OnceWorld()
        // The server trims U+FEFF, which the form still holds.
        let form = world.form("Fix\u{FEFF}", " Steps ")
        await world.server.next(fate)
        await world.press(form)
        #expect(form.notice == .mayHaveBeenCreated && form.failure == nil && form.canSubmit)
        #expect(await world.pressLater(form))
        await world.server.deliverLate()
        #expect(Set(await world.keys).count == 1)
        #expect(await world.made == ["WEB-1"])
    }

    /// The app gives up after 30 seconds; the server may not.
    @Test func theDeadlineKeepsTheKey() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.holdPosts()
        let press = Task { await world.press(form) }
        await world.server.arrived.untilRaised()
        #expect(await until { world.clock.waiting > 0 })
        #expect(form.isCreating && !form.canClose && !form.canSubmit && form.notice == nil)
        world.clock.advance(by: .seconds(30))
        #expect(await press.value == false)
        #expect(form.notice == .mayHaveBeenCreated && form.canClose)
        await world.server.releasePosts()
        #expect(await until { await world.made.count == 1 })
        #expect(await world.pressLater(form))
        #expect(await world.made.count == 1)
    }

    private nonisolated static let refusals: [(Fate, NewTask.Failure)] = [
        (.refused(400), .refused), (.refused(403), .forbidden), (.refused(404), .projectGone), (.refused(409), .refused),
        (.refused(422), .refused), (.refused(429), .refused), (.neverLeft, .offline),
    ]

    @Test(arguments: refusals)
    private func aClearRefusalFreesTheKey(fate: Fate, failure: NewTask.Failure) async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.next(fate)
        await world.press(form)
        #expect(form.failure == failure && form.notice == nil)
        #expect(await world.pressLater(form))
        #expect(Set(await world.keys).count == 2)
    }

    /// It says nothing of the first try.
    @Test(arguments: refusals)
    private func aRefusedRepeatKeepsTheKey(fate: Fate, failure: NewTask.Failure) async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.next(.answerLost(), fate)
        await world.press(form)
        await world.pressLater(form)
        #expect(form.failure == failure && form.notice == .mayHaveBeenCreated)
        #expect(await world.pressLater(form))
        #expect(Set(await world.keys).count == 1)
        #expect(await world.made.count == 1)
    }

    /// The text changed after the lost answer: the server names the first task, and only another press makes one more.
    @Test func aChangedTextFindsTheFirstTask() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.next(.answerLost())
        await world.press(form)
        form.title = "Later"
        #expect(form.notice == .earlierMayExist)
        #expect(await !world.pressLater(form))
        #expect(form.notice == .earlierExists("WEB-1") && form.earlierKey == "WEB-1" && form.title == "Later")
        #expect(world.navigation.tasksPath.isEmpty)
        // What it was made of is known.
        form.title = "Fix"
        #expect(form.notice == .sameExists("WEB-1"))
        form.title = "Later"
        // The second tap of a double one.
        #expect(await !world.press(form))
        #expect(await world.keys.count == 2)
        #expect(await world.pressLater(form))
        let keys = await world.keys
        #expect(keys[0] == keys[1] && keys[1] != keys[2])
        #expect(await world.made == ["WEB-1", "WEB-2"])
    }

    /// The first request never arrived: the changed text is made, and the doubt is over.
    @Test func aChangedTextIsMadeWhenNothingWasThere() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.next(.late)
        await world.press(form)
        form.title = "Later"
        #expect(await world.pressLater(form))
        await world.server.deliverLate()
        let titles = await world.server.tasks.map(\.post.title)
        #expect(titles == ["Later"])
        let next = world.form()
        #expect(next.notice == nil && next.title.isEmpty)
    }

    /// The project is picked anew under the same key.
    @Test func aChangedProjectFindsTheFirstTask() async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        await world.server.next(.answerLost())
        await world.press(form)
        form.pick("OPS")
        #expect(form.notice == .earlierMayExist)
        await world.pressLater(form)
        #expect(form.notice == .earlierExists("WEB-1") && form.projectKey == "OPS")
        #expect(await world.pressLater(form))
        #expect(await world.made == ["WEB-1", "OPS-2"])
        #expect(world.navigation.madeTask == TaskRoute(projectKey: "OPS", taskKey: "OPS-2"))
    }

    /// The task exists in a project that the reader has left since.
    @Test func aTaskThatCannotBeReadIsSaidToBeUnavailable() async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        form.pick("OPS")
        await world.server.next(.answerLost())
        await world.press(form)
        await world.membership("OPS", false)
        #expect(await until { form.projectKey == nil })
        form.pick("WEB")
        await world.pressLater(form)
        #expect(form.notice == .earlierHidden && form.earlierKey == nil)
        #expect(await !form.openEarlier(in: world.navigation))
        #expect(await !world.press(form))
        #expect(await world.pressLater(form))
        #expect(await world.made == ["OPS-1", "WEB-2"])
    }

    /// Lost while the repeat was out: nothing is opened, and the sheet does not go without a word.
    @Test func aProjectLostDuringTheRepeatOpensNothing() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.next(.answerLost())
        await world.press(form)
        await world.server.holdPosts()
        let press = Task { await world.pressLater(form) }
        #expect(await until { await world.keys.count == 2 })
        await world.hear("project:removed", #"{"workspaceSlug":"team","projectKey":"WEB"}"#)
        await world.server.releasePosts()
        #expect(await press.value == false)
        #expect(form.notice == .mayHaveBeenCreated && world.navigation.tasksPath.isEmpty)
        #expect(await world.pressLater(form))
        #expect(await world.made.count == 1)
    }

    /// Another form was told "no such project" while the request was out (UL-1118): the task is not shown, the sheet says that
    /// it may exist, and the next press finds it.
    @Test(arguments: [false, true]) func aProjectRefusedToAnotherFormKeepsTheKey(isChanged: Bool) async throws {
        let world = await OnceWorld()
        await world.server.holdPosts()
        let (form, other) = (world.form("Fix"), try await world.messageForm())
        let press = Task { await world.press(form) }
        #expect(await until { await world.keys.count == 1 })
        let otherPress = Task { await world.press(other) }
        #expect(await until { await world.keys.count == 2 })
        if isChanged { form.title = "Changed" }
        await world.server.release(post: 1, as: .refused(404))
        #expect(await otherPress.value == false && other.failure == .projectGone)
        await world.server.release(post: 0, as: .answered)
        #expect(await press.value == false)
        #expect(form.notice == (isChanged ? .earlierMayExist : .mayHaveBeenCreated))
        #expect(world.navigation.tasksPath.isEmpty && world.store.item(first) == nil)
        await world.server.releasePosts()
        #expect(await world.pressLater(form) == !isChanged)
        #expect(isChanged ? form.notice == .earlierExists("WEB-1") : world.navigation.tasksPath == [first])
        let keys = await world.keys
        #expect(keys.count == 3 && keys[2] == keys[0])
        #expect(await world.made == ["WEB-1"])
    }

    /// The list was asked for after the refused request, and let the reader in: the refusal is the older news.
    @Test func anOldRefusalHidesNoNewTask() async throws {
        let world = await OnceWorld()
        await world.server.holdPosts()
        let (form, other) = (world.form("Fix"), try await world.messageForm())
        let otherPress = Task { await world.press(other) }
        #expect(await until { await world.keys.count == 1 })
        let press = Task { await world.press(form) }
        #expect(await until { await world.keys.count == 2 })
        await world.store.readList("WEB").value
        await world.server.release(post: 0, as: .refused(404))
        #expect(await otherPress.value == false)
        await world.server.release(post: 1, as: .answered)
        #expect(await press.value)
        #expect(world.navigation.tasksPath == [first])
    }

    /// The task itself was refused while the repeat was out: the answer is the older news.
    @Test func aTaskLostDuringTheRepeatDoesNotShow() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.next(.answerLost())
        await world.press(form)
        await world.store.readList("WEB").value
        #expect(world.store.item(first) != nil)
        await world.server.holdPosts()
        let press = Task { await world.pressLater(form) }
        #expect(await until { await world.keys.count == 2 })
        world.store.takeAway(first, .taskGone)
        await world.server.releasePosts()
        #expect(await press.value == false)
        #expect(world.store.item(first) == nil && form.notice == .mayHaveBeenCreated)
    }

    // MARK: the form closes

    @Test func theKeyAndTheTextOutliveTheForm() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix", "Steps")
        await world.server.next(.answerLost())
        await world.press(form)
        form.close()
        // Another form of the same list. It was opened and closed without a press.
        for _ in 0..<2 {
            let next = world.form()
            #expect(next.title == "Fix" && next.details == "Steps" && next.notice == .mayHaveBeenCreated)
            next.close()
        }
        #expect(await world.press(world.form()))
        #expect(await world.made == ["WEB-1"])
        #expect(world.navigation.tasksPath == [first])
        let last = world.form()
        #expect(last.title.isEmpty && last.notice == nil)
    }

    @Test func anAnswerThatWasSeenLeavesNoText() async throws {
        let world = await OnceWorld()
        for fate in [Fate.refused(403), .answerLost()] {
            let form = world.form("Fix")
            await world.server.next(fate)
            await world.pressLater(form)
            if fate == .answerLost() {
                form.title = "Later"
                await world.pressLater(form)
                #expect(form.notice == .earlierExists("WEB-1"))
            }
            form.close()
            let next = world.form()
            #expect(next.title.isEmpty && next.notice == nil)
            next.close()
        }
    }

    enum Away: CaseIterable { case made, lost, found, refused }

    /// The workspace is switched while the request is out, which takes the sheet away. The next form tells.
    @Test(arguments: Away.allCases, [true, false])
    func anAnswerAfterASwitchIsForTheNextForm(away: Away, isRetired: Bool) async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        if away == .found {
            await world.server.next(.answerLost())
            await world.press(form)
            form.title = "Later"
        }
        if away == .lost { await world.server.next(.answerLost()) }
        if away == .refused { await world.server.next(.refused(403)) }
        let before = await world.keys.count
        await world.server.holdPosts()
        let press = Task { await world.pressLater(form) }
        #expect(await until { await world.keys.count == before + 1 })
        if isRetired {
            await world.go("other", from: form)
        } else {
            // The window has switched, and the lists follow after the answer.
            world.navigation.shows(workspace: "other")
        }
        await world.server.releasePosts()
        #expect(await press.value == false)
        #expect(world.navigation.tasksPath.isEmpty)
        if !isRetired { await world.go("other", from: form) }
        // Another workspace has nothing of it.
        let elsewhere = world.form()
        #expect(elsewhere.title.isEmpty && elsewhere.notice == nil)
        elsewhere.close()

        await world.go("team")
        let next = world.form()
        switch away {
        case .made, .lost:
            #expect(next.title == "Fix" && next.notice == .mayHaveBeenCreated)
            #expect(await world.press(next))
            #expect(await world.made == ["WEB-1"])
        case .found:
            #expect(next.title == "Later" && next.notice == .earlierExists("WEB-1"))
            next.close()
            // Told once.
            let last = world.form()
            #expect(last.title.isEmpty && last.notice == nil)
        case .refused: #expect(next.title == "Fix" && next.notice == nil)
        }
    }

    /// The request goes on, and the form opened since waits for it.
    @Test func aFormOpenedMeanwhileWaits() async throws {
        let world = await OnceWorld()
        await world.server.holdPosts()
        let form = world.form("Fix")
        let press = Task { await world.press(form) }
        await world.server.arrived.untilRaised()
        await world.go("other", from: form)
        await world.go("team")
        let next = world.form()
        #expect(next.title == "Fix" && next.isCreating && !next.canSubmit && next.canClose)
        #expect(await !world.press(next))
        await world.server.releasePosts()
        _ = await press.value
        #expect(!next.isCreating && next.notice == .mayHaveBeenCreated)
        #expect(await world.press(next))
        #expect(await world.made.count == 1)
    }

    @Test(arguments: [true, false])
    func aSignOutForgetsAll(isOut: Bool) async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.next(.answerLost())
        if isOut { await world.server.holdPosts() }
        let press = Task { await world.press(form) }
        if isOut { await world.server.arrived.untilRaised() } else { _ = await press.value }
        await world.signIn("a2")
        await world.server.releasePosts()
        _ = await press.value
        // The old form, a moment before it goes.
        #expect(await !world.pressLater(form))
        #expect(await world.keys.count == 1)
        form.close()
        let next = world.form()
        #expect(next.title.isEmpty && next.notice == nil && next.canSubmit)
        next.title = "Fix"
        #expect(await world.press(next))
        #expect(Set(await world.keys).count == 2)
        #expect(world.navigation.tasksPath == [TaskRoute(projectKey: "WEB", taskKey: "WEB-2")])
    }

    @Test func theEndOfASignInDropsWhatIsKept() {
        let unsaved = UnsavedTasks(signIn: 1)
        let kept = unsaved.creation("list")
        kept.draft = TaskCreation.Draft(content: NewTaskContent(projectKey: "WEB", title: "Fix", details: ""))
        #expect(unsaved.creation("list") === kept)
        unsaved.clear()
        #expect(unsaved.creation("list") !== kept && unsaved.creation("list").draft == nil)
    }

    /// The same text once more, and the task cannot be read by then: nobody was told, so the text is there.
    @Test func aHiddenTaskFoundAfterASwitchKeepsTheText() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.next(.answerLost())
        await world.press(form)
        await world.server.hide("WEB-1")
        await world.server.holdPosts()
        let press = Task { await world.pressLater(form) }
        #expect(await until { await world.keys.count == 2 })
        await world.go("other", from: form)
        await world.server.releasePosts()
        _ = await press.value
        await world.go("team")
        let next = world.form()
        #expect(next.title == "Fix" && next.notice == .earlierHidden)
    }

    /// Without any workspace the window has gone to no other one, and nobody is told all the same.
    @Test(arguments: [(true, true), (true, false), (false, true)])
    func anAnswerWithoutAWorkspaceIsForTheNextForm(isToldToTheWindow: Bool, isRetired: Bool) async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.next(.answerLost())
        await world.press(form)
        form.title = "Later"
        await world.server.holdPosts()
        let press = Task { await world.pressLater(form) }
        #expect(await until { await world.keys.count == 2 })
        if isToldToTheWindow { world.navigation.shows(workspace: nil) }
        if isRetired { world.directory.leaveWorkspace() }
        await world.server.releasePosts()
        #expect(await press.value == false)
        form.close()
        await world.go("team")
        let next = world.form()
        #expect(next.title == "Later" && next.notice == .earlierExists("WEB-1"))
    }

    /// A list that nobody has opened is not read for it.
    @Test func aLostAnswerReadsOnlyAHeldList() async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        form.pick("OPS")
        await world.server.next(.answerLost())
        await world.press(form)
        #expect(form.notice == .mayHaveBeenCreated && world.store.lists["OPS"] == nil)
    }

    // MARK: two windows, two forms

    @Test func theSecondWindowWaitsAndIsTold() async throws {
        let world = await OnceWorld()
        let (one, two, three) = (world.form("Fix"), world.form("Fix"), world.form("Other"))
        await world.server.holdPosts()
        let press = Task { await world.press(one) }
        await world.server.arrived.untilRaised()
        #expect(two.isCreating && !two.canSubmit && two.canClose)
        #expect(await !world.press(two))
        await world.server.releasePosts()
        #expect(await press.value)
        #expect(two.notice == .sameExists("WEB-1") && three.notice == nil)
        #expect(await !world.press(two))
        #expect(await world.keys.count == 1)
        #expect(await world.press(three))
        #expect(await world.made == ["WEB-1", "WEB-2"])
    }

    /// Each list and each message has its own key, and the project picked for a message is no part of it.
    @Test func aFormHasItsOwnKey() async throws {
        let world = await OnceWorld()
        let list = world.form("Fix", "Fix")
        await world.server.next(.answerLost())
        await world.press(list)
        let message = try await world.messageForm()
        let ops = world.form("Fix", in: "OPS")
        #expect(message.notice == nil && ops.notice == nil)
        #expect(await world.press(message))
        #expect(await world.press(ops))
        #expect(Set(await world.keys).count == 3)
        #expect(await world.pressLater(list))
        #expect(await world.made.count == 3)
    }

    /// The text of a closed form is made, or named, through another window: it does not come back.
    @Test(arguments: [true, false])
    func aTextThatWasMadeElsewhereDoesNotComeBack(isFound: Bool) async throws {
        let world = await OnceWorld()
        let (one, two) = (world.form("Fix"), world.form(isFound ? "Other" : "Fix"))
        await world.server.next(.answerLost())
        await world.press(one)
        one.close()
        await world.pressLater(two)
        #expect(await world.made == ["WEB-1"])
        #expect(two.notice == (isFound ? .earlierExists("WEB-1") : nil))
        let next = world.form()
        #expect(next.title.isEmpty)
    }

    // MARK: from a message

    /// X was lost and its form closed; Z, from another window, is the one that was made; W finds Z.
    @Test func aTextThatWasNotMadeComesBack() async throws {
        let world = await OnceWorld()
        let (form, other) = (world.form("X"), world.form("Z"))
        await world.server.next(.late, .answerLost())
        await world.press(form)
        form.close()
        await world.pressLater(other)
        other.title = "W"
        await world.pressLater(other)
        #expect(other.notice == .earlierExists("WEB-1"))
        #expect(await world.server.tasks.map(\.post.title) == ["Z"])
        #expect(world.form().title == "X")
    }

    /// The same, and the 409 names nothing: it may be the text of the press itself that was made.
    @Test func aTextThatMayNotBeTheHiddenTaskComesBack() async throws {
        let world = await OnceWorld()
        let (form, other) = (world.form("X"), world.form("Z"))
        await world.server.next(.late, .answerLost())
        await world.press(form)
        form.close()
        await world.pressLater(other)
        await world.server.hide("WEB-1")
        await world.pressLater(other)
        #expect(other.notice == .earlierHidden)
        #expect(world.form().title == "X")
    }

    /// W was in doubt as well. A task with a key to open is not W's own, so it is X.
    @Test func aNamedTaskCanOnlyBeTheOtherText() async throws {
        let world = await OnceWorld()
        let (form, other) = (world.form("X"), world.form("W"))
        await world.server.next(.answerLost(), .answerLost())
        await world.press(form)
        form.close()
        await world.pressLater(other)
        await world.pressLater(other)
        #expect(other.notice == .earlierExists("WEB-1"))
        #expect(world.form().title.isEmpty)
    }

    /// The task of the second text was made, and that says that the first one was not.
    @Test func aTextFromBeforeTheTaskThatWasMadeComesBack() async throws {
        let world = await OnceWorld()
        let (form, other) = (world.form("X"), world.form("Z"))
        await world.server.next(.late)
        await world.press(form)
        form.close()
        #expect(await world.pressLater(other))
        #expect(world.form().title == "X")
    }

    /// The form that took the text over goes too before the answer to the first one.
    @Test(arguments: Away.allCases)
    func aTextTakenOverMeanwhileComesBack(away: Away) async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        if away == .found {
            await world.server.next(.answerLost())
            await world.press(form)
            form.title = "Later"
        }
        if away == .lost { await world.server.next(.answerLost()) }
        if away == .refused { await world.server.next(.refused(403)) }
        let before = await world.keys.count
        await world.server.holdPosts()
        let press = Task { await world.pressLater(form) }
        #expect(await until { await world.keys.count == before + 1 })
        await world.go("other", from: form)
        await world.go("team")
        let second = world.form()
        #expect(second.title == (away == .found ? "Later" : "Fix") && second.isCreating)
        await world.go("other", from: second)
        await world.server.releasePosts()
        _ = await press.value
        await world.go("team")
        #expect(world.form().title == (away == .found ? "Later" : "Fix"))
    }

    /// The answer comes while the form that took the text over is on screen. It says nothing there of a refusal.
    @Test func aRefusalUnderTheNextFormKeepsTheText() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.next(.refused(403))
        await world.server.holdPosts()
        let press = Task { await world.press(form) }
        #expect(await until { await world.keys.count == 1 })
        await world.go("other", from: form)
        await world.go("team")
        let second = world.form()
        await world.server.releasePosts()
        _ = await press.value
        #expect(second.canSubmit)
        second.close()
        let third = world.form()
        #expect(third.title == "Fix")
        third.close()
        #expect(world.form().title.isEmpty)
    }

    /// "Later" was refused with a 409 that nobody saw, and the form that took it over opens the first task.
    @Test func theTextAfterOpenIsNotReplacedByTheOneTakenOver() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.next(.answerLost())
        await world.press(form)
        form.title = "Later"
        await world.server.holdPosts()
        let press = Task { await world.pressLater(form) }
        #expect(await until { await world.keys.count == 2 })
        await world.go("other", from: form)
        await world.go("team")
        let second = world.form()
        await world.server.releasePosts()
        _ = await press.value
        #expect(second.title == "Later" && second.notice == .earlierExists("WEB-1"))
        second.title = "Third"
        #expect(await second.openEarlier(in: world.navigation))
        second.close()
        #expect(world.form().title == "Third")
    }

    /// Two refusals that nobody saw, and a form opened between the two closings: it takes over the first text only.
    @Test func aTextTakenOverLeavesTheOtherOne() async throws {
        let world = await OnceWorld()
        let forms = [world.form("X"), world.form("Z")]
        await world.server.next(.refused(403), .refused(403))
        for (index, form) in forms.enumerated() {
            await world.server.holdPosts()
            let press = Task { await world.pressLater(form) }
            #expect(await until { await world.keys.count == index + 1 })
            world.navigation.shows(workspace: "other")
            await world.server.releasePosts()
            _ = await press.value
            if index == 0 { form.close() }
            world.navigation.shows(workspace: "team")
        }
        #expect(world.form().title == "X")
        forms[1].close()
        #expect(world.form().title == "Z")
    }

    /// The first window's text is known to be made, by another window. It is no text to come back.
    @Test func anOlderFormDoesNotReplaceALaterText() async throws {
        let world = await OnceWorld()
        let (form, other) = (world.form("A"), world.form("A"))
        await world.server.next(.answerLost())
        await world.press(form)
        #expect(await world.pressLater(other))
        let third = world.form("C")
        await world.server.next(.answerLost())
        await world.pressLater(third)
        third.close()
        form.close()
        #expect(world.form().title == "C")
    }

    /// A form whose task was made and named does not put that text over one that is in doubt.
    @Test func aMadeTextDoesNotReplaceOneInDoubt() async throws {
        let world = await OnceWorld()
        await world.server.holdPosts()
        let form = world.form("X")
        let press = Task { await world.press(form) }
        #expect(await until { await world.keys.count == 1 })
        form.title = "Later"
        await world.server.releasePosts()
        #expect(await press.value == false)
        #expect(form.notice == .earlierExists("WEB-1"))
        let other = world.form("Z")
        await world.server.next(.answerLost())
        await world.pressLater(other)
        other.close()
        form.close()
        #expect(world.form().title == "Z")
    }

    /// The text that comes back may be the one the message had before an edit: it is the message's all the same.
    @Test func theWordsOfAnEditedMessageAreHidden() async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        await world.server.next(.answerLost())
        await world.press(form)
        form.close()
        await world.editMessage("Other")
        let next = try await world.messageForm()
        #expect(next.title == "Fix" && next.details == "Fix")
        #expect(!next.hidesTitle && !next.hidesDetails)
        world.directory.feed(for: channel, authorID: me)?.noteRefused()
        #expect(next.hidesTitle && next.hidesDetails)
    }

    /// Through two edits and "Open": the field that the reader has written stays, the other one goes.
    @Test(arguments: [true, false])
    func onlyTheReadersWordsStay(writesTitle: Bool) async throws {
        let world = await OnceWorld()
        try await world.messageForm().close()
        await world.editMessage("Old ")
        let form = try await world.messageForm()
        #expect(form.details == "Old ")
        await world.server.next(.answerLost())
        await world.press(form)
        if writesTitle { form.title = "Mine" } else { form.details = "Mine" }
        await world.pressLater(form)
        #expect(form.notice == .earlierExists("WEB-1"))
        #expect(await form.openEarlier(in: world.navigation))
        form.close()
        await world.editMessage("Other", version: 3)
        let second = try await world.messageForm()
        await world.server.next(.answerLost())
        await world.pressLater(second)
        second.close()
        await world.editMessage("Third", version: 4)
        let last = try await world.messageForm()
        #expect(last.title == (writesTitle ? "Mine" : "Old") && last.details == (writesTitle ? "Old" : "Mine"))
        world.directory.feed(for: channel, authorID: me)?.noteRefused()
        #expect(last.hidesTitle == !writesTitle && last.hidesDetails == writesTitle)
        last.title += " "
        last.details += " "
        #expect(last.hidesTitle == !writesTitle && last.hidesDetails == writesTitle)
    }

    @Test func theRepeatFromAMessageKeepsTheReaderThere() async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        await world.server.next(.answerLost())
        await world.press(form)
        form.close()
        let next = try await world.messageForm()
        #expect(next.title == "Fix" && next.notice == .mayHaveBeenCreated)
        #expect(await world.press(next))
        #expect(world.navigation.madeTask == first && world.navigation.tasksPath.isEmpty)
        #expect(await world.made.count == 1)
        let posts = await world.server.posts
        #expect(posts.count == 2 && posts[0] == posts[1] && posts[0].message == messageID)
    }

    /// The project picked for a message comes back with the text.
    @Test func thePickedProjectComesBack() async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        form.pick("OPS")
        await world.server.next(.answerLost())
        await world.press(form)
        form.close()
        let next = try await world.messageForm()
        #expect(next.projectKey == "OPS" && next.notice == .mayHaveBeenCreated)
    }

    /// The server looks for the task first, and hides the message's ids.
    @Test(arguments: [true, false])
    func aDeletedMessageIsNoObstacleToTheRepeat(wasMade: Bool) async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        #expect(form.block == nil)
        await world.server.next(wasMade ? .answerLost() : .late)
        await world.press(form)
        await world.deleteMessage()
        #expect(form.block == nil && form.notice == .mayHaveBeenCreated)
        #expect(await world.pressLater(form) == wasMade)
        #expect(await world.made.count == (wasMade ? 1 : 0))
        if !wasMade { #expect(form.failure == .sourceGone && form.notice == .mayHaveBeenCreated) }
    }

    /// Nothing is in doubt: nothing is sent.
    @Test func aDeletedMessageStopsTheFirstPress() async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        await world.deleteMessage()
        #expect(form.block == .sourceGone && !form.canSubmit)
        await world.press(form)
        #expect(await world.keys.isEmpty)
    }

    // MARK: typed while the request is out

    @Test func whatWasTypedMeanwhileIsNotInTheTask() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        let other = world.form("Third")
        await world.server.holdPosts()
        let press = Task { await world.press(form) }
        await world.server.arrived.untilRaised()
        form.title = "Later"
        await world.server.releasePosts()
        #expect(await press.value == false)
        #expect(world.navigation.tasksPath.isEmpty)
        #expect(form.title == "Later" && form.notice == .earlierExists("WEB-1") && other.notice == nil)
        #expect(world.store.item(first) != nil)
        form.title = "Fix"
        #expect(form.notice == .sameExists("WEB-1"))
        form.title = "Later"
        #expect(await !world.press(form))
        #expect(await world.keys.count == 1)
        #expect(await world.pressLater(form))
        let titles = await world.server.tasks.map(\.post.title)
        #expect(titles == ["Fix", "Later"])
        #expect(Set(await world.keys).count == 2)
    }

    @Test func whatWasTypedBeforeALostAnswerIsAnotherTask() async throws {
        let world = await OnceWorld()
        let form = world.form("Fix")
        await world.server.holdPosts()
        await world.server.next(.answerLost())
        let press = Task { await world.press(form) }
        await world.server.arrived.untilRaised()
        form.details = "Steps"
        await world.server.releasePosts()
        _ = await press.value
        #expect(form.notice == .earlierMayExist)
        form.details = ""
        #expect(form.notice == .mayHaveBeenCreated)
    }

    // MARK: "Open"

    /// A form with other text whose first task exists. [isListed]: the list has it.
    private func found(_ world: OnceWorld, isListed: Bool = false) async -> NewTask {
        let form = world.form("Fix")
        await world.server.next(.answerLost())
        await world.press(form)
        await world.store.readList("WEB").value
        if !isListed { world.store.takeAway(first, .taskGone) }
        form.title = "Later"
        await world.pressLater(form)
        #expect(form.earlierKey == "WEB-1")
        return form
    }

    /// The text of the form is in no task: the next form starts with it.
    @Test func aListedTaskOpensAtOnce() async throws {
        let world = await OnceWorld()
        let form = await found(world, isListed: true)
        #expect(await form.openEarlier(in: world.navigation))
        #expect(await world.reads("WEB-1") == 0)
        #expect(world.navigation.tasksPath == [first])
        // A tap while the sheet goes.
        #expect(!form.canSubmit && form.notice == nil)
        #expect(await !world.pressLater(form))
        form.close()
        #expect(await world.keys.count == 2)
        let next = world.form()
        #expect(next.title == "Later" && next.notice == nil)
        next.close()
        #expect(world.form().title.isEmpty)
    }

    /// Nothing is left of a form that holds the opened task, or nothing.
    @Test(arguments: ["Fix", " "])
    func anOpenedTaskLeavesNoText(title: String) async throws {
        let world = await OnceWorld()
        let form = await found(world, isListed: true)
        form.title = title
        #expect(await form.openEarlier(in: world.navigation))
        form.close()
        #expect(world.form().title.isEmpty)
    }

    /// The words of the message are there again.
    @Test func anEmptiedFormLeavesTheMessagesWords() async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        await world.server.next(.answerLost())
        await world.press(form)
        await world.store.readList("WEB").value
        form.title = "Later"
        await world.pressLater(form)
        (form.title, form.details) = ("", " ")
        #expect(await form.openEarlier(in: world.navigation))
        form.close()
        #expect(try await world.messageForm().title == "Fix")
    }

    /// Another window's lost answer comes while the sheet goes: the text of this one stays the one to come back.
    @Test func theTextAfterOpenOutlivesAnotherWindowsDoubt() async throws {
        let world = await OnceWorld()
        let (form, other) = (await found(world, isListed: true), world.form("Other"))
        form.title = "Third"
        #expect(await form.openEarlier(in: world.navigation))
        await world.server.next(.answerLost())
        await world.pressLater(other)
        form.close()
        #expect(world.form().title == "Third")
    }

    /// The refusal kept here is older than the server's word.
    @Test func aTaskThatIsNotHereIsAskedForItself() async throws {
        let world = await OnceWorld()
        let form = await found(world)
        #expect(await form.openEarlier(in: world.navigation))
        #expect(await world.reads("WEB-1") == 1)
        #expect(world.navigation.tasksPath == [first] && world.store.item(first) != nil)
    }

    @Test(arguments: [403, 404])
    func onlyARefusalSaysTheTaskIsGone(status: Int) async throws {
        let world = await OnceWorld()
        let form = await found(world)
        await world.server.answerCard(status)
        await world.server.answerList(status)
        #expect(await !form.openEarlier(in: world.navigation))
        #expect(form.notice == .earlierHidden && form.earlierKey == nil && form.failure == nil)
        #expect(form.title == "Later" && form.canSubmit)
        // The list lets the reader into the project after all.
        await world.server.answerList(nil)
        await world.store.readList("WEB").value
        #expect(form.block == nil && form.canSubmit)
    }

    @Test(arguments: [(408, NewTask.Failure.notOpened), (429, .notOpened), (500, .notOpened), (599, .notOpenedOffline), (598, .notOpenedOffline)])
    func anyOtherFailureKeepsTheTask(status: Int, failure: NewTask.Failure) async throws {
        let world = await OnceWorld()
        let form = await found(world)
        await world.server.answerCard(status)
        #expect(await !form.openEarlier(in: world.navigation))
        #expect(form.failure == failure && form.notice == .earlierExists("WEB-1"))
        await world.server.answerCard(nil)
        #expect(await form.openEarlier(in: world.navigation))
    }

    /// A channel archived meanwhile stops a creation, and a failure of it is not said beside that. "Open" is still
    /// offered, and says why it did not open.
    @Test func aFailureToOpenIsSaidInAnArchivedChannel() async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        await world.server.next(.answerLost(), .answered)
        await world.press(form)
        form.title = "Later"
        await world.pressLater(form)
        await world.store.readList("WEB").value
        await world.archive()
        #expect(form.block == .channelArchived && form.earlierKey == "WEB-1")
        world.store.takeAway(first, .taskGone)
        await world.server.answerCard(500)
        #expect(await form.openEarlier(in: world.navigation) == false)
        #expect(form.shownFailure == .notOpened)
    }

    @Test func aFailureToCreateIsNotSaidBesideTheBlock() async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        await world.server.next(.refused(403))
        await world.press(form)
        #expect(await until { form.shownFailure == .forbidden })
        await world.archive()
        #expect(form.block == .channelArchived && form.shownFailure == nil)
    }

    @Test func aQuestionWithoutAnAnswerEnds() async throws {
        let world = await OnceWorld()
        let form = await found(world)
        let gate = await world.server.holdCard()
        let open = Task { await form.openEarlier(in: world.navigation) }
        await gate.arrived.untilRaised()
        #expect(form.submitting && form.canClose && !form.canSubmit)
        #expect(await until { world.clock.waiting > 0 })
        world.clock.advance(by: .seconds(30))
        #expect(await open.value == false)
        #expect(form.failure == .notOpened && form.earlierKey == "WEB-1")
        await gate.release.raise()
    }

    /// Out of the project and in it again while the question was out: the refusal is the older news.
    @Test(arguments: ["WEB", "OPS"])
    func aRefusalFromBeforeAReturnDecidesNothing(project: String) async throws {
        let world = await OnceWorld()
        let form = await found(world)
        await world.server.answerCard(404)
        await world.server.answerList(500)
        let gate = await world.server.holdCard()
        let open = Task { await form.openEarlier(in: world.navigation) }
        await gate.arrived.untilRaised()
        await world.membership(project, true)
        await gate.release.raise()
        #expect(await open.value == false)
        // Another project says nothing about this one.
        #expect(form.earlierKey == (project == "WEB" ? "WEB-1" : nil))
        #expect(form.failure == (project == "WEB" ? .notOpened : nil))
    }

    /// The project was lost while the question was out: its good answer opens nothing.
    @Test func aRemovalDuringTheReadWins() async throws {
        let world = await OnceWorld()
        let form = await found(world)
        let gate = await world.server.holdCard()
        let open = Task { await form.openEarlier(in: world.navigation) }
        await gate.arrived.untilRaised()
        await world.membership("WEB", false)
        await gate.release.raise()
        #expect(await open.value == false)
        #expect(world.navigation.tasksPath.isEmpty && world.store.item(first) == nil)
        _ = await form.openEarlier(in: world.navigation)
        #expect(form.notice == .earlierHidden)
    }

    private enum Overtaken: CaseIterable { case closed, switched, signedOut, moved, notifications }

    @Test(arguments: Overtaken.allCases)
    private func anOpenOvertakenOpensNothing(by: Overtaken) async throws {
        let world = await OnceWorld()
        let form = await found(world)
        let gate = await world.server.holdCard()
        let open = Task { await form.openEarlier(in: world.navigation) }
        await gate.arrived.untilRaised()
        switch by {
        case .closed: form.close()
        case .switched: world.navigation.shows(workspace: "other")
        case .signedOut: await world.signIn("a2")
        case .moved: world.navigation.section = .search
        case .notifications: world.navigation.showsNotifications = true
        }
        await gate.release.raise()
        #expect(await open.value == false)
        #expect(world.navigation.tasksPath.isEmpty)
    }

    // MARK: the answer of a repeat

    /// It is the task as it is now, which can be here already, in a card on screen.
    @Test func aRepeatBringsTheTaskAsItIsNow() async throws {
        let world = await OnceWorld()
        let form = try await world.messageForm()
        await world.server.next(.answerLost())
        await world.press(form)
        await world.store.readList("WEB").value
        await world.store.readCard(first).value
        #expect(world.store.source(first) != nil)
        await world.server.rename("WEB-1", to: "Renamed")
        #expect(await world.pressLater(form))
        #expect(world.store.item(first)?.title == "Renamed")
        #expect(world.store.lists["WEB"]?.items?.map(\.title) == ["Renamed"])
        // The card keeps what only its own read tells.
        #expect(world.store.source(first) != nil)
    }

    /// Nothing in its answers says so, hence "should" and "may".
    @Test func anOlderServerIgnoresTheKey() async throws {
        let world = await OnceWorld()
        await world.server.ignoreKeys()
        let form = world.form("Fix")
        await world.server.next(.answerLost())
        await world.press(form)
        #expect(await world.pressLater(form))
        #expect(await world.made == ["WEB-1", "WEB-2"])
    }

    // MARK: any order

    /// What must be true of the attempt of one form, workspace and sign-in, kept apart from the code.
    private struct Expected {
        var key: String?
        var isInDoubt = false
        var isSending = false
    }

    /// What the next form should start with. Not certain: it may be known to be made.
    private struct Text {
        let title: String
        let project: String
        let key: String?
        var isCertain = true
    }

    private struct Out {
        let index: Int
        let place: String
        let form: NewTask
        let task: Task<Bool, Never>
        let step: Int
        /// The questions that can let the reader into its project, asked before it went out.
        let reads: Int
        /// While it was out, another request was refused with "no such project".
        var loss = Loss.none
    }

    private enum Loss {
        case none
        /// Or something asked after the refused request had let the reader in, and the refusal was old news.
        case possible
        case certain
    }

    /// `TASK_ONCE_SEEDS=10000 swift test --filter anyOrderMakesNoTask` runs more.
    nonisolated static let seeds = ProcessInfo.processInfo.environment["TASK_ONCE_SEEDS"].flatMap(Int.init) ?? 80

    /// Two windows with the form of the list or of the message, two workspaces, sign-ins, texts and projects changed
    /// at any time, lost, late and refused answers in any order. A press sends at most one request; the key changes
    /// only when nothing under it is in doubt; no task exists that the reader was not told of, unless the key that
    /// finds it is kept.
    @Test(arguments: 0..<seeds)
    func anyOrderMakesNoTaskBehindTheReadersBack(seed: Int) async throws {
        var random = SeededRandom(mixing: UInt64(seed))
        func chance(_ one: Int) -> Bool { Int.random(in: 0..<one, using: &random) == 0 }
        let world = await OnceWorld()
        await world.server.holdPosts()
        var signIn = 0
        var slug = "team"
        var forms: [NewTask?] = [nil, nil]
        var expected: [String: Expected] = [:]
        var outs: [Out] = []
        var told: Set<String> = []
        var seenKeys: Set<String> = []
        // The text of each form that was sent, by it or by the one it took it from.
        var texts: [ObjectIdentifier: Text] = [:]
        var next: [String: Text] = [:]
        // Keys whose answer nobody saw, and no form has started with their text since.
        var untold: Set<String> = []
        var messageWords: Set<String> = ["Fix"]
        func place(_ form: NewTask) -> String { "\(signIn)/\(slug)/\(form.isFromMessage ? "message" : "list")" }

        func close(_ window: Int) {
            guard let form = forms[window] else { return }
            let state = expected[place(form)] ?? Expected()
            if let text = texts[ObjectIdentifier(form)], let key = text.key,
                untold.contains(key) || key == state.key && (state.isInDoubt || state.isSending)
            {
                next[place(form)] = text
            }
            form.close()
            forms[window] = nil
        }
        func closeForms() { for window in 0...1 { close(window) } }
        /// A form starts with the text it should, and with nothing else.
        func open(isMessage: Bool) async throws -> NewTask {
            let form = isMessage && slug == "team" ? try await world.messageForm() : world.form()
            // One that went may have had the same address.
            texts[ObjectIdentifier(form)] = nil
            if let text = next.removeValue(forKey: place(form)) {
                if text.isCertain || form.title == text.title {
                    #expect(form.title == text.title && form.projectKey == text.project, "seed \(seed) \(form.title) \(form.projectKey ?? "-") not \(text)")
                    texts[ObjectIdentifier(form)] = text
                    if let key = text.key { untold.remove(key) }
                    return form
                }
            }
            #expect(form.isFromMessage ? messageWords.contains(form.title) : form.title.isEmpty, "seed \(seed)")
            return form
        }
        func isInDoubt(_ form: NewTask) -> Bool { [.mayHaveBeenCreated, .earlierMayExist].contains(form.notice) }
        /// The reader is told of the task made of [post]: its text need not come back.
        func settle(_ post: KeyedServer.Post, in place: String) {
            if next[place]?.title == post.title, next[place]?.project == post.project { next[place]?.isCertain = false }
        }
        /// Those that can let the reader into [project].
        func reads(of project: String) async -> Int {
            await world.server.reads.count {
                $0.hasSuffix("/workspaces/\(slug)/projects") || $0.hasSuffix("/workspaces/\(slug)/projects/\(project)/tasks")
            }
        }
        func answer(_ out: Out) async {
            outs.removeAll { $0.index == out.index }
            let fate = [
                Fate.answered, .answered, .answered, .answerLost(), .answerLost(status: 502), .late, .refused(400),
                .refused(404), .neverLeft, .unreadable,
            ].randomElement(using: &random)!
            let isLive = out.place == place(out.form) && forms.contains { $0 === out.form }
            let post = await world.server.posts[out.index]
            let before = await world.server.tasks.first { $0.post.author == post.author && $0.post.key == post.key }
            var isHidden = false
            if let before { isHidden = await world.server.isHidden(before.key) }
            await world.server.release(post: out.index, as: fate)
            let isDone = await out.task.value
            var state = expected[out.place] ?? Expected()
            state.isSending = false
            let holds = out.form.projectKey == post.project && out.form.title == post.title
            var hasEnded = false
            switch fate {
            case .answered:
                if let before, before.post != post || isHidden {
                    // Told now, or by the next form.
                    told.insert(before.key)
                    state.isInDoubt = false
                    if !isLive { untold.insert(post.key!) }
                    settle(before.post, in: out.place)
                    if isLive {
                        let shown: [NewTask.Notice] = isHidden ? [.earlierHidden] : [.earlierExists(before.key), .sameExists(before.key)]
                        #expect(shown.contains { $0 == out.form.notice }, "seed \(seed)")
                    }
                } else if isLive, out.loss == .certain || out.loss == .possible && isInDoubt(out.form) {
                    // Nothing of a lost project is shown: the reader hears that the task may exist, and the key is kept.
                    state.isInDoubt = true
                } else if isLive {
                    let key = await world.server.tasks.first { $0.post.author == post.author && $0.post.key == post.key }!.key
                    told.insert(key)
                    state.isInDoubt = false
                    settle(post, in: out.place)
                    hasEnded = holds
                    if holds { forms = forms.map { $0 === out.form ? nil : $0 } } else {
                        #expect(out.form.notice == .earlierExists(key), "seed \(seed)")
                    }
                } else {
                    state.isInDoubt = true
                }
            case .refused, .neverLeft:
                if !isLive { untold.insert(post.key!) }
                // The project is closed until a later read has it again. What is out to it was asked before.
                if fate == .refused(404), out.place.hasPrefix("\(signIn)/\(slug)/") {
                    let isOld = await reads(of: post.project) > out.reads
                    for index in outs.indices where outs[index].place.hasPrefix("\(signIn)/\(slug)/") {
                        guard await world.server.posts[outs[index].index].project == post.project else { continue }
                        if outs[index].loss != .certain { outs[index].loss = isOld ? .possible : .certain }
                    }
                }
            case .answerLost, .late, .unreadable: state.isInDoubt = true
            }
            #expect(isDone == hasEnded, "seed \(seed)")
            if isLive, state.isInDoubt { #expect(isInDoubt(out.form), "seed \(seed)") }
            expected[out.place] = state
        }

        var version = 1
        for step in 0..<80 {
            // Before the 30 seconds are over: that end has its own test.
            if let old = outs.first(where: { step - $0.step > 20 }) { await answer(old) }
            let window = Int.random(in: 0...1, using: &random)
            switch Int.random(in: 0..<25, using: &random) {
            case 0..<3:
                close(window)
                forms[window] = try await open(isMessage: chance(2))
                if chance(2) { forms[window]?.title = "A" }
            case 3..<6: forms[window]?.title = ["A", "B", "C"].randomElement(using: &random)!
            case 6: forms[window]?.pick(["WEB", "OPS"].randomElement(using: &random)!)
            case 7..<13:
                guard let form = forms[window], !form.title.isEmpty else { continue }
                world.clock.advance(by: .seconds(1))
                let state = expected[place(form)] ?? Expected()
                let count = await world.keys.count
                let before = await reads(of: form.projectKey ?? "")
                let presses = [Task { await world.press(form) }, Task { await world.press(form) }]
                if state.isSending {
                    for press in presses { #expect(await press.value == false) }
                    #expect(await world.keys.count == count)
                    continue
                }
                try #require(await until { await world.keys.count > count }, "seed \(seed)")
                #expect(await presses[1].value == false)
                #expect(await world.keys.count == count + 1)
                let key = try #require(await world.keys[count])
                if state.isInDoubt { #expect(key == state.key) } else { #expect(!seenKeys.contains(key)) }
                seenKeys.insert(key)
                if let old = state.key { untold.remove(old) }
                texts[ObjectIdentifier(form)] = Text(title: form.title, project: form.projectKey!, key: key)
                expected[place(form)] = Expected(key: key, isInDoubt: state.isInDoubt, isSending: true)
                outs.append(
                    Out(index: count, place: place(form), form: form, task: presses[0], step: step, reads: before))
            case 13..<18:
                if let out = outs.randomElement(using: &random) { await answer(out) }
            case 18: await world.server.deliverLate()
            case 19:
                let new = slug == "team" ? "other" : "team"
                world.navigation.shows(workspace: new)
                closeForms()
                slug = new
                await world.go(slug)
            case 20:
                if chance(2), let key = await world.made.randomElement(using: &random) { await world.server.hide(key) }
            case 21..<23:
                guard let form = forms[window], let key = form.earlierKey else { continue }
                let isHidden = await world.server.isHidden(key)
                if await form.openEarlier(in: world.navigation) {
                    #expect(world.navigation.tasksPath.last?.taskKey == key)
                    let made = await world.server.tasks.first { $0.key == key }!.post
                    if !form.title.isEmpty {
                        let text = Text(title: form.title, project: form.projectKey!, key: nil)
                        if made.title != text.title || made.project != text.project { next[place(form)] = text } else {
                            settle(made, in: place(form))
                        }
                    }
                    form.close()
                    forms[window] = nil
                } else {
                    #expect(isHidden && form.notice == .earlierHidden, "seed \(seed)")
                }
            case 23:
                guard slug == "team" else { continue }
                version += 1
                messageWords.insert("M\(version)")
                await world.editMessage("M\(version)", version: version)
            default:
                guard chance(3) else { continue }
                closeForms()
                signIn += 1
                await world.signIn("u\(signIn)", in: slug)
            }
        }
        while let out = outs.first { await answer(out) }
        await world.server.deliverLate()
        for task in await world.server.tasks where task.post.author == "Bearer u\(signIn)" || signIn == 0 {
            let state = expected["\(signIn)/\(task.post.slug)/\(task.post.message == nil ? "list" : "message")"]
            #expect(told.contains(task.key) || (state?.isInDoubt == true && state?.key == task.post.key), "seed \(seed): \(task.key)")
        }
        // And the key does find it.
        await world.server.releasePosts()
        world.directory.feed(for: channel, authorID: me)?.noteRefused()
        for case let form? in forms where form.isFromMessage {
            #expect(form.hidesTitle == messageWords.contains(form.title), "seed \(seed)")
        }
        closeForms()
        let last = try await open(isMessage: false)
        if let state = expected[place(last)], state.isInDoubt {
            #expect(!last.title.isEmpty && last.notice != nil)
            let count = await world.keys.count
            await world.pressLater(last)
            try #require(await world.keys.count > count, "seed \(seed): the press sent nothing")
            #expect(await world.keys[count] == state.key)
        }
    }
}
