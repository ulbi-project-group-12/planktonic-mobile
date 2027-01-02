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
private let projectsPath = "\(base)/projects"
private let minePath = "\(base)/my-tasks"
private let mentionsPath = "\(base)/my-mentions"
private let savedPath = "\(base)/saved-messages"
private let web = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")
/// "My work" with the task of the project.
private let mineRow =
    #"[{"id":"0190f5c4-0000-7000-a000-000000000001","key":"WEB-1","number":1,"title":"Fix it","status":"TODO","column":{"id":"0190f5c4-0000-7000-b000-000000000001","name":"To do","category":"TODO"},"priority":"MEDIUM","dueAt":null,"project":{"key":"WEB","name":"Web"}}]"#
private let offline = 598

private func refusal(_ status: Int, _ code: String) -> (Int, String) {
    (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"No"}"#)
}

/// Where the reader stands.
private enum Place: CaseIterable, Sendable {
    case member
    /// A workspace admin who is not in the project: it is listed, its tasks are refused.
    case adminOutside
    case outside
    /// The project went between the two lists of one load: it is listed, its channels are not found.
    case goneAfterTheList
    case workspaceGone
}

/// Answers by where the reader is when the question comes in, and holds what it is told to.
private actor AccessServer {
    struct Held {
        let path: String
        let step: Int
        let answer: (Int, String)
        let end: CheckedContinuation<(Int, String), Never>
    }

    var place = Place.member
    var workspaceStatus = 404
    /// Instead of what is true, by path; a write is "POST" or "PATCH".
    var instead: [String: (Int, String)] = [:]
    /// The same, for the next answer only.
    var once: [String: (Int, String)] = [:]
    /// Of the paths that wait for `release`.
    var holds: (@Sendable (String) -> Bool) = { _ in false }
    var step = 0
    var title = "Fix it"
    /// Each time the project list, or the mentions, were asked for: when, and what was true.
    private(set) var told: [(step: Int, place: Place, isLists: Bool)] = []
    private(set) var held: [Held] = []
    private(set) var asked: [String] = []
    /// Called when a write comes in.
    var onWrite: (@Sendable (Int) -> Void)?

    func update(_ change: @Sendable (isolated AccessServer) -> Void) { change(self) }
    func count(_ path: String) -> Int { asked.count { $0 == path } }

    private var task: String {
        #"{"id":"0190f5c4-0000-7000-a000-000000000001","key":"WEB-1","number":1,"title":"\#(title)","description":"","status":"TODO","column":{"id":"0190f5c4-0000-7000-b000-000000000001","name":"To do","category":"TODO"},"author":{"id":"\#(me)","name":"Ada"},"assignee":null,"version":1,"createdAt":"2026-12-10T10:00:00.000Z","priority":"LOW","dueAt":null,"blockedReason":null}"#
    }

    private func truth(_ path: String) -> (Int, String) {
        if place == .workspaceGone, !path.hasPrefix(projectPath) { return refusal(workspaceStatus, "workspace.not_found") }
        let isIn = place == .member
        if !isIn, path.hasPrefix(projectPath) || path == "PATCH" || path == "POST" {
            if place == .adminOutside, path == channelsPath { return (200, "[]") }
            let isWrite = path == "PATCH" || path == "POST"
            return place == .adminOutside
                ? refusal(403, isWrite ? "task.write_forbidden" : "task.read_forbidden") : refusal(404, "project.not_found")
        }
        switch path {
        case projectsPath:
            let row = #"{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Web","key":"WEB","description":"","canCreateChannel":\#(place != .adminOutside)}"#
            return (200, place == .outside ? "[]" : "[\(row)]")
        case listPath: return (200, "[\(task)]")
        case cardPath: return (200, task)
        case "PATCH": return (200, task.replacingOccurrences(of: #""version":1"#, with: #""version":2"#))
        case "POST": return (201, task.replacingOccurrences(of: "WEB-1", with: "WEB-2").replacingOccurrences(of: "000000000001\",\"key", with: "000000000002\",\"key"))
        case columnsPath: return (200, #"[{"id":"0190f5c4-0000-7000-b000-000000000001","name":"To do","category":"TODO"}]"#)
        case peoplePath: return (200, #"[{"id":"\#(me)","name":"Ada"}]"#)
        case savedPath: return (200, #"{"items":[],"nextCursor":null}"#)
        case mentionsPath: return (200, #"{"items":[],"nextCursor":null}"#)
        default: return (200, "[]")
        }
    }

    func answer(_ path: String, _ body: String) async -> (Int, String) {
        let path = body.isEmpty ? String(path.prefix { $0 != "?" }) : path == cardPath ? "PATCH" : path == listPath ? "POST" : path
        asked.append(path)
        stopAtCap(asked.count)
        if once[path] == nil, instead[path] == nil, path == projectsPath || path == mentionsPath { told.append((step, place, path == projectsPath)) }
        if path == "PATCH" || path == "POST" { onWrite?(step) }
        let answer = once.removeValue(forKey: path) ?? instead[path] ?? truth(path)
        guard holds(path) else { return answer }
        return await withCheckedContinuation { held.append(Held(path: path, step: step, answer: answer, end: $0)) }
    }

    /// The first held answer of [path] goes.
    @discardableResult func release(_ path: String) -> Bool {
        guard let index = held.firstIndex(where: { $0.path == path }) else { return false }
        release(at: index)
        return true
    }
    /// What is held gets another answer.
    func refuseHeld(_ answer: (Int, String)) {
        held = held.map { Held(path: $0.path, step: $0.step, answer: answer, end: $0.end) }
    }
    func release(at index: Int) {
        let one = held.remove(at: index)
        one.end.resume(returning: one.answer)
    }
}

private struct Unplugged: ClientTransport {
    let base: ScriptedTransport
    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let (response, answer) = try await base.send(request, body: body, baseURL: baseURL, operationID: operationID)
        if response.status.code == offline { throw URLError(.notConnectedToInternet) }
        return (response, answer)
    }
}

@MainActor
private final class AccessWorld {
    let server = AccessServer()
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let directory: ChannelDirectory
    let realtime: RealtimeStore
    let navigation = AppNavigation()
    let clock = ManualClock()

    init() {
        let server = server
        let transport = ScriptedTransport { path, _, body in await server.answer(path, body) }
        directory = ChannelDirectory(client: client(Unplugged(base: transport), tokens), clock: ManualClock())
        realtime = RealtimeStore(
            apiBaseURL: configuration.apiBaseURL, directory: directory, currentUserID: { me }, token: { nil },
            refreshToken: {})
        navigation.shows(workspace: "team")
    }

    var store: TaskStore { directory.tasks! }

    /// The list, a pushed card and its pickers are on screen.
    func opened() async throws -> TaskStore {
        #expect(await directory.load(workspace: "team"))
        let store = try #require(directory.tasks)
        store.show(web, in: UUID(), window: UUID())
        store.open(web)
        await store.readList("WEB").value
        #expect(await until { !store.isReading })
        #expect(isShown(store))
        return store
    }

    func isShown(_ store: TaskStore) -> Bool {
        store.rows("WEB")?.count == 1 && store.item(web) != nil && store.columns["WEB"]?.items?.count == 1
            && store.people["WEB"]?.items?.count == 1
    }
    func isHidden(_ store: TaskStore) -> Bool {
        store.rows("WEB") == nil && store.item(web) == nil && store.columns["WEB"]?.items == nil
            && store.people["WEB"]?.items == nil
    }

    func settled() async -> Bool { await until { !self.store.isReading && !self.store.myWork.isReading } }

    /// The store's own reads do not go through, and what is open tells nothing.
    func breakReads(_ answer: (Int, String) = (503, "{}")) async {
        await server.update { for path in [listPath, cardPath, columnsPath, peoplePath] { $0.instead[path] = answer } }
    }
    func mendReads() async { await server.update { $0.instead = [:] } }

    func membership(_ name: String) async {
        await realtime.handle(
            SocketEvent(payload: #"["project:\#(name)",{"workspaceSlug":"team","projectKey":"WEB"}]"#)!)
    }

    func form(_ title: String = "New one") -> NewTask {
        let form = NewTask(store: store, projectKey: "WEB", clock: clock)
        if !title.isEmpty { form.title = title }
        return form
    }
}

/// Access that is refused elsewhere (UL-1092).
@MainActor
struct TaskAccessTests {
    enum Source: CaseIterable, Sendable { case lists, saved, mine }

    private func ask(_ source: Source, _ world: AccessWorld) async {
        switch source {
        case .lists: await world.directory.reload()
        case .saved: await world.directory.savedMessages()?.load()
        case .mine: await world.store.myWork.readTasks().value
        }
    }

    /// Any call that is refused the workspace closes all of it, also when the own reads do not go through.
    @Test(arguments: Source.allCases, [403, 404])
    func aRefusedWorkspaceClosesAllUntilALaterReadSucceeds(source: Source, status: Int) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        for reads in [(503, "{}"), (offline, "")] {
            await world.breakReads(reads)
            await world.server.update { ($0.place, $0.workspaceStatus) = (.workspaceGone, status) }
            await ask(source, world)
            #expect(await world.settled())
            #expect(store.isRefused && world.isHidden(store) && store.failure(web) == .workspaceGone)
            // The key stays: the list is there for the next read.
            #expect(store.lists["WEB"] != nil)
            // Failures and refusals do not open it.
            await store.readList("WEB").value
            await store.readCard(web).value
            #expect(store.isRefused && world.isHidden(store))
            await world.mendReads()
            await world.server.update { $0.place = .member }
            await store.readList("WEB").value
            #expect(await until { !store.isRefused && world.isShown(store) && store.failure(web) == nil })
            // The saved messages are asked for only while the lists let the reader in.
            await world.directory.reload()
            #expect(await world.settled())
        }
    }

    /// The other lists of the load, and all that is refused after it, ask nothing more.
    @Test(arguments: [Place.workspaceGone, .adminOutside, .outside, .goneAfterTheList])
    private func aRefusalThatStaysAsksNoMoreThanNeeded(place: Place) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update { $0.place = place }
        await world.directory.reload()
        #expect(await world.settled())
        #expect(world.isHidden(store))
        let first = await world.server.asked.count
        // The lists, asked twice at most, and one read of each thing that is open; the card and the list may each be
        // asked once more.
        for _ in 0..<5 {
            await world.directory.reload()
            #expect(await world.settled())
        }
        #expect(await world.server.asked.count - first <= 5 * 16)
        #expect(world.isHidden(store))
        await world.server.update { $0.place = .member }
        await world.directory.reload()
        #expect(await until { world.isShown(store) })
    }

    @Test(arguments: [Place.adminOutside, .outside, .goneAfterTheList], [503, offline])
    private func aProjectThatTheListsTakeAwayIsClosed(place: Place, reads: Int) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.breakReads((reads, "{}"))
        await world.server.update { $0.place = place }
        await world.directory.reload()
        #expect(await world.settled())
        #expect(world.isHidden(store) && !store.isRefused)
        #expect(store.block(of: "WEB") == (place == .outside ? .projectGone : .forbidden))
        // Later lists alone bring it back.
        await world.mendReads()
        await world.server.update { $0.place = .member }
        await world.directory.reload()
        #expect(await until { world.isShown(store) && store.block(of: "WEB") == nil })
    }

    enum Act: CaseIterable, Sendable { case columns, people, save, creation, channel }

    /// Who may read tasks may do all of these: each refusal is of the project.
    @Test(arguments: Act.allCases, [Place.adminOutside, .outside])
    private func aRefusalOfAnythingInTheProjectClosesIt(act: Act, place: Place) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.breakReads()
        let no = place == .adminOutside ? refusal(403, "task.write_forbidden") : refusal(404, "project.not_found")
        await world.server.update {
            $0.instead[projectsPath] = (503, "{}")
            for path in ["PATCH", "POST"] { $0.instead[path] = no }
        }
        switch act {
        case .columns:
            await world.server.update { $0.instead[columnsPath] = no }
            await store.readColumns("WEB").value
        case .people:
            await world.server.update { $0.instead[peoplePath] = no }
            await store.readPeople("WEB").value
        case .save: await store.save(.title("Typed"), of: web, seen: try #require(store.item(web)))?.value
        case .creation: #expect(await world.form().submit(opening: world.navigation) == false)
        case .channel:
            await world.directory.creationRefused(
                "WEB", place == .adminOutside ? .forbidden : .gone, askedAt: SavedOrder.next())
        }
        #expect(await world.settled())
        #expect(world.isHidden(store) && !store.isRefused)
        await world.mendReads()
        await store.readList("WEB").value
        #expect(await until { world.isShown(store) })
    }

    /// A member is without the lists for one read.
    @Test(arguments: [listPath, cardPath, columnsPath, peoplePath, "PATCH", "POST"], [403, 404])
    func aStrayRefusalOfTheProjectHealsByItself(path: String, status: Int) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.once[path] = refusal(status, status == 403 ? "task.read_forbidden" : "project.not_found")
        }
        switch path {
        case listPath: await store.readList("WEB").value
        case cardPath: await store.readCard(web).value
        case columnsPath: await store.readColumns("WEB").value
        case peoplePath: await store.readPeople("WEB").value
        case "PATCH": await store.save(.title("Typed"), of: web, seen: try #require(store.item(web)))?.value
        default: await world.form().submit(opening: world.navigation)
        }
        // The word of the list itself stands until somebody asks; a project not found reads the lists, which has it.
        if path == listPath, status == 403 {
            #expect(await world.settled())
            await world.directory.reload()
        }
        #expect(await until { world.isShown(store) && !store.isReading })
        // The typed value is there still.
        if path == "PATCH" {
            #expect(store.edit(of: .title, web)?.value == .title("Typed") || store.draft(of: .title, web)?.text == "Typed")
        }
    }

    /// Only the pickers are refused, always: each refusal closes all until the list is read, and it ends.
    @Test(arguments: [403, 404])
    func aPickerRefusedForeverTakesNoTasks(status: Int) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            let no = refusal(status, status == 403 ? "task.read_forbidden" : "project.not_found")
            for path in [columnsPath, peoplePath] { $0.instead[path] = no }
            $0.holds = { $0 == listPath || $0 == cardPath }
        }
        let before = await world.server.asked.count
        store.readColumns("WEB")
        #expect(await until { await world.server.held.count == 2 })
        #expect(world.isHidden(store) && store.block(of: "WEB") != nil)
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release(listPath)
        await world.server.release(cardPath)
        #expect(await until { store.rows("WEB")?.count == 1 && store.item(web) != nil && !store.isReading })
        #expect(store.columns["WEB"]?.failure?.isLoss == true && store.people["WEB"]?.failure?.isLoss == true)
        #expect(store.block(of: "WEB") == nil)
        #expect(await world.server.asked.count <= before + 24)
    }

    /// The card is refused for good, and the list never: a server that says both makes no loop either.
    @Test(arguments: [403, 404])
    func aCardRefusedForeverEnds(status: Int) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.instead[cardPath] = refusal(status, status == 403 ? "task.read_forbidden" : "project.not_found")
        }
        let before = await world.server.asked.count
        store.readCard(web)
        #expect(await until { !store.isReading })
        #expect(store.item(web) == nil)
        #expect(await world.server.asked.count <= before + 24)
    }

    /// Refused once more after its project was read again: nothing shows until the list is read, and it cannot be.
    @Test(arguments: [503, offline])
    func aSecondPickerRefusalLeavesNothing(reads: Int) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update { $0.instead[minePath] = (200, mineRow) }
        await store.myWork.readTasks().value
        #expect(store.myWork.tasks?.count == 1)
        await world.server.update {
            $0.once["PATCH"] = refusal(403, "task.write_forbidden")
            for path in [columnsPath, peoplePath] { $0.instead[path] = refusal(403, "task.read_forbidden") }
            $0.holds = { $0 == columnsPath || $0 == peoplePath }
        }
        await store.save(.title("Typed"), of: web, seen: try #require(store.item(web)))?.value
        #expect(await until { await world.server.held.count == 2 && store.rows("WEB") != nil && store.item(web) != nil })
        #expect(await until { store.myWork.tasks?.count == 1 && !store.myWork.isReading })
        await world.server.update {
            $0.place = .adminOutside
            for path in [listPath, cardPath, minePath] { $0.instead[path] = (reads, "{}") }
            $0.holds = { _ in false }
        }
        let form = world.form()
        await world.server.release(columnsPath)
        await world.server.release(peoplePath)
        #expect(await world.settled())
        #expect(world.isHidden(store) && store.myWork.tasks?.isEmpty == true && store.block(of: "WEB") == .forbidden)
        #expect(await form.submit(opening: world.navigation) == false)
        #expect(await world.server.count("POST") == 0 && form.title == "New one")
        // Back by an event: the pickers have a round of their own again.
        await world.mendReads()
        await world.server.update { $0.place = .member }
        await world.membership("added")
        #expect(await until { world.isShown(store) && store.block(of: "WEB") == nil })
    }

    enum Restart: CaseIterable, Sendable { case card, reconnect, event, lists }

    /// Both pickers were refused again and are left alone. Whoever asks next has them asked as well.
    @Test(arguments: Restart.allCases)
    func aRefusedPickerIsAskedAgainWhenSomebodyAsks(how: Restart) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            for path in [columnsPath, peoplePath] { $0.instead[path] = refusal(403, "task.read_forbidden") }
        }
        store.readColumns("WEB")
        #expect(await until { store.item(web) != nil && !store.isReading })
        await world.mendReads()
        // By itself the card leaves them.
        await store.askCard(web).value
        #expect(await world.settled())
        #expect(store.columns["WEB"]?.failure == .forbidden && store.people["WEB"]?.failure == .forbidden)
        switch how {
        case .card: store.readCard(web)
        case .reconnect: store.connected()
        case .event: await world.membership("added")
        case .lists:
            await world.directory.reload()
            store.askCard(web)
        }
        #expect(await until { world.isShown(store) })
    }

    /// Back by lists from elsewhere, and gone once more: the lists are asked for it again.
    @Test func aProjectGoneTwiceAsksTheListsTwice() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        for _ in 0..<2 {
            await world.server.update { $0.place = .outside }
            let before = await world.server.count(projectsPath)
            await store.askCard(web).value
            #expect(await world.settled())
            #expect(await world.server.count(projectsPath) == before + 1)
            await world.server.update { $0.place = .member }
            await world.directory.reload()
            #expect(await until { world.isShown(store) && !store.isReading })
        }
    }

    /// The workspace was refused and is back, and so is the project, when an older refusal of it comes.
    @Test func anOldProjectRefusalAfterTheReturnTakesNothing() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.once[columnsPath] = refusal(403, "task.read_forbidden")
            $0.holds = { $0 == columnsPath }
        }
        store.readColumns("WEB")
        #expect(await until { await world.server.held.count == 1 })
        store.workspaceRefused(askedAt: SavedOrder.next())
        #expect(await until { store.rows("WEB") != nil && store.item(web) != nil && store.readsOut == 1 })
        await world.server.release(columnsPath)
        // The picker is asked again, and that answer is still out.
        #expect(await until { await world.server.count(columnsPath) == 3 })
        #expect(store.block(of: "WEB") == nil && store.rows("WEB") != nil)
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release(columnsPath)
        #expect(await until { world.isShown(store) && !store.isReading })
    }

    /// What is asked for once goes on being asked for only while nothing comes back.
    @Test func aProjectThatIsGoneMakesNoLoopWhileASaveIsOut() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update { $0.holds = { $0 == "PATCH" } }
        let save = store.save(.title("Typed"), of: web, seen: try #require(store.item(web)))
        #expect(await until { await world.server.held.count == 1 })
        await world.server.update { $0.place = .outside }
        let before = await world.server.asked.count
        await world.directory.reload()
        #expect(await world.settled())
        #expect(await world.server.asked.count <= before + 24)
        #expect(world.isHidden(store))
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release("PATCH")
        await save?.value
        #expect(await world.settled())
        #expect(await world.server.asked.count <= before + 40)
    }

    @Test func aProjectThatIsGoneMakesNoLoopWhileACardIsOut() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.place = .outside
            $0.holds = { $0 == cardPath }
        }
        let before = await world.server.asked.count
        await world.directory.reload()
        // Each answer about the card comes after the lists that were asked for meanwhile.
        while await until({ await world.server.held.count == 1 || !store.isReading }), store.isReading {
            #expect(await until { store.readsOut == 1 })
            await quiet()
            await world.server.release(cardPath)
            try #require(await world.server.asked.count <= before + 24)
        }
        #expect(await world.settled())
        #expect(world.isHidden(store))
    }

    /// Its own word again at the end of each round of reads would ask "My work" twice.
    @Test(arguments: [false, true])
    func aRefusedActAsksMyWorkOnceAfterTheProjectsReads(asksMeanwhile: Bool) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update { $0.instead[minePath] = (200, mineRow) }
        await store.myWork.readTasks().value
        let before = await world.server.count(minePath)
        await world.server.update {
            $0.place = .adminOutside
            $0.instead[minePath] = (200, "[]")
            $0.holds = { $0 == listPath || $0 == cardPath }
        }
        await store.save(.title("Typed"), of: web, seen: try #require(store.item(web)))?.value
        #expect(await until { await world.server.held.count == 2 })
        #expect(store.myWork.tasks == [])
        #expect(await world.server.count(minePath) == before)
        // The reader asks meanwhile: that answer will do.
        if asksMeanwhile {
            await world.server.update { $0.holds = { $0 == minePath } }
            store.myWork.readTasks()
            #expect(await until { await world.server.count(minePath) == before + 1 })
        } else {
            await world.server.update { $0.holds = { _ in false } }
        }
        await world.server.release(listPath)
        await world.server.release(cardPath)
        #expect(await until { await world.server.count(minePath) == before + 1 && !store.isReading })
        await quiet()
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release(minePath)
        #expect(await world.settled())
        #expect(await world.server.count(minePath) == before + 1)
    }

    /// Two refusals come in the other order: when the newer one was asked, and why, stays.
    @Test func anOlderRefusalDoesNotMoveTheClosureBack() async throws {
        for isOfProject in [false, true] {
            let world = AccessWorld()
            let store = try await world.opened()
            await world.breakReads()
            let (old, middle, new) = (SavedOrder.next(), SavedOrder.next(), SavedOrder.next())
            if isOfProject {
                store.projectRefused("WEB", .forbidden, askedAt: new)
                store.projectRefused("WEB", .projectGone, askedAt: old, listsFollow: true)
            } else {
                store.workspaceRefused(askedAt: new)
                store.workspaceRefused(askedAt: old)
            }
            #expect(await world.settled())
            #expect(store.block(of: "WEB") == (isOfProject ? .forbidden : .workspaceGone))
            store.listed(
                projects: ["WEB"], joined: ["WEB"], channels: [], lost: [], askedAt: middle, answeredAt: SavedOrder.next())
            #expect(await world.settled())
            #expect(world.isHidden(store) && store.block(of: "WEB") == (isOfProject ? .forbidden : .workspaceGone))
        }
    }

    /// The project is refused to a read that was out when the workspace was refused. The workspace is back by another
    /// answer, and nothing has said that the project is.
    @Test(arguments: [listPath, cardPath, columnsPath, peoplePath, "PATCH"])
    func aProjectRefusalAfterOneOfTheWorkspaceStillCounts(path: String) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.once[path] = refusal(403, "task.read_forbidden")
            $0.holds = { $0 == path }
        }
        let seen = try #require(store.item(web))
        switch path {
        case listPath: store.readList("WEB")
        case cardPath: store.readCard(web)
        case columnsPath: store.readColumns("WEB")
        case peoplePath: store.readPeople("WEB")
        default: store.save(.title("Typed"), of: web, seen: seen)
        }
        #expect(await until { await world.server.held.count == 1 })
        await world.breakReads()
        store.workspaceRefused(askedAt: SavedOrder.next())
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release(path)
        #expect(await until { store.edit(of: .title, web) == nil && !store.isReading })
        await quiet()
        await store.myWork.readTasks().value
        #expect(await world.settled())
        #expect(!store.isRefused && world.isHidden(store) && store.block(of: "WEB") == .forbidden)
        await world.mendReads()
        await store.readList("WEB").value
        #expect(await until { world.isShown(store) && store.block(of: "WEB") == nil })
    }

    /// The same, but the project was read after that question: the late refusal is the older news, and the project is open
    /// once the workspace is back.
    @Test(arguments: [listPath, cardPath, columnsPath, peoplePath, "PATCH"])
    func aProjectRefusalOlderThanAReadDoesNotOutliveTheWorkspaceRefusal(path: String) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.once[path] = refusal(403, "task.read_forbidden")
            $0.holds = { $0 == path }
        }
        let seen = try #require(store.item(web))
        switch path {
        case listPath: store.readList("WEB")
        case cardPath: store.readCard(web)
        case columnsPath: store.readColumns("WEB")
        case peoplePath: store.readPeople("WEB")
        default: store.save(.title("Typed"), of: web, seen: seen)
        }
        #expect(await until { await world.server.held.count == 1 })
        if path == listPath { await store.readCard(web).value } else { await store.readList("WEB").value }
        await world.breakReads()
        store.workspaceRefused(askedAt: SavedOrder.next())
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release(path)
        #expect(await until { store.edit(of: .title, web) == nil && !store.isReading })
        await quiet()
        #expect(store.isRefused)
        await store.myWork.readTasks().value
        #expect(await world.settled())
        #expect(!store.isRefused && store.block(of: "WEB") == nil)
    }

    /// The card alone was not found while a save was out, so the other rows stay. Then the project is refused to the save.
    @Test(arguments: [403, 404])
    func aSaveOfATaskThatIsGoneStillClosesTheProject(status: Int) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update { $0.holds = { $0 == "PATCH" } }
        let save = store.save(.title("Typed"), of: web, seen: try #require(store.item(web)))
        #expect(await until { await world.server.held.count == 1 })
        await world.server.update { $0.once[cardPath] = refusal(404, "task.not_found") }
        await store.readCard(web).value
        #expect(store.rows("WEB") == [] && store.item(web) == nil && store.block(of: "WEB") == nil)
        // The answer of the save was made when it came in.
        await world.breakReads()
        await world.server.update {
            $0.instead[projectsPath] = (503, "{}")
            $0.holds = { _ in false }
            $0.refuseHeld(refusal(status, status == 403 ? "task.write_forbidden" : "project.not_found"))
        }
        await world.server.release("PATCH")
        await save?.value
        #expect(await world.settled())
        #expect(world.isHidden(store) && store.block(of: "WEB") == (status == 403 ? .forbidden : .projectGone))
        #expect(store.draft(of: .title, web)?.text == "Typed" && store.edit(of: .title, web) == nil)
        await world.mendReads()
        await store.readList("WEB").value
        #expect(await until { store.rows("WEB")?.count == 1 })
    }

    /// Of the account: the lists, Saved and "My work" say nothing of the workspace then.
    @Test(arguments: Source.allCases, ["auth.email_not_verified", "platform.blocked", "impersonation.read_only"])
    func aRefusalOfTheAccountElsewhereTakesNothing(source: Source, code: String) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update { $0.instead[minePath] = (200, mineRow) }
        await store.myWork.readTasks().value
        await world.server.update {
            for path in [projectsPath, savedPath, minePath] { $0.instead[path] = refusal(403, code) }
        }
        let before = await world.server.asked.count
        await ask(source, world)
        #expect(await world.settled())
        #expect(!store.isRefused && !store.myWork.isRefused && world.isShown(store) && store.block(of: "WEB") == nil)
        #expect(store.myWork.tasks?.count == 1)
        #expect(store.myWork.tasksFailure == (source == .mine ? .unavailable : nil))
        // Nothing is read again for it.
        #expect(await world.server.asked.count <= before + 4)
    }

    /// Nothing of the project is here, and a new task was meant for it.
    @Test func aProjectWithNothingHereIsClosedByTheLists() async throws {
        let world = AccessWorld()
        #expect(await world.directory.load(workspace: "team"))
        let form = world.form()
        #expect(form.block == nil)
        await world.server.update { $0.place = .outside }
        await world.directory.reload()
        #expect(form.block == .projectGone)
        #expect(await form.submit(opening: world.navigation) == false)
        #expect(await world.server.count("POST") == 0 && form.title == "New one")
    }

    /// The reader came into it after the last lists, so the next ones lack it for the first time.
    @Test(arguments: [listPath, cardPath, columnsPath, peoplePath])
    func whatWasReadBetweenTheListsGoesWithThem(path: String) async throws {
        let world = AccessWorld()
        #expect(await world.directory.load(workspace: "team"))
        let store = world.store
        store.listed(projects: [], joined: [], channels: [], lost: [], askedAt: SavedOrder.next(), answeredAt: SavedOrder.next())
        switch path {
        case listPath: await store.readList("WEB").value
        case cardPath: await store.readCard(web).value
        case columnsPath: await store.readColumns("WEB").value
        default: await store.readPeople("WEB").value
        }
        #expect(store.block(of: "WEB") == nil)
        await world.breakReads()
        store.listed(projects: [], joined: [], channels: [], lost: [], askedAt: SavedOrder.next(), answeredAt: SavedOrder.next())
        #expect(await world.settled())
        #expect(world.isHidden(store) && store.block(of: "WEB") == .projectGone)
    }

    /// Of the account, not of the project: nothing goes, and nothing more is asked.
    @Test(arguments: ["auth.email_not_verified", "platform.blocked", "impersonation.read_only"])
    func aRefusalOfTheAccountTakesNothing(code: String) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        let paths = [listPath, cardPath, columnsPath, peoplePath, "PATCH", "POST"]
        await world.server.update { for path in paths { $0.instead[path] = refusal(403, code) } }
        await store.readList("WEB").value
        await store.readCard(web).value
        await store.readColumns("WEB").value
        await store.readPeople("WEB").value
        let form = world.form()
        #expect(await form.submit(opening: world.navigation) == false)
        #expect(form.failure == .refused && form.block == nil && form.title == "New one")
        #expect(world.isShown(store) && store.block(of: "WEB") == nil)
        await store.save(.title("Typed"), of: web, seen: try #require(store.item(web)))?.value
        #expect(await world.settled())
        #expect(world.isShown(store) && store.block(of: "WEB") == nil)
        #expect(store.edit(of: .title, web)?.value == .title("Typed"))
        #expect(await world.server.count(projectsPath) == 1)
    }

    /// The lists are back, and the read of the tasks failed meanwhile: the next lists bring them.
    @Test func laterListsReadWhatIsEmpty() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.membership("removed")
        #expect(await world.settled())
        await world.breakReads()
        await world.membership("removed")
        #expect(await world.settled())
        await world.server.update { $0.instead[cardPath] = nil }
        await store.readCard(web).value
        #expect(store.rows("WEB") == nil && store.item(web) != nil && store.block(of: "WEB") == nil)
        await world.mendReads()
        await world.directory.reload()
        #expect(await until { store.rows("WEB")?.count == 1 })
    }

    @Test(arguments: Source.allCases)
    func aStrayRefusalOfTheWorkspaceHealsByItself(source: Source) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        let path = [Source.lists: projectsPath, .saved: savedPath, .mine: minePath][source]!
        await world.server.update { $0.once[path] = refusal(404, "workspace.not_found") }
        let before = await world.server.count(listPath)
        await ask(source, world)
        #expect(await until { !store.isRefused && world.isShown(store) && !store.isReading })
        #expect(await world.server.count(listPath) <= before + 2)
    }

    /// Asked before the answer that is on screen: it takes nothing, and what is open is read once.
    @Test(arguments: [Source.lists, .saved, .mine])
    func aRefusalOlderThanWhatIsShownIsOnlyAskedAbout(source: Source) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        let path = [Source.lists: projectsPath, .saved: savedPath, .mine: minePath][source]!
        await world.server.update {
            $0.once[path] = refusal(404, "workspace.not_found")
            $0.holds = { $0 == path }
        }
        let old = Task { await ask(source, world) }
        #expect(await until { await world.server.held.count == 1 })
        await store.readList("WEB").value
        await store.readCard(web).value
        let before = await world.server.count(listPath)
        await world.server.update { $0.holds = { $0 == listPath } }
        await world.server.release(path)
        #expect(await until { await world.server.count(listPath) == before + 1 })
        // The answer to that read is still out.
        #expect(!store.isRefused && store.rows("WEB")?.count == 1 && store.item(web) != nil)
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release(listPath)
        await old.value
        #expect(await world.settled())
        #expect(world.isShown(store))
    }

    @Test(arguments: [403, 404])
    func aProjectRefusalOlderThanWhatIsShownIsOnlyAskedAbout(status: Int) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        for path in [columnsPath, "PATCH", "POST"] {
            await world.server.update {
                $0.once[path] = refusal(status, status == 403 ? "task.write_forbidden" : "project.not_found")
                $0.holds = { $0 == path }
            }
            let act: Task<Void, Never>
            switch path {
            case columnsPath: act = store.readColumns("WEB")
            case "PATCH":
                let seen = try #require(store.item(web))
                act = try #require(store.save(.title("Typed"), of: web, seen: seen))
            default: act = Task { await world.form().submit(opening: world.navigation) }
            }
            #expect(await until { await world.server.held.count == 1 })
            await store.readList("WEB").value
            await world.server.update { $0.holds = { $0 == listPath } }
            await world.server.release(path)
            #expect(await until { await world.server.held.contains { $0.path == listPath } })
            #expect(store.rows("WEB")?.count == 1 && store.item(web) != nil && store.block(of: "WEB") == nil, "\(path)")
            await world.server.update { $0.holds = { _ in false } }
            await world.server.release(listPath)
            await act.value
            #expect(await world.settled())
        }
        #expect(store.edit(of: .title, web)?.value == .title("Typed"))
    }

    /// The answer to a question from before the refusal brings nothing back.
    @Test(arguments: [listPath, cardPath, columnsPath, peoplePath])
    func anAnswerAskedBeforeTheRefusalBringsNothing(path: String) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update { $0.holds = { $0 == path } }
        switch path {
        case listPath: store.readList("WEB")
        case cardPath: store.readCard(web)
        case columnsPath: store.readColumns("WEB")
        default: store.readPeople("WEB")
        }
        #expect(await until { await world.server.held.count == 1 })
        await world.server.update {
            $0.place = .workspaceGone
            $0.holds = { _ in false }
        }
        await world.breakReads()
        await world.directory.savedMessages()?.load()
        #expect(store.isRefused)
        await world.server.release(path)
        #expect(await world.settled())
        #expect(store.isRefused && world.isHidden(store))
    }

    /// The lists were asked for before the refusal and come after it.
    @Test func listsAskedBeforeTheRefusalDoNotOpenIt() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update { $0.holds = { $0 == projectsPath } }
        let load = Task { await world.directory.reload() }
        #expect(await until { await world.server.held.count == 1 })
        await world.breakReads()
        store.workspaceRefused(askedAt: SavedOrder.next())
        #expect(await world.settled())
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release(projectsPath)
        await load.value
        #expect(await world.settled())
        #expect(store.isRefused && world.isHidden(store))
    }

    /// Refused again while a card is being read: that answer says nothing now, so the card is asked for once more.
    @Test func aReadThatWasOutDuringTheSecondRefusalIsAskedAgain() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.breakReads()
        await world.server.update {
            $0.instead[cardPath] = nil
            $0.holds = { $0 == cardPath }
        }
        store.workspaceRefused(askedAt: SavedOrder.next())
        #expect(await until { await world.server.held.count == 1 && store.readsOut == 1 })
        store.workspaceRefused(askedAt: SavedOrder.next())
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release(cardPath)
        #expect(await until { !store.isRefused && store.item(web) != nil })
    }

    /// The read went out after the last of the lists was answered: they are the older word.
    @Test func listsOlderThanAReadTakeNothing() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        let (askedAt, answeredAt) = (SavedOrder.next(), SavedOrder.next())
        for path in [listPath, cardPath, columnsPath, peoplePath] {
            switch path {
            case listPath: await store.readList("WEB").value
            case cardPath: await store.readCard(web).value
            case columnsPath: await store.readColumns("WEB").value
            default: await store.readPeople("WEB").value
            }
        }
        store.listed(projects: [], joined: [], channels: [], lost: [], askedAt: askedAt, answeredAt: answeredAt)
        #expect(world.isShown(store) && !store.isReading)
    }

    /// Failures of the reads elsewhere take nothing.
    @Test(arguments: Source.allCases, [(500, "{}"), (503, "{}"), (offline, ""), (429, "{}")])
    func aFailureElsewhereTakesNothing(source: Source, answer: (Int, String)) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.breakReads(answer)
        await world.server.update { for path in [projectsPath, savedPath, minePath] { $0.instead[path] = answer } }
        await ask(source, world)
        await store.readList("WEB").value
        #expect(await world.settled())
        #expect(world.isShown(store) && !store.isRefused && store.block(of: "WEB") == nil)
    }

    /// The refusal of a message the task is made from is about that message.
    @Test func aRefusalOfTheActTakesNothing() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update { $0.instead["POST"] = refusal(403, "task.source_message_forbidden") }
        let before = await world.server.asked.count
        #expect(await world.form().submit(opening: world.navigation) == false)
        #expect(await world.settled())
        #expect(world.isShown(store) && store.block(of: "WEB") == nil)
        #expect(await world.server.asked.count == before + 1)
    }

    enum Return: CaseIterable, Sendable { case lists, reconnect, event, screen, mine }

    @Test(arguments: Return.allCases)
    func theListsAreBackByThemselves(how: Return) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update { $0.place = .workspaceGone }
        await world.directory.reload()
        #expect(await world.settled())
        #expect(store.isRefused && world.isHidden(store))
        await world.server.update { $0.place = .member }
        let before = await world.server.count(listPath)
        switch how {
        case .lists: await world.directory.reload()
        case .reconnect: store.connected()
        case .event: await world.membership("added")
        case .screen: store.reopen("WEB")
        case .mine: await store.myWork.readTasks().value
        }
        #expect(await until { !store.isRefused && world.isShown(store) && !store.isReading })
        #expect(await world.server.count(listPath) <= before + 2)
    }

    /// The screen of the refused workspace asks for the project it would show, also one that was never read.
    @Test func theRefusedScreenReadsTheProjectItWouldShow() async throws {
        let world = AccessWorld()
        #expect(await world.directory.load(workspace: "team"))
        let store = world.store
        store.reopen("WEB")
        #expect(!store.isReading)
        await world.server.update { $0.place = .workspaceGone }
        await world.directory.savedMessages()?.load()
        #expect(store.isRefused && !store.isReading)
        await world.server.update { $0.place = .member }
        store.reopen("WEB")
        #expect(await until { !store.isRefused && store.rows("WEB")?.count == 1 })
    }

    // MARK: what is typed

    @Test(arguments: [Place.workspaceGone, .adminOutside, .outside])
    private func whatIsTypedStaysAndIsNotSent(place: Place) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        let seen = try #require(store.item(web))
        store.beginTyping(.title, of: web, seen: seen)
        store.type("Typed", in: .title, of: web)
        await world.server.update { $0.place = place }
        await world.directory.reload()
        #expect(await world.settled())
        #expect(world.isHidden(store) && store.draft(of: .title, web)?.text == "Typed" && store.hasUnsavedText("WEB-1"))
        // The card was on screen a moment ago.
        store.saveTyped(.title, of: web)
        store.save(.title("Other"), of: web, seen: seen)
        #expect(await world.settled())
        #expect(await world.server.count("PATCH") == 0)
        #expect(store.draft(of: .title, web)?.text == "Typed")
        await world.server.update { $0.place = .member }
        await world.directory.reload()
        #expect(await until { world.isShown(store) })
        store.saveTyped(.title, of: web)
        #expect(await until { await world.server.count("PATCH") == 1 && store.edit(of: .title, web)?.isSaving != true })
    }

    /// Kept after a failure, and the own reads tell nothing: the text is for later, the picked value goes.
    @Test func aFailedValueOfARefusedWorkspaceIsKeptAsText() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        let seen = try #require(store.item(web))
        await world.server.update { $0.instead["PATCH"] = (500, "{}") }
        await store.save(.title("Typed"), of: web, seen: seen)?.value
        await store.save(.priority("HIGH"), of: web, seen: seen)?.value
        #expect(await world.settled())
        #expect(store.edit(of: .title, web) != nil && store.edit(of: .priority, web) != nil)
        await world.breakReads()
        store.workspaceRefused(askedAt: SavedOrder.next())
        #expect(store.edit(of: .title, web) == nil && store.edit(of: .priority, web) == nil)
        #expect(store.draft(of: .title, web)?.text == "Typed")
    }

    /// The lists of one load are all refused: that is one refusal, and what is open is read once.
    @Test func theRefusalsOfOneLoadAreOne() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.breakReads()
        let before = await world.server.count(listPath)
        let askedAt = SavedOrder.next()
        await world.server.update { $0.holds = { $0 == listPath } }
        store.workspaceRefused(askedAt: askedAt)
        #expect(await until { await world.server.held.count == 1 })
        // The read is out when the other lists say the same.
        for _ in 0..<2 { store.workspaceRefused(askedAt: askedAt) }
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release(listPath)
        #expect(await world.settled())
        #expect(store.isRefused)
        #expect(await world.server.count(listPath) == before + 1)
    }

    /// The save was out for a new token when the refusal came.
    @Test(arguments: [Place.workspaceGone, .outside])
    private func aSaveThatWaitsForATokenDoesNotLeave(place: Place) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.once["PATCH"] = refusal(401, "auth.token_expired")
            $0.instead["/api/auth/refresh"] = (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            $0.holds = { $0 == "/api/auth/refresh" }
        }
        let seen = try #require(store.item(web))
        let save = try #require(store.save(.title("Typed"), of: web, seen: seen))
        #expect(await until { await world.server.held.count == 1 })
        // The other reads would wait for the token too.
        if place == .workspaceGone { store.workspaceRefused(askedAt: SavedOrder.next()) } else { await world.membership("removed") }
        #expect(world.isHidden(store))
        await world.server.update {
            $0.place = place
            $0.holds = { _ in false }
        }
        await world.server.release("/api/auth/refresh")
        await save.value
        #expect(await world.settled())
        #expect(await world.server.count("PATCH") == 1)
        #expect(world.isHidden(store) && store.draft(of: .title, web)?.text == "Typed")
    }

    @Test(arguments: [Place.workspaceGone, .adminOutside, .outside])
    private func aFormOfALostProjectSendsNothingAndKeepsItsText(place: Place) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        let form = world.form()
        await world.server.update { $0.place = place }
        await world.directory.reload()
        #expect(await world.settled())
        #expect(form.block == (place == .workspaceGone ? .workspaceGone : place == .outside ? .projectGone : .forbidden))
        #expect(await form.submit(opening: world.navigation) == false)
        #expect(await world.server.count("POST") == 0 && form.title == "New one")
        // The lists that a press asked for while the reader was out are an older word than the next press.
        #expect(await world.settled())
        #expect(world.isHidden(store))
        await world.server.update { $0.place = .member }
        // The press itself finds out that the reader is back.
        #expect(await form.submit(opening: world.navigation))
        #expect(await world.server.count("POST") == 1)
    }

    /// Without a connection the list tells nothing, so nothing is sent.
    @Test func aPressWithoutAConnectionSendsNothingToALostProject() async throws {
        let world = AccessWorld()
        _ = try await world.opened()
        let form = world.form()
        await world.breakReads((offline, ""))
        await world.membership("removed")
        #expect(await form.submit(opening: world.navigation) == false)
        #expect(await world.server.count("POST") == 0 && form.block == .projectGone && !form.submitting)
    }

    /// Pressed in a lost project. The card lets the reader in while the list, which the press asked for, fails or does not
    /// answer: only the list decides.
    @Test(arguments: [true, false])
    func onlyItsOwnListLetsAPressGoOn(answers: Bool) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.instead[listPath] = (503, "{}")
            $0.holds = { $0 == listPath || $0 == cardPath }
        }
        await world.membership("removed")
        let form = world.form()
        #expect(form.block == .projectGone)
        let press = Task { await form.submit(opening: world.navigation) }
        #expect(await until { await world.server.held.count == 2 && form.submitting })
        await world.server.update { $0.holds = { $0 == listPath } }
        await world.server.release(cardPath)
        #expect(await until { store.block(of: "WEB") == nil && store.item(web) != nil && form.submitting })
        if answers {
            await world.server.update { $0.holds = { _ in false } }
            while await world.server.release(listPath) {}
        } else {
            #expect(await until { world.clock.waiting > 0 })
            world.clock.advance(by: .seconds(31))
        }
        #expect(await press.value == false)
        #expect(await world.server.count("POST") == 0 && form.title == "New one" && !form.submitting)
        await world.server.update { $0.holds = { _ in false } }
        while await world.server.release(listPath) {}
        #expect(await world.settled())
    }

    /// Pressed, and waiting for a new token when the project is lost; the reader may leave the workspace then.
    @Test(arguments: [true, false])
    func aNewTaskThatWaitsForATokenDoesNotLeaveForALostProject(switches: Bool) async throws {
        let world = AccessWorld()
        _ = try await world.opened()
        await world.server.update {
            $0.once["POST"] = refusal(401, "auth.token_expired")
            $0.instead["/api/auth/refresh"] = (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            $0.holds = { $0 == "/api/auth/refresh" }
        }
        let form = world.form()
        let press = Task { await form.submit(opening: world.navigation) }
        #expect(await until { await world.server.held.count == 1 })
        await world.server.update { $0.place = .outside }
        await world.membership("removed")
        // The lists of the other workspace wait for the token too.
        let away = switches ? Task { _ = await world.directory.load(workspace: "other") } : nil
        if switches { #expect(await until { world.directory.workspaceSlug == "other" }) }
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release("/api/auth/refresh")
        #expect(await press.value == false)
        await away?.value
        #expect(await world.server.count("POST") == 1 && form.title == "New one")
    }

    // MARK: there and back

    /// What the new visit hears: an event, a refusal of the workspace, or its lists.
    enum NextVisit: CaseIterable, Sendable { case event, refusal, lists, nothing }

    /// The token is asked for, the reader goes to another workspace and comes back: a new store shows this one now.
    private func thereAndBack(_ heard: NextVisit, _ world: AccessWorld, breaksReads: Bool = false) async throws -> TaskStore {
        let old = world.store
        await world.directory.load(workspace: "other")
        if heard == .lists { await world.server.update { $0.place = .outside } }
        await world.directory.load(workspace: "team")
        let store = world.store
        #expect(store !== old && store.isLive)
        if breaksReads {
            await world.breakReads()
            await world.server.update { $0.instead[projectsPath] = (503, "{}") }
        }
        switch heard {
        case .event:
            await world.server.update { $0.place = .outside }
            await world.membership("removed")
        case .refusal:
            await world.server.update { $0.place = .workspaceGone }
            store.workspaceRefused(askedAt: SavedOrder.next())
        case .lists, .nothing: break
        }
        return store
    }

    private func expireToken(for path: String, _ world: AccessWorld) async {
        await world.server.update {
            $0.once[path] = refusal(401, "auth.token_expired")
            $0.instead["/api/auth/refresh"] = (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            $0.holds = { $0 == "/api/auth/refresh" }
        }
    }

    private func releaseToken(_ world: AccessWorld) async {
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release("/api/auth/refresh")
    }

    @Test(arguments: NextVisit.allCases)
    func aNewTaskThatWaitsHearsOfALossInTheNextVisit(heard: NextVisit) async throws {
        let world = AccessWorld()
        _ = try await world.opened()
        await expireToken(for: "POST", world)
        let form = world.form()
        let press = Task { await form.submit(opening: world.navigation) }
        #expect(await until { await world.server.held.count == 1 })
        let store = try await thereAndBack(heard, world)
        #expect((store.block(of: "WEB") == nil) == (heard == .nothing))
        await releaseToken(world)
        #expect(await press.value == false)
        #expect(await world.server.count("POST") == (heard == .nothing ? 2 : 1) && form.title == "New one")
    }

    @Test(arguments: NextVisit.allCases)
    func aSaveThatWaitsHearsOfALossInTheNextVisit(heard: NextVisit) async throws {
        let world = AccessWorld()
        let old = try await world.opened()
        await expireToken(for: "PATCH", world)
        let seen = try #require(old.item(web))
        let save = try #require(old.save(.title("Typed"), of: web, seen: seen))
        #expect(await until { await world.server.held.count == 1 })
        let store = try await thereAndBack(heard, world)
        await releaseToken(world)
        await save.value
        #expect(await world.settled())
        #expect(await world.server.count("PATCH") == (heard == .nothing ? 2 : 1))
        #expect(store.draft(of: .title, web)?.text == (heard == .nothing ? nil : "Typed"))
    }

    /// The loss is heard in the second visit, nothing lets the reader in again, and they go on switching.
    @Test(arguments: [["other"], ["other", "team"], ["other", "team", "other"], ["other", "team", "other", "team"]], [NextVisit.event, .refusal])
    func aLossOutlivesAnyNumberOfVisits(switches: [String], heard: NextVisit) async throws {
        let world = AccessWorld()
        let old = try await world.opened()
        await expireToken(for: "POST", world)
        let form = world.form()
        let press = Task { await form.submit(opening: world.navigation) }
        #expect(await until { await world.server.held.count == 1 })
        _ = try await thereAndBack(heard, world, breaksReads: true)
        for workspace in switches { await world.directory.load(workspace: workspace) }
        #expect(old.block(of: "WEB") == (heard == .event ? .projectGone : .workspaceGone))
        await releaseToken(world)
        #expect(await press.value == false)
        #expect(await world.server.count("POST") == 1 && form.title == "New one")
        // Lists asked later let the reader in, also in a visit that heard nothing of it.
        await world.mendReads()
        await world.server.update { $0.place = .member }
        await world.directory.load(workspace: "team")
        #expect(await until { world.store.block(of: "WEB") == nil })
    }

    /// Both were out together. The lists were asked later than the refused question, but before its refusal was heard.
    @Test func listsAskedBeforeTheRefusalWasHeardDoNotTakeItBack() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.once[cardPath] = refusal(403, "task.read_forbidden")
            $0.holds = { $0 == cardPath || $0 == projectsPath }
        }
        store.readCard(web)
        #expect(await until { await world.server.held.count == 1 })
        let lists = Task { await world.directory.reload() }
        #expect(await until { await world.server.held.count == 2 })
        await world.breakReads()
        await world.server.update { $0.holds = { $0 == projectsPath } }
        await world.server.release(cardPath)
        #expect(await until { store.block(of: "WEB") == .forbidden && !store.isReading })
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release(projectsPath)
        _ = await lists.value
        #expect(await world.settled())
        #expect(store.block(of: "WEB") == .forbidden)
        await world.directory.reload()
        #expect(await until { store.block(of: "WEB") == nil })
    }

    /// The same for a read of the project's own that is out when a refusal of a closed project is heard late.
    @Test func aListAskedBeforeALateRefusalWasHeardDoesNotTakeItBack() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.once[listPath] = refusal(403, "task.read_forbidden")
            $0.once[cardPath] = refusal(403, "task.read_forbidden")
            $0.holds = { $0 == listPath || $0 == cardPath }
        }
        store.readList("WEB")
        #expect(await until { await world.server.held.count == 1 })
        store.readCard(web)
        #expect(await until { await world.server.held.count == 2 })
        await world.server.release(listPath)
        #expect(await until { store.block(of: "WEB") == .forbidden })
        // Asked now, while the word on the card is still on its way.
        store.readList("WEB")
        #expect(await until { await world.server.held.count == 2 })
        let heard = store.unsaved.closed["WEB"]?.heardAt ?? 0
        await world.server.release(cardPath)
        #expect(await until { store.unsaved.closed["WEB"]?.heardAt ?? 0 > heard })
        await world.server.release(listPath)
        // The next one, by itself.
        #expect(await until { await world.server.held.contains { $0.path == listPath } })
        #expect(store.block(of: "WEB") == .forbidden && world.isHidden(store))
        await world.server.update { $0.holds = { _ in false } }
        while await world.server.release(listPath) {}
        while await world.server.release(cardPath) {}
        #expect(await until { store.block(of: "WEB") == nil && world.isShown(store) })
    }

    /// The answer to a card is dropped for a refusal of its project that is heard late: it is asked for once more.
    @Test(arguments: [200, 503, 403]) func aCardWhoseAnswerIsDroppedDoesNotLoadForever(status: Int) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.once[listPath] = refusal(403, "task.read_forbidden")
            $0.holds = { $0 == listPath || $0 == cardPath }
        }
        store.readList("WEB")
        #expect(await until { await world.server.held.count == 1 })
        if status != 200 { await world.server.update { $0.once[cardPath] = refusal(status, "task.read_forbidden") } }
        store.workspaceRefused(askedAt: SavedOrder.next())
        #expect(await until { await world.server.held.contains { $0.path == cardPath } })
        await world.server.release(listPath)
        #expect(await until { store.block(of: "WEB") != nil && store.unsaved.closed["WEB"] != nil })
        await world.directory.reload()
        #expect(!store.isRefused)
        await world.server.release(cardPath)
        await world.server.update { $0.holds = { _ in false } }
        while await world.server.release(listPath) {}
        while await world.server.release(cardPath) {}
        #expect(await until { store.item(web) != nil && !store.isReading })
        #expect(world.isShown(store))
    }

    /// The list has been let in since the card was asked for: the refusal of the card is the older news, and it is read again.
    @Test func aCardRefusedBeforeItsListWasLetInIsReadAgain() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.once[listPath] = refusal(403, "task.read_forbidden")
            $0.holds = { $0 == listPath || $0 == cardPath }
        }
        store.readList("WEB")
        #expect(await until { await world.server.held.count == 1 })
        await world.server.update { $0.once[cardPath] = refusal(403, "task.read_forbidden") }
        store.workspaceRefused(askedAt: SavedOrder.next())
        #expect(await until { await world.server.held.contains { $0.path == cardPath } })
        await world.server.release(listPath)
        #expect(await until { store.block(of: "WEB") != nil && store.unsaved.closed["WEB"] != nil })
        await world.directory.reload()
        await world.server.update { $0.holds = { $0 == cardPath } }
        while await world.server.release(listPath) {}
        #expect(await until { store.block(of: "WEB") == nil && store.lists["WEB"]?.items != nil })
        await world.server.update { $0.holds = { _ in false } }
        while await world.server.release(cardPath) {}
        #expect(await until { store.item(web) != nil && !store.isReading })
        #expect(world.isShown(store))
    }

    /// The same for the workspace.
    @Test func listsAskedBeforeTheRefusalOfTheWorkspaceWasHeardDoNotTakeItBack() async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.breakReads()
        let askedAt = SavedOrder.next()
        await world.server.update {
            for path in [minePath, mentionsPath] { $0.instead[path] = (503, "{}") }
            $0.holds = { $0 == projectsPath }
        }
        let lists = Task { await world.directory.reload() }
        #expect(await until { await world.server.held.count == 1 })
        store.workspaceRefused(askedAt: askedAt)
        await world.server.update { $0.holds = { _ in false } }
        await world.server.release(projectsPath)
        _ = await lists.value
        #expect(await world.settled())
        #expect(store.isRefused)
        await world.directory.reload()
        #expect(await until { !store.isRefused })
    }

    /// Nothing of the refusals is left after a sign-out.
    @Test(arguments: [true, false]) func aSignOutForgetsTheRefusals(ofWorkspace: Bool) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        await world.breakReads()
        if ofWorkspace { store.workspaceRefused(askedAt: SavedOrder.next()) } else { await world.membership("removed") }
        #expect(store.block(of: "WEB") != nil)
        world.directory.reset()
        #expect(store.block(of: "WEB") == nil)
    }

    /// The event is of a workspace that is not on screen.
    @Test(arguments: [true, false])
    func aRemovalHeardInAnotherWorkspaceHoldsWhatWaits(saves: Bool) async throws {
        let world = AccessWorld()
        let store = try await world.opened()
        let path = saves ? "PATCH" : "POST"
        await expireToken(for: path, world)
        let seen = try #require(store.item(web))
        let form = world.form()
        let work = Task {
            if saves { await store.save(.title("Typed"), of: web, seen: seen)?.value } else { _ = await form.submit(opening: world.navigation) }
        }
        #expect(await until { await world.server.held.count == 1 })
        await world.directory.load(workspace: "other")
        await world.server.update { $0.place = .outside }
        await world.membership("removed")
        await releaseToken(world)
        await work.value
        #expect(await world.server.count(path) == 1)
        #expect(!saves || store.edit(of: .title, web)?.value == .title("Typed"))
        // The task has not changed: the reader is out.
        #expect(!saves || store.edit(of: .title, web)?.trouble == .failed(.forbidden))
    }

    /// Another account opens the same workspace while the token of the first one is asked for.
    @Test func aNewTaskThatWaitsNeverLeavesForAnotherAccount() async throws {
        let world = AccessWorld()
        _ = try await world.opened()
        await expireToken(for: "POST", world)
        let form = world.form()
        let press = Task { await form.submit(opening: world.navigation) }
        #expect(await until { await world.server.held.count == 1 })
        world.directory.reset()
        world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "s1"))
        await world.directory.load(workspace: "team")
        #expect(world.store.block(of: "WEB") == nil)
        await releaseToken(world)
        #expect(await press.value == false)
        #expect(await world.server.count("POST") == 1)
    }

    // MARK: another visit

    @Test(arguments: [true, false])
    func aRefusalOfAnotherVisitTakesNothing(signsOut: Bool) async throws {
        let world = AccessWorld()
        let old = try await world.opened()
        let ticket = try #require(world.directory.requestTicket())
        if signsOut {
            world.directory.reset()
            world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "s1"))
        } else {
            await world.directory.load(workspace: "other")
        }
        let store = try await world.opened()
        world.directory.workspaceRefused(to: ticket, askedAt: SavedOrder.next())
        old.workspaceRefused(askedAt: SavedOrder.next())
        old.projectRefused("WEB", .forbidden, askedAt: SavedOrder.next())
        #expect(await world.settled())
        #expect(world.isShown(store) && !store.isRefused && !old.isRefused && !old.isReading)
    }
}

