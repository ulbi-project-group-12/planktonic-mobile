import Foundation
import Testing

@testable import AppCore

/// UL-1084: once a removal is done, what the user writes in the channel is newer than that loss. A later "not found"
/// says nothing new about it, so it takes none of it, until a list or a read has had the channel again.
@MainActor
struct LateCheckTests {
    private let group = World.group
    private static let lost = (404, #"{"statusCode":404,"code":"channel.not_found","message":"No"}"#)
    private static let forbidden = (403, #"{"statusCode":403,"code":"channel.read_forbidden","message":"No"}"#)

    enum Kind: CaseIterable { case message, reply, draft, file }

    /// Ada in a group of "team", which has just removed her: `channel:removed` has been handled.
    private func removed() async -> Device {
        let device = await Device.started()
        await device.server.makeGroup()
        await load(device)
        await device.server.close(group)
        await remove(device)
        return device
    }

    private func remove(_ device: Device) async {
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(group)"]}]"#)!)
    }

    private func load(_ device: Device, _ slug: String = "team") async {
        await device.app.directory.load(workspace: slug)
        await idle(device)
    }

    private func idle(_ device: Device) async {
        #expect(await until { !device.app.directory.lostChannels.isAsking })
    }

    /// Another workspace and back: the composer of the group is open until its lists have come. [writes] are made then.
    private func switchAndBack(_ device: Device, _ writes: @MainActor () async throws -> Void) async throws {
        await load(device, "side")
        let lists = await device.server.gate("team/projects")
        let loading = Task { await device.app.directory.load(workspace: "team") }
        await lists.arrived.untilRaised()
        try await writes()
        await lists.release.raise()
        await loading.value
        await idle(device)
    }

    /// All at once, before the server's word about the message closes the composer, then until nothing is on its way.
    private func write(_ kinds: [Kind] = Kind.allCases, on device: Device) async throws {
        let feed = device.app.feed(group)
        for kind in kinds {
            switch kind {
            case .message: _ = try #require(feed.send("later").id)
            case .reply: _ = try #require(device.app.reply("later", in: group).id)
            case .draft: feed.draft = "later"
            case .file: feed.uploads.attach([.bytes("later.txt")])
            }
        }
        try #require(await until { !device.app.isSending(in: group) && uploaded(feed) })
    }

    private func uploaded(_ feed: MessageFeed) -> Bool {
        feed.uploads.items.allSatisfy { $0.state.isReady || $0.state.failure != nil }
    }

    /// What is there of each kind.
    private func written(_ device: Device) -> [Kind] {
        let feed = device.app.feed(group)
        return Kind.allCases.filter { kind in
            switch kind {
            case .message: device.app.unsent(group).map(\.body) == ["later"]
            case .reply: device.app.replies(group).map(\.body) == ["later"]
            case .draft: feed.draft == "later"
            case .file: feed.uploads.items.count == 1
            }
        }
    }

    private func bodies(_ device: Device) -> [String] {
        device.files.filter { $0.channelId == group }.map(\.body) + device.drafts
    }

    /// The next load asks about whatever there is to ask about.
    private func check(_ device: Device) async {
        device.clock.advance(by: .seconds(601))
        await load(device)
    }

    private func leave(_ device: Device) throws -> ChannelLeave {
        let ticket = try #require(device.app.directory.requestTicket())
        return ChannelLeave(directory: device.app.directory, ticket: ticket, channelID: group)
    }

    // MARK: the order in which it was lost

    /// No second refusal is needed: the lists lack the channel, and a message is there.
    @Test(arguments: [404, 403]) func whatIsWrittenAfterARemovalAndASwitchOutlivesTheChecks(status: Int) async throws {
        let device = await removed()
        await device.server.answerReads(status == 404 ? Self.lost : Self.forbidden)
        try await switchAndBack(device) {
            try await write(on: device)
            #expect(written(device) == Kind.allCases)
        }
        let directory = device.app.directory
        for round in 1...2 {
            // It is asked about, and that is no flood.
            for _ in 0..<3 { await load(device) }
            #expect(await device.server.reads.count == round)
            #expect(written(device) == Kind.allCases)
            #expect(directory.isClosed(group) && directory.hidesName(group))
            #expect(directory.composerBlock(for: device.app.feed(group)) == .unavailable)
            // Refused once more.
            directory.noteRefused(group, askedAt: SavedOrder.next())
            device.clock.advance(by: .seconds(601))
        }
        // Only the next start knows nothing of the removal: it asks anew.
        device.app.session.outbox?.saveDrafts()
        #expect(bodies(device) == ["later", "later", "later"])
        await device.restart()
        await idle(device)
        #expect(bodies(device).isEmpty)
    }

    /// The channel is asked about for the note of a leave that the removal overtook, whatever is there.
    @Test(arguments: Kind.allCases, [404, 403])
    func eachKindOutlivesTheCheckOfANotedLeave(kind: Kind, status: Int) async throws {
        let device = await Device.started()
        await device.server.makeGroup()
        await load(device)
        await device.server.leave(.neverArrived)
        await device.server.failDetail(true)
        let post = await device.server.gate("/leave")
        let leave = try leave(device)
        let leaving = Task { await leave.leave(closing: AppNavigation()) }
        await post.arrived.untilRaised()
        await device.server.close(group)
        await remove(device)
        await post.release.raise()
        await leaving.value
        #expect(leave.leaveFailed)
        #expect(device.app.session.outbox?.notes.channels == [group])

        // Nobody asks yet: the time stands still, and the question waits its first 10 seconds.
        try await switchAndBack(device) { try await write([kind], on: device) }
        #expect(written(device) == [kind])
        #expect(await device.server.reads.isEmpty)
        await device.server.answerReads(status == 404 ? Self.lost : Self.forbidden)
        await check(device)
        #expect(written(device) == [kind])
        #expect(device.app.session.outbox?.notes.channels == [])
        #expect(device.app.directory.isClosed(group))
    }

    // MARK: a leave

    enum Ending: CaseIterable { case notFound, answerLost, unclear, confirmed }

    /// Over the check, or before it: only a 204 takes what is newer than the removal.
    @Test(arguments: Ending.allCases, [false, true])
    func onlyAConfirmedLeaveTakesIt(ending: Ending, checked: Bool) async throws {
        let device = await removed()
        if !checked { await device.server.answerReads((503, "{}")) }
        try await switchAndBack(device) { try await write(on: device) }
        await device.server.leave(ending == .confirmed ? .accepted : ending == .notFound ? .notFound : .answerLost)
        await device.server.failDetail(ending == .unclear)
        let leave = try leave(device)
        await leave.leave(closing: AppNavigation())
        await idle(device)
        #expect(leave.left == (ending != .unclear))
        #expect(device.app.directory.isClosed(group))
        await device.server.answerReads(nil)
        await check(device)
        #expect(written(device) == (ending == .confirmed ? [] : Kind.allCases))
        #expect(device.app.session.outbox?.notes.channels == [])
    }

    /// Only a draft is there, so nothing else has been refused: the leave's own "not found" closes the channel.
    @Test func aLeaveThatFoundTheRemovalClosesTheChannel() async throws {
        let device = await removed()
        try await switchAndBack(device) { try await write([.draft], on: device) }
        #expect(!device.app.directory.isClosed(group))
        await device.server.leave(.notFound)
        let leave = try leave(device)
        await leave.leave(closing: AppNavigation())
        #expect(leave.left)
        #expect(written(device) == [.draft])
        #expect(device.app.directory.isClosed(group))
    }

    /// The server has just said it to the leave: the lists after it do not ask once more, and after 10 minutes they do.
    @Test func aLeaveThatFoundTheRemovalAsksNothingAgainAtOnce() async throws {
        let device = await removed()
        await device.server.answerReads((503, "{}"))
        try await switchAndBack(device) { try await write(on: device) }
        await device.server.answerReads(nil)
        let reads = await device.server.reads.count
        await device.server.leave(.notFound)
        // Without the pause of the unclear answer: a question would go out at once.
        device.app.directory.lostChannels.noteMissing([group])
        let leave = try leave(device)
        await leave.leave(closing: AppNavigation())
        await idle(device)
        await load(device)
        #expect(leave.left)
        #expect(await device.server.reads.count == reads)
        await check(device)
        #expect(await device.server.reads.count == reads + 1)
        #expect(written(device) == Kind.allCases)
    }

    /// The leave of another window is out during the check, and decides by its own answer.
    @Test(arguments: [OutboxServer.Leave.accepted, .notFound])
    func theLeaveOfAnotherWindow(answer: OutboxServer.Leave) async throws {
        let device = await removed()
        try await switchAndBack(device) { try await write(on: device) }
        await device.server.leave(answer)
        let post = await device.server.gate("/leave")
        let (first, second) = (try leave(device), try leave(device))
        let leaving = Task { await first.leave(closing: AppNavigation()) }
        await post.arrived.untilRaised()
        let reads = await device.server.reads.count
        await check(device)
        #expect(await device.server.reads.count == reads, "a leave has its own question")
        await device.server.leave(.notFound)
        await second.leave(closing: AppNavigation())
        #expect(second.left && written(device) == Kind.allCases)
        await post.release.raise()
        await leaving.value
        #expect(first.left)
        #expect(written(device) == (answer == .accepted ? [] : Kind.allCases))
    }

    // MARK: back in the channel

    enum Return: CaseIterable { case list, failedLoad, page, question, leave, opened, about, members, thread, pins }

    /// A list or a read has had the channel since, and the next event is missed: that loss takes all, as ever.
    @Test(arguments: Return.allCases) func aLossAfterAReturnTakesWhatIsThere(by way: Return) async throws {
        let device = await removed()
        await device.server.answerReads((503, "{}"))
        try await switchAndBack(device) { try await write(on: device) }
        let directory = device.app.directory
        #expect(directory.hasOnlyNewer(group))
        await device.server.answerReads(nil)
        await device.server.open(group)
        switch way {
        case .list: await load(device)
        case .failedLoad:
            await device.server.failLists(true)
            await load(device)
            await device.server.failLists(false)
        case .page: #expect(await device.app.feed(group).retryOpen())
        case .question:
            #expect(await directory.askWhetherLost(group) == .readable)
        case .leave:
            await device.server.leave(.neverArrived)
            let leave = try leave(device)
            await device.server.failLists(true)
            await leave.leave(closing: AppNavigation())
            #expect(leave.leaveFailed)
            await device.server.failLists(false)
        case .opened:
            directory.noteOpened(Conversation(id: group, people: ["Grace"], isGroup: true, active: true), members: [])
        // Every other read inside the channel, whichever screen asks: here only the request counts.
        case .about: _ = try await device.app.client.channelGetById(path: .init(slug: "team", channelId: group)).ok
        case .members:
            _ = try await device.app.client.channelListMembers(path: .init(slug: "team", channelId: group)).ok
        case .thread:
            _ = try await device.app.client.threadsList(path: .init(channelId: group, messageId: World.root)).ok
        case .pins: _ = try? await device.app.client.pinsList(path: .init(channelId: group)).ok
        }
        #expect(!directory.hasOnlyNewer(group))
        #expect(written(device) == Kind.allCases)
        await device.server.close(group)
        await check(device)
        #expect(written(device).isEmpty)
        #expect(bodies(device).isEmpty)
    }

    /// Lists and a page that were asked for before the removal are no return.
    @Test func anAnswerFromBeforeTheRemovalIsNoReturn() async throws {
        let device = await Device.started()
        await device.server.makeGroup()
        await load(device)
        let lists = await device.server.gate("team/group-conversations")
        let loading = Task { await device.app.directory.load(workspace: "team") }
        await lists.arrived.untilRaised()
        let page = await device.server.gate("\(group)/messages")
        let feed = device.app.feed(group)
        let reading = Task { await feed.loadLatest() }
        await page.arrived.untilRaised()
        await device.server.close(group)
        // Without the event, which reads the lists again.
        device.app.directory.forget(channels: [group])
        await page.release.raise()
        _ = await reading.value
        await lists.release.raise()
        await loading.value
        await idle(device)
        // The older lists have opened its composer again.
        let directory = device.app.directory
        try #require(directory.conversation(for: group) != nil && directory.hasOnlyNewer(group))
        try await write(on: device)
        device.app.session.outbox?.leaveBegan(group)
        device.app.session.outbox?.leaveEnded(group, readableAt: nil)
        #expect(await directory.askWhetherLost(group) == .known)
        #expect(written(device) == Kind.allCases)
        // The row of those lists goes without another reason to load.
        #expect(await until { directory.conversation(for: self.group) == nil })
    }

    /// The lists of before the removal have brought the row back, and "About channel" reads the group.
    @Test func theDetailsAfterAnOlderListAreAReturn() async throws {
        let device = await Device.started()
        await device.server.makeGroup()
        await load(device)
        let directory = device.app.directory
        let lists = await device.server.gate("team/group-conversations")
        let loading = Task { await directory.load(workspace: "team") }
        await lists.arrived.untilRaised()
        directory.forget(channels: [group])
        await lists.release.raise()
        await loading.value
        await idle(device)
        try await write(on: device)
        #expect(directory.hasOnlyNewer(group))
        let about = try #require(GroupAbout(directory: directory, channelID: group))
        await about.load()
        #expect(!about.loadFailed && !about.isUnavailable && !directory.hasOnlyNewer(group))
        await device.server.close(group)
        await check(device)
        #expect(written(device).isEmpty)
    }

    /// A read from before the removal, answered after it, and a write that the server took: neither ends it.
    @Test func anOlderReadAndAWriteAreNoReturn() async throws {
        let device = await Device.started()
        await device.server.makeGroup()
        await load(device)
        let directory = device.app.directory
        let details = await device.server.gate("channels/\(group)")
        let about = try #require(GroupAbout(directory: directory, channelID: group))
        let reading = Task { await about.load() }
        await details.arrived.untilRaised()
        directory.forget(channels: [group])
        await details.release.raise()
        await reading.value
        #expect(!about.loadFailed && directory.hasOnlyNewer(group))
        _ = try await device.app.client.messagesCreate(
            path: .init(channelId: group), body: .json(.init(body: "sent", clientMsgId: ClientMessageID.make()))
        ).created
        #expect(directory.hasOnlyNewer(group))
    }

    /// Whichever list names the channel.
    @Test(arguments: [World.general, World.direct, World.group]) func everyListIsAReturn(channel: String) async throws {
        let device = await Device.started()
        await device.server.makeGroup()
        await device.server.makeDirect()
        await load(device)
        let directory = device.app.directory
        directory.forget(channels: [channel.uppercased()])
        #expect(directory.hasOnlyNewer(channel))
        // One of them fails, so the load brings nothing else.
        if channel == World.general { await device.server.failConversations(true) } else { await device.server.failLists(true) }
        await load(device)
        #expect(directory.isRemoved(channel) && !directory.hasOnlyNewer(channel))
    }

    /// Neither the record nor the note could be read when the removal came. What the note names is older, and goes.
    @Test func aMessageThatTheRemovalCouldNotReadStillGoes() async throws {
        let device = await Device.started()
        await device.server.makeGroup()
        await load(device)
        await device.server.fail([.refused], in: group)
        let old = try #require(device.app.feed(group).send("old").id)
        #expect(await until { !device.app.isSending(in: self.group) })
        await device.server.leave(.neverArrived)
        await device.server.failDetail(true)
        await (try leave(device)).leave(closing: AppNavigation())
        let notes = device.directory.appending(path: "leaves.notes").path(percentEncoded: false)
        try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: notes)
        device.startFaults.hide = true
        await device.restart(online: false)
        await device.app.session.refreshProfile()
        await device.server.close(group)
        await remove(device)
        #expect(device.files.contains { $0.clientMsgId == old })
        await device.server.answerReads((503, "{}"))
        try await switchAndBack(device) { try await write(on: device) }
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: notes)
        await device.server.answerReads(nil)
        await check(device)
        #expect(written(device) == Kind.allCases)
        #expect(!device.files.contains { $0.clientMsgId == old })
    }

