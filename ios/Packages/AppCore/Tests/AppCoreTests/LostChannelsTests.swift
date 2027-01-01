import Foundation
import Synchronization
import Testing

@testable import AppCore

/// UL-945: a leave whose answer was lost is finished later, and a channel that went without an event leaves
/// the device once the server has said so.
@MainActor
struct LostChannelsTests {
    private let general = World.general
    private let group = World.group

    /// Ada in a group of "team", with one message there that could not be sent.
    private func world() async throws -> Device {
        let device = await Device.started()
        await device.server.makeGroup()
        await load(device)
        try await write("unsent", in: group, on: device)
        return device
    }

    /// Refused, so that only the user sends it again.
    @discardableResult
    private func write(_ text: String, in channel: String, on device: Device) async throws -> String {
        await device.server.fail([.refused], in: channel)
        let id = try #require(device.app.feed(channel).send(text).id)
        try #require(await until { device.app.unsent(channel).first { $0.clientMsgId == id }?.delivery == .failed })
        return id
    }

    private func load(_ device: Device, _ slug: String = "team") async {
        await device.app.directory.load(workspace: slug)
        await idle(device)
    }

    private func idle(_ device: Device) async {
        #expect(await until { !device.app.directory.lostChannels.isAsking })
    }

    private func connect(_ device: Device) async {
        device.app.realtime.apply(.connected)
        await device.app.realtime.connected()
        await idle(device)
    }

    private func remove(_ channel: String, on device: Device) async {
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(channel)"]}]"#)!)
    }

    private func about(_ device: Device) throws -> GroupAbout {
        try #require(GroupAbout(directory: device.app.directory, channelID: group))
    }

    /// The server's word about the leave does not come: "Couldn't leave".
    private func loseLeave(_ how: OutboxServer.Leave = .answerLost, on device: Device) async throws {
        await device.server.leave(how)
        await device.server.failDetail(true)
        let about = try about(device)
        await about.leave(closing: AppNavigation())
        #expect(about.leaveFailed && !about.left)
        await device.server.failDetail(false)
    }

    private func notes(_ device: Device) -> [String] {
        ((try? device.app.storage.files.loadLeaveNotes())?.channels.keys).map(Array.init) ?? []
    }

    private func owed(_ device: Device) -> Set<String> {
        (try? device.app.storage.files.loadLeaveNotes())?.owed ?? []
    }

    private func bodies(_ device: Device, _ channel: String) -> [String] {
        device.files.filter { $0.channelId == channel }.map(\.body)
    }

    private func reads(_ device: Device, _ channel: String) async -> Int {
        await device.server.reads.count { $0 == channel }
    }

    // MARK: the note

    @Test func theNoteIsOnTheDeviceBeforeTheRequestAndOfThisSignIn() async throws {
        let device = try await world()
        let gate = await device.server.gate("/leave")
        let about = try about(device)
        let leave = Task { await about.leave(closing: AppNavigation()) }
        await gate.arrived.untilRaised()
        let note = try #require(try device.app.storage.files.loadLeaveNotes())
        #expect(note.channels == [group: Set(device.files.map(\.clientMsgId))])
        #expect(note.signIn == device.app.tokens.session?.key)
        #expect(note.accountId == World.ada)
        await gate.release.raise()
        await leave.value
        #expect(about.left)
        #expect(notes(device).isEmpty)
        #expect(device.files.isEmpty)
    }

    /// What each end of a leave leaves on the device, and what the next list makes of it.
    @Test(arguments: OutboxServer.Leave.allCases, [false, true])
    func everyEndOfALeave(how: OutboxServer.Leave, unclear: Bool) async throws {
        let device = try await world()
        await device.server.leave(how)
        await device.server.failDetail(unclear)
        let about = try about(device)
        await about.leave(closing: AppNavigation())
        let isOut = how == .accepted || how == .notFound || (how == .answerLost && !unclear)
        #expect(about.left == isOut)
        #expect(bodies(device, group) == (isOut ? [] : ["unsent"]))
        // "In the group" said by a read ends the note; a refusal is no read.
        #expect(notes(device) == (isOut || (how == .neverArrived && !unclear) ? [] : [group]))

        await load(device)
        let stays = how == .neverArrived || how == .refused
        #expect(await until { self.bodies(device, group) == (stays ? ["unsent"] : []) })
        #expect(await until { self.notes(device).isEmpty })
        #expect(await device.server.leaves == 1)
    }

    enum Trigger: CaseIterable { case list, failedList, otherWorkspace, connect, time, restart }

    @Test(arguments: Trigger.allCases, [true, false])
    func aLostLeaveIsFinishedAtTheNextChance(trigger: Trigger, out: Bool) async throws {
        let device = try await world()
        let feed = device.app.feed(group)
        feed.draft = "typed"
        feed.uploads.attach([.bytes("a.txt")])
        #expect(await until { feed.uploads.ready != nil })
        try await loseLeave(out ? .answerLost : .neverArrived, on: device)
        #expect(notes(device) == [group])
        // The pause after the leave's own questions.
        if ![.connect, .restart].contains(trigger) { device.clock.advance(by: LostChannels.firstPause) }
        switch trigger {
        case .list: await load(device)
        case .failedList:
            await device.server.failLists(true)
            await load(device)
        case .otherWorkspace: await load(device, "side")
        case .connect: await connect(device)
        case .time: break
        case .restart: await device.restart()
        }
        #expect(await until { self.notes(device).isEmpty })
        #expect(bodies(device, group) == (out ? [] : ["unsent"]))
        #expect(device.app.unsent(group).map(\.body) == (out ? [] : ["unsent"]))
        if trigger != .otherWorkspace, trigger != .restart {
            #expect(feed.draft == (out ? "" : "typed"))
            #expect(feed.uploads.items.count == (out ? 0 : 1))
        }
        if out {
            let copies = try? FileManager.default.contentsOfDirectory(atPath: device.uploadsRoot.path(percentEncoded: false))
            #expect(copies?.isEmpty ?? true)
        }
        #expect(await device.server.leaves == 1)
    }

