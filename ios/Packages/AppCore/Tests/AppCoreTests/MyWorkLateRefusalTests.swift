import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let me = "00000000-0000-4000-8000-000000000001"
private let base = "/api/workspaces/team"
private let projectPath = "\(base)/projects/WEB"
private let listPath = "\(projectPath)/tasks"
private let cardPath = "\(projectPath)/tasks/WEB-1"
private let columnsPath = "\(projectPath)/columns"
private let peoplePath = "\(projectPath)/assignees"
private let channelsPath = "\(projectPath)/channels"
private let minePath = "\(base)/my-tasks"
private let mentionsPath = "\(base)/my-mentions"
private let presencePath = "\(base)/presence"
private let savedPath = "\(base)/saved-messages"
private let web = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")
private let webChannel = "0190f5c4-0000-7000-8000-0000000000c1"
private let apiChannel = "0190f5c4-0000-7000-8000-0000000000c2"
private let direct = "0190f5c4-0000-7000-8000-0000000000d1"
private let offline = 598
private let column = #"{"id":"0190f5c4-0000-7000-b000-000000000001","name":"To do","category":"TODO"}"#

private func uuid(_ number: Int) -> String { "0190f5c4-0000-7000-a000-\(String(format: "%012d", number))" }

private func refusal(_ status: Int, _ code: String) -> (Int, String) {
    (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"No"}"#)
}
private func ofProject(_ status: Int) -> (Int, String) {
    refusal(status, status == 403 ? "task.read_forbidden" : "project.not_found")
}
private let ofWorkspace = refusal(404, "workspace.not_found")