// MARK: any order

/// Refusals from every side, reads, reconnects, returns and typed text in any order, against the one rule: after a
/// refusal nothing shows until an answer to a later question lets the reader in; an older refusal takes nothing.
@MainActor
private final class AccessChaos {
    private var random: SeededRandom
    private let seed: UInt64
    private let world = AccessWorld()
    private let isAdmin: Bool
    private var log: [String] = []
    private var step = 0

    /// When the newest question was asked whose refusal, or loss, closed all or the project; and the newest that let in.
    private var closedAt: Int { max(workspaceClosedAt, projectClosedAt) }
    private var workspaceClosedAt = 0
    private var projectClosedAt = 0
    private var workspaceProof = 0
    private var projectProof = 0
    /// The newest good answer of each read.
    private var good: [String: Int] = [:]
    /// When the newest question was asked that found the task gone, and not the project.
    private var taskGoneAt = 0
    private var hadRows = true
    /// How often a refusal closed the project since somebody asked for it: the list is read by itself for the first only.
    private var closings = 0
    /// The answer that went in this step was the list's own.
    private var listAnswered = false
    private var seenTold = 0
    private var typed: String?
    private var words = 0
    /// When the reader last came back from another workspace: what this one's store before asked for tells nothing.
    private var visitAt = 0
    private var presses: [Task<Bool, Never>] = []
    private let writes = Writes()
    private var seenWrites = 0

