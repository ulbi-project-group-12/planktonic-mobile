import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let me = "00000000-0000-4000-8000-00000000000a"
private let grace = "00000000-0000-4000-8000-000000000002"
private let linus = "00000000-0000-4000-8000-000000000003"
private let secret = "0190f5c4-0000-7000-8000-0000000000c1"
private let open = "0190f5c4-0000-7000-8000-0000000000c2"
private let inviteID = "0190f5c4-0000-7000-8000-0000000000f1"
private let base = "/api/workspaces/team/channels/\(secret)"
private let membersPath = "\(base)/members"
private let invitesPath = "\(base)/invites"
private let invitePath = "\(invitesPath)/\(inviteID)"
private let acceptPath = "\(invitePath)/accept"
private let removePath = "\(membersPath)/\(grace)"
private let leavePath = "\(base)/leave"
private let projectsPath = "/api/workspaces/team/projects"
private let workspacesPath = "/api/workspaces"
private let site = URL(string: "https://app.example.com")!

/// The status that makes the transport throw: the answer never comes.
private let timeout = 0
/// The request cannot leave the device.
private let offline = -1

private func refusal(_ status: Int, _ code: String? = nil) -> (Int, String) {
    (status, #"{"statusCode":\#(status),\#(code.map { #""code":"\#($0)","# } ?? "")"message":"No"}"#)
}

private let channelGone = refusal(404, "channel.not_found")

private func member(_ id: String, _ name: String, admin: Bool = false, removable: Bool = false) -> String {
    #"{"userId":"\#(id)","name":"\#(name)","role":"\#(admin ? "ADMIN" : "MEMBER")","canRemove":\#(removable)}"#
}

private func roster(_ members: [String], candidates: [(String, String)]? = nil) -> (Int, String) {
    let people = (candidates ?? []).map { #"{"userId":"\#($0.0)","name":"\#($0.1)"}"# }
    return (
        200,
        #"{"canInvite":\#(candidates != nil),"inviteCandidates":[\#(people.joined(separator: ","))],"members":[\#(members.joined(separator: ","))]}"#
    )
}

private let asAdmin = roster(
    [member(me, "Ada", admin: true), member(grace, "Grace", removable: true)], candidates: [(linus, "Linus")])
private let asMember = roster([member(me, "Ada"), member(grace, "Grace", admin: true)])
private let withLinus = roster(
    [
        member(me, "Ada", admin: true), member(grace, "Grace", removable: true),
        member(linus, "Linus", removable: true),
    ], candidates: [])
private let withoutGrace = roster([member(me, "Ada", admin: true)], candidates: [(grace, "Grace"), (linus, "Linus")])

private func pending(_ id: String = inviteID, _ person: String = linus) -> String {
    #"{"id":"\#(id)","recipientId":"\#(person)","recipientName":"Linus","expiresAt":"2027-01-02T10:00:00.000Z"}"#
}
private let onePending = (200, "[\(pending())]")
private let nonePending = (200, "[]")
private let made = (201, #"{"id":"\#(inviteID)","recipientId":"\#(linus)","expiresAt":"2027-01-02T10:00:00.000Z"}"#)
private let theChannel = #""id":"\#(secret)","name":"secret","description":"","type":"PRIVATE","archivedAt":null"#

private let ownID = "0190f5c4-0000-7000-9000-000000000001"
/// The history of the public channel: one message of the reader's.
private let ownMessage =
    #"{"messages":[{"id":"\#(ownID)","seq":"1","channelId":"\#(open)","authorId":"\#(me)","clientMsgId":"\#(ownID)","body":"sent","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}],"hasMore":false}"#

/// Answers by "METHOD path"; a held request waits until the test lets it go.
private actor ChannelServer {
    var answers: [String: (Int, String)] = [
        "GET \(membersPath)": asAdmin,
        "GET \(invitesPath)": nonePending,
        "GET \(base)": (200, "{\(theChannel),\"canManageChannel\":true}"),
        // The reader is in the workspace: asked before a channel is taken for lost.
        "GET /api/workspaces/team": (
            200,
            #"{"id":"0190f5c4-0000-7000-8000-000000000001","name":"Team","slug":"team","role":"MEMBER","canCreateProject":false}"#
        ),
        "GET \(workspacesPath)": (
            200,
            #"[{"id":"0190f5c4-0000-7000-8000-000000000001","name":"Team","slug":"team"},{"id":"0190f5c4-0000-7000-8000-000000000002","name":"Side","slug":"side"}]"#
        ),
    ]
    var lists = true
    var listsChannel = true
    private(set) var sent: [String] = []
    private(set) var bodies: [String] = []
    private var held: [String: (arrived: Flag, release: Flag)] = [:]

    subscript(_ key: String) -> (Int, String)? {
        get { answers[key] }
    }

    func set(_ key: String, _ answer: (Int, String)) { answers[key] = answer }
    func update(_ change: @Sendable (isolated ChannelServer) -> Void) { change(self) }

    func hold(_ key: String) -> (arrived: Flag, release: Flag) {
        let gate = (arrived: Flag(), release: Flag())
        held[key] = gate
        return gate
    }

    func count(_ key: String) -> Int { sent.filter { $0 == key }.count }

    func answer(_ key: String, _ body: String) async -> (Int, String) {
        sent.append(key)
        if !body.isEmpty { bodies.append(body) }
        // Read before the wait: a held answer says what was true when it was asked.
        let answer = answers[key] ?? listing(key) ?? refusal(404)
        if let gate = held.removeValue(forKey: key) {
            await gate.arrived.raise()
            await gate.release.untilRaised()
        }
        return answer
    }

    private func listing(_ key: String) -> (Int, String)? {
        guard key.hasPrefix("GET /api/workspaces/") else {
            if key.hasPrefix("GET /api/channels/\(open)/messages") { return (200, ownMessage) }
            // Of the feed and of the question whether a channel is lost.
            guard key.hasPrefix("GET /api/channels/\(secret)/messages") else { return nil }
            return listsChannel ? (200, #"{"messages":[],"hasMore":false}"#) : channelGone
        }
        if key.hasSuffix("/direct-messages") || key.hasSuffix("/group-conversations") { return (200, "[]") }
        guard lists else { return refusal(500) }
        if key.hasSuffix("/projects") {
            return (
                200,
                #"[{"id":"0190f5c4-0000-7000-8000-0000000000b1","key":"PRJ","name":"Project","description":"","archivedAt":null,"canCreateChannel":true,"canEditProject":false,"canManageMembers":false}]"#
            )
        }
        guard key.hasSuffix("/projects/PRJ/channels") else { return nil }
        func row(_ id: String, _ name: String, _ type: String) -> String {
            #"{"id":"\#(id)","name":"\#(name)","description":"","type":"\#(type)","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}"#
        }
        let rows = [row(open, "general", "PUBLIC")] + (listsChannel ? [row(secret, "secret", "PRIVATE")] : [])
        return (200, "[\(rows.joined(separator: ","))]")
    }
}

private struct MethodTransport: ClientTransport {
    let server: ChannelServer

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        try Task.checkCancellation()
        var text = ""
        if let body { text = String(decoding: try await Data(collecting: body, upTo: 1 << 20), as: UTF8.self) }
        let (status, answer) = await server.answer(
            "\(request.method.rawValue) \(request.path ?? "")", text.filter { !$0.isWhitespace })
        if status == timeout { throw URLError(.timedOut) }
        if status == offline { throw URLError(.notConnectedToInternet) }
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, answer.isEmpty ? nil : HTTPBody(Data(asOfApi(status, answer).utf8)))
    }
}

@MainActor
private struct ChannelWorld {
    let server = ChannelServer()
    let tokens: InMemoryTokenStore
    let directory: ChannelDirectory
    let workspaces: WorkspaceStore
    let outbox: Outbox
    let navigation = AppNavigation()

    /// [current]: the workspace kept from an earlier launch.
    init(signedIn: Bool = true, current: String? = nil) {
        tokens = InMemoryTokenStore(signedIn ? SessionTokens(accessToken: "a1", refreshToken: "r1") : nil)
        let session: SessionClient = client(MethodTransport(server: server), tokens)
        let outbox = Outbox(client: session.current, accountID: me, clock: ManualClock())
        self.outbox = outbox
        directory = ChannelDirectory(client: session, outbox: { outbox }, clock: ManualClock())
        let defaults = InMemoryDefaults()
        defaults.set(current, forKey: "workspace.current")
        workspaces = WorkspaceStore(client: session, defaults: defaults)
    }

    func load() async {
        await directory.load(workspace: "team")
        navigation.shows(workspace: "team")
        navigation.open(channel: secret)
    }

    /// The screen over the open private channel, read once.
    func about(_ id: String = secret) async throws -> ChannelAbout {
        await load()
        let about = try #require(ChannelAbout(directory: directory, channelID: id, site: site))
        await about.load()
        return about
    }

    func feed() throws -> MessageFeed { try #require(directory.feed(for: secret, authorID: me)) }

    /// "team" is chosen, its lists are there and the link is open.
    func invited(_ slug: String = "team") async throws -> ChannelInvitation {
        await workspaces.load()
        await directory.load(workspace: "team")
        navigation.shows(workspace: "team")
        workspaces.open(channelInvite: .channelInvite(workspaceSlug: slug, channelId: secret, inviteId: inviteID))
        return try invitation()
    }

    func invitation() throws -> ChannelInvitation {
        ChannelInvitation(invite: try #require(workspaces.channelInvite), workspaces: workspaces, directory: directory)
    }

    func signOut() {
        tokens.save(nil)
        workspaces.reset()
        directory.reset()
    }

    func signIn() { tokens.save(SessionTokens(accessToken: "b1", refreshToken: "b2")) }

    func realtime() -> RealtimeStore {
        RealtimeStore(
            apiBaseURL: site, directory: directory, connector: FakeConnector([]), currentUserID: { me },
            token: { "a1" }, refreshToken: {})
    }

    var rows: [String] { directory.projects.flatMap(\.channels).map(\.id) }

    /// Lets what was started without being waited for come to its end.
    func settled(_ done: () async -> Bool) async {
        for _ in 0..<2_000 where !(await done()) { try? await Task.sleep(for: .milliseconds(5)) }
    }
}

private func channelEvent(_ name: String) -> SocketEvent {
    let body = name == "channel:removed"
        ? #"{"channelIds":["\#(secret)"]}"# : #"{"workspaceSlug":"team","channelId":"\#(secret)"}"#
    return SocketEvent(payload: #"["\#(name)",\#(body)]"#)!
}

private enum Ending: CaseIterable {
    case signedOut, anotherSignIn, otherWorkspace

    @MainActor func happen(_ world: ChannelWorld) async {
        switch self {
        case .signedOut: world.signOut()
        case .anotherSignIn: world.signIn()
        case .otherWorkspace: await world.directory.load(workspace: "side")
        }
    }
}

@MainActor
struct ChannelAboutTests {
    @Test func theLinkIsTheWebsWithEachPartEncoded() {
        #expect(
            ChannelInviteLink.url(site: site, slug: "my-team", channelID: secret, inviteID: inviteID)?.absoluteString
                == "https://app.example.com/channel-invite/my-team/\(secret)/\(inviteID)")
        let odd = ChannelInviteLink.url(
            site: URL(string: "https://app.example.com/")!, slug: "a/b?c", channelID: "x", inviteID: "y z")
        #expect(odd?.absoluteString == "https://app.example.com/channel-invite/a%2Fb%3Fc/x/y%20z")
        // The app reads back what it writes.
        #expect(
            odd.map { AppDestination(url: $0, host: "app.example.com") }
                == .channelInvite(workspaceSlug: "a/b?c", channelId: "x", inviteId: "y z"))
    }

    // MARK: Reading

    @Test func anAdminSeesTheMembersTheCandidatesAndTheInvitations() async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", onePending)
        let about = try await world.about()
        #expect(about.members?.map(\.name) == ["Ada", "Grace"])
        #expect(about.members?.map(\.isAdmin) == [true, false])
        #expect(about.members?.map(\.canRemove) == [false, true])
        #expect(about.candidates?.map(\.id) == [linus])
        #expect(about.invitations?.map(\.recipientName) == ["Linus"])
        #expect(about.isInvited(linus))
        #expect(about.isPrivate)
        #expect(about.exit != nil)
    }

    @Test func aMemberSeesNoInvitationsAndTheyAreNotAskedFor() async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(membersPath)", asMember)
        let about = try await world.about()
        #expect(about.members?.count == 2)
        #expect(about.candidates == nil)
        #expect(about.invitations == nil)
        #expect(await world.server.count("GET \(invitesPath)") == 0)
        await about.remove(grace)
        await about.invite(linus)
        #expect(await world.server.count("DELETE \(removePath)") == 0)
        #expect(await world.server.count("POST \(invitesPath)") == 0)
    }

    /// Leaving a public one is answered with "not found", which would delete what is unsent there.
    @Test func aPublicChannelHasMembersAndNoLeave() async throws {
        let world = ChannelWorld()
        await world.server.set("GET /api/workspaces/team/channels/\(open)/members", asMember)
        let about = try await world.about(open)
        #expect(!about.isPrivate)
        #expect(about.exit == nil)
        #expect(about.members?.count == 2)
    }

    @Test func onlyAListedChannelOfAProjectHasTheScreen() async throws {
        let world = ChannelWorld()
        await world.load()
        #expect(ChannelAbout(directory: world.directory, channelID: inviteID, site: site) == nil)
    }

    @Test(arguments: [500, timeout, offline])
    func aFailedReadKeepsWhatIsShown(status: Int) async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(membersPath)", refusal(status))
        let about = try await world.about()
        #expect(about.loadFailed)
        #expect(about.members == nil)
        await world.server.set("GET \(membersPath)", asAdmin)
        await about.load()
        #expect(!about.loadFailed)
        await world.server.set("GET \(membersPath)", refusal(status))
        await world.server.set("GET \(invitesPath)", refusal(status))
        await about.load()
        #expect(about.loadFailed)
        #expect(about.members?.count == 2)
        #expect(!about.isRefused)
    }

    @Test func invitationsThatFailKeepTheRestAndCanBeReadAgain() async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", refusal(500))
        let about = try await world.about()
        #expect(about.invitationsFailed)
        #expect(about.members?.count == 2)
        await world.server.set("GET \(invitesPath)", onePending)
        await about.load()
        #expect(!about.invitationsFailed)
        #expect(about.invitations?.count == 1)
    }

    /// The members are read again after a refusal of the workspace, the invitations are not: who was invited, and the link
    /// of the one just made, wait for a read of their own (UL-1099).
    @Test func invitationsOfBeforeARefusalWaitForTheirOwnRead() async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", onePending)
        await world.server.set("POST \(invitesPath)", made)
        let about = try await world.about()
        await about.invite(linus)
        #expect(about.invitations?.count == 1 && about.created != nil)
        world.directory.workspaceRefused(to: try #require(world.directory.requestTicket()), askedAt: SavedOrder.next())
        await world.directory.load(workspace: "team")
        #expect(about.needsRead)
        await world.server.set("GET \(invitesPath)", refusal(503))
        await about.load()
        #expect(about.members?.count == 2 && about.invitationsFailed && about.invitations == nil && about.created == nil)
        await world.server.set("GET \(invitesPath)", onePending)
        await about.load()
        #expect(about.invitations?.count == 1 && !about.invitationsFailed)
        // Any other failure keeps them.
        await world.server.set("GET \(invitesPath)", refusal(503))
        await about.load()
        #expect(about.invitations?.count == 1 && about.invitationsFailed)
    }

    /// Nothing of the channel shows, and the lists are read once, however often it is refused.
    @Test(arguments: [refusal(403), refusal(404), channelGone], [false, true])
    func aRefusedChannelShowsNothingUntilALaterRead(answer: (Int, String), byInvitations: Bool) async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", onePending)
        let about = try await world.about()
        let lists = await world.server.count("GET \(projectsPath)")
        // 403 of the invitations is about the right only.
        let key = byInvitations && answer.0 == 404 ? "GET \(invitesPath)" : "GET \(membersPath)"
        let before = await world.server[key]
        await world.server.set(key, answer)
        await about.load()
        await about.load()
        #expect(about.isRefused)
        #expect(about.members == nil)
        #expect(about.candidates == nil)
        #expect(about.invitations == nil)
        await world.settled { await world.server.count("GET \(projectsPath)") > lists }
        await about.load()
        #expect(await world.server.count("GET \(projectsPath)") == lists + 1)

        await world.server.set(key, try #require(before))
        await about.load()
        #expect(!about.isRefused)
        #expect(about.members?.count == 2)
        #expect(about.invitations?.count == 1)
    }

    /// Demoted between the two answers: asked for once more, never in a loop.
    @Test(arguments: [false, true])
    func refusedInvitationsTakeTheRights(rosterFollows: Bool) async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", onePending)
        let about = try await world.about()
        let reads = await world.server.count("GET \(membersPath)")
        let gate = await world.server.hold("GET \(invitesPath)")
        await world.server.set("GET \(invitesPath)", refusal(403, "channel.invite_forbidden"))
        let load = Task { await about.load() }
        await gate.arrived.untilRaised()
        if rosterFollows { await world.server.set("GET \(membersPath)", asMember) }
        await gate.release.raise()
        await load.value
        #expect(about.candidates == nil)
        #expect(about.invitations == nil)
        #expect(about.members?.contains(where: \.canRemove) == false)
        #expect(about.members?.first?.isAdmin == !rosterFollows)
        #expect(await world.server.count("GET \(membersPath)") == reads + 2)
        #expect(!about.isRefused)
    }

    @Test(arguments: Ending.allCases, ["GET \(membersPath)", "GET \(invitesPath)", "POST \(invitesPath)"])
    private func aLateAnswerChangesNothing(ending: Ending, held: String) async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        await world.server.set("GET \(membersPath)", withLinus)
        await world.server.set("GET \(invitesPath)", onePending)
        await world.server.set("POST \(invitesPath)", made)
        let gate = await world.server.hold(held)
        let work = Task { if held.hasPrefix("POST") { await about.invite(linus) } else { await about.load() } }
        await gate.arrived.untilRaised()
        await ending.happen(world)
        let sent = await world.server.sent.count
        await gate.release.raise()
        await work.value
        #expect(about.invitations?.isEmpty == true)
        #expect(about.created == nil)
        #expect(about.failure == nil)
        #expect(about.working == nil)
        if held != "GET \(invitesPath)" { #expect(about.members?.count == 2) }
        await about.load()
        await about.invite(linus)
        #expect(await world.server.sent.count == sent)
    }

    @Test(arguments: ["channel:changed", "channel:updated", "reconnect"])
    func somethingChangedElsewhereAsksForAnotherRead(event: String) async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        let before = about.changesElsewhere
        if event == "reconnect" { world.directory.noteReconnected() } else { await world.realtime().handle(channelEvent(event)) }
        #expect(about.changesElsewhere > before)
    }

    @Test func aReadAskedForDuringAnotherFollowsIt() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        let gate = await world.server.hold("GET \(membersPath)")
        let first = Task { await about.load() }
        await gate.arrived.untilRaised()
        let reads = await world.server.count("GET \(membersPath)")
        await world.server.set("GET \(membersPath)", withLinus)
        let more = (0..<3).map { _ in Task { await about.load() } }
        await Task.yield()
        for _ in 0..<20 { await Task.yield() }
        await gate.release.raise()
        await first.value
        for task in more { await task.value }
        #expect(about.members?.count == 3)
        #expect(await world.server.count("GET \(membersPath)") == reads + 1)
    }

    @Test func aRemovalOfTheReaderClosesTheScreen() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        await world.server.update { $0.listsChannel = false }
        #expect(!about.isOver)
        await world.realtime().handle(channelEvent("channel:removed"))
        #expect(about.isOver)
        let sent = await world.server.count("GET \(membersPath)")
        await about.load()
        #expect(await world.server.count("GET \(membersPath)") == sent)
    }

    // MARK: Inviting

    @Test func anInvitationGivesItsLink() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        await world.server.set("POST \(invitesPath)", made)
        await world.server.set("GET \(invitesPath)", onePending)
        await about.invite(linus)
        #expect(await world.server.bodies == [#"{"recipientId":"\#(linus)"}"#])
        let created = try #require(about.created)
        #expect(created.recipientName == "Linus")
        #expect(
            about.link(of: created.id)?.absoluteString
                == "https://app.example.com/channel-invite/team/\(secret)/\(inviteID)")
        #expect(about.invitations?.map(\.id) == [inviteID])
        #expect(about.failure == nil)

        // Accepted or revoked elsewhere: the link goes with the next list.
        await world.server.set("GET \(invitesPath)", nonePending)
        await about.load()
        #expect(about.created == nil)
    }

    @Test func aSecondChangeWhileOneIsOutSendsNothing() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        await world.server.set("POST \(invitesPath)", made)
        let gate = await world.server.hold("POST \(invitesPath)")
        let invite = Task { await about.invite(linus) }
        await gate.arrived.untilRaised()
        #expect(about.working == .init(action: .invite, id: linus))
        await about.invite(linus)
        await about.remove(grace)
        await gate.release.raise()
        await invite.value
        #expect(await world.server.count("POST \(invitesPath)") == 1)
        #expect(await world.server.count("DELETE \(removePath)") == 0)
        #expect(about.working == nil)
    }

    @Test(arguments: [
        (refusal(409, "channel.invite_already_member"), ChannelAbout.Reason.alreadyMember, 1),
        (refusal(404, "channel.invite_recipient_not_found"), .recipientGone, 1),
        (refusal(403, "channel.invite_forbidden"), .notAllowed, 1),
        (refusal(400), .failed, 1), (refusal(429), .rateLimited, 0), ((offline, ""), .offline, 0),
    ])
    func aRefusedInvitationSaysWhy(answer: (Int, String), reason: ChannelAbout.Reason, reads: Int) async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        let before = await world.server.count("GET \(membersPath)")
        await world.server.set("POST \(invitesPath)", answer)
        await about.invite(linus)
        #expect(about.failure == .init(action: .invite, reason: reason))
        #expect(about.created == nil)
        #expect(await world.server.count("POST \(invitesPath)") == 1)
        #expect(await world.server.count("GET \(membersPath)") == before + reads)
    }

    /// The right is gone at once, also when nothing can be read; a later read decides.
    @Test(arguments: ["invite", "revoke", "remove"])
    func aForbiddenChangeTakesTheControlsAway(action: String) async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", onePending)
        let about = try await world.about()
        await world.server.set("GET \(membersPath)", refusal(500))
        for key in ["POST \(invitesPath)", "DELETE \(invitePath)", "DELETE \(removePath)"] {
            await world.server.set(key, refusal(403, "channel.member_remove_forbidden"))
        }
        switch action {
        case "invite": await about.invite(linus)
        case "revoke": await about.revoke(inviteID)
        default: await about.remove(grace)
        }
        #expect(about.failure?.reason == .notAllowed)
        #expect(about.candidates == nil)
        #expect(about.invitations == nil)
        #expect(about.members?.contains(where: \.canRemove) == false)
        await world.server.set("GET \(membersPath)", asAdmin)
        await about.load()
        #expect(about.candidates != nil)
        #expect(about.invitations?.count == 1)
    }

    /// An answer from before the refusal does not bring the rights back.
    @Test func aReadFromBeforeARefusalIsDropped() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        let old = await world.server.hold("GET \(membersPath)")
        let read = Task { await about.load() }
        await old.arrived.untilRaised()
        await world.server.set("GET \(membersPath)", refusal(500))
        await world.server.set("POST \(invitesPath)", refusal(403, "channel.invite_forbidden"))
        let invite = Task { await about.invite(linus) }
        await world.settled { about.failure != nil }
        #expect(about.candidates == nil)
        // The read after it fails, so nothing hides what the old answer did.
        await old.release.raise()
        await read.value
        await invite.value
        #expect(about.candidates == nil)
        #expect(about.members?.contains { $0.canRemove } == false)
        #expect(about.loadFailed)
    }

    /// "Channel not found" to any request of the screen closes the channel's feed, until its own read. The right to a change
    /// alone does not.
    @Test(arguments: ["GET \(invitesPath)", "POST \(invitesPath)", "DELETE \(invitePath)", "DELETE \(removePath)"], [true, false])
    func aRefusalClosesTheFeed(key: String, isLoss: Bool) async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", onePending)
        let about = try await world.about()
        let feed = try world.feed()
        await world.server.set(key, isLoss ? channelGone : refusal(403, "channel.invite_forbidden"))
        switch key {
        case "GET \(invitesPath)": await about.load()
        case "POST \(invitesPath)": await about.invite(linus)
        case "DELETE \(invitePath)": await about.revoke(inviteID)
        default: await about.remove(grace)
        }
        #expect(feed.closings == (isLoss ? 1 : 0))
    }

    @Test(arguments: ["POST \(invitesPath)", "DELETE \(invitePath)", "DELETE \(removePath)"])
    func aChangeInAChannelThatIsGoneShowsNothingMore(key: String) async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", onePending)
        let about = try await world.about()
        let feed = try world.feed()
        await world.server.set(key, channelGone)
        await world.server.set("GET \(membersPath)", channelGone)
        await world.server.update { $0.listsChannel = false }
        if key.hasPrefix("POST") {
            await about.invite(linus)
        } else if key.hasSuffix(inviteID) {
            await about.revoke(inviteID)
        } else {
            await about.remove(grace)
        }
        #expect(about.isRefused)
        #expect(about.members == nil)
        #expect(about.failure == nil)
        // The lists lack it, the channel itself confirms it, and the screen closes.
        await world.settled { about.isOver }
        #expect(about.isOver)
        #expect(!feed.canSend)
    }

    // MARK: A lost answer

    private enum After: CaseIterable { case done, notDone, unknown }

    @Test(arguments: [timeout, 500, 408], After.allCases)
    private func theListsSayWhetherAnInvitationWithoutAnAnswerWasMade(status: Int, after: After) async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        await world.server.set("POST \(invitesPath)", refusal(status))
        await world.server.set(
            "GET \(invitesPath)", after == .done ? onePending : after == .notDone ? nonePending : refusal(500))
        await about.invite(linus)
        #expect(await world.server.count("POST \(invitesPath)") == 1)
        #expect(about.created?.id == (after == .done ? inviteID : nil))
        #expect(about.failure?.reason == (after == .done ? nil : after == .notDone ? .failed : .unclear))
        guard after == .unknown else { return }
        // "Try again" of the list ends the doubt.
        await world.server.set("GET \(invitesPath)", onePending)
        await about.load()
        #expect(about.created?.id == inviteID)
        #expect(about.failure == nil)
    }

    @Test func aLostInvitationWhosePersonIsInSaysSo() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        await world.server.set("POST \(invitesPath)", (timeout, ""))
        await world.server.set("GET \(membersPath)", withLinus)
        await about.invite(linus)
        #expect(about.failure?.reason == .alreadyMember)
    }

    @Test(arguments: After.allCases)
    private func theListsSayWhetherARevocationWithoutAnAnswerWasMade(after: After) async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", onePending)
        let about = try await world.about()
        await world.server.set("DELETE \(invitePath)", (timeout, ""))
        await world.server.set(
            "GET \(invitesPath)", after == .done ? nonePending : after == .notDone ? onePending : refusal(500))
        await about.revoke(inviteID)
        #expect(about.failure?.reason == (after == .done ? nil : after == .notDone ? .failed : .unclear))
        #expect(about.invitations?.count == (after == .done ? 0 : 1))
        #expect(about.joinedMeanwhile.isEmpty)
    }

    @Test(arguments: After.allCases)
    private func theListsSayWhetherARemovalWithoutAnAnswerWasMade(after: After) async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        await world.server.set("DELETE \(removePath)", (timeout, ""))
        await world.server.set(
            "GET \(membersPath)", after == .done ? withoutGrace : after == .notDone ? asAdmin : refusal(500))
        await about.remove(grace)
        #expect(about.failure?.reason == (after == .done ? nil : after == .notDone ? .failed : .unclear))
        #expect(about.members?.count == (after == .done ? 1 : 2))
        #expect(await world.server.count("DELETE \(removePath)") == 1)
    }

    // MARK: Revoking and removing

    @Test(arguments: [false, true])
    func aRevokedInvitationGoesAlsoWithoutTheList(gone: Bool) async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", onePending)
        let about = try await world.about()
        await world.server.set("DELETE \(invitePath)", gone ? refusal(404, "invite.not_found") : (204, ""))
        await world.server.set("GET \(invitesPath)", refusal(500))
        await about.revoke(inviteID)
        #expect(about.failure == nil)
        #expect(about.invitations?.isEmpty == true)
        #expect(about.joinedMeanwhile.isEmpty)
    }

    /// Accepted while it was being revoked: whoever revoked must learn that the person is in.
    @Test(arguments: [refusal(404, "invite.not_found"), (timeout, "")])
    func anInvitationAcceptedFirstIsSaid(answer: (Int, String)) async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", onePending)
        let about = try await world.about()
        await world.server.set("DELETE \(invitePath)", answer)
        await world.server.set("GET \(membersPath)", withLinus)
        await world.server.set("GET \(invitesPath)", nonePending)
        await about.revoke(inviteID)
        #expect(about.joinedMeanwhile.map(\.recipientName) == ["Linus"])
        #expect(about.failure == nil)
        #expect(about.invitations?.isEmpty == true)
        #expect(about.members?.count == 3)
    }

    /// The members could not be read after it: the next ones say it.
    @Test func anInvitationAcceptedFirstIsSaidOnceTheMembersAreRead() async throws {
        let world = ChannelWorld()
        await world.server.set("GET \(invitesPath)", onePending)
        let about = try await world.about()
        await world.server.set("DELETE \(invitePath)", refusal(404, "invite.not_found"))
        await world.server.set("GET \(membersPath)", refusal(500))
        await about.revoke(inviteID)
        #expect(about.joinedMeanwhile.isEmpty)
        #expect(about.loadFailed)
        await world.server.set("GET \(membersPath)", withLinus)
        await world.server.set("GET \(invitesPath)", nonePending)
        await about.load()
        #expect(about.joinedMeanwhile.map(\.recipientName) == ["Linus"])
        #expect(await world.server.count("DELETE \(invitePath)") == 1)
        // Nothing of a channel that is refused shows.
        await world.server.set("GET \(membersPath)", refusal(403))
        await about.load()
        #expect(about.isRefused)
        #expect(about.joinedMeanwhile.isEmpty)
    }

    /// The list says that the reader is no admin before the answer to the invitation comes.
    @Test func anInvitationAnsweredAfterTheRightsWentIsNotShown() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        await world.server.set("POST \(invitesPath)", made)
        let gate = await world.server.hold("POST \(invitesPath)")
        let work = Task { await about.invite(linus) }
        await gate.arrived.untilRaised()
        await world.server.set("GET \(invitesPath)", refusal(403))
        await about.load()
        #expect(about.candidates == nil)
        // The lists after it cannot be read, so nothing hides what the answer did.
        await world.server.set("GET \(membersPath)", refusal(500))
        await gate.release.raise()
        await work.value
        #expect(about.created == nil)
        #expect(about.working == nil)
    }

    /// The members alone say so, in a good answer, which drops no other answer on its way.
    @Test func anInvitationAnsweredAfterTheMembersTookTheRightIsNotShown() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        await world.server.set("POST \(invitesPath)", made)
        let gate = await world.server.hold("POST \(invitesPath)")
        let work = Task { await about.invite(linus) }
        await gate.arrived.untilRaised()
        await world.server.set("GET \(membersPath)", asMember)
        await about.load()
        #expect(about.candidates == nil)
        await world.server.set("GET \(membersPath)", refusal(500))
        await gate.release.raise()
        await work.value
        #expect(about.created == nil)
        #expect(about.failure == nil)
    }

    @Test(arguments: [false, true])
    func aRemovedMemberGoesAlsoWithoutTheList(gone: Bool) async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        await world.server.set("DELETE \(removePath)", gone ? refusal(404, "channel.member_not_found") : (204, ""))
        await world.server.set("GET \(membersPath)", refusal(500))
        await about.remove(grace)
        #expect(about.failure == nil)
        #expect(about.members?.map(\.id) == [me])
        await world.server.set("GET \(membersPath)", withoutGrace)
        await about.load()
        #expect(about.candidates?.map(\.id) == [grace, linus])
    }

    // MARK: How long each notice stays

    private enum Notice: CaseIterable {
        case alreadyMember, recipientGone, inviteForbidden, revokeForbidden, removeForbidden
        case inviteFailed, revokeFailed, removeFailed, limited, offline
        case inviteUnclear, revokeUnclear, removeUnclear, joined

        var isUnclear: Bool { [.inviteUnclear, .revokeUnclear, .removeUnclear].contains(self) }

        var reason: ChannelAbout.Reason? {
            switch self {
            case .alreadyMember: .alreadyMember
            case .recipientGone: .recipientGone
            case .inviteForbidden, .revokeForbidden, .removeForbidden: .notAllowed
            case .inviteFailed, .revokeFailed, .removeFailed: .failed
            case .limited: .rateLimited
            case .offline: .offline
            case .inviteUnclear, .revokeUnclear, .removeUnclear: .unclear
            case .joined: nil
            }
        }

        var answer: (Int, String) {
            switch self {
            case .alreadyMember: refusal(409, "channel.invite_already_member")
            case .recipientGone: refusal(404, "channel.invite_recipient_not_found")
            case .inviteForbidden, .revokeForbidden, .removeForbidden: refusal(403, "channel.invite_forbidden")
            case .inviteFailed, .revokeFailed, .removeFailed: refusal(400)
            case .limited: refusal(429)
            case .offline: (-1, "")
            case .inviteUnclear, .revokeUnclear, .removeUnclear: (timeout, "")
            case .joined: refusal(404, "invite.not_found")
            }
        }
    }

    /// The screen with [notice] on it; one of a lost answer has had no list since.
    private func saying(_ notice: Notice, _ world: ChannelWorld) async throws -> ChannelAbout {
        await world.server.set("GET \(invitesPath)", onePending)
        let about = try await world.about()
        let (members, invites) = notice == .joined ? (withLinus, nonePending) : (asAdmin, onePending)
        await world.server.set("GET \(membersPath)", notice.isUnclear ? refusal(500) : members)
        switch notice {
        case .revokeForbidden, .revokeFailed, .revokeUnclear, .joined:
            await world.server.set("DELETE \(invitePath)", notice.answer)
            await world.server.set("GET \(invitesPath)", invites)
            await about.revoke(inviteID)
        case .removeForbidden, .removeFailed, .removeUnclear:
            await world.server.set("DELETE \(removePath)", notice.answer)
            await about.remove(grace)
        default:
            await world.server.set("POST \(invitesPath)", notice.answer)
            await about.invite(linus)
        }
        #expect(about.failure?.reason == notice.reason)
        #expect(about.joinedMeanwhile.count == (notice == .joined ? 1 : 0))
        return about
    }

    /// It is about the press, not about the lists.
    @Test(arguments: Notice.allCases.filter { !$0.isUnclear })
    private func aNoticeStaysWithAGoodRead(notice: Notice) async throws {
        let world = ChannelWorld()
        let about = try await saying(notice, world)
        await about.load()
        #expect(about.failure?.reason == notice.reason)
        #expect(about.joinedMeanwhile.count == (notice == .joined ? 1 : 0))
    }

    @Test(arguments: Notice.allCases)
    private func aRefusedChannelEndsEveryNotice(notice: Notice) async throws {
        let world = ChannelWorld()
        let about = try await saying(notice, world)
        await world.server.set("GET \(membersPath)", refusal(403))
        await about.load()
        #expect(about.isRefused)
        #expect(about.failure == nil)
        #expect(about.joinedMeanwhile.isEmpty)
        // Nor does it come back with the channel.
        await world.server.set("GET \(membersPath)", withLinus)
        await about.load()
        #expect(!about.isRefused)
        #expect(about.failure == nil)
        #expect(about.created == nil)
        #expect(about.joinedMeanwhile.isEmpty)
    }

    @Test(arguments: Notice.allCases)
    private func anotherChangeEndsEveryNotice(notice: Notice) async throws {
        let world = ChannelWorld()
        let about = try await saying(notice, world)
        await world.server.set("DELETE \(removePath)", (204, ""))
        let gate = await world.server.hold("DELETE \(removePath)")
        let work = Task { await about.remove(grace) }
        await gate.arrived.untilRaised()
        #expect(about.failure == nil)
        #expect(about.joinedMeanwhile.isEmpty)
        await world.server.set("GET \(membersPath)", withoutGrace)
        await gate.release.raise()
        await work.value
        #expect(about.failure == nil)
        #expect(about.joinedMeanwhile.isEmpty)
    }

    private enum Later: CaseIterable { case noRights, personIn, rowThere, rowGone, onlyMembers }

    /// A lost answer whose lists could not be read either: the first good read ends the doubt.
    @Test(arguments: [Notice.inviteUnclear, .revokeUnclear, .removeUnclear], Later.allCases)
    private func aLaterReadEndsADoubt(notice: Notice, later: Later) async throws {
        let world = ChannelWorld()
        let about = try await saying(notice, world)
        // `withoutGrace` has the reader alone, for a removal that came through.
        let still = notice == .removeUnclear && later == .rowGone ? withoutGrace : asAdmin
        await world.server.set("GET \(membersPath)", later == .noRights ? asMember : later == .personIn ? withLinus : still)
        await world.server.set(
            "GET \(invitesPath)", later == .onlyMembers ? refusal(500) : later == .rowThere ? onePending : nonePending)
        await about.load()
        let expected: ChannelAbout.Reason? =
            switch (notice, later) {
            case (.inviteUnclear, .rowThere), (.revokeUnclear, .rowGone), (.revokeUnclear, .personIn): nil
            case (.inviteUnclear, .personIn): .alreadyMember
            case (.inviteUnclear, .noRights), (.revokeUnclear, .noRights): .hidden
            case (.inviteUnclear, .onlyMembers), (.revokeUnclear, .onlyMembers): .unclear
            case (.removeUnclear, .rowGone): nil
            default: .failed
            }
        #expect(about.failure?.reason == expected)
        #expect(about.created?.id == (notice == .inviteUnclear && later == .rowThere ? inviteID : nil))
        #expect(about.joinedMeanwhile.count == (notice == .revokeUnclear && later == .personIn ? 1 : 0))
        guard expected == .unclear || expected == .hidden else { return }
        // The person comes in later: the wait was not over.
        await world.server.set("GET \(membersPath)", withLinus)
        await about.load()
        #expect(about.failure?.reason == (notice == .inviteUnclear ? .alreadyMember : nil))
        #expect(about.joinedMeanwhile.count == (notice == .revokeUnclear ? 1 : 0))
    }

    @Test func aNameGoesWithItsPerson() async throws {
        let world = ChannelWorld()
        let about = try await saying(.joined, world)
        await world.server.set("GET \(membersPath)", refusal(500))
        await about.load()
        #expect(about.joinedMeanwhile.count == 1)
        await world.server.set("GET \(membersPath)", asAdmin)
        await about.load()
        #expect(about.joinedMeanwhile.isEmpty)
        // Said once: a later return is no news about the invitation.
        await world.server.set("GET \(membersPath)", withLinus)
        await about.load()
        #expect(about.joinedMeanwhile.isEmpty)
    }

    /// Neither could be named before the next change.
    @Test(arguments: [refusal(404, "invite.not_found"), (timeout, "")])
    func everyoneWhoAcceptedFirstIsNamed(answer: (Int, String)) async throws {
        let world = ChannelWorld()
        let other = "0190f5c4-0000-7000-8000-0000000000f2"
        await world.server.set("GET \(invitesPath)", (200, "[\(pending()),\(pending(other, grace))]"))
        let about = try await world.about()
        await world.server.set("DELETE \(invitePath)", answer)
        await world.server.set("DELETE \(invitesPath)/\(other)", answer)
        await world.server.set("GET \(membersPath)", refusal(500))
        await about.revoke(inviteID)
        await about.revoke(other)
        #expect(about.joinedMeanwhile.isEmpty)
        await world.server.set("GET \(membersPath)", withLinus)
        await world.server.set("GET \(invitesPath)", nonePending)
        await about.load()
        #expect(about.joinedMeanwhile.map(\.recipientID) == [linus, grace])
        #expect(about.failure == nil)
    }

    // MARK: Leaving (the cases of every answer and event: `GroupAboutTests`)

    @Test(arguments: [204, 404, timeout])
    func leavingTakesTheRowAndClosesTheChannelBeforeAnyEvent(status: Int) async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        let feed = try world.feed()
        let exit = try #require(about.exit)
        await world.server.set("POST \(leavePath)", status == 204 ? (204, "") : status == 404 ? channelGone : (timeout, ""))
        await world.server.set("GET \(base)", channelGone)
        // No list says so: the row goes by the leave alone.
        await world.server.update { $0.lists = false }
        await exit.leave(closing: world.navigation, told: exit.unsent())
        #expect(exit.left)
        #expect(about.isOver)
        #expect(world.rows == [open])
        #expect(world.navigation.channelID == nil)
        #expect(world.directory.projectChannel(secret) == nil)
        #expect(!feed.canSend)

        await world.realtime().handle(channelEvent("channel:removed"))
        #expect(world.rows == [open])
        #expect(await world.server.count("POST \(leavePath)") == 1)
    }

    @Test(arguments: [500, 429])
    func aFailedLeaveKeepsTheChannelAndTheScreenReadsOn(status: Int) async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        let exit = try #require(about.exit)
        await world.server.set("POST \(leavePath)", refusal(status))
        await exit.leave(closing: world.navigation, told: exit.unsent())
        #expect(exit.leaveFailed)
        #expect(!about.isOver)
        #expect(world.rows == [open, secret])
        #expect(world.navigation.channelID == secret)
        await world.server.set("GET \(membersPath)", withLinus)
        await about.load()
        #expect(about.members?.count == 3)
    }

    @Test func whatIsWrittenAfterTheQuestionStopsTheLeave() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        let exit = try #require(about.exit)
        let told = exit.unsent()
        try world.feed().draft = "Not sent"
        await exit.leave(closing: world.navigation, told: told)
        #expect(exit.leaveFailed)
        #expect(exit.unsentSince?.draft == true)
        #expect(await world.server.count("POST \(leavePath)") == 0)
    }

    /// The leave is what the members are refused for, and it says so itself.
    @Test func aRefusalDuringALeaveIsTheLeaves() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        let feed = try world.feed()
        let exit = try #require(about.exit)
        await world.server.set("GET \(membersPath)", channelGone)
        let read = await world.server.hold("GET \(membersPath)")
        let loading = Task { await about.load() }
        await read.arrived.untilRaised()
        await world.server.set("POST \(leavePath)", (204, ""))
        let gate = await world.server.hold("POST \(leavePath)")
        let leave = Task { await exit.leave(closing: world.navigation, told: exit.unsent()) }
        await gate.arrived.untilRaised()
        await read.release.raise()
        await loading.value
        #expect(feed.closings == 0)
        await gate.release.raise()
        await leave.value
        #expect(exit.left)
    }

    /// The leave fails, and nothing else tells the feed that the channel was refused.
    @Test func aRefusalDuringALeaveThatFailsCloses() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        let feed = try world.feed()
        let exit = try #require(about.exit)
        await world.server.set("GET \(membersPath)", channelGone)
        let read = await world.server.hold("GET \(membersPath)")
        let loading = Task { await about.load() }
        await read.arrived.untilRaised()
        await world.server.set("POST \(leavePath)", refusal(403, "channel.leave_forbidden"))
        let gate = await world.server.hold("POST \(leavePath)")
        let leave = Task { await exit.leave(closing: world.navigation, told: exit.unsent()) }
        await gate.arrived.untilRaised()
        await read.release.raise()
        await loading.value
        #expect(feed.closings == 0)
        await gate.release.raise()
        await leave.value
        #expect(exit.leaveFailed && feed.closings == 1)
    }

    /// The answer to the leave is lost, and the reader is in the channel, as the server said before the refusal was heard.
    @Test(arguments: [false, true]) func aRefusalHeardDuringTheQuestionOfALeaveCounts(heardFirst: Bool) async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        let feed = try world.feed()
        let exit = try #require(about.exit)
        await world.server.set("GET \(membersPath)", channelGone)
        let read = await world.server.hold("GET \(membersPath)")
        let loading = Task { await about.load() }
        await read.arrived.untilRaised()
        await world.server.set("POST \(leavePath)", refusal(500))
        await world.server.set("GET \(base)", (200, #"{\#(theChannel),"canManageChannel":false}"#))
        let gate = await world.server.hold(heardFirst ? "POST \(leavePath)" : "GET \(base)")
        let leave = Task { await exit.leave(closing: world.navigation, told: exit.unsent()) }
        await gate.arrived.untilRaised()
        await read.release.raise()
        await loading.value
        await gate.release.raise()
        await leave.value
        #expect(exit.leaveFailed && feed.closings == (heardFirst ? 0 : 1))
    }

    /// The leave is another window's: this one's read is refused, and the leave fails.
    @Test func aRefusalDuringTheLeaveOfAnotherWindowWaitsForItsEnd() async throws {
        let world = ChannelWorld()
        let (about, other) = (try await world.about(), try await world.about())
        let exit = try #require(about.exit)
        await world.server.set("GET \(membersPath)", channelGone)
        let read = await world.server.hold("GET \(membersPath)")
        let loading = Task { await other.load() }
        await read.arrived.untilRaised()
        await world.server.set("POST \(leavePath)", refusal(403))
        let gate = await world.server.hold("POST \(leavePath)")
        let leave = Task { await exit.leave(closing: world.navigation, told: exit.unsent()) }
        await gate.arrived.untilRaised()
        await read.release.raise()
        await loading.value
        #expect(!other.isUnavailable && other.members != nil && other.loadFailed)
        await gate.release.raise()
        await leave.value
        #expect(exit.leaveFailed && other.isUnavailable)
    }

    @Test func nothingIsReadWhileALeaveIsOut() async throws {
        let world = ChannelWorld()
        let about = try await world.about()
        let exit = try #require(about.exit)
        await world.server.set("POST \(leavePath)", (204, ""))
        let gate = await world.server.hold("POST \(leavePath)")
        let leave = Task { await exit.leave(closing: world.navigation, told: exit.unsent()) }
        await gate.arrived.untilRaised()
        let sent = await world.server.count("GET \(membersPath)")
        await about.load()
        #expect(await world.server.count("GET \(membersPath)") == sent)
        await gate.release.raise()
        await leave.value
        #expect(exit.left)
    }
}

