import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"
private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let direct = "0190f5c4-0000-7000-8000-0000000000d1"
private let projectsPath = "/api/workspaces/team/projects"
/// No answer comes.
private let lost = 599
/// The request does not leave the device.
private let offline = 598
/// `Departure` holds the request back.
private let heldBack = 597

private func messageID(_ seq: Int) -> String { String(format: "0190f5c4-0000-7000-9000-%012d", seq) }

private func event(_ name: String, _ argument: String) -> SocketEvent {
    SocketEvent(payload: #"["\#(name)",\#(argument)]"#)!
}

private struct ServerTask: Equatable {
    let number: Int
    let message: Int?
    var title: String
    var status = "TODO"
    var version = 1
    var details = ""
    var author = ada
    var project = "WEB"
    var key: String { "\(project)-\(number)" }

    var plaque: String { #"{"key":"\#(key)","projectKey":"\#(project)","title":"\#(title)","status":"\#(status)"}"# }

    var full: String {
        let id = String(format: "0190f5c4-0000-7000-a000-%012d", number)
        return
            #"{"id":"\#(id)","key":"\#(key)","number":\#(number),"title":"\#(title)","description":"\#(details)","status":"\#(status)","column":{"id":"0190f5c4-0000-7000-b000-000000000001","name":"To do","category":"\#(status)"},"author":{"id":"\#(author)","name":"Ada"},"assignee":null,"version":\#(version),"createdAt":"2026-12-10T10:00:00.000Z","priority":"MEDIUM","dueAt":null,"blockedReason":null}"#
    }

    var created: SocketEvent {
        event(
            "task:created",
            #"{"workspaceSlug":"team","channelId":"\#(channel)","messageId":"\#(messageID(message ?? 0))","task":\#(plaque),"version":\#(version)}"#)
    }

    func updated(workspace: String = "team") -> SocketEvent {
        event("task:updated", #"{"workspaceSlug":"\#(workspace)","task":\#(plaque),"version":\#(version)}"#)
    }
}

/// The server. An answer is made when the request comes, and goes out when the test lets it.
private actor PlaqueServer: ClientTransport {
    enum Kind: String { case page, list, card, create, save, refresh, other }
    struct Held {
        let kind: Kind
        let serial: Int
        let go: CheckedContinuation<Void, Never>
    }

    private(set) var tasks: [ServerTask] = [] {
        didSet { for task in tasks { versions[task.key, default: [:]][task.title] = task.version } }
    }
    /// By key and title: which version had it.
    private(set) var versions: [String: [String: Int]] = [:]
    private(set) var newest: Int
    private var bodies: [Int: String] = [:]
    private var deleted: Set<Int> = []
    private var omitted: Set<Int> = []
    var isMember = true
    var listsProject = true
    var channelRefusal: Int?
    var archived = false
    /// What the POST answers instead, and whether the task is made all the same.
    var createFailure: (status: Int, code: String, stores: Bool)?
    /// The same for a card.
    var cardFailure: (status: Int, code: String)?
    var pageFailure: Int?
    /// The next POSTs find the token expired.
    var expired = 0
    private var holding: Set<Kind> = []
    private(set) var held: [Held] = []
    private(set) var asked: [Kind: Int] = [:]
    private(set) var createBodies: [String] = []
    private(set) var lastCreate = 0
    /// Every request has a number, and those of the reads that were let go say what the app was told.
    private(set) var serial = 0
    private(set) var told: [Int] = []
    private(set) var toldPages: [Int] = []

    init(messages: Int) { newest = messages }

    func update(_ change: @Sendable (isolated PlaqueServer) -> Void) { change(self) }
    func write(_ body: String, at seq: Int) { bodies[seq] = body }
    func delete(_ seq: Int) { deleted.insert(seq) }
    func omit(_ seq: Int) { omitted.insert(seq) }
    func addMessage() -> Int {
        newest += 1
        return newest
    }

    /// Somebody makes a task from a message.
    @discardableResult
    func make(from seq: Int?, _ title: String = "Fix it", details: String = "", author: String = grace, project: String = "WEB") -> ServerTask {
        let task = ServerTask(
            number: (tasks.map(\.number).max() ?? 0) + 1, message: seq, title: title, details: details, author: author,
            project: project)
        tasks.append(task)
        return task
    }

    @discardableResult
    func change(_ number: Int, title: String? = nil, status: String? = nil) -> ServerTask {
        let index = tasks.firstIndex { $0.number == number }!
        tasks[index].version += 1
        if let title { tasks[index].title = title }
        if let status { tasks[index].status = status }
        return tasks[index]
    }

    func drop(_ number: Int) { tasks.removeAll { $0.number == number } }

    func hold(_ kinds: Kind...) { holding.formUnion(kinds) }
    func waiting(_ kind: Kind? = nil) -> Int { held.count { kind == nil || $0.kind == kind } }
    func releaseFirst(_ kind: Kind? = nil) {
        if let index = held.firstIndex(where: { kind == nil || $0.kind == kind }) { held.remove(at: index).go.resume() }
    }
    func release(at index: Int) {
        let one = held.remove(at: index)
        told.append(one.serial)
        if one.kind == .page { toldPages.append(one.serial) }
        one.go.resume()
    }
    /// Lets all go; new requests pass.
    func release() {
        holding = []
        for one in held { one.go.resume() }
        held = []
    }
    func count(_ kind: Kind) -> Int { asked[kind] ?? 0 }

    private func refusal(_ status: Int, _ code: String) -> (Int, String) {
        (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"No"}"#)
    }

    private func message(_ seq: Int) -> String {
        let gone = deleted.contains(seq)
        let own = isMember ? tasks.filter { $0.message == seq } : []
        let plaques = own.isEmpty ? "" : #","tasks":[\#(own.map(\.plaque).joined(separator: ","))]"#
        return wire(seq, version: gone ? 2 : 1, deleted: gone, extra: plaques)
    }

    func wire(_ seq: Int, version: Int = 1, deleted: Bool = false, extra: String = "") -> String {
        let at = deleted ? #""2026-12-10T10:05:00.000Z""# : "null"
        let body = bodies[seq] ?? "hi"
        return
            #"{"id":"\#(messageID(seq))","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"\#(messageID(seq))","body":"\#(body)","createdAt":"2026-12-10T10:00:00.000Z","version":\#(version),"editedAt":null,"deletedAt":\#(at),"deletedByModerator":false\#(extra)}"#
    }

    private func page(_ query: [String: String]) -> String {
        let all = newest == 0 ? [] : Array(1...newest)
        var rows = all
        if let from = query["afterSeq"].flatMap(Int.init) { rows = all.filter { $0 > from } }
        if let to = query["beforeSeq"].flatMap(Int.init) { rows = all.filter { $0 < to } }
        let shown = rows.filter { !omitted.contains($0) }.map(message).joined(separator: ",")
        return #"{"messages":[\#(shown)],"hasMore":false}"#
    }

    private func answer(_ kind: Kind, _ path: String, _ body: String) -> (Int, String) {
        switch kind {
        case .page:
            if let channelRefusal { return refusal(channelRefusal, "channel.not_found") }
            if let pageFailure { return (pageFailure, "{}") }
            let query = URLComponents(string: path)?.queryItems ?? []
            return (200, page(Dictionary(query.map { ($0.name, $0.value ?? "") }, uniquingKeysWith: { $1 })))
        case .list:
            guard isMember else { return refusal(403, "task.read_forbidden") }
            let project = path.split(separator: "/")[4]
            return (200, "[\(tasks.filter { $0.project == project }.map(\.full).joined(separator: ","))]")
        case .card:
            guard isMember else { return refusal(403, "task.read_forbidden") }
            if let cardFailure { return refusal(cardFailure.status, cardFailure.code) }
            guard let task = tasks.first(where: { path.hasSuffix("/\($0.key)") }) else {
                return refusal(404, "task.not_found")
            }
            return (200, task.full)
        case .refresh: return (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
        case .create:
            createBodies.append(body)
            lastCreate = serial
            if expired > 0 {
                expired -= 1
                return refusal(401, "auth.token_expired")
            }
            let json = (try? JSONSerialization.jsonObject(with: Data(body.utf8))) as? [String: Any]
            let source = (json?["sourceMessageId"] as? String).flatMap { Int($0.suffix(12)) }
            func store() -> ServerTask {
                make(
                    from: source, json?["title"] as? String ?? "", details: json?["description"] as? String ?? "",
                    author: ada, project: String(path.split(separator: "/")[4]))
            }
            if let failure = createFailure {
                if failure.stores { _ = store() }
                return refusal(failure.status, failure.code)
            }
            guard isMember else { return refusal(403, "task.write_forbidden") }
            return (201, store().full)
        case .save:
            let json = (try? JSONSerialization.jsonObject(with: Data(body.utf8))) as? [String: Any]
            return (200, change(Int(path.split(separator: "-").last!)!, title: json?["title"] as? String).full)
        case .other: break
        }
        if path == projectsPath {
            func project(_ id: String, _ name: String, _ key: String, _ member: Bool) -> String {
                #"{"id":"0190f5c4-0000-7000-8000-0000000000\#(id)","name":"\#(name)","key":"\#(key)","description":"","canCreateChannel":\#(member)}"#
            }
            let web = listsProject ? [project("a1", "Web", "WEB", isMember)] : []
            return (200, "[\((web + [project("a2", "Ops", "OPS", true), project("a3", "Hr", "HR", false)]).joined(separator: ","))]")
        }
        if path == "\(projectsPath)/WEB/channels" {
            let at = archived ? #""2026-12-10T10:00:00.000Z""# : "null"
            return (200, #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":\#(at),"lastReadSeq":"\#(newest)","unreadCount":0,"mentionCount":0}]"#)
        }
        if path.hasSuffix("/direct-messages"), path.hasPrefix("/api/workspaces/team") {
            return (200, #"[{"channelId":"\#(direct)","peer":{"userId":"\#(grace)","name":"Grace","active":true},"lastReadSeq":"\#(newest)","unreadCount":0,"mentionCount":0}]"#)
        }
        if path.hasSuffix("/pins") { return (200, #"{"pins":[]}"#) }
        if path.hasPrefix("/api/workspaces/") { return (200, "[]") }
        return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        var text = ""
        if let body { text = String(decoding: try await Data(collecting: body, upTo: 1 << 20), as: UTF8.self) }
        let path = request.path ?? ""
        let kind: Kind =
            if path.contains("/messages"), request.method == .get { .page } else if path.hasSuffix("/tasks") {
                request.method == .post ? .create : .list
            } else if path.contains("/tasks/"), request.method == .get { .card } else if request.method == .patch {
                .save
            } else if path == "/api/auth/refresh" { .refresh } else { .other }
        asked[kind, default: 0] += 1
        serial += 1
        let number = serial
        let (status, answer) = answer(kind, path, text)
        if holding.contains(kind) { await withCheckedContinuation { held.append(Held(kind: kind, serial: number, go: $0)) } }
        if status == lost { throw URLError(.timedOut) }
        if status == heldBack { throw NotSentError() }
        if status == offline { throw URLError(.notConnectedToInternet) }
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(asOfApi(status, answer).utf8)))
    }
}

@MainActor
private final class PlaqueWorld {
    let server: PlaqueServer
    let directory: ChannelDirectory
    let realtime: RealtimeStore
    let feed: MessageFeed
    let navigation = AppNavigation()
    let clock = ManualClock()
    let sheetClock = ManualClock()
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))

    init(messages: Int = 3, in channelID: String = channel, prepare: (PlaqueServer) async -> Void = { _ in }) async {
        server = PlaqueServer(messages: messages)
        await prepare(server)
        directory = ChannelDirectory(client: client(server, tokens), clock: clock)
        await directory.load(workspace: "team")
        feed = directory.feed(for: channelID, authorID: ada)!
        realtime = RealtimeStore(
            apiBaseURL: configuration.apiBaseURL, directory: directory, connector: FakeConnector([]),
            currentUserID: { ada }, token: { "a1" }, refreshToken: {})
        await realtime.connect()
        await feed.beginVisit(unread: nil)
        await settle()
    }

    var store: TaskStore { directory.tasks! }
    func hear(_ events: SocketEvent...) async { for one in events { await realtime.handle(one) } }
    func membership(_ name: String) async { await hear(event(name, #"{"workspaceSlug":"team","projectKey":"WEB"}"#)) }

    /// "WEB-1 Fix it TODO"
    func plaques(_ seq: Int) -> [String] {
        guard let row = rows.first(where: { $0.seq == Int64(seq) }) else { return ["no row"] }
        return feed.tasks(of: row).map { "\($0.key) \($0.title) \($0.status)" }
    }

    func waits(_ kind: PlaqueServer.Kind, _ count: Int = 1) async {
        #expect(await until { await self.server.waiting(kind) == count })
    }
    /// Lets everything under way end.
    func settle() async { await quiet(rounds: 15) }

    /// Also those that a closed channel hides: nothing may show under them either.
    var rows: [FeedMessage] { feed.isClosed ? feed.messages : feed.timeline }
    func row(_ seq: Int) -> FeedMessage { rows.first { $0.seq == Int64(seq) }! }
    func sheet(_ seq: Int = 2) throws -> NewTask {
        try #require(
            NewTask(
                directory: directory, feed: feed, message: row(seq), clock: sheetClock))
    }
}

@MainActor
struct TaskPlaquesTests {
    // MARK: a page and events

    /// UL-1053: the sheet starts with the words of the message. Those go with the channel, the reader's stay.
    @Test func theSheetOfAClosedChannelHidesTheMessagesWords() async throws {
        let world = await PlaqueWorld()
        let sheet = try world.sheet()
        #expect(!sheet.hidesTitle && !sheet.hidesDetails)
        let title = sheet.title
        let details = sheet.details
        world.feed.noteRefused()
        #expect(sheet.hidesTitle && sheet.hidesDetails)
        sheet.details = "mine"
        #expect(sheet.hidesTitle && !sheet.hidesDetails && sheet.block == .sourceGone)
        #expect(sheet.title == title)
        sheet.title = "mine too"
        #expect(!sheet.hidesTitle)
        sheet.title = title
        await world.feed.retryOpen()
        #expect(!sheet.hidesTitle && sheet.block == nil && sheet.title == title)
        sheet.details = details
        #expect(!sheet.hidesDetails)
        // Without a message there is nothing to hide.
        let plain = NewTask(store: world.store, projectKey: "WEB")
        world.feed.noteRefused()
        #expect(!plain.hidesTitle && !plain.hidesDetails)
    }

    @Test func aPageBringsThePlaquesInTheOrderOfTheirNumbers() async {
        let world = await PlaqueWorld { server in
            for _ in 1...10 { await server.make(from: 1) }
            await server.make(from: 3, "Other")
        }
        #expect(world.plaques(1).map { $0.prefix { $0 != " " } } == (1...10).map { "WEB-\($0)" })
        #expect(world.plaques(2) == [])
        #expect(world.plaques(3) == ["WEB-11 Other TODO"])
    }

    @Test func anEventAddsAndChangesAPlaqueWithoutARead() async {
        let world = await PlaqueWorld()
        let pages = await world.server.count(.page)
        let made = await world.server.make(from: 2)
        await world.hear(made.created)
        #expect(world.plaques(2) == ["WEB-1 Fix it TODO"])
        await world.hear(await world.server.change(1, title: "Fixed", status: "DONE").updated())
        #expect(world.plaques(2) == ["WEB-1 Fixed DONE"])
        await world.settle()
        #expect(await world.server.count(.page) == pages)
    }

    @Test func aRepeatedOrOlderEventChangesNothing() async {
        let world = await PlaqueWorld()
        let made = await world.server.make(from: 2)
        let newer = await world.server.change(1, title: "Fixed", status: "DONE")
        // The update overtakes the creation.
        await world.hear(newer.updated(), made.created, made.created, made.updated())
        #expect(world.plaques(2) == ["WEB-1 Fixed DONE"])
    }

    @Test func anotherWorkspaceHasItsOwnKeys() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        let other = await world.server.change(1, title: "Theirs", status: "DONE")
        await world.hear(other.updated(workspace: "other"))
        #expect(world.plaques(2) == ["WEB-1 Fix it TODO"])
    }

    @Test func anIdInCapitalsIsTheSameMessage() async {
        let world = await PlaqueWorld()
        await world.server.make(from: 2)
        await world.hear(
            event(
                "task:created",
                #"{"workspaceSlug":"team","channelId":"\#(channel.uppercased())","messageId":"\#(messageID(2).uppercased())","task":{"key":"WEB-1","projectKey":"WEB","title":"Fix it","status":"PARKED"},"version":1}"#))
        #expect(world.plaques(2) == ["WEB-1 Fix it PARKED"])
        #expect(world.feed.tasks(of: world.row(2)).first?.statusKind == .unknown)
    }

    /// The page was read before the events, and comes after them.
    @Test func aPageAskedBeforeAnEventDoesNotUndoIt() async {
        let world = await PlaqueWorld { await $0.make(from: 1) }
        await world.server.hold(.page)
        let load = Task { await world.feed.loadLatest() }
        await world.waits(.page)
        await world.hear(
            await world.server.change(1, title: "Newer").updated(), await world.server.make(from: 2, "New").created)
        await world.server.release()
        _ = await load.value
        #expect(world.plaques(1) == ["WEB-1 Newer TODO"])
        #expect(world.plaques(2) == ["WEB-2 New TODO"])
    }

    @Test func aPageAskedAfterTheEventsIsTheTruth() async {
        let world = await PlaqueWorld { await $0.make(from: 1) }
        await world.hear(await world.server.make(from: 2).created)
        await world.server.drop(2)
        // Its event was lost.
        await world.server.change(1, title: "Newer", status: "REVIEW")
        await world.feed.loadLatest()
        #expect(world.plaques(1) == ["WEB-1 Newer REVIEW"])
        #expect(world.plaques(2) == [])
    }

    /// Of two pages the one asked later counts, whichever comes last.
    @Test func anOlderPageComesLast() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        let ledger = world.store.unsaved.ledger
        let tasks = world.feed.tasks
        let before = ledger.moment
        await world.hear(await world.server.make(from: 3).created)
        let newer = MessageTask(key: "WEB-1", projectKey: "WEB", title: "New", status: "DONE")
        tasks.take([newer], of: messageID(2), asked: ledger.moment)
        tasks.take([], of: messageID(2), asked: before)
        #expect(world.plaques(2) == ["WEB-1 New DONE"])
    }

    @Test func aTaskOfAMessageThatIsNotHereYetWaitsForIt() async {
        let world = await PlaqueWorld()
        let seq = await world.server.addMessage()
        await world.hear(await world.server.make(from: seq).created)
        await world.hear(event("message:new", #"{"message":\#(await world.server.wire(seq))}"#))
        #expect(world.plaques(seq) == ["WEB-1 Fix it TODO"])
    }

    /// Answers and events about the message leave the tasks out, which is not "none".
    @Test func anEditKeepsThePlaquesAndADeletionHidesThem() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        await world.hear(event("message:updated", #"{"message":\#(await world.server.wire(2, version: 2))}"#))
        #expect(world.plaques(2) == ["WEB-1 Fix it TODO"])
        await world.server.delete(2)
        await world.hear(event("message:deleted", #"{"message":\#(await world.server.wire(2, version: 3, deleted: true))}"#))
        #expect(world.plaques(2) == [])
        await world.feed.loadLatest()
        #expect(world.plaques(2) == [])
    }

    // MARK: the order of the questions, one by one

    /// A ledger and the tasks of a channel with one message, without a server.
    private func parts() -> (TaskLedger, ChannelTasks) {
        let ledger = TaskLedger()
        return (ledger, ChannelTasks(ledger: ledger))
    }
    private func plaque(_ title: String) -> MessageTask {
        MessageTask(key: "WEB-1", projectKey: "WEB", title: title, status: "TODO")
    }
    private func answer(_ title: String, _ version: Int) -> TaskItem {
        item(ServerTask(number: 1, message: nil, title: title, version: version))
    }

    /// Version 3 is newer than the event's 2, and the event already beats the page.
    @Test func aNewerVersionCountsAsMuchAsTheEventBeforeIt() {
        let (ledger, tasks) = parts()
        let list = ledger.tick()
        let page = ledger.tick()
        ledger.hear(plaque("two"), version: 2)
        ledger.learn(answer("three", 3), asked: list)
        tasks.take([plaque("one")], of: "m", asked: page)
        #expect(tasks.shown("m").map(\.title) == ["three"])
    }

    /// The project can be read again, which says nothing of a page from before it was lost.
    @Test func aPageFromBeforeTheLossStaysHiddenAfterIt() {
        let (ledger, tasks) = parts()
        let page = ledger.tick()
        ledger.lose("WEB")
        ledger.learn(answer("now", 2), asked: ledger.tick())
        tasks.take([plaque("old")], of: "m", asked: page)
        #expect(tasks.shown("m").isEmpty)
        tasks.take([plaque("now")], of: "m", asked: ledger.tick())
        #expect(tasks.shown("m").map(\.title) == ["now"])
    }

    @Test func aReadFromBeforeTheLossDoesNotEndIt() {
        let (ledger, tasks) = parts()
        tasks.begin("m")
        let (page, list) = (ledger.tick(), ledger.tick())
        ledger.lose("WEB")
        tasks.take([plaque("old")], of: "other", asked: page)
        ledger.learn(answer("old", 1), asked: list)
        ledger.hear(plaque("new"), version: 2)
        tasks.add("WEB-1", to: "m", asked: nil)
        #expect(tasks.shown("m").isEmpty)
        // Its list is read again: the project is back, and the event was heard after the loss.
        ledger.learn(answer("new", 2), asked: ledger.tick())
        #expect(tasks.shown("m").map(\.title) == ["new"])
    }

    @Test func aPageFromBeforeARefusalOfTheChannelIsNotTaken() {
        let (ledger, tasks) = parts()
        let page = ledger.tick()
        tasks.refuse()
        tasks.take([plaque("old")], of: "m", asked: page)
        #expect(tasks.shown("m").isEmpty)
    }

    /// Two answers with one version can differ in the column.
    @Test(arguments: [true, false]) func ofOneVersionTheAnswerAskedLaterCounts(comesLast: Bool) {
        let (ledger, tasks) = parts()
        tasks.take([plaque("page")], of: "m", asked: ledger.tick())
        let (earlier, later) = (ledger.tick(), ledger.tick())
        let answers = [(answer("earlier", 2), earlier), (answer("later", 2), later)]
        for (item, asked) in comesLast ? answers : answers.reversed() { ledger.learn(item, asked: asked) }
        #expect(tasks.shown("m").map(\.title) == ["later"])
    }

    /// After a refusal a message that comes by itself is no proof that the channel was read.
    @Test func aMessageThatComesByItselfAfterARefusalWaitsForAPage() {
        let (ledger, tasks) = parts()
        let before = ledger.tick()
        tasks.refuse()
        ledger.hear(plaque("new"), version: 1)
        tasks.add("WEB-1", to: "m", asked: nil)
        #expect(!tasks.begin("m"))
        #expect(tasks.shown("m").isEmpty)
        // A page from before says nothing.
        tasks.noteRead(asked: before)
        #expect(!tasks.begin("m"))
        // An empty one is a page too.
        tasks.noteRead(asked: ledger.tick())
        #expect(tasks.begin("m"))
        #expect(tasks.shown("m").map(\.title) == ["new"])
    }

    // MARK: other answers about a task

    @Test func aListThatIsNewerChangesThePlaque() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        // Its event was lost.
        await world.server.change(1, title: "Newer", status: "DONE")
        await world.store.readList("WEB").value
        #expect(world.plaques(2) == ["WEB-1 Newer DONE"])
    }

    @Test func aSaveOnTheCardChangesThePlaque() async throws {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        await world.store.readList("WEB").value
        // The page is newer than all that was asked before the save.
        await world.feed.loadLatest()
        // The answer alone tells it: the read after the save is slow.
        await world.server.hold(.card, .list)
        let route = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")
        await world.store.save(.title("Saved"), of: route, seen: try #require(world.store.item(route)))?.value
        #expect(world.plaques(2) == ["WEB-1 Saved TODO"])
        await world.server.release()
    }

    /// A list asked before the page and in after it says another thing: the page's stays, and is read again.
    @Test func anAnswerAskedBeforeThePageDoesNotTurnItBack() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        await world.server.hold(.list)
        let list = world.store.readList("WEB")
        await world.waits(.list)
        await world.hear(await world.server.make(from: 3).created)
        // Two changes whose events were lost.
        await world.server.change(1, title: "Newer")
        await world.feed.loadLatest()
        #expect(world.plaques(2) == ["WEB-1 Newer TODO"])
        let pages = await world.server.count(.page)
        await world.server.hold(.page)
        await world.server.releaseFirst(.list)
        await world.waits(.page)
        #expect(world.plaques(2) == ["WEB-1 Newer TODO"])
        await world.server.release()
        await list.value
        await world.settle()
        #expect(world.plaques(2) == ["WEB-1 Newer TODO"])
        #expect(await world.server.count(.page) == pages + 1)
    }

    /// The doubted message is not in the page that was to settle it: it is not asked for again and again.
    @Test func aDoubtedMessageThatIsNotThereEndsTheReads() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        let ledger = world.store.unsaved.ledger
        await world.server.omit(2)
        world.store.unsaved.note(item(await world.server.change(1, title: "Other")), asked: 0)
        let pages = await world.server.count(.page)
        ledger.settle()
        await world.settle()
        #expect(await world.server.count(.page) == pages + 1)
        #expect(world.feed.unverifiedSeqsForTests.isEmpty)
    }

    private func item(_ task: ServerTask) -> TaskItem {
        TaskItem(
            id: "1", key: task.key, number: task.number, title: task.title, description: "",
            column: TaskColumn(id: "c", name: "c", category: task.status), authorID: ada, authorName: "Ada",
            assignee: nil, priority: "LOW", dueAt: nil, createdAt: .now, version: task.version)
    }

    // MARK: losses

    @Test func aLostProjectTakesItsPlaquesUntilAPageAskedLater() async {
        let world = await PlaqueWorld { server in
            await server.make(from: 2)
            await server.make(from: 2, "Ops task", project: "OPS")
        }
        await world.server.hold(.page)
        let load = Task { await world.feed.loadLatest() }
        await world.waits(.page)
        await world.server.update { $0.isMember = false }
        await world.membership("project:removed")
        #expect(world.plaques(2) == ["OPS-2 Ops task TODO"])
        // From before the loss.
        await world.server.releaseFirst(.page)
        _ = await load.value
        #expect(world.plaques(2) == ["OPS-2 Ops task TODO"])
        await world.hear(await world.server.change(1, title: "Late").updated())
        #expect(world.plaques(2) == ["OPS-2 Ops task TODO"])

        await world.server.update { $0.isMember = true }
        await world.server.release()
        await world.membership("project:added")
        #expect(await until { world.plaques(2) == ["WEB-1 Late TODO", "OPS-2 Ops task TODO"] })
    }

    /// The word of the removal was old: the rows are read again by themselves, once.
    @Test func aRemovalThatIsNotTrueAnyMoreIsPutRightByTheServer() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        let pages = await world.server.count(.page)
        await world.membership("project:removed")
        #expect(await until { world.plaques(2) == ["WEB-1 Fix it TODO"] })
        await world.settle()
        #expect(await world.server.count(.page) == pages + 1)
    }

    /// The workspace is refused to a request elsewhere, and the pages do not go through.
    @Test func aRefusedWorkspaceTakesThePlaquesUntilAPageAskedLater() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        #expect(world.plaques(2).count == 1)
        await world.server.hold(.page)
        let load = Task { await world.feed.loadLatest() }
        await world.waits(.page)
        world.store.workspaceRefused(askedAt: SavedOrder.next())
        #expect(world.plaques(2) == [])
        // From before the refusal.
        await world.server.releaseFirst(.page)
        _ = await load.value
        #expect(world.plaques(2) == [])
        await world.waits(.page)
        await world.server.release()
        #expect(await until { world.plaques(2) == ["WEB-1 Fix it TODO"] })
    }

    /// The rows were read once after the refusal, and that failed: they are read when the workspace is back.
    @Test func thePlaquesAreBackWithTheWorkspace() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        await world.server.hold(.page)
        world.store.workspaceRefused(askedAt: SavedOrder.next())
        await world.waits(.page)
        // Refused again: the page that is out was asked for before that.
        world.store.workspaceRefused(askedAt: SavedOrder.next())
        await world.server.release()
        await world.settle()
        #expect(world.plaques(2) == [] && world.store.isRefused)
        let pages = await world.server.count(.page)
        await world.store.myWork.readTasks().value
        #expect(!world.store.isRefused)
        #expect(await until { world.plaques(2) == ["WEB-1 Fix it TODO"] })
        await world.settle()
        #expect(await world.server.count(.page) == pages + 1)
    }

    /// The page of the messages still fails: an event tells which task there is, not that the reader may see it.
    @Test func anEventAfterARefusalOfTheWorkspaceShowsNothingBeforeAPage() async {
        let world = await PlaqueWorld()
        await world.server.update { $0.pageFailure = 503 }
        world.store.workspaceRefused(askedAt: SavedOrder.next())
        await world.hear(await world.server.make(from: 2).created)
        // A message that comes by itself has no page either.
        let seq = await world.server.addMessage()
        await world.hear(event("message:new", #"{"message":\#(await world.server.wire(seq))}"#))
        await world.hear(await world.server.make(from: seq, "New").created)
        await world.settle()
        #expect(world.plaques(2) == [] && world.plaques(seq) == [])
        // The workspace is back by another read, which is no page.
        await world.store.myWork.readTasks().value
        await world.settle()
        #expect(!world.store.isRefused && world.plaques(2) == [] && world.plaques(seq) == [])
        await world.server.update { $0.pageFailure = nil }
        #expect(await until {
            world.clock.advance(by: .seconds(60))
            return world.plaques(2) == ["WEB-1 Fix it TODO"] && world.plaques(seq) == ["WEB-2 New TODO"]
        })
        await world.settle()
        // From here an event is enough again.
        let pages = await world.server.count(.page)
        let next = await world.server.addMessage()
        await world.hear(event("message:new", #"{"message":\#(await world.server.wire(next))}"#))
        await world.hear(await world.server.make(from: next, "Next").created)
        #expect(world.plaques(next) == ["WEB-3 Next TODO"])
        await world.settle()
        #expect(await world.server.count(.page) == pages)
    }

    /// The message had no task, so nothing of it was read again when the workspace came back.
    @Test func anEventAfterTheReturnOfTheWorkspaceAsksForThePage() async {
        let world = await PlaqueWorld()
        world.store.workspaceRefused(askedAt: SavedOrder.next())
        await world.store.myWork.readTasks().value
        await world.settle()
        #expect(!world.store.isRefused)
        let pages = await world.server.count(.page)
        await world.hear(await world.server.make(from: 2).created)
        #expect(await until { world.plaques(2) == ["WEB-1 Fix it TODO"] })
        await world.settle()
        #expect(await world.server.count(.page) == pages + 1)
    }

    @Test func aProjectMissingInTheListTakesItsPlaques() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        await world.server.update { ($0.isMember, $0.listsProject) = (false, false) }
        await world.server.hold(.page)
        await world.directory.load(workspace: "team")
        #expect(world.store.lists.isEmpty)
        #expect(world.plaques(2) == [])
        await world.server.release()
    }

    /// The same in a direct message, which stays when the project goes.
    @Test func aProjectMissingInTheListTakesItsPlaquesFromAConversation() async {
        let world = await PlaqueWorld(in: direct) { await $0.make(from: 2) }
        #expect(world.plaques(2).count == 1)
        await world.server.update { ($0.isMember, $0.listsProject) = (false, false) }
        await world.server.hold(.page)
        await world.directory.load(workspace: "team")
        #expect(world.feed.canSend)
        #expect(world.plaques(2) == [])
        await world.server.release()
    }

    @Test func aRefusedCardTakesThePlaquesOfItsProject() async {
        let world = await PlaqueWorld { server in
            await server.make(from: 1)
            await server.make(from: 2)
        }
        await world.server.update { $0.isMember = false }
        await world.store.readCard(TaskRoute(projectKey: "WEB", taskKey: "WEB-1")).value
        #expect(world.plaques(1) == [] && world.plaques(2) == [])
        await world.settle()
        #expect(world.plaques(1) == [] && world.plaques(2) == [])
    }

    @Test func aTaskThatIsNotThereTakesItsPlaqueOnly() async {
        let world = await PlaqueWorld { server in
            await server.make(from: 2)
            await server.make(from: 2, "Second")
        }
        await world.server.hold(.page)
        await world.server.update { $0.cardFailure = (404, "task.not_found") }
        await world.store.readCard(TaskRoute(projectKey: "WEB", taskKey: "WEB-1")).value
        #expect(world.plaques(2) == ["WEB-2 Second TODO"])
        // The server still has it on the message.
        await world.server.release()
        #expect(await until { world.plaques(2).count == 2 })
    }

    /// Nothing of the project was read since it was lost, so the event alone does not show it.
    @Test func aTaskOfALostProjectAsksThePage() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        await world.server.update { $0.isMember = false }
        await world.membership("project:removed")
        await world.settle()
        #expect(world.plaques(2) == [])
        await world.server.update { $0.isMember = true }
        await world.server.hold(.page)
        await world.hear(await world.server.make(from: 2, "New").created)
        #expect(world.plaques(2) == [])
        await world.server.release()
        #expect(await until { world.plaques(2) == ["WEB-1 Fix it TODO", "WEB-2 New TODO"] })
    }

    @Test func aRefusedChannelShowsNoneUntilAPageAskedLater() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        await world.server.update { $0.channelRefusal = 403 }
        await world.feed.loadLatest()
        #expect(world.feed.accessRefused)
        #expect(world.plaques(2) == [])
        await world.hear(await world.server.make(from: 2, "New").created)
        #expect(world.plaques(2) == [])
        // The feed's own check is refused as well.
        await world.settle()
        await world.server.update { $0.channelRefusal = nil }
        await world.feed.loadLatest()
        #expect(world.plaques(2) == ["WEB-1 Fix it TODO", "WEB-2 New TODO"])
    }

    @Test func aChannelThatIsNotListedShowsNoneUntilItIsRead() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        world.feed.suspend()
        #expect(world.plaques(2) == [])
        world.feed.resume()
        #expect(await until { world.plaques(2) == ["WEB-1 Fix it TODO"] })
    }

    /// The page is on its way when a message and its task come by event.
    @Test func aNewMessageAfterTheReturnOfTheChannelWaitsForThePage() async {
        let world = await PlaqueWorld()
        world.feed.suspend()
        await world.server.hold(.page)
        world.feed.resume()
        await world.waits(.page)
        let seq = await world.server.addMessage()
        await world.hear(event("message:new", #"{"message":\#(await world.server.wire(seq))}"#))
        await world.hear(await world.server.make(from: seq).created)
        #expect(world.plaques(seq) == [])
        await world.server.release()
        #expect(await until { world.plaques(seq) == ["WEB-1 Fix it TODO"] })
        #expect(await until { world.feed.unverifiedSeqsForTests.isEmpty })
        await world.settle()

        // The channel was read: from here an event is enough again.
        let pages = await world.server.count(.page)
        let next = await world.server.addMessage()
        await world.hear(event("message:new", #"{"message":\#(await world.server.wire(next))}"#))
        await world.hear(await world.server.make(from: next, "Next").created)
        #expect(world.plaques(next) == ["WEB-2 Next TODO"])
        await world.settle()
        #expect(await world.server.count(.page) == pages)
    }

    /// A mark succeeds after a refusal, so the channel is open again. The page that reads the rows is on its way
    /// and does not have the message that comes now.
    @Test func aNewMessageThatThePageOnItsWayDoesNotHaveIsReadToo() async {
        let world = await PlaqueWorld()
        await world.server.hold(.page)
        world.feed.noteRefused()
        await world.waits(.page)
        world.feed.noteGranted(askedAt: SavedOrder.next())
        let seq = await world.server.addMessage()
        await world.hear(event("message:new", #"{"message":\#(await world.server.wire(seq))}"#))
        await world.hear(await world.server.make(from: seq).created)
        #expect(world.plaques(seq) == [])
        await world.server.release()
        #expect(await until { world.plaques(seq) == ["WEB-1 Fix it TODO"] })
    }

    /// The directory let the feed go: nothing reaches it any more.
    @Test func aFeedThatWasLeftShowsNone() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        #expect(world.plaques(2).count == 1)
        world.feed.retire()
        #expect(world.plaques(2) == [])
    }

    /// What went past while the socket was down is read after it.
    @Test func aReconnectReadsTheRowsAgain() async {
        let world = await PlaqueWorld { await $0.make(from: 1) }
        await world.server.change(1, title: "Changed")
        await world.server.make(from: 2, "Missed")
        world.directory.noteDisconnected()
        world.directory.noteReconnected()
        await world.feed.catchUp()
        #expect(await until { world.plaques(1) == ["WEB-1 Changed TODO"] && world.plaques(2) == ["WEB-2 Missed TODO"] })
    }

    @Test(arguments: [429, 503, offline]) func aFailedReadIsTriedAfterAPauseOnly(status: Int) async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        await world.server.update { $0.pageFailure = status }
        let pages = await world.server.count(.page)
        await world.membership("project:removed")
        await world.settle()
        #expect(await world.server.count(.page) == pages + 1)
        #expect(world.plaques(2) == [])
        await world.server.update { $0.pageFailure = nil }
        #expect(await until { world.clock.waiting > 0 })
        world.clock.advance(by: .seconds(60))
        #expect(await until { world.plaques(2) == ["WEB-1 Fix it TODO"] })
    }

    /// The handler takes the next event while the reads of this one are out.
    @Test func anEventWaitsForNoRead() async {
        let world = await PlaqueWorld { await $0.make(from: 2) }
        await world.store.readList("WEB").value
        await world.server.hold(.page, .list)
        await world.membership("project:removed")
        await world.hear(await world.server.make(from: 3).created)
        await world.server.release()
    }

    @Test func aTaskFromAMessageComesIntoTheLoadedList() async {
        let world = await PlaqueWorld()
        await world.store.readList("WEB").value
        await world.hear(await world.server.make(from: 2).created)
        #expect(await until { world.store.lists["WEB"]?.items?.map(\.key) == ["WEB-1"] })
    }

    @Test func aPlaqueUnderARowMovesTheEnd() {
        let row = FeedMessage(id: "a", clientMsgId: "a", seq: 1, authorId: grace, body: "", createdAt: .now)
        func lines(_ count: Int) -> FeedRowLines {
            FeedRowLines([row], reactions: { _ in [] }) { _ in
                (0..<count).map { MessageTask(key: "WEB-\($0)", projectKey: "WEB", title: "", status: "TODO") }
            }
        }
        #expect(lines(2).grew(since: lines(1)))
        #expect(!lines(1).grew(since: lines(1)))
        #expect(!lines(0).grew(since: lines(1)))
    }

    // MARK: the sheet

    @Test func theSheetStartsWithTheMessageAndTheProjectOfItsChannel() async throws {
        let world = await PlaqueWorld { await $0.write("**Bug:** login\\nsteps", at: 2) }
        let sheet = try world.sheet()
        #expect(sheet.title == "Bug: login")
        #expect(sheet.details == "**Bug:** login\nsteps")
        #expect(sheet.projectKey == "WEB")
        #expect(sheet.projects.map(\.key) == ["WEB", "OPS"])
    }

    @Test func aTaskIsMadeFromTheMessageAndTheReaderStays() async throws {
        let world = await PlaqueWorld { await $0.write("Fix it", at: 2) }
        world.navigation.open(channel: channel)
        let sheet = try world.sheet()
        #expect(await sheet.submit(opening: world.navigation))
        #expect(await world.server.createBodies.first?.contains(messageID(2)) == true)
        #expect(world.plaques(2) == ["WEB-1 Fix it TODO"])
        #expect(world.navigation.madeTask == TaskRoute(projectKey: "WEB", taskKey: "WEB-1"))
        #expect(world.navigation.section == .chats && world.navigation.tasksPath.isEmpty)
        #expect(world.store.item(TaskRoute(projectKey: "WEB", taskKey: "WEB-1"))?.title == "Fix it")
        // Its own event, after the answer.
        await world.hear(await world.server.tasks[0].created)
        #expect(world.plaques(2) == ["WEB-1 Fix it TODO"])
        world.navigation.open(task: TaskRoute(projectKey: "WEB", taskKey: "WEB-1"))
        #expect(world.navigation.madeTask == nil)
    }

    /// The event, and a change of the task, are faster than the answer, which says version 1.
    @Test func theEventsComeBeforeTheAnswer() async throws {
        let world = await PlaqueWorld { await $0.write("Fix it", at: 2) }
        await world.server.hold(.create)
        let sheet = try world.sheet()
        let submit = Task { await sheet.submit(opening: world.navigation) }
        await world.waits(.create)
        await world.hear(await world.server.tasks[0].created)
        #expect(world.plaques(2) == ["WEB-1 Fix it TODO"])
        await world.hear(await world.server.change(1, status: "DONE").updated())
        await world.server.release()
        #expect(await submit.value)
        #expect(world.plaques(2) == ["WEB-1 Fix it DONE"])
    }

    /// A page asked after the POST went out has a newer copy, whose event was lost.
    @Test func aLateAnswerDoesNotTurnAPageBack() async throws {
        let world = await PlaqueWorld { await $0.write("Fix it", at: 2) }
        await world.server.hold(.create)
        let sheet = try world.sheet()
        let submit = Task { await sheet.submit(opening: world.navigation) }
        await world.waits(.create)
        await world.server.hold(.list)
        await world.server.change(1, status: "DONE")
        await world.feed.loadLatest()
        // A third version has no event either: the answer that contradicts the page asks for another one.
        await world.server.change(1, status: "REVIEW")
        await world.server.hold(.page)
        await world.server.releaseFirst(.create)
        #expect(await submit.value)
        #expect(world.plaques(2) == ["WEB-1 Fix it DONE"])
        await world.waits(.page)
        await world.server.releaseFirst(.page)
        #expect(await until { world.plaques(2) == ["WEB-1 Fix it REVIEW"] })
        await world.server.release()
    }

    @Test func aPageWithoutTheTaskThatWasAskedBeforeTheAnswerKeepsIt() async throws {
        let world = await PlaqueWorld { await $0.write("Fix it", at: 2) }
        await world.server.hold(.page)
        let load = Task { await world.feed.loadLatest() }
        await world.waits(.page)
        let sheet = try world.sheet()
        #expect(await sheet.submit(opening: world.navigation))
        await world.server.release()
        _ = await load.value
        #expect(world.plaques(2) == ["WEB-1 Fix it TODO"])
    }

    @Test func inADirectMessageTheProjectIsPicked() async throws {
        let world = await PlaqueWorld(in: direct)
        let sheet = try world.sheet()
        #expect(sheet.projectKey == nil)
        #expect(await !sheet.submit(opening: world.navigation))
        #expect(sheet.failure == .projectRequired)
        sheet.pick("OPS")
        #expect(sheet.failure == nil)
        #expect(await sheet.submit(opening: world.navigation))
        #expect(world.navigation.madeTask == TaskRoute(projectKey: "OPS", taskKey: "OPS-1"))
        #expect(world.plaques(2) == ["OPS-1 hi TODO"])
    }

    @Test func aRefusalBelongsToItsProject() async throws {
        let world = await PlaqueWorld()
        await world.server.update { $0.createFailure = (403, "task.write_forbidden", false) }
        let sheet = try world.sheet()
        sheet.title = "Mine"
        #expect(await !sheet.submit(opening: world.navigation))
        #expect(sheet.failure == .forbidden)
        sheet.pick("OPS")
        #expect(sheet.failure == nil && sheet.title == "Mine")
        await world.server.update { $0.createFailure = nil }
        #expect(await sheet.submit(opening: world.navigation))
    }

    @Test func aProjectThatIsNotOfferedAnyMoreIsNotSentTo() async throws {
        let world = await PlaqueWorld()
        let sheet = try world.sheet()
        await world.server.update { $0.isMember = false }
        await world.directory.load(workspace: "team")
        #expect(sheet.projectKey == nil)
        #expect(await !sheet.submit(opening: world.navigation))
        #expect(sheet.failure == .projectRequired)
        #expect(await world.server.count(.create) == 0)
    }

    @Test func aMessageDeletedMeanwhileSendsNothingAndKeepsTheText() async throws {
        let world = await PlaqueWorld()
        let sheet = try world.sheet()
        sheet.title = "Typed"
        await world.hear(event("message:deleted", #"{"message":\#(await world.server.wire(2, version: 2, deleted: true))}"#))
        #expect(sheet.block == .sourceGone)
        #expect(await !sheet.submit(opening: world.navigation))
        #expect(await world.server.count(.create) == 0)
        #expect(sheet.title == "Typed")
    }

    @Test func aLostChannelSendsNothing() async throws {
        let world = await PlaqueWorld()
        let sheet = try world.sheet()
        await world.hear(event("channel:removed", #"{"workspaceSlug":"team","channelIds":["\#(channel)"]}"#))
        #expect(sheet.block == .sourceGone)
        #expect(await !sheet.submit(opening: world.navigation))
        #expect(await world.server.count(.create) == 0)
    }

    /// The web takes the action away in an archive. What was typed stays, and the end of the archive lets it go.
    @Test func anArchivedChannelSendsNothingAndKeepsTheText() async throws {
        let world = await PlaqueWorld()
        await world.store.readList("WEB").value
        let sheet = try world.sheet()
        sheet.title = "Typed"
        #expect(sheet.block == nil)
        await world.server.update { $0.archived = true }
        await world.directory.load(workspace: "team")
        #expect(sheet.block == .channelArchived)
        #expect(await !sheet.submit(opening: world.navigation))
        #expect(await world.server.count(.create) == 0)
        #expect(sheet.title == "Typed")
        await world.server.update { $0.archived = false }
        await world.directory.load(workspace: "team")
        #expect(sheet.block == nil)
        #expect(await sheet.submit(opening: world.navigation))
    }

    /// The server looks for the task before it looks at the message, so the repeat finds it (UL-1062).
    @Test func anUnclearPressIsRepeatedInAnArchivedChannel() async throws {
        let world = await PlaqueWorld()
        await world.server.update { $0.createFailure = (lost, "", true) }
        let sheet = try world.sheet()
        #expect(await !sheet.submit(opening: world.navigation))
        await world.server.update { $0.archived = true }
        await world.directory.load(workspace: "team")
        #expect(sheet.block == nil && sheet.canSubmit)
        #expect(sheet.notice == .mayHaveBeenCreated)
        #expect(await !sheet.submit(opening: world.navigation))
        #expect(await world.server.count(.create) == 2)
    }

    /// The token was too old, and the message, its channel or the workspace went while a new one was fetched.
    @Test(arguments: ["deleted", "removed", "archived", "workspace", "return", "nothing"])
    func theRepeatAfterAnOldTokenChecksTheMessageAgain(loss: String) async throws {
        let world = await PlaqueWorld()
        await world.store.readList("WEB").value
        await world.server.update { $0.expired = 1 }
        await world.server.hold(.refresh)
        let sheet = try world.sheet()
        sheet.title = "Typed"
        let submit = Task { await sheet.submit(opening: world.navigation) }
        await world.waits(.refresh)
        switch loss {
        case "deleted":
            await world.hear(event("message:deleted", #"{"message":\#(await world.server.wire(2, version: 2, deleted: true))}"#))
        case "removed":
            await world.hear(event("channel:removed", #"{"workspaceSlug":"team","channelIds":["\#(channel)"]}"#))
        case "archived":
            await world.server.update { $0.archived = true }
            await world.directory.load(workspace: "team")
        case "workspace": await world.directory.load(workspace: "other")
        case "return":
            await world.directory.load(workspace: "other")
            await world.directory.load(workspace: "team")
        default: break
        }
        await world.server.release()
        #expect(await submit.value == (loss == "nothing"))
        #expect(await world.server.count(.create) == (loss == "nothing" ? 2 : 1))
        #expect(await world.server.tasks.count == (loss == "nothing" ? 1 : 0))
        #expect(sheet.title == "Typed" && !sheet.isLocked)
        // The reason is on the sheet, and nothing says that a task may exist.
        #expect(sheet.failure == nil)
        if loss == "deleted" || loss == "removed" { #expect(sheet.block == .sourceGone) }
        if loss == "archived" { #expect(sheet.block == .channelArchived) }
    }

    /// The sheet of a message no longer offers the picked project when it is lost. The task that waits for a token was
    /// written for it all the same.
    @Test(arguments: [true, false])
    func theRepeatAfterAnOldTokenDoesNotLeaveForALostProject(isListed: Bool) async throws {
        let world = await PlaqueWorld(in: direct)
        await world.server.update { $0.expired = 1 }
        await world.server.hold(.refresh)
        let sheet = try world.sheet()
        sheet.title = "Typed"
        sheet.pick("WEB")
        let submit = Task { await sheet.submit(opening: world.navigation) }
        await world.waits(.refresh)
        await world.server.update { ($0.isMember, $0.listsProject) = (false, isListed) }
        await world.directory.load(workspace: "team")
        #expect(sheet.projectKey == nil && world.store.block(of: "WEB") != nil)
        await world.server.release()
        #expect(await !submit.value)
        #expect(await world.server.count(.create) == 1)
        // The message can be read, so another project can be picked. The reason is the lost one.
        #expect(sheet.title == "Typed" && sheet.block == nil && sheet.failure == (isListed ? .forbidden : .projectGone))
        await world.server.update { $0.isMember = true }
        sheet.pick("OPS")
        #expect(sheet.failure == nil)
        #expect(await sheet.submit(opening: world.navigation))
        #expect(await world.server.tasks.map(\.project) == ["OPS"])
    }

    /// It was gone when the repeat was to leave, and is there again when the sheet hears of it.
    @Test func aRepeatThatWasHeldBackSaysSoWhenItsReasonIsOver() async throws {
        let world = await PlaqueWorld()
        await world.store.readList("WEB").value
        let sheet = try world.sheet()
        await world.server.update { $0.createFailure = (heldBack, "", false) }
        #expect(await !sheet.submit(opening: world.navigation))
        #expect(sheet.block == nil && sheet.failure == .refused)
    }

    /// Without a message there is nothing that can go.
    @Test func anOrdinaryTaskIsRepeatedAfterAnOldToken() async throws {
        let world = await PlaqueWorld()
        await world.store.readList("WEB").value
        await world.server.update { ($0.expired, $0.archived) = (1, true) }
        await world.server.hold(.refresh)
        let sheet = NewTask(store: world.store, projectKey: "WEB", clock: world.sheetClock)
        sheet.title = "Plain"
        let submit = Task { await sheet.submit(opening: world.navigation) }
        await world.waits(.refresh)
        await world.directory.load(workspace: "team")
        await world.server.release()
        #expect(await submit.value)
        #expect(await world.server.count(.create) == 2)
    }

    /// The answer is of the workspace that was left: its banner has no place in this one.
    @Test func anAnswerInAnotherWorkspaceShowsNoBanner() async throws {
        let world = await PlaqueWorld()
        await world.server.hold(.create)
        let sheet = try world.sheet()
        let submit = Task { await sheet.submit(opening: world.navigation) }
        await world.waits(.create)
        await world.directory.load(workspace: "other")
        await world.server.release()
        #expect(await !submit.value)
        #expect(world.navigation.madeTask == nil)
    }

    @Test(arguments: [true, false]) func theBannerGoesWithItsProjectOrTask(project: Bool) async throws {
        let world = await PlaqueWorld()
        #expect(await (try world.sheet()).submit(opening: world.navigation))
        let route = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")
        #expect(world.navigation.madeTask(in: world.store) == route)
        if project {
            await world.server.update { $0.isMember = false }
            await world.membership("project:removed")
        } else {
            await world.server.update { $0.cardFailure = (404, "task.not_found") }
            await world.store.readCard(route).value
        }
        #expect(world.navigation.madeTask(in: world.store) == nil)
        #expect(world.navigation.madeTask(in: nil) == nil)
    }

    @Test func theServerRefusesTheMessage() async throws {
        let world = await PlaqueWorld()
        await world.server.update { $0.createFailure = (403, "task.source_message_forbidden", false) }
        let sheet = try world.sheet()
        #expect(await !sheet.submit(opening: world.navigation))
        #expect(sheet.failure == .sourceGone)
        // Not the project's fault.
        sheet.pick("OPS")
        #expect(sheet.failure == .sourceGone)
    }

    /// The task was made and nobody said so: the plaque comes with the event, which ends no doubt of the sheet.
    @Test(arguments: [lost, 503]) func aLostAnswerKeepsTheSheet(status: Int) async throws {
        let world = await PlaqueWorld { await $0.write("Fix it", at: 2) }
        await world.server.update { $0.createFailure = (status, "server.internal", false) }
        let sheet = try world.sheet()
        #expect(await !sheet.submit(opening: world.navigation))
        #expect(sheet.notice == .mayHaveBeenCreated && !sheet.isLocked)
        #expect(await world.server.count(.create) == 1)

        await world.hear(await world.server.make(from: 2, "Fix it", details: "Fix it", author: ada).created)
        #expect(world.plaques(2) == ["WEB-1 Fix it TODO"])
        #expect(sheet.notice == .mayHaveBeenCreated && sheet.earlierKey == nil)
        #expect(world.navigation.madeTask == nil)
        sheet.pick("OPS")
        #expect(sheet.notice == .earlierMayExist)
        sheet.pick("WEB")
        #expect(sheet.notice == .mayHaveBeenCreated)
        sheet.title = "Another"
        #expect(sheet.notice == .earlierMayExist)
    }

    @Test func aTextChangedMeanwhileStays() async throws {
        let world = await PlaqueWorld()
        await world.server.hold(.create)
        let sheet = try world.sheet()
        let submit = Task { await sheet.submit(opening: world.navigation) }
        await world.waits(.create)
        #expect(sheet.isLocked)
        sheet.title = "Another"
        await world.server.release()
        #expect(await !submit.value)
        #expect(sheet.title == "Another" && sheet.notice == .earlierExists("WEB-1"))
        #expect(world.navigation.madeTask == nil)
        #expect(world.plaques(2) == ["WEB-1 hi TODO"])
    }

    @Test func aPressGivesUpAfterHalfAMinute() async throws {
        let world = await PlaqueWorld()
        await world.server.hold(.create)
        let sheet = try world.sheet()
        let submit = Task { await sheet.submit(opening: world.navigation) }
        await world.waits(.create)
        world.sheetClock.advance(by: .seconds(30))
        #expect(await !submit.value)
        #expect(sheet.notice == .mayHaveBeenCreated)
        await world.server.release()
        await world.settle()
        #expect(await world.server.count(.create) == 1)
    }

    /// The project went while the POST was out: nothing of the new task shows.
    @Test func aTaskOfAProjectLostMeanwhileDoesNotShow() async throws {
        let world = await PlaqueWorld()
        await world.server.hold(.create)
        let sheet = try world.sheet()
        let submit = Task { await sheet.submit(opening: world.navigation) }
        await world.waits(.create)
        await world.server.update { $0.isMember = false }
        await world.membership("project:removed")
        await world.server.release()
        #expect(await !submit.value)
        #expect(world.plaques(2) == [])
        #expect(world.navigation.madeTask == nil)
        // The project leaves the picker, and then the form holds something else.
        #expect(await until { sheet.notice == .earlierMayExist })
    }

    @Test func aSheetOfAnotherWorkspaceSendsNothing() async throws {
        let world = await PlaqueWorld()
        let sheet = try world.sheet()
        world.navigation.makingTask = sheet
        world.navigation.madeTask = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")
        world.navigation.workspaceChanged()
        #expect(world.navigation.makingTask == nil && world.navigation.madeTask == nil)
        await world.directory.load(workspace: "other")
        #expect(await !sheet.submit(opening: world.navigation))
        #expect(await world.server.count(.create) == 0)
        #expect(sheet.projects.isEmpty)
    }

    @Test func onlyAStoredMessageOfAnActiveChannelOffersIt() async {
        let world = await PlaqueWorld { await $0.delete(3) }
        #expect(world.directory.offersTask(from: world.row(2), in: world.feed))
        #expect(!world.directory.offersTask(from: world.row(3), in: world.feed))
        let unsent = FeedMessage(id: "x", clientMsgId: "x", seq: nil, authorId: ada, body: "", createdAt: .now, delivery: .sending)
        #expect(!world.directory.offersTask(from: unsent, in: world.feed))
        await world.server.update { $0.archived = true }
        await world.directory.load(workspace: "team")
        #expect(!world.directory.offersTask(from: world.row(2), in: world.feed))
    }
}

/// Tasks made from messages and changed, here and by others, with every answer and event in any order, against
/// what the plaques may show (UL-642). More with `TASK_SEEDS=5000 swift test --filter TaskPlaquesModel`.
@MainActor
struct TaskPlaquesModelTests {
    nonisolated static let seeds = ProcessInfo.processInfo.environment["TASK_SEEDS"].flatMap(UInt64.init) ?? 100

    @Test(arguments: 0..<seeds) func thePlaquesAreTrue(seed: UInt64) async throws {
        let model = await PlaqueModel(seed: seed)
        for _ in 0..<40 { try await model.step() }
        try await model.finish()
    }
}

@MainActor
private final class PlaqueModel {
    let seed: UInt64
    let world: PlaqueWorld
    var random: SeededRandom
    var log: [String] = []
    /// Sent and not heard yet. Those of tasks come in any order.
    var events: [(event: SocketEvent, made: (key: String, seq: Int)?, key: String, version: Int, number: Int)] = []
    /// [after]: how many events of tasks the server had sent before.
    var memberships: [(added: Bool, after: Int)] = []
    var sent = 0
    /// Whose creation was told already.
    var known: Set<String> = ["WEB-1", "WEB-2"]
    var isMember = true
    var isRefused = false
    var isDown = false
    var titles = 0
    /// The highest version an event told of.
    var heard: [String: Int] = [:]
    /// Heard to be made from a message, while nothing was lost.
    var expected: [String: Int] = [:]
    var hadLoss = false
    /// The number of requests when the project was last heard to be lost.
    var lostAt: Int?
    /// The same for the channel, when it left the lists.
    var channelLostAt: Int?
    var isUnlisted = false
    /// The same for the workspace, when it was refused to some call.
    var workspaceLostAt: Int?
    /// The number of requests when the lists said that the reader is out of the project; nil once that may be over.
    var outsideAt: Int?
    /// The number of requests when the app knew that the channel is archived; nil while it is not.
    var archivedAt: Int?
    /// Messages 1 to 4 are there from the start.
    var newest = 4
    var sheets: [(sheet: NewTask, submit: Task<Bool, Never>)] = []

    init(seed: UInt64) async {
        self.seed = seed
        random = SeededRandom(mixing: seed)
        world = await PlaqueWorld(messages: 4) { server in
            await server.make(from: 1, "a1")
            await server.make(from: 2, "a2")
        }
        await world.server.hold(.page, .list, .create, .refresh)
    }

    func pick(_ range: Range<Int>) -> Int { Int.random(in: range, using: &random) }
    func chance(_ percent: Int) -> Bool { pick(0..<100) < percent }

    func check(_ holds: Bool, _ what: String) throws {
        guard !holds else { return }
        Issue.record("seed \(seed): \(what)\n\(log.joined(separator: "\n"))")
        throw CancellationError()
    }

    private func send(_ task: ServerTask, made: Bool) {
        if made { known.insert(task.key) }
        // Only a member hears of it.
        guard isMember, !isDown else { return }
        let from = made ? task.message.map { (task.key, $0) } : nil
        sent += 1
        events.append((made ? task.created : task.updated(), from, task.key, task.version, sent))
        if pick(0..<10) == 0 { events.append(events[events.count - 1]) }
    }

    /// Tasks that the sheets made: the events follow.
    private func noteOwn() async {
        for task in await world.server.tasks where !known.contains(task.key) { send(task, made: true) }
    }

    func step() async throws {
        titles += 1
        let title = "t\(titles)"
        let server = world.server
        switch pick(0..<108) {
        case 100..<102:
            hadLoss = true
            expected = [:]
            log.append("workspace refused")
            workspaceLostAt = await server.serial
            world.store.workspaceRefused(askedAt: SavedOrder.next())
        case 102..<105:
            log.append("the lists")
            await world.directory.load(workspace: "team")
            await world.settle()
            if !isMember { outsideAt = await server.serial }
        case 105..<108:
            log.append("the next token is too old")
            await server.update { $0.expired = 1 }
        case 0..<8:
            let task = await server.make(from: chance(40) ? newest : pick(1..<(newest + 1)), title)
            log.append("made \(task.key) from \(task.message!) \(title)")
            send(task, made: true)
        case 8..<20:
            let count = await server.tasks.count
            let task = await server.change(pick(1..<(count + 1)), title: title)
            log.append("changed \(task.key) \(title) v\(task.version)")
            send(task, made: false)
        case 20..<40:
            guard !events.isEmpty, !isDown else { break }
            await hear(events.remove(at: pick(0..<events.count)))
        case 40..<66:
            let count = await server.waiting()
            guard count > 0 else { break }
            let index = pick(0..<count)
            log.append("answer \(await server.held[index].kind) #\(await server.held[index].serial)")
            await server.release(at: index)
        case 66..<69:
            // After a loss of the channel a page has to be there before its tasks show.
            guard !isDown, !isRefused, newest < 12 else { break }
            newest = await server.addMessage()
            log.append("message \(newest)")
            // With a gap before it, it waits for a page.
            let heard = event("message:new", #"{"message":\#(await server.wire(newest))}"#)
            Task { await world.hear(heard) }
        case 69..<73:
            log.append("the newest page")
            Task { await world.feed.loadLatest() }
        case 73..<78:
            log.append("the list")
            world.store.readList("WEB")
        case 78..<79:
            log.append("the next token is too old")
            await server.update { $0.expired += 1 }
        case 79..<80:
            let archives = archivedAt == nil
            log.append(archives ? "archived" : "not archived")
            await server.update { $0.archived = archives }
            await world.directory.load(workspace: "team")
            // What left before is there by now.
            await world.settle()
            archivedAt = archives ? await server.serial : nil
        case 80..<84:
            let seq = pick(1..<(newest + 1))
            guard world.feed.messages.contains(where: { $0.seq == Int64(seq) }),
                let sheet = NewTask(
                    directory: world.directory, feed: world.feed, message: world.row(seq),
                    clock: world.sheetClock)
            else { break }
            sheet.title = title
            log.append("a sheet makes \(title)")
            sheets.append((sheet, Task { await sheet.submit(opening: world.navigation) }))
        case 84..<89:
            isMember.toggle()
            outsideAt = nil
            hadLoss = true
            expected = [:]
            log.append(isMember ? "a member again" : "no member")
            // The channel is public in half of the runs: it stays without the membership.
            await server.update { [isMember, seed] in ($0.isMember, $0.listsProject) = (isMember, isMember || seed % 2 == 0) }
            if !isDown { memberships.append((isMember, sent)) }
        case 89..<94:
            guard !memberships.isEmpty, !isDown else { break }
            let (added, after) = memberships.removeFirst()
            // One socket: nothing from before the return is heard after it.
            if added { for next in events where next.number <= after { await hear(next) } }
            if added { events.removeAll { $0.number <= after } }
            log.append("heard \(added ? "added" : "removed")")
            if !added { lostAt = await server.serial }
            await world.membership(added ? "project:added" : "project:removed")
        case 94..<95:
            hadLoss = true
            expected = [:]
            isUnlisted.toggle()
            log.append(isUnlisted ? "channel not listed" : "channel listed")
            if isUnlisted {
                channelLostAt = await server.serial
                world.feed.suspend()
            } else {
                world.feed.resume()
            }
        case 95..<96:
            hadLoss = true
            expected = [:]
            isRefused.toggle()
            log.append(isRefused ? "channel refused" : "channel open")
            await server.update { [isRefused] in $0.channelRefusal = isRefused ? 403 : nil }
        case 96..<98:
            if isDown { await reconnect() } else {
                log.append("the socket is down")
                isDown = true
                hadLoss = true
                expected = [:]
                (events, memberships) = ([], [])
                world.directory.noteDisconnected()
            }
        default:
            log.append("time")
            world.clock.advance(by: .seconds(60))
        }
        await noteOwn()
        for _ in 0..<pick(0..<12) { await Task.yield() }
        if let archivedAt { try check(await server.lastCreate <= archivedAt, "a task was sent from an archived channel") }
        if let outsideAt { try check(await server.lastCreate <= outsideAt, "a task was sent to a lost project") }
        try checkShown(
            told: await server.told, pages: await server.toldPages, versions: await server.versions)
    }

    private func hear(_ next: (event: SocketEvent, made: (key: String, seq: Int)?, key: String, version: Int, number: Int)) async {
        log.append("heard \(next.made == nil ? "change" : "creation") of \(next.key) v\(next.version)")
        heard[next.key] = max(heard[next.key] ?? 0, next.version)
        if let made = next.made, !hadLoss { expected[made.key] = made.seq }
        await world.hear(next.event)
    }

    private func reconnect() async {
        log.append("connected")
        isDown = false
        world.directory.noteReconnected()
        Task {
            await world.directory.load(workspace: "team")
            await world.feed.catchUp()
        }
    }

    private func checkShown(told: [Int], pages: [Int], versions: [String: [String: Int]]) throws {
        for row in world.feed.messages {
            let shown = world.feed.tasks(of: row)
            try check(Set(shown.map(\.key)).count == shown.count, "two plaques of one task")
            for task in shown {
                let version = versions[task.key]?[task.title]
                try check(version != nil, "\(task.key) never was \(task.title)")
                try check(version! >= heard[task.key] ?? 0, "\(task.key) went back to v\(version!)")
                if let channelLostAt {
                    try check(
                        pages.contains { $0 > channelLostAt },
                        "\(task.key) shows and no page was read since the channel was lost")
                }
                if let workspaceLostAt {
                    try check(
                        pages.contains { $0 > workspaceLostAt },
                        "\(task.key) shows and no page was read since the workspace was refused")
                }
                if let lostAt {
                    try check(told.contains { $0 > lostAt }, "\(task.key) shows and nothing was read since the loss")
                }
            }
            for (key, seq) in expected where Int64(seq) == row.seq {
                try check(shown.contains { $0.key == key }, "\(key) went from \(seq)")
            }
        }
    }

    func finish() async throws {
        log.append("--- the end")
        let server = world.server
        if isUnlisted {
            isUnlisted = false
            world.feed.resume()
        }
        if isDown { await reconnect() }
        if !isMember {
            isMember = true
            await server.update { ($0.isMember, $0.listsProject) = (true, true) }
            memberships.append((true, sent))
        }
        await server.update { ($0.channelRefusal, $0.archived) = (nil, false) }
        if archivedAt != nil { await world.directory.load(workspace: "team") }
        for (added, after) in memberships {
            if added { for next in events where next.number <= after { await hear(next) } }
            if added { events.removeAll { $0.number <= after } }
            await world.membership(added ? "project:added" : "project:removed")
        }
        // Everything that is out ends, new requests too.
        await server.release()
        for (_, submit) in sheets { _ = await submit.value }
        await noteOwn()
        for next in events { await world.hear(next.event) }
        let tasks = await server.tasks
        let newest = newest
        let same = await until {
            world.clock.advance(by: .seconds(60))
            // A message can be missed around a refusal of the channel, until the next page. Not about tasks.
            if !world.feed.messages.contains(where: { $0.seq == Int64(newest) }) { await world.feed.loadLatest() }
            return (1...newest).allSatisfy { seq in
                world.plaques(seq) == tasks.filter { $0.message == seq }.map { "\($0.key) \($0.title) \($0.status)" }
            }
        }
        let shown = (1...newest).map(world.plaques)
        try check(same, "ends with \(shown), the server has \(tasks.map { "\($0.message ?? 0): \($0.key) \($0.title)" })")
        // And then it is quiet.
        var isQuiet = false
        for _ in 0..<50 where !isQuiet {
            let pages = await server.count(.page)
            await quiet(rounds: 4)
            isQuiet = await server.count(.page) == pages
        }
        try check(isQuiet, "the reads never end")
    }
}
