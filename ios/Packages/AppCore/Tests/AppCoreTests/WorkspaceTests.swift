import Foundation
import Testing

@testable import AppCore

private let listBody = #"[{"id":"0190f5c4-0000-7000-8000-000000000001","name":"Team","slug":"team"},{"id":"0190f5c4-0000-7000-8000-000000000002","name":"Side","slug":"side"}]"#
private let inviteToken = "invite-secret-token"

private func freshDefaults() -> UserDefaults {
    InMemoryDefaults()
}

private func signedIn() -> InMemoryTokenStore {
    InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
}

@MainActor
struct WorkspaceStoreTests {
    @Test func theFirstWorkspaceIsCurrentAndTheChoiceIsKept() async {
        let transport = ScriptedTransport { _, _, _ in (200, listBody) }
        let tokens = signedIn()
        let defaults = freshDefaults()
        let store = WorkspaceStore(client: client(transport, tokens), defaults: defaults)

        await store.load()
        #expect(store.loaded)
        #expect(store.workspaces.map(\.slug) == ["team", "side"])
        #expect(store.current?.slug == "team")

        await store.select("side")
        #expect(store.current?.slug == "side")

        // Relaunch: the choice comes back.
        let again = WorkspaceStore(client: client(transport, tokens), defaults: defaults)
        await again.load()
        #expect(again.current?.slug == "side")
    }

    @Test func aSavedWorkspaceTheUserLeftFallsBackToTheFirst() async {
        let defaults = freshDefaults()
        defaults.set("gone", forKey: "workspace.current")
        let transport = ScriptedTransport { _, _, _ in (200, listBody) }
        let store = WorkspaceStore(client: client(transport, signedIn()), defaults: defaults)
        await store.load()
        #expect(store.current?.slug == "team")
        #expect(defaults.string(forKey: "workspace.current") == "team")
    }

    @Test func noWorkspacesMeansNoCurrent() async {
        let transport = ScriptedTransport { _, _, _ in (200, "[]") }
        let store = WorkspaceStore(client: client(transport, signedIn()), defaults: freshDefaults())
        await store.load()
        #expect(store.loaded)
        #expect(store.current == nil)
    }

    @Test func aFailedLoadIsKeptForTheScreen() async {
        let store = WorkspaceStore(client: client(OfflineTransport(), signedIn()), defaults: freshDefaults())
        await store.load()
        #expect(!store.loaded)
        #expect(store.loadFailure == .offline)
    }