@MainActor
struct ChannelInvitationTests {
    private let accepted = (200, "{\(theChannel)}")

    /// Not a member yet: the channel is in no list and cannot be read.
    private func outside(_ world: ChannelWorld) async {
        await world.server.update { $0.listsChannel = false }
        await world.server.set("GET \(base)", channelGone)
    }

    @Test func acceptingOpensTheChannel() async throws {
        let world = ChannelWorld()
        await outside(world)
        let model = try await world.invited()
        await world.server.set("POST \(acceptPath)", accepted)
        await world.server.update { $0.listsChannel = true }
        await model.accept(opening: world.navigation)
        #expect(model.failure == nil)
        #expect(world.navigation.channelID == secret)
        #expect(world.rows == [open, secret])
        #expect(world.workspaces.channelInvite == nil)
        #expect(await world.server.count("POST \(acceptPath)") == 1)
    }

    /// The window closes what it had open in the old workspace, and only then opens the channel.
    @Test func anotherWorkspaceIsChosenOnceTheReaderIsIn() async throws {
        let world = ChannelWorld()
        await outside(world)
        let model = try await world.invited("side")
        world.navigation.open(channel: open)
        let accept = "POST /api/workspaces/side/channels/\(secret)/invites/\(inviteID)/accept"
        await world.server.set(accept, accepted)
        let gate = await world.server.hold(accept)
        let work = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        #expect(world.workspaces.currentSlug == "team")
        await gate.release.raise()
        await work.value
        #expect(world.workspaces.currentSlug == "side")
        #expect(world.directory.workspaceSlug == "side")
        #expect(world.navigation.channelID == secret)
        // The shell says it as well, whenever its turn comes.
        world.navigation.shows(workspace: "side")
        #expect(world.navigation.channelID == secret)
        world.navigation.shows(workspace: "team")
        #expect(world.navigation.channelID == nil)
    }