    private nonisolated static let own = [listPath, cardPath, columnsPath, peoplePath]
    private nonisolated static let waits = Set(own + [savedPath, minePath, "PATCH", refreshPath])
    private nonisolated static let refreshPath = "/api/auth/refresh"

    init(seed: UInt64) {
        self.seed = seed
        random = SeededRandom(mixing: seed)
        isAdmin = seed % 2 == 0
    }

    private func pick(_ count: Int) -> Int { Int.random(in: 0..<count, using: &random) }
    private var state: String {
        "refused \(store.isRefused), rows \(String(describing: store.rows("WEB")?.count)) \(String(describing: store.lists["WEB"]?.failure)), card \(hasItem) \(String(describing: store.failure(web))), pickers \(String(describing: store.columns["WEB"])) \(String(describing: store.people["WEB"]))"
    }
    private var text: Comment { "seed \(seed)\(isAdmin ? " admin" : ""), \(state): \(log.joined(separator: ", "))" }
    private var store: TaskStore { world.store }
    private var hasRows: Bool { store.rows("WEB") != nil }
    private var hasItem: Bool { store.item(web) != nil }

    /// Until nothing new is asked for.
    private func quiet() async {
        var (last, same) = (-1, 0)
        for _ in 0..<400 where same < 3 {
            for _ in 0..<8 { await Task.yield() }
            try? await Task.sleep(for: .microseconds(100))
            let now = await world.server.asked.count
            let visitAt = visitAt
            let out = await world.server.held.count { Self.own.contains($0.path) && $0.step >= visitAt }
            let isStill = now == last && store.readsOut == out
            (last, same) = (now, isStill ? same + 1 : 0)
        }
        // They are answered at once: their own order has its tests above.
        for one in await world.server.told.dropFirst(seenTold) {
            seenTold += 1
            switch one.place {
            case .workspaceGone: workspaceClosedAt = max(workspaceClosedAt, one.step)
            case _ where !one.isLists: workspaceProof = one.step
            case .member: (workspaceProof, projectProof) = (one.step, one.step)
            default: (workspaceProof, projectClosedAt) = (one.step, one.step)
            }
        }
    }

