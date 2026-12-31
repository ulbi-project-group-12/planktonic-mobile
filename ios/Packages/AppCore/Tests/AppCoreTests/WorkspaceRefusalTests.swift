import Foundation
import Testing

@testable import AppCore

private let person = #"{"userId":"\#(World.grace)","name":"Grace","role":"MEMBER"}"#
private let hit =
    #"{"items":[{"id":"0190f5c4-0000-7000-9000-c10000000001","seq":"1","channel":{"id":"\#(World.general)","name":"general","type":"PUBLIC","projectKey":"BE"},"author":{"id":"\#(World.grace)","name":"Grace"},"createdAt":"2026-12-10T10:00:00.000Z","editedAt":null,"text":"secret","fragments":[]}],"nextCursor":null,"approximate":false}"#

extension Device.Run {
    /// What the screens show of the lists: names of projects, channels and people, ids and counts.
    fileprivate var namesShown: [String] {
        directory.projects.map(\.name) + directory.chatProjects.map(\.name) + directory.projects.flatMap(\.channels).map(\.id)
            + directory.conversations.map(\.title) + directory.filterChannels.values.joined().map(\.name)
            + directory.searchableChannels.values.joined().map(\.name)
            + [World.general, World.direct, World.group].compactMap { directory.title(for: $0) }
            + (directory.totalUnreadCount > 0 ? ["badge"] : [])
    }

    fileprivate func ticket() -> ChannelDirectory.RequestTicket { directory.requestTicket()! }

    /// As a request asked for now and refused at once.
    fileprivate func hearRefusal() { directory.workspaceRefused(to: ticket(), askedAt: SavedOrder.next()) }
}

/// The server refuses a whole workspace (UL-1099): nothing of it shows until its lists, asked for later, have come.
@MainActor
struct WorkspaceRefusalTests {
    /// "team" with a message, a conversation and a group, and the general channel on screen.
    private func world() async -> (Device, Device.Run, MessageFeed) {
        let device = Device()
        await device.server.makeGroup()
        await device.server.makeDirect()
        await device.server.post("secret")
        await device.open()
        let app = device.app!
        let feed = app.feed()
        await feed.beginVisit(unread: nil)
        return (device, app, feed)
    }

    @Test func aRefusalOfTheListsHidesEverythingAndTheNextListsBringItBack() async {
        let (device, app, feed) = await world()
        #expect(!app.namesShown.isEmpty && feed.messages.map(\.body) == ["secret"])

        await device.server.refuse("team")
        await app.directory.load(workspace: "team")
        #expect(app.directory.isRefused && app.namesShown.isEmpty && feed.isClosed && app.directory.isEmpty)
        #expect(app.directory.isClosed(World.random) && app.directory.hidesName(World.direct))
        #expect(app.directory.visibleLoadFailure == .workspaceNotFound)

        await device.server.admit("team")
        await app.directory.load(workspace: "team")
        #expect(!app.directory.isRefused && app.directory.title(for: World.direct) == "Grace")
        #expect(await until { !feed.isClosed && feed.messages.map(\.body) == ["secret"] })
    }

    @Test(arguments: ["members", "presence", "search", "saved", "my-tasks"]) func whateverHearsOfItClosesIt(who: String) async throws {
        let (device, app, feed) = await world()
        await device.server.refuse("team")
        switch who {
        case "members": _ = app.directory.search?.loadMembers()
        case "presence": await app.realtime.connect()
        case "search":
            app.directory.search?.text = "secret"
            app.directory.search?.submit()
        case "saved": await app.directory.savedMessages()?.load()
        default: app.directory.tasks?.myWork.refresh()
        }
        #expect(await until { app.directory.isRefused && app.directory.tasks?.isRefused == true })
        #expect(app.namesShown.isEmpty && feed.isClosed)
    }

