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
private let oldGroup = "0190f5c4-0000-7000-8000-0000000000e1"
private let newGroup = "0190f5c4-0000-7000-8000-0000000000e2"
private let oldDoubt = "0190f5c4-0000-7000-8000-0000000000e3"
private let newDirect = "0190f5c4-0000-7000-8000-0000000000d2"
private let directPath = "/api/workspaces/team/direct-messages"
private let groupsPath = "/api/workspaces/team/group-conversations"
private let projectsPath = "/api/workspaces/team/projects"
private let membersPath = "/api/workspaces/team/members"
private let refreshPath = "/api/auth/refresh"
private let leavePath = "/api/workspaces/team/channels/\(oldGroup)/leave"
private let detailPath = "/api/workspaces/team/channels/\(oldGroup)"
private let messagesPath = "/api/channels/\(oldGroup)/messages"
private let sentMessage = "0190f5c4-0000-7000-9000-000000000001"
private let savedPath = "/api/workspaces/team/saved-messages"

/// The status that makes the transport throw: the answer never comes.
private let timeout = 0
/// The request cannot leave the device.
private let offline = -1

private func person(_ id: String, _ name: String) -> String {
    #"{"userId":"\#(id)","name":"\#(name)","role":"MEMBER"}"#
}

private let everyone = "[\(person(me.uppercased(), "Ada")),\(person(linus, "Linus")),\(person(grace, "Grace"))]"

private func group(_ id: String) -> String {
    #"{"channelId":"\#(id)","participants":[{"userId":"\#(grace)","name":"Grace","active":true}],"lastReadSeq":"0","unreadCount":0,"mentionCount":0}"#
}