    /// What shows and may not, or is missing with nobody asking.
    private func wrong() async -> String? {
        let list = good[listPath] ?? 0
        let card = good[cardPath] ?? 0
        if hasRows, list < closedAt { return "rows of \(list) after \(closedAt)" }
        if hasItem, max(list, card) < taskGoneAt { return "a card of \(card) after its task was gone at \(taskGoneAt)" }
        if hasItem, max(list, card) < closedAt { return "a card of \(card) after \(closedAt)" }
        if store.columns["WEB"]?.items != nil, good[columnsPath, default: 0] < closedAt { return "columns" }
        if store.people["WEB"]?.items != nil, good[peoplePath, default: 0] < closedAt { return "people" }
        // One read of the list follows, so a stray refusal costs no more than that.
        if hadRows, !hasRows, !listAnswered, closings < 2, await !world.server.held.contains(where: { $0.path == listPath }) {
            return "nobody asks for the list"
        }
        if let typed, store.edit(of: .title, web)?.value != .title(typed), store.draft(of: .title, web)?.text != typed {
            return "\(typed) is lost"
        }
        return nil
    }

    private func check() async throws {
        for _ in 0..<40 where await wrong() != nil { try? await Task.sleep(for: .milliseconds(5)) }
        if let found = await wrong() {
            Issue.record("\(found); \(text)")
            throw CancellationError()
        }
        (hadRows, listAnswered) = (hasRows, false)
    }