    private enum Channel: CaseIterable { case readable, gone, unclear }

    @Test(arguments: [404, timeout, 500, 408], Channel.allCases)
    private func withoutAYesTheChannelItselfIsAsked(status: Int, channel: Channel) async throws {
        let world = ChannelWorld()
        let model = try await world.invited("side")
        let base = "/api/workspaces/side/channels/\(secret)"
        await world.server.set("POST \(base)/invites/\(inviteID)/accept", refusal(status, status == 404 ? "invite.not_found" : nil))
        await world.server.set(
            "GET \(base)", channel == .readable ? (200, "{\(theChannel),\"canManageChannel\":false}") : channel == .gone ? channelGone : refusal(500))
        await model.accept(opening: world.navigation)
        switch channel {
        case .readable:
            #expect(model.failure == nil)
            #expect(world.navigation.channelID == secret)
        case .gone: #expect(model.failure == (status == 404 ? .unavailable : .failed))
        case .unclear: #expect(model.failure == (status == 404 ? .failed : .unclear))
        }
        #expect(model.isOver == (status == 404 && channel == .gone))
        // A link that is no good leaves the reader where they are.
        #expect(world.workspaces.currentSlug == (channel == .readable ? "side" : "team"))
        #expect(await world.server.count("POST \(base)/invites/\(inviteID)/accept") == 1)
    }