private func opened(_ id: String) -> String { #"{"channelId":"\#(id)"}"# }

private let notFound = (404, #"{"statusCode":404,"code":"channel.not_found","message":"No"}"#)

private func refusal(_ status: Int) -> (Int, String) { (status, #"{"statusCode":\#(status),"message":"No"}"#) }

/// What the server says next; a held request waits until the test lets it go.
private actor GroupServer {
    var members = everyone
    var groups = "[\(group(oldGroup))]"
    var directs = "[]"
    var groupsStatus = 200
    var projectsStatus = 200
    var membersStatus = 200
    var createGroup = (201, opened(newGroup))
    var openDirect = (200, opened(newDirect))
    var leave = (204, "")
    /// Whether a message sent to the group is taken.
    var stores = false
    var detail = (
        200,
        GroupServer.present
    )
    static let present =
        #"{"id":"\#(oldGroup)","name":"","description":"","type":"GROUP","archivedAt":null,"canManageChannel":false,"groupParticipants":[{"userId":"\#(grace)","name":"Grace","active":true},{"userId":"\#(linus)","name":"Linus","active":false}]}"#
    private var held: [String: (arrived: Flag, release: Flag)] = [:]

    func update(_ change: @Sendable (isolated GroupServer) -> Void) { change(self) }

    /// Holds the next request named [key].
    func hold(_ key: String) -> (arrived: Flag, release: Flag) {
        let gate = (arrived: Flag(), release: Flag())
        held[key] = gate
        return gate
    }

    func answer(_ path: String, _ body: String) async -> (Int, String) {
        let key: String
        if path == leavePath {
            key = "leave"
        } else if path == directPath, !body.isEmpty {
            key = "openDirect"
        } else if path == groupsPath, !body.isEmpty {
            key = "createGroup"
        } else {
            key = path
        }
        // Read before the wait: a held answer says what was true when it was asked.
        let answer: (Int, String)
        if path.hasPrefix(savedPath) {
            return (200, #"{"items":[\#(itemJSON(1, channel: oldGroup, type: "GROUP", name: nil))],"nextCursor":null}"#)
        }
        switch key {
        case "leave": answer = leave
        case "openDirect": answer = openDirect
        case "createGroup": answer = createGroup
        case membersPath: answer = (membersStatus, members)
        case detailPath: answer = detail
        case refreshPath: answer = (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
        case groupsPath, "/api/workspaces/other/group-conversations": answer = (groupsStatus, groups)
        case directPath: answer = (200, directs)
        case projectsPath: answer = (projectsStatus, "[]")
        case "/api/workspaces/other/direct-messages", "/api/workspaces/other/projects": answer = (200, "[]")
        case _ where path.hasPrefix("/api/workspaces/team/search/messages"):
            answer = (
                200,
                #"{"items":[{"id":"\#(sentMessage)","seq":"1","text":"sent","fragments":[{"text":"sent","match":true}],"createdAt":"2026-12-10T10:00:00.000Z","editedAt":null,"channel":{"id":"\#(oldGroup)","name":null,"type":"GROUP","projectKey":null},"author":{"id":"\#(me)","name":"Ada"}}],"nextCursor":null,"approximate":false}"#
            )
        case _ where path.hasPrefix(messagesPath) && body.isEmpty:
            answer = (
                200,
                #"{"messages":[{"id":"\#(sentMessage)","seq":"1","channelId":"\#(oldGroup)","authorId":"\#(me)","clientMsgId":"\#(sentMessage)","body":"sent","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}],"hasMore":false}"#
            )
        case messagesPath:
            let key = body.firstMatch(of: /"clientMsgId":"([^"]+)"/).map { String($0.1) } ?? ""
            answer = stores
                ? (
                    201,
                    #"{"id":"0190f5c4-0000-7000-9000-000000000002","seq":"2","channelId":"\#(oldGroup)","authorId":"\#(me)","clientMsgId":"\#(key)","body":"stored","createdAt":"2026-12-10T10:00:01.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}"#
                ) : refusal(404)
        default: answer = refusal(404)
        }
        if let gate = held.removeValue(forKey: key) {
            await gate.arrived.raise()
            await gate.release.untilRaised()
        }
        return answer
    }
}

private struct FaultyTransport: ClientTransport {
    let base: ScriptedTransport

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        // As URLSession: nothing goes out for a task that was cancelled.
        try Task.checkCancellation()
        let (response, answer) = try await base.send(request, body: body, baseURL: baseURL, operationID: operationID)
        switch response.status.code {
        case 599: throw URLError(.timedOut)
        case 598: throw URLError(.notConnectedToInternet)
        default: return (response, answer)
        }
    }
}

private final class ShownScreen {
    var slug: String? = "team"
    var userID: String? = me
}

@MainActor
private struct GroupWorld {
    let server = GroupServer()
    let transport: ScriptedTransport
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let directory: ChannelDirectory
    let outbox: Outbox
    let navigation = AppNavigation()
    let screen = ShownScreen()
    /// Of the sheet's requests only.
    let clock = ManualClock()

    init() {
        let server = server
        transport = ScriptedTransport { path, _, body in
            let (status, answer) = await server.answer(path, body)
            return (status == timeout ? 599 : status == offline ? 598 : status, answer)
        }
        let session: SessionClient = client(FaultyTransport(base: transport), tokens)
        let outbox = Outbox(client: session.current, accountID: me, clock: ManualClock())
        self.outbox = outbox
        directory = ChannelDirectory(client: session, outbox: { outbox }, clock: ManualClock())
        navigation.canCompose = true
    }

    func load() async { await directory.load(workspace: "team") }

    func newConversation() throws -> NewConversation {
        let screen = screen
        return try #require(
            NewConversation(
                directory: directory, currentSlug: { screen.slug }, currentUserID: { screen.userID }, clock: clock))
    }

    /// A new sheet of the lists as they are, with [picked] ticked.
    func choosing(_ picked: [String]) throws -> NewConversation {
        let model = try newConversation()
        for id in picked { model.toggle(id) }
        return model
    }

    /// A sheet with its people read and [picked] ticked.
    func sheet(_ picked: [String]) async throws -> NewConversation {
        await load()
        let model = try newConversation()
        await model.load()
        for id in picked { model.toggle(id) }
        return model
    }

    func about() async throws -> GroupAbout {
        await load()
        navigation.open(channel: oldGroup)
        return try #require(GroupAbout(directory: directory, channelID: oldGroup))
    }

    /// Requests with a body to [path]: the POSTs that carry one.
    func posts(_ path: String) async -> [ScriptedTransport.Sent] {
        await transport.sent.filter { $0.path == path && !$0.body.isEmpty }
    }

    func listReads(_ path: String = groupsPath) async -> Int {
        await transport.sent.filter { $0.path == path && $0.body.isEmpty }.count
    }

    var rows: [String] { directory.conversations.map(\.id) }
}

/// What can happen while a request is out.
private enum GroupInterruption: CaseIterable {
    case sheetClosed, otherWorkspaceChosen, otherWorkspaceListed, thereAndBack, signedOut, anotherSignIn, sessionEnded

    static let signIns: [GroupInterruption] = [.signedOut, .anotherSignIn, .sessionEnded]

    @MainActor func happen(_ world: GroupWorld, _ model: NewConversation?) async {
        switch self {
        case .sheetClosed: model?.close()
        // The choice changes before the lists do.
        case .otherWorkspaceChosen: world.screen.slug = "other"
        case .otherWorkspaceListed:
            world.screen.slug = "other"
            await world.directory.load(workspace: "other")
        // The same slug again, but not the lists the sheet was opened over.
        case .thereAndBack:
            await world.directory.load(workspace: "other")
            await world.directory.load(workspace: "team")
        case .signedOut:
            world.tokens.save(nil)
            world.directory.reset()
        // Before the screens have reacted.
        case .anotherSignIn: world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "b2"))
        case .sessionEnded: world.tokens.save(nil)
        }
    }
}

@MainActor
struct NewConversationTests {
    @Test func theListLeavesOutTheReaderAndIsSorted() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([])
        #expect(model.people?.map(\.name) == ["Grace", "Linus"])
    }

    @Test func aSearchNarrowsTheRowsAndKeepsWhatItHides() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace])
        model.query = " lin "
        #expect(model.shown.map(\.name) == ["Linus"])
        model.toggle(linus)
        #expect(model.picked == [grace, linus])
        #expect(model.isGroup)
    }

    @Test(arguments: [0, 1, 2, 49, 50])
    func theCountPicksWhatTheButtonDoes(count: Int) async throws {
        let world = GroupWorld()
        let ids = (0..<51).map { String(format: "00000000-0000-4000-8000-%012d", $0 + 100) }
        await world.server.update { $0.members = "[\(ids.map { person($0, "P\($0)") }.joined(separator: ","))]" }
        let model = try await world.sheet(Array(ids.prefix(count)))
        #expect(model.canSubmit == (1...49).contains(count))
        #expect(model.isGroup == (count > 1))

        _ = await model.submit(opening: world.navigation)
        #expect(await world.posts(directPath).count == (count == 1 ? 1 : 0))
        #expect(await world.posts(groupsPath).count == ((2...49).contains(count) ? 1 : 0))
    }

    @Test func oneTickedTwiceIsNotPicked() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, grace])
        #expect(model.picked.isEmpty)
    }

    @Test func onePersonOpensTheDirectMessage() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace])
        let reads = await world.listReads()

        #expect(await model.submit(opening: world.navigation))
        #expect(world.navigation.channelID == newDirect)
        #expect(await world.posts(directPath).map(\.body) == [#"{"userId":"\#(grace)"}"#])
        #expect(await world.posts(groupsPath).isEmpty)
        #expect(await world.listReads() == reads + 1)
    }

    @Test func severalPeopleMakeAGroup() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([linus, grace])
        await world.server.update { $0.groups = "[\(group(oldGroup)),\(group(newGroup))]" }

        #expect(await model.submit(opening: world.navigation))
        #expect(world.navigation.channelID == newGroup)
        #expect(await world.posts(groupsPath).map(\.body) == [#"{"userIds":["\#(grace)","\#(linus)"]}"#])
        #expect(await world.posts(directPath).isEmpty)
        // The list's own row, not one made up here.
        #expect(world.directory.conversation(for: newGroup)?.people == ["Grace"])
    }

    @Test func aFailedReloadStillOpensTheConversationWithItsPeople() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([linus, grace])
        await world.server.update { $0.groupsStatus = 500 }

        #expect(await model.submit(opening: world.navigation))
        #expect(world.navigation.channelID == newGroup)
        #expect(world.directory.title(for: newGroup) == "Grace, Linus")
        #expect(world.directory.conversation(for: newGroup)?.isGroup == true)
        // The feed knows it is a conversation: it offers the group's people.
        let feed = try #require(world.directory.feed(for: newGroup, authorID: me))
        #expect(feed.offersHere)
        #expect(feed.mentionCandidates.map(\.userId).sorted() == [grace, linus])
    }

    @Test(arguments: [(timeout, ""), (500, ""), (201, "{}")])
    func anUnclearGroupAnswerSaysItMayExistAndAsksOnce(status: Int, body: String) async throws {
        let world = GroupWorld()
        let model = try await world.sheet([linus, grace])
        await world.server.update { $0.createGroup = (status, body) }
        let reads = await world.listReads()

        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .mayHaveBeenCreated)
        #expect(world.navigation.channelID == nil)
        #expect(await world.posts(groupsPath).count == 1)
        #expect(await world.listReads() == reads + 1)
    }

    @Test func aGroupRequestThatNeverLeftSaysNoConnection() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([linus, grace])
        await world.server.update { $0.createGroup = (offline, "") }
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .offline)
    }

    /// A proxy gave up waiting: the api may have made the group all the same.
    @Test(arguments: [408, 502, 504])
    func aProxysTimeOutIsNoRefusal(status: Int) async throws {
        let world = GroupWorld()
        let model = try await world.sheet([linus, grace])
        await world.server.update { $0.createGroup = refusal(status) }
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .mayHaveBeenCreated)
        #expect(await world.posts(groupsPath).count == 1)
    }

    @Test(arguments: [400, 403, 404])
    func aRefusalReadsThePeopleAgain(status: Int) async throws {
        for picked in [[grace, linus], [linus]] {
            let world = GroupWorld()
            let model = try await world.sheet(picked)
            await world.server.update { $0.createGroup = refusal(status) }
            await world.server.update { $0.openDirect = refusal(status) }
            await world.server.update { $0.members = "[\(person(me, "Ada")),\(person(grace, "Grace"))]" }

            #expect(await model.submit(opening: world.navigation) == false)
            #expect(model.failure == (picked.count > 1 ? .groupRefused : .forbidden))
            #expect(model.people?.map(\.id) == [grace])
            #expect(model.picked == (picked.count > 1 ? [grace] : []))
            #expect(world.navigation.channelID == nil)
        }
    }

    @Test func aDirectMessageWithoutAnAnswerIsNotCalledCreated() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace])
        await world.server.update { $0.openDirect = (timeout, "") }
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .offline)
    }

    @Test(arguments: GroupInterruption.allCases, [201, 200, timeout, 404])
    private func aLateAnswerOpensNothing(interruption: GroupInterruption, status: Int) async throws {
        let world = GroupWorld()
        let isGroup = status != 200
        let model = try await world.sheet(isGroup ? [grace, linus] : [grace])
        if status == timeout || status == 404 { await world.server.update { $0.createGroup = (status, "{}") } }
        let gate = await world.server.hold(isGroup ? "createGroup" : "openDirect")
        let submit = Task { await model.submit(opening: world.navigation) }
        await gate.arrived.untilRaised()
        await interruption.happen(world, model)
        let requests = await world.transport.sent.count
        let rows = world.rows
        await gate.release.raise()

        #expect(await submit.value == false)
        #expect(world.navigation.channelID == nil)
        let after = await world.transport.sent.dropFirst(requests).map(\.path)
        if interruption == .sheetClosed {
            // The list is still true: it is read, except after a refusal.
            #expect(after.contains(groupsPath) == (status != 404))
            #expect(!after.contains(membersPath))
        } else {
            #expect(after.isEmpty)
            #expect(world.rows == rows)
            #expect(model.failure == nil)
        }
    }

    @Test(arguments: GroupInterruption.allCases)
    private func theListReadAfterTheAnswerCanBeOvertakenToo(interruption: GroupInterruption) async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        let gate = await world.server.hold(groupsPath)
        let submit = Task { await model.submit(opening: world.navigation) }
        await gate.arrived.untilRaised()
        await interruption.happen(world, model)
        await gate.release.raise()

        // The sheet is gone by then anyway: the group still opens.
        let stillWanted = interruption == .sheetClosed
        #expect(await submit.value == stillWanted)
        #expect(world.navigation.channelID == (stillWanted ? newGroup : nil))
        #expect((world.directory.conversation(for: newGroup) != nil) == stillWanted)
    }

    @Test func aDirectMessagesSheetClosedDuringTheListReadOpensNothing() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace])
        let list = await world.server.hold(directPath)
        let submit = Task { await model.submit(opening: world.navigation) }
        await list.arrived.untilRaised()
        model.close()
        await list.release.raise()
        #expect(await submit.value == false)
        #expect(world.navigation.channelID == nil)
    }

    @Test func theSheetClosesAsSoonAsTheGroupExists() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        let list = await world.server.hold(groupsPath)
        var closings = 0
        let submit = Task {
            await model.submit(opening: world.navigation) {
                closings += 1
                // What the sheet does as it goes.
                model.close()
            }
        }
        await list.arrived.untilRaised()
        #expect(closings == 1)
        #expect(world.navigation.channelID == nil)
        await list.release.raise()
        #expect(await submit.value)
        #expect(world.navigation.channelID == newGroup)
        #expect(closings == 1)
    }

    @Test func aDirectMessageClosesTheSheetOnceItOpens() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace])
        var openedAtClosing: [String?] = []
        _ = await model.submit(opening: world.navigation) { openedAtClosing.append(world.navigation.channelID) }
        #expect(openedAtClosing == [newDirect])
    }

    private enum Move: CaseIterable {
        case anotherChat, thereAndBack, anotherSection, messageHere, sameChatAgain
    }

    @Test(arguments: Move.allCases)
    private func whoWentElsewhereIsNotPulledAway(move: Move) async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        world.navigation.open(channel: oldGroup)
        let list = await world.server.hold(groupsPath)
        let submit = Task { await model.submit(opening: world.navigation) }
        await list.arrived.untilRaised()
        switch move {
        case .anotherChat: world.navigation.open(channel: newDirect)
        case .thereAndBack:
            world.navigation.channelID = nil
            world.navigation.open(channel: oldGroup)
        case .messageHere: world.navigation.open(channel: oldGroup, message: "m1", seq: 1)
        case .sameChatAgain: world.navigation.open(channel: oldGroup)
        case .anotherSection: world.navigation.section = .profile
        }
        let place = (world.navigation.section, world.navigation.channelID)
        await list.release.raise()
        _ = await submit.value
        #expect(world.navigation.section == place.0)
        #expect(world.navigation.channelID == place.1)
    }

    @Test func aGroupRemovedBeforeItsAnswerIsNotOpened() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        let gate = await world.server.hold("createGroup")
        let submit = Task { await model.submit(opening: world.navigation) }
        await gate.arrived.untilRaised()
        world.directory.forget(channels: [newGroup])
        await gate.release.raise()

        // The sheet closes: there is nothing to do with it.
        #expect(await submit.value)
        #expect(world.navigation.channelID == nil)
        #expect(world.directory.conversation(for: newGroup) == nil)
    }

    private enum Before: CaseIterable { case missingFromAList, removed }

    /// The direct message was lost before the request: its answer says that it is open again.
    @Test(arguments: Before.allCases, [false, true])
    private func aLossBeforeTheRequestIsNoRemovalDuringIt(before: Before, listFails: Bool) async throws {
        let world = GroupWorld()
        let direct =
            #"[{"channelId":"\#(newDirect)","peer":{"userId":"\#(grace)","name":"Grace","active":true},"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
        await world.server.update { $0.directs = direct }
        await world.load()
        #expect(world.directory.conversation(for: newDirect) != nil)
        await world.server.update { $0.directs = "[]" }
        if before == .removed { world.directory.forget(channels: [newDirect]) }
        let model = try await world.sheet([grace])
        if listFails { await world.server.update { $0.groupsStatus = 500 } }

        var closings = 0
        #expect(await model.submit(opening: world.navigation) { closings += 1 })
        #expect(closings == 1)
        #expect(world.navigation.channelID == newDirect)
        #expect(world.directory.conversation(for: newDirect)?.people == ["Grace"])
        #expect(world.directory.feed(for: newDirect, authorID: me)?.canSend == true)
    }

    private func thereAndBack(_ world: GroupWorld, _ model: NewConversation) async {
        model.close()
        await GroupInterruption.thereAndBack.happen(world, nil)
    }

    /// The sheet goes with its workspace; the request does not.
    @Test(arguments: [201, 500, 400, offline])
    func aNewSheetKnowsOfTheGroupStillBeingCreated(status: Int) async throws {
        let world = GroupWorld()
        let first = try await world.sheet([grace, linus])
        await world.server.update { $0.createGroup = (status, status == 201 ? opened(newGroup) : "{}") }
        let gate = await world.server.hold("createGroup")
        let submit = Task { await first.submit(opening: world.navigation) }
        await gate.arrived.untilRaised()
        await thereAndBack(world, first)

        let second = try await world.sheet([grace, linus])
        #expect(second.isCreating)
        #expect(!second.canSubmit)
        #expect(second.canClose)
        #expect(await second.submit(opening: world.navigation) == false)
        #expect(await world.posts(groupsPath).count == 1)
        // One person is no second group.
        second.toggle(linus)
        #expect(second.canSubmit)
        second.toggle(linus)

        await gate.release.raise()
        _ = await submit.value
        #expect(second.canSubmit)
        // Made without a word to the reader counts as unclear.
        #expect(second.notices == (status == 201 || status == 500 ? [.mayHaveBeenCreated] : []))
    }

    @Test func theWarningIsRepeatedUntilAGroupIsMade() async throws {
        let world = GroupWorld()
        await world.server.update { $0.members = "[\(person(linus, "Linus")),\(person(grace, "Grace")),\(person(mary, "Mary"))]" }
        let first = try await world.sheet([grace, linus])
        await world.server.update { $0.createGroup = (500, "") }
        _ = await first.submit(opening: world.navigation)
        first.close()

        let second = try await world.sheet([grace, linus])
        #expect(second.notices == [.mayHaveBeenCreated])
        // A refusal makes nothing, and says nothing about the first group.
        await world.server.update { $0.createGroup = refusal(400) }
        _ = await second.submit(opening: world.navigation)
        #expect(second.notices == [.mayHaveBeenCreated, .groupRefused])
        let third = try await world.sheet([grace, linus])
        #expect(third.notices == [.mayHaveBeenCreated])

        await world.server.update { $0.createGroup = (201, opened(newGroup)) }
        // Before any list has it: the answer is enough.
        let list = await world.server.hold(groupsPath)
        let submit = Task { await third.submit(opening: world.navigation) }
        await list.arrived.untilRaised()
        #expect(try world.choosing([grace, linus]).notices == [])
        await list.release.raise()
        #expect(await submit.value)
        #expect(try world.choosing([grace, linus]).notices == [])
    }

    /// Only a group that was not there before, of the same people, is the one in doubt.
    @Test func theWarningEndsOnceTheListHasTheGroup() async throws {
        let world = GroupWorld()
        let both = listed(oldGroup, [grace, linus])
        await world.server.update { $0.groups = "[\(both)]" }
        let first = try await world.sheet([grace, linus])
        await world.server.update { $0.createGroup = (timeout, "") }
        _ = await first.submit(opening: world.navigation)
        #expect(try world.choosing([grace, linus]).notices == [.mayHaveBeenCreated])

        let other = listed(newGroup, [grace])
        await world.server.update { $0.groups = "[\(both),\(other)]" }
        await world.load()
        let open = try world.choosing([grace, linus])
        #expect(open.notices == [.mayHaveBeenCreated])

        let made = listed(newGroup, [linus.uppercased(), grace])
        await world.server.update { $0.groups = "[\(both),\(made)]" }
        await world.load()
        // Not under the reader's eyes.
        #expect(open.notices == [.mayHaveBeenCreated])
        #expect(try world.choosing([grace, linus]).notices == [])
    }

    private func listed(_ id: String, _ people: [String]) -> String {
        let people = people.map { #"{"userId":"\#($0)","name":"P","active":true}"# }.joined(separator: ",")
        return #"{"channelId":"\#(id)","participants":[\#(people)],"lastReadSeq":"0","unreadCount":0,"mentionCount":0}"#
    }

    /// It is about one set of people, and hangs over nothing else: also in the sheet that asked.
    @Test func theWarningShowsOnlyForItsOwnPeople() async throws {
        let world = GroupWorld()
        await world.server.update {
            $0.members = "[\(person(linus, "Linus")),\(person(grace, "Grace")),\(person(mary, "Mary"))]"
            $0.createGroup = (500, "")
        }
        let asked = try await world.sheet([grace, linus])
        _ = await asked.submit(opening: world.navigation)
        for sheet in [asked, try world.choosing([linus, grace])] {
            #expect(sheet.notices == [.mayHaveBeenCreated])
            sheet.toggle(mary)
            #expect(sheet.notices == [])
            sheet.toggle(linus)
            #expect(sheet.notices == [])
            sheet.toggle(mary)
            // A direct message.
            #expect(sheet.notices == [])
            sheet.toggle(linus)
            #expect(sheet.notices == [.mayHaveBeenCreated])
        }
        #expect(try world.newConversation().notices == [])
    }

    /// Each group in doubt has its own warning: what becomes of one says nothing about the other.
    @Test(arguments: [201, 500])
    func aLaterGroupDoesNotEndTheWarningOfAnother(status: Int) async throws {
        let world = GroupWorld()
        await world.server.update {
            $0.members = "[\(person(linus, "Linus")),\(person(grace, "Grace")),\(person(mary, "Mary"))]"
            $0.createGroup = (500, "")
        }
        let first = try await world.sheet([grace, linus])
        _ = await first.submit(opening: world.navigation)
        let second = try await world.sheet([grace, mary])
        await world.server.update { $0.createGroup = (status, status == 201 ? opened(newGroup) : "") }
        _ = await second.submit(opening: world.navigation)

        let theirs = listed(newGroup, [grace, mary])
        await world.server.update { $0.groups = "[\(theirs)]" }
        await world.load()
        #expect(try world.choosing([grace, linus]).notices == [.mayHaveBeenCreated])

        #expect(try world.choosing([grace, mary]).notices == [])

        let both = "[\(theirs),\(listed(oldDoubt, [grace, linus]))]"
        await world.server.update { $0.groups = both }
        await world.load()
        #expect(try world.choosing([grace, linus]).notices == [])
    }

    /// However many there are, none is forgotten.
    @Test func everyWarningIsRemembered() async throws {
        let world = GroupWorld()
        let ids = (0..<12).map { String(format: "00000000-0000-4000-8000-%012d", $0 + 100) }
        await world.server.update {
            $0.members = "[\(([grace] + ids).map { person($0, "P") }.joined(separator: ","))]"
            $0.createGroup = (500, "")
        }
        for id in ids { _ = await (try await world.sheet([grace, id])).submit(opening: world.navigation) }
        for id in ids { #expect(try world.choosing([grace, id]).notices == [.mayHaveBeenCreated]) }
    }

    private enum Missing: CaseIterable { case fromTheLastList, overAWorkspaceSwitch }

    /// An old group of the same people that a list left out is not the new one when it is back.
    @Test(arguments: Missing.allCases)
    private func anOldGroupThatWasMissingIsNotTheNewOne(missing: Missing) async throws {
        let world = GroupWorld()
        let old = listed(oldGroup, [grace, linus])
        await world.server.update {
            $0.groups = "[\(old)]"
            $0.createGroup = (500, "")
        }
        await world.load()
        if missing == .overAWorkspaceSwitch {
            await world.server.update { $0.groups = "[]" }
            await world.directory.load(workspace: "other")
        }
        await world.server.update { $0.groups = "[]" }
        let model = try await world.sheet([grace, linus])
        _ = await model.submit(opening: world.navigation)

        await world.server.update { $0.groups = "[\(old)]" }
        await world.load()
        #expect(try world.choosing([grace, linus]).notices == [.mayHaveBeenCreated])
        let made = listed(newGroup, [grace, linus])
        await world.server.update { $0.groups = "[\(old),\(made)]" }
        await world.load()
        #expect(try world.choosing([grace, linus]).notices == [])
    }

    /// Nor is one made here that no list has brought yet.
    @Test func aGroupMadeBeforeTheUnclearOneIsNotTheNewOne() async throws {
        let world = GroupWorld()
        let first = try await world.sheet([grace, linus])
        await world.server.update { $0.groupsStatus = 500 }
        #expect(await first.submit(opening: world.navigation))
        let second = try await world.sheet([grace, linus])
        await world.server.update { $0.createGroup = (500, "") }
        _ = await second.submit(opening: world.navigation)

        let made = listed(newGroup, [grace, linus])
        await world.server.update {
            $0.groupsStatus = 200
            $0.groups = "[\(made)]"
        }
        await world.load()
        #expect(try world.choosing([grace, linus]).notices == [.mayHaveBeenCreated])
    }

    /// Nothing is out any more while the list is read: the reader can change the people and press again.
    @Test func theSheetIsFreeWhileTheListIsReadAfterAnUnclearAnswer() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        await world.server.update { $0.createGroup = (500, "") }
        let list = await world.server.hold(groupsPath)
        let first = Task { await model.submit(opening: world.navigation) }
        await list.arrived.untilRaised()
        #expect(model.notices == [.mayHaveBeenCreated])
        #expect(!model.submitting)
        #expect(model.canSubmit)
        model.toggle(linus)
        #expect(model.picked == [grace])

        // The first press has no say over the second one's request.
        let direct = await world.server.hold("openDirect")
        let second = Task { await model.submit(opening: world.navigation) }
        await direct.arrived.untilRaised()
        await list.release.raise()
        _ = await first.value
        #expect(model.submitting)
        #expect(!model.canSubmit)
        await direct.release.raise()
        #expect(await second.value)
        #expect(world.navigation.channelID == newDirect)
    }

    /// The warning stays beside what goes wrong after it, and stops nobody.
    @Test func aLaterErrorDoesNotHideTheWarning() async throws {
        let world = GroupWorld()
        let first = try await world.sheet([grace, linus])
        await world.server.update {
            $0.createGroup = (500, "")
            $0.openDirect = refusal(403)
        }
        _ = await first.submit(opening: world.navigation)
        #expect(first.notices == [.mayHaveBeenCreated])
        #expect(first.canSubmit)

        let second = try await world.sheet([grace])
        _ = await second.submit(opening: world.navigation)
        #expect(second.notices == [.forbidden])
        second.toggle(linus)
        #expect(second.notices == [.mayHaveBeenCreated, .forbidden])
        #expect(second.canSubmit)
    }

    /// Without the lists from before the POST a group made by it could not be told from an old one.
    @Test func aGroupIsNotAskedForBeforeTheListsAreLoaded() async throws {
        let world = GroupWorld()
        await world.server.update {
            $0.groupsStatus = 500
            $0.createGroup = (500, "")
        }
        let model = try await world.sheet([grace, linus])
        _ = await model.submit(opening: world.navigation)
        #expect(model.notices == [.unavailable])
        #expect(await world.posts(groupsPath).isEmpty)
        #expect(model.canSubmit)

        // The lists come with the next press, and the doubt then ends as always.
        await world.server.update { $0.groupsStatus = 200 }
        _ = await model.submit(opening: world.navigation)
        #expect(model.notices == [.mayHaveBeenCreated])
        #expect(await world.posts(groupsPath).count == 1)
        let people = [grace, linus].map { #"{"userId":"\#($0)","name":"P","active":true}"# }.joined(separator: ",")
        await world.server.update {
            $0.groups = #"[{"channelId":"\#(newGroup)","participants":[\#(people)],"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
        }
        await world.load()
        #expect(try world.choosing([grace, linus]).notices == [])
    }

    /// Two windows, each with its sheet, pressed before the lists are there.
    @Test func twoSheetsWaitingForTheListsSendOneGroup() async throws {
        let world = GroupWorld()
        await world.server.update { $0.groupsStatus = 500 }
        let sheets = [try await world.sheet([grace, linus]), try await world.sheet([grace, linus])]
        await world.server.update { $0.groupsStatus = 200 }
        let post = await world.server.hold("createGroup")
        let list = await world.server.hold(groupsPath)
        let first = Task { await sheets[0].submit(opening: world.navigation) }
        await list.arrived.untilRaised()
        let second = Task { await sheets[1].submit(opening: world.navigation) }
        await post.arrived.untilRaised()
        await list.release.raise()
        _ = await first.value
        await post.release.raise()
        _ = await second.value
        #expect(await world.posts(groupsPath).count == 1)
    }

    @Test func aSheetClosedWhileTheListsLoadMakesNoGroup() async throws {
        let world = GroupWorld()
        await world.server.update { $0.groupsStatus = 500 }
        let model = try await world.sheet([grace, linus])
        await world.server.update { $0.groupsStatus = 200 }
        let list = await world.server.hold(groupsPath)
        let submit = Task { await model.submit(opening: world.navigation) }
        await list.arrived.untilRaised()
        model.close()
        await list.release.raise()
        #expect(await submit.value == false)
        #expect(world.directory.loadedSlug == "team")
        #expect(await world.posts(groupsPath).isEmpty)
    }

    @Test func aDirectMessageNeedsNoLists() async throws {
        let world = GroupWorld()
        await world.server.update { $0.groupsStatus = 500 }
        let model = try await world.sheet([grace])
        #expect(await model.submit(opening: world.navigation))
        #expect(world.navigation.channelID == newDirect)
    }

    @Test func theWarningIsOfOneWorkspaceAndOneSignIn() async throws {
        let world = GroupWorld()
        let first = try await world.sheet([grace, linus])
        await world.server.update { $0.createGroup = (500, "") }
        _ = await first.submit(opening: world.navigation)
        #expect(try world.choosing([grace, linus]).notices == [.mayHaveBeenCreated])

        await GroupInterruption.otherWorkspaceListed.happen(world, nil)
        #expect(try world.choosing([grace, linus]).notices == [])
        world.screen.slug = "team"
        await world.load()
        #expect(try world.choosing([grace, linus]).notices == [.mayHaveBeenCreated])
        await GroupInterruption.anotherSignIn.happen(world, nil)
        #expect(try world.choosing([grace, linus]).notices == [])
    }

    @Test func aSecondTapWhileOneIsOutSendsNothing() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        let gate = await world.server.hold("createGroup")
        let submit = Task { await model.submit(opening: world.navigation) }
        await gate.arrived.untilRaised()
        #expect(!model.canSubmit)
        model.toggle(grace)
        #expect(model.picked == [grace, linus])
        #expect(await model.submit(opening: world.navigation) == false)
        await gate.release.raise()
        _ = await submit.value
        #expect(await world.posts(groupsPath).count == 1)
    }

    @Test(arguments: GroupInterruption.allCases, [200, 500])
    private func aLatePeopleListIsDropped(interruption: GroupInterruption, status: Int) async throws {
        let world = GroupWorld()
        await world.server.update { $0.membersStatus = status }
        await world.load()
        let model = try world.newConversation()
        let gate = await world.server.hold(membersPath)
        let load = Task { await model.load() }
        await gate.arrived.untilRaised()
        await interruption.happen(world, model)
        await gate.release.raise()
        await load.value
        #expect(model.people == nil)
        #expect(model.loadFailure == nil)
    }

    /// Before the POST: nothing goes out for a sheet that has no say any more.
    @Test(arguments: GroupInterruption.allCases)
    private func theListsReadBeforeAGroupCanBeOvertaken(interruption: GroupInterruption) async throws {
        let world = GroupWorld()
        await world.server.update { $0.groupsStatus = 500 }
        let model = try await world.sheet([grace, linus])
        await world.server.update { $0.groupsStatus = 200 }
        let list = await world.server.hold(groupsPath)
        let submit = Task { await model.submit(opening: world.navigation) }
        await list.arrived.untilRaised()
        await interruption.happen(world, model)
        await list.release.raise()
        #expect(await submit.value == false)
        #expect(await world.posts(groupsPath).isEmpty)
        #expect(model.notices == [])
    }

    /// After an unclear one: nothing opens, and the warning stays with its workspace and sign-in.
    @Test(arguments: GroupInterruption.allCases)
    private func theListReadAfterAnUnclearAnswerCanBeOvertaken(interruption: GroupInterruption) async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        await world.server.update { $0.createGroup = (500, "") }
        let list = await world.server.hold(groupsPath)
        let submit = Task { await model.submit(opening: world.navigation) }
        await list.arrived.untilRaised()
        await interruption.happen(world, model)
        await list.release.raise()
        #expect(await submit.value == false)
        #expect(world.navigation.channelID == nil)
        #expect(await world.posts(groupsPath).count == 1)
        if interruption == .sessionEnded || interruption == .signedOut {
            world.tokens.save(SessionTokens(accessToken: "c1", refreshToken: "c2"))
        }
        world.screen.slug = "team"
        await world.load()
        let signedAnew = GroupInterruption.signIns.contains(interruption)
        #expect(try world.choosing([grace, linus]).notices == (signedAnew ? [] : [.mayHaveBeenCreated]))
    }

    @Test func theSheetStaysWhileAGroupIsBeingCreated() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        #expect(model.canClose)
        let post = await world.server.hold("createGroup")
        let list = await world.server.hold(groupsPath)
        let submit = Task { await model.submit(opening: world.navigation) }
        await post.arrived.untilRaised()
        #expect(!model.canClose)
        await post.release.raise()
        // The POST is over: the list read after it holds nobody.
        await list.arrived.untilRaised()
        #expect(model.canClose)
        await list.release.raise()
        #expect(await submit.value)
    }

    @Test(arguments: [(refusal(400)), (500, ""), (timeout, "")])
    func theSheetIsFreeAgainAfterAFailedGroup(status: Int, body: String) async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        await world.server.update { $0.createGroup = (status, body) }
        _ = await model.submit(opening: world.navigation)
        #expect(model.canClose)
    }

    @Test func aDirectMessageDoesNotHoldTheSheet() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace])
        let gate = await world.server.hold("openDirect")
        let submit = Task { await model.submit(opening: world.navigation) }
        await gate.arrived.untilRaised()
        #expect(model.canClose)
        await gate.release.raise()
        _ = await submit.value
    }

    @Test func aGroupWithoutAnAnswerFreesTheSheetAfterThirtySeconds() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        let gate = await world.server.hold("createGroup")
        let submit = Task { await model.submit(opening: world.navigation) }
        await gate.arrived.untilRaised()
        for _ in 0..<200 where world.clock.waiting == 0 { try? await Task.sleep(for: .milliseconds(5)) }
        world.clock.advance(by: .seconds(29))
        // Still waiting: a deadline that has come takes its pause off the clock at once.
        #expect(world.clock.waiting == 1)
        #expect(!model.canClose)
        world.clock.advance(by: .seconds(1))
        for _ in 0..<400 where !model.canClose { try? await Task.sleep(for: .milliseconds(5)) }
        #expect(model.canClose)
        // Lets a request that was not given up end the test.
        await gate.release.raise()
        #expect(await submit.value == false)
        #expect(model.failure == .mayHaveBeenCreated)
        #expect(await world.posts(groupsPath).count == 1)
    }

    /// The refresh of an expired token does not stop for a cancelled request.
    @Test func aTokenRefreshThatHangsDoesNotHoldTheSheetPastTheDeadline() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        await world.server.update { $0.createGroup = refusal(401) }
        let refresh = await world.server.hold(refreshPath)
        let submit = Task { await model.submit(opening: world.navigation) }
        await refresh.arrived.untilRaised()
        for _ in 0..<200 where world.clock.waiting == 0 { try? await Task.sleep(for: .milliseconds(5)) }
        world.clock.advance(by: .seconds(30))
        for _ in 0..<400 where !model.canClose { try? await Task.sleep(for: .milliseconds(5)) }
        #expect(model.canClose)
        await refresh.release.raise()
        #expect(await submit.value == false)
        #expect(model.failure == .mayHaveBeenCreated)
        // The POST given up is not sent again with the new token.
        for _ in 0..<20 { try? await Task.sleep(for: .milliseconds(5)) }
        #expect(await world.posts(groupsPath).count == 1)
    }

    @Test func aSheetTakenAwayDuringTheRequestIsNotClosedAgain() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace, linus])
        let post = await world.server.hold("createGroup")
        var closings = 0
        let submit = Task { await model.submit(opening: world.navigation) { closings += 1 } }
        await post.arrived.untilRaised()
        model.close()
        await post.release.raise()
        #expect(await submit.value == false)
        #expect(closings == 0)
    }

    @Test func aDirectMessageRemovedBeforeItsAnswerClosesTheSheet() async throws {
        let world = GroupWorld()
        let model = try await world.sheet([grace])
        let post = await world.server.hold("openDirect")
        var closings = 0
        let submit = Task { await model.submit(opening: world.navigation) { closings += 1 } }
        await post.arrived.untilRaised()
        world.directory.forget(channels: [newDirect])
        await post.release.raise()
        #expect(await submit.value)
        #expect(closings == 1)
        #expect(world.navigation.channelID == nil)
    }

    @Test(arguments: [false, true])
    func theListsLoadFailureStaysVisible(addedHere: Bool) async throws {
        let world = GroupWorld()
        await world.server.update { $0.groupsStatus = 500 }
        await world.load()
        #expect(world.directory.visibleLoadFailure != nil)
        if addedHere {
            world.directory.noteOpened(
                Conversation(id: newGroup, people: ["Grace"], isGroup: true, active: true), members: [])
        }
        #expect(world.directory.visibleLoadFailure != nil)
    }

    @Test func aLaterFailedReloadOfListsOnScreenSaysNothing() async throws {
        let world = GroupWorld()
        await world.load()
        await world.server.update { $0.groupsStatus = 500 }
        await world.load()
        #expect(world.directory.visibleLoadFailure == nil)
    }

    @Test func aFailedPeopleListCanBeReadAgain() async throws {
        let world = GroupWorld()
        await world.load()
        let model = try world.newConversation()
        await world.server.update { $0.membersStatus = 500 }
        await model.load()
        #expect(model.loadFailure != nil)
        await world.server.update { $0.membersStatus = 200 }
        await model.load()
        #expect(model.loadFailure == nil)
        #expect(model.people?.count == 2)
    }

    @Test func withoutTheReadersIdNoListIsShown() async throws {
        let world = GroupWorld()
        await world.load()
        world.screen.userID = nil
        let model = try world.newConversation()
        await model.load()
        #expect(model.people == nil)
        #expect(model.loadFailure != nil)
        #expect(await world.transport.count(membersPath) == 0)
    }

    @Test func theSheetOpensOnlyForTheWorkspaceOnScreen() async throws {
        let world = GroupWorld()
        let screen = world.screen
        let make = {
            NewConversation(directory: world.directory, currentSlug: { screen.slug }, currentUserID: { me }, clock: ManualClock())
        }
        #expect(make() == nil)
        await world.load()
        screen.slug = "other"
        #expect(make() == nil)
        screen.slug = "team"
        #expect(make() != nil)
    }
}