    private func release(at index: Int? = nil) async {
        let held = await world.server.held
        guard !held.isEmpty else { return }
        let index = index ?? pick(held.count)
        let one = held[index]
        let status = one.answer.0
        log.append("\(step) \(one.path.split(separator: "/").last!) of \(one.step): \(status)")
        // The new token, or an answer to a store that is gone. A save goes on in the next visit.
        guard one.path != Self.refreshPath, one.path == "PATCH" || one.step >= visitAt else {
            await world.server.release(at: index)
            return await quiet()
        }
        let (rows, item) = (hasRows, hasItem)
        let isOwn = Self.own.contains(one.path)
        let isOfTask = one.answer.1.contains("task.not_found")
        let isRefusal = (status == 403 || status == 404) && !isOfTask
        // The word counts, whoever hears it: a save too (UL-1111).
        let isOfWorkspace = one.path == savedPath || one.path == minePath || one.answer.1.contains("workspace.not_found")
        let proof = isOfWorkspace ? workspaceProof : projectProof
        // In one step with the proof, the order of the two is the app's to tell.
        let mayClose = isRefusal && one.step > proof
        if mayClose, isOfWorkspace { workspaceClosedAt = max(workspaceClosedAt, one.step) }
        if mayClose, !isOfWorkspace { projectClosedAt = max(projectClosedAt, one.step) }
        if isRefusal, one.step >= proof, !isOfWorkspace { closings += 1 }
        // One from before a loss is not used.
        if isOfTask, one.step > closedAt { taskGoneAt = max(taskGoneAt, one.step) }
        listAnswered = one.path == listPath
        if status == 200 {
            if isOwn {
                good[one.path] = max(good[one.path] ?? 0, one.step)
                projectProof = max(projectProof, one.step)
            }
            if isOwn || one.path == minePath { workspaceProof = max(workspaceProof, one.step) }
            if one.path == "PATCH" { typed = nil }
        }
        let shown = max(good[listPath] ?? 0, closedAt)
        await world.server.release(at: index)
        await quiet()
        // A refusal can ask for the lists, which say what is true now.
        if !isRefusal || one.step < shown && one.step < proof, await world.server.place == .member {
            #expect(!rows || hasRows, "the rows went; \(text)")
            #expect(!item || hasItem || isOfTask, "the card went; \(text)")
        }
    }