/// Two projects and a direct message: the reader has a task and a mention in each. Answers by what is true when the
/// question comes in, and keeps the next answer of each path in `holds` until the test lets it go.
private actor LateServer {
    private struct Held {
        let path: String
        var answer: (Int, String)
        let end: CheckedContinuation<(Int, String), Never>
    }

    /// Whether the reader is in the project WEB, and in the workspace.
    var isIn = true
    var isMember = true
    /// Instead of what is true, by path. A write is "POST" (a task), "PATCH" or "CHANNEL".
    var instead: [String: (Int, String)] = [:]
    var holds: Set<String> = []
    /// More requests than this are a loop.
    var limit = 400
    /// The mentions have an older page.
    var hasOlder = false
    private var held: [Held] = []
    private(set) var asked: [String] = []

    func update(_ change: @Sendable (isolated LateServer) -> Void) { change(self) }
    func count(_ path: String) -> Int { asked.count { $0 == path } }
    func isHeld(_ path: String) -> Bool { held.contains { $0.path == path } }

    private var task: String {
        #"{"id":"\#(uuid(1))","key":"WEB-1","number":1,"title":"Fix it","description":"","status":"TODO","column":\#(column),"author":{"id":"\#(me)","name":"Ada"},"assignee":null,"version":1,"createdAt":"2026-12-10T10:00:00.000Z","priority":"LOW","dueAt":null,"blockedReason":null}"#
    }
    private func mine(_ project: String, _ id: Int) -> String {
        #"{"id":"\#(uuid(id))","key":"\#(project)-1","number":1,"title":"Fix it","status":"TODO","column":\#(column),"priority":"MEDIUM","dueAt":null,"project":{"key":"\#(project)","name":"\#(project)"}}"#
    }
    private func mention(_ id: Int, _ channelID: String, _ type: String = "PUBLIC") -> String {
        #"{"id":"\#(uuid(500 + id))","kind":"USER","createdAt":"2026-12-10T10:00:00.000Z","message":{"id":"\#(uuid(700 + id))","channelId":"\#(channelID)","seq":"7","threadRootId":null,"excerpt":"hi","author":{"id":"\#(me)","name":"Grace"}},"channel":{"id":"\#(channelID)","name":"general","type":"\#(type)"}}"#
    }
    private func channels(_ id: String) -> String {
        #"[{"id":"\#(id)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
    }
    private func project(_ key: String, _ id: Int) -> String {
        #"{"id":"\#(uuid(id))","name":"\#(key)","key":"\#(key)","description":"","canCreateChannel":true}"#
    }
    private func list(_ rows: [String]) -> String { "[\(rows.joined(separator: ","))]" }

    private func truth(_ path: String) -> (Int, String) {
        if !path.hasPrefix(base), path.hasPrefix("/") {
            return (200, path.hasSuffix("my-mentions") ? #"{"items":[],"nextCursor":null}"# : "[]")
        }
        guard isMember else { return ofWorkspace }
        let isOfWeb = path.hasPrefix(projectPath) || !path.hasPrefix("/")
        if isOfWeb, !isIn { return ofProject(404) }
        switch path {
        case "\(base)/projects": return (200, list((isIn ? [project("WEB", 801)] : []) + [project("API", 800)]))
        case channelsPath: return (200, channels(webChannel))
        case "\(base)/projects/API/channels": return (200, channels(apiChannel))
        case "\(base)/direct-messages":
            return (200, #"[{"channelId":"\#(direct)","peer":{"userId":"\#(uuid(1))","name":"Grace","active":true},"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
        case minePath: return (200, list([mine("API", 2)] + (isIn ? [mine("WEB", 1)] : [])))
        case mentionsPath:
            let rows = (isIn ? [mention(1, webChannel)] : []) + [mention(2, apiChannel), mention(3, direct, "DM")]
            return (200, #"{"items":\#(list(rows)),"nextCursor":\#(hasOlder ? #""next""# : "null")}"#)
        case presencePath: return (200, #"{"onlineUserIds":[]}"#)
        case savedPath: return (200, #"{"items":[],"nextCursor":null}"#)
        case listPath: return (200, list([task]))
        case cardPath, "PATCH": return (200, task)
        case columnsPath: return (200, list([column]))
        case peoplePath: return (200, #"[{"id":"\#(me)","name":"Ada"}]"#)
        default: return (200, "[]")
        }
    }

    func answer(_ path: String, _ body: String) async -> (Int, String) {
        let writes = [cardPath: "PATCH", listPath: "POST", channelsPath: "CHANNEL"]
        let path = body.isEmpty ? String(path.prefix { $0 != "?" }) : writes[path] ?? path
        asked.append(path)
        stopAtCap(asked.count, limit: limit)
        let answer = instead[path] ?? truth(path)
        guard holds.remove(path) != nil else { return answer }
        return await withCheckedContinuation { held.append(Held(path: path, answer: answer, end: $0)) }
    }

    /// Lets the held answer of [path] go, or says [answer] instead.
    func release(_ path: String, as answer: (Int, String)? = nil) {
        guard let index = held.firstIndex(where: { $0.path == path }) else {
            Issue.record("\(path) is not held")
            return
        }
        let one = held.remove(at: index)
        one.end.resume(returning: answer ?? one.answer)
    }
}

private struct LateTransport: ClientTransport {
    let base: ScriptedTransport
    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let (response, answer) = try await base.send(request, body: body, baseURL: baseURL, operationID: operationID)
        if response.status.code == offline { throw URLError(.notConnectedToInternet) }
        return (response, answer)
    }
}

/// What a project can be refused to.
private enum Act: CaseIterable, Sendable {
    case card, list, columns, people, creation, save, channel

    var path: String {
        switch self {
        case .card: cardPath
        case .list: listPath
        case .columns: columnsPath
        case .people: peoplePath
        case .creation: "POST"
        case .save: "PATCH"
        case .channel: "CHANNEL"
        }
    }
}

private enum Open: CaseIterable, Sendable { case nothing, list, card }

@MainActor
private final class LateWorld {
    let server = LateServer()
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let directory: ChannelDirectory
    let realtime: RealtimeStore
    let navigation = AppNavigation()
    let clock = ManualClock()
    let listClock = ManualClock()
    private(set) var form: NewTask?
    private(set) var sheet: NewChannel?

    init() {
        let server = server
        let transport = ScriptedTransport { path, _, body in await server.answer(path, body) }
        directory = ChannelDirectory(client: client(LateTransport(base: transport), tokens), clock: listClock)
        realtime = RealtimeStore(
            apiBaseURL: configuration.apiBaseURL, directory: directory, currentUserID: { me }, token: { nil },
            refreshToken: {})
        navigation.shows(workspace: "team")
    }

    var tasks: TaskStore { directory.tasks! }
    var mine: MyWorkStore { tasks.myWork }
    var keys: [String]? { mine.tasks?.map(\.key) }
    var mentions: [String]? { mine.mentions?.map(\.channelID) }
    var showsAll: Bool { keys == ["API-1", "WEB-1"] && mentions == [webChannel, apiChannel, direct] }
    /// The other project and the direct message stay.
    var showsNoWeb: Bool { keys == ["API-1"] && mentions == [apiChannel, direct] }

    func opened(_ open: Open = .nothing) async {
        #expect(await directory.load(workspace: "team"))
        await mine.refresh().value
        #expect(showsAll)
        switch open {
        case .nothing: break
        case .list: await tasks.readList("WEB").value
        case .card:
            tasks.show(web, in: UUID(), window: UUID())
            await tasks.readCard(web).value
        }
        #expect(await settled())
    }

    func settled() async -> Bool { await until { !self.tasks.isReading && !self.mine.isReading } }

    /// Starts [act], and its answer waits.
    func press(_ act: Act) async throws -> Task<Void, Never> {
        if act == .save, tasks.item(web) == nil { await tasks.readCard(web).value }
        await server.update { $0.holds.insert(act.path) }
        let run: Task<Void, Never>
        switch act {
        case .card: run = tasks.readCard(web)
        case .list: run = tasks.readList("WEB")
        case .columns: run = tasks.readColumns("WEB")
        case .people: run = tasks.readPeople("WEB")
        case .creation:
            let form = NewTask(store: tasks, projectKey: "WEB", clock: clock)
            form.title = "New one"
            self.form = form
            run = Task { _ = await form.submit(opening: navigation) }
        case .save:
            let seen = try #require(tasks.item(web))
            run = try #require(tasks.save(.title("Typed"), of: web, seen: seen))
        case .channel:
            let sheet = try #require(NewChannel(directory: directory, projectKey: "WEB", navigation: navigation, clock: clock))
            sheet.name = "plans"
            self.sheet = sheet
            run = Task { await sheet.submit() }
        }
        #expect(await until { await self.server.isHeld(act.path) })
        return run
    }

    /// Later questions let the reader into the project, and "My work" has read after them.
    func letIn() async {
        #expect(await directory.load(workspace: "team"))
        await mine.refresh().value
        #expect(showsAll)
    }

    /// The next answers of both halves wait.
    func holdMine() async { await server.update { $0.holds.formUnion([minePath, mentionsPath]) } }
    func releaseMine() async {
        for path in [minePath, mentionsPath] {
            #expect(await until { await self.server.isHeld(path) })
            await server.release(path)
        }
    }

    func reads() async -> [Int] { [await server.count(minePath), await server.count(mentionsPath)] }

    func membership(_ name: String) async {
        await realtime.handle(
            SocketEvent(payload: #"["project:\#(name)",{"workspaceSlug":"team","projectKey":"WEB"}]"#)!)
    }

    /// What the person wrote is there.
    func keepsText(of act: Act) -> Bool {
        switch act {
        case .creation: form?.title == "New one"
        case .save: tasks.edit(of: .title, web)?.value == .title("Typed") || tasks.draft(of: .title, web)?.text == "Typed"
        case .channel: sheet?.name == "plans"
        default: true
        }
    }
}

/// A refusal of a project that was asked for before the reader was let in (UL-1111): nobody knows which of the two
/// answers is the newer one, so "My work" shows nothing of the project until it has asked again.
@MainActor
struct MyWorkLateRefusalTests {
    @Test(arguments: Act.allCases, Open.allCases)
    private func aLateRefusalTakesTheRowsUntilALaterRead(act: Act, open: Open) async throws {
        for status in [403, 404] {
            let world = LateWorld()
            await world.opened(open)
            let run = try await world.press(act)
            await world.letIn()
            let before = await world.reads()
            await world.holdMine()
            await world.server.release(act.path, as: ofProject(status))
            #expect(await until { world.showsNoWeb }, "\(status)")
            // "Projects" goes by the newer answer.
            #expect(world.tasks.block(of: "WEB") == nil)
            await world.releaseMine()
            #expect(await until { world.showsAll }, "\(status)")
            await run.value
            #expect(await world.settled())
            // These two have the lists or the card read, which say once more that the reader is in.
            let most = act == .channel || act == .save ? 2 : 1
            #expect(await zip(world.reads(), before).allSatisfy { $0 > $1 && $0 <= $1 + most }, "\(status)")
            #expect(world.showsAll && world.keepsText(of: act))
        }
    }

    @Test(arguments: Act.allCases, [Open.nothing, .list])
    private func aLateRefusalOfAProjectThatIsGoneIsTheLastWord(act: Act, open: Open) async throws {
        let world = LateWorld()
        await world.opened(open)
        let run = try await world.press(act)
        await world.letIn()
        await world.server.update { $0.isIn = false }
        let before = await world.server.asked.count
        await world.server.release(act.path, as: ofProject(404))
        await run.value
        #expect(await until { world.showsNoWeb })
        #expect(await world.settled())
        #expect(world.showsNoWeb && world.mine.tasksFailure == nil && world.mine.mentionsFailure == nil)
        // What was open is closed by its own read.
        #expect(open == .nothing || world.tasks.block(of: "WEB") != nil)
        #expect(await world.server.asked.count <= before + 24)
    }

    @Test(arguments: [Act.columns, .creation, .list, .card], [503, 429, offline])
    private func aFailedReadAfterALateRefusalShowsNothingAndEnds(act: Act, failure: Int) async throws {
        let world = LateWorld()
        await world.opened()
        let run = try await world.press(act)
        await world.letIn()
        let before = await world.reads()
        await world.server.update { server in
            for path in [minePath, mentionsPath, listPath, cardPath] { server.instead[path] = (failure, "{}") }
        }
        await world.server.release(act.path, as: ofProject(403))
        await run.value
        #expect(await until { world.mine.tasksFailure != nil && world.mine.mentionsFailure != nil })
        #expect(await world.settled())
        #expect(world.showsNoWeb && world.mine.mentionsNote == nil)
        #expect(await world.reads() == before.map { $0 + 1 })
        // Also when the connection is back, and the server not yet.
        world.directory.tasks?.connected()
        #expect(await world.settled())
        // No rows at all: a read asked after the connect has failed (UL-1121).
        #expect(world.mine.groups == nil && world.mine.shownMentions == nil)
        await world.server.update { $0.instead = [:] }
        world.directory.tasks?.connected()
        #expect(await until { world.showsAll && world.mine.tasksFailure == nil && world.mine.mentionsFailure == nil })
        #expect(await world.settled())
        // One of this reconnect, and one more when the list, asked with it, has let the reader in again.
        #expect(await zip(world.reads(), before).allSatisfy { $0 >= $1 + 3 && $0 <= $1 + (act == .list ? 4 : 3) })
    }

    @Test(arguments: [true, false]) func anAnswerAskedBeforeALateRefusalBringsNoRow(answers: Bool) async throws {
        let world = LateWorld()
        await world.opened()
        _ = try await world.press(.columns)
        await world.letIn()
        await world.holdMine()
        world.mine.refresh()
        for path in [minePath, mentionsPath] { #expect(await until { await world.server.isHeld(path) }) }
        let before = await world.reads()
        await world.server.release(columnsPath, as: ofProject(403))
        #expect(await until { world.showsNoWeb })
        await world.server.update { $0.holds = [minePath, mentionsPath] }
        for path in [minePath, mentionsPath] { await world.server.release(path, as: answers ? nil : (503, "{}")) }
        #expect(await until { await world.reads() == before.map { $0 + 1 } })
        #expect(world.showsNoWeb)
        await world.releaseMine()
        #expect(await until { world.showsAll })
    }

    @Test func manyLateRefusalsAskNoMoreThanOnceEach() async throws {
        let world = LateWorld()
        await world.opened(.card)
        let acts = [Act.list, .card, .columns, .people, .creation]
        var runs: [Task<Void, Never>] = []
        for act in acts { runs.append(try await world.press(act)) }
        await world.letIn()
        let (before, all) = (await world.reads(), await world.server.asked.count)
        for act in acts { await world.server.release(act.path, as: ofProject(403)) }
        for run in runs { await run.value }
        #expect(await until { world.showsAll && !world.mine.isReading && !world.tasks.isReading })
        #expect(await zip(world.reads(), before).allSatisfy { $0 <= $1 + acts.count })
        #expect(await world.server.asked.count <= all + 24)
    }

    @Test func aLateRefusalAsksNothingOfASectionNeverOpened() async throws {
        let world = LateWorld()
        #expect(await world.directory.load(workspace: "team"))
        let run = try await world.press(.columns)
        #expect(await world.directory.load(workspace: "team"))
        await world.server.release(columnsPath, as: ofProject(403))
        await run.value
        #expect(await world.settled())
        #expect(await world.reads() == [0, 0])
    }

    /// The card was asked for before all, and is refused when the project was closed since, or closed and let in again.
    @Test(arguments: [true, false]) func aRefusalOlderThanTheClosureTakesTheRowsToo(isBack: Bool) async throws {
        let world = LateWorld()
        await world.opened()
        let run = try await world.press(.card)
        await world.server.update { server in
            server.instead[listPath] = (503, "{}")
            server.instead[columnsPath] = ofProject(403)
        }
        await world.tasks.readColumns("WEB").value
        #expect(world.showsNoWeb && world.tasks.block(of: "WEB") == .forbidden)
        // "My work" would be read after the card. The reader does not wait.
        await world.mine.refresh().value
        if isBack { #expect(await world.directory.load(workspace: "team")) }
        #expect(await until { world.showsAll && !world.mine.isReading })
        #expect(world.tasks.block(of: "WEB") == (isBack ? nil : .forbidden))
        await world.holdMine()
        await world.server.release(cardPath, as: ofProject(403))
        #expect(await until { world.showsNoWeb })
        await world.releaseMine()
        #expect(await until { world.showsAll })
        await run.value
    }

    /// The project's own read may refuse it again: asked before it, "My work" would be asked twice.
    @Test(arguments: [Act.columns, .creation]) private func myWorkIsAskedAfterTheProjectsOwnReads(act: Act) async throws {
        let world = LateWorld()
        await world.opened(.list)
        let run = try await world.press(act)
        await world.letIn()
        let before = await world.reads()
        await world.server.update {
            $0.isIn = false
            $0.holds = [listPath]
        }
        await world.server.release(act.path, as: ofProject(403))
        #expect(await until { await world.server.isHeld(listPath) && world.showsNoWeb })
        await run.value
        #expect(await world.reads() == before)
        await world.server.release(listPath)
        #expect(await world.settled())
        #expect(await until { await world.reads() == before.map { $0 + 1 } } && world.showsNoWeb)
    }

    // MARK: what is no refusal of the project

    @Test(arguments: Act.allCases)
    private func anAnswerThatIsNoRefusalTakesNothing(act: Act) async throws {
        for answer in [
            (403, "<html>"), (404, "<html>"), refusal(403, "auth.email_not_verified"), refusal(403, "platform.blocked"),
            refusal(403, "impersonation.read_only"), (503, "{}"), (429, "{}"), (offline, ""),
        ] {
            let world = LateWorld()
            await world.opened()
            let run = try await world.press(act)
            await world.letIn()
            let before = await world.reads()
            await world.server.release(act.path, as: answer)
            await run.value
            #expect(await world.settled())
            #expect(world.showsAll && world.keepsText(of: act), "\(answer)")
            #expect(await world.reads() == before, "\(answer)")
            #expect(!world.directory.isRefused)
        }
    }

    /// Nothing else tells: all other reads fail.
    @Test(arguments: Act.allCases, Open.allCases)
    private func theCodeOfTheWorkspaceClosesItWhoeverHearsIt(act: Act, open: Open) async throws {
        for isLate in [false, true] {
            let world = LateWorld()
            await world.opened(open)
            let run = try await world.press(act)
            if isLate { await world.letIn() }
            await world.server.update { server in
                for path in [minePath, mentionsPath, listPath, cardPath, columnsPath, peoplePath, "\(base)/projects"] {
                    server.instead[path] = (503, "{}")
                }
            }
            await world.server.release(act.path, as: ofWorkspace)
            #expect(await until { world.directory.isRefused }, "late \(isLate)")
            await run.value
            #expect(await world.settled())
            #expect(world.keys == nil && world.mentions == nil && world.mine.isRefused, "late \(isLate)")
            #expect(world.tasks.isRefused == !isLate && world.keepsText(of: act), "late \(isLate)")
            // A value that was being saved goes with its task, and the text waits in its editor.
            if act == .save, !isLate { #expect(world.tasks.edit(of: .title, web) == nil) }
            // No picker is left loading.
            if act == .columns, isLate { #expect(world.tasks.columns["WEB"]?.failure == .unavailable) }
            await world.server.update { $0.instead = [:] }
            #expect(await world.directory.load(workspace: "team"))
            #expect(await until { world.showsAll })
            #expect(await world.settled())
            #expect(!world.tasks.isRefused && !world.directory.isRefused && world.keepsText(of: act))
            #expect(open != .list || world.tasks.rows("WEB")?.count == 1)
            #expect(open != .card || world.tasks.item(web) != nil)
        }
    }

    /// Every request says it, with everything open.
    @Test(arguments: Act.allCases) private func aWorkspaceRefusedForGoodEnds(act: Act) async throws {
        let world = LateWorld()
        await world.opened(.card)
        world.tasks.open(web)
        await world.tasks.readList("WEB").value
        #expect(await world.settled())
        let run = try await world.press(act)
        await world.server.update { $0.isMember = false }
        let before = await world.server.asked.count
        await world.server.release(act.path, as: ofWorkspace)
        await run.value
        #expect(await world.settled())
        #expect(world.tasks.isRefused && world.tasks.rows("WEB") == nil && world.tasks.item(web) == nil)
        #expect(await world.server.asked.count <= before + 30)
        // The same again, now that it is known.
        let after = await world.server.asked.count
        world.tasks.open(web)
        world.tasks.readList("WEB")
        #expect(await world.settled())
        #expect(await world.server.asked.count <= after + 20)
        await world.server.update { $0.isMember = true }
        #expect(await world.directory.load(workspace: "team"))
        #expect(await until { world.showsAll && world.tasks.rows("WEB")?.count == 1 && world.tasks.item(web) != nil })
        #expect(world.keepsText(of: act))
    }

    // MARK: another account, another visit

    @Test(arguments: Act.allCases) private func aRefusalForAnotherAccountTakesNothing(act: Act) async throws {
        for answer in [ofProject(403), ofProject(404), ofWorkspace] {
            let world = LateWorld()
            await world.opened()
            let run = try await world.press(act)
            world.directory.reset()
            world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "s1"))
            await world.opened()
            let before = await world.reads()
            await world.server.release(act.path, as: answer)
            await run.value
            #expect(await world.settled())
            #expect(world.showsAll && !world.directory.isRefused && world.tasks.block(of: "WEB") == nil)
            #expect(await world.reads() == before)
        }
    }

    /// To another workspace, and back before the answer comes, or not.
    @Test(arguments: Act.allCases, [true, false])
    private func aRefusalOfAnEarlierVisitIsHeardByThisOne(act: Act, isBack: Bool) async throws {
        for status in [403, 404] {
            let world = LateWorld()
            await world.opened()
            let run = try await world.press(act)
            #expect(await world.directory.load(workspace: "other"))
            await world.mine.refresh().value
            guard isBack else {
                await world.server.release(act.path, as: ofProject(status))
                await run.value
                #expect(await world.settled())
                #expect(world.keys == [] && world.mentions == [] && world.mine.tasksFailure == nil)
                #expect(await world.server.count("/api/workspaces/other/my-tasks") == 1)
                continue
            }
            await world.opened()
            await world.holdMine()
            await world.server.release(act.path, as: ofProject(status))
            #expect(await until { world.showsNoWeb }, "\(status)")
            await world.releaseMine()
            #expect(await until { world.showsAll }, "\(status)")
            await run.value
            #expect(world.tasks.block(of: "WEB") == nil)
        }
    }

    /// The server took the reader out after the reads of this visit, and then answered the old question.
    @Test(arguments: Act.allCases, [Open.nothing, .list])
    private func aRefusalOfAnEarlierVisitIsTheLastWord(act: Act, open: Open) async throws {
        for status in [403, 404] {
            let world = LateWorld()
            await world.opened()
            let run = try await world.press(act)
            #expect(await world.directory.load(workspace: "other"))
            await world.opened(open)
            await world.server.update { $0.isIn = false }
            let before = await world.reads()
            await world.server.release(act.path, as: ofProject(status))
            await run.value
            #expect(await until { world.showsNoWeb }, "\(status)")
            #expect(await world.settled())
            #expect(world.showsNoWeb && world.mine.tasksFailure == nil && world.mine.mentionsFailure == nil)
            // What is open there is read again, and says the same.
            #expect(open == .nothing || world.tasks.block(of: "WEB") != nil)
            #expect(await zip(world.reads(), before).allSatisfy { $0 <= $1 + 2 })
        }
    }

    enum Elsewhere: CaseIterable, Sendable { case tasks, mentions, older, outOfTime, presence, saved }

    /// The same of the whole workspace, to what is no request of a project.
    @Test(arguments: Elsewhere.allCases, [true, false])
    func theWorkspaceRefusedToAnEarlierVisitClosesThisOne(who: Elsewhere, isBack: Bool) async throws {
        let world = LateWorld()
        await world.server.update { $0.hasOlder = who == .older }
        await world.opened()
        let clock = ManualClock()
        world.mine.clock = clock
        let path = switch who {
        case .tasks, .outOfTime: minePath
        case .mentions, .older: mentionsPath
        case .presence: presencePath
        case .saved: savedPath
        }
        await world.server.update { $0.holds.insert(path) }
        switch who {
        case .tasks, .outOfTime: world.mine.readTasks()
        case .mentions: world.mine.readMentions()
        case .older: world.mine.showOlder()
        case .presence: world.directory.followPresence()
        case .saved:
            let list = try #require(world.directory.savedMessages())
            Task { await list.load() }
        }
        #expect(await until { await world.server.isHeld(path) })
        if who == .outOfTime {
            #expect(await until { clock.waiting == 1 })
            clock.advance(by: MyWorkStore.limit)
            #expect(await until { world.mine.tasksFailure != nil })
        }
        #expect(await world.directory.load(workspace: "other"))
        if isBack { await world.opened() }
        await world.server.update { $0.isMember = false }
        await world.server.release(path, as: ofWorkspace)
        if isBack {
            #expect(await until { world.keys == nil && world.mentions == nil && world.mine.isRefused })
            #expect(await until { world.directory.isRefused })
        } else {
            #expect(await world.settled())
            #expect(!world.directory.isRefused)
            // It is known when the reader comes back, before any list says it.
            let lists = ["\(base)/projects", "\(base)/direct-messages", "\(base)/group-conversations"]
            await world.server.update { $0.holds = Set(lists) }
            let back = Task { await world.directory.load(workspace: "team") }
            #expect(await until { world.directory.workspaceSlug == "team" && world.directory.isRefused })
            for path in lists {
                #expect(await until { await world.server.isHeld(path) })
                await world.server.release(path)
            }
            _ = await back.value
        }
    }

    // MARK: lists that are not used

    enum Unused: CaseIterable, Sendable { case replaced, failed, visit }

    /// The channels of the project are not found by lists that nobody uses: newer ones have come, another list of the same
    /// load failed, or the reader has been elsewhere.
    @Test(arguments: Unused.allCases, [true, false])
    func aProjectRefusedToUnusedListsLosesItsRows(why: Unused, isOut: Bool) async throws {
        let world = LateWorld()
        await world.opened()
        await world.server.update { server in
            server.holds.insert(channelsPath)
            if why == .failed { server.instead["\(base)/direct-messages"] = (503, "{}") }
        }
        let old = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await world.server.isHeld(channelsPath) })
        switch why {
        case .replaced: await world.letIn()
        case .visit:
            #expect(await world.directory.load(workspace: "other"))
            await world.opened()
        case .failed: break
        }
        if isOut { await world.server.update { $0.isIn = false } }
        await world.holdMine()
        await world.server.release(channelsPath, as: ofProject(404))
        #expect(await until { world.showsNoWeb })
        await world.releaseMine()
        _ = await old.value
        #expect(await world.settled())
        #expect(await until { isOut ? world.showsNoWeb : world.showsAll })
    }

    /// The other project's channels fail first, and that failure is the one the load ends with.
    @Test func theWorkspaceRefusedToOneListOfSeveralIsHeardAtOnce() async throws {
        let world = LateWorld()
        await world.opened()
        let other = "\(base)/projects/API/channels"
        await world.server.update { $0.holds.formUnion([channelsPath, other]) }
        let load = Task { await world.directory.load(workspace: "team") }
        for path in [channelsPath, other] { #expect(await until { await world.server.isHeld(path) }) }
        await world.server.update { $0.isMember = false }
        await world.server.release(channelsPath, as: ofWorkspace)
        #expect(await until { world.directory.isRefused && world.keys == nil && world.mentions == nil })
        await world.server.release(other, as: (503, "{}"))
        #expect(await load.value == false)
        #expect(world.directory.isRefused)
    }

    // MARK: one route that is refused for good

    nonisolated static let routes: [[String]] = [
        [cardPath], [listPath], [columnsPath], [peoplePath], [cardPath, listPath], [columnsPath, peoplePath],
        [listPath, columnsPath], [cardPath, peoplePath], [listPath, cardPath, columnsPath, peoplePath],
        [listPath, minePath], [columnsPath, mentionsPath], [minePath, mentionsPath],
    ]

    /// Everything else lets the reader in, and only an hour of pauses may have them asked for again.
    @Test(arguments: routes, [true, false])
    func routesThatRefuseTheWorkspaceForGoodEnd(paths: [String], opensList: Bool) async throws {
        let world = LateWorld()
        await world.opened(.card)
        world.tasks.open(web)
        if opensList { await world.tasks.readList("WEB").value }
        #expect(await world.settled())
        let before = await world.server.asked.count
        await world.server.update { server in
            server.limit = 5_000
            for path in paths { server.instead[path] = ofWorkspace }
        }
        for path in paths {
            switch path {
            case cardPath: world.tasks.readCard(web)
            case listPath: world.tasks.readList("WEB")
            case columnsPath: world.tasks.readColumns("WEB")
            case peoplePath: world.tasks.readPeople("WEB")
            default: world.mine.refresh()
            }
        }
        #expect(await world.settled())
        #expect(await world.server.asked.count <= before + 60)
        // Nothing is left loading, unless the workspace is closed.
        if !world.tasks.isRefused {
            let (list, card) = (world.tasks.lists["WEB"], world.tasks.cards["WEB-1"])
            #expect(list == nil || list?.items != nil || list?.failure != nil)
            #expect(card?.item != nil || card?.failure != nil)
            if paths == [columnsPath] { #expect(world.tasks.columns["WEB"]?.failure == .unavailable) }
        }
        let start = await world.server.asked.count
        for _ in 0..<360 {
            try await Task.sleep(for: .milliseconds(2))
            world.listClock.advance(by: .seconds(10))
        }
        #expect(await world.settled())
        #expect(await world.server.asked.count <= start + 1_500)
        // It is over: the next lists, and the reader, have all of it back.
        await world.server.update { server in
            server.instead = [:]
            server.limit = 20_000
        }
        #expect(await world.directory.load(workspace: "team"))
        world.tasks.open(web)
        if opensList { world.tasks.readList("WEB") }
        #expect(await until { world.showsAll && world.tasks.item(web) != nil && world.tasks.columns["WEB"]?.items != nil })
        #expect(await until { world.tasks.people["WEB"]?.items != nil && (!opensList || world.tasks.rows("WEB")?.count == 1) })
    }

    /// Refused once by mistake, a read is asked for once more, and that is all it costs.
    @Test(arguments: [Act.card, .list, .columns, .people]) private func aStrayRefusalOfTheWorkspaceCostsOneRead(act: Act) async throws {
        let world = LateWorld()
        await world.opened(.card)
        world.tasks.open(web)
        await world.tasks.readList("WEB").value
        #expect(await world.settled())
        let run = try await world.press(act)
        await world.server.release(act.path, as: ofWorkspace)
        await run.value
        #expect(await until { !world.tasks.isRefused && world.tasks.rows("WEB")?.count == 1 && world.tasks.item(web) != nil })
        #expect(await until { world.tasks.columns["WEB"]?.items != nil && world.tasks.people["WEB"]?.items != nil })
        #expect(await world.directory.load(workspace: "team"))
        #expect(await until { world.showsAll })
    }

    /// "Try again" on the refused workspace asks also what has given up.
    @Test func tryAgainAsksWhatWasGivenUp() async throws {
        let world = LateWorld()
        await world.opened(.list)
        await world.server.update { $0.instead[listPath] = ofWorkspace }
        await world.tasks.readList("WEB").value
        #expect(await world.settled())
        #expect(world.tasks.isRefused)
        await world.server.update { $0.instead = [:] }
        world.tasks.reopen("WEB")
        #expect(await until { !world.tasks.isRefused && world.tasks.rows("WEB")?.count == 1 })
    }

    enum Asks: CaseIterable, Sendable { case reader, reconnect, lists, event, tryAgain }

    /// What has given up is read again when somebody asks.
    @Test(arguments: Asks.allCases) func whatWasGivenUpIsReadWhenSomebodyAsks(who: Asks) async throws {
        let world = LateWorld()
        await world.opened(.card)
        await world.tasks.readList("WEB").value
        await world.server.update { $0.instead[listPath] = ofWorkspace }
        world.tasks.readList("WEB")
        #expect(await until { world.tasks.lists["WEB"]?.failure == .unavailable })
        #expect(await world.settled())
        #expect(!world.tasks.isRefused)
        if who == .tryAgain {
            await world.server.update { $0.isMember = false }
            // No read of the project: that would count as asking.
            await world.mine.refresh().value
            #expect(await world.settled())
            #expect(world.tasks.isRefused)
        }
        await world.server.update { server in
            server.instead = [:]
            server.isMember = true
        }
        switch who {
        case .reader: world.tasks.readList("WEB")
        case .reconnect: world.directory.tasks?.connected()
        case .lists: #expect(await world.directory.load(workspace: "team"))
        case .event: await world.membership("added")
        case .tryAgain: world.tasks.reopen("WEB")
        }
        #expect(await until { world.tasks.rows("WEB")?.count == 1 && world.tasks.item(web) != nil })
    }

    /// While the workspace is known to be refused, a read that says so has not given up: the return reads it by itself.
    @Test func aRefusedWorkspaceThatIsBackIsReadByItself() async throws {
        let world = LateWorld()
        await world.opened(.list)
        await world.server.update { $0.isMember = false }
        await world.tasks.readList("WEB").value
        #expect(await world.settled())
        #expect(world.tasks.isRefused)
        await world.server.update { $0.isMember = true }
        world.mine.refresh()
        #expect(await until { world.tasks.rows("WEB")?.count == 1 })
    }

    // MARK: a read of "My work" that is out

    /// Its answer is cut as it comes. What is left is asked for after the project's own read, once.
    @Test(arguments: [200, 503], [true, false])
    func anAnswerOnItsWayAsksNothingBeforeTheProjectsOwnReads(status: Int, staysIn: Bool) async throws {
        let world = LateWorld()
        await world.opened(.list)
        _ = try await world.press(.columns)
        await world.letIn()
        await world.holdMine()
        world.mine.refresh()
        for path in [minePath, mentionsPath] { #expect(await until { await world.server.isHeld(path) }) }
        let before = await world.reads()
        await world.server.update { $0.holds.insert(listPath) }
        await world.server.release(columnsPath, as: ofProject(403))
        #expect(await until { await world.server.isHeld(listPath) && world.showsNoWeb })
        for path in [minePath, mentionsPath] { await world.server.release(path, as: status == 200 ? nil : (status, "{}")) }
        #expect(await until { !world.mine.isReading })
        #expect(await world.reads() == before)
        #expect(world.showsNoWeb && world.mine.mentionsNote == nil)
        if !staysIn { await world.server.update { $0.isIn = false } }
        await world.server.release(listPath, as: staysIn ? nil : ofProject(403))
        #expect(await until { await world.reads() == before.map { $0 + 1 } })
        #expect(await world.settled())
        #expect(await world.reads() == before.map { $0 + 1 })
        #expect(staysIn ? world.showsAll : world.showsNoWeb)
        #expect(world.mine.tasksFailure == nil && world.mine.mentionsFailure == nil)
    }

    /// The answers on their way were given while the reader was out of the project: nothing in them is cut, and the rows are
    /// owed all the same. So are they to a reader who pulls before the project's own read has ended.
    @Test(arguments: [true, false])
    func anOlderAnswerWithoutTheProjectLeavesItsRowsOwed(pulls: Bool) async throws {
        let world = LateWorld()
        await world.opened(.list)
        _ = try await world.press(.columns)
        await world.letIn()
        await world.server.update { $0.isIn = false }
        if !pulls {
            await world.holdMine()
            world.mine.refresh()
            for path in [minePath, mentionsPath] { #expect(await until { await world.server.isHeld(path) }) }
        }
        await world.server.update { $0.holds.insert(listPath) }
        await world.server.release(columnsPath, as: ofProject(403))
        #expect(await until { await world.server.isHeld(listPath) && world.showsNoWeb })
        if pulls { await world.mine.refresh().value } else { await world.releaseMine() }
        #expect(await until { !world.mine.isReading })
        #expect(world.showsNoWeb)
        let before = await world.reads()
        await world.server.update { $0.isIn = true }
        await world.server.release(listPath, as: (200, "[]"))
        #expect(await until { world.showsAll })
        #expect(await world.settled())
        #expect(await world.reads() == before.map { $0 + 1 })
    }

    /// A pull that fails meanwhile says so, and is not repeated by itself.
    @Test func aFailedPullDuringTheProjectsOwnReadIsTheReadersToRepeat() async throws {
        let world = LateWorld()
        await world.opened(.list)
        _ = try await world.press(.columns)
        await world.letIn()
        await world.server.update { $0.holds.insert(listPath) }
        await world.server.release(columnsPath, as: ofProject(403))
        #expect(await until { await world.server.isHeld(listPath) && world.showsNoWeb })
        await world.server.update { server in for path in [minePath, mentionsPath] { server.instead[path] = (503, "{}") } }
        await world.mine.refresh().value
        let before = await world.reads()
        await world.server.release(listPath)
        #expect(await world.settled())
        try await Task.sleep(for: .milliseconds(20))
        #expect(await world.reads() == before)
        #expect(world.mine.tasksFailure != nil && world.mine.mentionsFailure != nil)
    }

    /// The reader has pulled again after the failure, and that question is older than the return: its answer lacks the
    /// project, and the rows are owed.
    @Test func aSecondPullFromBeforeTheReturnLeavesTheRowsOwed() async throws {
        let world = LateWorld()
        await world.opened(.list)
        _ = try await world.press(.columns)
        await world.letIn()
        await world.server.update { server in
            server.isIn = false
            server.holds.insert(listPath)
            for path in [minePath, mentionsPath] { server.instead[path] = (503, "{}") }
        }
        await world.server.release(columnsPath, as: ofProject(403))
        #expect(await until { await world.server.isHeld(listPath) && world.showsNoWeb })
        await world.mine.refresh().value
        #expect(world.mine.tasksFailure != nil && world.mine.mentionsFailure != nil)
        await world.server.update { $0.instead = [:] }
        await world.holdMine()
        world.mine.refresh()
        for path in [minePath, mentionsPath] { #expect(await until { await world.server.isHeld(path) }) }
        await world.server.update { $0.isIn = true }
        await world.server.release(listPath, as: (200, "[]"))
        #expect(await until { !world.tasks.isReading })
        let before = await world.reads()
        await world.releaseMine()
        #expect(await until { world.showsAll })
        #expect(await world.settled())
        #expect(await world.reads() == before.map { $0 + 1 })
    }

    /// The project was closed, and "My work" failed meanwhile: with the project it is asked again.
    @Test func aReturnToAClosedProjectRepeatsWhatFailed() async throws {
        let world = LateWorld()
        await world.opened(.list)
        await world.server.update { server in
            server.instead[columnsPath] = ofProject(403)
            for path in [listPath, minePath, mentionsPath] { server.instead[path] = (503, "{}") }
        }
        await world.tasks.readColumns("WEB").value
        #expect(await until { world.mine.tasksFailure != nil && world.mine.mentionsFailure != nil })
        #expect(await world.settled())
        #expect(world.tasks.block(of: "WEB") == .forbidden)
        await world.server.update { $0.instead = [:] }
        #expect(await world.directory.load(workspace: "team"))
        #expect(await until { world.showsAll })
    }

    /// The project's own read fails. Lists asked before the refusal decide nothing; later ones let the reader in, and then
    /// the rows are owed, but a failure that is shown is the reader's to repeat.
    @Test(arguments: [false, true]) func listsAskedAfterTheRefusalEndTheDoubt(fails: Bool) async throws {
        let world = LateWorld()
        await world.opened(.list)
        _ = try await world.press(.columns)
        await world.letIn()
        await world.server.update { $0.holds.insert(channelsPath) }
        let older = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await world.server.isHeld(channelsPath) })
        await world.server.update { server in
            server.isIn = false
            server.instead[listPath] = (503, "{}")
            if fails { for path in [minePath, mentionsPath] { server.instead[path] = (503, "{}") } }
        }
        let start = await world.reads()
        await world.server.release(columnsPath, as: ofProject(403))
        #expect(await until { await world.reads() == start.map { $0 + 1 } })
        #expect(await world.settled())
        #expect(world.showsNoWeb)
        let before = await world.reads()
        await world.server.release(channelsPath)
        #expect(await older.value)
        #expect(await world.settled())
        try await Task.sleep(for: .milliseconds(20))
        #expect(await world.reads() == before)
        await world.server.update { $0.isIn = true }
        #expect(await world.directory.load(workspace: "team"))
        if !fails { #expect(await until { world.showsAll }) }
        #expect(await world.settled())
        try await Task.sleep(for: .milliseconds(20))
        #expect(await world.reads() == before.map { $0 + (fails ? 0 : 1) })
    }

    /// The project is closed, and an older request of it is refused too. Lists asked between the two open it. What the
    /// reader pulls then may still lack it: the rows are owed until a read asked after the last word has let them in.
    @Test func listsFromBeforeTheLastRefusalDoNotSettleIt() async throws {
        let world = LateWorld()
        await world.opened(.list)
        _ = try await world.press(.creation)
        await world.server.update { server in
            server.instead[columnsPath] = ofProject(403)
            server.holds.insert(listPath)
        }
        await world.tasks.readColumns("WEB").value
        #expect(await until { await world.server.isHeld(listPath) && world.showsNoWeb })
        await world.server.update { $0.holds.insert(channelsPath) }
        let lists = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await world.server.isHeld(channelsPath) })
        await world.server.release("POST", as: ofProject(403))
        try await Task.sleep(for: .milliseconds(20))
        await world.server.release(channelsPath)
        #expect(await lists.value)
        #expect(world.tasks.block(of: "WEB") == nil)
        await world.server.update { $0.isIn = false }
        await world.mine.refresh().value
        #expect(world.showsNoWeb)
        await world.server.update { $0.isIn = true }
        await world.server.release(listPath, as: (200, "[]"))
        #expect(await until { world.showsAll })
        #expect(await world.settled())
    }

    /// The event alone is enough when the lists do not come and nothing of the project is open.
    @Test func theEventAsksMyWorkWithoutTheLists() async throws {
        let world = LateWorld()
        await world.opened()
        await world.server.update { $0.instead["\(base)/projects"] = (503, "{}") }
        let before = await world.reads()
        await world.membership("added")
        #expect(await until { await world.reads() == before.map { $0 + 1 } })
    }

    enum Back: CaseIterable, Sendable { case ownRead, lists, event }

    /// The reader is in the project again, and a card of it is still being read: "My work" is asked after that, once. What
    /// fails then is the reader's to repeat.
    @Test(arguments: Back.allCases, [true, false])
    func aReturnAsksMyWorkAfterAllOwnReads(how: Back, fails: Bool) async throws {
        let world = LateWorld()
        await world.opened(.card)
        await world.tasks.readList("WEB").value
        await world.server.update { $0.instead[columnsPath] = ofProject(403) }
        switch how {
        case .ownRead: await world.server.update { $0.holds = [listPath, cardPath] }
        default: await world.server.update { server in for path in [listPath, cardPath] { server.instead[path] = (503, "{}") } }
        }
        let start = await world.reads()
        await world.tasks.readColumns("WEB").value
        if how != .ownRead {
            #expect(await until { await world.reads() == start.map { $0 + 1 } })
            #expect(await world.settled())
            #expect(world.tasks.block(of: "WEB") == .forbidden)
            await world.server.update { server in
                server.instead = [:]
                server.holds = [cardPath]
            }
        }
        // The pickers are let in again with the card.
        await world.server.update { $0.instead[columnsPath] = nil }
        if fails { await world.server.update { server in for path in [minePath, mentionsPath] { server.instead[path] = (503, "{}") } } }
        let before = await world.reads()
        switch how {
        case .ownRead:
            for path in [listPath, cardPath] { #expect(await until { await world.server.isHeld(path) }) }
            await world.server.release(listPath)
        case .lists: #expect(await world.directory.load(workspace: "team"))
        case .event: await world.membership("added")
        }
        #expect(await until { await world.server.isHeld(cardPath) && world.tasks.rows("WEB") != nil && world.tasks.readsOut == 1 })
        try await Task.sleep(for: .milliseconds(20))
        #expect(await world.reads() == before)
        await world.server.release(cardPath)
        #expect(await until { await world.reads() == before.map { $0 + 1 } })
        #expect(await world.settled())
        try await Task.sleep(for: .milliseconds(20))
        #expect(await world.reads() == before.map { $0 + 1 })
        #expect(fails ? world.mine.tasksFailure != nil && world.mine.mentionsFailure != nil : world.showsAll)
    }

    /// Two projects at once: "My work" waits for the reads of both.
    @Test func myWorkWaitsForTheReadsOfEveryProjectInDoubt() async throws {
        let world = LateWorld()
        await world.opened(.list)
        await world.tasks.readList("API").value
        let api = "\(base)/projects/API"
        _ = try await world.press(.columns)
        await world.server.update { $0.holds.insert("\(api)/columns") }
        world.tasks.readColumns("API")
        #expect(await until { await world.server.isHeld("\(api)/columns") })
        await world.letIn()
        let before = await world.reads()
        await world.server.update { $0.holds = [listPath, "\(api)/tasks"] }
        for path in [columnsPath, "\(api)/columns"] { await world.server.release(path, as: ofProject(403)) }
        for path in [listPath, "\(api)/tasks"] { #expect(await until { await world.server.isHeld(path) }) }
        #expect(await until { world.keys == [] })
        await world.server.release(listPath)
        #expect(await until { world.tasks.readsOut == 1 })
        try await Task.sleep(for: .milliseconds(20))
        #expect(await world.reads() == before)
        await world.server.release("\(api)/tasks")
        #expect(await until { world.showsAll })
        #expect(await world.settled())
        #expect(await world.reads() == before.map { $0 + 1 })
    }

    /// The project is closed already: what is open of it has been asked for, and is not asked for again.
    @Test func aRefusalOfAnEarlierVisitReadsNothingOfAClosedProject() async throws {
        let world = LateWorld()
        await world.opened()
        let run = try await world.press(.people)
        #expect(await world.directory.load(workspace: "other"))
        await world.opened(.list)
        await world.server.update { server in
            server.instead[listPath] = (503, "{}")
            server.instead[columnsPath] = ofProject(403)
        }
        await world.tasks.readColumns("WEB").value
        #expect(await world.settled())
        #expect(world.tasks.block(of: "WEB") == .forbidden)
        let before = await world.server.count(listPath)
        await world.server.release(peoplePath, as: ofProject(403))
        await run.value
        #expect(await world.settled())
        #expect(await world.server.count(listPath) == before)
    }

    /// The channels of the project are not found for the person who was signed in before.
    @Test func aProjectNotFoundForAnotherAccountTakesNothing() async throws {
        let world = LateWorld()
        await world.opened()
        await world.server.update { $0.holds.insert(channelsPath) }
        let old = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await world.server.isHeld(channelsPath) })
        world.directory.reset()
        world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "s1"))
        await world.opened()
        let before = await world.reads()
        await world.server.release(channelsPath, as: ofProject(404))
        _ = await old.value
        #expect(await world.settled())
        #expect(await world.reads() == before && world.showsAll)
    }

    /// Of the message, not of the project.
    @Test func aRefusedMessageOfAnEarlierVisitTakesNothing() async throws {
        let world = LateWorld()
        await world.opened()
        let run = try await world.press(.creation)
        #expect(await world.directory.load(workspace: "other"))
        await world.opened()
        let before = await world.reads()
        await world.server.release("POST", as: refusal(403, "task.source_message_forbidden"))
        await run.value
        #expect(await world.settled())
        #expect(await world.reads() == before && world.showsAll)
    }

    // MARK: a project that comes back while the section is open

    enum Return: CaseIterable, Sendable { case event, lists, listsAfterARefusal, listsOfANewProject, ownRead }

    @Test(arguments: Return.allCases) func aReturnedProjectBringsBothHalves(how: Return) async throws {
        let world = LateWorld()
        if how == .listsOfANewProject {
            await world.server.update { $0.isIn = false }
            #expect(await world.directory.load(workspace: "team"))
            await world.mine.refresh().value
        } else {
            await world.opened()
        }
        await world.server.update { $0.isIn = false }
        switch how {
        case .listsOfANewProject: break
        // The lists before have it still: a 403 asks for no new ones.
        case .listsAfterARefusal:
            await world.server.update { $0.instead[listPath] = ofProject(403) }
            await world.tasks.readList("WEB").value
            #expect(world.directory.projectKeys.contains("WEB"))
        case .ownRead: await world.tasks.readList("WEB").value
        default: #expect(await world.directory.load(workspace: "team"))
        }
        #expect(await until { world.showsNoWeb })
        #expect(await world.settled())
        await world.server.update { $0.isIn = true }
        let before = await world.reads()
        switch how {
        case .event: await world.membership("added")
        case .lists, .listsAfterARefusal, .listsOfANewProject: #expect(await world.directory.load(workspace: "team"))
        case .ownRead: await world.tasks.readList("WEB").value
        }
        #expect(await until { world.showsAll })
        #expect(await world.settled())
        #expect(await zip(world.reads(), before).allSatisfy { $0 <= $1 + 2 })
    }

    /// The first lists are no news, and a section that nobody opened asks for nothing.
    @Test(arguments: [true, false]) func listsAskOnlyForAnOpenedSectionAndForNews(isOpened: Bool) async throws {
        let world = LateWorld()
        await world.server.update { $0.holds = ["\(base)/projects"] }
        let load = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await world.server.isHeld("\(base)/projects") })
        if isOpened { await world.mine.refresh().value }
        await world.server.release("\(base)/projects")
        #expect(await load.value)
        #expect(await world.settled())
        #expect(await world.reads() == (isOpened ? [1, 1] : [0, 0]))
        guard !isOpened else { return }
        for isIn in [false, true] {
            await world.server.update { $0.isIn = isIn }
            #expect(await world.directory.load(workspace: "team"))
            #expect(await world.settled())
        }
        #expect(await world.reads() == [0, 0])
    }

    @Test func listsWithoutNewsReadNothing() async throws {
        let world = LateWorld()
        await world.opened()
        let before = await world.reads()
        for _ in 0..<2 { #expect(await world.directory.load(workspace: "team")) }
        #expect(await world.settled())
        #expect(await world.reads() == before)
    }
}