    @Test(arguments: [500, 429, 0]) func troubleIsNoRefusal(status: Int) async {
        let (device, app, feed) = await world()
        let shown = app.namesShown
        await device.server.stub("/projects", status == 0 ? 403 : status, #"{"code":"\#(status == 0 ? "auth.email_not_verified" : "x")"}"#)
        await app.directory.load(workspace: "team")
        #expect(!app.directory.isRefused && app.namesShown == shown && !feed.isClosed)
    }

    @Test func aRefusalOfTheActionItselfClosesNothing() async {
        let (device, app, feed) = await world()
        await device.server.fail(.refused)
        _ = feed.send("no")
        #expect(await until { app.unsent().first?.delivery == .failed })
        #expect(!app.directory.isRefused && !feed.isClosed && !app.namesShown.isEmpty)
    }

    /// The lists were asked for before the refusal was heard: they bring nothing back, and new ones are asked for.
    @Test func listsAskedForEarlierDoNotOpenIt() async throws {
        let (device, app, _) = await world()
        await device.server.stub("/search", 200, hit, always: true)
        let search = try #require(app.directory.search)
        search.text = "secret"
        await search.submit()?.value
        let searches = await device.server.lines.count { $0.contains("/search") }
        let gate = await device.server.gate("workspaces/team/projects")
        let load = Task { await app.directory.load(workspace: "team") }
        await gate.arrived.untilRaised()
        app.hearRefusal()
        // The lists that are asked for by themselves, held: so the look is at the ones from before.
        let next = await device.server.gate("/api/workspaces/team/projects$")
        await gate.release.raise()
        _ = await load.value
        #expect(app.directory.isRefused && app.namesShown.isEmpty)
        await device.settleBriefly()
        #expect(await device.server.lines.count { $0.contains("/search") } == searches && search.hits == nil)
        await next.release.raise()
        #expect(await until {
            device.clock.advance(by: .seconds(5))
            return !app.directory.isRefused
        })
        #expect(!app.namesShown.isEmpty)
    }

    /// A second refusal counts from when it was heard, too.
    @Test func aSecondRefusalMovesTheMoment() async {
        let (device, app, _) = await world()
        app.hearRefusal()
        let gate = await device.server.gate("workspaces/team/projects")
        let load = Task { await app.directory.load(workspace: "team") }
        await gate.arrived.untilRaised()
        app.hearRefusal()
        // The lists that are asked for by themselves, held: so the look is at the ones from before.
        let next = await device.server.gate("/api/workspaces/team/projects$")
        await gate.release.raise()
        _ = await load.value
        #expect(app.directory.isRefused && app.namesShown.isEmpty)
        await next.release.raise()
    }

    /// Every refusal that is heard closes, also one to an older question than the lists; one read of them decides.
    @Test func aRefusalOlderThanTheListsClosesUntilOneMoreRead() async {
        let (device, app, feed) = await world()
        let askedAt = SavedOrder.next()
        await app.directory.load(workspace: "team")
        let before = await device.server.lines.count { $0.hasSuffix("/team/projects") }
        app.directory.workspaceRefused(to: app.ticket(), askedAt: askedAt)
        #expect(app.directory.isRefused && app.namesShown.isEmpty && feed.isClosed)
        for _ in 0..<150 {
            device.clock.advance(by: .seconds(1))
            try? await Task.sleep(for: .milliseconds(2))
        }
        #expect(await until { device.clock.advance(by: .seconds(1)); return !app.directory.isRefused && !feed.isClosed })
        #expect(await device.server.lines.count { $0.hasSuffix("/team/projects") } == before + 1)
    }

    /// The same of a list that its load no longer waited for: it had failed by another one, and newer lists have come.
    @Test func aRefusalAfterTheLimitIsReadAgainToo() async {
        let (device, app, _) = await world()
        await device.server.failLists(true)
        await device.server.refuse("team")
        let gate = await device.server.gate("/api/workspaces/team/group-conversations")
        await device.server.stub("/team/projects", 503, "{}")
        await device.server.stub("/team/direct-messages", 503, "{}")
        let old = Task { await app.directory.load(workspace: "team") }
        await gate.arrived.untilRaised()
        await device.server.admit("team")
        await device.server.failLists(false)
        let ended = Flag()
        Task { _ = await old.value; await ended.raise() }
        #expect(await until { device.clock.advance(by: .seconds(5)); return await ended.raised > 0 })
        #expect(await until {
            await app.directory.load(workspace: "team")
            return !app.directory.isRefused && !app.directory.wantsReload
        })
        let next = await device.server.gate("/api/workspaces/team/projects$")
        await gate.release.raise()
        #expect(await until { device.clock.advance(by: .seconds(5)); return await next.arrived.raised > 0 })
        #expect(app.directory.isRefused && app.namesShown.isEmpty)
        await next.release.raise()
        #expect(await until { !app.directory.isRefused })
    }

    /// The same of lists that were overtaken: their load is over, and nobody repeats it.
    @Test func aLateRefusalOfOlderListsIsReadAgainToo() async {
        let (device, app, _) = await world()
        await device.server.refuse("team")
        let gate = await device.server.gate("/api/workspaces/team/group-conversations")
        let old = Task { await app.directory.load(workspace: "team") }
        await gate.arrived.untilRaised()
        await device.server.admit("team")
        #expect(await until {
            await app.directory.load(workspace: "team")
            return !app.directory.isRefused
        })
        let next = await device.server.gate("/api/workspaces/team/projects$")
        await gate.release.raise()
        _ = await old.value
        #expect(await until { device.clock.advance(by: .seconds(5)); return await next.arrived.raised > 0 })
        #expect(app.directory.isRefused && app.namesShown.isEmpty)
        await next.release.raise()
        #expect(await until { !app.directory.isRefused })
    }

    /// An event is no read.
    @Test func eventsBringNothingBack() async {
        let (device, app, feed) = await world()
        await device.server.refuse("team")
        await app.directory.load(workspace: "team")
        await device.server.post("live")
        await app.realtime.handle(device.server.event(await device.server.rows[1]))
        app.directory.noteOpened(Conversation(id: World.group, people: ["Grace"], isGroup: true, active: true), members: [])
        #expect(app.namesShown.isEmpty && feed.isClosed)
    }

    /// Everything but the lists refuses: the two do not chase each other.
    @Test func readsThatRefuseEachOtherEnd() async {
        let (device, app, _) = await world()
        await device.server.stub("/presence", 404, #"{"code":"workspace.not_found"}"#, always: true)
        await app.realtime.connect()
        #expect(await until { app.directory.isRefused })
        let before = await device.server.lines.count { $0.hasSuffix("/team/projects") }
        for _ in 0..<300 {
            device.clock.advance(by: .seconds(1))
            try? await Task.sleep(for: .milliseconds(2))
        }
        let asked = await device.server.lines.count { $0.hasSuffix("/team/projects") } - before
        // Each time later, once a minute in the end: it never stops for good.
        #expect((3...10).contains(asked))
        await device.server.unstub()
        #expect(await until { device.clock.advance(by: .seconds(5)); return !app.directory.isRefused })
    }

    /// Refused lists are asked for again by themselves, each time later.
    @Test func itComesBackByItself() async {
        let (device, app, feed) = await world()
        await device.server.refuse("team")
        await app.directory.load(workspace: "team")
        let before = await device.server.lines.count { $0.hasSuffix("/team/projects") }
        for _ in 0..<120 {
            device.clock.advance(by: .seconds(1))
            try? await Task.sleep(for: .milliseconds(2))
        }
        #expect(await device.server.lines.count { $0.hasSuffix("/team/projects") } - before <= 10)
        #expect(app.directory.isRefused)
        await device.server.admit("team")
        #expect(await until {
            device.clock.advance(by: .seconds(60))
            return !app.directory.isRefused && !feed.isClosed
        })
    }

    @Test func searchAndSavedComeBackWithWhatWasTyped() async throws {
        let (device, app, _) = await world()
        await device.server.stub("/search", 200, hit, always: true)
        let search = try #require(app.directory.search)
        search.applyFilters(SearchFilters(projectID: "0190f5c4-0000-7000-8000-0000000000a1"))
        search.text = "secret"
        await search.submit()?.value
        await search.loadMembers()?.value
        #expect(search.hits?.count == 1 && search.members.count == 1)

        app.hearRefusal()
        #expect(search.hits == nil && search.members.isEmpty && !search.loading)
        #expect(search.text == "secret" && search.filters.projectID != nil)

        await app.directory.load(workspace: "team")
        #expect(await until { search.hits?.count == 1 && search.members.count == 1 })
        #expect(search.query == "secret" && search.filters.projectID != nil)
    }

    @Test func thePeopleOfANewMessageGoAndTheTicksStay() async throws {
        let (_, app, _) = await world()
        let sheet = try #require(NewConversation(
            directory: app.directory, currentSlug: { "team" }, currentUserID: { World.ada }, clock: ManualClock()))
        await sheet.load()
        sheet.toggle(World.grace)
        #expect(sheet.people?.map(\.name) == ["Grace"] && sheet.canSubmit)

        app.hearRefusal()
        #expect(sheet.isRefused && sheet.people == nil && sheet.shown.isEmpty && !sheet.canSubmit)

        await sheet.reopen()
        // Read before the refusal: not shown again.
        #expect(!sheet.isRefused && sheet.people == nil)
        await sheet.load()
        #expect(sheet.people?.count == 1 && sheet.picked == [World.grace] && sheet.canSubmit)
    }

    /// The people were asked for between two refusals: they are of before the second one, and are asked for once more.
    @Test func peopleAskedForBeforeASecondRefusalAreNotShown() async throws {
        let (device, app, _) = await world()
        let sheet = try #require(NewConversation(
            directory: app.directory, currentSlug: { "team" }, currentUserID: { World.ada }, clock: ManualClock()))
        await sheet.load()
        sheet.toggle(World.grace)
        app.hearRefusal()
        await sheet.reopen()
        let gate = await device.server.gate("/team/members")
        let load = Task { await sheet.load() }
        await gate.arrived.untilRaised()
        app.hearRefusal()
        await sheet.reopen()
        // The workspace is open, and nobody of it is known.
        #expect(!sheet.isRefused && sheet.people == nil && !sheet.canSubmit)
        let again = await device.server.gate("/team/members")
        await gate.release.raise()
        await again.arrived.untilRaised()
        #expect(sheet.people == nil && !sheet.canSubmit)
        await again.release.raise()
        await load.value
        #expect(sheet.people?.count == 1 && sheet.canSubmit)
    }

    /// A press that waits for a new token.
    @Test(arguments: ["direct", "group", "channel"]) func nothingIsMadeInARefusedWorkspace(kind: String) async throws {
        let (device, app, _) = await world()
        let clock = ManualClock()
        let other = "00000000-0000-4000-8000-000000000003"
        await device.server.stub(
            "/team/members", 200,
            #"[{"userId":"\#(World.grace)","name":"Grace","role":"MEMBER"},{"userId":"\#(other)","name":"Alan","role":"MEMBER"}]"#,
            always: true)
        let path = ["direct": "/direct-messages", "group": "/group-conversations", "channel": "/BE/channels"][kind]!
        await device.server.stub("POST /api/workspaces/team" + (kind == "channel" ? "/projects" : "") + path, 401, #"{"code":"auth.unauthorized"}"#)
        await device.server.stub("/auth/refresh", 200, #"{"accessToken":"a2","refreshToken":"a-r2"}"#)
        let navigation = AppNavigation()
        let press: Task<Void, Never>
        let gate: (arrived: Flag, release: Flag)
        let says: @MainActor () -> Bool
        if kind == "channel" {
            let sheet = try #require(NewChannel(directory: app.directory, projectKey: "BE", navigation: navigation, clock: clock))
            sheet.name = "plans"
            gate = await device.server.gate("/auth/refresh")
            press = Task { await sheet.submit() }
            says = { sheet.failure != nil || sheet.name != "plans" || sheet.access != .gone }
        } else {
            let sheet = try #require(NewConversation(
                directory: app.directory, currentSlug: { "team" }, currentUserID: { World.ada }, clock: clock))
            await sheet.load()
            sheet.toggle(World.grace)
            if kind == "group" { sheet.toggle(other) }
            gate = await device.server.gate("/auth/refresh")
            press = Task { _ = await sheet.submit(opening: navigation) }
            says = { sheet.failure != nil || !sheet.notices.isEmpty || sheet.picked.isEmpty || !sheet.isRefused }
        }
        await gate.arrived.untilRaised()
        await device.server.refuse("team")
        app.hearRefusal()
        await gate.release.raise()
        await press.value
        #expect(await device.server.lines.count { $0.hasPrefix("POST /api/workspaces/team") } == 1)
        #expect(!says())
    }

    /// The server says of a new channel that the whole workspace is not there.
    @Test func aNewChannelCanTellItToo() async throws {
        let (device, app, _) = await world()
        await device.server.stub("POST /api/workspaces/team/projects/BE/channels", 404, #"{"code":"workspace.not_found"}"#)
        let sheet = try #require(NewChannel(
            directory: app.directory, projectKey: "BE", navigation: AppNavigation(), clock: device.clock))
        sheet.name = "plans"
        await sheet.submit()
        #expect(app.directory.isRefused && app.namesShown.isEmpty && sheet.name == "plans")
    }

    @Test func aNewChannelOffersNoProject() async throws {
        let (_, app, _) = await world()
        app.hearRefusal()
        #expect(app.directory.projects.isEmpty && app.directory.knownChannels(of: "BE").isEmpty)
        #expect(app.directory.forwardTargets(from: World.general).targets.isEmpty)
        // For asking again, not for showing.
        #expect(app.directory.projectKeys == ["BE"] && app.directory.projectKey(of: World.general) == "BE")
    }

    // MARK: what is not sent

    @Test(arguments: [false, true]) func whatIsWrittenWaitsAndGoesWhenTheWorkspaceIsBack(isReply: Bool) async {
        let (device, app, feed) = await world()
        await device.server.refuse("team")
        // Pressed just before the refusal is heard.
        let id = isReply ? app.reply("later").id : feed.send("later").id
        app.hearRefusal()
        #expect(id != nil)
        await app.directory.load(workspace: "side")
        await app.directory.load(workspace: "team")
        await device.settleBriefly()
        #expect(await device.server.strayPosts == 0)
        // Its sender has stopped, and does not try without end.
        #expect(app.session.outbox?.busyChannels.contains(World.general) == false)
        #expect(app.everything(World.general).map(\.message.clientMsgId) == [id])
        #expect(app.everything(World.general).allSatisfy { $0.message.delivery == .sending })

        await device.server.admit("team")
        await app.directory.load(workspace: "team")
        #expect(await until { await device.server.storedKeys.contains(id!) })
        #expect(await until { app.everything(World.general).isEmpty })
    }

    /// Another workspace is on screen: only the one refused holds its messages.
    @Test func theOtherWorkspaceSends() async {
        let (device, app, _) = await world()
        await device.server.refuse("team")
        await app.directory.load(workspace: "team")
        let held = app.feed().send("held").id
        await app.directory.load(workspace: "side")
        #expect(!app.directory.isRefused && !app.namesShown.isEmpty)
        let sent = app.feed(World.side).send("sent").id
        #expect(await until { await device.server.storedKeys.contains(sent!) })
        #expect(await device.server.strayPosts == 0 && app.unsent().map(\.clientMsgId) == [held])
    }

    /// It waits for a new token, and the workspace is refused meanwhile, also with another one on screen (A, B, A).
    @Test(arguments: [false, true], [false, true]) func aMessageWaitingForATokenDoesNotLeave(isReply: Bool, moves: Bool) async {
        let (device, app, feed) = await world()
        let part = isReply ? "/replies" : "/messages"
        await device.server.stub("POST /api/channels/\(World.general)", 401, #"{"code":"auth.unauthorized"}"#)
        await device.server.stub("/auth/refresh", 200, #"{"accessToken":"a2","refreshToken":"a-r2"}"#)
        let gate = await device.server.gate("/auth/refresh")
        let id = isReply ? app.reply("later").id : feed.send("later").id
        await gate.arrived.untilRaised()
        await device.server.refuse("team")
        app.hearRefusal()
        if moves { await app.directory.load(workspace: "side") }
        let before = await device.server.lines.count { $0.hasPrefix("POST") && $0.contains(part) }
        await gate.release.raise()
        await device.settleBriefly()
        #expect(await device.server.lines.count { $0.hasPrefix("POST") && $0.contains(part) } == before)
        #expect(app.everything(World.general).map(\.message.clientMsgId) == [id])

        await device.server.admit("team")
        await app.directory.load(workspace: "team")
        #expect(await until { await device.server.storedKeys.contains(id!) })
    }

    /// Opened from a notification while the first lists are slow: no list has ever named it.
    @Test func aChannelThatNoListHasHadClosesAndHoldsToo() async throws {
        let device = Device()
        await device.server.list(World.random, false)
        await device.app.session.refreshProfile()
        let gate = await device.server.gate("/api/workspaces/team/projects$")
        let app = device.app!
        let load = Task { await app.directory.load(workspace: "team") }
        await gate.arrived.untilRaised()
        let feed = app.feed(World.random)
        await device.server.refuse("team")
        app.hearRefusal()
        let id = try #require(feed.send("later").id)
        await device.settleBriefly()
        #expect(feed.isClosed && app.directory.isRefused)
        #expect(await device.server.strayPosts == 0)
        await gate.release.raise()
        _ = await load.value
        #expect(feed.isClosed && app.directory.isRefused)

        await device.restart()
        #expect(device.app.directory.isRefused && device.app.feed(World.random).isClosed)
        #expect(device.app.everything(World.random).map(\.message.clientMsgId) == [id])
        await device.server.admit("team")
        #expect(await until {
            device.clock.advance(by: .seconds(5))
            device.app.feed(World.random).retry(id)
            return await device.server.storedKeys.contains(id)
        })
    }

    /// Records of an older version say nothing of the workspace. While one is refused they wait, each channel is asked
    /// about, and the one that can be read is of another workspace.
    @Test func recordsWithoutAWorkspaceWaitUntilTheirChannelIsAskedAbout() async throws {
        let device = Device()
        await device.app.session.refreshProfile()
        await device.app.directory.load(workspace: "side")
        await device.server.fail(.unavailable, .unavailable)
        let there = device.app.feed(World.side).send("there").id!
        await device.app.directory.load(workspace: "team")
        let here = device.app.feed(World.random).send("here").id!
        #expect(await until { device.files.count == 2 && device.files.allSatisfy(\.failed) })
        device.app.life.end()
        for var record in device.files {
            record.workspace = nil
            try OutboxFiles(directory: device.directory).save(record)
        }
        await device.server.refuse("team")
        await device.restart(online: false)
        await device.app.session.refreshProfile()
        await device.app.directory.load(workspace: "team")
        #expect(await until {
            device.clock.advance(by: .seconds(5))
            return await device.server.storedKeys.contains(there)
        })
        #expect(await device.server.storedKeys == [there])
        #expect(await device.server.strayPosts == 0)
        #expect(device.app.everything(World.random).map(\.message.clientMsgId) == [here])
    }

    /// The refusal is heard only after a switch, of a request of the visit before, and the reader comes and goes.
    @Test(arguments: [false, true]) func aRefusalHeardAfterASwitchHoldsThroughAnyNumberOfThem(isReply: Bool) async {
        let (device, app, feed) = await world()
        await device.server.stub("POST /api/channels/\(World.general)", 401, #"{"code":"auth.unauthorized"}"#)
        await device.server.stub("/auth/refresh", 200, #"{"accessToken":"a2","refreshToken":"a-r2"}"#)
        let gate = await device.server.gate("/auth/refresh")
        let id = isReply ? app.reply("later").id : feed.send("later").id
        await gate.arrived.untilRaised()
        let ticket = app.ticket()
        await device.server.refuse("team")
        await app.directory.load(workspace: "side")
        let other = app.feed(World.side)
        app.directory.workspaceRefused(to: ticket, askedAt: SavedOrder.next())
        #expect(!app.directory.isRefused && !app.namesShown.isEmpty && !other.isClosed)
        for slug in ["team", "side"] { await app.directory.load(workspace: slug) }
        await gate.release.raise()
        await device.settleBriefly()
        #expect(await !device.server.storedKeys.contains(id!))
        #expect(app.everything(World.general).map(\.message.clientMsgId) == [id])
        await device.server.admit("team")
        await app.directory.load(workspace: "team")
        #expect(await until { await device.server.storedKeys.contains(id!) })
    }

    /// Written in a workspace whose refusal nobody has heard, then the other one is opened, also by the next process: its
    /// lists lack the channel, and the server finds it as little as the workspace.
    @Test(arguments: [false, true], 0...2)
    func anUnheardRefusalDeletesNothingEither(isReply: Bool, restarts: Int) async {
        let (device, app, feed) = await world()
        if isReply { await device.server.failReplies([.refused]) } else { await device.server.fail(.unavailable) }
        let id = isReply ? app.reply("kept").id : feed.send("kept").id
        #expect(await until { app.everything(World.general).first?.message.delivery == .failed })
        await device.server.refuse("team")
        if restarts == 0 { await app.directory.load(workspace: "side") }
        for _ in 0..<restarts { await device.restart(workspace: "side") }
        #expect(await until { await device.server.reads.contains(World.general) && !device.app.directory.lostChannels.isAsking })
        #expect(device.app.everything(World.general).map(\.message.clientMsgId) == [id])
        // Known to be refused now: not asked about any more.
        let reads = await device.server.reads.count
        device.clock.advance(by: LostChannels.longestPause)
        await device.app.directory.load(workspace: "side")
        #expect(await until { !device.app.directory.lostChannels.isAsking })
        #expect(await device.server.reads.count == reads)
    }

    /// The channel was not found because of its workspace, and the access is back before anybody asks about that.
    @Test func anAccessThatComesBackDuringTheQuestionDeletesNothing() async {
        let (device, app, feed) = await world()
        await device.server.fail(.unavailable)
        let id = feed.send("kept").id
        #expect(await until { app.unsent().first?.delivery == .failed })
        await device.server.refuse("team")
        let gate = await device.server.gate("\(World.general)/messages?limit=1")
        await app.directory.load(workspace: "side")
        await gate.arrived.untilRaised()
        await device.server.admit("team")
        await gate.release.raise()
        #expect(await until { !app.directory.lostChannels.isAsking })
        #expect(app.unsent().map(\.clientMsgId) == [id])
    }

    /// Nor did anybody hear of the refusal: the workspace gave no clear answer before the channel was asked about.
    @Test func aWorkspaceWithoutAnAnswerBeforeTheQuestionDeletesNothing() async {
        let (device, app, feed) = await world()
        await device.server.fail(.unavailable)
        let id = feed.send("kept").id
        #expect(await until { app.unsent().first?.delivery == .failed })
        await device.server.refuse("team")
        await device.server.stub("GET /api/workspaces/team", 503, "{}")
        let gate = await device.server.gate("\(World.general)/messages?limit=1")
        await app.directory.load(workspace: "side")
        await gate.arrived.untilRaised()
        await device.server.admit("team")
        await gate.release.raise()
        #expect(await until { !app.directory.lostChannels.isAsking })
        #expect(app.unsent().map(\.clientMsgId) == [id])
    }

    /// The other way round: the reader was let in, and is out when the channel is asked about.
    @Test func anAccessThatGoesDuringTheQuestionDeletesNothing() async {
        let (device, app, feed) = await world()
        await device.server.fail(.unavailable)
        let id = feed.send("kept").id
        #expect(await until { app.unsent().first?.delivery == .failed })
        let gate = await device.server.gate("/api/workspaces/team")
        await app.directory.load(workspace: "side")
        await gate.arrived.untilRaised()
        await device.server.refuse("team")
        await gate.release.raise()
        #expect(await until { !app.directory.lostChannels.isAsking })
        #expect(app.unsent().map(\.clientMsgId) == [id])
    }

    /// A record from before has no workspace: the lists that name the channel tell it.
    @Test func theListsTellTheWorkspaceOfAnOldRecord() async throws {
        let (device, _, feed) = await world()
        await device.server.fail(.unavailable)
        let id = feed.send("kept").id
        #expect(await until { device.app.unsent().first?.delivery == .failed })
        var record = try #require(device.files.first)
        #expect(record.workspace == "team")
        device.app.life.end()
        record.workspace = nil
        try OutboxFiles(directory: device.directory).save(record)
        await device.restart()
        await device.server.refuse("team")
        await device.app.directory.load(workspace: "side")
        #expect(await until { await device.server.reads.contains(World.general) && !device.app.directory.lostChannels.isAsking })
        #expect(device.app.unsent().map(\.clientMsgId) == [id])
    }

    /// Of a record from before nobody knows the workspace: it may be the one that is refused.
    @Test func aChannelOfAnUnknownWorkspaceIsNotTakenForLost() async throws {
        let (device, _, feed) = await world()
        await device.server.fail(.unavailable)
        let id = feed.send("kept").id
        #expect(await until { device.app.unsent().first?.delivery == .failed })
        var record = try #require(device.files.first)
        device.app.life.end()
        record.workspace = nil
        try OutboxFiles(directory: device.directory).save(record)
        await device.server.close(World.general)
        let gate = await device.server.gate("\(World.general)/messages?limit=1")
        await device.restart()
        await gate.arrived.untilRaised()
        device.app.hearRefusal()
        await gate.release.raise()
        #expect(await until { !device.app.directory.lostChannels.isAsking })
        #expect(device.app.unsent().map(\.clientMsgId) == [id])
    }

    /// The leave of a group is "not found" with its workspace: what is unsent there stays.
    @Test func aLeaveInARefusedWorkspaceDeletesNothing() async throws {
        let (device, app, _) = await world()
        await device.server.fail(.refused)
        let id = app.feed(World.group).send("kept").id
        #expect(await until { app.unsent(World.group).first?.delivery == .failed })
        let exit = ChannelLeave(directory: app.directory, ticket: app.ticket(), channelID: World.group)
        await device.server.refuse("team")
        app.hearRefusal()
        await device.server.stub("/leave", 404, #"{"code":"channel.not_found"}"#)
        await exit.leave(closing: AppNavigation())
        #expect(!exit.left && app.unsent(World.group).map(\.clientMsgId) == [id])
    }

    /// A forward that waits for a new token.
    @Test func aForwardDoesNotLeaveEither() async throws {
        let (device, app, feed) = await world()
        let sheet = try #require(ForwardMessage(
            directory: app.directory, feed: feed, message: feed.messages[0], clock: device.clock))
        sheet.note = "look"
        sheet.pick(World.random)
        await device.server.stub("/forward", 401, #"{"code":"auth.unauthorized"}"#)
        await device.server.stub("/auth/refresh", 200, #"{"accessToken":"a2","refreshToken":"a-r2"}"#)
        let gate = await device.server.gate("/auth/refresh")
        let press = Task { await sheet.submit() }
        await gate.arrived.untilRaised()
        app.hearRefusal()
        await gate.release.raise()
        await press.value
        #expect(await device.server.lines.count { $0.contains("/forward") } == 1)
        #expect(sheet.copy == nil && sheet.note == "look" && sheet.isRefused && sheet.targets.isEmpty)
    }

    @Test func savedMessagesComeBackAndAnOldAnswerDoesNot() async throws {
        let (device, app, _) = await world()
        let list = try #require(app.directory.savedMessages())
        await device.server.stub("/saved-messages", 200, #"{"items":[],"nextCursor":null}"#, always: true)
        await list.load()
        #expect(list.items != nil)
        let gate = await device.server.gate("/saved-messages")
        let read = Task { await list.load() }
        await gate.arrived.untilRaised()
        app.hearRefusal()
        #expect(list.items == nil && list.loadFailure == .workspaceNotFound)
        await gate.release.raise()
        await read.value
        #expect(list.items == nil)
        await app.directory.load(workspace: "team")
        #expect(await until { list.items != nil })
    }

    @Test func aSearchAnswerFromBeforeIsDropped() async throws {
        let (device, app, _) = await world()
        await device.server.stub("/search", 200, hit, always: true)
        let search = try #require(app.directory.search)
        let gate = await device.server.gate("/search")
        search.text = "secret"
        let read = search.submit()
        await gate.arrived.untilRaised()
        app.hearRefusal()
        await gate.release.raise()
        await read?.value
        #expect(search.hits == nil)
    }

    /// A list of an older load is refused while newer lists, asked for before that was heard, are on their way.
    @Test func listsThatCameTooEarlyAreAskedForAgain() async {
        let (device, app, _) = await world()
        await device.server.refuse("team")
        var first: [(arrived: Flag, release: Flag)] = []
        for part in ["projects", "direct-messages", "group-conversations"] {
            first.append(await device.server.gate("workspaces/team/\(part)"))
        }
        let old = Task { await app.directory.load(workspace: "team") }
        for gate in first { await gate.arrived.untilRaised() }
        await device.server.admit("team")
        let second = await device.server.gate("team/projects")
        let new = Task { await app.directory.load(workspace: "team") }
        await second.arrived.untilRaised()
        for gate in first { await gate.release.raise() }
        _ = await old.value
        #expect(await until { app.directory.isRefused })
        let third = await device.server.gate("/api/workspaces/team/projects$")
        await second.release.raise()
        _ = await new.value
        #expect(await until {
            device.clock.advance(by: .seconds(5))
            return await third.arrived.raised > 0
        })
        #expect(app.directory.isRefused && app.namesShown.isEmpty)
        // Nothing of the tasks is open, so they hear of the return by those lists too.
        #expect(app.directory.tasks?.block(of: "BE") == .workspaceGone)
        await third.release.raise()
        #expect(await until { !app.directory.isRefused && app.directory.tasks?.block(of: "BE") == nil })
    }

    /// The first lists of a visit are refused: nothing else would ask again.
    @Test func aWorkspaceRefusedFromTheStartIsAskedAgain() async {
        let (device, app, _) = await world()
        await device.server.refuse("side")
        await app.directory.load(workspace: "side")
        #expect(app.directory.isRefused && app.directory.wantsReload)
        await device.server.admit("side")
        #expect(await until {
            device.clock.advance(by: .seconds(60))
            return !app.directory.isRefused
        })
    }

    /// Of a request about one project's channels, while the other lists still came.
    @Test func aProjectsChannelsCanTellItToo() async {
        let (device, app, _) = await world()
        await device.server.stub("/projects/BE/channels", 404, #"{"code":"workspace.not_found"}"#)
        await app.directory.load(workspace: "team")
        #expect(app.directory.isRefused && app.namesShown.isEmpty)
    }

    /// "Not found" for a channel says nothing of the channel then: neither what is unsent nor a draft goes.
    @Test func noChannelIsTakenForLost() async {
        let (device, app, feed) = await world()
        feed.draft = "half"
        await device.server.fail(.refused)
        let failed = feed.send("failed").id
        #expect(await until { app.unsent().first?.delivery == .failed })
        // The list lacks the channel, and before the question is answered the workspace is refused.
        await device.server.close(World.general)
        let gate = await device.server.gate("\(World.general)/messages?limit=1")
        await app.directory.load(workspace: "team")
        await gate.arrived.untilRaised()
        await device.server.refuse("team")
        app.hearRefusal()
        await gate.release.raise()
        #expect(await until { !app.directory.lostChannels.isAsking })
        #expect(app.unsent().map(\.clientMsgId) == [failed] && feed.draft == "half")
    }

    /// One answer for both (UL-1092): "My work" that is let in says that the reader is in, but not what the lists have now.
    @Test func anAnswerToTheTasksDoesNotShowTheOldLists() async throws {
        let (device, app, _) = await world()
        let tasks = try #require(app.directory.tasks)
        let gate = await device.server.gate("team/projects")
        app.hearRefusal()
        #expect(app.directory.isRefused && tasks.isRefused)
        await device.server.stub("/my-tasks", 200, "[]", always: true)
        await tasks.myWork.refresh().value
        #expect(!tasks.isRefused && app.directory.isRefused && app.namesShown.isEmpty)
        // It is outdated: the answer came to a later question.
        app.directory.workspaceRefused(to: app.ticket(), askedAt: 0)
        #expect(!tasks.isRefused)
        await gate.release.raise()
        #expect(await until { device.clock.advance(by: .seconds(5)); return !app.directory.isRefused })
        #expect(!app.namesShown.isEmpty)
    }

    @Test func aSignOutForgetsTheRefusal() async {
        let (device, app, _) = await world()
        await device.server.refuse("team")
        await app.directory.load(workspace: "team")
        let ticket = app.ticket()
        await app.signOut()
        await device.server.admit("team")
        await app.signIn("grace")
        // Nobody has told this account anything yet.
        await device.server.failLists(true)
        await app.directory.load(workspace: "team")
        #expect(!app.directory.isRefused)
        // Nor does what the account before asked.
        app.directory.workspaceRefused(to: ticket, askedAt: SavedOrder.next())
        #expect(!app.directory.isRefused)
        await device.server.failLists(false)
        await app.directory.load(workspace: "team")
        #expect(!app.namesShown.isEmpty)
    }

    /// Nothing read is kept on the device, so a start shows nothing before a read has come.
    @Test func afterARestartNothingShowsBeforeARead() async {
        let (device, app, _) = await world()
        await device.server.refuse("team")
        await app.directory.load(workspace: "team")
        await device.restart()
        #expect(device.app.directory.isRefused && device.app.namesShown.isEmpty)
    }
}