/// The group's leave, as its screen asks for it.
extension GroupAbout {
    var leaving: Bool { exit.leaving }
    var leaveFailed: Bool { exit.leaveFailed }
    var unsentSince: Unsent? { exit.unsentSince }
    var left: Bool { exit.left }
    var isGone: Bool { exit.isGone }
    func unsent() -> Unsent { exit.unsent() }
    func leave(closing navigation: AppNavigation, told: Unsent) async { await exit.leave(closing: navigation, told: told) }
    func leave(closing navigation: AppNavigation) async { await exit.leave(closing: navigation) }
}

@MainActor
struct GroupAboutTests {
    @Test func itShowsTheOtherParticipants() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        await about.load()
        #expect(about.participants?.map(\.name) == ["Grace", "Linus"])
        #expect(about.participants?.map(\.active) == [true, false])
    }

    @Test func aDirectMessageHasNoSuchScreen() async throws {
        let world = GroupWorld()
        await world.server.update { $0.groups = "[]" }
        await world.load()
        world.directory.noteOpened(Conversation(id: newDirect, people: ["Grace"], isGroup: false, active: true), members: [])
        #expect(GroupAbout(directory: world.directory, channelID: newDirect) == nil)
        #expect(GroupAbout(directory: world.directory, channelID: oldGroup) == nil)
    }

    /// The answer is from before a change of the workspace and back: the channel has another feed by then.
    @Test func aRefusalCountsOnlyForTheFeedItWasAskedFor() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let old = try #require(world.directory.feed(for: oldGroup, authorID: me))
        await world.server.update { $0.detail = notFound }
        let gate = await world.server.hold(detailPath)
        let load = Task { await about.load() }
        await gate.arrived.untilRaised()
        world.directory.forget(channels: [oldGroup])
        await world.load()
        let new = try #require(world.directory.feed(for: oldGroup, authorID: me))
        #expect(new !== old)
        await gate.release.raise()
        await load.value
        #expect(!new.isClosed && !world.directory.isClosed(oldGroup))
        await about.load()
        #expect(new.isClosed)
    }

    @Test func participantsThatFailCanBeReadAgain() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let detail = await world.server.detail
        await world.server.update { $0.detail = refusal(500) }
        await about.load()
        #expect(about.loadFailed)
        await world.server.update { $0.detail = detail }
        await about.load()
        #expect(!about.loadFailed)
        #expect(about.participants?.count == 2)
    }

    @Test(arguments: GroupInterruption.signIns)
    private func lateParticipantsAreDropped(interruption: GroupInterruption) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let gate = await world.server.hold(detailPath)
        let load = Task { await about.load() }
        await gate.arrived.untilRaised()
        await interruption.happen(world, nil)
        await gate.release.raise()
        await load.value
        #expect(about.participants == nil)
        #expect(!about.loadFailed)
    }

    private enum Here: CaseIterable { case nothing, blank, queued, failed, draft, file, edit, all }

    /// What the question before a leave has to name, as it is when the question opens (UL-939).
    @Test(arguments: Here.allCases)
    private func theQuestionKnowsWhatIsUnsent(here: Here) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        #expect(about.unsent().isEmpty)
        switch here {
        case .nothing: break
        case .blank: feed.draft = " \n"
        case .queued: _ = try #require(feed.enqueue("on its way"))
        case .failed: await feed.deliver(try #require(feed.enqueue("refused")))
        case .draft: feed.draft = "half a thought"
        case .file: feed.uploads.attach([.bytes("a.txt")])
        case .edit:
            await feed.loadLatest()
            feed.changes.beginEdit(sentMessage)
        case .all:
            _ = try #require(feed.enqueue("one"))
            _ = try #require(feed.enqueue("two"))
            feed.draft = "three"
        }
        let messages = here == .all ? 2 : here == .queued || here == .failed ? 1 : 0
        #expect(about.unsent().messages == messages)
        #expect(about.unsent().draft == [.draft, .file, .edit, .all].contains(here))
        #expect(about.unsent().isEmpty == (here == .nothing || here == .blank))
    }

    private enum Since: CaseIterable {
        case nothing, delivered, moreOfTheDraft, message, draft, draftSent, replaced
        /// The question named a draft and one in a thread.
        case moreInTheThread, otherThread, edit, file
    }

    /// The reader agreed to lose what the question named, and nothing that came after it opened.
    @Test(arguments: Since.allCases)
    private func aLeaveDeletesNothingTheQuestionDidNotName(since: Since) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        let named = try #require(feed.enqueue("named"))
        if since == .moreOfTheDraft || since == .draftSent { feed.draft = "half" }
        let (namedRoot, otherRoot) = (UUID().uuidString.lowercased(), UUID().uuidString.lowercased())
        if [.moreInTheThread, .otherThread, .edit, .file].contains(since) {
            await feed.loadLatest()
            feed.draft = "half"
            feed.showThread(namedRoot, in: UUID())
            feed.showThread(otherRoot, in: UUID())
            feed.threadComposers[namedRoot]?.draft = "half"
        }
        await leaving(world, 204)
        await world.server.update { $0.stores = true }
        let told = about.unsent()
        switch since {
        case .nothing: break
        case .delivered: await feed.deliver(named)
        case .moreOfTheDraft: feed.draft = "half a thought"
        case .message: _ = try #require(feed.enqueue("later"))
        case .draft: feed.draft = "later"
        // As many as before, but another one.
        case .replaced:
            await feed.deliver(named)
            _ = try #require(feed.enqueue("later"))
        case .moreInTheThread: feed.threadComposers[namedRoot]?.draft = "half a thought"
        case .otherThread: feed.threadComposers[otherRoot]?.draft = "later"
        case .edit: feed.changes.beginEdit(sentMessage)
        case .file: feed.uploads.attach([.bytes("a.txt")])
        case .draftSent:
            _ = try #require(feed.enqueue("half"))
            feed.draft = ""
        }
        await about.leave(closing: world.navigation, told: told)
        guard ![.nothing, .delivered, .moreOfTheDraft, .moreInTheThread].contains(since) else {
            await expectOut(world, about, feed)
            #expect(about.unsentSince == nil)
            return
        }
        #expect(!about.left)
        #expect(about.leaveFailed)
        #expect(about.unsentSince == about.unsent())
        #expect(await world.transport.count(leavePath) == 0)
        #expect(world.navigation.channelID == oldGroup)
        #expect(feed.outbox.count == (since == .message || since == .draftSent ? 2 : 1))

        // Asked again, now by its name.
        await about.leave(closing: world.navigation, told: about.unsent())
        await expectOut(world, about, feed)
        #expect(about.unsentSince == nil)
    }

    private enum Ending: CaseIterable { case confirmed, notFound, unclear }

    /// Written after the group's removal had taken what the question named: only a 204 takes that too, any
    /// other answer may be about the removal.
    @Test(arguments: Ending.allCases)
    private func onlyAConfirmedLeaveTakesWhatCameAfterARemoval(ending: Ending) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        try #require(world.directory.feed(for: oldGroup, authorID: me)).draft = "named"
        await leaving(world, ending == .confirmed ? 204 : ending == .notFound ? 404 : timeout)
        let gate = await world.server.hold("leave")
        let leave = Task { await about.leave(closing: world.navigation, told: about.unsent()) }
        await gate.arrived.untilRaised()
        world.directory.forget(channels: [oldGroup])
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        #expect(feed.draft.isEmpty)
        feed.draft = "later"
        feed.showThread("root", in: UUID())
        feed.threadComposers["root"]?.draft = "later too"
        await gate.release.raise()
        await leave.value

        guard ending != .confirmed else { return await expectOut(world, about, feed) }
        // The screen closes, and the channel stays open with the text.
        #expect(about.left)
        #expect(!about.leaveFailed)
        #expect(world.navigation.channelID == oldGroup)
        #expect(world.rows.isEmpty)
        #expect(feed.draft == "later")
        // Nothing asks about the channel again, which would take it.
        #expect(!world.directory.possiblyLost.contains(oldGroup))
        await quiet()
        #expect(feed.draft == "later")
        #expect(feed.threadComposers["root"]?.draft == "later too")
    }

    /// Also what an earlier run left, before its feed is open.
    @Test func theQuestionKnowsOfMessagesWithoutAFeed() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        _ = world.outbox.add("from before", to: oldGroup, evenIfNotStored: true)
        #expect(about.unsent().messages == 1)
        #expect(!about.unsent().draft)
    }

    /// The server no longer knows the group for the reader who is out.
    private func leaving(_ world: GroupWorld, _ status: Int, listed: Bool = false) async {
        await world.server.update { $0.leave = (status, status == 204 ? "" : #"{"statusCode":\#(status),"code":"channel.not_found","message":"No"}"#) }
        if !listed {
            await world.server.update {
                $0.groups = "[]"
                $0.detail = notFound
            }
        }
    }

    private func expectOut(_ world: GroupWorld, _ about: GroupAbout, _ feed: MessageFeed) async {
        #expect(about.left)
        #expect(!about.leaveFailed)
        #expect(world.rows.isEmpty)
        #expect(world.navigation.channelID == nil)
        #expect(!feed.canSend)
        #expect(await world.transport.count(leavePath) == 1)
    }

    @Test(arguments: [204, 404, timeout, 500])
    func leavingRemovesTheGroupAndClosesItsFeed(status: Int) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        await leaving(world, status)

        await about.leave(closing: world.navigation)
        await expectOut(world, about, feed)

        // The event that follows finds nothing to do.
        world.directory.forget(channels: [oldGroup])
        await expectOut(world, about, feed)
        await about.leave(closing: world.navigation)
        #expect(await world.transport.count(leavePath) == 1)
    }

    /// 204 and 404 need no list to remove the row.
    @Test(arguments: [204, 404])
    func aClearAnswerRemovesTheRowEvenIfTheListCannotBeRead(status: Int) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        await leaving(world, status, listed: true)
        await world.server.update { $0.groupsStatus = 500 }
        await about.leave(closing: world.navigation)
        #expect(about.left)
        #expect(world.rows.isEmpty)
    }

    @Test func leavingTakesTheGroupsMessagesOffTheSavedList() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let saved = try #require(world.directory.savedMessages())
        await saved.load()
        #expect(saved.items?.count == 1)
        await leaving(world, 204)
        // Without the reload after the leave, which would drop them too.
        await world.server.update { $0.groupsStatus = 500 }
        await about.leave(closing: world.navigation)
        #expect(saved.items?.isEmpty == true)
    }

    /// A 404 that does not name the channel may be a proxy's: the group itself is asked for.
    @Test(arguments: [true, false])
    func anUnnamedNotFoundAsksForTheGroup(listed: Bool) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        await world.server.update { $0.leave = refusal(404) }
        if !listed { await world.server.update { $0.detail = notFound } }
        await about.leave(closing: world.navigation)
        #expect(about.left == !listed)
        #expect(about.leaveFailed == listed)
        #expect(feed.canSend == listed)
        #expect(await world.transport.count(leavePath) == 1)
    }

    @Test(arguments: [408, 502, 504])
    func aProxysTimeOutOnALeaveAsksForTheGroup(status: Int) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        await leaving(world, status)
        await about.leave(closing: world.navigation)
        #expect(about.left)
    }

    @Test(arguments: [(403, false), (429, false), (timeout, false), (500, false), (timeout, true), (offline, true)])
    func aLeaveThatDidNotWorkKeepsBoth(status: Int, checkFails: Bool) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        // A refusal is believed: nothing more is asked.
        await leaving(world, status, listed: status != 403 && status != 429)
        if checkFails { await world.server.update { $0.detail = refusal(404) } }

        await about.leave(closing: world.navigation)
        #expect(about.leaveFailed)
        #expect(!about.left)
        #expect(!about.isGone)
        #expect(world.rows == [oldGroup])
        #expect(world.navigation.channelID == oldGroup)
        #expect(feed.canSend)
        #expect(await world.transport.count(leavePath) == 1)
        #expect(await world.transport.count(detailPath) == (status == 403 || status == 429 ? 0 : 1))
    }

    /// Removed and added again while the leave was out: its answer is about the time before.
    @Test(arguments: [204, 404, timeout, 403], [false, true])
    func aLeaveOvertakenByAReturnDeletesNothingWrittenSince(status: Int, unclear: Bool) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        await leaving(world, status, listed: true)
        if unclear { await world.server.update { $0.detail = refusal(500) } }
        let gate = await world.server.hold("leave")
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        let feed = try await returned(world)
        await gate.release.raise()
        await leave.value
        expectKept(world, about, feed)
    }

    /// The same while the group is asked for: it is asked for once more, and no third time.
    @Test(arguments: [false, true])
    func aCheckOvertakenByAReturnIsAskedForOnceMore(twice: Bool) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let present = await world.server.detail
        await world.server.update {
            $0.leave = (timeout, "")
            $0.detail = notFound
        }
        let gate = await world.server.hold(detailPath)
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        var feed = try await returned(world)
        if twice {
            let second = await world.server.hold(detailPath)
            await gate.release.raise()
            await second.arrived.untilRaised()
            feed = try await returned(world)
            await second.release.raise()
        } else {
            await world.server.update { $0.detail = present }
            await gate.release.raise()
        }
        await leave.value
        expectKept(world, about, feed)
        #expect(await world.transport.count(detailPath) == 2)
    }

    /// What shows here that the reader is out and back: no event comes for a return.
    private enum Sign: CaseIterable { case lists, stillListed, read, details, message, sent, oldSent, draft, file, retry, editor, editText }
    private enum LateAnswer: CaseIterable { case left, notFound, checkNotFound }

    /// Removed elsewhere and added again, with no removal heard here: the late answer is about before.
    @Test(arguments: LateAnswer.allCases, Sign.allCases)
    private func aLateAnswerDeletesNothingOfTheNextMembership(answer: LateAnswer, sign: Sign) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        let present = await world.server.detail
        // An old message that failed, and a sent one that can be edited.
        if sign == .retry {
            let key = try #require(feed.enqueue("failed before"))
            await feed.deliver(key)
            #expect(feed.outbox.map(\.delivery) == [.failed])
        }
        let waiting = sign == .oldSent ? try #require(feed.enqueue("written before")) : ""
        if sign == .editor || sign == .editText {
            await feed.loadLatest()
            feed.changes.beginEdit(sentMessage)
            #expect(feed.changes.edit != nil)
        }
        await world.server.update {
            $0.stores = true
            switch answer {
            case .left: $0.leave = (204, "")
            case .notFound: $0.leave = notFound
            case .checkNotFound:
                $0.leave = (timeout, "")
                $0.detail = notFound
            }
        }
        let gate = await world.server.hold(answer == .checkNotFound ? detailPath : "leave")
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        switch sign {
        case .lists:
            await world.server.update { $0.groups = "[]" }
            await world.load()
            await world.server.update { $0.groups = "[\(group(oldGroup))]" }
            await world.load()
        // It never left the lists.
        case .stillListed: await world.load()
        case .read: #expect(await feed.loadLatest())
        case .details:
            await world.server.update { $0.detail = present }
            await about.load()
        case .message: _ = try #require(feed.enqueue("written since"))
        // Taken by the server before the late answer: nothing is left of it in the queue.
        case .sent: await feed.deliver(try #require(feed.enqueue("written since")))
        case .oldSent: await feed.deliver(waiting)
        case .draft: feed.draft = "half a thought"
        case .file: feed.uploads.attach([.bytes("a.txt")])
        case .retry: #expect(feed.prepareRetry(try #require(feed.outbox.first).clientMsgId))
        // Another editor over the same text.
        case .editor:
            feed.changes.cancelEdit()
            feed.changes.beginEdit(sentMessage)
        case .editText: feed.changes.setText("changed", token: try #require(feed.changes.edit).token)
        }
        await world.server.update { $0.detail = present }
        await gate.release.raise()
        await leave.value

        #expect(!about.left)
        #expect(about.leaveFailed)
        #expect(!about.isGone)
        #expect(world.navigation.channelID == oldGroup)
        #expect(world.directory.feed(for: oldGroup, authorID: me) === feed)
        #expect(feed.canSend)
        #expect(
            feed.outbox.map(\.body) == (sign == .message ? ["written since"] : sign == .retry ? ["failed before"] : []))
        #expect(feed.changes.edit?.text == (sign == .editor ? "sent" : sign == .editText ? "changed" : nil))
        #expect(feed.draft == (sign == .draft ? "half a thought" : ""))
        #expect(feed.uploads.items.count == (sign == .file ? 1 : 0))
        #expect(await world.transport.count(detailPath) == (answer == .checkNotFound ? 2 : 1) + (sign == .details ? 1 : 0))
    }

    @Test(arguments: [
        ("/api/channels/a/messages?limit=1", "a"), ("/channels/a/read", "a"), ("/channels/a", "a"),
        ("/api/workspaces/team/channels/a?x=1", "a"), ("/api/workspaces/team/channels/a/leave", nil),
        ("/api/workspaces/team/channels", nil), ("/api/workspaces/channels/a/leave", nil), (nil, nil),
    ])
    func onlyAnAnswerFromInsideAChannelIsASighting(path: String?, channel: String?) {
        #expect(ChannelSightingsMiddleware.channelID(in: path) == channel)
    }

    private enum Seen: CaseIterable { case list, messages, details }

    private func see(_ what: Seen, _ world: GroupWorld, _ about: GroupAbout, _ feed: MessageFeed) async {
        switch what {
        case .list: await world.load()
        case .messages: _ = await feed.loadLatest()
        case .details: await about.load()
        }
    }

    /// Whenever it was asked for: the group is asked for, and without a clear answer nothing is deleted.
    @Test(arguments: Seen.allCases, [false, true])
    private func aSignOfAReturnNeedsAClearAnswer(seen: Seen, sentBefore: Bool) async throws {
        for unclear in [false, true] {
            let world = GroupWorld()
            let about = try await world.about()
            let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
            _ = try #require(feed.enqueue("written since"))
            let read = await world.server.hold(seen == .list ? groupsPath : seen == .messages ? messagesPath : detailPath)
            var reading: Task<Void, Never>?
            if sentBefore {
                reading = Task { await see(seen, world, about, feed) }
                await read.arrived.untilRaised()
            }
            let gate = await world.server.hold("leave")
            let leave = Task { await about.leave(closing: world.navigation) }
            await gate.arrived.untilRaised()
            await read.release.raise()
            if let reading { await reading.value } else { await see(seen, world, about, feed) }
            await world.server.update {
                $0.groups = "[]"
                $0.detail = unclear ? refusal(500) : notFound
            }
            await gate.release.raise()
            await leave.value
            #expect(await world.transport.count(detailPath) == (seen == .details ? 2 : 1))
            guard unclear else {
                await expectOut(world, about, feed)
                continue
            }
            expectKept(world, about, feed)

            // Retry asks again.
            await world.server.update { $0.leave = notFound }
            await about.leave(closing: world.navigation, told: about.unsent())
            #expect(about.left)
            #expect(!about.leaveFailed)
        }
    }

    private enum RestOfLoad: CaseIterable { case stillOut, fails, replaced, ofAnotherWorkspace }

    /// The groups' own answer is the sign, at once: the projects may still be out, or fail, and the load may
    /// be outdated by then.
    @Test(arguments: RestOfLoad.allCases)
    private func aListOfGroupsIsASignWithoutTheRestOfItsLoad(rest: RestOfLoad) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        _ = try #require(feed.enqueue("written since"))
        await world.server.update { $0.detail = refusal(500) }
        let post = await world.server.hold("leave")
        let leaving = Task { await about.leave(closing: world.navigation) }
        await post.arrived.untilRaised()

        let projects = await world.server.hold(projectsPath)
        let groups = await world.server.hold(groupsPath)
        // Held too, so that the next answer counted is the groups' own.
        let directs = await world.server.hold(directPath)
        await world.server.update { $0.projectsStatus = rest == .fails ? 500 : 200 }
        let reading = Task { await world.load() }
        await projects.arrived.untilRaised()
        await groups.arrived.untilRaised()
        await directs.arrived.untilRaised()
        await world.server.update { $0.groups = "[]" }
        // A newer load, without the group.
        if rest == .replaced { await world.load() }
        if rest == .ofAnotherWorkspace { await world.directory.load(workspace: "other") }
        let answers = world.directory.listAnswers
        await groups.release.raise()
        try await savedEventually { world.directory.listAnswers > answers }
        await directs.release.raise()
        if rest == .fails {
            await projects.release.raise()
            await reading.value
        }
        await post.release.raise()
        await leaving.value
        #expect(!about.left)
        #expect(about.leaveFailed)
        #expect(world.outbox.messages(in: oldGroup).map(\.body) == ["written since"])
        #expect(await world.transport.count(detailPath) == 1)
        await projects.release.raise()
        await reading.value
    }

    /// The second window asked for the group and heard that the reader is in: the first one's 204 is older.
    @Test func whatOneLeaveHearsCountsForAnother() async throws {
        let world = GroupWorld()
        let first = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        _ = try #require(feed.enqueue("written since"))
        let post = await world.server.hold("leave")
        let leaving = Task { await first.leave(closing: world.navigation) }
        await post.arrived.untilRaised()
        await world.server.update { $0.leave = (timeout, "") }
        let second = try #require(GroupAbout(directory: world.directory, channelID: oldGroup))
        await second.leave(closing: world.navigation)
        #expect(second.leaveFailed)
        #expect(await world.transport.count(detailPath) == 1)
        await world.server.update { $0.detail = refusal(500) }
        await post.release.raise()
        await leaving.value
        expectKept(world, first, feed)
        #expect(await world.transport.count(detailPath) == 2)
    }

    /// UL-1053: nobody of a closed group is named, whoever heard the refusal first. Leaving stays possible.
    @Test func theAboutScreenOfAClosedGroupNamesNobody() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        // Nothing is read here: this server refuses the marks.
        feed.setReadingActive(false, on: .init(window: UUID()))
        await about.load()
        #expect(about.participants?.count == 2 && !about.isUnavailable)
        // The feed's own read.
        feed.noteRefused()
        #expect(about.isUnavailable && about.participants == nil && !about.exit.isGone)
        // This screen's read succeeds, but does not open the feed; "Try again" asks for that too.
        await about.load()
        #expect(about.isUnavailable && about.participants == nil)
        await about.retry()
        #expect(!about.isUnavailable && about.participants?.count == 2 && !feed.isClosed)
        // This screen hears it first. A failure that says nothing of the channel keeps the names.
        await world.server.update { $0.detail = refusal(500) }
        await about.load()
        #expect(about.participants?.count == 2)
        #expect(about.loadFailed)
        await world.server.update { $0.detail = refusal(404) }
        await about.load()
        #expect(about.isUnavailable && about.participants == nil && !about.loadFailed && feed.isClosed)
        await world.server.update { $0.detail = (200, GroupServer.present) }
        await about.retry()
        #expect(!about.isUnavailable && about.participants?.count == 2)
    }

    /// A page asked for after it was let in: that is the newer news, and the names stay.
    @Test func anOldRefusalOfTheAboutScreenHidesNobody() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        feed.setReadingActive(false, on: .init(window: UUID()))
        await about.load()
        await world.server.update { $0.detail = refusal(404) }
        let gate = await world.server.hold(detailPath)
        let load = Task { await about.load() }
        await gate.arrived.untilRaised()
        feed.noteGranted(askedAt: feed.accessMoment)
        await gate.release.raise()
        await load.value
        #expect(!about.isUnavailable && about.participants?.count == 2 && about.loadFailed && !feed.isClosed)
        await about.load()
        #expect(about.isUnavailable && about.participants == nil && feed.isClosed)
    }

    /// The same without a feed that could be told.
    @Test func theAboutScreenHidesTheNamesByItself() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        await about.load()
        await world.server.update { $0.detail = refusal(404) }
        await about.load()
        #expect(about.isUnavailable && about.participants == nil)
    }

    private func liveMessage(_ seq: Int, in channel: String = oldGroup) -> SocketEvent {
        SocketEvent(
            payload:
                #"["message:new",{"message":{"id":"0190f5c4-0000-7000-9000-00000000000\#(seq)","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"0190f5c4-0000-7000-8000-00000000000\#(seq)","body":"hi","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}}]"#
        )!
    }

    private func realtime(_ world: GroupWorld, userID: @escaping () -> String? = { me }) -> RealtimeStore {
        RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: world.directory, connector: FakeConnector([]),
            currentUserID: userID, token: { "a1" }, refreshToken: {})
    }

    /// A message that waited for the profile belongs to the membership that is over.
    @Test(arguments: [false, true])
    func aLeaveDropsTheUnreadEventsThatWait(byEvent: Bool) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let reader = ShownScreen()
        reader.userID = nil
        let store = realtime(world, userID: { reader.userID })
        await store.handle(liveMessage(2))
        await world.server.update { $0.groups = "[]" }
        if byEvent {
            await store.handle(SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(oldGroup)"]}]"#)!)
        } else {
            await about.leave(closing: world.navigation)
            #expect(about.left)
        }
        // Back in, with nothing unread.
        await world.server.update { $0.groups = "[\(group(oldGroup))]" }
        await world.load()
        reader.userID = me
        await store.handle(SocketEvent(payload: #"["presence",{}]"#)!)
        #expect(world.directory.unread(for: oldGroup)?.unreadCount == 0)
    }

    @Test func aLeaveKeepsTheWaitingUnreadEventsOfOtherChannels() async throws {
        let world = GroupWorld()
        await world.server.update { $0.groups = "[\(group(oldGroup)),\(group(newGroup))]" }
        let about = try await world.about()
        let reader = ShownScreen()
        reader.userID = nil
        let store = realtime(world, userID: { reader.userID })
        await store.handle(liveMessage(2))
        await store.handle(liveMessage(3, in: newGroup))
        await world.server.update { $0.groups = "[\(group(newGroup))]" }
        await about.leave(closing: world.navigation)
        #expect(about.left)
        reader.userID = me
        await store.handle(SocketEvent(payload: #"["presence",{}]"#)!)
        #expect(world.directory.unread(for: newGroup)?.unreadCount == 1)
    }

    /// They say that a list has changed, or that the reader is out: the 204 stands without a clear answer.
    @Test(arguments: ["channel:removed", "channel:updated", "channel:changed", "direct-messages:changed"])
    func anEventAboutTheChannelItselfIsNoSign(name: String) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        let store = realtime(world)
        await world.server.update {
            $0.groups = "[]"
            $0.detail = refusal(500)
        }
        let post = await world.server.hold("leave")
        let leaving = Task { await about.leave(closing: world.navigation) }
        await post.arrived.untilRaised()
        // Every field these events have.
        await store.handle(
            SocketEvent(
                payload:
                    #"["\#(name)",{"workspaceSlug":"team","channelId":"\#(oldGroup)","channelIds":["\#(oldGroup)"]}]"#)!)
        await post.release.raise()
        await leaving.value
        await expectOut(world, about, feed)
        // A removal asks once more, the others do not.
        #expect(await world.transport.count(detailPath) == (name == "channel:removed" ? 1 : 0))
    }

    /// "About channel" closed and opened again: the second leave takes nothing from what the first has seen.
    @Test(arguments: [false, true])
    func aSecondLeaveHidesNoSignFromTheFirst(unclear: Bool) async throws {
        let world = GroupWorld()
        let first = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        _ = try #require(feed.enqueue("written since"))
        let post = await world.server.hold("leave")
        let leaving = Task { await first.leave(closing: world.navigation) }
        await post.arrived.untilRaised()
        // Back in, a list with the group is on its way while the second leave starts and fails.
        let list = await world.server.hold(groupsPath)
        let reading = Task { await world.load() }
        await list.arrived.untilRaised()
        await world.server.update {
            $0.leave = refusal(403)
            $0.detail = unclear ? refusal(500) : $0.detail
        }
        let second = try #require(GroupAbout(directory: world.directory, channelID: oldGroup))
        await second.leave(closing: world.navigation)
        #expect(second.leaveFailed)
        await list.release.raise()
        await reading.value
        await post.release.raise()
        await leaving.value
        expectKept(world, first, feed)
        #expect(world.navigation.channelID == oldGroup)
    }

    /// The removal alone would leave a 204 as it is; not with a sign after it.
    @Test(arguments: [false, true])
    func aSignAfterTheRemovalIsStillOne(seen: Bool) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let gate = await world.server.hold("leave")
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        world.directory.forget(channels: [oldGroup])
        if seen { await about.load() }
        await world.server.update { $0.detail = refusal(500) }
        await gate.release.raise()
        await leave.value
        #expect(about.left == !seen)
        #expect(about.leaveFailed == seen)
        #expect(world.navigation.channelID == (seen ? oldGroup : nil))
    }

    /// A refusal inside the group says nothing of a return.
    @Test func aRefusedRequestAsksForNothingMore() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        await leaving(world, 204)
        let gate = await world.server.hold("leave")
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        await #expect(throws: (any Error).self) { try await feed.postReadMark(1) }
        await gate.release.raise()
        await leave.value
        await expectOut(world, about, feed)
        #expect(await world.transport.count(detailPath) == 0)
    }

    /// The row outlives `channel:removed` until the next list, so the return adds none.
    @Test func aReturnListedWhileTheGroupIsAskedForIsNoticed() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let present = await world.server.detail
        await leaving(world, 204, listed: true)
        await world.server.update { $0.detail = notFound }
        let post = await world.server.hold("leave")
        let check = await world.server.hold(detailPath)
        let leave = Task { await about.leave(closing: world.navigation) }
        await post.arrived.untilRaised()
        world.directory.forget(channels: [oldGroup])
        await post.release.raise()
        await check.arrived.untilRaised()
        await world.load()
        await world.server.update { $0.detail = present }
        await check.release.raise()
        await leave.value
        #expect(!about.left)
        #expect(world.rows == [oldGroup])
        #expect(await world.transport.count(detailPath) == 2)
    }

    @Test(arguments: [204, 404])
    func anotherChannelsRemovalDoesNotTouchTheLeave(status: Int) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        await leaving(world, status, listed: true)
        await world.server.update { $0.groupsStatus = 500 }
        let gate = await world.server.hold("leave")
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        world.directory.forget(channels: [newDirect])
        await gate.release.raise()
        await leave.value
        await expectOut(world, about, feed)
        #expect(await world.transport.count(detailPath) == 0)
    }

    /// The lists read after a workspace switch have the group again: the old removal is no word on it.
    @Test func aRemovalFromBeforeAWorkspaceSwitchDoesNotDecideALeave() async throws {
        let world = GroupWorld()
        await world.load()
        world.directory.forget(channels: [oldGroup])
        await world.directory.load(workspace: "other")
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        _ = try #require(feed.enqueue("written since"))
        await world.server.update {
            $0.leave = (timeout, "")
            $0.detail = refusal(500)
        }
        await about.leave(closing: world.navigation)
        expectKept(world, about, feed)
    }

    /// Removed, listed again, and a message written.
    private func returned(_ world: GroupWorld) async throws -> MessageFeed {
        world.directory.forget(channels: [oldGroup])
        await world.load()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        _ = try #require(feed.enqueue("written since"))
        return feed
    }

    private func expectKept(_ world: GroupWorld, _ about: GroupAbout, _ feed: MessageFeed) {
        #expect(!about.left)
        #expect(about.leaveFailed)
        #expect(world.directory.feed(for: oldGroup, authorID: me) === feed)
        #expect(feed.outbox.map(\.body) == ["written since"])
    }

    /// An old removal says nothing once a list has the group again.
    @Test func aRefusedLeaveOfAGroupThatCameBackKeepsItsMessages() async throws {
        let world = GroupWorld()
        await world.load()
        world.directory.forget(channels: [oldGroup])
        let about = try await world.about()
        #expect(!about.isGone)
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        _ = try #require(feed.enqueue("not sent"))
        await world.server.update { $0.leave = refusal(403) }
        await about.leave(closing: world.navigation)
        #expect(!about.left)
        #expect(about.leaveFailed)
        #expect(feed.canSend)
        #expect(feed.outbox.map(\.body) == ["not sent"])
    }

    /// A list can lack the group for a moment: what was written there waits, whatever the leave says.
    @Test(arguments: [403, timeout, 500, 404], [false, true])
    func aListWithoutTheGroupDeletesNothing(status: Int, during: Bool) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        _ = try #require(feed.enqueue("not sent"))
        feed.draft = "half a thought"
        await world.server.update {
            $0.leave = refusal(status)
            $0.groups = "[]"
        }
        let gate = await world.server.hold("leave")
        if !during { await world.load() }
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        if during { await world.load() }
        #expect(!feed.canSend)
        await gate.release.raise()
        await leave.value

        #expect(about.leaveFailed)
        #expect(!about.left && !about.isGone)
        #expect(world.navigation.channelID == oldGroup)
        await world.server.update { $0.groups = "[\(group(oldGroup))]" }
        await world.load()
        #expect(world.directory.feed(for: oldGroup, authorID: me) === feed)
        #expect(feed.canSend)
        #expect(feed.outbox.map(\.body) == ["not sent"])
        #expect(feed.draft == "half a thought")
    }

    /// What the server says of the group when a removal came while the leave was out.
    private enum Asked: CaseIterable { case present, notFound, unclear }

    /// Whatever the leave's own answer was, the group itself is asked for.
    @Test(arguments: [204, 404, timeout, 403], Asked.allCases)
    private func aRemovalDuringTheLeaveAsksForTheGroup(status: Int, asked: Asked) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        await leaving(world, status, listed: true)
        await world.server.update {
            $0.groupsStatus = 500
            switch asked {
            case .present: break
            case .notFound: $0.detail = notFound
            case .unclear: $0.detail = refusal(500)
            }
        }
        let gate = await world.server.hold("leave")
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        world.directory.forget(channels: [oldGroup])
        // Its own leave is out: the screen waits for the answer.
        #expect(!about.isGone)
        await gate.release.raise()
        await leave.value
        #expect(await world.transport.count(detailPath) == 1)
        // Only a 204 makes the removal the leave's own event. Else it closes the screen and not the chat.
        if asked == .notFound || (asked == .unclear && status == 204) {
            return await expectOut(world, about, feed)
        }
        #expect(!about.left)
        #expect(about.leaveFailed)
        #expect(about.isGone)
        #expect(world.rows == [oldGroup])
        #expect(world.navigation.channelID == oldGroup)
    }

    /// The first "not found" is from before the return, and nobody answers after the removal that followed.
    @Test func anAnswerOlderThanARemovalNeverClosesTheChat() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        await world.server.update {
            $0.leave = (timeout, "")
            $0.detail = notFound
        }
        let check = await world.server.hold(detailPath)
        let leave = Task { await about.leave(closing: world.navigation) }
        await check.arrived.untilRaised()
        world.directory.forget(channels: [oldGroup])
        await world.server.update { $0.detail = refusal(500) }
        await check.release.raise()
        await leave.value
        #expect(await world.transport.count(detailPath) == 2)
        #expect(!about.left)
        #expect(about.leaveFailed)
        #expect(world.navigation.channelID == oldGroup)
    }

    private enum Written: CaseIterable { case nothing, message, draft, file, edit }

    /// A workspace switch opens the group's composer before any list has the group again.
    @Test(arguments: Written.allCases)
    private func whatIsWrittenAfterARemovalAndASwitchIsKept(written: Written) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        _ = try #require(world.directory.feed(for: oldGroup, authorID: me)?.enqueue("unsent"))
        await world.server.update { $0.detail = refusal(500) }
        let gate = await world.server.hold("leave")
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        world.directory.forget(channels: [oldGroup])
        await world.server.update { $0.groupsStatus = 500 }
        await world.directory.load(workspace: "other")
        await world.load()
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        #expect(feed.canSend)
        switch written {
        case .nothing: break
        case .message: _ = try #require(feed.enqueue("written since"))
        case .draft: feed.setComposerText("typed since", editing: nil)
        case .file: feed.uploads.attach([.bytes("a.txt")])
        case .edit:
            await feed.loadLatest()
            feed.changes.beginEdit(sentMessage)
            try #require(feed.changes.edit != nil)
        }
        await gate.release.raise()
        await leave.value

        #expect(about.left == (written == .nothing))
        #expect(world.navigation.channelID == (written == .nothing ? nil : oldGroup))
        guard written != .nothing else { return }
        #expect(world.directory.feed(for: oldGroup, authorID: me) === feed)
        #expect(feed.outbox.map(\.body) == (written == .message ? ["written since"] : []))
        #expect(feed.draft == (written == .draft ? "typed since" : ""))
        #expect(feed.uploads.items.count == (written == .file ? 1 : 0))
        #expect((feed.changes.edit != nil) == (written == .edit))
    }

    private enum Between: CaseIterable { case nothing, removed, listed, sent, typed, read }

    private func happens(_ what: Between, _ world: GroupWorld) async throws {
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        switch what {
        case .nothing: break
        case .removed: world.directory.forget(channels: [oldGroup])
        case .listed:
            await world.load()
            await world.server.update { $0.groups = "[\(group(oldGroup))]" }
            await world.load()
            await world.server.update { $0.groups = "[]" }
        case .sent: _ = try #require(feed.enqueue("written since"))
        case .read: #expect(await feed.loadLatest())
        case .typed: feed.setComposerText(feed.composerText + "typed since", editing: nil)
        }
    }

    /// What happens while the POST and then the first GET are out, with every answer. The last answer
    /// that nothing overtook decides; without one, a 204 does if nothing came but the removal.
    @Test(arguments: Between.allCases, Between.allCases)
    private func everyOrderOfAnswersAndEvents(first: Between, second: Between) async throws {
        // Nothing can be written in a removed group.
        if first == .removed, second == .sent || second == .typed { return }
        let present = await GroupServer().detail
        let gets: [(inGroup: Bool?, answer: (Int, String))] = [(true, present), (false, notFound), (nil, refusal(500))]
        for (post, answer) in [(204, ""), notFound, (timeout, "")].enumerated() {
            for one in gets {
                for two in gets {
                    let world = GroupWorld()
                    let about = try await world.about()
                    _ = try #require(world.directory.feed(for: oldGroup, authorID: me)?.enqueue("unsent"))
                    await world.server.update {
                        $0.leave = answer
                        $0.detail = one.answer
                        $0.groups = "[]"
                    }
                    let asks = post == 2 || first != .nothing
                    let posting = await world.server.hold("leave")
                    let checking = await world.server.hold(detailPath)
                    let leave = Task { await about.leave(closing: world.navigation) }
                    await posting.arrived.untilRaised()
                    try await happens(first, world)
                    await posting.release.raise()
                    if asks {
                        await checking.arrived.untilRaised()
                        // Never asked: one long wait says it, not one for each case.
                        try #require(await checking.arrived.raised > 0)
                        try await happens(second, world)
                        await world.server.update { $0.detail = two.answer }
                        await checking.release.raise()
                    }
                    await leave.value

                    // "In the group" ends it, whatever came since.
                    let once = second == .nothing || one.inGroup == true
                    let decided = !asks ? false : once ? one.inGroup : two.inGroup
                    let seen = asks ? [first, second] : [first]
                    let out =
                        decided == false
                        || (decided == nil && post == 0 && seen.allSatisfy { $0 == .nothing || $0 == .removed })
                    var bodies = ["unsent"]
                    var draft = ""
                    for event in seen {
                        if event == .removed { (bodies, draft) = ([], "") }
                        if event == .sent { bodies.append("written since") }
                        if event == .typed { draft += "typed since" }
                    }
                    if out { (bodies, draft) = ([], "") }
                    let order: Comment = "post \(post), gets \(String(describing: one.inGroup)) \(String(describing: two.inGroup))"
                    #expect(about.left == out, order)
                    #expect(about.leaveFailed == !out, order)
                    #expect(world.navigation.channelID == (out ? nil : oldGroup), order)
                    #expect(world.rows.isEmpty == out, order)
                    #expect(await world.transport.count(detailPath) == (!asks ? 0 : once ? 1 : 2), order)
                    let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
                    #expect(feed.outbox.map(\.body) == bodies, order)
                    #expect(feed.draft == draft, order)
                }
            }
        }
    }

    private enum Event: CaseIterable {
        case nothing, listWithout, listWith, details, messages, search, savedList, live, removed, returned
        case sent, delivered, retried, typed, file, edited
        case secondWindow, otherWorkspace, signedOut

        var writes: Bool { [.sent, .delivered, .retried, .typed, .file, .edited].contains(self) }
    }

    private struct OnDevice: Equatable {
        let bodies: [String]
        let draft: String
        let files: Int
        let edit: String?

        @MainActor init(_ world: GroupWorld) {
            let feed = world.directory.feed(for: oldGroup, authorID: me)
            bodies = world.outbox.messages(in: oldGroup).map(\.body)
            draft = feed?.draft ?? ""
            files = feed?.uploads.items.count ?? 0
            edit = feed?.changes.edit?.text
        }
    }

    /// Whether the event is a change of the membership, and whether a 204 stands all the same.
    private func happens(
        _ event: Event, _ world: GroupWorld, _ about: GroupAbout, answered inGroup: Bool?, posted post: Int
    ) async throws -> (changes: Bool, plain: Bool) {
        func list(_ groups: String, _ slug: String = "team") async {
            await world.server.update { $0.groups = groups }
            await world.directory.load(workspace: slug)
            await world.server.update { $0.groups = "[]" }
        }
        let with = "[\(group(oldGroup))]"
        if event == .signedOut {
            await GroupInterruption.signedOut.happen(world, nil)
            return (false, false)
        }
        let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
        switch event {
        case .nothing, .signedOut: return (false, true)
        case .listWithout:
            await list("[]")
            return (false, true)
        case .otherWorkspace:
            await list("[]", "other")
            return (false, true)
        case .removed:
            world.directory.forget(channels: [oldGroup])
            return (true, true)
        case .returned:
            world.directory.forget(channels: [oldGroup])
            await list(with)
        case .listWith: await list(with)
        case .details:
            let detail = await world.server.detail
            await world.server.update { $0.detail = (200, GroupServer.present) }
            await about.load()
            await world.server.update { $0.detail = detail }
        case .messages: #expect(await feed.loadLatest())
        case .search:
            world.directory.search?.text = "sent"
            await world.directory.search?.submit()?.value
        case .savedList: await world.directory.savedMessages()?.load()
        case .live: await realtime(world).handle(liveMessage(2))
        case .sent: _ = try #require(feed.enqueue("written since"))
        case .delivered: await feed.deliver(try #require(feed.enqueue("written since")))
        case .retried: #expect(feed.prepareRetry(try #require(feed.outbox.first).clientMsgId))
        case .typed: feed.draft = "typed since"
        case .file: feed.uploads.attach([.bytes("a.txt")])
        case .edited:
            await feed.loadLatest()
            feed.changes.beginEdit(sentMessage)
            #expect(feed.changes.edit != nil)
        case .secondWindow:
            let second = try #require(GroupAbout(directory: world.directory, channelID: oldGroup))
            let out = post != 2 || inGroup == false
            if out { await world.server.update { $0.groups = "[]" } }
            await second.leave(closing: AppNavigation())
            #expect(second.left == out)
            // That the reader is in, it says to both; what it deleted is a removal.
            return (out || inGroup == true, inGroup != true || out)
        }
        return (true, false)
    }

    /// Every event at every wait of a leave: the POST, the first question, the second. The waits before are
    /// passed by a removal or by a list that has the group. What is on the device goes only with "left".
    @Test(arguments: Event.allCases, 0..<3)
    private func everyEventAtEveryWait(event: Event, wait: Int) async throws {
        let gets: [(inGroup: Bool?, answer: (Int, String))] = [
            (true, (200, GroupServer.present)), (false, notFound), (nil, refusal(500)),
        ]
        for passed in [Event.removed, .listWith] where wait > 0 || passed == .removed {
            // Nothing can be written in a removed group, and it has no message to press Retry on.
            if wait > 0, passed == .removed, event.writes { continue }
            for (post, answer) in [(204, ""), notFound, (timeout, "")].enumerated() {
                for get in gets {
                    let world = GroupWorld()
                    let about = try await world.about()
                    let feed = try #require(world.directory.feed(for: oldGroup, authorID: me))
                    await feed.deliver(try #require(feed.enqueue("unsent")))
                    await world.server.update {
                        $0.leave = answer
                        $0.detail = get.answer
                        $0.stores = true
                    }
                    var gate = await world.server.hold("leave")
                    let leave = Task { await about.leave(closing: world.navigation) }
                    var here = OnDevice(world)
                    var (inGroup, plain, asked) = (post == 2 ? nil : false as Bool?, post == 0, 0)
                    var overtaken = false
                    var others = 0
                    for step in 0..<3 {
                        await gate.arrived.untilRaised()
                        // Never asked: one long wait says it, not one for each case.
                        try #require(await gate.arrived.raised > 0)
                        let before = await world.transport.count(detailPath)
                        let what: Event = step < wait ? passed : step == wait ? event : .nothing
                        let (changes, stands) = try await happens(what, world, about, answered: get.inGroup, posted: post)
                        others += await world.transport.count(detailPath) - before
                        here = OnDevice(world)
                        if step > 0 { inGroup = get.inGroup }
                        overtaken = changes
                        plain = plain && stands
                        // The group itself said that the reader is in: nothing goes, whatever came since.
                        let isKept = step > 0 && inGroup == true
                        let asks = step < 2 && !isKept && (overtaken || (step == 0 && inGroup == nil)) && what != .signedOut
                        let next = await world.server.hold(detailPath)
                        await gate.release.raise()
                        guard asks else {
                            // One request too many fails the count below instead of waiting here.
                            await next.release.raise()
                            break
                        }
                        asked += 1
                        gate = next
                    }
                    await leave.value

                    let order: Comment = "passed \(passed), post \(post), in the group \(String(describing: get.inGroup))"
                    #expect(await world.transport.count(detailPath) == asked + others, order)
                    guard event != .signedOut || asked < wait else {
                        #expect(!about.left && !about.leaveFailed, order)
                        #expect(world.outbox.messages(in: oldGroup).map(\.body) == here.bodies, order)
                        continue
                    }
                    let out = (inGroup == false && !overtaken) || (inGroup != true && plain)
                    #expect(about.left == out, order)
                    #expect(about.leaveFailed == !out, order)
                    #expect(world.navigation.channelID == (out ? nil : oldGroup), order)
                    if out {
                        #expect(OnDevice(world) == OnDevice(GroupWorld()), order)
                    } else {
                        #expect(OnDevice(world) == here, order)
                    }
                }
            }
        }
    }

    @Test func aSecondLeaveWhileOneIsOutSendsNothing() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        await leaving(world, 204)
        let gate = await world.server.hold("leave")
        let first = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        #expect(about.leaving)
        await about.leave(closing: world.navigation)
        await gate.release.raise()
        await first.value
        #expect(await world.transport.count(leavePath) == 1)
    }

    @Test func aRemovalFromElsewhereClosesTheScreen() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        #expect(!about.isGone)
        world.directory.forget(channels: [oldGroup])
        #expect(about.isGone)
    }

    @Test(arguments: GroupInterruption.signIns, [204, 404, timeout, 403])
    private func aLateLeaveChangesNothingAfterTheSignIn(interruption: GroupInterruption, status: Int) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        await leaving(world, status)
        let gate = await world.server.hold("leave")
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        await interruption.happen(world, nil)
        let requests = await world.transport.sent.count
        let rows = world.rows
        await gate.release.raise()
        await leave.value

        #expect(!about.left)
        #expect(!about.leaveFailed)
        #expect(world.navigation.channelID == oldGroup)
        #expect(world.rows == rows)
        #expect(await world.transport.sent.count == requests)
    }

    @Test(arguments: GroupInterruption.signIns)
    private func theCheckAfterALostAnswerCanBeOvertaken(interruption: GroupInterruption) async throws {
        let world = GroupWorld()
        let about = try await world.about()
        await leaving(world, timeout)
        let gate = await world.server.hold(detailPath)
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        await interruption.happen(world, nil)
        await gate.release.raise()
        await leave.value
        #expect(!about.left)
        #expect(!about.leaveFailed)
        #expect(world.navigation.channelID == oldGroup)
    }

    @Test func anotherSignInSendsNoLeave() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        await GroupInterruption.anotherSignIn.happen(world, nil)
        await about.leave(closing: world.navigation)
        await about.load()
        #expect(await world.transport.count(leavePath) == 0)
        #expect(await world.transport.count(detailPath) == 0)
        #expect(!about.leaveFailed && !about.loadFailed)
    }

    @Test func itLeavesInItsOwnWorkspaceAndReloadsTheOneShown() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let gate = await world.server.hold("leave")
        let leave = Task { await about.leave(closing: world.navigation) }
        await gate.arrived.untilRaised()
        await world.server.update { $0.groups = "[]" }
        await world.directory.load(workspace: "other")
        world.navigation.open(channel: newDirect)
        await gate.release.raise()
        await leave.value

        #expect(about.left)
        #expect(await world.transport.count(leavePath) == 1)
        #expect(world.directory.workspaceSlug == "other")
        #expect(world.directory.isRemoved(oldGroup))
        // Another channel on screen stays there.
        #expect(world.navigation.channelID == newDirect)
    }

    @Test func aListAskedForBeforeTheLeaveDoesNotBringTheGroupBack() async throws {
        let world = GroupWorld()
        let about = try await world.about()
        let gate = await world.server.hold(groupsPath)
        let stale = Task { await world.load() }
        await gate.arrived.untilRaised()
        await leaving(world, 204)
        await about.leave(closing: world.navigation)
        await gate.release.raise()
        await stale.value
        #expect(world.rows.isEmpty)
    }
}