    enum Finder: CaseIterable { case check, leave }

    /// The app ends after any write of the check or the leave that found the old removal, and the user is let back in
    /// before the next start: what was written since is still there, though a leave had noted it.
    @Test(arguments: Finder.allCases, 1...6) func theAppEndsBetweenTwoWrites(finder: Finder, writes: Int) async throws {
        let device = await removed()
        await device.server.answerReads((503, "{}"))
        try await switchAndBack(device) { try await write([.message, .reply], on: device) }
        device.app.session.outbox?.leaveBegan(group)
        device.app.session.outbox?.leaveEnded(group, readableAt: nil)
        #expect(device.app.session.outbox?.notes.messages(of: group).count == 2)
        await device.server.answerReads(nil)
        device.app.life.end(after: writes)
        switch finder {
        case .check: _ = await device.app.directory.askWhetherLost(group)
        case .leave:
            await device.server.leave(.notFound)
            await (try leave(device)).leave(closing: AppNavigation())
        }
        #expect(try device.app.storage.files.loadLeaveNotes()?.owed == nil)
        await device.server.open(group)
        await device.restart()
        await idle(device)
        #expect(Set(written(device)) == [.message, .reply])
        #expect(device.files.map(\.body) == ["later", "later"])
    }

    // MARK: any order