    /// The app ends while the leave is out: what was unsent then does not go out by itself, and the server
    /// is asked.
    @Test(arguments: [true, false]) func aRestartDuringALeave(out: Bool) async throws {
        let device = try await world()
        let waiting = try #require(device.app.feed(group).enqueue("waiting"))
        await device.server.leave(out ? .answerLost : .neverArrived)
        let gate = await device.server.gate("/leave")
        let about = try about(device)
        let leave = Task { await about.leave(closing: AppNavigation()) }
        await gate.arrived.untilRaised()
        let posts = await device.server.posts.count
        await device.server.failLists(true)
        await device.server.answerReads((503, "{}"))
        await device.restart()
        await idle(device)
        await gate.release.raise()
        await leave.value
        #expect(device.app.unsent(group).map(\.delivery) == [.failed, .failed])
        #expect(notes(device) == [group])
        await device.server.failLists(false)
        await device.server.answerReads(nil)
        await connect(device)
        #expect(bodies(device, group) == (out ? [] : ["unsent", "waiting"]))
        #expect(notes(device).isEmpty)
        #expect(await device.server.posts.count == posts)
        guard !out else { return }
        #expect(device.app.feed(group).prepareRetry(waiting))
    }

    /// Written after the leave had failed: it goes on as ever.
    @Test func aMessageWrittenAfterTheLeaveIsSentAfterARestart() async throws {
        let device = try await world()
        try await loseLeave(.neverArrived, on: device)
        let new = try #require(device.app.feed(group).enqueue("new"))
        await device.restart()
        #expect(await until { await device.server.rows.map(\.key) == [new] })
        #expect(await until { device.app.unsent(self.group).map(\.delivery) == [.failed] })
    }

    // MARK: which answers count

    enum Listing: CaseIterable { case before, during, intoTheEnd }

    /// A list asked for before the leave ended may be older than the leave.
    @Test(arguments: Listing.allCases) func aListFromBeforeTheNoteDoesNotEndIt(asked: Listing) async throws {
        let device = try await world()
        let list = await device.server.gate("/group-conversations")
        var loading = Task {}
        if asked == .before {
            loading = Task { await device.app.directory.load(workspace: "team") }
            await list.arrived.untilRaised()
        }
        await device.server.leave(.answerLost)
        await device.server.failDetail(true)
        await device.server.answerReads((503, "{}"))
        let post = await device.server.gate("/leave")
        let about = try about(device)
        let leave = Task { await about.leave(closing: AppNavigation()) }
        await post.arrived.untilRaised()
        if asked != .before {
            // The answer is of the moment before the server came to the leave.
            await device.server.open(group)
            loading = Task { await device.app.directory.load(workspace: "team") }
            await list.arrived.untilRaised()
            await device.server.close(group)
        }
        if asked == .during {
            await list.release.raise()
            await loading.value
            #expect(device.app.directory.conversation(for: group) != nil)
            #expect(notes(device) == [group])
            #expect(await reads(device, group) == 0)
        }
        await post.release.raise()
        await leave.value
        #expect(about.leaveFailed)
        if asked != .during {
            await list.release.raise()
            await loading.value
        }
        #expect(notes(device) == [group])
        await device.server.answerReads(nil)
        await connect(device)
        #expect(bodies(device, group).isEmpty)
        #expect(notes(device).isEmpty)
    }

    enum Since: CaseIterable { case nothing, written, typed, listed, live, removedAndBack, leftAgain }