    /// To another workspace and back.
    private func visit() async throws {
        await world.directory.load(workspace: "other")
        await quiet()
        await next()
        (visitAt, good, closings, hadRows) = (step, [:], 0, false)
        log.append("\(step) to another workspace")
        if pick(2) == 0 {
            let place = [isAdmin ? Place.adminOutside : .outside, .member, .workspaceGone][pick(3)]
            log.append("\(place)")
            await world.server.update { $0.place = place }
        }
        await letTokenCome()
        try checkWrites()
        if pick(2) == 0 {
            log.append("the lists fail")
            await world.server.update { $0.once[projectsPath] = (503, "{}") }
        }
        log.append("and back")
        await world.directory.load(workspace: "team")
        await quiet()
        if pick(4) == 0 {
            log.append("told")
            projectClosedAt = step
            await world.membership("removed")
            await quiet()
        }
        if pick(4) == 0 {
            await letTokenCome()
            try checkWrites()
        }
    }

    private func next() async {
        step += 1
        let step = step
        await world.server.update { $0.step = step }
    }

    private func letTokenCome() async {
        guard pick(3) == 0, await world.server.release(Self.refreshPath) else { return }
        log.append("the new token")
        await quiet()
    }

    /// Nothing leaves for a project that is known to be lost.
    private func checkWrites() throws {
        defer { seenWrites = writes.count }
        guard writes.count > seenWrites else { return }
        // An answer about the workspace opens a project that was not refused by itself.
        let isIn = workspaceClosedAt <= workspaceProof && projectClosedAt <= projectProof
        guard isIn || hasItem else {
            Issue.record("a write to a lost project; \(text)")
            throw CancellationError()
        }
    }