    private enum Press: CaseIterable { case used, unanswered, second }

    /// Everybody in the project reads a public channel: that is no word of an invitation.
    @Test(arguments: ["PUBLIC", "DM", "GROUP"], Press.allCases)
    private func onlyAPrivateChannelMeansIn(type: String, press: Press) async throws {
        let world = ChannelWorld()
        let model = try await world.invited("side")
        await world.server.set(
            sideAccept, press == .used ? refusal(404, "invite.not_found") : press == .second ? accepted : (timeout, ""))
        await world.server.set(
            sideBase,
            (200, "{\(theChannel.replacingOccurrences(of: "PRIVATE", with: type)),\"canManageChannel\":false}"))
        if press == .second {
            let gate = await world.server.hold(sideAccept)
            let work = Task { await model.accept(opening: world.navigation) }
            await gate.arrived.untilRaised()
            _ = try await write(.file, world)
            await gate.release.raise()
            await work.value
            #expect(model.isIn)
        }
        await model.accept(opening: world.navigation)
        #expect(model.failure == .unavailable)
        #expect(!model.isIn)
        #expect(world.workspaces.currentSlug == "team")
        #expect(world.navigation.channelID == nil)
    }

    @Test(arguments: [
        (refusal(410, "invite.expired"), ChannelInvitation.Failure.expired, true), (refusal(400), .unavailable, true),
        (refusal(429), .rateLimited, false), (refusal(403), .failed, false), ((offline, ""), .offline, false),
    ])
    func aRefusalSaysWhy(answer: (Int, String), failure: ChannelInvitation.Failure, over: Bool) async throws {
        let world = ChannelWorld()
        await outside(world)
        let model = try await world.invited()
        await world.server.set("POST \(acceptPath)", answer)
        await model.accept(opening: world.navigation)
        #expect(model.failure == failure)
        #expect(model.isOver == over)
        #expect(world.navigation.channelID == nil)
        await world.server.set("POST \(acceptPath)", accepted)
        await world.server.update { $0.listsChannel = true }
        await model.accept(opening: world.navigation)
        #expect(await world.server.count("POST \(acceptPath)") == (over ? 1 : 2))
        #expect(world.navigation.channelID == (over ? nil : secret))
    }

