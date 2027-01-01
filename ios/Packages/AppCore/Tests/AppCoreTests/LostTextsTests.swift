import Foundation
import Testing

@testable import AppCore

/// UL-1105: what the person wrote and lost with a channel is told, once, also after a restart.
@MainActor
struct LostTextsTests {
    private let general = World.general
    private let random = World.random
    private let group = World.group

    private func started() async -> Device {
        let device = await Device.started()
        await device.server.makeGroup()
        await device.app.directory.load(workspace: "team")
        return device
    }

    private func lost(_ device: Device) throws -> LostTexts { try #require(device.app.session.outbox?.lost) }

    /// Refused for good, so that it waits for its author.
    @discardableResult
    private func write(
        _ text: String, in channel: String = World.general, on device: Device, fault: OutboxServer.Fault = .refused
    ) async throws -> String {
        await device.server.fail([fault], in: channel)
        let id = try #require(device.app.feed(channel).send(text).id)
        try #require(await until { device.app.unsent(channel).first { $0.clientMsgId == id }?.delivery == .failed })
        return id
    }

    private func remove(_ channel: String = World.general, on device: Device) async {
        await device.server.close(channel)
        await device.app.realtime.handle(SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(channel)"]}]"#)!)
    }

    private func type(_ text: String, in channel: String = World.general, on device: Device) {
        device.app.feed(channel).draft = text
        device.app.session.outbox?.saveDrafts()
    }

    private func leave(_ device: Device, _ channel: String = World.group) throws -> ChannelLeave {
        ChannelLeave(
            directory: device.app.directory, ticket: try #require(device.app.directory.requestTicket()), channelID: channel)
    }

    private func stored(_ device: Device, of person: String = World.ada) -> [String] {
        (try? device.app.storage.files.loadLost(of: person))??.texts.map(\.text) ?? []
    }

    // MARK: every source

    @Test func messagesRepliesAndDraftsAreToldAlsoAfterARestart() async throws {
        let device = await started()
        try await write("a message", on: device)
        await device.server.failReplies([.refused])
        _ = device.app.reply("a reply")
        #expect(await until { device.app.replies().first?.delivery == .failed })
        type("typed", on: device)
        device.app.thread(general, World.otherRoot).draft = "typed there"
        type("elsewhere", in: random, on: device)
        await remove(on: device)
        let all = ["a message", "a reply", "typed", "typed there"]
        #expect(device.told.sorted() == all)
        #expect(device.app.feed(random).draft == "elsewhere")
        #expect(device.files.isEmpty)
        #expect(try lost(device).shown.allSatisfy { !$0.mayBeSent && !$0.hasFiles })
        for _ in 0..<2 {
            await device.restart()
            #expect(device.told.sorted() == all)
            #expect(device.app.unsent().isEmpty && device.app.replies().isEmpty)
        }
        #expect(device.drafts == ["elsewhere"])
    }

    /// Nobody saw the event: the list says it.
    @Test func aLossFoundByAListIsToldToo() async throws {
        let device = await started()
        try await write("unsent", in: group, on: device)
        await device.server.close(group)
        await device.restart()
        #expect(await until { device.told == ["unsent"] })
    }

    @Test func noNameOfTheChannelIsStored() async throws {
        let device = await started()
        try await write("the text", on: device)
        await remove(on: device)
        let files = try FileManager.default.contentsOfDirectory(at: device.directory, includingPropertiesForKeys: nil)
        let file = try #require(files.first { $0.pathExtension == "lost" })
        let json = try #require(try JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
        let text = try #require((json["texts"] as? [[String: Any]])?.first)
        #expect(Set(text.keys) == ["key", "channelId", "signIn", "text", "hasFiles", "mayBeSent", "isUnread", "lostAt"])
    }

    @Test func aMentionIsToldByItsName() async throws {
        let device = await started()
        await device.server.fail([.refused], in: general)
        let feed = device.app.feed()
        feed.draft = "hi @Grace"
        feed.recordMentionPick(label: "Grace", userId: World.grace)
        _ = feed.sendDraft(evenIfNotStored: false)
        #expect(await until { device.app.unsent().first?.delivery == .failed })
        #expect(device.app.unsent().first?.body.contains(World.grace) == true)
        await device.restart()
        await remove(on: device)
        #expect(device.told == ["hi @Grace"])
    }

    @Test func filesAreToldWithoutTheirNames() async throws {
        let device = await started()
        let feed = device.app.feed()
        feed.uploads.attach([.bytes("a.txt")])
        #expect(await until { feed.uploads.ready != nil })
        await remove(on: device)
        #expect(try lost(device).shown.map(\.hasFiles) == [true])
        #expect(device.told == [""])
        await device.restart()
        #expect(device.told == [""])
    }

    @Test func aDraftThatCannotBeReadIsSaidToBeGone() async throws {
        let device = await started()
        type("half", on: device)
        device.startDraftFaults.hide = true
        await device.restart()
        await remove(on: device)
        #expect(try lost(device).shown.map(\.isUnread) == [true])
        #expect(device.drafts.isEmpty)
    }

    // MARK: may be sent

    @Test(arguments: OutboxServer.Fault.allCases) func onlyAClearAnswerSaysNotSent(fault: OutboxServer.Fault) async throws {
        let device = await started()
        let unclear = [.unavailable, .cancelled, .answerLost, .cancelledAfter].contains(fault)
        await device.server.fail([fault], in: general)
        _ = try #require(device.app.feed().send("text").id)
        #expect(await until { await device.server.posts.count == 1 && device.app.session.outbox?.busyChannels != nil })
        // The answer has come; a 429 and a lost network are waited for.
        #expect(await until { device.server.sends.withLock { $0.open.values.allSatisfy { $0 == 0 } } })
        device.app.session.outbox?.retryNotes()
        await remove(on: device)
        let texts = try lost(device).shown
        #expect(texts.map(\.text) == ["text"])
        #expect(texts.first?.mayBeSent == unclear || fault == .offline)
    }

    /// An unclear try stays unclear after a refused one.
    @Test func aRefusalAfterAnUnclearTryIsNoProof() async throws {
        let device = await started()
        let id = try await write("text", on: device, fault: .answerLost)
        #expect(device.app.feed().outbox.count == 1)
        device.app.session.outbox?.noteFailed(id, APIError(status: 403, code: "access.forbidden"))
        await remove(on: device)
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
    }

    enum Late: CaseIterable { case stored, refused }

    /// The answer comes after the loss.
    @Test(arguments: Late.allCases) func aLateAnswerCounts(late: Late) async throws {
        let device = await started()
        if late == .refused { await device.server.fail([.refused], in: general) }
        let gate = await device.server.gate("/api/channels/\(general)/messages$")
        _ = try #require(device.app.feed().send("text").id)
        await gate.arrived.untilRaised()
        await remove(on: device)
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
        await gate.release.raise()
        switch late {
        case .stored:
            #expect(await until { device.told.isEmpty })
            #expect(stored(device).isEmpty)
        case .refused:
            #expect(await until { (try? self.lost(device).shown.map(\.mayBeSent)) == [false] })
            #expect(stored(device) == ["text"])
        }
    }

    /// The session has ended by then: the next start must not tell it.
    @Test func anAnswerAfterTheSessionsEndCounts() async throws {
        let device = await started()
        let gate = await device.server.gate("/api/channels/\(general)/messages$")
        _ = try #require(device.app.feed().send("text").id)
        await gate.arrived.untilRaised()
        await remove(on: device)
        await device.app.forceOut()
        #expect(stored(device) == ["text"])
        await gate.release.raise()
        #expect(await until { self.stored(device).isEmpty })
        await device.app.signIn("ada")
        #expect(device.told.isEmpty)
    }

    // MARK: edits

    /// "PATCH" answered by [status]; the editor still has more typed since.
    private func edit(_ device: Device, _ status: Int) async throws -> MessageFeed {
        await device.server.post("old", by: World.ada)
        let feed = device.app.feed()
        await feed.loadLatest()
        feed.changes.beginEdit(try #require(feed.timeline.first?.id))
        let token = try #require(feed.changes.edit?.token)
        feed.setComposerText("new words", editing: token)
        await device.server.stub("PATCH", status, #"{"statusCode":\#(status),"message":"no"}"#)
        _ = await feed.changes.save(token: token)
        feed.setComposerText("new words and more", editing: token)
        return feed
    }

    @Test(arguments: [429, 503]) func aSavedEditIsToldAsItWasSaved(status: Int) async throws {
        let device = await started()
        _ = try await edit(device, status)
        await remove(on: device)
        #expect(device.told == ["new words"])
        #expect(try lost(device).shown.map(\.isEdit) == [true])
        #expect(try lost(device).shown.map(\.mayBeSent) == [status == 503])
        await device.restart()
        #expect(device.told == ["new words"])
    }

    @Test func anEditOnlyTypedIsNotTold() async throws {
        let device = await started()
        await device.server.post("old", by: World.ada)
        let feed = device.app.feed()
        await feed.loadLatest()
        feed.changes.beginEdit(try #require(feed.timeline.first?.id))
        feed.setComposerText("new", editing: feed.changes.edit?.token)
        await remove(on: device)
        #expect(device.told.isEmpty)
    }

    /// A copy of the server with the saved text, at a later version, takes the entry out; one of before does not.
    @Test func theServersCopyOfAnEditTakesItOut() async throws {
        let device = await started()
        let feed = try await edit(device, 503)
        let message = try #require(feed.timeline.first)
        await remove(on: device)
        let lost = try lost(device)
        func copy(_ version: Int) -> FeedMessage {
            FeedMessage(
                id: message.id, clientMsgId: message.clientMsgId, seq: 1, authorId: World.ada, body: "new words",
                createdAt: .now, version: version)
        }
        lost.hear([copy(1)])
        #expect(device.told == ["new words"])
        lost.hear([copy(2)])
        #expect(device.told.isEmpty && stored(device).isEmpty)
    }

    // MARK: out of the list

    @Test(arguments: ["close", "copy", "again", "heard"]) func whatIsDoneWithDoesNotComeBack(how: String) async throws {
        let device = await started()
        let id = try await write("text", on: device)
        let feed = device.app.feed()
        await remove(on: device)
        await device.server.open(general)
        await device.app.directory.load(workspace: "team")
        let lost = try lost(device)
        switch how {
        case "close": lost.close(lost.shown)
        case "copy":
            var copied = ""
            lost.copy(lost.shown, in: nil) {
                copied = $0
                return true
            }
            #expect(copied == "text")
            #expect(lost.copied(in: nil) == true && lost.copied(in: general) == nil)
        case "again": _ = device.app.feed().send(" text ")
        default: lost.hear([id])
        }
        #expect(lost.shown.isEmpty)
        #expect(feed.draft.isEmpty)
        await remove(random, on: device)
        await device.restart()
        #expect(device.told.isEmpty)
    }

    @Test func aRefusedCopyKeepsTheText() async throws {
        let device = await started()
        try await write("text", on: device)
        await remove(on: device)
        let lost = try lost(device)
        lost.copy(lost.shown, in: nil) { _ in false }
        #expect(device.told == ["text"] && lost.copied(in: nil) == false)
        try await write("other", in: random, on: device)
        await remove(random, on: device)
        #expect(lost.copied(in: nil) == nil)
        #expect(device.told == ["text", "other"])
    }

    @Test func theSameLossTwiceIsOneEntry() async throws {
        let device = await started()
        try await write("text", on: device)
        await remove(on: device)
        await remove(on: device)
        #expect(device.told == ["text"])
        // Typed once more where it is told already.
        await device.server.open(general)
        await device.app.directory.load(workspace: "team")
        type("text", on: device)
        await remove(on: device)
        #expect(device.told == ["text"])
        #expect(device.drafts.isEmpty)
    }

    // MARK: the device

    /// The app ends at any step of the loss: the text waits or is told, once.
    @Test func aLossTheAppDoesNotLiveThroughLosesNothing() async throws {
        for steps in 0..<9 {
            let device = await started()
            try await write("message", on: device)
            type("typed", on: device)
            device.app.life.end(after: steps)
            await remove(on: device)
            await device.server.open(general)
            await device.restart()
            let waiting = device.app.unsent().map(\.body) + [device.app.feed().draft].filter { !$0.isEmpty }
            #expect((waiting + device.told).sorted() == ["message", "typed"], "\(steps)")
            #expect(steps == 0 || waiting.isEmpty, "\(steps)")
        }
    }

    /// The device refuses the texts: they are told, and nothing that they were made of goes until they are stored.
    @Test(arguments: [false, true]) func aRefusedWriteKeepsTheRecords(restart: Bool) async throws {
        let device = await started()
        try await write("message", on: device)
        type("typed", on: device)
        device.app.storage.faults.withLock { $0.lost = true }
        await remove(on: device)
        #expect(device.told.sorted() == ["message", "typed"])
        #expect(device.files.map(\.body) == ["message"] && device.files.map(\.failed) == [true])
        #expect(device.drafts == ["typed"])
        if restart {
            await device.restart()
            #expect(await until { device.told.sorted() == ["message", "typed"] })
        } else {
            device.app.storage.faults.withLock { $0.lost = false }
            device.app.session.outbox?.retryNotes()
        }
        #expect(stored(device).sorted() == ["message", "typed"])
        #expect(await until { device.files.isEmpty && device.drafts.isEmpty })
        #expect(await device.server.posts.count == 1)
    }

    /// Unreadable at the start, they are neither written over nor forgotten, and what is done with by then stays so.
    @Test func textsThatCannotBeReadWait() async throws {
        let device = await started()
        let first = try await write("first", on: device)
        await remove(on: device)
        try await write("second", in: random, on: device)
        device.startFaults.hideLost = true
        await device.restart()
        await remove(random, on: device)
        #expect(device.told == ["second"])
        #expect(stored(device) == ["first"])
        #expect(device.files.map(\.body) == ["second"])
        device.app.storage.faults.withLock { $0.hideLost = false }
        device.app.session.outbox?.retryNotes()
        #expect(device.told == ["first", "second"])
        #expect(stored(device) == ["first", "second"] && device.files.isEmpty)
        device.startFaults.hideLost = true
        await device.restart()
        try lost(device).hear([first])
        device.app.storage.faults.withLock { $0.hideLost = false }
        device.app.session.outbox?.retryNotes()
        #expect(device.told == ["second"] && stored(device) == ["second"])
    }

    // MARK: limits

    private func texts(_ storage: OutboxFiles, _ texts: [LostText]) -> LostTexts {
        let lost = LostTexts(storage: storage, signIn: "s", accountID: World.ada)
        _ = lost.add(texts.map { LostWork(text: $0) })
        return lost
    }

    private func text(_ text: String, ago: TimeInterval = 0) -> LostText {
        LostText(key: UUID().uuidString, channelId: general, signIn: "s", text: text, lostAt: .now - ago)
    }

    @Test func theOldestGoFirstAndAHugeOneStaysInMemory() async throws {
        let device = Device()
        let files = OutboxFiles(directory: device.directory)
        let lost = texts(files, (1...51).map { text("\($0)") })
        #expect(lost.shown.count == 50 && lost.shown.first?.text == "2" && lost.shown.last?.text == "51")
        let half = String(repeating: "я", count: 100_000)
        _ = lost.add([LostWork(text: text(half)), LostWork(text: text(half))])
        #expect(lost.shown.map(\.text) == [half, half])
        let huge = half + half + "!"
        #expect(lost.add([LostWork(text: text(huge))]).isEmpty)
        #expect(lost.shown.map(\.text) == [half, half, huge])
        #expect(try files.loadLost(of: World.ada)?.texts.map(\.text) == [half, half])
    }

    @Test func afterThirtyDaysTheyGo() async throws {
        let device = Device()
        let files = OutboxFiles(directory: device.directory)
        let old = Outbox.keptFor
        try files.saveLost(
            StoredLostTexts(accountId: World.ada, texts: [text("old", ago: old + 1), text("new", ago: old - 60), text("ahead", ago: -9e9)]))
        try files.saveLost(StoredLostTexts(accountId: World.grace, texts: [text("hers", ago: old + 1)]))
        files.settle(signIn: "s")
        #expect(try files.loadLost(of: World.grace) == nil)
        let lost = LostTexts(storage: files, signIn: "s", accountID: World.ada)
        #expect(lost.shown.map(\.text) == ["new", "ahead"])
        #expect(lost.shown.allSatisfy { $0.lostAt <= .now })
        // Also while the app runs.
        #expect(texts(OutboxFiles(directory: device.uploadsRoot), [text("old", ago: old + 1), text("new")]).shown.map(\.text) == ["new"])
    }

    // MARK: whose they are

    @Test(arguments: [false, true]) func theOwnSignOutErasesThem(refused: Bool) async throws {
        let device = await started()
        try await write("text", on: device)
        await remove(on: device)
        device.app.storage.faults.withLock { $0.lost = refused }
        await device.app.signOut()
        #expect(stored(device) == (refused ? ["text"] : []))
        await device.app.signIn("ada")
        #expect(device.told.isEmpty)
        await device.restart()
        #expect(device.told.isEmpty && stored(device).isEmpty)
    }

    @Test func anEndedSessionKeepsThemForTheSamePerson() async throws {
        let device = await started()
        try await write("text", on: device)
        await remove(on: device)
        await device.app.forceOut()
        await device.restart()
        await device.app.signIn("grace")
        #expect(device.told.isEmpty)
        await device.app.signOut()
        #expect(stored(device) == ["text"])
        await device.app.signIn("ada")
        #expect(device.told == ["text"])
        await device.app.forceOut()
        await device.app.signIn("ada")
        #expect(device.told == ["text"])
        await device.app.signOut()
        #expect(stored(device).isEmpty)
    }

    /// The device refused them until the session's end: the next sign-in of the same person has them, and nobody else.
    @Test func whatCouldNotBeStoredIsGivenBack() async throws {
        let device = await started()
        try await write("text", on: device)
        device.app.storage.faults.withLock { $0.lost = true }
        await remove(on: device)
        await device.app.forceOut()
        await device.app.signIn("grace")
        #expect(device.told.isEmpty)
        device.app.storage.faults.withLock { $0.lost = false }
        await device.app.signOut()
        await device.app.signIn("ada")
        #expect(device.told == ["text"] && stored(device) == ["text"])
        #expect(device.app.unsent().isEmpty)
    }

    /// Given back, and refused again: a restart finds them where they were.
    @Test func whatIsGivenBackAndStillNotStoredOutlivesARestart() async throws {
        let device = await started()
        try await write("message", on: device)
        type("typed", on: device)
        device.app.storage.faults.withLock { $0.lost = true }
        await remove(on: device)
        await device.app.forceOut()
        await device.app.signIn("ada")
        #expect(device.told.sorted() == ["message", "typed"])
        #expect(device.app.unsent().isEmpty && device.app.session.outbox?.drafts.text(at: DraftPlace(channelID: general)) == "")
        #expect(device.files.map(\.body) == ["message"] && device.drafts == ["typed"])
        await device.restart()
        #expect(await until { self.stored(device).sorted() == ["message", "typed"] })
        #expect(device.told.sorted() == ["message", "typed"])
    }

    // MARK: a leave

    /// The leave's own `channel:removed` comes before its answer.
    @Test func aTextWaitsForTheAnswerOfTheLeave() async throws {
        for (how, told) in [(OutboxServer.Leave.accepted, false), (.notFound, true), (.answerLost, true)] {
            let device = await started()
            try await write("text", in: group, on: device)
            await device.server.leave(how)
            let gate = await device.server.gate("/leave")
            let leave = try leave(device)
            let task = Task { await leave.leave(closing: AppNavigation(), told: leave.unsent()) }
            await gate.arrived.untilRaised()
            await remove(group, on: device)
            #expect(device.told.isEmpty && stored(device) == ["text"])
            await gate.release.raise()
            await task.value
            #expect(device.told == (told ? ["text"] : []), "\(how)")
            #expect(stored(device) == device.told && device.files.isEmpty)
        }
    }

    @Test func aTextThatWaitsForALeaveIsToldAfterARestart() async throws {
        let device = await started()
        try await write("text", in: group, on: device)
        let gate = await device.server.gate("/leave")
        let leave = try leave(device)
        let task = Task { await leave.leave(closing: AppNavigation(), told: leave.unsent()) }
        await gate.arrived.untilRaised()
        await remove(group, on: device)
        await device.restart()
        #expect(device.told == ["text"])
        await gate.release.raise()
        await task.value
        #expect(device.told == ["text"])
    }

    /// Told before, it is no part of the leave; written after the press, neither.
    @Test(arguments: [false, true]) func aLeaveTakesOnlyWhatWasWrittenBeforeIt(eventFirst: Bool) async throws {
        let device = await started()
        try await write("before", in: group, on: device)
        await remove(group, on: device)
        await device.server.open(group)
        await device.app.directory.load(workspace: "team")
        try await write("during", in: group, on: device)
        let gate = await device.server.gate("/leave")
        let leave = try leave(device)
        let task = Task { await leave.leave(closing: AppNavigation(), told: leave.unsent()) }
        await gate.arrived.untilRaised()
        type("after", in: group, on: device)
        if eventFirst { await remove(group, on: device) }
        #expect(device.told == (eventFirst ? ["before", "after"] : ["before"]))
        await gate.release.raise()
        await task.value
        #expect(device.told == ["before", "after"])
        await device.restart()
        #expect(device.told == ["before", "after"])
    }

    /// Two windows: each leave takes only what was written before its own press, and the later one still hides the rest.
    @Test func twoLeavesTakeTheirOwn() {
        let lost = LostTexts(storage: nil, signIn: "s", accountID: World.ada)
        lost.leaveBegan(group, at: 10)
        lost.leaveBegan(group, at: 20)
        func work(_ text: String, at moment: Int) -> LostWork {
            LostWork(text: LostText(key: text, channelId: group, signIn: "s", text: text), writtenAt: moment)
        }
        _ = lost.add([work("before", at: 5), work("between", at: 15), work("after", at: 25)])
        _ = lost.add([work("after", at: 25)])
        #expect(lost.shown.map(\.text) == ["after"])
        lost.leaveEnded(group, at: 10, isLeft: true)
        #expect(lost.shown.map(\.text) == ["after"])
        lost.leaveEnded(group, at: 20, isLeft: false)
        #expect(lost.shown.map(\.text) == ["between", "after"])
    }

    // MARK: where they are shown

    @Test func theSentencesSayNoMoreThanIsKnown() {
        func lost(_ text: String, files: Bool = false, edit: Bool = false, maybe: Bool = false, unread: Bool = false) -> LostText {
            LostText(
                key: UUID().uuidString, channelId: general, signIn: "s", text: text, hasFiles: files,
                edit: edit ? LostText.Edit(messageId: "m", body: text, version: 1) : nil, mayBeSent: maybe, isUnread: unread)
        }
        let words = LostTextsWords([
            lost("a"), lost("b", files: true), lost("c", maybe: true), lost("", files: true, maybe: true), lost("d", files: true),
            lost("e", edit: true), lost("", unread: true),
        ])
        #expect(words.notSent == 3 && words.maySent == 1)
        #expect(words.files == .maybe && words.edit == .not && words.hasUnread)
        #expect(LostTextsWords([]).files == nil)
    }

    /// What is there at a start is no news to speak of.
    @Test func onlyALossOfThisRunIsNews() async throws {
        let device = await started()
        try await write("text", on: device)
        await remove(on: device)
        #expect(try lost(device).isNews)
        await device.restart()
        #expect(device.told == ["text"])
        #expect(try !lost(device).isNews)
    }

    @Test func theClosedChannelBesideTheListTellsItsOwn() async throws {
        let device = await started()
        try await write("here", on: device)
        try await write("there", in: random, on: device)
        await remove(on: device)
        await remove(random, on: device)
        let directory = device.app.directory
        #expect(directory.lostTexts(in: general.uppercased()).map(\.text) == ["here"])
        #expect(directory.lostTexts(beside: nil).map(\.text) == ["here", "there"])
        #expect(directory.lostTexts(beside: general).map(\.text) == ["there"])
        await device.server.open(general)
        await directory.load(workspace: "team")
        #expect(directory.lostTexts(beside: general).map(\.text) == ["here", "there"])
    }

    // MARK: any order

    /// Seeds from `LOST_SEEDS`, for a longer run by hand.
    nonisolated static let seeds = UInt64(ProcessInfo.processInfo.environment["LOST_SEEDS"] ?? "") ?? 60

    @MainActor private final class Person {
        /// Written, and nothing has been said or done about it that would end it.
        var waiting: [String: String] = [:]
        /// Closed, copied, sent again or signed out from.
        var done: Set<String> = []
        /// Went with a leave, or was typed while the app was ending: it may be told or not.
        var open: Set<String> = []
    }

    @Test(arguments: 0..<seeds) func anyOrder(seed: UInt64) async throws {
        var rng = SeededRandom(mixing: seed)
        let device = await started()
        let channels = [general, random, group]
        let people = ["ada": Person(), "grace": Person()]
        var (name, count, log) = (Optional("ada"), 0, [String]())
        func chance(_ percent: Int) -> Bool { Int.random(in: 0..<100, using: &rng) < percent }

        for _ in 0..<30 {
            guard let current = name, let person = people[current] else {
                let next = chance(60) ? "ada" : "grace"
                log.append("sign in \(next)")
                await device.app.signIn(next)
                await device.app.directory.load(workspace: "team")
                name = next
                continue
            }
            let channel = channels.randomElement(using: &rng)!
            let isClosed = await device.server.closed.contains(channel)
            // The app ends within this step, and starts again after it.
            let dies = chance(15)
            if dies {
                let steps = Int.random(in: 0..<8, using: &rng)
                log.append("dies after \(steps)")
                device.app.life.end(after: steps)
            }
            let before = Set(person.waiting.keys)
            count += 1
            let text = "\(current) \(count)"
            switch Int.random(in: 0..<20, using: &rng) {
            case 0...4 where !isClosed:
                log.append("send \(text) in \(channel.suffix(2))")
                let faults: [OutboxServer.Fault?] = [nil, .refused, .answerLost, .invalid, .unavailable]
                let fault = faults.randomElement(using: &rng)!
                if let fault { await device.server.fail([fault], in: channel) }
                person.waiting[text] = channel
                _ = device.app.feed(channel).send(text)
                if chance(70) { await rest(device) }
                if fault != nil { await device.server.heal() }
            case 5...6 where !isClosed:
                log.append("reply \(text) in \(channel.suffix(2))")
                if chance(60) { await device.server.failReplies([.refused]) }
                person.waiting[text] = channel
                _ = device.app.reply(text, in: channel)
                if chance(70) { await rest(device) }
                await device.server.heal()
            case 7...8 where !isClosed:
                log.append("type \(text) in \(channel.suffix(2))")
                let old = device.app.feed(channel).draft
                if !old.isEmpty { (person.waiting[old], _) = (nil, person.open.insert(old)) }
                // The known limit: a draft told from memory only loses its file to the next one in its field.
                let stored = Set(stored(device, of: current == "ada" ? World.ada : World.grace))
                for lost in try lost(device).shown
                where lost.channelId == channel && lost.rootId == nil && !stored.contains(lost.text)
                    && device.drafts.contains(lost.text) && person.waiting.removeValue(forKey: lost.text) != nil
                { person.open.insert(lost.text) }
                person.waiting[text] = channel
                type(text, in: channel, on: device)
            case 9...12:
                log.append("remove \(channel.suffix(2))")
                await remove(channel, on: device)
            case 13...14:
                log.append("return \(channel.suffix(2))")
                await device.server.open(channel)
                await device.app.directory.load(workspace: "team")
            case 15 where await !device.server.closed.contains(group):
                let how = OutboxServer.Leave.allCases.randomElement(using: &rng)!
                log.append("leave \(how)")
                guard device.app.directory.requestTicket() != nil else { break }
                let told = Set(device.told)
                await device.server.leave(how)
                let gate = chance(50) ? await device.server.gate("/leave") : nil
                let leave = try leave(device)
                let task = Task { await leave.leave(closing: AppNavigation(), told: leave.unsent()) }
                if let gate {
                    _ = await until { await gate.arrived.raised > 0 || leave.leaveFailed || leave.left || device.app.life.over }
                    if chance(60), await device.server.closed.contains(group) { await remove(group, on: device) }
                    await gate.release.raise()
                }
                await task.value
                if how == .accepted {
                    for (text, home) in person.waiting where home == group && !told.contains(text) {
                        person.waiting[text] = nil
                        person.open.insert(text)
                    }
                }
            case 16:
                let lost = try lost(device)
                guard !dies else { break }
                log.append("close \(device.told)")
                // While the device refuses it, a restart would tell them again.
                let isRefused = device.app.storage.faults.withLock { $0.lost }
                for text in lost.shown.map(\.text) {
                    person.waiting[text] = nil
                    if isRefused { person.open.insert(text) } else { person.done.insert(text) }
                }
                if chance(50) { lost.close(lost.shown) } else { lost.copy(lost.shown, in: nil) { _ in true } }
            case 17:
                log.append("disk")
                device.app.storage.faults.withLock { $0.lost.toggle() }
            case 18:
                guard !dies else { break }
                log.append("sign out")
                device.app.storage.faults.withLock { $0 = .init() }
                await device.app.signOut()
                person.done.formUnion(person.waiting.keys)
                person.done.formUnion(person.open)
                (person.waiting, person.open, name) = ([:], [], nil)
            case 19:
                guard !dies else { break }
                log.append("force out")
                await device.app.forceOut()
                name = nil
            default:
                person.waiting[text] = nil
            }
            if dies {
                // What was written while the app was ending may not have come to the disk.
                for text in Set(person.waiting.keys).subtracting(before) {
                    person.waiting[text] = nil
                    person.open.insert(text)
                }
                await device.restart()
            } else if name != nil, chance(15) {
                log.append("restart")
                await device.restart()
            }
            guard name != nil else { continue }
            await rest(device)

            let told = device.told
            let sent = await Set(device.server.rows.map(\.body) + device.server.replies.map(\.body))
            let texts = try lost(device).shown
            var here = Set(told).union(sent)
            for channel in channels {
                here.formUnion(device.app.everything(channel).map(\.message.body))
                if let drafts = device.app.session.outbox?.drafts { here.insert(drafts.text(at: DraftPlace(channelID: channel))) }
            }
            // What a loss could not store is still in its record or draft.
            here.formUnion(device.files.map(\.body) + device.drafts)
            let missing = person.waiting.keys.filter { !here.contains($0) }
            let isRight =
                told.count == Set(told).count && told.allSatisfy { $0.hasPrefix(current) } && person.done.isDisjoint(with: told)
                && missing.isEmpty && texts.allSatisfy { $0.mayBeSent || !sent.contains($0.text) }
            if !isRight { print("seed \(seed): \(log.joined(separator: "; "))\nTOLD \(told) MISSING \(missing) DONE \(person.done) SENT \(sent)") }
            try #require(isRight)
        }
    }

    /// Until nothing is out, in the group as well.
    private func rest(_ device: Device) async {
        await device.settle()
        for _ in 0..<2_000 {
            if device.app.life.over { return }
            if !device.app.directory.lostChannels.isAsking, !device.app.isSending(in: group),
                device.app.session.outbox?.busyChannels.isEmpty != false
            { return }
            if device.clock.waiting > 0 { device.clock.advance(by: .seconds(5)) }
            try? await Task.sleep(for: .microseconds(200))
        }
    }
}