    private func act() async throws {
        await next()
        let step = step
        switch pick(40) {
        case 34, 35, 36:
            guard store.block(of: "WEB") == nil, hasItem else { break }
            log.append("\(step) a new task waits for a token")
            await world.server.update { $0.once["POST"] = refusal(401, "auth.token_expired") }
            let form = world.form()
            presses.append(Task { await form.submit(opening: world.navigation) })
        case 37, 38:
            // Any number of times. In between a loss may be told, the lists may fail, and the new token may come.
            for _ in 0...pick(3) { try await visit() }
            store.show(web, in: UUID(), window: UUID())
            store.open(web)
            store.readList("WEB")
        case 30, 31:
            log.append("\(step) the next save is refused")
            let answer = refusal(isAdmin ? 403 : 404, isAdmin ? "task.write_forbidden" : "project.not_found")
            await world.server.update { $0.once["PATCH"] = answer }
        case 32, 33:
            log.append("\(step) the task is gone")
            closings = 0
            await world.server.update { $0.once[cardPath] = refusal(404, "task.not_found") }
            store.readCard(web)
        case 0, 1:
            let place = isAdmin ? [Place.adminOutside, .workspaceGone][pick(2)] : [Place.outside, .goneAfterTheList, .workspaceGone][pick(3)]
            log.append("\(step) \(place)")
            await world.server.update { $0.place = place }
            if place != .workspaceGone, pick(2) == 0 {
                log.append("told")
                (projectClosedAt, closings) = (step, 0)
                await world.membership("removed")
            }
        case 2, 3, 4:
            log.append("\(step) member")
            await world.server.update { $0.place = .member }
            if pick(2) == 0 {
                closings = 0
                await world.membership("added")
            }
        case 5, 6:
            log.append("\(step) lists")
            closings = 0
            await world.directory.reload()
        case 7:
            log.append("\(step) reconnect")
            closings = 0
            store.connected()
        case 8, 9:
            log.append("\(step) read")
            closings = 0
            store.readList("WEB")
            store.readCard(web)
        case 10:
            log.append("\(step) pickers")
            closings = 0
            store.readColumns("WEB")
            store.readPeople("WEB")
        case 11, 12:
            log.append("\(step) saved")
            Task { await world.directory.savedMessages()?.load() }
        case 13, 14:
            log.append("\(step) mine")
            store.myWork.readTasks()
        case 15:
            let path = Self.own[pick(4)]
            let answer = [(503, "{}"), (offline, "")][pick(2)]
            log.append("\(step) next \(path.split(separator: "/").last!) fails")
            await world.server.update { $0.once[path] = answer }
        case 16:
            // Out of the blue, to a member.
            let path = [listPath, cardPath, columnsPath, peoplePath, savedPath, minePath][pick(6)]
            log.append("\(step) stray \(path.split(separator: "/").last!)")
            let answer = refusal(isAdmin ? 403 : 404, path.hasPrefix(projectPath) ? "project.not_found" : "workspace.not_found")
            await world.server.update { $0.once[path] = answer }
        case 17, 18, 19:
            guard typed == nil, let seen = store.item(web), store.edit(of: .title, web) == nil else {
                if store.edit(of: .title, web)?.canRetry == true, let seen = store.item(web) {
                    log.append("\(step) retry")
                    store.retry(.title, of: web, seen: seen)
                } else if store.edit(of: .title, web) == nil, store.draft(of: .title, web) != nil {
                    log.append("\(step) save the text")
                    store.saveTyped(.title, of: web)
                }
                break
            }
            words += 1
            typed = "T\(words)"
            log.append("\(step) types \(typed!)")
            store.beginTyping(.title, of: web, seen: seen)
            store.type(typed!, in: .title, of: web)
        default: return await release()
        }
        await quiet()
    }