    @Test(arguments: [200, 500, offline])
    func aWorkspaceThatIsNotTheReadersIsNotChosen(status: Int) async throws {
        let world = ChannelWorld()
        let model = try await world.invited("strange")
        if status != 200 { await world.server.set("GET \(workspacesPath)", refusal(status)) }
        let lists = await world.server.count("GET \(workspacesPath)")
        await model.accept(opening: world.navigation)
        #expect(model.failure == (status == 200 ? .unavailable : status == 500 ? .failed : .offline))
        #expect(world.workspaces.currentSlug == "team")
        #expect(await world.server.count("GET \(workspacesPath)") == lists + 1)
        #expect(await world.server.sent.contains { $0.hasPrefix("POST") } == false)
    }

    @Test func aSecondPressWhileOneIsOutSendsNothing() async throws {
        let world = ChannelWorld()
        let model = try await world.invited()
        await world.server.set("POST \(acceptPath)", accepted)
        let gate = await world.server.hold("POST \(acceptPath)")
        let first = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        await model.accept(opening: world.navigation)
        await gate.release.raise()
        await first.value
        #expect(await world.server.count("POST \(acceptPath)") == 1)
    }

    @Test(arguments: [false, true], [200, 404])
    func anAnswerAfterTheSignInOpensNothing(another: Bool, status: Int) async throws {
        let world = ChannelWorld()
        await outside(world)
        let model = try await world.invited()
        await world.server.set("POST \(acceptPath)", status == 200 ? accepted : refusal(404))
        let gate = await world.server.hold("POST \(acceptPath)")
        let work = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        world.signOut()
        if another { world.signIn() }
        let sent = await world.server.sent.count
        await gate.release.raise()
        await work.value
        #expect(world.navigation.channelID == nil)
        #expect(model.failure == nil)
        #expect(world.workspaces.currentSlug == nil)
        #expect(await world.server.sent.count == sent)
    }

