import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let me = "00000000-0000-4000-8000-00000000000a"
private let grace = "00000000-0000-4000-8000-000000000002"
private let linus = "00000000-0000-4000-8000-000000000003"
private let mary = "00000000-0000-4000-8000-000000000004"
private let names = [grace: "Grace", linus: "Linus", mary: "Mary"]

/// What becomes of one POST of a group.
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

/// The api of UL-1038: the same key and people get the group of the first call, the same key with other
/// people or with a group its author has left is a 409.
private actor KeyedServer {
    struct Group {
        let id: String
        let slug: String
        let author: String
        let key: String?
        let people: Set<String>
        var isLeft = false
    }
    struct Post: Equatable {
        let slug: String
        let author: String
        let key: String?
        let people: Set<String>
    }

    private(set) var groups: [Group] = []
    private(set) var posts: [Post] = []
    private var fates: [Fate] = []
    private var late: [Post] = []
    private var holds = false
    private var gates: [Flag] = []
    let arrived = Flag()
    var listStatus = 200
    var ignoresKeys = false

    func next(_ fates: Fate...) { self.fates += fates }
    func set(listStatus: Int) { self.listStatus = listStatus }
    func ignoreKeys() { ignoresKeys = true }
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
    private var channelGate: (arrived: Flag, release: Flag)?
    private var inactive: Set<String> = []
    func deactivate(_ id: String) { inactive.insert(id) }
    private var opensMessages = false
    func openMessages() { opensMessages = true }
    private(set) var channelReads = 0
    /// Instead of what is true.
    var channelAnswer: (Int, String)?
    func answerChannel(_ status: Int, code: String? = nil) {
        channelAnswer = (status, #"{"statusCode":\#(status),"code":"\#(code ?? "request.failed")","message":"No"}"#)
    }
    /// Groups the lists do not name yet.
    private var unlisted: Set<String> = []
    func hideFromLists(_ id: String) { unlisted.insert(id) }
    /// Holds the next read of a group itself: its answer is of the moment it was asked.
    func holdChannel() -> (arrived: Flag, release: Flag) {
        let gate = (arrived: Flag(), release: Flag())
        channelGate = gate
        return gate
    }
    /// The next read of the list of groups.
    func holdLists() -> (arrived: Flag, release: Flag) {
        let gate = (arrived: Flag(), release: Flag())
        listGate = gate
        return gate
    }
    private var listGate: (arrived: Flag, release: Flag)?
    func leave(_ id: String) {
        for index in groups.indices where groups[index].id == id { groups[index].isLeft = true }
    }
    /// The lost requests arrive after all.
    func deliverLate() {
        for post in late { _ = handle(post) }
        late = []
    }

    func answer(_ path: String, _ authorization: String?, _ body: String) async -> (Int, String) {
        let parts = path.split(separator: "/").map(String.init)
        if opensMessages, path.contains("/messages") { return (200, #"{"messages":[],"hasMore":false}"#) }
        guard parts.count >= 4, parts[1] == "workspaces" else { return (404, "{}") }
        let slug = parts[2]
        let author = authorization ?? ""
        switch parts[3] {
        case "members":
            let people = [me: "Ada"].merging(names) { first, _ in first }
            return (200, "[\(people.map { #"{"userId":"\#($0)","name":"\#($1)","role":"MEMBER"}"# }.joined(separator: ","))]")
        case "direct-messages" where !body.isEmpty: return (200, #"{"channelId":"\#(Self.id(9_999))"}"#)
        case "group-conversations" where !body.isEmpty:
            let ids = body.matches(of: /[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[0-9a-f]{4}-[0-9a-f]{12}/).map { String($0.0) }
            let key = body.firstMatch(of: /"clientRequestId":"([^"]+)"/).map { String($0.1) }
            return await take(Post(slug: slug, author: author, key: key, people: Set(ids)))
        case "group-conversations":
            if let gate = listGate {
                listGate = nil
                await gate.arrived.raise()
                await gate.release.untilRaised()
            }
            guard listStatus == 200 else { return (listStatus, "{}") }
            let rows = groups.filter { $0.slug == slug && $0.author == author && !$0.isLeft && !unlisted.contains($0.id) }.map { group in
                let people = group.people.sorted().map { #"{"userId":"\#($0)","name":"\#(names[$0] ?? "?")","active":true}"# }
                return #"{"channelId":"\#(group.id)","participants":[\#(people.joined(separator: ","))],"lastReadSeq":"0","unreadCount":0,"mentionCount":0}"#
            }
            return (200, "[\(rows.joined(separator: ","))]")
        case "direct-messages", "projects": return (200, "[]")
        case "channels" where parts.count == 5:
            channelReads += 1
            var answer = (404, #"{"statusCode":404,"code":"channel.not_found","message":"No"}"#)
            if let group = groups.first(where: { $0.id == parts[4] && $0.author == author && !$0.isLeft }) {
                let people = group.people.sorted().map {
                    #"{"userId":"\#($0)","name":"\#(names[$0] ?? "?")","active":\#(!inactive.contains($0))}"#
                }
                answer = (
                    200,
                    #"{"id":"\#(group.id)","name":"","description":"","type":"GROUP","archivedAt":null,"canManageChannel":false,"groupParticipants":[\#(people.joined(separator: ","))]}"#
                )
            }
            answer = channelAnswer ?? answer
            if let gate = channelGate {
                channelGate = nil
                await gate.arrived.raise()
                await gate.release.untilRaised()
            }
            return answer
        default: return (404, "{}")
        }
    }

    private func take(_ post: Post) async -> (Int, String) {
        let index = posts.count
        posts.append(post)
        let gate = Flag()
        gates.append(gate)
        await arrived.raise()
        if holds { await gate.untilRaised() }
        let fate = decided[index] ?? (fates.isEmpty ? .answered : fates.removeFirst())
        switch fate {
        case .answered: return handle(post)
        case .answerLost(let status):
            _ = handle(post)
            return (status ?? 599, "{}")
        case .late:
            late.append(post)
            return (599, "")
        case .refused(let status): return (status, #"{"statusCode":\#(status),"message":"No"}"#)
        case .neverLeft: return (598, "")
        case .unreadable:
            _ = handle(post)
            return (201, "{}")
        }
    }

    private func handle(_ post: Post) -> (Int, String) {
        if !ignoresKeys, let key = post.key, let made = groups.first(where: { $0.author == post.author && $0.key == key }) {
            if made.people == post.people, !made.isLeft { return (201, #"{"channelId":"\#(made.id)"}"#) }
            let id = made.isLeft ? "null" : #""\#(made.id)""#
            return (409, #"{"statusCode":409,"code":"channel.client_request_id_reused","message":"No","channelId":\#(id)}"#)
        }
        groups.append(
            Group(id: Self.id(groups.count + 1), slug: post.slug, author: post.author, key: post.key, people: post.people))
        return (201, #"{"channelId":"\#(groups.last!.id)"}"#)
    }

    private static func id(_ number: Int) -> String { String(format: "0190f5c4-0000-7000-8000-%012d", number) }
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

private final class Screen { var slug = "team" }

@MainActor
private struct OnceWorld {
    let server = KeyedServer()
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let directory: ChannelDirectory
    let navigation = AppNavigation()
    let screen = Screen()
    let clock = ManualClock()

    init() {
        let server = server
        let transport = ScriptedTransport { await server.answer($0, $1, $2) }
        let session: SessionClient = client(LossyTransport(base: transport), tokens)
        let outbox = Outbox(client: session.current, accountID: me, clock: ManualClock())
        directory = ChannelDirectory(client: session, outbox: { outbox }, clock: ManualClock())
    }

    func sheet(_ picked: [String] = []) async throws -> NewConversation {
        if directory.loadedSlug != screen.slug { await directory.load(workspace: screen.slug) }
        let screen = screen
        let model = try #require(
            NewConversation(directory: directory, currentSlug: { screen.slug }, currentUserID: { me }, clock: clock))
        await model.load()
        for id in picked { model.toggle(id) }
        return model
    }

    @discardableResult func press(_ model: NewConversation) async -> Bool {
        await model.submit(opening: navigation) { model.close() }
    }

    /// A later press, not the second tap of a double one.
    @discardableResult func pressLater(_ model: NewConversation) async -> Bool {
        clock.advance(by: .seconds(1))
        return await press(model)
    }

    func go(_ slug: String) async {
        screen.slug = slug
        await directory.load(workspace: slug)
    }

    func signIn(_ token: String) async {
        directory.reset()
        tokens.save(SessionTokens(accessToken: token, refreshToken: "r"))
        await directory.load(workspace: screen.slug)
    }

    func signOut() {
        tokens.save(nil)
        directory.reset()
    }

    var keys: [String?] { get async { await server.posts.map(\.key) } }
    var made: [String] { get async { await server.groups.map(\.id) } }
}

@MainActor
struct GroupOnceTests {
    /// The ticket: the answer is lost, "Create" is pressed again, and the group that exists opens.
    @Test func theRepeatOpensTheGroupThatExists() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        #expect(await world.press(sheet) == false)
        #expect(world.navigation.channelID == nil)

        #expect(await world.pressLater(sheet))
        let made = await world.made
        #expect(made.count == 1)
        #expect(world.navigation.channelID == made.first)
        let keys = await world.keys
        #expect(keys.count == 2)
        #expect(keys[0] != nil && keys[0] == keys[1])
    }

    /// Lowercase, as the api compares it, and a new one for each group.
    @Test func aGroupIsAskedForWithAKey() async throws {
        let world = OnceWorld()
        for _ in 0..<2 { #expect(await world.pressLater(try await world.sheet([grace, linus]))) }
        let keys = await world.keys.compactMap { $0 }
        #expect(Set(keys).count == 2)
        for key in keys { #expect(key.wholeMatch(of: /[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}/) != nil) }
        #expect(await world.made.count == 2)
    }

    /// The list does not name the group yet, or cannot be read.
    @Test func theRepeatOpensTheGroupWithoutTheList() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.server.set(listStatus: 500)
        await world.press(sheet)
        #expect(await world.pressLater(sheet))
        let made = try #require(await world.made.first)
        #expect(world.navigation.channelID == made)
        #expect(world.directory.conversation(for: made)?.people == ["Grace", "Linus"])
    }

    @Test(arguments: [
        .answerLost(), .answerLost(status: 408), .answerLost(status: 500), .answerLost(status: 502),
        .answerLost(status: 504), .answerLost(status: 426), .unreadable, .late,
    ] as [Fate])
    private func aLostAnswerKeepsTheKey(fate: Fate) async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(fate)
        await world.press(sheet)
        #expect(sheet.notices == [.mayHaveBeenCreated])
        await world.pressLater(sheet)
        await world.server.deliverLate()
        #expect(Set(await world.keys).count == 1)
        #expect(await world.made.count == 1)
    }

    /// The app gives up after 30 seconds; the server may not.
    @Test func theDeadlineKeepsTheKey() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.holdPosts()
        let press = Task { await world.press(sheet) }
        await world.server.arrived.untilRaised()
        #expect(await until { world.clock.waiting > 0 })
        world.clock.advance(by: .seconds(30))
        #expect(await press.value == false)
        #expect(sheet.notices == [.mayHaveBeenCreated])
        await world.server.releasePosts()
        #expect(await until { await world.made.count == 1 })
        #expect(await world.pressLater(sheet))
        #expect(world.navigation.channelID == (await world.made).first)
        #expect(await world.made.count == 1)
    }

    @Test(arguments: [
        .refused(400), .refused(401), .refused(403), .refused(404), .refused(409), .refused(413), .refused(422),
        .refused(429), .neverLeft,
    ] as [Fate])
    private func aClearRefusalFreesTheKey(fate: Fate) async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(fate)
        await world.press(sheet)
        #expect(sheet.notices == [fate == .neverLeft ? .offline : .groupRefused])
        #expect(await world.press(sheet))
        #expect(Set(await world.keys).count == 2)
    }

    /// It says nothing about the first try, which may have been made.
    @Test(arguments: [.refused(400), .refused(404), .refused(429), .neverLeft] as [Fate])
    private func aRefusedRepeatKeepsTheKey(fate: Fate) async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost(), fate)
        await world.press(sheet)
        await world.pressLater(sheet)
        #expect(sheet.notices == [.mayHaveBeenCreated, fate == .neverLeft ? .offline : .groupRefused])
        #expect(await world.pressLater(sheet))
        #expect(Set(await world.keys).count == 1)
        #expect(await world.made.count == 1)
    }

    /// Other people under the same key: the server names the first group, and nothing more is sent.
    @Test func otherPeopleFindTheFirstGroup() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(sheet)
        sheet.toggle(mary)
        #expect(sheet.notices == [.earlierMayExist])
        #expect(await world.pressLater(sheet) == false)

        let first = try #require(await world.made.first)
        #expect(sheet.notices == [.earlierExists])
        #expect(sheet.earlierGroupID == first)
        #expect(sheet.earlierNames == "Grace, Linus")
        #expect(world.navigation.channelID == nil)
        #expect(sheet.canSubmit && sheet.canClose)
        // It is about what was chosen earlier, whoever is ticked now.
        sheet.toggle(mary)
        #expect(sheet.notices == [.earlierExists])
        for _ in 0..<20 { await Task.yield() }
        #expect(await world.keys.count == 2)

        var closings = 0
        await sheet.openEarlier(in: world.navigation) { closings += 1 }
        #expect(world.navigation.channelID == first)
        #expect(closings == 1)
        #expect(await world.keys.count == 2)
    }

    /// The first request never arrived: the new choice is what gets made.
    @Test func otherPeopleGetTheirGroupIfThereIsNoFirst() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.late)
        await world.press(sheet)
        sheet.toggle(mary)
        #expect(await world.pressLater(sheet))
        await world.server.deliverLate()
        #expect(await world.server.groups.map(\.people) == [[grace, linus, mary]])
        #expect(try await world.sheet([grace, linus]).notices == [])
    }

    /// The 409 names a group the reader is in: a sign of that also when no list tells it.
    @Test func theNamedGroupCountsAsSeen() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.server.set(listStatus: 500)
        await world.press(sheet)
        let id = try #require(await world.made.first)
        let before = world.directory.membership(of: id)
        sheet.toggle(mary)
        await world.pressLater(sheet)
        #expect(world.directory.membership(of: id) != before)
    }

    @Test func aNewKeyNeedsASeparatePress() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(sheet)
        sheet.toggle(mary)
        await world.pressLater(sheet)
        // The second tap of a double one.
        world.clock.advance(by: .milliseconds(499))
        #expect(await world.press(sheet) == false)
        #expect(await world.keys.count == 2)
        #expect(sheet.notices == [.earlierExists])
        world.clock.advance(by: .milliseconds(1))
        #expect(await world.press(sheet))
        let keys = await world.keys
        #expect(keys.count == 3 && keys[0] == keys[1] && keys[2] != keys[0])
        let groups = await world.server.groups
        #expect(groups.map(\.people) == [[grace, linus], [grace, linus, mary]])
        #expect(world.navigation.channelID == groups.last?.id)
    }

    @Test func aGroupThePersonHasLeftCannotBeOpened() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(sheet)
        await world.server.leave(try #require(await world.made.first))
        #expect(await world.pressLater(sheet) == false)
        #expect(sheet.notices == [.earlierLeft])
        #expect(sheet.earlierGroupID == nil)
        await sheet.openEarlier(in: world.navigation)
        #expect(world.navigation.channelID == nil)
        #expect(await world.press(sheet) == false)
        #expect(await world.made.count == 1)
        #expect(await world.pressLater(sheet))
        #expect(await world.made.count == 2)
    }

    /// Two sets of people may exist: the words fit what is ticked, and the key stays one.
    @Test func theWarningFitsThePeopleTicked() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost(status: 500))
        await world.press(sheet)
        #expect(sheet.notices == [.mayHaveBeenCreated])
        sheet.toggle(linus)
        // A direct message has nothing to do with it.
        #expect(sheet.notices == [])
        sheet.toggle(mary)
        #expect(sheet.notices == [.earlierMayExist])
        await world.server.next(.answerLost())
        await world.pressLater(sheet)
        #expect(sheet.notices == [.earlierMayExist])
        sheet.toggle(mary)
        sheet.toggle(linus)
        #expect(sheet.notices == [.earlierMayExist])
        #expect(await world.pressLater(sheet))
        #expect(Set(await world.keys).count == 1)
        #expect(await world.server.groups.map(\.people) == [[grace, linus]])
    }

    /// The sheet is closed and opened, and the workspace switched there and back.
    @Test(arguments: [false, true])
    func theKeyOutlivesTheSheetAndTheWorkspace(switched: Bool) async throws {
        let world = OnceWorld()
        let first = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(first)
        first.close()
        if switched {
            await world.go("other")
            #expect(try await world.sheet([grace, linus]).notices == [])
            await world.go("team")
        }
        let second = try await world.sheet([grace, linus])
        #expect(second.notices == [.mayHaveBeenCreated])
        #expect(await world.pressLater(second))
        #expect(Set(await world.keys).count == 1)
        #expect(await world.made.count == 1)
        #expect(world.navigation.channelID == (await world.made).first)
        #expect(try await world.sheet([grace, linus]).notices == [])
    }

    enum Other: CaseIterable { case workspace, account, signInAnew }

    @Test(arguments: Other.allCases)
    func aKeyIsOfOneWorkspaceAndOneSignIn(other: Other) async throws {
        let world = OnceWorld()
        let first = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(first)
        first.close()
        switch other {
        case .workspace: await world.go("other")
        case .account: await world.signIn("b1")
        case .signInAnew:
            world.signOut()
            await world.signIn("a1")
        }
        let second = try await world.sheet([grace, linus])
        #expect(second.notices == [])
        #expect(await world.pressLater(second))
        #expect(Set(await world.keys).count == 2)
    }

    /// Its answer comes under the next sign-in: it leaves no trace there.
    @Test(arguments: [.answered, .answerLost(), .refused(400)] as [Fate])
    private func aLateAnswerOfTheLastSignInChangesNothing(fate: Fate) async throws {
        let world = OnceWorld()
        let first = try await world.sheet([grace, linus])
        await world.server.next(fate)
        await world.server.holdPosts()
        let press = Task { await world.press(first) }
        await world.server.arrived.untilRaised()
        world.signOut()
        await world.signIn("a1")
        let second = try await world.sheet([grace, linus])
        #expect(!second.isCreating)
        await world.server.releasePosts()
        #expect(await press.value == false)
        #expect(second.notices == [])
        #expect(first.notices == [])
        #expect(world.navigation.channelID == nil)
        await world.pressLater(second)
        #expect(Set(await world.keys).count == 2)
    }

    /// Made while the reader was in another workspace: the next "Create" finds it.
    @Test func aGroupNobodyWasToldOfIsFoundByTheNextPress() async throws {
        let world = OnceWorld()
        let first = try await world.sheet([grace, linus])
        await world.server.holdPosts()
        let press = Task { await world.press(first) }
        await world.server.arrived.untilRaised()
        await world.go("other")
        first.close()
        await world.server.releasePosts()
        #expect(await press.value == false)
        #expect(world.navigation.channelID == nil)
        await world.go("team")
        let second = try await world.sheet([grace, linus])
        #expect(second.notices == [.mayHaveBeenCreated])
        #expect(await world.pressLater(second))
        #expect(world.navigation.channelID == (await world.made).first)
        #expect(await world.made.count == 1)
    }

    /// The 409 came with its sheet gone: the next sheet tells it from the start, once.
    @Test func aFoundGroupIsToldToTheNextSheet() async throws {
        let world = OnceWorld()
        let first = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(first)
        first.toggle(mary)
        await world.server.holdPosts()
        let press = Task { await world.pressLater(first) }
        #expect(await until { await world.keys.count == 2 })
        await world.go("other")
        await world.server.releasePosts()
        _ = await press.value
        // The sheet goes a moment after its workspace, and has shown nothing.
        first.close()
        await world.go("team")

        let second = try await world.sheet()
        #expect(second.notices == [.earlierExists])
        second.close()
        let third = try await world.sheet([grace, linus])
        #expect(third.notices == [])
    }

    /// It was on screen from the start there, so a press in it is meant.
    @Test func aSheetOpenedLaterIsNotHeldBack() async throws {
        let world = OnceWorld()
        let first = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(first)
        first.toggle(mary)
        await world.pressLater(first)
        first.close()
        #expect(await world.press(try await world.sheet([grace, linus, mary])))
        #expect(await world.made.count == 2)
    }

    /// A tap on a sheet that is going, before it has gone.
    @Test func aSheetThatMadeItsGroupMakesNoOther() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        #expect(await sheet.submit(opening: world.navigation))
        #expect(!sheet.canSubmit)
        #expect(sheet.notices == [])
        world.clock.advance(by: .seconds(1))
        #expect(await sheet.submit(opening: world.navigation) == false)
        #expect(await world.keys.count == 1)
    }

    @Test func theSecondWindowSendsNoSecondRequest() async throws {
        let world = OnceWorld()
        let first = try await world.sheet([grace, linus])
        let second = try await world.sheet([grace, linus])
        await world.server.holdPosts()
        let press = Task { await world.press(first) }
        await world.server.arrived.untilRaised()
        #expect(second.isCreating && !second.canSubmit)
        #expect(await world.press(second) == false)
        await world.server.releasePosts()
        #expect(await press.value)

        // Its button is free again, and means another thing.
        #expect(second.notices == [.createdElsewhere])
        #expect(second.earlierGroupID == (await world.made).first)
        #expect(await world.press(second) == false)
        #expect(await world.keys.count == 1)
        // Other people were not made.
        second.toggle(mary)
        #expect(second.notices == [])
        second.toggle(mary)
        #expect(await world.pressLater(second))
        #expect(await world.made.count == 2)
    }

    /// Left before the other window's reader pressed "Open".
    @Test func aGroupOfTheOtherWindowCanBeGoneToo() async throws {
        let world = OnceWorld()
        let first = try await world.sheet([grace, linus])
        let second = try await world.sheet([grace, linus])
        await world.press(first)
        await world.server.leave(try #require(await world.made.first))
        world.navigation.channelID = nil
        await world.directory.load(workspace: "team")
        await second.openEarlier(in: world.navigation)
        #expect(second.notices == [.earlierLeft])
        #expect(world.navigation.channelID == nil)
    }

    @Test func theSecondWindowMayMakeAnotherGroupAtOnce() async throws {
        let world = OnceWorld()
        let first = try await world.sheet([grace, linus])
        let second = try await world.sheet([grace, mary])
        #expect(await world.press(first))
        #expect(await world.press(second))
        #expect(await world.server.groups.map(\.people) == [[grace, linus], [grace, mary]])
    }

    /// The windows share the doubt and its key.
    @Test func theSecondWindowRepeatsTheFirstOnesRequest() async throws {
        let world = OnceWorld()
        let first = try await world.sheet([grace, linus])
        let second = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(first)
        #expect(second.notices == [.mayHaveBeenCreated])
        #expect(await world.pressLater(second))
        #expect(await world.made.count == 1)
    }

    /// A sheet that says a group exists which no list names. The people of the group are known from the choice.
    private func unlisted(_ world: OnceWorld) async throws -> (sheet: NewConversation, id: String) {
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.late)
        await world.press(sheet)
        await world.server.deliverLate()
        let id = try #require(await world.made.first)
        await world.server.hideFromLists(id)
        sheet.toggle(mary)
        await world.pressLater(sheet)
        #expect(sheet.notices == [.earlierExists])
        #expect(sheet.earlierNames == "Grace, Linus")
        #expect(world.directory.conversation(for: id) == nil)
        return (sheet, id)
    }

    /// Asked for before the workspace was refused, or refused with it: the answer says nothing of the group, the button and
    /// the ticks stay, and the next press asks anew (UL-1099).
    @Test(arguments: [(200, nil), (404, "channel.not_found"), (404, "workspace.not_found")] as [(Int, String?)])
    func aLookupOfBeforeARefusalSaysNothing(status: Int, code: String?) async throws {
        let world = OnceWorld()
        let (sheet, id) = try await unlisted(world)
        let picked = sheet.picked
        let gate = await world.server.holdChannel()
        if status != 200 { await world.server.answerChannel(status, code: code) }
        let press = Task { await sheet.openEarlier(in: world.navigation) }
        await gate.arrived.untilRaised()
        world.directory.workspaceRefused(to: try #require(world.directory.requestTicket()), askedAt: SavedOrder.next())
        await gate.release.raise()
        await press.value
        #expect(world.navigation.channelID == nil && world.directory.conversation(for: id) == nil)
        #expect(sheet.earlierGroupID == id && sheet.picked == picked)
    }

    /// The same while the closed channel is opened again, after the group's own answer (UL-1099).
    @Test func aRefusalWhileTheGroupIsReopenedOpensNothing() async throws {
        let world = OnceWorld()
        let (sheet, id) = try await unlisted(world)
        let picked = sheet.picked
        world.directory.noteRefused(id, askedAt: SavedOrder.next())
        #expect(world.directory.isClosed(id))
        let gate = await world.server.holdLists()
        let press = Task { await sheet.openEarlier(in: world.navigation) }
        await gate.arrived.untilRaised()
        world.directory.workspaceRefused(to: try #require(world.directory.requestTicket()), askedAt: SavedOrder.next())
        await gate.release.raise()
        await press.value
        #expect(world.navigation.channelID == nil && world.directory.conversation(for: id) == nil)
        #expect(sheet.earlierGroupID == id && sheet.picked == picked)
    }

    /// The workspace is refused to the lookup itself.
    @Test func aLookupTellsThatTheWorkspaceIsRefused() async throws {
        let world = OnceWorld()
        let (sheet, id) = try await unlisted(world)
        await world.server.answerChannel(404, code: "workspace.not_found")
        await sheet.openEarlier(in: world.navigation)
        #expect(world.directory.isRefused && sheet.earlierGroupID == id && !sheet.picked.isEmpty)
    }

    /// A list can lack a group that exists: the group itself is asked, and opens with its people.
    @Test func aGroupNoListNamesIsOpenedAllTheSame() async throws {
        let world = OnceWorld()
        let (sheet, id) = try await unlisted(world)
        var closings = 0
        await sheet.openEarlier(in: world.navigation) { closings += 1 }
        #expect(world.navigation.channelID == id)
        #expect(closings == 1)
        #expect(world.directory.conversation(for: id)?.people == ["Grace", "Linus"])
        #expect(world.directory.conversation(for: id)?.isGroup == true)
        #expect(await world.server.channelReads == 1)
    }

    /// A listed group that is not closed here opens without a question.
    @Test func aListedGroupOpensAtOnce() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(sheet)
        sheet.toggle(mary)
        await world.pressLater(sheet)
        let id = try #require(sheet.earlierGroupID)
        #expect(world.directory.conversation(for: id) != nil)
        await sheet.openEarlier(in: world.navigation)
        #expect(world.navigation.channelID == id)
        #expect(await world.server.channelReads == 0)
    }

    /// As in the lists: who left the workspace is named, and nobody can mention them.
    @Test func whoIsInTheGroupIsAsTheServerSays() async throws {
        let world = OnceWorld()
        let (sheet, id) = try await unlisted(world)
        await world.server.deactivate(linus)
        await sheet.openEarlier(in: world.navigation)
        #expect(world.directory.conversation(for: id)?.people == ["Grace", "Linus"])
        #expect(world.directory.conversation(for: id)?.active == true)
        #expect(world.directory.feed(for: id, authorID: me)?.mentionCandidates.map(\.userId) == [grace])
    }

    @Test(arguments: [(404, "channel.not_found"), (403, "channel.forbidden")])
    func onlyARefusalOfTheGroupItselfSaysItIsGone(status: Int, code: String) async throws {
        let world = OnceWorld()
        let (sheet, _) = try await unlisted(world)
        await world.server.answerChannel(status, code: code)
        await sheet.openEarlier(in: world.navigation)
        #expect(sheet.notices == [.earlierLeft])
        #expect(sheet.earlierGroupID == nil)
        #expect(world.navigation.channelID == nil)
    }

    @Test(arguments: [408, 429, 500, 599, 598])
    func anyOtherFailureKeepsTheGroup(status: Int) async throws {
        let world = OnceWorld()
        let (sheet, id) = try await unlisted(world)
        await world.server.answerChannel(status)
        await sheet.openEarlier(in: world.navigation)
        #expect(sheet.notices == [.earlierExists, status > 500 ? .offline : .unavailable])
        #expect(sheet.earlierGroupID == id)
        #expect(world.navigation.channelID == nil)
        #expect(!sheet.submitting)
        #expect(await world.server.channelReads == 1)
    }

    /// `channel:removed` was heard, and the row is still there: the lists were not read since, or failed.
    @Test(arguments: [true, false])
    func aRemovedGroupIsNotOpenedFromItsOldRow(isGone: Bool) async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(sheet)
        sheet.toggle(mary)
        await world.pressLater(sheet)
        let id = try #require(sheet.earlierGroupID)
        if isGone { await world.server.leave(id) }
        world.directory.forget(channels: [id])
        #expect(world.directory.conversation(for: id) != nil)
        await sheet.openEarlier(in: world.navigation)
        // Or the reader is back already.
        #expect(world.navigation.channelID == (isGone ? nil : id))
        #expect(world.directory.hidesName(id) == isGone)
        if isGone { #expect(sheet.notices == [.earlierLeft]) }
    }

    /// The answer is older than the removal, or says nothing.
    @Test(arguments: [200, 500])
    func aRemovalDuringTheReadWins(status: Int) async throws {
        let world = OnceWorld()
        let (sheet, id) = try await unlisted(world)
        if status != 200 { await world.server.answerChannel(status) }
        let read = await world.server.holdChannel()
        let open = Task { await sheet.openEarlier(in: world.navigation) }
        await read.arrived.untilRaised()
        world.directory.forget(channels: [id])
        await read.release.raise()
        await open.value
        #expect(sheet.notices == [.earlierLeft])
        #expect(world.navigation.channelID == nil)
    }

    /// A failure that comes with the sheet's workspace gone is nobody's news.
    @Test func aLateFailureOfTheReadSaysNothing() async throws {
        let world = OnceWorld()
        let (sheet, _) = try await unlisted(world)
        await world.server.answerChannel(500)
        let read = await world.server.holdChannel()
        let open = Task { await sheet.openEarlier(in: world.navigation) }
        await read.arrived.untilRaised()
        world.screen.slug = "other"
        await read.release.raise()
        await open.value
        #expect(sheet.notices == [.earlierExists])
    }

    /// Which of two choices exists is known from the list only, and a closed group shows nothing of it.
    @Test func aRemovedGroupNamesNobody() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost(), .late)
        await world.press(sheet)
        sheet.toggle(linus)
        sheet.toggle(mary)
        await world.pressLater(sheet)
        sheet.toggle(linus)
        await world.pressLater(sheet)
        let id = try #require(sheet.earlierGroupID)
        #expect(sheet.earlierNames == "Grace, Linus")
        world.directory.forget(channels: [id])
        #expect(sheet.earlierNames == nil)
    }

    /// The refusal is older than the reader's return.
    @Test func aRefusalFromBeforeAReturnDecidesNothing() async throws {
        let world = OnceWorld()
        let (sheet, id) = try await unlisted(world)
        await world.server.answerChannel(404, code: "channel.not_found")
        let read = await world.server.holdChannel()
        let open = Task { await sheet.openEarlier(in: world.navigation) }
        await read.arrived.untilRaised()
        world.directory.noteSeen([id])
        await read.release.raise()
        await open.value
        #expect(sheet.notices == [.earlierExists])
        #expect(sheet.earlierGroupID == id)
        #expect(world.navigation.channelID == nil)
    }

    /// The group is refused to the sheet, whether that is still there or not: its feed hears it.
    @Test(arguments: [false, true]) func aRefusalOfTheGroupReachesItsFeed(isGone: Bool) async throws {
        let world = OnceWorld()
        let (sheet, id) = try await unlisted(world)
        await world.server.openMessages()
        await world.server.answerChannel(404, code: "channel.not_found")
        let read = await world.server.holdChannel()
        let open = Task { await sheet.openEarlier(in: world.navigation) }
        await read.arrived.untilRaised()
        let next = try #require(world.directory.feed(for: id, authorID: me))
        let closings = next.closings
        if isGone { world.screen.slug = "other" }
        await read.release.raise()
        await open.value
        #expect(next.closings == closings + 1)
    }

    /// A feed the server refused before is asked again: the group answers now.
    @Test func aGroupWithARefusedFeedIsAskedFirst() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(sheet)
        sheet.toggle(mary)
        await world.pressLater(sheet)
        let id = try #require(sheet.earlierGroupID)
        let feed = try #require(world.directory.feed(for: id, authorID: me))
        // This server has no messages yet: a refusal.
        await feed.retryOpen()
        #expect(world.directory.isClosed(id))
        // The names are the person's own choice, not what the closed group shows.
        #expect(sheet.earlierNames == "Grace, Linus")
        await world.server.openMessages()
        await sheet.openEarlier(in: world.navigation)
        #expect(await world.server.channelReads == 1)
        #expect(world.navigation.channelID == id)
        #expect(!world.directory.isClosed(id))
    }

    /// A tap on "Create group" while the sheet is going.
    @Test func aSheetThatOpensTheFoundGroupMakesNoOther() async throws {
        let world = OnceWorld()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(sheet)
        sheet.toggle(mary)
        await world.pressLater(sheet)
        var couldSubmit: Bool?
        await sheet.openEarlier(in: world.navigation) { couldSubmit = sheet.canSubmit }
        #expect(world.navigation.channelID == (await world.made).first)
        #expect(couldSubmit == false)
        #expect(!sheet.canSubmit)
        #expect(await sheet.submit(opening: world.navigation) == false)
        #expect(await world.keys.count == 2)
    }

    private enum Overtaken: CaseIterable { case closed, otherWorkspace, signedOut, wentElsewhere, notifications }

    @Test(arguments: Overtaken.allCases)
    private func anOpenOvertakenOpensNothing(by: Overtaken) async throws {
        let world = OnceWorld()
        let (sheet, _) = try await unlisted(world)
        var closings = 0
        let read = await world.server.holdChannel()
        let open = Task { await sheet.openEarlier(in: world.navigation) { closings += 1 } }
        await read.arrived.untilRaised()
        #expect(sheet.submitting && !sheet.canSubmit)
        #expect(await world.press(sheet) == false)
        switch by {
        case .closed: sheet.close()
        case .otherWorkspace: world.screen.slug = "other"
        case .signedOut: world.signOut()
        case .wentElsewhere: world.navigation.section = .tasks
        case .notifications: world.navigation.showsNotifications = true
        }
        await read.release.raise()
        await open.value
        #expect(world.navigation.channelID == nil)
        #expect(closings == 0)
        #expect(await world.keys.count == 2)
    }

    @Test func aDirectMessageTakesNoKey() async throws {
        let world = OnceWorld()
        let first = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(first)
        first.close()
        let direct = try await world.sheet([grace])
        #expect(direct.notices == [])
        #expect(await world.press(direct))
        #expect(await world.keys.count == 1)
        // Nor does it end the doubt.
        #expect(try await world.sheet([grace, linus]).notices == [.mayHaveBeenCreated])
    }

    /// An api from before UL-1038: as it was, and the words say nothing that is untrue there.
    @Test func anOlderServerIgnoresTheKey() async throws {
        let world = OnceWorld()
        await world.server.ignoreKeys()
        let sheet = try await world.sheet([grace, linus])
        await world.server.next(.answerLost())
        await world.press(sheet)
        #expect(sheet.notices == [.mayHaveBeenCreated])
        #expect(await world.pressLater(sheet))
        #expect(await world.made.count == 2)
        #expect(world.navigation.channelID == (await world.made).last)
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

    /// What must be true of the attempt of one sign-in and workspace, kept apart from the code.
    private struct Expected {
        var key: String?
        var isInDoubt = false
        var isSending = false
    }

    private struct Out {
        let index: Int
        let place: String
        let sheet: NewConversation
        let task: Task<Bool, Never>
        let step: Int
    }

    /// Two windows, two workspaces, sign-ins, lost, late and refused answers in any order. A press sends at most
    /// one request; the key changes only when nothing under it is in doubt; no group exists that the reader was
    /// not told of, unless the key that finds it is kept.
    @Test(arguments: 0..<60)
    func anyOrderMakesNoGroupBehindTheReadersBack(seed: Int) async throws {
        var random = Seeded(state: UInt64(seed) &* 7919 &+ 1)
        let world = OnceWorld()
        await world.server.holdPosts()
        var signIn = 0
        var sheets: [NewConversation?] = [nil, nil]
        var expected: [String: Expected] = [:]
        var outs: [Out] = []
        var told: Set<String> = []
        var seenKeys: Set<String> = []
        var place: String { "\(signIn)/\(world.screen.slug)" }

        func closeSheets() {
            for sheet in sheets { sheet?.close() }
            sheets = [nil, nil]
        }
        func answer(_ out: Out) async {
            outs.removeAll { $0.index == out.index }
            let fate = [
                Fate.answered, .answered, .answerLost(), .answerLost(status: 502), .late, .refused(400), .refused(404),
                .neverLeft, .unreadable,
            ].randomElement(using: &random)!
            let isLive = out.place == place && sheets.contains { $0 === out.sheet }
            let post = await world.server.posts[out.index]
            let before = await world.server.groups
            await world.server.release(post: out.index, as: fate)
            _ = await out.task.value
            var state = expected[out.place] ?? Expected()
            state.isSending = false
            let earlier = before.first { $0.author == post.author && $0.key == post.key }
            switch fate {
            case .answered:
                if let earlier, earlier.people != post.people || earlier.isLeft {
                    // Told now, or by the next sheet.
                    told.insert(earlier.id)
                    state.isInDoubt = false
                    if isLive { #expect(out.sheet.notices.first == (earlier.isLeft ? .earlierLeft : .earlierExists)) }
                } else if isLive {
                    let id = await world.server.groups.first { $0.author == post.author && $0.key == post.key }!.id
                    told.insert(id)
                    state.isInDoubt = false
                    sheets = sheets.map { $0 === out.sheet ? nil : $0 }
                    #expect(world.navigation.channelID == id)
                } else {
                    state.isInDoubt = true
                }
            case .refused, .neverLeft: break
            case .answerLost, .late, .unreadable: state.isInDoubt = true
            }
            expected[out.place] = state
        }

        for step in 0..<70 {
            // Before the 30 seconds are over: that end has its own test.
            if let old = outs.first(where: { step - $0.step > 20 }) { await answer(old) }
            let window = Int.random(in: 0...1, using: &random)
            switch Int.random(in: 0..<20, using: &random) {
            case 0..<3:
                sheets[window]?.close()
                sheets[window] = try await world.sheet([[grace, linus], [grace, mary], [grace, linus, mary]].randomElement(using: &random)!)
            case 3..<5: sheets[window]?.toggle([grace, linus, mary].randomElement(using: &random)!)
            case 5..<11:
                guard let sheet = sheets[window], sheet.isGroup else { continue }
                world.clock.advance(by: .seconds(1))
                let state = expected[place] ?? Expected()
                let count = await world.keys.count
                let presses = [Task { await world.press(sheet) }, Task { await world.press(sheet) }]
                if state.isSending {
                    for press in presses { #expect(await press.value == false) }
                    #expect(await world.keys.count == count)
                    continue
                }
                #expect(await until { await world.keys.count > count })
                #expect(await presses[1].value == false)
                #expect(await world.keys.count == count + 1)
                let key = try #require(await world.keys[count])
                if state.isInDoubt { #expect(key == state.key) } else { #expect(!seenKeys.contains(key)) }
                seenKeys.insert(key)
                expected[place] = Expected(key: key, isInDoubt: state.isInDoubt, isSending: true)
                outs.append(Out(index: count, place: place, sheet: sheet, task: presses[0], step: step))
            case 11..<16:
                if let out = outs.randomElement(using: &random) { await answer(out) }
            case 16: await world.server.deliverLate()
            case 17:
                await world.go(world.screen.slug == "team" ? "other" : "team")
                closeSheets()
            case 18:
                if let id = await world.made.randomElement(using: &random) { await world.server.leave(id) }
            default:
                guard Int.random(in: 0..<3, using: &random) == 0 else { continue }
                closeSheets()
                signIn += 1
                await world.signIn("u\(signIn)")
            }
        }
        while let out = outs.first { await answer(out) }
        await world.server.deliverLate()
        for group in await world.server.groups where group.author == "Bearer u\(signIn)" || signIn == 0 {
            let state = expected["\(signIn)/\(group.slug)"]
            #expect(told.contains(group.id) || (state?.isInDoubt == true && state?.key == group.key))
        }
        // And the key does find it.
        await world.server.releasePosts()
        closeSheets()
        if expected[place]?.isInDoubt == true {
            let count = await world.keys.count
            await world.pressLater(try await world.sheet([grace, linus]))
            #expect(await world.keys[count] == expected[place]?.key)
        }
    }
}

@MainActor
struct CreateAttemptTests {
    private let now = ContinuousClock.now

    /// Until the reader knows, or a form shows the content again; not after `clear`.
    @Test func aKeyIsOpenUntilTheReaderIsTold() throws {
        let attempt = CreateAttempt<String>()
        let form = attempt.open()
        let first = try #require(attempt.begin("a", in: form, now: now))
        #expect(attempt.isOpen(first.key))
        attempt.failed(.refused, first, isShown: true, now: now)
        #expect(!attempt.isOpen(first.key))
        let second = try #require(attempt.begin("a", in: form, now: now))
        attempt.failed(.refused, second, isShown: false, now: now)
        #expect(attempt.isOpen(second.key) && !attempt.isOpen(first.key))
        attempt.isShownAgain(second.key)
        #expect(!attempt.isOpen(second.key))
        let third = try #require(attempt.begin("a", in: form, now: now))
        attempt.failed(.refused, third, isShown: false, now: now)
        attempt.clear()
        #expect(!attempt.isOpen(third.key))
    }

    @Test func aLateAnswerAfterClearChangesNothing() throws {
        let attempt = CreateAttempt<String>()
        let form = attempt.open()
        let old = try #require(attempt.begin("a", in: form, now: now))
        attempt.clear()
        #expect(!attempt.isSending)
        let new = try #require(attempt.begin("a", in: form, now: now))
        #expect(new.key != old.key)
        attempt.failed(.lost, old, isShown: true, now: now)
        #expect(attempt.isSending)
        attempt.failed(.refused, new, isShown: true, now: now)
        #expect(attempt.unanswered == [])
    }

    @Test func clearForgetsTheKeyAndWhatExists() throws {
        let attempt = CreateAttempt<String>()
        let form = attempt.open()
        let first = try #require(attempt.begin("a", in: form, now: now))
        attempt.failed(.lost, first, isShown: true, now: now)
        attempt.clear()
        #expect(attempt.unanswered == [])
        let second = try #require(attempt.begin("a", in: form, now: now))
        #expect(second.key != first.key)
        attempt.failed(.keyUsed("x"), second, isShown: true, now: now)
        attempt.clear()
        #expect(attempt.earlier(in: form, holding: "a") == nil)
    }

    /// Closed in one window, it is still said in another that showed it, and not in a new one.
    @Test func whatOneFormToldStaysInTheOthers() throws {
        let attempt = CreateAttempt<String>()
        let (one, two) = (attempt.open(), attempt.open())
        let sending = try #require(attempt.begin("a", in: one, now: now))
        attempt.failed(.keyUsed(nil), sending, isShown: true, now: now)
        attempt.close(one)
        #expect(attempt.earlier(in: two, holding: "b") != nil)
        #expect(attempt.earlier(in: attempt.open(), holding: "a") == nil)
    }

    /// Whatever the forms do about their buttons.
    @Test func aSecondPressSendsNothingWhileOneIsOut() throws {
        let attempt = CreateAttempt<String>()
        let (one, two) = (attempt.open(), attempt.open())
        #expect(attempt.begin("a", in: one, now: now) != nil)
        #expect(attempt.begin("a", in: one, now: now) == nil)
        #expect(attempt.begin("b", in: two, now: now) == nil)
    }

    /// Only a form that was on screen when the button changed its meaning ignores a press.
    @Test func aFormOpenedAfterTheAnswerIsNotHeldBack() throws {
        let attempt = CreateAttempt<String>()
        let one = attempt.open()
        let sending = try #require(attempt.begin("a", in: one, now: now))
        attempt.failed(.keyUsed("x"), sending, isShown: false, now: now)
        let two = attempt.open()
        #expect(attempt.earlier(in: two, holding: "a")?.id == "x")
        #expect(attempt.begin("a", in: one, now: now) == nil)
        #expect(attempt.begin("a", in: two, now: now) != nil)
    }

    /// What is said is about the last press.
    @Test func aNewPressEndsWhatWasSaidOfTheEarlierThing() throws {
        let attempt = CreateAttempt<String>()
        let form = attempt.open()
        let first = try #require(attempt.begin("a", in: form, now: now))
        attempt.failed(.keyUsed("x"), first, isShown: true, now: now)
        let second = try #require(attempt.begin("a", in: form, now: now + .seconds(1)))
        attempt.failed(.lost, second, isShown: true, now: now + .seconds(1))
        #expect(attempt.earlier(in: form, holding: "a") == nil)
        #expect(attempt.unanswered == ["a"])
    }

    /// With several tries in doubt nobody knows which one exists.
    @Test func whatTheEarlierThingIsMadeOfIsSaidOnlyWhenKnown() throws {
        for others in [["a"], ["a", "a"], ["a", "b"]] {
            let attempt = CreateAttempt<String>()
            let form = attempt.open()
            for content in others {
                let sending = try #require(attempt.begin(content, in: form, now: now))
                attempt.failed(.lost, sending, isShown: true, now: now)
            }
            let last = try #require(attempt.begin("c", in: form, now: now))
            attempt.failed(.keyUsed("x"), last, isShown: true, now: now)
            #expect(attempt.earlier(in: form, holding: "c")?.content == (Set(others).count == 1 ? "a" : nil))
        }
    }
}
