import Foundation
import Observation
import Testing

@testable import AppCore

/// What counts as a refusal, and what is unsent from before the app stored its workspace (UL-1099).
@MainActor
struct WorkspaceRefusalWordTests {
    private func world() async -> (Device, Device.Run, MessageFeed) {
        let device = Device()
        await device.server.makeGroup()
        await device.server.makeDirect()
        await device.server.post("secret")
        await device.open()
        let feed = device.app.feed()
        await feed.beginVisit(unread: nil)
        return (device, device.app, feed)
    }

    /// The questions about what may be lost have been asked and answered.
    private func questionsEnd(_ device: Device) async -> Bool {
        await until {
            guard await device.server.reads.contains(World.general) else { return false }
            return !device.app.directory.lostChannels.isAsking
        }
    }

    /// As an older version of the app wrote it.
    private func forgetWorkspace(_ device: Device) throws {
        var record = try #require(device.files.first)
        record.workspace = nil
        try OutboxFiles(directory: device.directory).save(record)
    }

    // MARK: a code

    /// A proxy or a deploy answers so: it knows nothing of the reader's access.
    @Test(
        arguments: ["/team/projects", "/team/direct-messages", "/presence", "/search", "/saved-messages", "/team/members", "/my-tasks"],
        [(404, "<html>not found</html>"), (403, "<html>no</html>"), (404, #"{"statusCode":404,"code":""}"#)])
    func anAnswerWithoutACodeClosesNothing(part: String, answer: (Int, String)) async throws {
        let (device, app, feed) = await world()
        await device.server.stub(part, answer.0, answer.1, always: true)
        let asked = await device.server.lines.count
        switch part {
        case "/presence":
            await app.realtime.connect()
            #expect(await until {
                let isAsked = await device.server.lines.dropFirst(asked).contains { $0.contains(part) }
                return isAsked && app.directory.presence?.isReading == false
            })
        case "/search":
            app.directory.search?.text = "secret"
            await app.directory.search?.submit()?.value
        case "/saved-messages": await app.directory.savedMessages()?.load()
        case "/team/members": await app.directory.search?.loadMembers()?.value
        case "/my-tasks": await app.directory.tasks?.myWork.refresh().value
        default: await app.directory.load(workspace: "team")
        }
        #expect(await device.server.lines.dropFirst(asked).contains { $0.contains(part) })
        #expect(!app.directory.isRefused && !feed.isClosed && feed.messages.map(\.body) == ["secret"])
        #expect(app.directory.title(for: World.direct) == "Grace")
    }

    /// The same for a project, its tasks, a channel and a thread.
    @Test(arguments: [403, 404]) func withoutACodeItIsTrouble(status: Int) {
        for body in ["", "<html></html>", #"{"statusCode":404,"message":"Not found"}"#, #"{"code":""}"#] {
            let error = APIError(status: status, body: Data(body.utf8))
            #expect(!ChannelDirectory.isRefusal(error) && !MessageFeed.closesChannel(error))
            #expect(TaskFailure(error) == .unavailable && WorkspaceFailure(error) == .unavailable)
        }
        let refusal = APIError(status: status, body: Data(#"{"code":"access.forbidden"}"#.utf8))
        #expect(ChannelDirectory.isRefusal(refusal) && MessageFeed.closesChannel(refusal) && TaskFailure(refusal).isLoss)
        let account = APIError(status: 403, body: Data(#"{"code":"auth.email_not_verified"}"#.utf8))
        #expect(!ChannelDirectory.isRefusal(account) && !MessageFeed.closesChannel(account) && TaskFailure(account) == .unavailable)
    }

    /// The open list and card of tasks stay, and say that they could not be read again.
    @Test(arguments: [403, 404]) func tasksStayWithoutACode(status: Int) async throws {
        let (device, app, _) = await world()
        let tasks = try #require(app.directory.tasks)
        await device.server.stub("/BE/tasks", 200, "[]")
        await tasks.readList("BE").value
        #expect(tasks.rows("BE")?.isEmpty == true)
        await device.server.stub("/BE/tasks", status, "<html></html>")
        await tasks.readList("BE").value
        #expect(tasks.rows("BE")?.isEmpty == true && tasks.block(of: "BE") == nil)
        #expect(tasks.lists["BE"]?.failure == .unavailable)
        #expect(!app.directory.isRefused)
    }

    // MARK: records without a workspace

    /// The lists of a run tell where it belongs. The next run may hear of a refusal before any list.
    @Test(arguments: [false, true]) func theListsTellWhereAnOldRecordBelongs(isReply: Bool) async throws {
        let (device, _, feed) = await world()
        if isReply { await device.server.failReplies([.refused]) } else { await device.server.fail(.refused) }
        let id = isReply ? device.app.reply("kept").id : feed.send("kept").id
        #expect(await until { device.app.everything(World.general).first?.message.delivery == .failed })
        device.app.life.end()
        try forgetWorkspace(device)
        await device.restart()
        #expect(!device.app.directory.isRefused && device.files.map(\.workspace) == ["team"])

        await device.server.refuse("team")
        await device.restart(workspace: "side")
        #expect(await questionsEnd(device))
        #expect(device.app.everything(World.general).map(\.message.clientMsgId) == [id] && device.files.count == 1)
    }

    /// The refusal was heard, and then the reader opened the other workspace: it may be of any that is refused.
    @Test(arguments: [false, true]) func anOldRecordStaysWhileAnyWorkspaceIsRefused(isReply: Bool) async throws {
        let (device, _, feed) = await world()
        if isReply { await device.server.failReplies([.refused]) } else { await device.server.fail(.refused) }
        let id = isReply ? device.app.reply("kept").id : feed.send("kept").id
        #expect(await until { device.app.everything(World.general).first?.message.delivery == .failed })
        device.app.life.end()
        try forgetWorkspace(device)
        await device.server.refuse("team")
        await device.restart()
        #expect(device.app.directory.isRefused)
        #expect(await until { !device.app.directory.lostChannels.isAsking })

        await device.app.directory.load(workspace: "side")
        let asked = await device.server.reads.count
        device.clock.advance(by: LostChannels.longestPause)
        #expect(await until {
            guard await device.server.reads.count > asked else { return false }
            return !device.app.directory.lostChannels.isAsking
        })
        #expect(device.app.everything(World.general).map(\.message.clientMsgId) == [id] && device.files.count == 1)
    }

    /// Opened from a notification while another workspace is on screen: the record knows better.
    @Test func aChannelOpenedElsewhereKeepsItsWorkspace() async throws {
        let device = Device()
        await device.open("side")
        await device.server.fail(.refused)
        let id = device.app.feed(World.side).send("kept").id
        #expect(await until { device.app.unsent(World.side).first?.delivery == .failed })
        await device.restart(workspace: "team")
        #expect(await until { !device.app.directory.lostChannels.isAsking })
        _ = device.app.feed(World.side)
        await device.server.refuse("side")
        let asked = await device.server.reads.count
        device.clock.advance(by: LostChannels.longestPause)
        await device.app.directory.load(workspace: "team")
        #expect(await until {
            guard await device.server.reads.count > asked else { return false }
            return !device.app.directory.lostChannels.isAsking
        })
        #expect(device.app.unsent(World.side).map(\.clientMsgId) == [id] && device.files.count == 1)
    }

    // MARK: held, and asked again

    /// Written before the first lists, in a channel that they never name: it goes when the workspace is back, without a press.
    @Test func whatIsHeldInAnUnlistedChannelGoes() async throws {
        let device = Device()
        await device.server.list(World.random, false)
        let app = device.app!
        await app.session.refreshProfile()
        let gate = await device.server.gate("/api/workspaces/team/projects$")
        let load = Task { await app.directory.load(workspace: "team") }
        await gate.arrived.untilRaised()
        await device.server.refuse("team")
        _ = try #require(app.feed(World.random).send("m").id)
        _ = try #require(app.reply("r", in: World.random).id)
        app.directory.workspaceRefused(to: app.directory.requestTicket()!, askedAt: SavedOrder.next())
        await gate.release.raise()
        _ = await load.value
        await device.server.admit("team")
        await app.directory.load(workspace: "team")
        #expect(await until {
            device.clock.advance(by: .seconds(5))
            return app.everything(World.random).isEmpty
        })
        #expect(await device.server.strayPosts == 0)
        #expect(await device.server.storedKeys.count == 2)
    }

    // MARK: the return

    /// A message of unknown home ran out of its pause while another workspace was refused. The lists of its own, which nobody
    /// ever refused, let it go.
    @Test func aMessageHeldForAnotherWorkspaceGoesWithTheListsOfItsOwn() async throws {
        let (device, _, feed) = await world()
        await device.server.fail(.unavailable)
        let id = try #require(feed.send("kept").id)
        #expect(await until { device.app.unsent().first?.delivery == .failed })
        device.app.life.end()
        try forgetWorkspace(device)
        await device.server.refuse("side")
        // Nothing tells where the channel belongs.
        await device.server.answerReads((503, "{}"))
        await device.restart(workspace: "side")
        #expect(device.app.directory.isRefused)
        #expect(await until {
            device.clock.advance(by: .seconds(1))
            return device.app.unsent().first?.delivery == .sending && device.app.session.outbox?.busyChannels.isEmpty == true
        })
        #expect(await !device.server.storedKeys.contains(id))
        await device.app.directory.load(workspace: "team")
        #expect(await until { await device.server.storedKeys.contains(id) })
    }

    /// The device did not take the workspace: the next lists write it down.
    @Test(arguments: [false, true]) func aWorkspaceThatCouldNotBeStoredIsStoredLater(isReply: Bool) async throws {
        let (device, _, feed) = await world()
        if isReply { await device.server.failReplies([.refused]) } else { await device.server.fail(.refused) }
        _ = isReply ? device.app.reply("kept").id : feed.send("kept").id
        #expect(await until { device.app.everything(World.general).first?.message.delivery == .failed })
        device.app.life.end()
        try forgetWorkspace(device)
        await device.restart(workspace: "side")
        #expect(device.files.map(\.workspace) == [nil])
        device.app.storage.faults.withLock { $0.save = true }
        await device.app.directory.load(workspace: "team")
        #expect(device.files.map(\.workspace) == [nil])
        device.app.storage.faults.withLock { $0.save = false }
        await device.app.directory.load(workspace: "team")
        #expect(device.files.map(\.workspace) == ["team"])
    }

    /// Read before the refusal, they are of before it too.
    @Test(arguments: [200, 503]) func theNamesOfAFeedThatWereReadAreReadAgain(late: Int) async throws {
        let device = Device()
        await device.server.post("row")
        await device.open()
        func people(_ name: String) -> String {
            #"{"canInvite":false,"inviteCandidates":[],"members":[{"userId":"\#(World.grace)","name":"\#(name)","role":"MEMBER","canRemove":false}]}"#
        }
        let path = "/channels/\(World.general)/members"
        await device.server.stub(path, 200, people("Before"))
        let feed = device.app.feed()
        await feed.beginVisit(unread: nil)
        #expect(await until { feed.names[World.grace] == "Before" })
        let gate = await device.server.gate(path)
        await device.server.stub(path, late, late == 200 ? people("Old") : "{}")
        device.app.directory.workspaceRefused(to: device.app.directory.requestTicket()!, askedAt: SavedOrder.next())
        await device.app.directory.load(workspace: "team")
        await gate.arrived.untilRaised()
        #expect(await until { !feed.isClosed })
        #expect(feed.names[World.grace] == nil && feed.mentionCandidates(keeping: []).isEmpty)
        // One read is out, and refused once more it stays the one that asks again.
        await device.server.stub(path, 200, people("Now"))
        device.app.directory.workspaceRefused(to: device.app.directory.requestTicket()!, askedAt: SavedOrder.next())
        await device.app.directory.load(workspace: "team")
        #expect(await until { !feed.isClosed })
        await feed.loadLatest()
        #expect(await device.server.lines.count { $0.hasSuffix(path) } == 2)
        await gate.release.raise()
        #expect(await until { feed.names[World.grace] == "Now" })
        #expect(await device.server.lines.count { $0.hasSuffix(path) } == 3)
    }

    /// Lists of before the refusal lack the project: what is picked waits for the lists after it.
    @Test func listsOfBeforeTakeNoFilterAway() async throws {
        let (device, app, _) = await world()
        let search = try #require(app.directory.search)
        let project = try #require(app.directory.chatProjects.first)
        search.applyFilters(SearchFilters(projectID: project.id))
        let path = "GET /api/workspaces/team/projects$"
        await device.server.stub(path, 200, "[]")
        let gate = await device.server.gate("/api/workspaces/team/projects$")
        let load = Task { await app.directory.load(workspace: "team") }
        await gate.arrived.untilRaised()
        app.directory.workspaceRefused(to: app.directory.requestTicket()!, askedAt: SavedOrder.next())
        await gate.release.raise()
        _ = await load.value
        #expect(search.filters.projectID == project.id)
        await app.directory.load(workspace: "team")
        #expect(!app.directory.isRefused && search.filters.projectID == project.id)
        await device.server.stub(path, 200, "[]")
        await app.directory.load(workspace: "team")
        #expect(search.filters.projectID == nil)
    }

    /// They are asked for beside the page, a moment after it began. The refusal is heard in between.
    @Test func noNamesAreAskedForOnceTheWorkspaceIsRefused() async throws {
        let (device, app, _) = await world()
        let (directory, list) = (app.directory, try #require(app.directory.savedMessages()))
        let before = await device.server.lines.count { $0.hasSuffix("/team/members") }
        withObservationTracking { _ = list.loading } onChange: {
            MainActor.assumeIsolated {
                directory.workspaceRefused(to: directory.requestTicket()!, askedAt: SavedOrder.next())
            }
        }
        await list.load()
        #expect(directory.isRefused && list.names.isEmpty && list.items == nil)
        #expect(await device.server.lines.count { $0.hasSuffix("/team/members") } == before)
    }

    /// The conversation is made, and the workspace is refused before the lists have it: the sheet stays as it is, and no closed
    /// channel opens.
    @Test func aConversationMadeBeforeARefusalDoesNotOpen() async throws {
        let (device, app, _) = await world()
        let sheet = try #require(NewConversation(
            directory: app.directory, currentSlug: { "team" }, currentUserID: { World.ada }, clock: device.clock))
        await sheet.load()
        sheet.toggle(World.grace)
        await device.server.stub("POST /api/workspaces/team/direct-messages", 200, #"{"channelId":"\#(World.direct)"}"#)
        let navigation = AppNavigation()
        let gate = await device.server.gate("/api/workspaces/team/projects$")
        let press = Task { await sheet.submit(opening: navigation) }
        await gate.arrived.untilRaised()
        await device.server.refuse("team")
        app.directory.workspaceRefused(to: app.directory.requestTicket()!, askedAt: SavedOrder.next())
        await gate.release.raise()
        #expect(await !press.value)
        #expect(navigation.channelID == nil && sheet.picked == [World.grace] && app.directory.isRefused)
    }

    /// The same with the refusal over when the answer comes: only lists of after it say that the conversation is the reader's.
    @Test(arguments: [false, true]) func aConversationMadeBeforeARefusalThatIsOverOpensIfItIsListed(isListed: Bool) async throws {
        let device = Device()
        await device.open()
        let app = device.app!
        let sheet = try #require(NewConversation(
            directory: app.directory, currentSlug: { "team" }, currentUserID: { World.ada }, clock: device.clock))
        await sheet.load()
        sheet.toggle(World.grace)
        let post = "POST /api/workspaces/team/direct-messages"
        await device.server.stub(post, 200, #"{"channelId":"\#(World.direct)"}"#)
        let navigation = AppNavigation()
        let gate = await device.server.gate("team/direct-messages")
        let press = Task { await sheet.submit(opening: navigation) }
        await gate.arrived.untilRaised()
        app.hearRefusal()
        if isListed { await device.server.makeDirect() }
        await app.directory.load(workspace: "team")
        await gate.release.raise()
        #expect(await press.value == isListed)
        #expect(navigation.channelID == (isListed ? World.direct : nil))
        #expect((app.directory.conversation(for: World.direct) != nil) == isListed)
        guard !isListed else { return }
        // The sheet is as it was once its people are read again, and the next press asks the server.
        await sheet.load()
        #expect(sheet.picked == [World.grace] && sheet.canSubmit)
        await device.server.stub(post, 200, #"{"channelId":"\#(World.direct)"}"#)
        #expect(await sheet.submit(opening: navigation))
        #expect(navigation.channelID == World.direct)
    }

    /// As good as an answer that was lost: the sheet stays, and names the channel once a list does.
    @Test(arguments: [false, true]) func aChannelMadeBeforeARefusalIsShownByTheListsOnly(isOver: Bool) async throws {
        let (device, app, _) = await world()
        let made = "0190f5c4-0000-7000-8000-00000000cafe"
        let navigation = AppNavigation()
        let sheet = try #require(NewChannel(
            directory: app.directory, projectKey: "BE", navigation: navigation, clock: device.clock))
        sheet.name = "plans"
        let post = "POST /api/workspaces/team/projects/BE/channels"
        await device.server.stub(post, 201, #"{"id":"\#(made)","name":"plans","description":"","type":"PUBLIC"}"#)
        let gate = await device.server.gate("projects/BE/channels")
        let press = Task { await sheet.submit() }
        await gate.arrived.untilRaised()
        app.hearRefusal()
        if isOver { await app.directory.load(workspace: "team") }
        await gate.release.raise()
        await press.value
        #expect(navigation.channelID == nil && app.directory.projectChannel(made) == nil && sheet.found == nil)
        await device.server.stub(
            "GET /api/workspaces/team/projects/BE/channels", 200,
            #"[{"id":"\#(made)","name":"plans","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
        await app.directory.load(workspace: "team")
        #expect(sheet.found?.id == made)
        #expect(sheet.openFound() && navigation.channelID == made)
    }

    /// The lists that let the reader in again name the channel before its answer comes: it opens.
    @Test func aChannelThatTheListsNameBeforeItsAnswerOpens() async throws {
        let (device, app, _) = await world()
        let made = "0190f5c4-0000-7000-8000-00000000cafe"
        let navigation = AppNavigation()
        let sheet = try #require(NewChannel(
            directory: app.directory, projectKey: "BE", navigation: navigation, clock: device.clock))
        sheet.name = "plans"
        let post = "POST /api/workspaces/team/projects/BE/channels"
        await device.server.stub(post, 201, #"{"id":"\#(made)","name":"plans","description":"","type":"PUBLIC"}"#)
        let gate = await device.server.gate("projects/BE/channels")
        let press = Task { await sheet.submit() }
        await gate.arrived.untilRaised()
        app.hearRefusal()
        await device.server.stub(
            "GET /api/workspaces/team/projects/BE/channels", 200,
            #"[{"id":"\#(made)","name":"plans","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#,
            always: true)
        await app.directory.load(workspace: "team")
        await gate.release.raise()
        await press.value
        #expect(navigation.channelID == made && sheet.isDone && !sheet.isSending)
        #expect(app.directory.chatProjects.flatMap(\.channels).count { $0.id == made } == 1)
    }

    /// The workspace on screen was refused since, and the channel is of another one: made is made.
    @Test func aRefusalElsewhereLeavesNoDoubtOfAChannel() async throws {
        let (device, app, _) = await world()
        let navigation = AppNavigation()
        let sheet = try #require(NewChannel(
            directory: app.directory, projectKey: "BE", navigation: navigation, clock: device.clock))
        sheet.name = "plans"
        let post = "POST /api/workspaces/team/projects/BE/channels"
        await device.server.stub(
            post, 201, #"{"id":"0190f5c4-0000-7000-8000-00000000cafe","name":"plans","description":"","type":"PUBLIC"}"#)
        let gate = await device.server.gate("projects/BE/channels")
        let press = Task { await sheet.submit() }
        await gate.arrived.untilRaised()
        await app.directory.load(workspace: "side")
        app.directory.workspaceRefused(to: try #require(app.directory.requestTicket()), askedAt: SavedOrder.next())
        await gate.release.raise()
        await press.value
        #expect(navigation.channelID == nil && sheet.isDone && !sheet.mayExist)
    }

    /// The names went with the refusal, and the one read after it met trouble: whatever reads next asks once more.
    @Test(arguments: ["lists", "visit", "latest"]) func namesThatARefusalTookAreAskedForAfterTrouble(next: String) async throws {
        let device = Device()
        await device.server.post("row")
        await device.open()
        let people = #"{"canInvite":false,"inviteCandidates":[],"members":[{"userId":"\#(World.grace)","name":"Grace","role":"MEMBER","canRemove":false}]}"#
        let path = "/channels/\(World.general)/members"
        await device.server.stub(path, 200, people)
        let feed = device.app.feed()
        await feed.beginVisit(unread: nil)
        #expect(await until { feed.names[World.grace] == "Grace" })
        await device.server.stub(path, 503, "{}", always: true)
        device.app.hearRefusal()
        await device.app.directory.load(workspace: "team")
        let asked: @MainActor () async -> Int = { await device.server.lines.count { $0.hasSuffix(path) } }
        #expect(await until { await asked() > 1 && !feed.isClosed && !feed.namesAreOut })
        // The return, its lists and its newest page ask, once each. After them it is quiet, however long nothing happens.
        await device.pass()
        let before = await asked()
        #expect(before <= 4)
        await device.pass()
        #expect(await asked() == before && feed.names.isEmpty)
        await device.server.unstub()
        await device.server.stub(path, 200, people, always: true)
        switch next {
        case "lists": await device.app.directory.load(workspace: "team")
        case "latest": await feed.loadLatest()
        default:
            feed.endVisit()
            // Straight to a message: the newest page is not read.
            await feed.beginVisit(unread: nil, target: 1)
        }
        #expect(await until { feed.names[World.grace] == "Grace" })
        // Here again, nobody owes them.
        await device.app.directory.load(workspace: "team")
        await feed.loadLatest()
        #expect(await asked() == before + 1)
    }

    /// Two replies were held, and the channel is archived while the first is on its way.
    @Test func noHeldReplyGoesToAnArchive() async throws {
        let (device, app, _) = await world()
        let post = "POST /api/channels/\(World.general)/messages/"
        await device.server.stub(post, 401, #"{"code":"auth.unauthorized"}"#)
        await device.server.stub("/auth/refresh", 200, #"{"accessToken":"a2","refreshToken":"a-r2"}"#)
        let token = await device.server.gate("/auth/refresh")
        let ids = ["one", "two"].map { app.reply($0).id! }
        await token.arrived.untilRaised()
        await device.server.refuse("team")
        app.hearRefusal()
        await token.release.raise()
        #expect(await app.sendersEnded())
        await device.server.admit("team")
        let gate = await device.server.gate("\(World.general)/messages/")
        await app.directory.load(workspace: "team")
        await gate.arrived.untilRaised()
        await device.server.archive(World.general)
        await app.directory.load(workspace: "team")
        #expect(app.directory.isArchived(World.general))
        await gate.release.raise()
        #expect(await app.sendersEnded())
        let stored = await device.server.storedKeys
        #expect(stored.contains(ids[0]) && !stored.contains(ids[1]))
        #expect(app.everything(World.general).map(\.message.delivery) == [.failed])
    }

    /// "About channel" of a group: an answer of before a refusal, which comes when the workspace is open again.
    @Test(arguments: [200, 404, 503]) func theGroupIsAskedAgainAfterAnOldAnswer(status: Int) async throws {
        let (device, about) = try await groupAbout()
        let directory = device.app.directory
        if status == 404 { await device.server.refuse("team") }
        if status == 503 { await device.server.stub("/channels/\(World.group)", 503, "{}") }
        let gate = await device.server.gate("channels/\(World.group)")
        let reading = Task { await about.load() }
        await gate.arrived.untilRaised()
        directory.workspaceRefused(to: device.app.directory.requestTicket()!, askedAt: SavedOrder.next())
        await device.server.admit("team")
        #expect(await directory.load(workspace: "team"))
        let before = await device.server.lines.count
        await gate.release.raise()
        await reading.value
        let again = await device.server.lines.dropFirst(before).filter { $0.contains("team/channels/\(World.group)") }
        #expect(again.count == 1 && about.participants != nil && !about.loadFailed && !about.isUnavailable)
    }

    /// The same sheet, open from before the refusal: nobody shows until they are read again, and the screen asks for that.
    @Test func thePeopleOfAGroupAreReadAgain() async throws {
        let (device, about) = try await groupAbout()
        await about.load()
        #expect(about.participants != nil && !about.needsRead)
        device.app.directory.workspaceRefused(to: device.app.directory.requestTicket()!, askedAt: SavedOrder.next())
        #expect(about.participants == nil && !about.needsRead)
        #expect(await device.app.directory.load(workspace: "team"))
        #expect(about.participants == nil && about.needsRead && !about.isUnavailable)
        await device.server.stub("/channels/\(World.group)", 503, "{}")
        await about.load()
        #expect(about.participants == nil && about.loadFailed)
        await about.load()
        #expect(about.participants != nil && !about.needsRead && !about.loadFailed)
    }

    private func groupAbout() async throws -> (Device, GroupAbout) {
        let device = await Device.started()
        await device.server.makeGroup()
        await device.app.directory.load(workspace: "team")
        return (device, try #require(GroupAbout(directory: device.app.directory, channelID: World.group)))
    }

    /// The names in a channel whose request ended with its screen: they are owed, and the next visit asks.
    @Test func namesThatWereCancelledAreAskedForAgain() async throws {
        let device = Device()
        await device.open()
        let feed = device.app.feed()
        let path = "/channels/\(World.general)/members"
        await device.server.stub(path, OutboxServer.cancelled, "")
        await feed.beginVisit(unread: nil)
        #expect(await until { await device.server.lines.contains { $0.contains(path) } })
        feed.endVisit()
        await device.server.stub(path, 200, #"{"canInvite":false,"inviteCandidates":[],"members":[{"userId":"\#(World.grace)","name":"Grace","role":"MEMBER","canRemove":false}]}"#)
        await feed.beginVisit(unread: nil)
        #expect(await until { feed.names[World.grace] == "Grace" })
    }

    /// An earlier run left it "sending": it goes only once a list of this run names its channel, whatever the workspace did.
    @Test func whatAnEarlierRunLeftStillWaitsForAList() async throws {
        let (device, app, _) = await world()
        await device.server.refuse("team")
        let id = try #require(app.reply("r", in: World.random).id)
        app.directory.workspaceRefused(to: app.directory.requestTicket()!, askedAt: SavedOrder.next())
        #expect(await until { app.session.outbox?.threadComposers.values.flatMap(\.values).allSatisfy { $0.sender == nil } == true })
        await device.server.admit("team")
        await device.server.list(World.random, false)
        await device.restart()
        #expect(device.app.replies(World.random).map(\.delivery) == [.sending])
        device.app.directory.workspaceRefused(to: device.app.directory.requestTicket()!, askedAt: SavedOrder.next())
        await device.app.directory.load(workspace: "team")
        #expect(await until {
            device.app.session.outbox?.threadComposers.values.flatMap(\.values).allSatisfy { $0.sender == nil } == true
        })
        #expect(!device.app.directory.isRefused && device.app.replies(World.random).map(\.delivery) == [.sending])
        await device.server.list(World.random, true)
        await device.app.directory.load(workspace: "team")
        #expect(await until { await device.server.storedKeys.last == id })
    }

    /// The open list of tasks asks once for the first refusal; those after it say nothing new.
    @Test func aSecondRefusalReadsNoTasksAnew() async throws {
        let (device, app, _) = await world()
        let tasks = try #require(app.directory.tasks)
        await tasks.readList("BE").value
        await device.server.refuse("team")
        for _ in 0..<4 {
            app.directory.workspaceRefused(to: app.directory.requestTicket()!, askedAt: SavedOrder.next())
            // The lists that it has had asked for are through, and with them all that the tasks wanted.
            let count = await device.server.lines.count
            await app.directory.load(workspace: "team")
            #expect(await until { await device.server.lines.count > count })
        }
        #expect(await device.server.lines.count { $0.contains("/BE/tasks") } <= 2)
    }
}

extension Device {
    /// Eight minutes, with room for whatever wakes.
    fileprivate func pass() async {
        for _ in 0..<100 {
            clock.advance(by: .seconds(5))
            try? await Task.sleep(for: .milliseconds(2))
        }
    }
}
