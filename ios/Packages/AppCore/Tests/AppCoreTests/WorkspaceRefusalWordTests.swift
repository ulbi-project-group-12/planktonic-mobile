import Foundation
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