extension Device {
    /// For what must not happen: time enough for it, though no proof.
    fileprivate func settleBriefly() async { for _ in 0..<40 { try? await Task.sleep(for: .milliseconds(2)) } }
}

/// Two workspaces, refusals, returns, late answers, sign-outs, sends and restarts in any order.
@MainActor
struct WorkspaceRefusalOrderTests {
    /// More with `REFUSAL_SEEDS=5000 swift test --filter WorkspaceRefusalOrder`.
    nonisolated static let seeds = ProcessInfo.processInfo.environment["REFUSAL_SEEDS"].flatMap(UInt64.init) ?? 40

    @Test(arguments: 0..<seeds) func nothingOfARefusedWorkspaceShows(seed: UInt64) async {
        let model = RefusalModel(seed: seed, device: await Device.started())
        for _ in 0..<30 { await model.step() }
        await model.finish()
    }
}

@MainActor
private final class RefusalModel {
    let seed: UInt64
    let device: Device
    var random: SeededRandom
    var workspace = "team"
    var log: [String] = []
    /// Not removed by a sign-out.
    var written: Set<String> = []
    /// The rule, kept apart from the code: a workspace opens only by whole lists that came to the server after its last
    /// refusal, and closes only by a refusal. By slug: whether it is closed,
    /// and the number of the request that says so.
    var state: [String: (isOut: Bool, since: Int)] = [:]
    var gates: [(release: [Flag], load: Task<Bool, Never>)] = []