    @Test func creatingMakesTheNewWorkspaceCurrent() async {
        let transport = ScriptedTransport { path, _, body in
            #expect(path == "/api/workspaces")
            if body.isEmpty { return (200, "[]") }
            #expect(body.contains(#""name":"NewTeam""#))
            #expect(body.contains(#""slug":"new-team""#))
            return (201, #"{"id":"0190f5c4-0000-7000-8000-000000000003","name":"New Team","slug":"new-team"}"#)
        }
        let store = WorkspaceStore(client: client(transport, signedIn()), defaults: freshDefaults())
        await store.load()
        #expect(await store.create(name: " New Team ", slug: "new-team") == nil)
        #expect(store.current == Workspace(id: "0190f5c4-0000-7000-8000-000000000003", name: "New Team", slug: "new-team"))
    }

    /// Something newer was wished for that did not come true.
    @Test func aFirstWorkspaceIsCurrentWhateverWasChosenMeanwhile() async {
        let world = NotificationWorld()
        world.server.instead["/api/workspaces"] = (
            201, #"{"id":"\#(NotificationPlaces.uuid(63))","name":"New","slug":"new","role":"OWNER"}"#
        )
        world.server.holds = { _ in true }
        let creation = Task { await world.workspaces.create(name: "New", slug: "new") }
        #expect(await until { world.server.isHeld("/api/workspaces") })
        _ = world.workspaces.beginChoice()
        world.server.release()
        #expect(await creation.value == nil)
        #expect(world.workspaces.current?.slug == "new")
    }

    /// It was asked for before the new workspace was, and its load is slow.
    @Test func anOlderChoiceThatStillWaitsYieldsToTheNewWorkspace() async throws {
        let world = NotificationWorld()
        world.server.holds = { _ in true }
        let choice = Task { await world.workspaces.select("side") }
        #expect(await until { world.server.isHeld("/api/workspaces") })
        world.server.holds = { _ in false }
        world.server.instead["/api/workspaces"] = (
            201, #"{"id":"\#(NotificationPlaces.uuid(63))","name":"New","slug":"new","role":"OWNER"}"#
        )
        // Not through yet: only the press counts.
        world.server.holds = { _ in true }
        let creation = Task { await world.workspaces.create(name: "New", slug: "new") }
        try #require(await until { world.server.held.count == 2 })
        world.server.release()
        await choice.value
        #expect(world.workspaces.currentSlug != "side")
        world.server.release()
        #expect(await creation.value == nil)
        #expect(world.workspaces.current?.slug == "new")
    }

    @Test func aTakenSlugIsExplained() async {
        let transport = ScriptedTransport { _, _, _ in
            (409, #"{"statusCode":409,"code":"workspace.slug_taken","message":"Slug taken","error":"Conflict","issues":[{"path":"slug","code":"workspace.slug_taken","message":"taken"}]}"#)
        }
        let store = WorkspaceStore(client: client(transport, signedIn()), defaults: freshDefaults())
        #expect(await store.create(name: "Team", slug: "team") == .slugTaken)
        #expect(store.workspaces.isEmpty)
    }

    @Test func acceptingAnInvitationJoinsAndOpensTheWorkspace() async {
        let transport = ScriptedTransport { path, _, _ in
            switch path {
            case "/api/invites/preview":
                return (200, #"{"workspaceName":"Side","workspaceSlug":"side","role":"MEMBER"}"#)
            case "/api/invites/accept":
                return (200, #"{"workspaceSlug":"side","outcome":"joined"}"#)
            default:
                return (200, listBody)
            }
        }
        let store = WorkspaceStore(client: client(transport, signedIn()), defaults: freshDefaults())
        let invite = PendingInvite(token: inviteToken)
        store.pendingInvite = invite

        #expect(await store.preview(invite) == .success(InvitePreview(workspaceName: "Side", workspaceSlug: "side", role: "MEMBER")))
        #expect(await store.accept(invite) == nil)
        #expect(store.pendingInvite == nil)
        #expect(store.current?.slug == "side")
    }

    @Test func invitationFailuresAreExplained() async {
        let answers: [(Int, String, WorkspaceFailure)] = [
            (404, #"{"statusCode":404,"code":"invite.not_found","message":"Invite not found"}"#, .inviteNotFound),
            (410, #"{"statusCode":410,"code":"invite.expired","message":"Invite has expired"}"#, .inviteGone(code: "invite.expired")),
            (403, #"{"statusCode":403,"code":"invite.accept_forbidden","message":"Forbidden"}"#, .inviteForbidden),
        ]
        for (status, body, expected) in answers {
            let transport = ScriptedTransport { _, _, _ in (status, body) }
            let store = WorkspaceStore(client: client(transport, signedIn()), defaults: freshDefaults())
            let invite = PendingInvite(token: inviteToken)
            store.pendingInvite = invite
            #expect(await store.accept(invite) == expected)
            #expect(store.pendingInvite == invite)
        }
    }

    @Test func signingOutForgetsTheListButNotAPendingInvitation() async {
        let defaults = freshDefaults()
        let transport = ScriptedTransport { _, _, _ in (200, listBody) }
        let store = WorkspaceStore(client: client(transport, signedIn()), defaults: defaults)
        await store.load()
        store.pendingInvite = PendingInvite(token: inviteToken)
        store.reset()
        #expect(store.workspaces.isEmpty)
        #expect(store.current == nil)
        #expect(!store.loaded)
        #expect(defaults.string(forKey: "workspace.current") == nil)
        #expect(store.pendingInvite == PendingInvite(token: inviteToken))
    }
}

struct WorkspaceSlugRuleTests {
    @Test func validatesTheContractsPattern() {
        for slug in ["a", "team", "my-team", "t3am", String(repeating: "a", count: 40)] {
            #expect(WorkspaceSlugRule.isValid(slug), "\(slug)")
        }
        for slug in ["", "-team", "team-", "Team", "my_team", "my team", "create", "\u{0442}\u{0438}\u{043C}", String(repeating: "a", count: 41)] {
            #expect(!WorkspaceSlugRule.isValid(slug), "\(slug)")
        }
    }

    @Test func suggestsASlugFromTheName() {
        #expect(WorkspaceSlugRule.suggest(from: "My Team") == "my-team")
        #expect(WorkspaceSlugRule.suggest(from: "  Café — Ops!! ") == "cafe-ops")
        // Russian as the web transliterates it (written as escapes: no Cyrillic in sources).
        #expect(WorkspaceSlugRule.suggest(from: "\u{041A}\u{043E}\u{043C}\u{0430}\u{043D}\u{0434}\u{0430}") == "komanda")
        #expect(WorkspaceSlugRule.suggest(from: "\u{0401}\u{043B}\u{043A}\u{0430} \u{0434}\u{0440}\u{0443}\u{0437}\u{044C}\u{044F}") == "yolka-druzya")
        #expect(WorkspaceSlugRule.suggest(from: "\u{0429}\u{0443}\u{043A}\u{0430}") == "shchuka")
        #expect(WorkspaceSlugRule.suggest(from: "Stra\u{00DF}e") == "strasse")
        #expect(WorkspaceSlugRule.suggest(from: "Create") == "")
        #expect(WorkspaceSlugRule.suggest(from: "!!!") == "")
        #expect(WorkspaceSlugRule.isValid(WorkspaceSlugRule.suggest(from: String(repeating: "ab ", count: 30))))
    }
}

struct InviteLinkTests {
    @Test func anInvitationLinkOfTheSiteIsAnInvite() {
        #expect(AppDestination(url: URL(string: "https://app.example.com/invite/abc")!, host: "app.example.com") == .invite(token: "abc"))
        #expect(AppDestination(url: URL(string: "https://app.example.com/invite/a%2Bb")!, host: "app.example.com") == .invite(token: "a+b"))
        #expect(AppDestination(url: URL(string: "https://evil.example.com/invite/abc")!, host: "app.example.com") == .home)
        #expect(AppDestination(url: URL(string: "http://app.example.com/invite/abc")!, host: "app.example.com") == .home)
        #expect(AppDestination(url: URL(string: "https://app.example.com:8443/invite/abc")!, host: "app.example.com") == .home)
    }
}

/// Lists of workspaces that wait for the test, each with what was true when it was asked for.
private actor HeldLists {
    private var body = "[]"
    private var gates: [Flag] = []
    private var holds = false
    var asked: Int { gates.count }

    func set(_ body: String, holds: Bool) { (self.body, self.holds) = (body, holds) }
    func release(_ index: Int) async { await gates[index].raise() }

    func answer() async -> (Int, String) {
        let (answer, gate) = (body, Flag())
        gates.append(gate)
        if holds { await gate.untilRaised() }
        return (200, answer)
    }
}

@MainActor
struct WorkspaceSearchTests {
    /// Team was joined, and its load is under way; the search for a refused link's workspace has an older list. The
    /// load is asked again rather than dropped: nobody else would ask, and the screen would say "no workspace yet".
    @Test(arguments: [false, true])
    func aLoadThatIsOlderThanASearchIsAskedAgain(isFirst: Bool) async {
        let lists = HeldLists()
        let store = WorkspaceStore(
            client: client(ScriptedTransport { _, _, _ in await lists.answer() }, signedIn()), defaults: freshDefaults())
        if !isFirst { await store.load() }
        let start = await lists.asked
        await lists.set(isFirst ? "[]" : listBody, holds: true)
        let load = Task { await store.load() }
        #expect(await until { await lists.asked == start + 1 })
        let search = Task { await store.find("side") }
        #expect(await until { await lists.asked == start + 2 })
        await lists.set(listBody, holds: false)
        await lists.release(start + 1)
        #expect(await search.value == (isFirst ? .workspaceNotFound : nil))
        await lists.release(start)
        await load.value
        #expect(await lists.asked == start + 3)
        #expect(store.workspaces.map(\.slug) == ["team", "side"])
        #expect(store.current?.slug == (isFirst ? "team" : "team"))
    }
}