    @Test func aSheetClosedMeanwhileOpensNothingAndTheListHasTheChannel() async throws {
        let world = ChannelWorld()
        await outside(world)
        let model = try await world.invited()
        await world.server.set("POST \(acceptPath)", accepted)
        let gate = await world.server.hold("POST \(acceptPath)")
        let work = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        await world.server.update { $0.listsChannel = true }
        model.close()
        await gate.release.raise()
        await work.value
        #expect(world.navigation.channelID == nil)
        #expect(world.rows == [open, secret])
    }

    /// Accepted, and removed before the channel could open.
    @Test func aRemovalBeforeTheChannelOpensIsSaid() async throws {
        let world = ChannelWorld()
        await outside(world)
        let model = try await world.invited()
        await world.server.set("POST \(acceptPath)", accepted)
        let gate = await world.server.hold("GET \(projectsPath)")
        let work = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        world.directory.forget(channels: [secret])
        await gate.release.raise()
        await work.value
        #expect(world.navigation.channelID == nil)
        #expect(model.failure == .unavailable)
    }

    /// Invited again after a leave: the old removal does not keep the channel closed.
    @Test func aReturnAfterALeaveOpensAndTakesText() async throws {
        let world = ChannelWorld()
        let model = try await world.invited()
        world.directory.forget(channels: [secret])
        await world.server.set("POST \(acceptPath)", accepted)
        await model.accept(opening: world.navigation)
        #expect(world.navigation.channelID == secret)
        #expect(try world.feed().canSend)
    }

    /// The press belongs to the sheet it was made in.
    @Test func theSameLinkOpenedAgainIsNotAcceptedByTheClosedSheet() async throws {
        let world = ChannelWorld()
        let model = try await world.invited("side")
        let feed = try await write(.file, world)
        model.look()
        await world.server.set(sideAccept, accepted)
        let gate = await world.server.hold(sideAccept)
        let work = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        let first = try #require(world.workspaces.channelInvite)
        model.close()
        world.workspaces.open(
            channelInvite: .channelInvite(workspaceSlug: "side", channelId: secret, inviteId: inviteID))
        let second = try #require(world.workspaces.channelInvite)
        #expect(second.id != first.id)
        await gate.release.raise()
        await work.value
        #expect(world.workspaces.channelInvite?.id == second.id)
        #expect(world.workspaces.currentSlug == "team")
        #expect(feed.uploads.items.count == 1)
        #expect(world.navigation.channelID == nil)
        // The sheet that went tells of its closing late.
        world.workspaces.closeChannelInvite(first.id)
        #expect(world.workspaces.channelInvite != nil)
    }

    /// Tapped again while its sheet is open: what is on its way there goes on.
    @Test func theSameLinkKeepsItsOpenSheet() async throws {
        let world = ChannelWorld()
        world.workspaces.open(channelInvite: link)
        let first = try #require(world.workspaces.channelInvite)
        world.workspaces.open(channelInvite: link)
        #expect(world.workspaces.channelInvite?.id == first.id)
        world.workspaces.open(channelInvite: .damagedChannelInvite)
        #expect(world.workspaces.channelInvite?.id != first.id)
    }

    @Test(arguments: [
        AppDestination.damagedChannelInvite,
        .channelInvite(workspaceSlug: "side", channelId: "c1", inviteId: inviteID),
        .channelInvite(workspaceSlug: "side", channelId: secret, inviteId: "i1"),
    ])
    func aDamagedLinkSaysSoAndAsksForNothing(destination: AppDestination) async throws {
        let world = ChannelWorld()
        world.workspaces.open(channelInvite: destination)
        let model = try world.invitation()
        #expect(model.failure == .unavailable)
        #expect(model.isOver)
        await model.accept(opening: world.navigation)
        #expect(await world.server.sent.isEmpty)
        model.close()
        #expect(world.workspaces.channelInvite == nil)
    }

    // MARK: What a switch of the workspace deletes

    private let sideAccept = "POST /api/workspaces/side/channels/\(secret)/invites/\(inviteID)/accept"

    private let sideBase = "GET /api/workspaces/side/channels/\(secret)"

    /// The invitation is refused, and so is the channel, which is open in a window.
    @Test func aRefusedInvitationClosesTheFeed() async throws {
        let world = ChannelWorld()
        let model = try await world.invited()
        let feed = try world.feed()
        await world.server.set("POST \(acceptPath)", refusal(404, "invite.not_found"))
        await world.server.set("GET \(base)", channelGone)
        await model.accept(opening: world.navigation)
        #expect(model.failure == .unavailable && feed.closings == 1)
    }

    /// Removed between the two presses, whether the device has heard of it or not.
    @Test(arguments: [false, true], [channelGone, refusal(500), (offline, "")])
    func aRemovalBeforeTheSecondPressDeletesNothing(heard: Bool, answer: (Int, String)) async throws {
        let world = ChannelWorld()
        let model = try await world.invited("side")
        await world.server.set(sideAccept, accepted)
        let gate = await world.server.hold(sideAccept)
        let work = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        let feed = try await write(.file, world)
        await gate.release.raise()
        await work.value
        #expect(model.isIn)
        if heard { world.directory.forget(channels: [secret]) }
        await world.server.set(sideBase, answer)
        await model.accept(opening: world.navigation)
        let isOut = answer.0 == 404
        #expect(model.failure == (isOut ? .unavailable : .notOpened))
        #expect(model.isIn == !isOut)
        #expect(world.workspaces.currentSlug == "team")
        #expect(feed.uploads.items.count == 1)
        guard !isOut else { return }
        await world.server.set(sideBase, (200, "{\(theChannel),\"canManageChannel\":false}"))
        await model.accept(opening: world.navigation)
        #expect(await world.server.count(sideAccept) == 1)
        #expect(world.workspaces.currentSlug == "side")
    }