    init(seed: UInt64, device: Device) {
        (self.seed, self.device) = (seed, device)
        random = SeededRandom(mixing: seed)
    }

    var app: Device.Run { device.app }
    var context: Comment { "seed \(seed): \(log.joined(separator: " "))" }
    var isOut: Bool { state[workspace]?.isOut ?? false }

    /// The newest lists are asked for with nobody else at work, so they decide.
    func load(_ slug: String) async {
        let came = await app.directory.load(workspace: slug)
        let isRefused = await device.server.isRefused(slug)
        #expect(!isRefused || !came, context)
        #expect(app.directory.isRefused == isRefused, context)
    }

    func step() async {
        let action = Int.random(in: 0..<15, using: &random)
        log.append("\(action)")
        let channel = World.channels.filter { $0.value == workspace }.keys.sorted().randomElement(using: &random)!
        switch action {
        case 0, 1: await device.server.refuse(workspace)
        case 2, 3: await device.server.admit(workspace)
        case 4, 5: await load(workspace)
        case 6:
            await releaseAll()
            workspace = workspace == "team" ? "side" : "team"
            await load(workspace)
        case 7, 8:
            if let id = app.feed(channel).send("m\(log.count)").id { written.insert(id) }
        case 9:
            if let id = app.reply("r\(log.count)", in: channel).id { written.insert(id) }
        case 10:
            // Heard by something else, asked for now or long ago.
            let isOld = Bool.random(using: &random)
            let since = await device.server.lines.count
            app.directory.workspaceRefused(to: app.ticket(), askedAt: isOld ? 0 : SavedOrder.next())
            state[workspace] = (true, since)
        case 11:
            // Lists whose answers are late.
            let slug = workspace
            var held: [(arrived: Flag, release: Flag)] = []
            for part in ["projects", "direct-messages", "group-conversations"] {
                held.append(await device.server.gate("workspaces/\(slug)/\(part)"))
            }
            let task = Task { await app.directory.load(workspace: slug) }
            for gate in held { await gate.arrived.untilRaised() }
            gates.append((held.map(\.release), task))
        case 12: await releaseAll()
        case 13:
            // A list can lack a channel that the reader is in: opened from a link, it has never been in one.
            await device.server.list(World.random, Bool.random(using: &random))
        default:
            await releaseAll()
            if Bool.random(using: &random) {
                log.append("restart")
                state = [:]
                await device.restart(online: false)
                await app.session.refreshProfile()
            } else {
                log.append("sign-out")
                await app.signOut()
                (state, written) = ([:], [])
                await app.signIn("ada")
            }
            await load(workspace)
        }
        await check()
    }