    /// Of all requests that one seed may cost: 60 steps, and the end. Twice what the worst of 5,000 seeds needs.
    private static let cap = 300

    func run() async throws {
        _ = try await world.opened()
        for path in Self.own { good[path] = 0 }
        let writes = writes
        await world.server.update {
            $0.holds = { AccessChaos.waits.contains($0) }
            $0.instead[AccessChaos.refreshPath] = (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            // It makes nothing and says nothing of the project.
            $0.instead["POST"] = refusal(400, "task.invalid")
            $0.onWrite = { step in writes.note(step) }
        }
        for _ in 0..<60 {
            try await act()
            try checkWrites()
            try await check()
        }
        // All stays refused, or not: it ends.
        step += 1
        if pick(2) == 0 {
            log.append("the end: out")
            let place = isAdmin ? Place.adminOutside : .workspaceGone
            await world.server.update { $0.place = place }
            await world.directory.reload()
            await drain()
            #expect(!hasRows && !hasItem, text)
        }
        log.append("the end: in")
        step += 1
        let last = step
        await world.server.update { ($0.place, $0.once, $0.step) = (.member, [:], last) }
        await drain()
        await world.directory.reload()
        await drain()
        // A task that was not found is asked for again only when somebody asks.
        if store.failure(web) == .taskGone || store.rows("WEB") == [] {
            store.readList("WEB")
            store.readCard(web)
            await drain()
        }
        #expect(await until { hasRows && hasItem && !store.isRefused && store.block(of: "WEB") == nil }, text)
        // Pickers that failed for another reason are read with the card.
        store.readCard(web)
        await drain()
        #expect(await until { world.isShown(store) }, text)
        if let typed {
            #expect(store.edit(of: .title, web)?.value == .title(typed) || store.draft(of: .title, web)?.text == typed, text)
        }
        for press in presses { _ = await press.value }
        let cost = await world.server.asked.count
        #expect(cost <= Self.cap, "\(cost) requests; \(text)")
    }

    /// All answers go, and what they ask for too.
    private func drain() async {
        await quiet()
        let before = await world.server.asked.count
        while let one = await world.server.held.first {
            log.append("\(one.path.split(separator: "/").last!) of \(one.step): \(one.answer.0)")
            if one.path == "PATCH", one.answer.0 == 200 { typed = nil }
            await world.server.release(at: 0)
            await quiet()
            let more = await world.server.asked.count - before
            guard more < 80 else {
                Issue.record("it does not end; \(text)")
                return
            }
        }
    }
}

private final class Writes: @unchecked Sendable {
    private let lock = NSLock()
    private var steps: [Int] = []
    var count: Int { lock.withLock { steps.count } }
    func note(_ step: Int) { lock.withLock { steps.append(step) } }
}

@MainActor
struct TaskAccessOrderTests {
    /// More with `ACCESS_SEEDS=2000 swift test --filter TaskAccessOrder`.
    nonisolated static let seeds = ProcessInfo.processInfo.environment["ACCESS_SEEDS"].flatMap(UInt64.init) ?? 40

    @Test(arguments: 0..<seeds) func noOrderShowsWhatWasRefused(seed: UInt64) async throws {
        try await AccessChaos(seed: seed).run()
    }
}
