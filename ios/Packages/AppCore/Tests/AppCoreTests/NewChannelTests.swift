import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

/// What becomes of one POST of a channel.
private enum Fate: Equatable {
    case answered
    /// The server handles it, and the answer does not come: no connection any more, or this status instead.
    case answerLost(status: Int = 599)
    /// The server gets it only when the test says so (`deliverLate`), after the app has given up.
    case late
    case refused(Int, String = "{}")
    case neverLeft
    /// Handled, with an answer nobody can read.
    case unreadable
}

private struct ServerChannel: Equatable {
    let id: String
    let slug: String
    let project: String
    var name: String
    var isPrivate = false
    var isArchived = false
    /// The reader cannot see it.
    var isHidden = false
    /// Made by a POST, not by the test.
    var isPosted = false
}

/// The api of UL-178: no idempotency key, and a name is one in the whole workspace, whoever can see the channel.
private actor ChannelServer {
    struct Post: Equatable {
        let slug: String
        let project: String
        let name: String
        let description: String?
        let type: String?
        let author: String
    }

    private(set) var channels: [ServerChannel] = []
    private(set) var posts: [Post] = []
    private(set) var listsAsked = 0
    private(set) var listsAnswered = 0
    private var fates: [Fate] = []
    private var decided: [Int: Fate] = [:]
    private var late: [Post] = []
    private var holdsPosts = false
    private var gates: [Flag] = []
    /// A refresh of the session waits for it.
    let refresh = Flag()
    private(set) var refreshes = 0
    private var listGate: Flag?
    private var listStatus = 200
    /// By slug and key: what the reader may do.
    private var forbidden: Set<String> = []
    private var gone: Set<String> = []
    private var channelsMissing: Set<String> = []

    func next(_ fates: Fate...) { self.fates += fates }
    func set(listStatus: Int) { self.listStatus = listStatus }
    func holdPosts() { holdsPosts = true }
    func release(post index: Int, as fate: Fate) async {
        decided[index] = fate
        await gates[index].raise()
    }
    /// The answers to lists asked for from now on wait, with what was true when they were asked.
    func holdLists() { listGate = Flag() }
    func releaseLists() async {
        let gate = listGate
        listGate = nil
        await gate?.raise()
    }
    func forbid(_ place: String, _ isForbidden: Bool = true) {
        if isForbidden { forbidden.insert(place) } else { forbidden.remove(place) }
    }
    func takeAway(_ place: String, _ isGone: Bool = true) {
        if isGone { gone.insert(place) } else { gone.remove(place) }
    }
    func missChannels(_ place: String, _ isMissing: Bool = true) {
        if isMissing { channelsMissing.insert(place) } else { channelsMissing.remove(place) }
    }
    @discardableResult func add(
        _ name: String, in project: String = "WEB", of slug: String = "team", archived: Bool = false, hidden: Bool = false
    ) -> String {
        let id = nextID
        channels.append(
            ServerChannel(id: id, slug: slug, project: project, name: name, isArchived: archived, isHidden: hidden))
        return id
    }
    func change(_ id: String, _ change: @Sendable (inout ServerChannel) -> Void) {
        for index in channels.indices where channels[index].id == id { change(&channels[index]) }
    }
    func remove(_ id: String) { channels.removeAll { $0.id == id } }
    func deliverLate() {
        for post in late { _ = handle(post) }
        late = []
    }

    /// A server does not hear that the app gave up: the request stays here.
    private func wait(_ gate: Flag) async { await Task { await gate.untilRaised() }.value }

    private var made = 0
    private var nextID: String {
        made += 1
        return String(format: "0190f5c4-0000-7000-8000-%012d", made)
    }

    func answer(_ path: String, _ authorization: String?, _ body: String) async -> (Int, String) {
        if path == "/api/auth/refresh" {
            refreshes += 1
            await wait(refresh)
            return (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
        }
        let parts = path.split(separator: "/").map(String.init)
        guard parts.count >= 4, parts[1] == "workspaces" else { return (404, "{}") }
        let slug = parts[2]
        if parts[3] == "projects", parts.count == 6, !body.isEmpty {
            let json = (try? JSONSerialization.jsonObject(with: Data(body.utf8))) as? [String: Any] ?? [:]
            return await take(
                Post(
                    slug: slug, project: parts[4], name: json["name"] as? String ?? "",
                    description: json["description"] as? String, type: json["type"] as? String,
                    author: authorization ?? ""))
        }
        let isProjects = parts[3] == "projects" && parts.count == 4
        if isProjects { listsAsked += 1 }
        let answer = list(slug, parts)
        if let gate = listGate { await wait(gate) }
        if isProjects { listsAnswered += 1 }
        return answer
    }

    private func list(_ slug: String, _ parts: [String]) -> (Int, String) {
        guard listStatus == 200 else { return (listStatus, "{}") }
        switch parts[3] {
        case "projects" where parts.count == 4:
            let rows = [("WEB", "Web", 1), ("API", "Api", 2)].filter { !gone.contains("\(slug)/\($0.0)") }.map {
                #"{"id":"0190f5c4-0000-7000-8000-0000000000a\#($0.2)","name":"\#($0.1)","key":"\#($0.0)","description":"","canCreateChannel":\#(!forbidden.contains("\(slug)/\($0.0)"))}"#
            }
            return (200, "[\(rows.joined(separator: ","))]")
        case "projects":
            let place = "\(slug)/\(parts[4])"
            guard !gone.contains(place), !channelsMissing.contains(place) else { return (404, "{}") }
            let rows = channels.filter { $0.slug == slug && $0.project == parts[4] && !$0.isHidden }.map {
                #"{\#(Self.fields($0)),"lastReadSeq":"0","unreadCount":1,"mentionCount":0}"#
            }
            return (200, "[\(rows.joined(separator: ","))]")
        case "direct-messages", "group-conversations": return (200, "[]")
        default: return (404, "{}")
        }
    }

    private static func fields(_ channel: ServerChannel) -> String {
        #""id":"\#(channel.id)","name":"\#(channel.name)","description":"","type":"\#(channel.isPrivate ? "PRIVATE" : "PUBLIC")","archivedAt":\#(channel.isArchived ? #""2026-12-01T00:00:00.000Z""# : "null")"#
    }

    private func take(_ post: Post) async -> (Int, String) {
        let index = posts.count
        posts.append(post)
        let gate = Flag()
        gates.append(gate)
        if holdsPosts { await wait(gate) }
        switch decided[index] ?? (fates.isEmpty ? .answered : fates.removeFirst()) {
        case .answered: return handle(post)
        case .answerLost(let status):
            _ = handle(post)
            return (status, "{}")
        case .late:
            late.append(post)
            return (599, "")
        case .refused(let status, let body): return (status, body)
        case .neverLeft: return (598, "")
        case .unreadable:
            _ = handle(post)
            return (201, "{}")
        }
    }

    private func handle(_ post: Post) -> (Int, String) {
        let place = "\(post.slug)/\(post.project)"
        if gone.contains(place) { return (404, #"{"statusCode":404,"code":"project.not_found","message":"No"}"#) }
        if forbidden.contains(place) { return (403, #"{"statusCode":403,"code":"channel.create_forbidden","message":"No"}"#) }
        if channels.contains(where: { $0.slug == post.slug && $0.name.lowercased() == post.name.lowercased() }) {
            return (409, #"{"statusCode":409,"code":"channel.name_taken","message":"No","error":"Conflict","issues":[{"path":"name","code":"channel.name_taken","message":"No"}]}"#)
        }
        let channel = ServerChannel(
            id: nextID, slug: post.slug, project: post.project, name: post.name, isPrivate: post.type == "PRIVATE",
            isPosted: true)
        channels.append(channel)
        return (201, "{\(Self.fields(channel))}")
    }
}

/// 598 and 599 of the script are no answers. The bodies keep their spaces.
private struct ChannelTransport: ClientTransport {
    let server: ChannelServer

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        try Task.checkCancellation()
        var text = ""
        if let body { text = String(decoding: try await Data(collecting: body, upTo: 1 << 20), as: UTF8.self) }
        let (status, answer) = await server.answer(request.path ?? "", request.headerFields[.authorization], text)
        switch status {
        case 599: throw URLError(.networkConnectionLost)
        case 598: throw URLError(.notConnectedToInternet)
        default:
            var response = HTTPResponse(status: .init(code: status))
            response.headerFields[.contentType] = "application/json"
            return (response, HTTPBody(Data(asOfApi(status, answer).utf8)))
        }
    }
}

/// The directory, two windows and what the shell does with them.
@MainActor
private final class ChannelWorld {
    let server = ChannelServer()
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let clock = ManualClock()
    let directory: ChannelDirectory
    private(set) var windows = [AppNavigation(), AppNavigation()]
    var sheets: [NewChannel?] = [nil, nil]
    private(set) var slug = "team"

    var navigation: AppNavigation { windows[0] }

    init() async {
        let session: SessionClient = client(ChannelTransport(server: server), tokens)
        directory = ChannelDirectory(client: session, clock: ManualClock())
        for window in windows { window.shows(workspace: slug) }
        await server.add("general")
        await directory.load(workspace: slug)
    }

    func open(_ project: String = "WEB", in window: Int = 0) -> NewChannel? {
        let sheet = NewChannel(directory: directory, projectKey: project, navigation: windows[window], clock: clock)
        sheets[window] = sheet
        return sheet
    }

    func sheet(_ name: String = "", _ project: String = "WEB", in window: Int = 0) throws -> NewChannel {
        let sheet = try #require(open(project, in: window))
        if !name.isEmpty { sheet.name = name }
        return sheet
    }

    /// As `MainShell` does.
    func leave(to slug: String) {
        self.slug = slug
        for window in windows { window.shows(workspace: slug) }
        for sheet in sheets { sheet?.close() }
        sheets = [nil, nil]
    }

    /// A password-reset link: another screen instead of the shells, and new shells once it is done.
    func replaceShells() {
        for window in windows { window.shellIsGone() }
        for sheet in sheets { sheet?.close() }
        sheets = [nil, nil]
        windows = [AppNavigation(), AppNavigation()]
        for window in windows { window.shows(workspace: slug) }
    }

    func go(_ slug: String) async {
        leave(to: slug)
        await directory.load(workspace: slug)
    }

    /// A press whose request is out.
    func pressed(_ sheet: NewChannel) async -> Task<Void, Never> {
        await server.holdPosts()
        let count = await server.posts.count
        let press = Task { await sheet.submit() }
        #expect(await until { await self.server.posts.count == count + 1 })
        return press
    }

    func answer(_ press: Task<Void, Never>, as fate: Fate = .answered) async {
        await server.release(post: server.posts.count - 1, as: fate)
        await press.value
    }

    func signIn(_ token: String) async {
        tokens.save(SessionTokens(accessToken: token, refreshToken: "r"))
        directory.reset()
        sheets = [nil, nil]
        await directory.load(workspace: slug)
    }

    func rows(_ project: String = "WEB") -> [String] {
        directory.chatProjects.first { $0.key == project }?.channels.map(\.name) ?? []
    }

    func id(_ name: String) async throws -> String {
        try #require(await server.channels.first { $0.name == name }).id
    }

    func made(in window: Int = 0) -> String? { windows[window].madeChannel(in: directory)?.name }
}

@MainActor
struct NewChannelTests {
    // MARK: the form

    /// The ticket: the channel opens at once, before any list has it.
    @Test func createsAndOpensAtOnce() async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet("  Release notes ")
        sheet.details = " What we ship\n"
        let press = await world.pressed(sheet)
        await world.server.holdLists()
        await world.server.release(post: 0, as: .answered)
        #expect(await until { sheet.isDone })
        #expect(world.navigation.channelID == (try await world.id("Release notes")))
        #expect(world.rows() == ["general", "Release notes"])
        await world.server.releaseLists()
        await press.value
        #expect(world.rows() == ["general", "Release notes"])
        #expect(world.directory.feed(for: try await world.id("Release notes"), authorID: "me")?.canSend == true)
        #expect(
            await world.server.posts == [
                .init(
                    slug: "team", project: "WEB", name: "Release notes", description: "What we ship", type: "PUBLIC",
                    author: "Bearer a1")
            ])
        #expect(await world.server.listsAsked == 2)
        #expect(world.made() == nil)
        #expect(try world.sheet().name.isEmpty)
    }

    @Test func aPrivateChannelIsAskedForAsPrivate() async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet("secret")
        sheet.isPrivate = true
        await world.server.set(listStatus: 500)
        await sheet.submit()
        #expect(await world.server.posts.map(\.type) == ["PRIVATE"])
        // Also when the list cannot be read.
        let id = try await world.id("secret")
        #expect(world.navigation.channelID == id)
        #expect(world.directory.projectChannel(id)?.access == .private)
        #expect(world.directory.projects[0].channels.last?.access == .private)
    }

    /// The answer of a list that was asked for before the channel existed takes nothing away.
    @Test func anOlderListDoesNotTakeTheChannelAway() async throws {
        let world = await ChannelWorld()
        await world.server.holdLists()
        let old = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await world.server.listsAsked == 2 })
        let press = Task { try await world.sheet("new").submit() }
        #expect(await until { world.navigation.channelID != nil })
        await world.server.set(listStatus: 500)
        await world.server.releaseLists()
        _ = await old.value
        try await press.value
        #expect(world.rows() == ["general", "new"])
        #expect(world.directory.composerBlock(for: try #require(world.directory.feed(for: await world.id("new"), authorID: "me"))) == nil)
    }

    @Test func aChannelTheListHasBeforeTheAnswerHasOneRow() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        // The server has it already, and its answer is still on the way.
        let id = await world.server.add("new")
        await world.directory.load(workspace: "team")
        await world.server.set(listStatus: 500)
        await world.answer(press, as: .refused(201, #"{"id":"\#(id.uppercased())","name":"new","description":"","type":"PUBLIC","archivedAt":null}"#))
        #expect(world.rows() == ["general", "new"])
        #expect(world.navigation.channelID?.lowercased() == id)
    }

    @Test func aPressSendsOneRequestAndLocksTheSheet() async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet("new")
        let press = await world.pressed(sheet)
        await sheet.submit()
        #expect(!sheet.canSubmit && !sheet.canClose && sheet.isSending)
        sheet.name = "other"
        sheet.isPrivate = true
        sheet.cancel()
        #expect(sheet.name == "new" && !sheet.isPrivate)
        await world.answer(press)
        await sheet.submit()
        #expect(await world.server.posts.count == 1)
        #expect(world.navigation.channelID != nil)
    }

    @Test(arguments: [
        (" \n ", "", NewChannel.Failure.nameRequired),
        (String(repeating: "a", count: 81), "", .nameTooLong),
        // Two units each, as the server counts.
        (String(repeating: "\u{1F600}", count: 41), "", .nameTooLong),
        ("a\0b", "", .nameHasNull),
        ("a", String(repeating: "a", count: 1001), .descriptionTooLong),
        ("a", "b\0c", .descriptionHasNull),
    ])
    func whatTheServerWouldRefuseIsNotSent(name: String, details: String, failure: NewChannel.Failure) async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet(name)
        sheet.details = details
        await sheet.submit()
        #expect(sheet.failure == failure)
        #expect(failure.isOfName != failure.isOfDescription)
        #expect(await world.server.posts.isEmpty)
        #expect(sheet.name == name)
    }

    @Test func theLongestTextsAreSent() async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet(" " + String(repeating: "a", count: 80) + " ")
        sheet.details = String(repeating: "b", count: 1000)
        await sheet.submit()
        #expect(sheet.isDone)
    }

    @Test func onlyAProjectThatAllowsItHasASheet() async throws {
        let world = await ChannelWorld()
        await world.server.forbid("team/API")
        await world.directory.load(workspace: "team")
        #expect(world.open("API") == nil)
        #expect(world.open("NONE") == nil)
        #expect(world.open("WEB") != nil)
    }

    // MARK: clear answers

    @Test func aTakenNameIsSaidAtTheName() async throws {
        let world = await ChannelWorld()
        await world.server.add("Hidden", in: "API", hidden: true)
        let sheet = try world.sheet("hidden")
        await sheet.submit()
        #expect(sheet.failure == .nameTaken && sheet.failure?.isOfName == true)
        #expect(!sheet.mayExist && sheet.found == nil && sheet.canSubmit)
        #expect(await world.server.listsAsked == 1)
        // Still true with another description.
        sheet.details = "x"
        sheet.isPrivate = true
        #expect(sheet.failure == .nameTaken)
        sheet.name = "hidden 2"
        #expect(sheet.failure == nil)
    }

    @Test(arguments: [
        (["name"], NewChannel.Failure.nameRefused), (["description"], .descriptionRefused),
        (["description", "name"], .nameRefused), (["type"], .refused), ([], .refused),
    ])
    func theServersIssuesGoToTheirField(paths: [String], failure: NewChannel.Failure) async throws {
        let world = await ChannelWorld()
        let issues = paths.map { #"{"path":"\#($0)","code":"validation.failed","message":"No"}"# }.joined(separator: ",")
        await world.server.next(.refused(400, #"{"statusCode":400,"code":"validation.failed","message":"No","issues":[\#(issues)]}"#))
        let sheet = try world.sheet("new")
        await sheet.submit()
        #expect(sheet.failure == failure)
        #expect(!sheet.mayExist && sheet.canClose)
        #expect(await world.server.listsAsked == 1)
        sheet.details = "x"
        #expect(sheet.failure == (failure == .nameRefused ? .nameRefused : nil))
    }

    @Test func anotherRefusalLeavesNoDoubt() async throws {
        let world = await ChannelWorld()
        await world.server.next(.refused(422))
        let sheet = try world.sheet("new")
        await sheet.submit()
        #expect(sheet.failure == .refused && !sheet.mayExist && sheet.canSubmit && sheet.name == "new")
    }

    @Test func aRequestThatNeverLeftLeavesNoDoubt() async throws {
        let world = await ChannelWorld()
        await world.server.next(.neverLeft)
        let sheet = try world.sheet("new")
        await sheet.submit()
        #expect(sheet.failure == .offline && !sheet.mayExist && sheet.name == "new")
        #expect(await world.server.listsAsked == 1)
        await sheet.submit()
        #expect(world.navigation.channelID == (try await world.id("new")))
    }

    /// A 403 takes the button away, in the chats alone, until a list asked for later says otherwise.
    @Test func aRefusedRightTakesTheButtonAway() async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet("new")
        await world.server.holdLists()
        // Asked before the refusal.
        let old = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await world.server.listsAsked == 2 })
        await world.server.next(.refused(403))
        let press = Task { await sheet.submit() }
        #expect(await until { sheet.access == .forbidden })
        #expect(await until { await world.server.listsAsked == 3 })
        #expect(world.directory.projects.map(\.canCreateChannel) == [true, true])
        #expect(world.directory.chatProjects.map(\.canCreateChannel) == [false, true])
        #expect(!world.directory.hidesName(try await world.id("general")))
        #expect(!sheet.canSubmit && sheet.canClose && sheet.name == "new" && sheet.failure == nil && !sheet.mayExist)
        await world.server.set(listStatus: 500)
        await world.server.releaseLists()
        _ = await old.value
        await press.value
        // Neither the older answers nor a failed read bring it back.
        #expect(sheet.access == .forbidden && world.open() == nil)
        await world.server.set(listStatus: 200)
        await world.directory.load(workspace: "team")
        #expect(sheet.access == .open && sheet.canSubmit)
    }

    /// The lists do not know of the refusal: then the sheet says that nothing was created.
    @Test(arguments: [403, 404])
    func aRefusalTheListsDoNotKnowOfIsSaid(status: Int) async throws {
        let world = await ChannelWorld()
        await world.server.next(.refused(status))
        let sheet = try world.sheet("new")
        await sheet.submit()
        #expect(sheet.access == .open && sheet.failure == .refused && !sheet.mayExist && sheet.canSubmit)
        sheet.name = "newer"
        #expect(sheet.failure == nil)
    }

    /// A 403 of the account says nothing of the project.
    @Test func aRefusalOfTheAccountTakesNothing() async throws {
        let world = await ChannelWorld()
        await world.server.set(listStatus: 500)
        await world.server.next(.refused(403, #"{"statusCode":403,"code":"auth.email_not_verified","message":"No"}"#))
        let sheet = try world.sheet("new")
        await sheet.submit()
        #expect(sheet.access == .open && sheet.failure == .refused && sheet.canSubmit)
        #expect(world.directory.tasks?.block(of: "WEB") == nil)
    }

    /// A 404: nothing of the project shows in the chats, and tasks are not told of a project list.
    @Test func aProjectThatIsGoneShowsNothing() async throws {
        let world = await ChannelWorld()
        let general = try await world.id("general")
        await world.server.set(listStatus: 500)
        await world.server.next(.refused(404))
        let sheet = try world.sheet("new")
        await sheet.submit()
        #expect(sheet.access == .gone && sheet.projectName == nil && sheet.failure == nil && sheet.name == "new" && !sheet.canSubmit)
        #expect(world.directory.chatProjects.map(\.key) == ["API"])
        #expect(world.directory.hidesName(general) && world.directory.title(for: general) == nil)
        #expect(world.directory.totalUnreadCount == 0)
        #expect(world.directory.projects.map(\.key) == ["WEB", "API"])
        await world.server.set(listStatus: 200)
        await world.directory.load(workspace: "team")
        #expect(sheet.access == .open && sheet.projectName == "Web")
        #expect(!world.directory.hidesName(general) && world.directory.totalUnreadCount == 1)
    }

    @Test(arguments: [403, 404])
    func aRefusalIsOfItsWorkspace(status: Int) async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        await world.go("other")
        await world.server.set(listStatus: 500)
        await world.answer(press, as: .refused(status))
        #expect(world.directory.chatProjects.map(\.canCreateChannel) == [true, true])
        let second = await world.pressed(try world.sheet("new"))
        await world.answer(second, as: .refused(status))
        #expect(world.directory.chatProjects.map(\.canCreateChannel) == (status == 403 ? [false, true] : [true]))
        await world.go("team")
        // Its lists cannot be read now, and nobody has refused anything there.
        #expect(world.directory.chatProjects.isEmpty)
        await world.server.set(listStatus: 200)
        await world.directory.load(workspace: "team")
        #expect(world.directory.chatProjects.map(\.canCreateChannel) == [true, true])
    }

    /// The wait holds for every sheet, and ends with the later of two.
    @Test(arguments: [(60, 20), (20, 60)])
    func tooManyRequestsWait(first: Int, second: Int) async throws {
        let world = await ChannelWorld()
        let limit = { (seconds: Int) in Fate.refused(429, #"{"statusCode":429,"message":"No","retryAfterSeconds":\#(seconds)}"#) }
        let away = await world.pressed(try world.sheet("one"))
        await world.go("other")
        let sheet = try world.sheet("two")
        let press = await world.pressed(sheet)
        await world.answer(press, as: limit(first))
        #expect(sheet.isResting && !sheet.canSubmit && sheet.canClose && !sheet.mayExist && sheet.name == "two")
        await world.server.release(post: 0, as: limit(second))
        await away.value
        await sheet.submit()
        #expect(try world.sheet("three", "API", in: 1).canSubmit == false)
        world.clock.advance(by: .seconds(30))
        for _ in 0..<20 { await Task.yield() }
        #expect(sheet.isResting)
        world.clock.advance(by: .seconds(31))
        #expect(await until { !sheet.isResting })
        #expect(sheet.canSubmit)
        #expect(await world.server.posts.count == 2)
        // The two lists of the start and of the switch.
        #expect(await world.server.listsAsked == 2)
    }

    @Test func theWaitEndsWithTheSignIn() async throws {
        let world = await ChannelWorld()
        await world.server.next(.refused(429))
        let sheet = try world.sheet("one")
        await sheet.submit()
        #expect(sheet.isResting)
        world.directory.reset()
        #expect(!sheet.isResting)
        await world.signIn("b1")
        #expect(try world.sheet("one").canSubmit)
    }

    // MARK: lost answers

    /// The channel exists: it is named and offered, and nothing is opened or sent by the app.
    @Test(arguments: [
        .answerLost(), .answerLost(status: 502), .answerLost(status: 408), .unreadable,
    ] as [Fate])
    private func aLostAnswerIsAQuestion(fate: Fate) async throws {
        let world = await ChannelWorld()
        await world.server.next(fate)
        let sheet = try world.sheet(" New ")
        await sheet.submit()
        #expect(sheet.mayExist && sheet.failure == nil && sheet.found?.name == "New" && sheet.canClose)
        #expect(world.navigation.channelID == nil && !sheet.isDone)
        #expect(await world.server.posts.count == 1)
        #expect(await world.server.listsAsked == 2)
        #expect(sheet.openFound())
        #expect(world.navigation.channelID == (try await world.id("New")))
        #expect(!sheet.openFound())
        let next = try world.sheet()
        #expect(next.name.isEmpty && !next.mayExist)
    }

    @Test func theDeadlineIsALostAnswer() async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet("new")
        let press = await world.pressed(sheet)
        #expect(await until { world.clock.waiting == 1 })
        world.clock.advance(by: .seconds(31))
        await press.value
        #expect(sheet.mayExist && sheet.canSubmit && sheet.found == nil)
        // It arrives after all, and a later list names it.
        #expect(await world.server.channels.count == 1)
        await world.server.release(post: 0, as: .answered)
        #expect(await until { await world.server.channels.count == 2 })
        #expect(sheet.found == nil && world.navigation.channelID == nil)
        await world.directory.load(workspace: "team")
        #expect(sheet.found?.name == "new")
    }

    /// Given up while the session was being refreshed: the request is not sent again with the new token.
    @Test func nothingIsSentAgainAfterTheDeadline() async throws {
        let world = await ChannelWorld()
        await world.server.next(.refused(401))
        let sheet = try world.sheet("new")
        let press = Task { await sheet.submit() }
        #expect(await until { await world.server.refreshes == 1 })
        #expect(await until { world.clock.waiting == 1 })
        world.clock.advance(by: .seconds(31))
        await press.value
        #expect(sheet.mayExist && sheet.canSubmit)
        await world.server.refresh.raise()
        #expect(await until { world.tokens.tokens?.accessToken == "a2" })
        // Time enough for a second request.
        for _ in 0..<10 { await world.directory.load(workspace: "team") }
        #expect(await world.server.posts.count == 1)
        #expect(world.rows() == ["general"])
    }

    /// Older channels of the name are nobody's answer: open, archived.
    @Test(arguments: [false, true])
    func aChannelThatWasThereIsNotNamed(archived: Bool) async throws {
        let world = await ChannelWorld()
        let id = await world.server.add("Old", archived: archived)
        await world.directory.load(workspace: "team")
        await world.server.next(.late)
        let sheet = try world.sheet("old")
        await sheet.submit()
        #expect(sheet.mayExist && sheet.found == nil && !sheet.openFound())
        await world.server.change(id) { $0.isArchived = false }
        await world.directory.load(workspace: "team")
        #expect(world.rows() == ["general", "Old"])
        #expect(sheet.found == nil)
    }

    /// An older channel that is given the name later is not the answer either.
    @Test func anOlderChannelThatIsRenamedIsNotNamed() async throws {
        let world = await ChannelWorld()
        await world.server.next(.late)
        let sheet = try world.sheet("new")
        await sheet.submit()
        await world.server.change(try await world.id("general")) { $0.name = "new" }
        await world.directory.load(workspace: "team")
        #expect(world.rows() == ["new"] && sheet.mayExist && sheet.found == nil)
    }

    /// Whatever the case, a name is one: this is the channel that has it.
    @Test func theCaseOfTheNameDoesNotMatter() async throws {
        let world = await ChannelWorld()
        await world.server.next(.late)
        let sheet = try world.sheet("new")
        await sheet.submit()
        await world.server.add("New")
        await sheet.submit()
        #expect(sheet.failure == .nameTaken && sheet.found?.name == "New")
    }

    /// Another project's, or one that is archived by now, is not offered.
    @Test func onlyAnOpenChannelOfTheProjectIsNamed() async throws {
        let world = await ChannelWorld()
        await world.server.next(.late)
        let sheet = try world.sheet("new")
        await sheet.submit()
        let id = await world.server.add("new", in: "API")
        await world.directory.load(workspace: "team")
        #expect(sheet.found == nil && world.rows("API") == ["new"])
        await world.server.remove(id)
        await world.server.add("new", archived: true)
        await world.directory.load(workspace: "team")
        #expect(sheet.found == nil && sheet.mayExist)
    }

    /// A read that fails leaves the doubt as it is, and a later one can name the channel.
    @Test func aLaterListCanNameTheChannel() async throws {
        let world = await ChannelWorld()
        await world.server.next(.answerLost())
        await world.server.set(listStatus: 500)
        let sheet = try world.sheet("new")
        await sheet.submit()
        #expect(sheet.mayExist && sheet.found == nil)
        sheet.details = "x"
        #expect(sheet.mayExist)
        await world.server.set(listStatus: 200)
        await world.directory.load(workspace: "team")
        #expect(sheet.found?.name == "new")
    }

    /// The name is taken after a lost answer: maybe by that very request.
    @Test func aTakenNameAfterALostAnswerReadsTheList() async throws {
        let world = await ChannelWorld()
        await world.server.next(.late)
        let sheet = try world.sheet("new")
        await sheet.submit()
        #expect(sheet.found == nil)
        await world.server.deliverLate()
        await sheet.submit()
        #expect(sheet.failure == .nameTaken && sheet.mayExist && sheet.found?.name == "new")
        #expect(world.navigation.channelID == nil)
        #expect(await world.server.listsAsked == 3)
        let third = await world.pressed(sheet)
        #expect(!sheet.openFound() && world.navigation.channelID == nil)
        await world.answer(third)
        #expect(sheet.openFound())
    }

    /// Several names in doubt: each one's channel counts, but not one that had the name before it was asked for.
    @Test func everyNameInDoubtIsLookedFor() async throws {
        let world = await ChannelWorld()
        await world.server.next(.late, .late)
        let sheet = try world.sheet("one")
        await sheet.submit()
        await world.server.add("two")
        await world.directory.load(workspace: "team")
        sheet.name = "two"
        await sheet.submit()
        #expect(sheet.mayExist && sheet.found == nil)
        await world.server.deliverLate()
        await world.directory.load(workspace: "team")
        #expect(sheet.found?.name == "one")
    }

    /// The text of another channel is not lost with "Open it".
    @Test func openingTheFoundChannelKeepsATextThatWasNotSent() async throws {
        let world = await ChannelWorld()
        await world.server.next(.answerLost())
        let sheet = try world.sheet("one")
        await sheet.submit()
        sheet.name = "two"
        #expect(sheet.openFound())
        #expect(world.navigation.channelID == (try await world.id("one")))
        let next = try world.sheet()
        #expect(next.name == "two" && !next.mayExist && next.found == nil)
        await next.submit()
        #expect(world.navigation.channelID == (try await world.id("two")))
    }

    /// The description was typed after the press, and is in no channel.
    @Test func openingTheFoundChannelKeepsALaterDescription() async throws {
        let world = await ChannelWorld()
        await world.server.next(.answerLost())
        let sheet = try world.sheet("one")
        await sheet.submit()
        sheet.details = "words"
        #expect(sheet.openFound())
        let next = try world.sheet()
        #expect(next.name == "one" && next.details == "words" && !next.mayExist)
    }

    /// The old sheet of another account on this device opens nothing for the present one.
    @Test func aFoundChannelOfAnotherSignInIsNotOpened() async throws {
        let world = await ChannelWorld()
        await world.server.next(.answerLost())
        let sheet = try world.sheet("one")
        await sheet.submit()
        await world.signIn("b1")
        #expect(world.rows() == ["general", "one"])
        #expect(!sheet.openFound() && world.navigation.channelID == nil)
    }

    /// Asked for twice, with another description: the text on the sheet is the one sent last.
    @Test func openingTheFoundChannelDropsTheTextSentForIt() async throws {
        let world = await ChannelWorld()
        await world.server.next(.late, .late)
        let sheet = try world.sheet("one")
        await sheet.submit()
        sheet.details = "words"
        await sheet.submit()
        await world.server.deliverLate()
        await world.directory.load(workspace: "team")
        #expect(sheet.openFound() && sheet.isDone)
        #expect(try world.sheet().name.isEmpty)
    }

    /// "two" was sent too, and what became of it is still not known.
    @Test func openingOneFoundChannelKeepsTheDoubtOfAnother() async throws {
        let world = await ChannelWorld()
        await world.server.next(.answerLost(), .late)
        let sheet = try world.sheet("one")
        await sheet.submit()
        sheet.name = "two"
        await sheet.submit()
        #expect(sheet.found?.name == "one" && sheet.openFound())
        let next = try world.sheet()
        #expect(next.name == "two" && next.mayExist && next.found == nil)
        await world.server.deliverLate()
        await world.directory.load(workspace: "team")
        #expect(next.found?.name == "two")
    }

    /// "two" is found and opened with its own text, and "one" may still exist.
    @Test func openingTheChannelSentLastKeepsTheDoubtOfAnEarlierOne() async throws {
        let world = await ChannelWorld()
        await world.server.next(.late, .answerLost())
        let sheet = try world.sheet("one")
        await sheet.submit()
        sheet.name = "two"
        await sheet.submit()
        #expect(sheet.found?.name == "two" && sheet.openFound())
        let next = try world.sheet()
        #expect(next.name.isEmpty && next.mayExist && next.found == nil)
        await world.server.deliverLate()
        await world.directory.load(workspace: "team")
        #expect(next.found?.name == "one")
    }

    /// A channel that was there at the press for "two", and not at the one for "one", is given that name later.
    @Test func eachNameHasTheChannelsFromBeforeItsPress() async throws {
        let world = await ChannelWorld()
        await world.server.next(.late, .late)
        let sheet = try world.sheet("one")
        await sheet.submit()
        let id = await world.server.add("general 2")
        await world.directory.load(workspace: "team")
        sheet.name = "two"
        await sheet.submit()
        await world.server.change(id) { $0.name = "two" }
        await world.directory.load(workspace: "team")
        #expect(world.rows() == ["general", "two"] && sheet.mayExist && sheet.found == nil)
        // Under the first name it may be the answer.
        await world.server.change(id) { $0.name = "one" }
        await world.directory.load(workspace: "team")
        #expect(sheet.found?.name == "one")
    }

    /// The channel that was opened is known: another name does not make it an answer again.
    @Test func anOpenedChannelIsNotNamedAgain() async throws {
        let world = await ChannelWorld()
        await world.server.next(.late, .answerLost())
        let sheet = try world.sheet("one")
        await sheet.submit()
        sheet.name = "two"
        await sheet.submit()
        #expect(sheet.openFound())
        await world.server.change(try await world.id("two")) { $0.name = "one" }
        await world.directory.load(workspace: "team")
        let next = try world.sheet()
        #expect(next.mayExist && next.found == nil)
    }

    @Test func aFoundChannelGoesWithItsProject() async throws {
        let world = await ChannelWorld()
        await world.server.next(.answerLost())
        let sheet = try world.sheet("new")
        await sheet.submit()
        #expect(sheet.found != nil)
        await world.server.set(listStatus: 500)
        await world.server.next(.refused(404))
        await sheet.submit()
        #expect(sheet.found == nil && !sheet.openFound() && sheet.mayExist)
        await world.server.set(listStatus: 200)
        await world.directory.load(workspace: "team")
        #expect(sheet.found != nil)
        world.directory.forget(channels: [try await world.id("new")])
        #expect(sheet.found == nil)
    }

    // MARK: the reader went elsewhere

    enum Wish: CaseIterable { case channel, tab, switcher, link, message }

    /// The newest wish wins: the channel is told of, and opens from there.
    @Test(arguments: Wish.allCases)
    func whoeverWentElsewhereIsOnlyTold(wish: Wish) async throws {
        let world = await ChannelWorld()
        let general = try await world.id("general")
        let sheet = try world.sheet("new")
        let press = await world.pressed(sheet)
        switch wish {
        case .channel: world.navigation.open(channel: general)
        case .tab: world.navigation.section = .tasks
        case .switcher: world.navigation.showsChannelSwitcher = true
        case .link: world.navigation.noteWish()
        case .message: world.navigation.open(channel: general, message: "m", seq: 1)
        }
        let (channel, section) = (world.navigation.channelID, world.navigation.section)
        await world.answer(press)
        #expect(world.navigation.channelID == channel && world.navigation.section == section)
        #expect(world.made() == "new" && sheet.isDone)
        #expect(world.rows() == ["general", "new"])
        world.navigation.open(channel: try await world.id("new"))
        #expect(world.made() == nil)
    }

    /// There already: nothing is told.
    @Test func whoeverIsInTheChannelIsNotTold() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        let id = await world.server.add("new")
        await world.directory.load(workspace: "team")
        world.navigation.open(channel: id)
        await world.answer(press, as: .refused(201, #"{"id":"\#(id)","name":"new","description":"","type":"PUBLIC","archivedAt":null}"#))
        #expect(world.made() == nil && world.navigation.channelID == id)
    }

    /// The notice waits for the sheets, goes with its channel, and does not come back.
    @Test func theNoticeFollowsTheListAndTheSheets() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        world.navigation.section = .tasks
        let cover = UUID()
        world.navigation.cover(cover, shown: true)
        await world.answer(press)
        #expect(world.made() == nil)
        world.navigation.cover(cover, shown: false)
        #expect(world.made() == "new")
        world.navigation.noteMadeChannel(in: world.directory)
        let id = try await world.id("new")
        let listing = world.navigation.madeChannelListing(in: world.directory)
        await world.server.change(id) { $0.isHidden = true }
        await world.directory.load(workspace: "team")
        #expect(world.made() == nil && world.navigation.madeChannelListing(in: world.directory) != listing)
        world.navigation.noteMadeChannel(in: world.directory)
        await world.server.change(id) { $0.isHidden = false }
        await world.directory.load(workspace: "team")
        #expect(world.rows() == ["general", "new"] && world.made() == nil)
    }

    /// Its project turned out to be gone, and no list has said so yet.
    @Test func theNoticeHidesTheNameOfALostChannel() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        world.navigation.section = .tasks
        await world.answer(press)
        #expect(world.made() == "new")
        let next = await world.pressed(try world.sheet("other"))
        await world.server.set(listStatus: 500)
        await world.answer(next, as: .refused(404))
        #expect(world.made() == nil)
    }

    /// The channel is the one behind the tab that is shown again.
    @Test func theNoticeGoesWhenItsChannelIsShown() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        let id = await world.server.add("new")
        await world.directory.load(workspace: "team")
        world.navigation.open(channel: id)
        world.navigation.section = .tasks
        await world.answer(press, as: .refused(201, #"{"id":"\#(id)","name":"new","description":"","type":"PUBLIC","archivedAt":null}"#))
        #expect(world.made() == "new")
        world.navigation.section = .chats
        #expect(world.made() == nil)
    }

    @Test func theNoticeGoesWithItsWorkspace() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        world.navigation.section = .tasks
        await world.answer(press)
        await world.go("other")
        await world.go("team")
        #expect(world.made() == nil && world.rows() == ["general", "new"])
    }

    @Test func theNoticeCanBeClosed() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        world.navigation.section = .tasks
        await world.answer(press)
        world.navigation.closeMadeChannel("another")
        #expect(world.made() == "new")
        world.navigation.closeMadeChannel(try await world.id("new"))
        #expect(world.made() == nil)
    }

    /// Another workspace on screen: nothing opens there and nothing is told, now or on the way back.
    @Test func anAnswerInAnotherWorkspaceOpensNothing() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        await world.go("other")
        await world.server.set(listStatus: 500)
        await world.answer(press)
        #expect(world.navigation.channelID == nil && world.made() == nil && world.rows().isEmpty)
        await world.server.set(listStatus: 200)
        await world.go("team")
        #expect(world.rows() == ["general", "new"] && world.navigation.channelID == nil && world.made() == nil)
        #expect(try world.sheet().name.isEmpty)
    }

    /// The choice changes before the lists do.
    @Test func anAnswerBetweenTheChoiceAndTheListsOpensNothing() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        world.leave(to: "other")
        await world.answer(press)
        #expect(world.navigation.channelID == nil && world.made() == nil)
    }

    @Test func awayAndBackTheChannelIsToldOf() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        await world.go("other")
        await world.go("team")
        await world.answer(press)
        #expect(world.navigation.channelID == nil && world.made() == "new")
    }

    /// Back before the lists have come: the notice waits for them.
    @Test func theNoticeWaitsForTheLists() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        await world.go("other")
        await world.server.holdLists()
        world.leave(to: "team")
        let load = Task { await world.directory.load(workspace: "team") }
        #expect(await until { world.directory.workspaceSlug == "team" })
        await world.server.release(post: 0, as: .answered)
        #expect(await until { await world.server.listsAsked == 4 })
        world.navigation.noteMadeChannel(in: world.directory)
        #expect(world.made() == nil)
        await world.server.releaseLists()
        _ = await load.value
        await press.value
        #expect(world.made() == "new")
    }

    /// The sheet that came back is locked, sends nothing, and gets the answer.
    @Test func theSheetThatCameBackIsStillLocked() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        await world.go("other")
        await world.go("team")
        let back = try world.sheet()
        #expect(back.isSending && !back.canSubmit && !back.canClose && back.name == "new")
        await back.submit()
        #expect(await world.server.posts.count == 1)
        await world.answer(press)
        #expect(back.isDone && world.made() == nil)
        #expect(world.navigation.channelID == (try await world.id("new")))
    }

    /// Refused with nobody there: the text comes back with the reason.
    @Test func aRefusalWithTheSheetGoneIsSaidByTheNextOne() async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet("general")
        let press = await world.pressed(sheet)
        await world.go("other")
        await world.answer(press)
        // It has left the screen only now.
        sheet.close()
        await world.go("team")
        let back = try world.sheet()
        #expect(back.name == "general" && back.failure == .nameTaken && back.canSubmit)
        back.close()
        #expect(try world.sheet().failure == nil)
    }

    @Test func aLostAnswerWithTheSheetGoneIsSaidByTheNextOne() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        await world.go("other")
        await world.answer(press, as: .answerLost())
        #expect(await world.server.listsAsked == 2)
        await world.go("team")
        let back = try world.sheet()
        #expect(back.mayExist && back.found?.name == "new" && world.navigation.channelID == nil)
    }

    // MARK: lost before the answer

    enum Loss: CaseIterable { case event, list, project, channels }

    /// A loss heard of after the press is newer than the 201.
    @Test(arguments: Loss.allCases)
    func aChannelLostBeforeItsAnswerIsNotOpened(loss: Loss) async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        let id = await world.server.add("new")
        if loss != .event { await world.directory.load(workspace: "team") }
        switch loss {
        case .event: world.directory.forget(channels: [id])
        case .list: await world.server.change(id) { $0.isHidden = true }
        case .project: await world.server.takeAway("team/WEB")
        case .channels: await world.server.missChannels("team/WEB")
        }
        if loss != .event { await world.directory.load(workspace: "team") }
        await world.server.set(listStatus: 500)
        await world.answer(press, as: .refused(201, #"{"id":"\#(id)","name":"new","description":"","type":"PUBLIC","archivedAt":null}"#))
        #expect(world.navigation.channelID == nil && world.made() == nil)
        #expect(!world.rows().contains("new"))
        #expect(world.sheets[0]?.isDone == true)
    }

    @Test func aChannelThatIsListedAgainOpens() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        let id = await world.server.add("new")
        for isHidden in [false, true, false] {
            await world.server.change(id) { $0.isHidden = isHidden }
            await world.directory.load(workspace: "team")
        }
        await world.answer(press, as: .refused(201, #"{"id":"\#(id)","name":"new","description":"","type":"PUBLIC","archivedAt":null}"#))
        #expect(world.navigation.channelID == id)
    }

    /// The channels of the project were refused before the new one was ever listed: the project is on its way out.
    @Test func aChannelOfAProjectWithoutAListIsNotOpened() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        await world.server.missChannels("team/WEB")
        await world.directory.load(workspace: "team")
        await world.server.set(listStatus: 500)
        await world.answer(press)
        #expect(world.navigation.channelID == nil && world.made() == nil && world.rows().isEmpty)
    }

    /// Not read yet is another matter: the first lists are on their way, and have the channel.
    @Test func aProjectThatIsNotReadYetKeepsItsNewChannel() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        await world.go("other")
        await world.server.set(listStatus: 500)
        await world.go("team")
        #expect(world.directory.chatProjects.isEmpty)
        await world.server.set(listStatus: 200)
        await world.answer(press)
        #expect(world.made() == "new" && world.rows() == ["general", "new"])
    }

    /// The project went before the channel was ever listed.
    @Test func aChannelOfALostProjectIsNotOpened() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        await world.server.takeAway("team/WEB")
        await world.directory.load(workspace: "team")
        #expect(world.sheets[0]?.access == .gone)
        await world.server.takeAway("team/WEB", false)
        await world.server.set(listStatus: 500)
        await world.answer(press)
        #expect(world.navigation.channelID == nil && world.made() == nil)
    }

    // MARK: the text

    /// "Cancel" throws the text away; a sheet that just goes does not.
    @Test func onlyCancelDropsTheText() async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet("draft")
        sheet.details = "words"
        sheet.isPrivate = true
        sheet.close()
        let other = try world.sheet("", "API")
        #expect(other.name.isEmpty)
        await world.go("other")
        // On its way off the screen it does not say that the project is gone.
        #expect(sheet.access == .loading && sheet.projectName == nil)
        #expect(try world.sheet().name.isEmpty)
        await world.go("team")
        let again = try world.sheet()
        #expect(again.name == "draft" && again.details == "words" && again.isPrivate)
        again.cancel()
        // Pressed on the sheet as it goes.
        await again.submit()
        #expect(await world.server.posts.isEmpty)
        #expect(try world.sheet().name.isEmpty)
    }

    /// The sheet asks the reader to check the list, which is behind it.
    @Test func cancelKeepsADoubt() async throws {
        let world = await ChannelWorld()
        await world.server.next(.late)
        let sheet = try world.sheet("new")
        await sheet.submit()
        sheet.cancel()
        let again = try world.sheet()
        #expect(again.name == "new" && again.mayExist)
        again.name = " "
        again.cancel()
        #expect(try !world.sheet().mayExist)
    }

    @Test(arguments: [
        .answered, .answerLost(), .refused(400), .refused(403), .refused(404), .refused(409), .refused(429), .neverLeft,
    ] as [Fate])
    private func aSignOutDropsEverything(fate: Fate) async throws {
        let world = await ChannelWorld()
        let kept = try world.sheet("draft", "API")
        kept.close()
        let press = await world.pressed(try world.sheet("new"))
        await world.signIn("b1")
        let lists = await world.server.listsAsked
        await world.answer(press, as: fate)
        #expect(world.navigation.channelID == nil && world.made() == nil)
        #expect(world.directory.chatProjects.map(\.canCreateChannel) == [true, true])
        #expect(!world.rows().contains("new"))
        for project in ["WEB", "API"] {
            let sheet = try world.sheet("", project)
            #expect(sheet.name.isEmpty && sheet.failure == nil && !sheet.mayExist && !sheet.isSending && !sheet.isResting)
        }
        #expect(await world.server.listsAsked == lists)
    }

    /// Another sign-in is noticed also before anybody says that the last one ended.
    @Test func aTextIsOfItsSignIn() async throws {
        let world = await ChannelWorld()
        try world.sheet("draft").close()
        world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "r"))
        #expect(try world.sheet().name.isEmpty)
    }

    /// A sheet on its way off the screen: its press would go out for another account, or for a workspace that has gone.
    @Test func aSheetWhosePlaceHasGoneSendsNothing() async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet("one")
        world.navigation.shows(workspace: "other")
        await sheet.submit()
        sheet.cancel()
        world.navigation.shows(workspace: "team")
        #expect(sheet.name == "one")
        #expect(try world.sheet().name == "one")
        await world.signIn("b1")
        await sheet.submit()
        #expect(await world.server.posts.isEmpty)
    }

    // MARK: the shell is replaced

    /// Nobody is left to be told: the next sheet names the channel.
    @Test func anAnswerWithoutAShellIsForTheNextSheet() async throws {
        let world = await ChannelWorld()
        let old = world.navigation
        let press = await world.pressed(try world.sheet("new"))
        world.replaceShells()
        await world.answer(press)
        #expect(old.channelID == nil && old.madeChannel(in: world.directory) == nil)
        #expect(world.navigation.channelID == nil && world.made() == nil && world.rows() == ["general", "new"])
        let next = try world.sheet()
        #expect(next.mayExist && next.found?.name == "new" && next.canSubmit)
        #expect(next.openFound())
        #expect(world.navigation.channelID == (try await world.id("new")))
        #expect(try world.sheet().name.isEmpty)
    }

    /// Taken by a workspace switch before that: no sheet was there to notice.
    @Test func anAnswerWithoutAShellAfterASwitchIsForTheNextSheet() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        await world.go("other")
        await world.go("team")
        world.replaceShells()
        await world.answer(press)
        #expect(try world.sheet().found?.name == "new")
    }

    /// Another workspace is on screen by then: as with the old shell, nothing is said. The answer was clear, so there is
    /// no doubt to keep, and the lists have the channel on the way back, if it is still the reader's.
    @Test(arguments: [false, true])
    func anAnswerWithoutAShellInAnotherWorkspaceLeavesNoDoubt(isLost: Bool) async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        world.replaceShells()
        await world.go("other")
        await world.answer(press)
        if isLost { await world.server.change(try await world.id("new")) { $0.isHidden = true } }
        await world.go("team")
        #expect(world.rows() == (isLost ? ["general"] : ["general", "new"]))
        #expect(world.navigation.channelID == nil && world.made() == nil)
        let next = try world.sheet()
        #expect(next.name.isEmpty && !next.mayExist && next.found == nil && next.canSubmit)
    }

    @Test func theSheetOfTheNewShellGetsTheAnswer() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        world.replaceShells()
        let back = try world.sheet()
        #expect(back.isSending)
        await world.answer(press)
        #expect(back.isDone)
        #expect(world.navigation.channelID == (try await world.id("new")))
    }

    /// Only the window of the press was closed: the other one shows the sheet, and is told.
    @Test func theOtherWindowIsToldWhenThePressLostItsShell() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        let other = try world.sheet("", in: 1)
        world.navigation.shellIsGone()
        await world.answer(press)
        #expect(other.isDone && world.made(in: 1) == "new" && world.windows[1].channelID == nil)
        #expect(try !world.sheet("", in: 1).mayExist)
    }

    /// Lost as well: there is nothing to name.
    @Test func aLostChannelWithoutAShellIsNotNamed() async throws {
        let world = await ChannelWorld()
        let press = await world.pressed(try world.sheet("new"))
        let id = await world.server.add("new")
        world.directory.forget(channels: [id])
        world.replaceShells()
        await world.server.set(listStatus: 500)
        await world.answer(press, as: .refused(201, #"{"id":"\#(id)","name":"new","description":"","type":"PUBLIC","archivedAt":null}"#))
        let next = try world.sheet()
        #expect(!next.mayExist && next.name.isEmpty)
    }

    /// Covered by its own sheet, also by one that takes the whole screen, the shell is still there.
    @Test func aShellUnderItsSheetOpensTheChannel() async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet("new")
        world.navigation.cover(UUID(), shown: true)
        let press = await world.pressed(sheet)
        await world.answer(press)
        #expect(sheet.isDone && !sheet.mayExist)
        #expect(world.navigation.channelID == (try await world.id("new")))
    }

    /// A press on a sheet that is still seen counts, whatever became of the shell. Only the answer has no reader.
    @Test func aPressWithoutAShellIsSent() async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet("new")
        world.navigation.shellIsGone()
        await sheet.submit()
        #expect(await world.server.posts.count == 1)
        #expect(sheet.mayExist && sheet.found?.name == "new" && !sheet.isDone)
        #expect(sheet.openFound() && sheet.isDone)
        let draft = try world.sheet("draft")
        draft.cancel()
        #expect(try world.sheet().name.isEmpty)
    }

    /// The sheet of a closed window may never hear of it: no text is kept for it, and nobody is told there.
    @Test(arguments: [false, true])
    func theSheetOfAClosedWindowDoesNotCount(isSent: Bool) async throws {
        let world = await ChannelWorld()
        let sheet = try world.sheet("new")
        _ = try world.sheet("", in: 1)
        world.windows[1].shellIsGone()
        if isSent {
            let press = await world.pressed(sheet)
            world.navigation.shellIsGone()
            await world.answer(press)
            #expect(sheet.found?.name == "new")
        } else {
            sheet.cancel()
            #expect(try world.sheet().name.isEmpty)
        }
    }

    /// The sheet of the closed window is still alive, and must not keep the answer for itself.
    @Test func theSheetOfAnotherWindowTakesOverFromAClosedOne() async throws {
        let world = await ChannelWorld()
        let old = try world.sheet("new")
        let press = await world.pressed(old)
        world.navigation.shellIsGone()
        let sheet = try world.sheet("", in: 1)
        #expect(sheet.isSending && old.isShown)
        await world.answer(press)
        #expect(sheet.isDone && world.made(in: 1) == nil)
        #expect(world.windows.map(\.channelID) == [nil, try await world.id("new")])
    }

    // MARK: two windows

    @Test func theChannelOpensInTheWindowOfThePress() async throws {
        let world = await ChannelWorld()
        let (one, two) = (try world.sheet("new"), try world.sheet("", in: 1))
        #expect(two.name == "new")
        let press = await world.pressed(one)
        #expect(!two.canSubmit && !two.canClose)
        await world.answer(press)
        let id = try await world.id("new")
        #expect(world.windows.map(\.channelID) == [id, nil])
        #expect(two.isDone && world.made(in: 0) == nil && world.made(in: 1) == "new")
    }

    @Test func cancelLeavesTheTextOfTheOtherWindow() async throws {
        let world = await ChannelWorld()
        let (one, two) = (try world.sheet("new"), try world.sheet("", in: 1))
        one.cancel()
        #expect(two.name == "new")
        two.name = "newer"
        #expect(try world.sheet().name == "newer")
    }

    /// The other window has not said it to its reader yet.
    @Test func anErrorStaysInTheOtherWindow() async throws {
        let world = await ChannelWorld()
        let (one, two) = (try world.sheet("general"), try world.sheet("", in: 1))
        await one.submit()
        one.cancel()
        #expect(two.failure == .nameTaken)
        two.cancel()
        #expect(try world.sheet().failure == nil)
    }

    @Test func openingTheFoundChannelLeavesTheErrorOfTheOtherWindow() async throws {
        let world = await ChannelWorld()
        await world.server.next(.answerLost())
        let (one, two) = (try world.sheet("one"), try world.sheet("", in: 1))
        await one.submit()
        one.name = "general"
        await one.submit()
        #expect(one.openFound() && two.failure == .nameTaken && two.name == "general")
        two.close()
        #expect(try world.sheet().failure == nil)
    }

    // MARK: the list of channels

    /// Without the project's channels a new one could not be told from an older one.
    @Test func nothingIsSentBeforeTheChannelsAreRead() async throws {
        let world = await ChannelWorld()
        await world.server.missChannels("team/WEB")
        await world.directory.load(workspace: "team")
        #expect(world.directory.chatProjects.map(\.channelsAreRead) == [false, true])
        let sheet = try world.sheet("new")
        #expect(sheet.access == .loading && !sheet.canSubmit && sheet.projectName == "Web")
        await sheet.submit()
        #expect(await world.server.posts.isEmpty)
        await world.server.missChannels("team/WEB", false)
        await sheet.prepare()
        #expect(sheet.canSubmit)
        let lists = await world.server.listsAsked
        await sheet.prepare()
        #expect(await world.server.listsAsked == lists)
    }

    // MARK: Random order

    private struct Seeded: RandomNumberGenerator {
        var state: UInt64
        mutating func next() -> UInt64 {
            state &+= 0x9E37_79B9_7F4A_7C15
            var z = state
            z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
            z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
            return z ^ (z >> 31)
        }
    }

    /// What must be true of one project of one sign-in, kept apart from the code.
    private struct Expected {
        var text = ""
        var doubt: [String] = []
        /// By name: the ids of the project's channels when it was first asked for.
        var before: [String: Set<String>] = [:]
        /// The name sent last.
        var sent = ""
        var isSending = false
    }

    private struct Out {
        let index: Int
        let place: String
        let name: String
        let press: Task<Void, Never>
        let window: Int
        /// The window's sheet has the reader's newest wish.
        var isWanted = true
        var isListedOnly = false
        /// The shells of its window have been replaced since.
        var isWithoutShell = false
    }

    /// Two windows, two workspaces, sign-ins, replaced shells, other people's channels and new names of theirs, lost, late and refused answers in any order.
    /// A press sends one request and nothing else sends any; a channel opens only by its own clear answer in a window
    /// whose reader wanted nothing since; what may exist stays said, and nothing older is offered for it.
    @Test(arguments: 0..<150)
    func anyOrderTellsTheTruth(seed: Int) async throws {
        var random = Seeded(state: UInt64(seed) &* 6151 &+ 3)
        let world = await ChannelWorld()
        await world.server.holdPosts()
        var signIn = 0
        var expected: [String: Expected] = [:]
        var outs: [Out] = []
        var presses = 0
        func place(_ sheet: String) -> String { "\(signIn)/\(world.slug)/\(sheet)" }
        /// The project of each window's sheet.
        var projects: [String?] = [nil, nil]

        func wish(in window: Int) {
            for index in outs.indices where outs[index].window == window { outs[index].isWanted = false }
        }
        func ids(_ project: String) -> Set<String> {
            Set(world.directory.filterChannels.flatMap { id, channels in
                world.directory.projects.first { $0.id == id }?.key == project ? channels.map(\.id) : []
            })
        }
        func answer(_ out: Out) async throws {
            outs.removeAll { $0.index == out.index }
            let fate = [
                Fate.answered, .answered, .answered, .answerLost(), .answerLost(status: 502), .late, .refused(400), .refused(403),
                .refused(404), .neverLeft, .unreadable,
            ].randomElement(using: &random)!
            let isTaken = await world.server.channels.contains {
                $0.slug == out.place.split(separator: "/")[1] && $0.name == out.name
            }
            let shown = world.windows.map(\.channelID)
            await world.server.release(post: out.index, as: fate)
            await out.press.value
            let now = world.windows.map(\.channelID)
            guard out.place.hasPrefix("\(signIn)/") else {
                #expect(now == shown)
                return
            }
            var state = expected[out.place] ?? Expected()
            state.isSending = false
            var opens = false
            switch fate {
            case .answered where !isTaken && out.isWithoutShell && world.slug == out.place.split(separator: "/")[1]
                && !projects.contains(where: { $0.map(place) == out.place }):
                if !state.doubt.contains(out.name) { state.doubt.append(out.name) }
            case .answered where !isTaken:
                state = Expected()
                opens = out.isWanted && world.slug == out.place.split(separator: "/")[1]
                for window in 0...1 where projects[window].map(place) == out.place {
                    #expect(world.sheets[window]?.isDone == true)
                    (projects[window], world.sheets[window]) = (nil, nil)
                }
                if opens {
                    let id = await world.server.channels.first { $0.slug == world.slug && $0.name == out.name }?.id
                    #expect(now[out.window] == id)
                    #expect(now[1 - out.window] == shown[1 - out.window])
                }
            case .answered:
                break
            case .answerLost, .late, .unreadable:
                if !state.doubt.contains(out.name) { state.doubt.append(out.name) }
            default: break
            }
            state.before = state.before.filter { state.doubt.contains($0.key) }
            expected[out.place] = state
            if !opens { #expect(now == shown) }
        }

        for step in 0..<400 {
            if let old = outs.first, step % 25 == 24 { try await answer(old) }
            let window = Int.random(in: 0...1, using: &random)
            let project = ["WEB", "API"].randomElement(using: &random)!
            switch Int.random(in: 0..<30, using: &random) {
            case 0..<4:
                guard projects[window] == nil else { continue }
                let state = expected[place(project)] ?? Expected()
                let sheet = try world.sheet("", project, in: window)
                projects[window] = project
                #expect(sheet.isSending == state.isSending && sheet.name == state.text)
                // The sheet of a request whose own sheet has gone waits for its answer.
                if let index = outs.firstIndex(where: { $0.place == place(project) }),
                    projects[outs[index].window] != project || outs[index].isListedOnly
                {
                    let out = outs[index]
                    outs[index] = Out(index: out.index, place: out.place, name: out.name, press: out.press, window: window)
                }
            case 4..<8:
                guard let sheet = world.sheets[window], let project = projects[window], !sheet.isSending else { continue }
                let name = ["one", "two", "three", "four"].randomElement(using: &random)! + "-\(Int.random(in: 0..<6, using: &random))"
                sheet.name = name
                expected[place(project), default: Expected()].text = name
            case 8..<14:
                guard let sheet = world.sheets[window], let project = projects[window], !sheet.name.isEmpty else { continue }
                var state = expected[place(project)] ?? Expected()
                if state.isSending {
                    await sheet.submit()
                    #expect(await world.server.posts.count == presses)
                    continue
                }
                if !state.doubt.contains(state.text) { state.before[state.text] = ids(project) }
                (state.isSending, state.sent) = (true, state.text)
                expected[place(project)] = state
                let press = Task { await sheet.submit() }
                presses += 1
                #expect(await until { await world.server.posts.count == presses })
                // The second press of a double one, once the first is out: it would wait for its answer otherwise.
                await sheet.submit()
                outs.append(
                    Out(index: presses - 1, place: place(project), name: state.text, press: press, window: window))
            case 14..<18:
                if let out = outs.randomElement(using: &random) { try await answer(out) }
            case 18: await world.server.deliverLate()
            case 19:
                await world.server.add("four-\(Int.random(in: 6..<99, using: &random))", in: project, of: world.slug)
                await world.directory.load(workspace: world.slug)
            case 20:
                wish(in: window)
                if Bool.random(using: &random) {
                    world.windows[window].section = world.windows[window].section == .tasks ? .search : .tasks
                } else {
                    world.windows[window].noteWish()
                }
            case 21:
                await world.go(world.slug == "team" ? "other" : "team")
                projects = [nil, nil]
                for index in outs.indices { (outs[index].isWanted, outs[index].isListedOnly) = (false, true) }
            case 27..<30:
                // "Open it".
                guard let sheet = world.sheets[window], let project = projects[window], !sheet.isSending,
                    let found = sheet.found
                else { continue }
                var state = expected[place(project)] ?? Expected()
                #expect(sheet.openFound() && world.windows[window].channelID == found.id)
                wish(in: window)
                state.doubt.removeAll { $0 == found.name }
                state.before[found.name] = nil
                for name in state.before.keys { state.before[name]?.insert(found.id) }
                (world.sheets[window], projects[window]) = (nil, nil)
                if state.text == state.sent, state.text == found.name {
                    state.text = ""
                    if state.doubt.isEmpty, projects[1 - window] == project {
                        #expect(world.sheets[1 - window]?.isDone == true)
                        (world.sheets[1 - window], projects[1 - window]) = (nil, nil)
                    }
                }
                expected[place(project)] = state
            case 24:
                world.replaceShells()
                projects = [nil, nil]
                for index in outs.indices {
                    (outs[index].isWanted, outs[index].isListedOnly, outs[index].isWithoutShell) = (false, true, true)
                }
            case 25, 26:
                // Somebody gives a channel a name that is in doubt.
                guard let name = expected[place(project)]?.doubt.randomElement(using: &random) else { continue }
                let channels = await world.server.channels.filter { $0.slug == world.slug }
                guard !channels.contains(where: { $0.name == name }), let id = channels.randomElement(using: &random)?.id
                else { continue }
                await world.server.change(id) { $0.name = name }
                await world.directory.load(workspace: world.slug)
            case 22:
                guard let sheet = world.sheets[window], let project = projects[window], !sheet.isSending else { continue }
                let state = expected[place(project)] ?? Expected()
                let isAlone = projects[1 - window] != project
                if Bool.random(using: &random) {
                    sheet.close()
                } else {
                    sheet.cancel()
                    if isAlone, state.doubt.isEmpty || state.text.isEmpty { expected[place(project)] = nil }
                }
                (world.sheets[window], projects[window]) = (nil, nil)
            default:
                guard Int.random(in: 0..<3, using: &random) == 0 else { continue }
                signIn += 1
                projects = [nil, nil]
                await world.signIn("u\(signIn)")
                for window in world.windows { window.channelID = nil }
            }
            #expect(await world.server.posts.count == presses)
            for window in 0...1 {
                guard let sheet = world.sheets[window], let project = projects[window] else { continue }
                let state = expected[place(project)] ?? Expected()
                #expect(sheet.name == state.text && sheet.isSending == state.isSending)
                #expect(sheet.mayExist == !state.doubt.isEmpty)
                let row = world.directory.projects.first { $0.key == project }?.channels.first {
                    state.doubt.contains($0.name) && state.before[$0.name]?.contains($0.id) == false
                }
                #expect(sheet.found?.id == row?.id)
            }
        }
        while let out = outs.first { try await answer(out) }
        #expect(await world.server.posts.count == presses)
    }
}