    private func releaseAll() async {
        for gate in gates {
            for flag in gate.release { await flag.raise() }
            _ = await gate.load.value
        }
        gates = []
    }

    private func check() async {
        let isRefused = app.directory.isRefused
        if isRefused != isOut {
            let since = state[workspace]?.since ?? 0
            // A refusal closes whenever it is heard, however old it is.
            let reason = await device.server.word(on: workspace, isRefusal: isRefused, after: isRefused ? 0 : since)
            #expect(reason != nil, "\(isRefused ? "closed" : "open") without a word, \(context)")
            state[workspace] = (isRefused, max(reason ?? since, since))
        }
        if isRefused {
            #expect(app.namesShown.isEmpty, context)
            // A page of its own that was asked for later may open a channel.
            let since = await device.server.lines.dropFirst(state[workspace]?.since ?? 0)
            for feed in app.directory.openFeeds where !feed.isClosed {
                #expect(since.contains { $0.hasPrefix("GET /api/channels/\(feed.channelID)/messages") }, context)
            }
        }
        let unsent = Set(World.channels.keys.flatMap { app.everything($0) }.map(\.message.clientMsgId))
        let stored = Set(await device.server.storedKeys)
        #expect(written.isSubset(of: unsent.union(stored)), context)
        #expect(await device.server.lines.count < 3_000, context)
    }

    /// Everybody is let in: all that was written arrives, once.
    func finish() async {
        await releaseAll()
        await device.server.list(World.random, true)
        for slug in ["team", "side"] {
            await device.server.admit(slug)
            await load(slug)
            workspace = slug
            await check()
            #expect(!app.namesShown.isEmpty, context)
            #expect(await until {
                for channel in World.channels.filter({ $0.value == slug }).keys {
                    // What had left before the refusal was heard was refused, and waits for its Retry.
                    for (root, message) in app.everything(channel) where message.delivery == .failed {
                        if let root { app.thread(channel, root).retry(message.clientMsgId) } else { app.feed(channel).retry(message.clientMsgId) }
                    }
                }
                device.clock.advance(by: .seconds(5))
                return World.channels.filter { $0.value == slug }.keys.allSatisfy { self.app.everything($0).isEmpty }
            }, context)
        }
        let stored = await device.server.storedKeys
        #expect(Set(stored).count == stored.count && written.isSubset(of: stored), context)
    }
}