    /// More with `LATE_CHECK_SEEDS=1000 swift test --filter LateCheck`, from `LATE_CHECK_FROM`.
    nonisolated static let seeds: Range<UInt64> = {
        func number(_ name: String) -> UInt64? { ProcessInfo.processInfo.environment[name].flatMap(UInt64.init) }
        let first = number("LATE_CHECK_FROM") ?? 0
        return first..<first + (number("LATE_CHECK_SEEDS") ?? 40)
    }()

    enum Step: CaseIterable {
        case write, removal, missedLoss, letIn, list, refusedOnceMore, check, read, details, leaveNotFound, leaveUnclear, leave, restart
    }

    /// The model: what is there, whether the server lets the user in, and whether a removal is known that nothing has
    /// followed. A loss that is not known yet may be found by any step, and then takes all; `check` must find it.
    @Test(arguments: seeds) func anyOrderTakesWhatWasThereAndNothingNewer(seed: UInt64) async throws {
        var random = SeededRandom(mixing: seed &+ 1_084_000)
        let device = await Device.started()
        await device.server.makeGroup()
        await load(device)
        var (there, isIn, isNewer) = (Set<Kind>(), true, false)
        var steps: [String] = []
        /// Asked for and answered now.
        func had() { if isIn { isNewer = false } }
        func gone() { (there, isNewer) = ([], true) }
        /// What the app may have found out by itself. After a loss nothing is left of what was there.
        func noteFound() {
            if !isIn, !isNewer, written(device).isEmpty, device.app.directory.hasOnlyNewer(group) { gone() }
            // Nor does a closed feed wait to be told to read again.
            if isIn, !device.app.directory.hasOnlyNewer(group) { isNewer = false }
        }
        for _ in 0..<14 {
            let step = Step.allCases.randomElement(using: &random)!
            steps.append("\(step)")
            var mustGo = false
            switch step {
            case .write:
                let kinds = Kind.allCases.filter { !there.contains($0) && Bool.random(using: &random) }
                steps.append(kinds.map { "\($0)" }.joined(separator: "+"))
                // Its files end with the workspace.
                there.remove(.file)
                await device.server.fail([.refused], in: group)
                await device.server.failReplies([.refused])
                try await switchAndBack(device) {
                    // Another workspace's lists ask about the channel as well.
                    noteFound()
                    try await write(kinds, on: device)
                }
                await device.server.heal()
                there.formUnion(kinds)
                had()
            case .removal:
                await device.server.close(group)
                await remove(device)
                isIn = false
                gone()
            case .missedLoss:
                await device.server.close(group)
                isIn = false
            case .letIn:
                await device.server.open(group)
                isIn = true
            case .list:
                await load(device)
                had()
            case .refusedOnceMore: device.app.directory.noteRefused(group, askedAt: SavedOrder.next())
            case .check:
                await check(device)
                had()
                mustGo = !isIn && !isNewer && !there.isDisjoint(with: [.message, .reply])
            case .read:
                if await device.app.feed(group).loadLatest() { had() }
            case .details:
                if (try? await device.app.client.channelGetById(path: .init(slug: "team", channelId: group)).ok) != nil { had() }
            case .leaveNotFound, .leaveUnclear, .leave:
                await device.server.leave(step == .leave ? .accepted : step == .leaveUnclear ? .neverArrived : .notFound)
                await device.server.failDetail(step == .leaveUnclear)
                let leave = try leave(device)
                await leave.leave(closing: AppNavigation())
                await idle(device)
                await device.server.failDetail(false)
                #expect(leave.left == (step != .leaveUnclear), "seed \(seed): \(steps)")
                if step == .leaveUnclear { break }
                isIn = false
                if step == .leave || !isNewer { gone() }
            case .restart:
                device.app.session.outbox?.saveDrafts()
                await device.restart()
                await idle(device)
                there.remove(.file)
                isNewer = false
                mustGo = !isIn && !there.isDisjoint(with: [.message, .reply])
            }
            try #require(await until { uploaded(device.app.feed(group)) && !device.app.isSending(in: group) })
            noteFound()
            let found = Set(written(device))
            if mustGo { #expect(found.isEmpty, "kept, seed \(seed): \(steps)") }
            #expect(found == there, "seed \(seed): \(steps)")
            #expect(device.app.directory.hasOnlyNewer(group) == isNewer, "seed \(seed): \(steps)")
            guard found == there else { return }
        }
    }
}