    /// "Not found" counts only for the membership it was asked about.
    @Test(arguments: Since.allCases) func anAnswerOlderThanAChangeDeletesNothing(since: Since) async throws {
        let device = try await world()
        try await loseLeave(on: device)
        let read = await device.server.gate("?limit=1")
        device.clock.advance(by: LostChannels.firstPause)
        await read.arrived.untilRaised()
        try #require(await read.arrived.raised > 0)
        await device.server.open(group)
        switch since {
        case .nothing: break
        case .written: try await write("new", in: group, on: device)
        case .typed: device.app.feed(group).draft = "new"
        case .listed: await device.app.directory.load(workspace: "team")
        case .live:
            await device.server.post("hi", in: group)
            await device.app.realtime.handle(device.server.event(device.server.rows[0]))
        case .removedAndBack:
            await remove(group, on: device)
            await device.app.directory.load(workspace: "team")
            try await write("new", in: group, on: device)
        case .leftAgain:
            await device.server.leave(.neverArrived)
            await device.server.failDetail(true)
            try await about(device).leave(closing: AppNavigation())
        }
        await read.release.raise()
        await idle(device)
        let left: [String] =
            switch since {
            case .nothing: []
            case .written: ["unsent", "new"]
            case .removedAndBack: ["new"]
            default: ["unsent"]
            }
        #expect(bodies(device, group) == left)
        #expect(device.app.unsent(group).map(\.body) == left)
        if since == .typed { #expect(device.app.feed(group).draft == "new") }
        // The reader is in, and the next question says so.
        await connect(device)
        #expect(bodies(device, group) == left)
        #expect(notes(device).isEmpty)
    }

    /// Neither a proxy's answer, one about the account nor a server error is about the channel.
    @Test(arguments: [
        (404, "", false), (404, "workspace.not_found", false), (403, "", false), (403, "auth.email_not_verified", false),
        (429, "", false), (503, "", false), (404, "channel.not_found", true), (403, "channel.read_forbidden", true),
    ])
    func onlyAnAnswerAboutTheChannelProvesTheLoss(status: Int, code: String, proves: Bool) async throws {
        let device = try await world()
        try await write("lost", in: general, on: device)
        try await loseLeave(on: device)
        await device.server.close(general)
        await device.server.answerReads((status, #"{"statusCode":\#(status),"code":"\#(code)","message":"No"}"#))
        await connect(device)
        await load(device)
        #expect(bodies(device, group) == (proves ? [] : ["unsent"]))
        #expect(bodies(device, general) == (proves ? [] : ["lost"]))
        #expect(notes(device) == (proves ? [] : [group]))
    }

    /// Lists are read again with every edit: the questions are not.
    @Test func anUnclearAnswerIsAskedForAgainWithGrowingPauses() async throws {
        let device = try await world()
        try await loseLeave(on: device)
        await device.server.answerReads((503, "{}"))
        // The first of them has just lost the group.
        for _ in 0..<20 { await load(device) }
        #expect(await reads(device, group) == 1)
        for (count, pause) in [10, 20, 40, 80, 160, 320, 600, 600].enumerated() {
            device.clock.advance(by: .seconds(pause - 1))
            for _ in 0..<3 { await load(device) }
            #expect(await reads(device, group) == count + 1)
            device.clock.advance(by: .seconds(1))
            #expect(await until { await self.reads(device, self.group) == count + 2 })
            await idle(device)
        }
        #expect(bodies(device, group) == ["unsent"])
    }

    /// "In the group" from before a second leave says nothing about that one: it is still asked about by itself.
    @Test(arguments: [false, true]) func anOlderYesDoesNotEndTheQuestionsOfANewerLeave(connects: Bool) async throws {
        let device = try await world()
        try await loseLeave(.neverArrived, on: device)
        // A list without the group would ask at once.
        await device.server.failLists(true)
        await device.server.failConversations(true)
        let read = await device.server.gate("?limit=1")
        device.app.realtime.apply(.connected)
        await device.app.realtime.connected()
        await read.arrived.untilRaised()
        try await loseLeave(on: device)
        if connects { device.app.directory.lostChannels.noteConnected() }
        await read.release.raise()
        await idle(device)
        #expect(await reads(device, group) == 1)
        #expect(notes(device) == [group])
        #expect(bodies(device, group) == ["unsent"])
        device.clock.advance(by: LostChannels.firstPause * 2)
        #expect(await until { self.bodies(device, self.group).isEmpty })
        #expect(await reads(device, group) == 2)
    }

    /// The limit is the user's: the other channels wait too, and a connect does not end it.
    @Test func aSendLimitHoldsEveryQuestion() async throws {
        let device = try await world()
        for channel in [general, World.random] {
            try await write("lost", in: channel, on: device)
            await device.server.close(channel)
        }
        await device.server.answerReads((429, #"{"statusCode":429,"message":"No","retryAfterMs":60000}"#))
        await load(device)
        #expect(await device.server.reads == [general])
        await device.server.answerReads(nil)
        device.clock.advance(by: .seconds(59))
        await load(device)
        await connect(device)
        #expect(await device.server.reads == [general])
        device.clock.advance(by: .seconds(1))
        #expect(await until { self.bodies(device, self.general) + self.bodies(device, World.random) == [] })
    }

    /// Without a connection the other channels do not ask either.
    @Test func withoutAConnectionOneQuestionIsEnough() async throws {
        let device = try await world()
        try await write("lost", in: general, on: device)
        try await write("lost", in: World.random, on: device)
        for channel in [general, World.random] { await device.server.close(channel) }
        await device.server.cutOff(general)
        await load(device)
        #expect(await device.server.reads == [general])
        await load(device)
        #expect(bodies(device, World.random).isEmpty)
        #expect(bodies(device, general) == ["lost"])
    }

    // MARK: a channel that went without an event

    enum Lack: CaseIterable { case lost, readable, unclear, failedList, archived }

    @Test(arguments: Lack.allCases) func aChannelMissingFromTheLists(lack: Lack) async throws {
        let device = try await world()
        try await write("lost", in: general, on: device)
        let feed = device.app.feed(general)
        feed.draft = "typed"
        feed.uploads.attach([.bytes("a.txt")])
        #expect(await until { feed.uploads.ready != nil })
        switch lack {
        case .lost: await device.server.close(general)
        case .readable:
            await device.server.close(general)
            await device.server.answerReads((200, #"{"messages":[],"hasMore":false}"#))
        case .unclear:
            await device.server.close(general)
            await device.server.answerReads((503, "{}"))
        case .failedList: await device.server.failLists(true)
        case .archived: await device.server.archive(general)
        }
        await load(device)
        let gone = lack == .lost
        #expect(bodies(device, general) == (gone ? [] : ["lost"]))
        #expect(device.app.unsent(general).map(\.body) == (gone ? [] : ["lost"]))
        #expect(feed.draft == (gone ? "" : "typed"))
        #expect(feed.uploads.items.count == (gone ? 0 : 1))
        #expect(device.app.directory.isRemoved(general) == gone)
        #expect(await reads(device, general) == (lack == .failedList || lack == .archived ? 0 : 1))
        #expect(bodies(device, group) == ["unsent"])
        // It is no storm either way.
        for _ in 0..<5 { await load(device) }
        #expect(await reads(device, general) <= 1)
    }

    /// Something showed the channel while the question was out: nothing goes, but the refusal was heard.
    @Test func aLossOvertakenByAReturnOnlyClosesTheChannel() async throws {
        let device = try await world()
        try await write("kept", in: general, on: device)
        let feed = device.app.feed(general)
        await device.server.close(general)
        let read = await device.server.gate("?limit=1")
        await device.app.directory.load(workspace: "team")
        await read.arrived.untilRaised()
        try #require(await read.arrived.raised > 0)
        await device.server.open(general)
        device.app.directory.noteSeen([general])
        #expect(feed.closings == 0)
        await read.release.raise()
        await idle(device)
        #expect(bodies(device, general) == ["kept"])
        #expect(feed.closings == 1)
    }

    /// Only a draft is there.
    @Test func aDraftGoesWithALostChannel() async throws {
        let device = try await world()
        let feed = device.app.feed(general)
        feed.draft = "typed"
        await device.server.close(general)
        await load(device)
        #expect(feed.draft.isEmpty)
        #expect(device.app.directory.isRemoved(general))
    }

    /// Lost while the app was closed: no list of this run ever had it.
    @Test func aChannelLostWhileTheAppWasClosed() async throws {
        let device = try await world()
        try await write("lost", in: general, on: device)
        await device.server.close(general)
        await device.restart()
        await idle(device)
        #expect(bodies(device, general).isEmpty)
        #expect(bodies(device, group) == ["unsent"])
    }

    @Test func aChannelOfAnotherWorkspaceIsNotLost() async throws {
        let device = try await world()
        for _ in 0..<5 { await load(device, "side") }
        #expect(await reads(device, group) == 1)
        #expect(bodies(device, group) == ["unsent"])
        // Lost since: the lists of its workspace ask at once.
        await load(device)
        await device.server.close(group)
        await load(device)
        #expect(bodies(device, group).isEmpty)
    }

    /// Back after the confirmed loss, and written in: that is another membership.
    @Test func whatIsWrittenAfterAReturnStays() async throws {
        let device = try await world()
        try await write("lost", in: general, on: device)
        await device.server.close(general)
        await load(device)
        await device.server.open(general)
        await load(device)
        try await write("new", in: general, on: device)
        await load(device)
        await device.restart()
        await idle(device)
        #expect(bodies(device, general) == ["new"])
    }

    // MARK: the sign-in

    /// The connect found nobody: the profile asks.
    @Test func aStartWithoutAConnectionAsksOnceTheProfileIsThere() async throws {
        let device = try await world()
        try await loseLeave(on: device)
        await device.restart(online: false)
        #expect(device.app.session.outbox == nil)
        await connect(device)
        #expect(await until { self.bodies(device, self.group).isEmpty })
        #expect(await until { self.notes(device).isEmpty })
    }

    /// The device could not write the kept message at the start, and the server ends the session while a second
    /// leave asks for the group: "yes, in the group" deletes nothing of what waits for its author.
    @Test func aLateYesAfterTheSessionEndDeletesNothing() async throws {
        let device = try await world()
        try await loseLeave(.neverArrived, on: device)
        await device.restart(online: false)
        device.app.storage.faults.withLock { $0.save = true }
        await device.open()
        await idle(device)
        #expect(notes(device) == [group])
        let post = await device.server.gate("/leave")
        let about = try about(device)
        let leave = Task { await about.leave(closing: AppNavigation()) }
        await post.arrived.untilRaised()
        let question = await device.server.gate("/channels/\(group)")
        await post.release.raise()
        await question.arrived.untilRaised()
        try #require(await question.arrived.raised > 0)
        device.app.storage.faults.withLock { $0 = .init() }
        await device.app.forceOut()
        await question.release.raise()
        await leave.value
        #expect(bodies(device, group) == ["unsent"])
        await device.app.signIn("ada")
        #expect(device.app.unsent(group).map(\.body) == ["unsent"])
    }

    /// Nothing unsent is there to tell the two sign-ins apart.
    @Test func aLateAnswerRemovesNothingInTheNextSignIn() async throws {
        let device = await Device.started()
        await device.server.makeGroup()
        await load(device)
        try await loseLeave(on: device)
        let read = await device.server.gate("?limit=1")
        device.clock.advance(by: LostChannels.firstPause)
        await read.arrived.untilRaised()
        try #require(await read.arrived.raised > 0)
        await device.app.forceOut()
        await device.app.signIn("grace")
        let removals = device.app.directory.removalCount
        await read.release.raise()
        await quiet()
        #expect(device.app.directory.removalCount == removals)
        #expect(!device.app.directory.isRemoved(group))
    }

    /// The lists have never loaded: nothing is missing from them.
    @Test func withoutListsNothingIsMissing() async throws {
        let device = try await world()
        try await write("kept", in: general, on: device)
        await device.server.failLists(true)
        await device.restart()
        await idle(device)
        await connect(device)
        #expect(await device.server.reads.isEmpty)
    }

    /// The question could not name the unsent messages, and nothing could be noted.
    @Test func aLeaveBeforeTheProfileIsNotSent() async throws {
        let device = try await world()
        await device.restart(online: false)
        await load(device)
        #expect(device.app.session.outbox == nil)
        let about = try about(device)
        await about.leave(closing: AppNavigation(), told: about.unsent())
        #expect(about.leaveFailed && !about.left)
        #expect(await device.server.leaves == 0)
        await device.app.session.refreshProfile()
        #expect(about.unsent().messages == 1)
        await about.leave(closing: AppNavigation(), told: about.unsent())
        #expect(about.left)
        #expect(device.files.isEmpty)
    }

    enum End: CaseIterable { case signOut, ended, endedDuringLeave, endedDuringQuestion }

    /// The next person neither has the note nor acts on it, also if the device kept its file.
    @Test(arguments: End.allCases, [false, true])
    func anotherPersonHasNoNote(end: End, fileStays: Bool) async throws {
        let device = try await world()
        var gate: (arrived: Flag, release: Flag)?
        var leave = Task {}
        if end == .endedDuringLeave {
            await device.server.leave(.answerLost)
            gate = await device.server.gate("/leave")
            let about = try about(device)
            leave = Task { await about.leave(closing: AppNavigation()) }
            await gate?.arrived.untilRaised()
        } else {
            try await loseLeave(on: device)
        }
        if end == .endedDuringQuestion {
            gate = await device.server.gate("?limit=1")
            device.clock.advance(by: LostChannels.firstPause)
            await gate?.arrived.untilRaised()
        }
        #expect(notes(device) == [group])
        device.app.storage.faults.withLock { $0.wipe = fileStays }
        if end == .signOut { await device.app.signOut() } else { await device.app.forceOut() }
        #expect(notes(device) == (fileStays ? [group] : []))
        let files = device.files.map(\.body)
        #expect(files == (end == .signOut ? [] : ["unsent"]))
        let asked = await reads(device, group)

        await device.app.signIn("grace")
        await load(device)
        #expect(device.app.session.outbox?.notes.channels.isEmpty == true)
        #expect(notes(device).isEmpty)
        await gate?.release.raise()
        await leave.value
        await connect(device)
        #expect(notes(device).isEmpty)
        #expect(await reads(device, group) == asked)
        #expect(device.files.map(\.body) == files)

        // Back with their author, who is out of the group.
        await device.app.forceOut()
        await device.app.signIn("ada")
        await load(device)
        #expect(await until { device.files.isEmpty })
    }

    // MARK: the disk

    /// The device can neither mark nor delete, nor change the record. The note is there from before, so nothing
    /// goes out once the access is back.
    @Test(arguments: [false, true]) func whatCouldNotBeDeletedIsNeverSent(byEvent: Bool) async throws {
        let device = try await world()
        _ = try #require(device.app.feed(group).enqueue("waiting"))
        device.app.storage.faults.withLock { ($0.delete, $0.revoke, $0.save) = (true, true, true) }
        if byEvent {
            await remove(group, on: device)
        } else {
            let about = try about(device)
            await about.leave(closing: AppNavigation())
            #expect(about.left)
        }
        #expect(device.app.unsent(group).isEmpty)
        #expect(bodies(device, group) == ["unsent", "waiting"])
        let kept = Set(device.files.map(\.clientMsgId))
        #expect(notes(device).isEmpty)
        #expect(owed(device) == kept)

        // Back in: no "readable" ends what is confirmed.
        await device.server.open(group)
        await load(device)
        await connect(device)
        #expect(owed(device) == kept)
        let posts = await device.server.posts.count
        await device.restart()
        #expect(device.files.isEmpty)
        #expect(owed(device).isEmpty)
        #expect(device.app.unsent(group).isEmpty)
        await device.settle()
        #expect(await device.server.posts.count == posts)
    }

    /// Two memberships in a row whose messages the device kept: the note names both.
    @Test func aSecondRemovalForgetsNothingOfTheFirst() async throws {
        let device = try await world()
        for text in ["first", "second"] {
            device.app.storage.faults.withLock { ($0.delete, $0.revoke) = (true, true) }
            _ = try #require(device.app.feed(group).enqueue(text))
            device.app.storage.faults.withLock { $0.save = true }
            await device.server.close(group)
            await remove(group, on: device)
            await device.server.open(group)
            device.app.storage.faults.withLock { $0.save = false }
            await device.app.directory.load(workspace: "team")
        }
        let posts = await device.server.posts.count
        await device.restart()
        await device.settle()
        await idle(device)
        #expect(await device.server.posts.count == posts)
    }

    /// The disk works again: the deletion is made good without the server's word, which came long ago.
    @Test func aRefusedDeletionIsTriedAgain() async throws {
        let device = try await world()
        device.app.storage.faults.withLock { ($0.delete, $0.revoke) = (true, true) }
        try await about(device).leave(closing: AppNavigation())
        #expect(owed(device).count == 1)
        await device.server.open(group)
        await load(device)
        try await write("new", in: group, on: device)
        device.app.storage.faults.withLock { $0 = .init() }
        await load(device)
        #expect(bodies(device, group) == ["new"])
        #expect(owed(device).isEmpty)
    }

    /// The note cannot be written: the leave goes out all the same, and the note follows.
    @Test func aNoteTheDeviceRefusedIsWrittenLater() async throws {
        let device = try await world()
        device.app.storage.faults.withLock { $0.notes = true }
        try await loseLeave(on: device)
        #expect(notes(device).isEmpty)
        device.app.storage.faults.withLock { $0.notes = false }
        await device.server.answerReads((503, "{}"))
        await connect(device)
        #expect(notes(device) == [group])
        await device.server.answerReads(nil)
        await connect(device)
        #expect(bodies(device, group).isEmpty)
    }

    // MARK: what survives a restart (review of #93)

    private func lock(_ name: String, _ locked: Bool = true, on device: Device) throws {
        let path = device.directory.appending(path: name).path(percentEncoded: false)
        try FileManager.default.setAttributes([.posixPermissions: locked ? 0 : 0o600], ofItemAtPath: path)
    }

    private func breakNotes(_ how: BrokenNotes, on device: Device) throws {
        if how == .locked { return try lock("leaves.notes", on: device) }
        try Data("{".utf8).write(to: device.directory.appending(path: "leaves.notes"))
    }

    enum Stop: CaseIterable { case afterTheNote, afterTheMark, diskRefuses }

    /// A confirmed loss is finished by the next start, whatever the server says by then; what was written after
    /// the return stays.
    @Test(arguments: Stop.allCases) func aConfirmedLossIsFinishedByTheNextStart(stop: Stop) async throws {
        let device = try await world()
        _ = try #require(device.app.feed(group).enqueue("waiting"))
        switch stop {
        // What is told of it comes first (UL-1105).
        case .afterTheNote: device.app.life.end(after: 2)
        case .afterTheMark: device.app.life.end(after: 3)
        case .diskRefuses: device.app.storage.faults.withLock { ($0.delete, $0.revoke) = (true, true) }
        }
        await remove(group, on: device)
        #expect(owed(device).count == 2)
        if stop == .diskRefuses { try await write("new", in: group, on: device) }
        let posts = await device.server.posts.count
        await device.restart()
        await device.settle()
        let left = stop == .diskRefuses ? ["new"] : []
        #expect(bodies(device, group) == left)
        #expect(device.app.unsent(group).map(\.body) == left)
        #expect(owed(device).isEmpty)
        #expect(await device.server.posts.count == posts)
    }

    /// Also over the end of the session, whose person or another signs in next.
    @Test(arguments: ["ada", "grace"]) func aConfirmedLossOutlivesTheSignIn(next: String) async throws {
        let device = try await world()
        device.app.storage.faults.withLock { ($0.delete, $0.revoke) = (true, true) }
        await remove(group, on: device)
        await device.app.forceOut()
        #expect(owed(device).count == 1)
        await device.app.signIn(next)
        await load(device)
        #expect(device.app.unsent(group).isEmpty)
        #expect(owed(device).count == 1)
        #expect(device.app.session.outbox?.notes.channels.isEmpty == true)
        device.app.storage.faults.withLock { $0 = .init() }
        await connect(device)
        #expect(device.files.isEmpty)
        #expect(owed(device).isEmpty)
    }

    /// A noted message whose record cannot be read at the start: a readable channel does not end its note, and
    /// a lost one takes it along.
    @Test(arguments: [false, true]) func aNotedMessageThatCannotBeRead(out: Bool) async throws {
        let device = try await world()
        let waiting = try #require(device.app.feed(group).enqueue("waiting"))
        try await loseLeave(out ? .answerLost : .neverArrived, on: device)
        let posts = await device.server.posts.count
        try lock(waiting + ".json", on: device)
        await device.restart()
        await idle(device)
        #expect(await until { self.notes(device) == (out ? [] : [self.group]) })
        if out {
            #expect(!FileManager.default.fileExists(atPath: device.directory.appending(path: waiting + ".json").path(percentEncoded: false)))
        } else {
            #expect(try device.app.storage.files.loadLeaveNotes()?.channels[group] == [waiting])
            try lock(waiting + ".json", false, on: device)
        }
        await device.server.open(group)
        await device.restart()
        await device.settle()
        await idle(device)
        #expect(bodies(device, group) == (out ? [] : ["unsent", "waiting"]))
        #expect(device.app.unsent(group).allSatisfy { $0.delivery == .failed })
        #expect(notes(device).isEmpty)
        #expect(await device.server.posts.count == posts)
    }

    /// Written since that start, it is known: its note ends as ever.
    @Test func aNewMessageAfterAStartWithAnUnreadableRecord() async throws {
        let device = try await world()
        try lock(device.files[0].clientMsgId + ".json", on: device)
        await device.restart()
        try await write("new", in: group, on: device)
        try await loseLeave(.neverArrived, on: device)
        #expect(notes(device) == [group])
        await connect(device)
        #expect(notes(device).isEmpty)
    }

    enum BrokenNotes: CaseIterable { case damaged, locked }

    /// Notes that cannot be read may name anything: nothing goes out by itself. They end with the first list,
    /// and Retry works before.
    @Test(arguments: BrokenNotes.allCases) func notesThatCannotBeRead(how: BrokenNotes) async throws {
        let device = try await world()
        try await loseLeave(.neverArrived, on: device)
        let elsewhere = try #require(device.app.feed(general).enqueue("elsewhere"))
        let posts = await device.server.posts.count
        try breakNotes(how, on: device)
        await device.restart(online: false)
        await device.app.session.refreshProfile()
        #expect(device.app.unsent(general).map(\.delivery) == [.failed])
        #expect(device.app.session.outbox?.prepareRetry(elsewhere, in: general) == true)
        _ = device.app.session.outbox?.startSending(in: general)
        #expect(await until { await device.server.rows.map(\.key) == [elsewhere] })
        #expect(await device.server.posts.count == posts + 1)
        await load(device)
        #expect(!FileManager.default.fileExists(atPath: device.directory.appending(path: "leaves.notes").path(percentEncoded: false)))
        // From here on a message goes out after a restart as ever.
        let new = try #require(device.app.feed(general).enqueue("new"))
        await device.restart()
        #expect(await until { await device.server.rows.map(\.key) == [elsewhere, new] })
        #expect(device.app.unsent(group).map(\.delivery) == [.failed])
    }

    enum Hold: CaseIterable { case record, write }

    /// They are not given up while something they may name could still go out by itself.
    @Test(arguments: Hold.allCases) func unreadableNotesStayWhileAMessageIsNotHeld(hold: Hold) async throws {
        let device = try await world()
        let waiting = try #require(device.app.feed(group).enqueue("waiting"))
        try await loseLeave(.neverArrived, on: device)
        let posts = await device.server.posts.count
        try breakNotes(.damaged, on: device)
        if hold == .record { try lock(waiting + ".json", on: device) }
        await device.restart(online: false)
        if hold == .write { device.app.storage.faults.withLock { $0.save = true } }
        await device.open()
        await load(device)
        // Not for a new note either.
        try await loseLeave(.neverArrived, on: device)
        #expect(throws: (any Error).self) { try device.app.storage.files.loadLeaveNotes() }
        if hold == .record { try lock(waiting + ".json", false, on: device) }
        for _ in 0..<2 {
            await device.restart()
            await device.settle()
            await idle(device)
            #expect(device.app.unsent(group).map(\.delivery) == [.failed, .failed])
        }
        #expect(notes(device).isEmpty)
        #expect(await device.server.posts.count == posts)
    }

    /// Neither the records nor the notes could be read at the start. With the removal the notes can be, and what
    /// they name goes with the channel, unseen until then; what they name of another channel stays (UL-988: the chaos
    /// test took it for lost).
    @Test func aRemovalTakesWhatOnlyTheNotesOnTheDeviceName() async throws {
        let device = try await world()
        let waiting = try #require(device.app.feed(group).enqueue("waiting"))
        try await loseLeave(.neverArrived, on: device)
        let other = try #require(device.app.feed(general).enqueue("other"))
        device.app.session.outbox?.leaveBegan(general)
        try lock("leaves.notes", on: device)
        device.startFaults.hide = true
        await device.restart(online: false)
        await device.app.session.refreshProfile()
        #expect(device.app.session.outbox?.notes.isUnreadable == true)
        #expect(device.app.unsent(group).isEmpty)
        try lock("leaves.notes", false, on: device)
        await remove(group, on: device)
        #expect(!device.files.contains { $0.clientMsgId == waiting })
        #expect(device.files.contains { $0.clientMsgId == other })
        #expect(notes(device) == [general])
        // Told without their texts (UL-1105).
        #expect(device.app.session.outbox?.lost.shown.map(\.isUnread) == [true, true])
    }

    /// Readable again in the same run: their channel is asked about, what they owe goes, and what the author
    /// has retried since stays theirs.
    @Test func notesThatCanBeReadAgain() async throws {
        let device = try await world()
        try await write("retried", in: general, on: device)
        device.app.storage.faults.withLock { ($0.delete, $0.revoke) = (true, true) }
        try await write("owed", in: general, on: device)
        await remove(general, on: device)
        try await loseLeave(on: device)
        #expect(owed(device).count == 2)
        device.forgetTold()
        try lock("leaves.notes", on: device)
        await device.restart(online: false)
        await device.app.session.refreshProfile()
        #expect(device.app.unsent(general).map(\.body) == ["retried", "owed"])
        let retried = device.app.unsent(general)[0].clientMsgId
        #expect(device.app.session.outbox?.prepareRetry(retried, in: general) == true)
        try lock("leaves.notes", false, on: device)
        await connect(device)
        #expect(device.app.unsent(general).map(\.body) == ["retried"])
        #expect(bodies(device, general) == ["retried"])
        #expect(await until { self.bodies(device, self.group).isEmpty })
        #expect(owed(device).isEmpty)
    }

    /// The first reading of the notes is that of the records.
    private final class FlakyNotes: OutboxStorage {
        let inner: OutboxFiles
        let failing: ClosedRange<Int>
        let deletes: Bool
        let marks: Bool
        let readings = Mutex(0)
        init(_ inner: OutboxFiles, failing: ClosedRange<Int>, deletes: Bool = true, marks: Bool = true) {
            (self.inner, self.failing, self.deletes, self.marks) = (inner, failing, deletes, marks)
        }
        func scan() -> (records: [StoredMessage], complete: Bool) { inner.scan() }
        func save(_ message: StoredMessage) throws { try inner.save(message) }
        func delete(_ clientMsgId: String) throws {
            guard deletes else { throw CocoaError(.fileWriteUnknown) }
            try inner.delete(clientMsgId)
        }
        func loadRevoked() throws -> RevokedMessages? { try inner.loadRevoked() }
        func saveRevoked(_ revoked: RevokedMessages) throws {
            guard marks else { throw CocoaError(.fileWriteUnknown) }
            try inner.saveRevoked(revoked)
        }
        func loadLeaveNotes() throws -> StoredLeaveNotes? {
            guard !failing.contains(readings.withLock({ $0 += 1; return $0 })) else { throw CocoaError(.fileReadUnknown) }
            return try inner.loadLeaveNotes()
        }
        func saveLeaveNotes(_ notes: StoredLeaveNotes?) throws { try inner.saveLeaveNotes(notes) }
        func tidy() throws { try inner.tidy() }
    }

    /// The app ended before the first deletion, and the next start can neither delete nor mark: the notes, not
    /// readable any more, stay. A mark does as well as they do.
    @Test(arguments: [false, true]) func whatOnlyTheNotesSayMustGoKeepsThem(marks: Bool) async throws {
        let device = try await world()
        let waiting = try #require(device.app.feed(group).enqueue("waiting"))
        let key = try #require(device.app.tokens.session?.key)
        device.app.life.end(after: 2)
        await remove(group, on: device)
        #expect(owed(device).contains(waiting))
        device.forgetTold()
        let posts = await device.server.posts.count
        let files = OutboxFiles(directory: device.directory)
        let flaky = FlakyNotes(files, failing: 2...4, deletes: false, marks: marks)
        let outbox = Outbox(client: device.app.client, accountID: World.ada, signIn: key, storage: flaky, clock: ManualClock())
        #expect(outbox.messages(in: group).isEmpty)
        outbox.retryNotes()
        #expect(flaky.readings.withLock { $0 } == 3)
        #expect(owed(device).contains(waiting) == !marks)
        await device.restart()
        await device.settle()
        #expect(device.app.unsent(group).isEmpty)
        #expect(device.files.isEmpty)
        #expect(await device.server.posts.count == posts)
    }

    /// The notes cannot be read when the records are, and can a moment later.
    @Test func whatIsOwedIsNeitherShownNorSentAtAStart() async throws {
        let device = try await world()
        let waiting = try #require(device.app.feed(group).enqueue("waiting"))
        let key = try #require(device.app.tokens.session?.key)
        device.app.life.end()
        let files = OutboxFiles(directory: device.directory)
        try files.saveLeaveNotes(StoredLeaveNotes(signIn: key, accountId: World.ada, channels: [:], owed: [waiting]))
        let outbox = Outbox(client: device.app.client, accountID: World.ada, signIn: key, storage: FlakyNotes(files, failing: 1...1), clock: ManualClock())
        #expect(outbox.messages(in: group).map(\.body) == ["unsent"])
        #expect(files.load().map(\.body) == ["unsent"])
    }

    /// A file of before `owed`.
    @Test func earlierNotesCanBeRead() throws {
        let file = Data(#"{"signIn":"s","accountId":"a","channels":{"c":["m"]}}"#.utf8)
        let notes = try JSONDecoder().decode(StoredLeaveNotes.self, from: file)
        #expect(notes == StoredLeaveNotes(signIn: "s", accountId: "a", channels: ["c": ["m"]]))
    }

    /// No workspace is chosen or listed yet: a noted channel is asked about, another is not.
    @Test func withoutAWorkspaceOnlyNotedChannelsAreAskedAbout() async throws {
        let device = try await world()
        try await write("kept", in: general, on: device)
        try await loseLeave(on: device)
        await device.restart(online: false)
        await device.app.session.refreshProfile()
        #expect(device.app.directory.workspaceSlug == nil)
        #expect(device.app.directory.possiblyLost == [group])
    }

    /// Longer than a day too.
    @Test func nobodyAsksBeforeTheServersTime() async throws {
        let device = try await world()
        try await write("lost", in: general, on: device)
        await device.server.close(general)
        await device.server.limit(body: "", header: "200000")
        await device.server.answerReads((429, #"{"statusCode":429,"message":"No"}"#))
        await load(device)
        #expect(await reads(device, general) == 1)
        await device.server.answerReads(nil)
        device.clock.advance(by: .seconds(199_999))
        await connect(device)
        #expect(await reads(device, general) == 1)
        device.clock.advance(by: .seconds(1))
        #expect(await until { self.bodies(device, self.general).isEmpty })
    }

    enum Entry: CaseIterable { case post, directList, channelList }

    /// An answer that lets the reader in, while an older "not found" is on its way. What comes after it fails or
    /// is still out, so nothing but that answer tells.
    @Test(arguments: Entry.allCases) func anyAnswerThatLetsTheReaderInCounts(entry: Entry) async throws {
        let device = try await world()
        let channel = entry == .channelList ? general : World.direct
        await device.server.makeDirect()
        await load(device)
        try await write("kept", in: channel, on: device)
        device.app.feed(channel).draft = "typed"
        await device.server.close(channel)
        let read = await device.server.gate("?limit=1")
        let first = Task { await device.app.directory.load(workspace: "team") }
        await read.arrived.untilRaised()
        try #require(await read.arrived.raised > 0)
        await first.value
        await device.server.open(channel)
        let before = device.app.directory.membership(of: channel)
        // The part of the lists that would tell as well does not come.
        var rest: (arrived: Flag, release: Flag)?
        var act = Task {}
        switch entry {
        case .post:
            await device.server.failLists(true)
            await device.server.failConversations(true)
            let model = try #require(
                NewConversation(
                    directory: device.app.directory, currentSlug: { "team" }, currentUserID: { World.ada },
                    clock: device.clock))
            await model.load()
            model.toggle(World.grace)
            try #require(model.canSubmit)
            rest = await device.server.gate("/projects")
            act = Task { _ = await model.submit(opening: AppNavigation()) }
        case .directList, .channelList:
            rest = await device.server.gate(entry == .directList ? "/projects" : "/direct-messages")
            act = Task { await device.app.directory.load(workspace: "team") }
        }
        await rest?.arrived.untilRaised()
        #expect(await until { device.app.directory.membership(of: channel) != before })
        await device.server.answerReads((503, "{}"))
        await read.release.raise()
        await idle(device)
        #expect(bodies(device, channel) == ["kept"])
        #expect(device.app.feed(channel).draft == "typed")
        await rest?.release.raise()
        await act.value
        #expect(bodies(device, channel) == ["kept"])
    }

    enum Sign: String, CaseIterable {
        case direct = "direct-messages:changed", changed = "channel:changed", updated = "channel:updated"
        case project = "project:added", invitation, uploadLink
    }

    /// The other signs of a return, while an older "not found" is on its way and the lists fail. One that came
    /// with the loss itself costs a pause, and then the channel goes.
    @Test(arguments: Sign.allCases, [true, false]) func aSignMakesTheQuestionAskAgain(sign: Sign, isBack: Bool) async throws {
        let device = try await world()
        try await write("kept", in: general, on: device)
        let feed = device.app.feed(general)
        if sign == .uploadLink {
            // Then a retry asks for a new link.
            await device.uploadNetwork.answer { put, _ in put == 1 ? 500 : 200 }
            feed.uploads.attach([.bytes("a.txt")])
            #expect(await until { feed.uploads.items.first?.state.failure != nil })
        }
        await device.server.close(general)
        let read = await device.server.gate("?limit=1")
        await device.app.directory.load(workspace: "team")
        await read.arrived.untilRaised()
        try #require(await read.arrived.raised > 0)
        if isBack { await device.server.open(general) }
        await device.server.failLists(true)
        await device.server.failConversations(true)
        switch sign {
        case .direct, .changed, .updated, .project:
            let about = sign == .project ? #""projectKey":"BE""# : #""channelId":"\#(general)""#
            await device.app.realtime.handle(
                SocketEvent(payload: #"["\#(sign.rawValue)",{"workspaceSlug":"team",\#(about)}]"#)!)
        case .invitation:
            let defaults = InMemoryDefaults()
            _ = await WorkspaceStore(client: device.app.api, defaults: defaults).accept(PendingInvite(token: "t"))
        case .uploadLink:
            let before = device.app.directory.membership(of: general)
            feed.uploads.retry(try #require(feed.uploads.items.first).id)
            // A lost channel gives no link, so that is no sign.
            if isBack {
                #expect(await until { device.app.directory.membership(of: general) != before })
            } else {
                #expect(await until { feed.uploads.items.first?.state.failure != nil })
                #expect(device.app.directory.membership(of: general) == before)
            }
        }
        await read.release.raise()
        #expect(await until { !device.app.directory.lostChannels.isAsking })
        let isSign = isBack || sign != .uploadLink
        #expect(bodies(device, general) == (isSign ? ["kept"] : []))
        guard isSign else { return }
        device.clock.advance(by: LostChannels.firstPause)
        #expect(await until { await self.reads(device, self.general) == 2 })
        await idle(device)
        #expect(bodies(device, general) == (isBack ? ["kept"] : []))
    }

    /// Kept for 30 days, and no list to ask by: `LostChannels` asks about it too, so with the same pauses, and
    /// the same comparison of the membership.
    @Test(arguments: [false, true]) func aMessageKeptForThirtyDaysIsAskedAboutWithoutLists(isBack: Bool) async throws {
        let device = try await world()
        try await write("old", in: general, on: device)
        for var record in device.files where record.channelId == general {
            record.keptSince = .now.addingTimeInterval(-Outbox.keptFor - 60)
            try device.app.storage.save(record)
        }
        await device.server.close(general)
        await device.server.answerReads((429, #"{"statusCode":429,"message":"No"}"#))
        await device.server.limit(body: "", header: "60")
        await device.restart(online: false)
        await device.app.session.refreshProfile()
        await idle(device)
        #expect(await device.server.reads == [general])
        await device.server.answerReads(nil)
        device.clock.advance(by: .seconds(59))
        await device.app.session.refreshProfile()
        await idle(device)
        #expect(await device.server.reads == [general])
        // Nobody has to come back for the rest.
        let read = await device.server.gate("?limit=1")
        device.clock.advance(by: .seconds(1))
        await read.arrived.untilRaised()
        try #require(await read.arrived.raised > 0)
        await device.server.open(general)
        if isBack { device.app.directory.noteSeen([general]) }
        await read.release.raise()
        await idle(device)
        #expect(bodies(device, general) == (isBack ? ["old"] : []))
        #expect(bodies(device, group) == ["unsent"])
    }

    /// The question went out before the reader pressed "Leave" once more, and is answered while that is out.
    @Test(arguments: [true, false]) func aLostAnswerDuringALeaveWaitsForItsEnd(works: Bool) async throws {
        let device = try await world()
        try await loseLeave(.neverArrived, on: device)
        await device.server.close(group)
        let feed = device.app.feed(group)
        let read = await device.server.gate("?limit=1")
        device.clock.advance(by: LostChannels.firstPause)
        await read.arrived.untilRaised()
        try #require(await read.arrived.raised > 0)
        await device.server.leave(works ? .accepted : .refused)
        let post = await device.server.gate("/leave")
        let about = try about(device)
        let leave = Task { await about.leave(closing: AppNavigation()) }
        await post.arrived.untilRaised()
        await read.release.raise()
        await idle(device)
        #expect(feed.closings == 0)
        await post.release.raise()
        await leave.value
        #expect(about.left == works && feed.closings == (works ? 0 : 1))
    }

    /// The answer that the channel is lost comes while lists that still name it are on their way: they bring no name back.
    /// Lists that are asked for later do.
    @Test func anOlderListBringsNoLostChannelBack() async throws {
        let device = try await world()
        try await loseLeave(.neverArrived, on: device)
        let directory = device.app.directory
        let list = await device.server.gate("/group-conversations")
        let loading = Task { await load(device) }
        await list.arrived.untilRaised()
        await device.server.close(group)
        #expect(await directory.askWhetherLost(group) == .settled)
        await device.server.failLists(true)
        await device.server.failConversations(true)
        await list.release.raise()
        await loading.value
        await quiet()
        #expect(directory.conversation(for: group) != nil, "the older list named it")
        #expect(directory.title(for: group) == nil && !directory.reaches(group) && directory.isClosed(group))
        await device.server.failLists(false)
        await device.server.failConversations(false)
        await device.server.open(group)
        await load(device)
        #expect(directory.title(for: group) != nil && directory.reaches(group) && !directory.isClosed(group))
    }

    // MARK: two windows

    /// While one window's leave is out, the server may not have come to it: the other's end settles nothing.
    @Test func theLeaveOfAnotherWindowKeepsTheNote() async throws {
        let device = try await world()
        let gate = await device.server.gate("/leave")
        let (first, second) = (try about(device), try about(device))
        let leave = Task { await first.leave(closing: AppNavigation()) }
        await gate.arrived.untilRaised()
        // The first is answered when the test says so; the server has not taken it yet.
        await device.server.open(group)
        await device.server.leave(.neverArrived)
        await second.leave(closing: AppNavigation())
        #expect(second.leaveFailed)
        #expect(notes(device) == [group])
        await load(device)
        await connect(device)
        #expect(notes(device) == [group])
        #expect(await reads(device, group) == 0)
        await device.server.close(group)
        await gate.release.raise()
        await leave.value
        #expect(first.left)
        #expect(notes(device).isEmpty)
        #expect(bodies(device, group).isEmpty)
    }
}