    /// `channel:removed` came before the answer to the accept: nothing is switched on the strength of that answer.
    @Test(arguments: [false, true])
    func aRemovalDuringTheRequestIsAskedAboutBeforeTheSwitch(isBack: Bool) async throws {
        let world = ChannelWorld()
        let model = try await world.invited("side")
        let feed = try await write(.file, world)
        model.look()
        await world.server.set(sideAccept, accepted)
        await world.server.set(sideBase, isBack ? (200, "{\(theChannel),\"canManageChannel\":false}") : channelGone)
        let gate = await world.server.hold(sideAccept)
        let work = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        world.directory.forget(channels: [secret])
        await gate.release.raise()
        await work.value
        #expect(world.workspaces.currentSlug == (isBack ? "side" : "team"))
        #expect(model.failure == (isBack ? nil : .unavailable))
        if !isBack { #expect(feed.uploads.items.count == 1) }
    }

    /// The answer "in" is older than the removal that came while it was on its way.
    @Test func aRemovalWhileAskingIsAskedAboutAgain() async throws {
        let world = ChannelWorld()
        let model = try await world.invited("side")
        await world.server.set(sideAccept, accepted)
        await world.server.set(sideBase, (200, "{\(theChannel),\"canManageChannel\":false}"))
        let accept = await world.server.hold(sideAccept)
        let ask = await world.server.hold(sideBase)
        let work = Task { await model.accept(opening: world.navigation) }
        await accept.arrived.untilRaised()
        world.directory.forget(channels: [secret])
        await accept.release.raise()
        await ask.arrived.untilRaised()
        world.directory.forget(channels: [secret])
        await world.server.set(sideBase, channelGone)
        await ask.release.raise()
        await work.value
        #expect(await world.server.count(sideBase) == 2)
        #expect(model.failure == .unavailable)
        #expect(world.workspaces.currentSlug == "team")
    }

    @Test func aSheetClosedWhileAskingSwitchesNothing() async throws {
        let world = ChannelWorld()
        let model = try await world.invited("side")
        await world.server.set(sideAccept, accepted)
        await world.server.set(sideBase, (200, "{\(theChannel),\"canManageChannel\":false}"))
        let accept = await world.server.hold(sideAccept)
        let ask = await world.server.hold(sideBase)
        let work = Task { await model.accept(opening: world.navigation) }
        await accept.arrived.untilRaised()
        world.directory.forget(channels: [secret])
        await accept.release.raise()
        await ask.arrived.untilRaised()
        model.close()
        await ask.release.raise()
        await work.value
        #expect(world.workspaces.currentSlug == "team")
        #expect(world.navigation.channelID == nil)
        #expect(model.failure == nil)
    }

    private enum Writing: CaseIterable { case nothing, blank, sending, thread, draft, file, edit }

    private func write(_ writing: Writing, _ world: ChannelWorld) async throws -> MessageFeed {
        let feed = try #require(world.directory.feed(for: open, authorID: me))
        switch writing {
        case .nothing: break
        case .blank: feed.draft = " \n"
        // These outlive a switch, as the draft does (UL-611).
        case .sending: _ = try #require(feed.enqueue("on its way"))
        case .thread:
            world.outbox.openComposer(of: ownID, in: feed)
            try #require(feed.threadComposers[ownID]).draft = "half a reply"
        case .draft: feed.draft = "half a thought"
        case .file: feed.uploads.attach([.bytes("a.txt")])
        case .edit:
            await feed.loadLatest()
            feed.changes.beginEdit(ownID)
            try #require(feed.changes.edit != nil)
        }
        return feed
    }

    @Test(arguments: Writing.allCases, [false, true])
    private func theSheetNamesWhatASwitchDeletes(writing: Writing, sameWorkspace: Bool) async throws {
        let world = ChannelWorld()
        let model = try await world.invited(sameWorkspace ? "team" : "side")
        _ = try await write(writing, world)
        model.look()
        #expect(model.switchesTo == (sameWorkspace ? nil : .init(name: "Side")))
        #expect(model.losing.count == (!sameWorkspace && [.file, .edit].contains(writing) ? 1 : 0))
        // Named before the press: one press is enough.
        await world.server.set(sideAccept, accepted)
        await world.server.set("POST \(acceptPath)", accepted)
        await model.accept(opening: world.navigation)
        #expect(world.navigation.channelID == secret)
        #expect(world.workspaces.currentSlug == (sameWorkspace ? "team" : "side"))
    }

    /// Another window writes while the sheet is open.
    @Test func whatIsWrittenAfterTheSheetOpenedIsNamedBeforeAnythingIsSent() async throws {
        let world = ChannelWorld()
        let model = try await world.invited("side")
        await world.server.set(sideAccept, accepted)
        model.look()
        let feed = try await write(.edit, world)
        await model.accept(opening: world.navigation)
        #expect(await world.server.count(sideAccept) == 0)
        #expect(model.losing == [.edit(channel: open, token: try #require(feed.changes.edit).token)])
        #expect(model.asksAgain)
        #expect(model.failure == nil)
        #expect(!model.accepting)
        // More text in the edit that was named is nothing new; a file is. A draft outlives the switch (UL-611).
        feed.setComposerText("edited, and more", editing: feed.changes.edit?.token)
        feed.draft = "half a thought"
        feed.uploads.attach([.bytes("a.txt")])
        await model.accept(opening: world.navigation)
        #expect(await world.server.count(sideAccept) == 0)
        #expect(model.losing.count == 2)
        // Another file makes no other words: the sheet has to say that the press did nothing.
        feed.uploads.attach([.bytes("b.txt")])
        await model.accept(opening: world.navigation)
        #expect(await world.server.count(sideAccept) == 0)
        #expect(model.losing.count == 3)
        #expect(model.asksAgain)
        #expect(model.stops == 3)
        #expect(feed.composerText == "edited, and more")
        await model.accept(opening: world.navigation)
        #expect(await world.server.count(sideAccept) == 1)
        #expect(!model.asksAgain)
        #expect(world.workspaces.currentSlug == "side")
    }

    /// The list of the workspaces is read first, and that takes a while.
    @Test func whatIsWrittenDuringTheListIsNamedToo() async throws {
        let world = ChannelWorld()
        let model = try await world.invited("late")
        // What a link calls a workspace is not shown.
        #expect(model.switchesTo == .init(name: nil))
        await world.server.set(
            "GET \(workspacesPath)",
            (200, #"[{"id":"1","name":"Team","slug":"team"},{"id":"3","name":"Late","slug":"late"}]"#))
        let gate = await world.server.hold("GET \(workspacesPath)")
        let work = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        _ = try await write(.file, world)
        await gate.release.raise()
        await work.value
        // The file that was attached sends a POST of its own.
        #expect(await world.server.sent.contains { $0.hasPrefix("POST") && $0.hasSuffix("/accept") } == false)
        #expect(model.losing.count == 1)
        #expect(world.workspaces.currentSlug == "team")
    }

    private enum Written: CaseIterable { case beforeThePress, duringTheList }

    /// The new list has the link's workspace but no longer the open one, which `load` would leave for another.
    @Test(arguments: Written.allCases)
    private func aListWithoutTheOpenWorkspaceDeletesNothing(written: Written) async throws {
        let world = ChannelWorld()
        let model = try await world.invited("late")
        model.look()
        await world.server.set("GET \(workspacesPath)", (200, #"[{"id":"3","name":"Late","slug":"late"}]"#))
        let lateAccept = "POST /api/workspaces/late/channels/\(secret)/invites/\(inviteID)/accept"
        await world.server.set(lateAccept, accepted)
        var feed = written == .beforeThePress ? try await write(.file, world) : nil
        let gate = await world.server.hold("GET \(workspacesPath)")
        let work = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        if written == .duringTheList { feed = try await write(.file, world) }
        await gate.release.raise()
        await work.value
        #expect(world.workspaces.currentSlug == "team")
        #expect(world.workspaces.workspaces.map(\.slug) == ["team", "side", "late"])
        #expect(world.directory.keptFeed(open) === feed)
        #expect(feed?.uploads.items.count == 1)
        #expect(model.losing.count == 1)
        #expect(model.asksAgain)
        #expect(await world.server.count(lateAccept) == 0)
        // Named now, so the next press may.
        await model.accept(opening: world.navigation)
        #expect(await world.server.count(lateAccept) == 1)
        #expect(world.workspaces.currentSlug == "late")
        #expect(world.navigation.channelID == secret)
    }

    private func list(_ slugs: String...) -> (Int, String) {
        (200, "[\(slugs.map { #"{"id":"\#($0)","name":"\#($0)","slug":"\#($0)"}"# }.joined(separator: ","))]")
    }

    /// Asked for before the search, answered after it: the search knows better, and the load is asked again.
    @Test(arguments: [false, true])
    func anOlderListDoesNotUndoTheFoundWorkspace(failed: Bool) async throws {
        let world = ChannelWorld()
        let model = try await world.invited("late")
        if failed { await world.server.set("GET \(workspacesPath)", refusal(500)) }
        let old = await world.server.hold("GET \(workspacesPath)")
        let load = Task { await world.workspaces.load() }
        await old.arrived.untilRaised()
        await world.server.set("GET \(workspacesPath)", list("team", "side", "late"))
        let lateAccept = "POST /api/workspaces/late/channels/\(secret)/invites/\(inviteID)/accept"
        await world.server.set(lateAccept, accepted)
        let accept = await world.server.hold(lateAccept)
        let work = Task { await model.accept(opening: world.navigation) }
        await accept.arrived.untilRaised()
        await old.release.raise()
        await load.value
        #expect(world.workspaces.workspaces.map(\.slug) == ["team", "side", "late"])
        #expect(world.workspaces.loadFailure == nil)
        #expect(world.workspaces.currentSlug == "team")
        await accept.release.raise()
        await work.value
        #expect(model.failure == nil)
        #expect(world.workspaces.currentSlug == "late")
        #expect(world.navigation.channelID == secret)
    }

    /// The app's own load is newer than the search: it still says which workspaces there are, and which are lost.
    @Test func aNewerListDuringTheSearchCounts() async throws {
        let world = ChannelWorld()
        let model = try await world.invited("late")
        await world.server.set("GET \(workspacesPath)", list("team", "late"))
        let search = await world.server.hold("GET \(workspacesPath)")
        let work = Task { await model.accept(opening: world.navigation) }
        await search.arrived.untilRaised()
        await world.server.set("GET \(workspacesPath)", list("side", "late"))
        let newer = await world.server.hold("GET \(workspacesPath)")
        let load = Task { await world.workspaces.load() }
        await newer.arrived.untilRaised()
        await search.release.raise()
        await work.value
        #expect(world.workspaces.currentSlug == "team")
        await newer.release.raise()
        await load.value
        #expect(world.workspaces.workspaces.map(\.slug) == ["side", "late"])
        #expect(world.workspaces.currentSlug == "side")
    }

    private enum End: CaseIterable { case opened, refused, unknown }

    /// The first list never came: the search brings it whole, however the invitation ends.
    @Test(arguments: [nil, "side", "gone"], End.allCases)
    private func theSearchStandsInForAFirstListThatFailed(kept: String?, end: End) async throws {
        let world = ChannelWorld(current: kept)
        await world.server.set("GET \(workspacesPath)", refusal(500))
        await world.workspaces.load()
        let slug = end == .unknown ? "strange" : "late"
        world.workspaces.open(channelInvite: .channelInvite(workspaceSlug: slug, channelId: secret, inviteId: inviteID))
        let model = try world.invitation()
        await world.server.set("GET \(workspacesPath)", list("team", "side", "late"))
        await world.server.set(
            "POST /api/workspaces/late/channels/\(secret)/invites/\(inviteID)/accept",
            end == .opened ? accepted : refusal(410, "invite.expired"))
        await model.accept(opening: world.navigation)
        #expect(model.failure == (end == .opened ? nil : end == .refused ? .expired : .unavailable))
        #expect(world.workspaces.workspaces.map(\.slug) == ["team", "side", "late"])
        // One that is lost stays open until the app's own load: what is unsent there was not asked about.
        #expect(world.workspaces.currentSlug == (end == .opened ? "late" : kept ?? "team"))
        let isSettled = kept != "gone" || end == .opened
        #expect(world.workspaces.loaded == isSettled)
        #expect((world.workspaces.loadFailure == nil) == isSettled)
        guard kept == "gone", end != .opened else { return }
        await world.workspaces.load()
        #expect(world.workspaces.loaded)
        #expect(world.workspaces.currentSlug == "team")
    }

    /// Nothing else would settle a lost workspace, or end the wait for the first list.
    @Test func theFirstListStillCountsWhenTheOpenWorkspaceIsLost() async throws {
        let world = ChannelWorld(current: "gone")
        await world.server.set("GET \(workspacesPath)", list("team", "late"))
        let first = await world.server.hold("GET \(workspacesPath)")
        let load = Task { await world.workspaces.load() }
        await first.arrived.untilRaised()
        world.workspaces.open(
            channelInvite: .channelInvite(workspaceSlug: "strange", channelId: secret, inviteId: inviteID))
        await (try world.invitation()).accept(opening: world.navigation)
        #expect(world.workspaces.currentSlug == "gone")
        await first.release.raise()
        await load.value
        #expect(world.workspaces.loaded)
        #expect(world.workspaces.currentSlug == "team")
    }

    @Test(arguments: [false, true])
    func aSignOutDuringTheListAddsNothingToIt(first: Bool) async throws {
        let world = ChannelWorld()
        if first { await world.server.set("GET \(workspacesPath)", refusal(500)) }
        let model = try await world.invited("late")
        await world.server.set("GET \(workspacesPath)", (200, #"[{"id":"3","name":"Late","slug":"late"}]"#))
        let gate = await world.server.hold("GET \(workspacesPath)")
        let work = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        world.signOut()
        world.signIn()
        await gate.release.raise()
        await work.value
        #expect(world.workspaces.workspaces.isEmpty)
        #expect(!world.workspaces.loaded)
        #expect(world.workspaces.currentSlug == nil)
        #expect(model.failure == nil)
        #expect(await world.server.sent.contains { $0.hasPrefix("POST") } == false)
    }

    @Test func whatIsWrittenDuringTheRequestKeepsTheWorkspaceUntilAnotherPress() async throws {
        let world = ChannelWorld()
        let model = try await world.invited("side")
        await world.server.set(sideAccept, accepted)
        let gate = await world.server.hold(sideAccept)
        let work = Task { await model.accept(opening: world.navigation) }
        await gate.arrived.untilRaised()
        let feed = try await write(.file, world)
        await gate.release.raise()
        await work.value
        #expect(model.isIn)
        #expect(model.losing.count == 1)
        #expect(world.workspaces.currentSlug == "team")
        #expect(feed.uploads.items.count == 1)
        #expect(world.workspaces.channelInvite != nil)
        await world.server.set(sideBase, (200, "{\(theChannel),\"canManageChannel\":false}"))
        await model.accept(opening: world.navigation)
        #expect(await world.server.count(sideAccept) == 1)
        #expect(world.workspaces.currentSlug == "side")
        #expect(world.navigation.channelID == secret)
    }

    @Test(arguments: [refusal(404), refusal(410, "invite.expired"), refusal(429), refusal(500), (offline, "")])
    func aFailedAcceptDeletesNothing(answer: (Int, String)) async throws {
        let world = ChannelWorld()
        let model = try await world.invited("side")
        let feed = try await write(.edit, world)
        feed.draft = "half a thought"
        feed.uploads.attach([.bytes("a.txt")])
        model.look()
        await world.server.set(sideAccept, answer)
        await world.server.set("GET /api/workspaces/side/channels/\(secret)", channelGone)
        await model.accept(opening: world.navigation)
        #expect(model.failure != nil)
        #expect(!model.isIn)
        #expect(world.directory.keptFeed(open) === feed)
        #expect(feed.draft == "half a thought")
        #expect(feed.uploads.items.count == 1)
        #expect(feed.changes.edit != nil)
        #expect(model.losing.count == 2)
    }

    // MARK: Whose invitation it is

    private let link = AppDestination.channelInvite(workspaceSlug: "team", channelId: secret, inviteId: inviteID)

    @Test func aLinkOpenedSignedOutWaitsForTheNextSignInOnly() async throws {
        let world = ChannelWorld(signedIn: false)
        world.workspaces.open(channelInvite: link)
        // The sign-in screen forgets the last account, also at a start without one.
        world.workspaces.reset()
        world.signIn()
        #expect(world.workspaces.channelInvite?.channelID == secret)
        world.workspaces.claimChannelInvite()
        #expect(world.workspaces.channelInvite != nil)
        // Seen by this account, not answered.
        world.signOut()
        world.signIn()
        #expect(world.workspaces.channelInvite == nil)
    }

    private enum Early: CaseIterable { case failed, over, reopened }

    /// The new-password or the update screen stands where the app's screens would claim it.
    @Test(arguments: Early.allCases)
    private func aSignInOwnsTheLinkBeforeAnyScreenShows(early: Early) async throws {
        let world = ChannelWorld(signedIn: false)
        let api: SessionClient = client(MethodTransport(server: world.server), world.tokens)
        let session = SessionStore(client: api, tokens: world.tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        session.onSignIn = { world.workspaces.claimChannelInvite() }
        let login = "POST /api/auth/login"
        let pair = (200, #"{"accessToken":"a1","refreshToken":"r1"}"#)
        world.workspaces.open(channelInvite: link)
        let first = try #require(world.workspaces.channelInvite)
        if early == .failed {
            await world.server.set(login, refusal(401))
            #expect(await session.signIn(email: "ada@example.com", password: "pw") != nil)
        }
        await world.server.set(login, pair)
        _ = await session.signIn(email: "ada@example.com", password: "pw")
        // The sheet is the same one, also when the link is tapped again.
        if early == .reopened { world.workspaces.open(channelInvite: link) }
        #expect(world.workspaces.channelInvite?.id == first.id)
        world.tokens.save(nil)
        session.sessionEnded()
        world.workspaces.reset()
        #expect(world.workspaces.channelInvite == nil)
        _ = await session.signIn(email: "grace@example.com", password: "pw")
        #expect(world.tokens.tokens != nil)
        #expect(world.workspaces.channelInvite == nil)
    }

    @Test func aLinkOpenedByOneAccountIsNotShownToAnother() async throws {
        let world = ChannelWorld()
        world.workspaces.open(channelInvite: link)
        #expect(world.workspaces.channelInvite != nil)
        // Also before the screens have heard of the sign-out.
        world.signIn()
        #expect(world.workspaces.channelInvite == nil)
        world.workspaces.reset()
        world.workspaces.claimChannelInvite()
        #expect(world.workspaces.channelInvite == nil)
    }

    @Test func onlyTheInvitationThatWasShownIsClosed() async throws {
        let world = ChannelWorld()
        world.workspaces.open(channelInvite: link)
        let first = try #require(world.workspaces.channelInvite)
        world.workspaces.open(channelInvite: .channelInvite(workspaceSlug: "team", channelId: open, inviteId: inviteID))
        world.workspaces.closeChannelInvite(first.id)
        #expect(world.workspaces.channelInvite?.channelID == open)
        world.workspaces.open(channelInvite: .home)
        #expect(world.workspaces.channelInvite?.channelID == open)
    }
}
