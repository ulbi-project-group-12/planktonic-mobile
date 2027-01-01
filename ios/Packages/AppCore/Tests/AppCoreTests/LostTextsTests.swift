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
        await device.server.stub("PATCH", status, #"{"statusCode":\#(status),"code":"access.forbidden","message":"no"}"#)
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

    /// Saved as A with no clear answer, as B, and as A again with a clear no: the server may have A.
    @Test func anUnclearSaveStaysUnclearOverOtherTexts() async throws {
        let device = await started()
        await device.server.post("old", by: World.ada)
        let feed = device.app.feed()
        await feed.loadLatest()
        let id = try #require(feed.timeline.first?.id)
        for (text, status) in [("A", 503), ("B", 429), ("A", 403)] {
            if feed.changes.edit == nil { feed.changes.beginEdit(id) }
            let token = try #require(feed.changes.edit?.token)
            feed.setComposerText(text, editing: token)
            await device.server.stub("PATCH", status, #"{"statusCode":\#(status),"code":"access.forbidden","message":"no"}"#)
            _ = await feed.changes.save(token: token)
            // Another editor of the same message is no proof either.
            if text == "B" { feed.changes.cancelEdit() }
        }
        await remove(on: device)
        #expect(device.told == ["A"])
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
    }

    /// A save that succeeded since settles the earlier ones.
    @Test func aLaterSuccessSettlesAnUnclearSave() async throws {
        let device = await started()
        await device.server.post("old", by: World.ada)
        let feed = device.app.feed()
        await feed.loadLatest()
        let id = try #require(feed.timeline.first?.id)
        let old = await device.server.rows[0]
        let saved = OutboxServer.Row(seq: old.seq, channel: old.channel, author: old.author, key: old.key, body: "B")
        let copy = OutboxServer.wire(saved).replacingOccurrences(of: #""version":1"#, with: #""version":2"#)
        let no = #"{"statusCode":403,"code":"access.forbidden","message":"no"}"#
        for (text, status, answer) in [("A", 503, no), ("B", 200, copy), ("A", 403, no)] {
            if feed.changes.edit == nil { feed.changes.beginEdit(id) }
            let token = try #require(feed.changes.edit?.token)
            feed.setComposerText(text, editing: token)
            await device.server.stub("PATCH", status, answer)
            _ = await feed.changes.save(token: token)
        }
        await remove(on: device)
        #expect(device.told == ["A"])
        #expect(try lost(device).shown.map(\.mayBeSent) == [false])
    }

    /// The server's copy comes live while the feed shows another part of the history, before or after the loss.
    @Test(arguments: [false, true]) func aCopyOutsideTheLoadedRowsCounts(before: Bool) async throws {
        let device = await started()
        let feed = try await edit(device, 503)
        let id = try #require(feed.timeline.first?.id)
        // A feed that has not loaded the message.
        let other = device.app.feed(random)
        let copy = FeedMessage(
            id: id, clientMsgId: "key", seq: 1, authorId: World.ada, body: "new words", createdAt: .now, version: 2)
        if before { feed.changes.noteConfirmed(copy) }
        await remove(on: device)
        if !before { other.replace(copy) }
        #expect(device.told.isEmpty)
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

    @Test func aTextAfterALongBlankIsShown() {
        let text = text(String(repeating: " ", count: 600) + "\n  recover me")
        #expect(text.preview == "recover me" && text.hasText)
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

    /// The file can be read just as the next loss is added to it, and not be written: what is told from memory only is not taken
    /// for what the file says (review of #170).
    @Test func aLateReadTakesOnlyWhatTheFileHas() async throws {
        let device = await started()
        try await write("first", in: random, on: device)
        await remove(random, on: device)
        try await write("message", on: device)
        type("typed", on: device)
        device.startFaults.hideLost = true
        await device.restart()
        device.app.storage.faults.withLock { ($0.hideLost, $0.hiddenLostReads, $0.lost) = (false, 1, true) }
        await remove(on: device)
        #expect(device.told.sorted() == ["first", "message", "typed"])
        #expect(stored(device) == ["first"])
        #expect(device.drafts == ["typed"])
        #expect(device.files.map(\.body) == ["message"] && device.files.map(\.failed) == [true])
        device.startFaults = .init()
        await device.restart()
        #expect(await until { device.told.sorted() == ["first", "message", "typed"] })
    }

    /// Sent again while the file could not be read.
    @Test func whatIsSentAgainBeforeTheReadStaysOut() async throws {
        let device = await started()
        try await write("again", on: device)
        try await write("other", on: device)
        await remove(on: device)
        await device.server.open(general)
        device.startFaults.hideLost = true
        await device.restart()
        #expect(device.told.isEmpty)
        _ = device.app.feed().send(" again ")
        await device.settle()
        device.app.storage.faults.withLock { $0.hideLost = false }
        device.app.session.outbox?.retryNotes()
        #expect(device.told == ["other"] && stored(device) == ["other"])
    }

    @Test func theLimitsHoldAfterALateRead() throws {
        let device = Device()
        let files = device.app.storage.files
        try files.saveLost(
            StoredLostTexts(
                accountId: World.ada, texts: [text("old", ago: Outbox.keptFor + 1)] + (1...50).map { text("\($0)") }))
        device.app.storage.faults.withLock { $0.hideLost = true }
        let lost = LostTexts(storage: device.app.storage, signIn: "s", accountID: World.ada)
        _ = lost.add([LostWork(text: text("new"))])
        device.app.storage.faults.withLock { $0.hideLost = false }
        #expect(lost.save())
        #expect(lost.shown.count == 50 && lost.shown.first?.text == "2" && lost.shown.last?.text == "new")
        #expect(try files.loadLost(of: World.ada)?.texts == lost.shown)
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

    /// The file of an earlier sign-in can be neither read nor deleted at the sign-out, and read later (review of #170).
    @Test func aSignOutCoversAnUnreadableFileOfAnEarlierSignIn() async throws {
        let device = await started()
        try await write("text", on: device)
        await remove(on: device)
        await device.app.forceOut()
        device.app.storage.faults.withLock { ($0.hideLost, $0.lost) = (true, true) }
        await device.app.signIn("ada")
        #expect(device.told.isEmpty)
        await device.app.signOut()
        device.app.storage.faults.withLock { $0 = .init() }
        #expect(stored(device) == ["text"])
        await device.app.signIn("ada")
        #expect(device.told.isEmpty && stored(device).isEmpty)
        await device.restart()
        #expect(device.told.isEmpty)
    }

    /// The server's yes comes after the session's end, and the text was told from memory only, or from the file.
    @Test(arguments: [false, true], [false, true]) func aLateYesReachesWhatIsGivenBack(refused: Bool, edited: Bool) async throws {
        let device = await started()
        await device.server.post("old", by: World.ada)
        let feed = device.app.feed()
        await feed.loadLatest()
        let gate: (arrived: Flag, release: Flag)
        if edited {
            let message = try #require(feed.timeline.first)
            feed.changes.beginEdit(message.id)
            let token = try #require(feed.changes.edit?.token)
            feed.setComposerText("text", editing: token)
            var row = await device.server.rows[0]
            row = OutboxServer.Row(seq: row.seq, channel: row.channel, author: row.author, key: row.key, body: "text")
            await device.server.stub("PATCH", 200, OutboxServer.wire(row).replacingOccurrences(of: #""version":1"#, with: #""version":2"#))
            gate = await device.server.gate("/messages/")
            Task { await feed.changes.save(token: token) }
        } else {
            gate = await device.server.gate("/api/channels/\(general)/messages$")
            _ = try #require(feed.send("text").id)
        }
        await gate.arrived.untilRaised()
        device.app.storage.faults.withLock { $0.lost = refused }
        await remove(on: device)
        #expect(device.told == ["text"])
        await device.app.forceOut()
        await gate.release.raise()
        #expect(await until { device.app.session.heardLost[World.ada]?.count == 1 })
        device.app.storage.faults.withLock { $0.lost = false }
        await device.app.signIn("ada")
        #expect(device.told.isEmpty && stored(device).isEmpty)
    }

    enum LateNo: CaseIterable { case stored, carried, unreadable, fromAnother, appEnded, neverRead, neverReadAndBack }

    /// A clear no after the session's end: the only request was refused, so "was not sent" is sure. It is a word to that person only.
    @Test(arguments: LateNo.allCases, [false, true]) func aLateNoReachesWhatIsGivenBack(how: LateNo, edited: Bool) async throws {
        let device = await started()
        if how == .neverRead || how == .neverReadAndBack {
            // Nor can the sign-in that sends it.
            device.startFaults.hideLost = true
            await device.restart()
            device.startFaults = .init()
            await device.app.directory.load(workspace: "team")
        }
        let feed = device.app.feed()
        let gate: (arrived: Flag, release: Flag)
        if edited {
            await device.server.post("old", by: World.ada)
            await feed.loadLatest()
            feed.changes.beginEdit(try #require(feed.timeline.first?.id))
            let token = try #require(feed.changes.edit?.token)
            feed.setComposerText("text", editing: token)
            await device.server.stub("PATCH", 403, #"{"statusCode":403,"code":"access.forbidden","message":"no"}"#)
            gate = await device.server.gate("/messages/")
            Task { await feed.changes.save(token: token) }
        } else {
            await device.server.fail([.refused], in: general)
            gate = await device.server.gate("/api/channels/\(general)/messages$")
            _ = try #require(feed.send("text").id)
        }
        await gate.arrived.untilRaised()
        device.app.storage.faults.withLock { $0.lost = how == .carried }
        await remove(on: device)
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
        await device.app.forceOut()
        if how == .fromAnother { await device.app.signIn("grace") }
        if how == .neverReadAndBack { await device.app.signIn("ada") }
        if how == .unreadable {
            device.app.storage.faults.withLock { $0.hideLost = true }
            await device.app.signIn("ada")
        }
        await gate.release.raise()
        try await Task.sleep(for: .milliseconds(50))
        if how == .fromAnother {
            #expect(device.told.isEmpty)
            await device.app.signOut()
        }
        device.app.storage.faults.withLock { ($0.lost, $0.hideLost) = (false, false) }
        // Only the device still knows.
        if how == .appEnded { await device.restart() }
        if how == .unreadable || how == .neverReadAndBack { device.app.session.outbox?.saveDrafts() } else { await device.app.signIn("ada") }
        #expect(device.told == ["text"])
        #expect(try lost(device).shown.map(\.mayBeSent) == [false])
        await device.restart()
        #expect(try lost(device).shown.map(\.mayBeSent) == [false])
    }

    /// Refused before the loss, in a sign-in that could not read the texts: still sure for the next one, whoever can read them by then.
    @Test(arguments: [false, true]) func aNoWhileTheTextsCannotBeReadIsPassedOn(readable: Bool) async throws {
        let device = await started()
        device.startFaults.hideLost = true
        await device.restart()
        device.startFaults = .init()
        await device.app.directory.load(workspace: "team")
        try await write("text", on: device)
        await remove(on: device)
        #expect(try lost(device).shown.map(\.mayBeSent) == [false])
        await device.app.forceOut()
        device.app.storage.faults.withLock { $0.hideLost = !readable }
        await device.app.signIn("ada")
        #expect(device.told == ["text"])
        #expect(try lost(device).shown.map(\.mayBeSent) == [false])
    }

    /// An earlier try had no clear answer: the late no proves nothing.
    @Test func aLateNoAfterAnUnclearTryIsNoProof() async throws {
        let device = await started()
        let id = try await write("text", on: device, fault: .answerLost)
        await device.server.fail([.refused], in: general)
        let gate = await device.server.gate("/api/channels/\(general)/messages$")
        #expect(device.app.session.outbox?.prepareRetry(id, in: general) == true)
        device.app.session.outbox?.startSending(in: general)
        await gate.arrived.untilRaised()
        await remove(on: device)
        await device.app.forceOut()
        await gate.release.raise()
        try await Task.sleep(for: .milliseconds(50))
        await device.app.signIn("ada")
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
    }

    /// The next sign-in tried it again, without a clear answer, before the loss: the no to the older try says nothing of that one.
    @Test func aLateNoSaysNothingOfANewerTry() async throws {
        let device = await started()
        await device.server.fail([.refused], in: general)
        let gate = await device.server.gate("/api/channels/\(general)/messages$")
        let id = try #require(device.app.feed().send("text").id)
        await gate.arrived.untilRaised()
        await device.app.forceOut()
        await device.app.signIn("ada")
        await device.app.directory.load(workspace: "team")
        #expect(device.app.session.outbox?.prepareRetry(id, in: general) == true)
        device.app.session.outbox?.noteFailed(id, URLError(.networkConnectionLost))
        await remove(on: device)
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
        await gate.release.raise()
        try await Task.sleep(for: .milliseconds(50))
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
    }

    /// The device kept the record of a told text and cannot read the texts at the next sign-in, so the person sends it again. The no
    /// to the older try says nothing of the newer one, which had no clear answer, whichever comes first.
    @Test(arguments: [false, true], [false, true]) func aLateNoDoesNotSettleANewerTry(noFirst: Bool, again: Bool) async throws {
        let device = await started()
        await device.server.fail([.refused], in: general)
        let gate = await device.server.gate("/api/channels/\(general)/messages$")
        let id = try #require(device.app.feed().send("text").id)
        await gate.arrived.untilRaised()
        device.app.storage.faults.withLock { ($0.delete, $0.revoke, $0.notes) = (true, true, true) }
        await remove(on: device)
        #expect(stored(device) == ["text"])
        await device.app.forceOut()
        device.app.storage.faults.withLock { $0 = .init() }
        device.app.storage.faults.withLock { $0.hideLost = true }
        await device.server.open(general)
        await device.app.signIn("ada")
        await device.app.directory.load(workspace: "team")
        #expect(device.app.unsent().map(\.clientMsgId) == [id])
        func no() async throws {
            await gate.release.raise()
            try await Task.sleep(for: .milliseconds(50))
        }
        if noFirst { try await no() }
        await device.server.fail([.unavailable], in: general)
        #expect(device.app.session.outbox?.prepareRetry(id, in: general) == true)
        device.app.session.outbox?.startSending(in: general)
        #expect(await until { device.app.unsent().map(\.delivery) == [.failed] })
        if !noFirst { try await no() }
        if again {
            // It is read only by the sign-in after that.
            await device.app.forceOut()
            device.app.storage.faults.withLock { $0.hideLost = false }
            await device.app.signIn("ada")
        } else {
            device.app.storage.faults.withLock { $0.hideLost = false }
            device.app.session.outbox?.saveDrafts()
        }
        #expect(try lost(device).shown.map(\.text) == ["text"])
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
        #expect(await device.server.bodies().isEmpty)
    }

    /// The same, and it was told as surely not sent: that is over with the newer try.
    @Test(arguments: [false, true]) func aNewerTryOfARefusedTextIsNotSure(again: Bool) async throws {
        let device = await started()
        let id = try await write("text", on: device)
        device.app.storage.faults.withLock { ($0.delete, $0.revoke, $0.notes) = (true, true, true) }
        await remove(on: device)
        #expect(try lost(device).shown.map(\.mayBeSent) == [false])
        await device.app.forceOut()
        device.app.storage.faults.withLock { $0 = .init() }
        device.app.storage.faults.withLock { $0.hideLost = true }
        await device.server.open(general)
        await device.app.signIn("ada")
        await device.app.directory.load(workspace: "team")
        await device.server.fail([.unavailable], in: general)
        #expect(device.app.session.outbox?.prepareRetry(id, in: general) == true)
        device.app.session.outbox?.startSending(in: general)
        #expect(await until { device.app.unsent().map(\.delivery) == [.failed] })
        if again { await device.app.forceOut() }
        device.app.storage.faults.withLock { $0.hideLost = false }
        if again { await device.app.signIn("ada") } else { device.app.session.outbox?.saveDrafts() }
        #expect(device.told == ["text"])
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
    }

    /// The device refuses to forget it at that moment: this run of the app still knows.
    @Test func aLateYesTheDeviceRefusesCountsToo() async throws {
        let device = await started()
        let gate = await device.server.gate("/api/channels/\(general)/messages$")
        _ = try #require(device.app.feed().send("text").id)
        await gate.arrived.untilRaised()
        await remove(on: device)
        await device.app.forceOut()
        device.app.storage.faults.withLock { $0.lost = true }
        await gate.release.raise()
        #expect(await until { device.app.session.heardLost[World.ada]?.count == 1 })
        #expect(stored(device) == ["text"])
        device.app.storage.faults.withLock { $0.lost = false }
        await device.app.signIn("ada")
        #expect(device.told.isEmpty && stored(device).isEmpty)
    }

    /// "Sign out" ends the outbox before the server has answered the logout; the yes to a message may come in between.
    @Test func aYesDuringTheSignOutIsTaken() async throws {
        let device = await started()
        let post = await device.server.gate("/api/channels/\(general)/messages$")
        let logout = await device.server.gate("/logout")
        _ = try #require(device.app.feed().send("text").id)
        await post.arrived.untilRaised()
        let task = Task { await device.app.signOut() }
        await logout.arrived.untilRaised()
        #expect(device.app.session.outbox != nil)
        await post.release.raise()
        #expect(await until { device.app.session.heardLost[World.ada]?.count == 1 })
        await logout.release.raise()
        await task.value
        await device.app.signIn("ada")
        #expect(device.told.isEmpty && stored(device).isEmpty)
    }

    /// The save of a reply's edit may be out when the session ends and its outbox goes.
    @Test func anEditOfAReplyStillHasWhomToTell() async throws {
        let device = await started()
        let composer = device.app.thread()
        weak var outbox = device.app.session.outbox
        await device.app.forceOut()
        #expect(await until { outbox == nil })
        #expect(composer.changes.lost != nil)
    }

    /// "Sign out" before the profile has come: the token says whose texts go.
    @Test func aSignOutBeforeTheProfileTakesWhatIsInMemory() async throws {
        let device = await started()
        try await write("text", on: device)
        device.app.storage.faults.withLock { $0.lost = true }
        await remove(on: device)
        await device.app.forceOut()
        await device.server.failProfile(true)
        let claims = Data(#"{"sub":"\#(World.ada)"}"#.utf8).base64EncodedString().replacingOccurrences(of: "=", with: "")
        await device.server.give(accessToken: "a.\(claims).s")
        await device.app.signIn("ada")
        #expect(device.app.session.outbox == nil)
        await device.app.signOut()
        await device.server.failProfile(false)
        device.app.storage.faults.withLock { $0.lost = false }
        await device.app.signIn("ada")
        await device.app.directory.load(workspace: "team")
        #expect(device.told.isEmpty && device.app.unsent().isEmpty)
    }

    // MARK: a full disk

    /// Nothing can be written, and files can be deleted; the access is back before the next start. What was told as lost is not sent
    /// by itself (the gate of #170).
    @Test(arguments: [false, true], [false, true]) func aFullDiskSendsNothingByItself(reply: Bool, sending: Bool) async throws {
        let device = await started()
        var gate: (arrived: Flag, release: Flag)?
        if sending { gate = await device.server.gate(reply ? "/replies" : "/api/channels/\(general)/messages$") }
        else if reply { await device.server.failReplies([.offline]) }
        else { await device.server.fail([.offline], in: general) }
        if reply { _ = device.app.reply("gone") } else { _ = try #require(device.app.feed().send("gone").id) }
        if let gate { await gate.arrived.untilRaised() } else {
            #expect(await until { device.app.everything(general).map(\.message.delivery) == [.failed] })
        }
        device.app.storage.faults.withLock { ($0.save, $0.revoke, $0.notes, $0.lost) = (true, true, true, true) }
        await remove(on: device)
        #expect(device.told == ["gone"])
        func posts() async -> Int { await device.server.posts.count + device.server.replyPosts.count }
        let before = await posts()
        await device.server.open(general)
        await device.restart()
        for _ in 0..<30 {
            device.clock.advance(by: .seconds(60))
            try await Task.sleep(for: .milliseconds(2))
        }
        #expect(await posts() == before)
        await gate?.release.raise()
    }

    /// The disk refused "failed" already when the refusal came: the record still says "sending", whatever this run knows.
    @Test(arguments: [false, true]) func aRecordThatMissedTheRefusalIsNotSent(reply: Bool) async throws {
        let device = await started()
        if reply { await device.server.failReplies([.refused]) } else { await device.server.fail([.refused], in: general) }
        let gate = await device.server.gate(reply ? "/replies" : "/api/channels/\(general)/messages$")
        if reply { _ = device.app.reply("gone") } else { _ = try #require(device.app.feed().send("gone").id) }
        await gate.arrived.untilRaised()
        fillDisk(device)
        await gate.release.raise()
        #expect(await until { device.app.everything(general).map(\.message.delivery) == [.failed] })
        await remove(on: device)
        #expect(device.told == ["gone"])
        try await nothingGoesAfterTheReturn(to: general, on: device)
    }

    /// Only the notes name the message: its record could not be read at the start. The device takes neither its text nor a mark.
    /// [late]: it can be read at the loss. If not, it was told as deleted.
    @Test(arguments: [false, true]) func aRecordNotReadAtTheStartIsNotSent(late: Bool) async throws {
        let device = await started()
        await device.server.fail([.offline], in: group)
        _ = try #require(device.app.feed(group).send("gone").id)
        #expect(await until { device.app.unsent(group).map(\.delivery) == [.failed] })
        device.app.session.outbox?.leaveBegan(group)
        device.startFaults.hide = true
        await device.restart(online: false)
        await device.app.session.refreshProfile()
        device.startFaults = .init()
        #expect(device.app.unsent(group).isEmpty)
        device.app.storage.faults.withLock { ($0.hide, $0.save, $0.revoke, $0.lost) = (!late, true, true, true) }
        await remove(group, on: device)
        #expect(device.told == [late ? "gone" : ""])
        try await nothingGoesAfterTheReturn(to: group, on: device)
    }

    enum Written: CaseIterable { case taken, takenWithAnError }

    /// Refused, and at rest on the device; a Retry has changed that, also when its write only seemed to fail.
    @Test(arguments: Written.allCases) func aRetriedRecordIsNotSentEither(written: Written) async throws {
        let device = await started()
        let id = try await write("gone", on: device)
        let gate = await device.server.gate("/api/channels/\(general)/messages$")
        device.app.storage.faults.withLock { $0.saveLate = written == .takenWithAnError }
        #expect(device.app.session.outbox?.prepareRetry(id, in: general) == true)
        device.app.session.outbox?.startSending(in: general)
        await gate.arrived.untilRaised()
        #expect(device.files.map(\.failed) == [false])
        fillDisk(device)
        await remove(on: device)
        #expect(device.told == ["gone"])
        try await nothingGoesAfterTheReturn(to: general, on: device)
        await gate.release.raise()
    }

    /// One that nothing sends by itself stays, also after a restart: the next loss tells it once more.
    @Test func aRecordAtRestStaysOnAFullDisk() async throws {
        let device = await started()
        try await write("kept", on: device)
        await device.restart()
        fillDisk(device)
        await remove(on: device)
        #expect(device.told == ["kept"] && device.files.map(\.body) == ["kept"])
        await device.restart()
        await remove(on: device)
        #expect(device.told == ["kept"] && stored(device) == ["kept"])
    }

    /// As above, but the device takes the record as failed: the text stays on it until it can be stored as told.
    @Test func aRecordNotReadAtTheStartKeepsItsText() async throws {
        let device = await started()
        await device.server.fail([.offline], in: group)
        _ = try #require(device.app.feed(group).send("kept").id)
        #expect(await until { device.app.unsent(group).map(\.delivery) == [.failed] })
        device.app.session.outbox?.leaveBegan(group)
        device.startFaults.hide = true
        await device.restart(online: false)
        await device.app.session.refreshProfile()
        device.startFaults = .init()
        device.app.storage.faults.withLock { ($0.hide, $0.lost) = (false, true) }
        await remove(group, on: device)
        #expect(device.told == ["kept"])
        #expect(device.files.map(\.body) == ["kept"] && device.files.allSatisfy { $0.failed && $0.retryAt == nil })
        await device.restart()
        await remove(group, on: device)
        #expect(device.told == ["kept"] && stored(device) == ["kept"])
    }

    /// "Sending" since the last run, and the disk takes nothing in this one.
    @Test func aRecordSendingSinceTheLastRunIsNotSent() async throws {
        let device = await started()
        let first = await device.server.gate("/api/channels/\(general)/messages$")
        _ = try #require(device.app.feed().send("gone").id)
        await first.arrived.untilRaised()
        let second = await device.server.gate("/api/channels/\(general)/messages$")
        (device.startFaults.save, device.startFaults.revoke) = (true, true)
        (device.startFaults.notes, device.startFaults.lost) = (true, true)
        await device.restart()
        device.startFaults = .init()
        await second.arrived.untilRaised()
        #expect(device.files.map(\.failed) == [false])
        await remove(on: device)
        #expect(device.told == ["gone"])
        try await nothingGoesAfterTheReturn(to: general, on: device)
        await first.release.raise()
        await second.release.raise()
    }

    private func fillDisk(_ device: Device) {
        device.app.storage.faults.withLock { ($0.save, $0.revoke, $0.notes, $0.lost) = (true, true, true, true) }
    }

    private func nothingGoesAfterTheReturn(to channel: String, on device: Device) async throws {
        func posts() async -> Int { await device.server.posts.count + device.server.replyPosts.count }
        let before = await posts()
        await device.server.open(channel)
        await device.restart()
        for _ in 0..<30 {
            device.clock.advance(by: .seconds(60))
            try await Task.sleep(for: .milliseconds(2))
        }
        #expect(await posts() == before)
    }

    /// A Retry goes out though the disk takes no word of it, and its answer is lost: after a restart "was not sent" is not sure.
    @Test(arguments: [false, true]) func aRetryOnAFullDiskIsNotForgotten(reply: Bool) async throws {
        let device = await started()
        if reply {
            await device.server.failReplies([.refused])
            _ = device.app.reply("text")
            #expect(await until { device.app.everything(general).map(\.message.delivery) == [.failed] })
        } else {
            try await write("text", on: device)
        }
        await device.restart()
        let id = try #require(device.app.everything(general).first?.message.clientMsgId)
        fillDisk(device)
        if reply {
            await device.server.failReplies([.answerLost])
            device.app.thread().retry(id)
        } else {
            await device.server.fail([.answerLost], in: general)
            #expect(device.app.session.outbox?.prepareRetry(id, in: general) == true)
            device.app.session.outbox?.startSending(in: general)
        }
        #expect(await until { await device.server.posts.count + device.server.replyPosts.count == 2 })
        await device.restart()
        await remove(on: device)
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
    }

    /// A device has them in "Application Support".
    @Test func theProofIsFoundInAFolderWithASpace() throws {
        let root = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let files = OutboxFiles(directory: root.appending(path: "Application Support").appending(path: "outbox"))
        var record = StoredMessage(
            clientMsgId: ClientMessageID.make(), channelId: general, authorId: World.ada, signIn: "k", body: "text",
            createdAt: .now, failed: true)
        record.isUnsent = true
        try files.save(record)
        #expect(files.load().map(\.isUnsent) == [true])
        try files.tidy()
        #expect(files.load().map(\.isUnsent) == [true])
    }

    /// What was refused while the lost texts could not be read is forgotten once it is sent again, also after they can be.
    @Test func aRefusalIsNotKeptOverANewerTry() async throws {
        let device = await started()
        device.startFaults.hideLost = true
        await device.restart()
        device.startFaults = .init()
        await device.app.directory.load(workspace: "team")
        let id = try await write("text", on: device)
        device.app.storage.faults.withLock { $0.hideLost = false }
        device.app.session.outbox?.saveDrafts()
        await device.server.fail([.answerLost], in: general)
        #expect(device.app.session.outbox?.prepareRetry(id, in: general) == true)
        device.app.session.outbox?.startSending(in: general)
        #expect(await until { await device.server.posts.count == 2 && device.app.unsent().map(\.delivery) == [.failed] })
        await remove(on: device)
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
        await device.app.forceOut()
        await device.app.signIn("ada")
        #expect(try lost(device).shown.map(\.mayBeSent) == [true])
    }

    /// The newer try is refused as clearly as the first (UL-1118): the next sign-in is as sure as this one.
    @Test func aNewerTryThatIsRefusedTooIsSure() async throws {
        let device = await started()
        device.startFaults.hideLost = true
        await device.restart()
        device.startFaults = .init()
        await device.app.directory.load(workspace: "team")
        let id = try await write("text", on: device)
        device.app.storage.faults.withLock { $0.hideLost = false }
        device.app.session.outbox?.saveDrafts()
        // More than one: each of them takes back the word of the one before.
        for count in 2...3 {
            await device.server.fail([.refused], in: general)
            #expect(device.app.session.outbox?.prepareRetry(id, in: general) == true)
            device.app.session.outbox?.startSending(in: general)
            #expect(await until { await device.server.posts.count == count && device.app.unsent().map(\.delivery) == [.failed] })
        }
        await remove(on: device)
        #expect(try lost(device).shown.map(\.mayBeSent) == [false])
        await device.app.forceOut()
        await device.app.signIn("ada")
        #expect(device.told == ["text"])
        #expect(try lost(device).shown.map(\.mayBeSent) == [false])
    }

    /// Refused in an earlier run: still sure, as the device has the proof. Also over a session that the server ended.
    @Test(arguments: [false, true], [false, true]) func aRefusalOfAnEarlierRunIsSure(reply: Bool, ended: Bool) async throws {
        let device = await started()
        if reply {
            await device.server.failReplies([.refused])
            _ = device.app.reply("text")
            #expect(await until { device.app.everything(general).map(\.message.delivery) == [.failed] })
        } else {
            try await write("text", on: device)
        }
        if ended {
            await device.app.forceOut()
            await device.app.signIn("ada")
        } else {
            await device.restart()
        }
        await remove(on: device)
        #expect(device.told == ["text"])
        #expect(try lost(device).shown.map(\.mayBeSent) == [false])
    }

    /// The same on the real files, whose record cannot be replaced.
    @Test func theProofGoesBeforeTheRecordIsReplaced() throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        let id = ClientMessageID.make()
        let path = directory.appending(path: "\(id).json").path(percentEncoded: false)
        defer {
            try? FileManager.default.setAttributes([.immutable: false], ofItemAtPath: path)
            try? FileManager.default.removeItem(at: directory)
        }
        let files = OutboxFiles(directory: directory)
        var record = StoredMessage(
            clientMsgId: id, channelId: general, authorId: World.ada, signIn: "k", body: "text", createdAt: .now, failed: true)
        record.isUnsent = true
        try files.save(record)
        #expect(files.load().map(\.isUnsent) == [true])
        // Nobody is signed in: it stays with its record.
        try files.tidy()
        #expect(files.load().map(\.isUnsent) == [true])
        try FileManager.default.setAttributes([.immutable: true], ofItemAtPath: path)
        record.isUnsent = nil
        #expect(throws: (any Error).self) { try files.save(record) }
        #expect(files.load().map(\.isUnsent) == [nil])
        try FileManager.default.setAttributes([.immutable: false], ofItemAtPath: path)
        record.isUnsent = true
        try files.save(record)
        try files.delete(id)
        #expect(try FileManager.default.contentsOfDirectory(atPath: directory.path(percentEncoded: false)).isEmpty)
    }

    // MARK: a leave

    /// What a leave hides takes no room from what is told: its 204 deletes it.
    @Test func hiddenTextsPushNothingOut() {
        let lost = LostTexts(storage: nil, signIn: "s", accountID: World.ada)
        func work(_ text: String, in id: String, at moment: Int) -> LostWork {
            LostWork(text: LostText(key: text, channelId: id, signIn: "s", text: text), writtenAt: moment)
        }
        _ = lost.add((0..<40).map { work("told \($0)", in: general, at: 1) })
        lost.leaveBegan(group, at: 10)
        _ = lost.add((0..<20).map { work("held \($0)", in: group, at: 5) })
        #expect(lost.shown.count == 40)
        lost.leaveEnded(group, at: 10, isLeft: false)
        #expect(lost.shown.count == 50 && lost.shown.first?.text == "told 10")
        lost.leaveBegan(group, at: 20)
        _ = lost.add((20..<40).map { work("held \($0)", in: group, at: 15) })
        lost.leaveEnded(group, at: 20, isLeft: true)
        #expect(lost.shown.count == 50 && lost.shown.first?.text == "told 10")
    }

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
        /// The app has heard that the server has these, and edits that it may have.
        var (confirmed, unclear) = (Set<String>(), Set<String>())
        /// At the last look.
        var (toldBefore, sentBefore) = (Set<String>(), Set<String>())
        /// What is on no disk, as that was full, ends with the app.
        func excuseFullDisk() {
            guard device.app.storage.faults.withLock({ $0.save }) else { return }
            let kept = Set(device.files.map(\.body) + device.drafts + stored(device) + stored(device, of: World.grace))
            for person in people.values {
                for text in person.waiting.keys where !kept.contains(text) {
                    person.waiting[text] = nil
                    person.open.insert(text)
                }
            }
        }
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
            switch Int.random(in: 0..<28, using: &rng) {
            case 26 where !isClosed && !dies:
                // Refused once; then a Retry on a full disk, whose answer is lost; then the app ends.
                let isReply = chance(50)
                log.append("full retry \(text) in \(channel.suffix(2)) \(isReply)")
                let faults = device.app.storage.faults.withLock { $0 }
                device.app.storage.faults.withLock { ($0.save, $0.revoke, $0.notes) = (false, false, false) }
                person.waiting[text] = channel
                if isReply { await device.server.failReplies([.refused]) } else { await device.server.fail([.refused], in: channel) }
                if isReply { _ = device.app.reply(text, in: channel) } else { _ = device.app.feed(channel).send(text) }
                await rest(device)
                if isReply { await device.server.failReplies([.answerLost]) } else { await device.server.fail([.answerLost], in: channel) }
                device.app.storage.faults.withLock { ($0.save, $0.revoke, $0.notes, $0.lost) = (true, true, true, true) }
                if let id = device.app.everything(channel).first(where: { $0.message.body == text })?.message.clientMsgId {
                    if isReply {
                        device.app.thread(channel).retry(id)
                    } else if device.app.session.outbox?.prepareRetry(id, in: channel) == true {
                        device.app.session.outbox?.startSending(in: channel)
                    }
                    _ = await until { await device.server.allPosts.filter { $0.body == text }.count > 1 }
                }
                excuseFullDisk()
                await device.restart()
                await device.server.heal()
                device.app.storage.faults.withLock { $0 = faults }
                if chance(70) { await remove(channel, on: device) }
            case 27 where !isClosed && !dies:
                // The session ends while the answer is on its way, which says no.
                let (lostFirst, isBack) = (chance(70), chance(50))
                log.append("late no \(text) in \(channel.suffix(2)) \(lostFirst) \(isBack)")
                await device.server.fail([.refused], in: channel)
                await device.server.hold(only: channel)
                _ = device.app.feed(channel).send(text)
                let isOut = await until { await device.server.isHolding || device.app.session.outbox?.busyChannels.isEmpty != false }
                if lostFirst { await remove(channel, on: device) }
                let wasTold = device.told.contains(text)
                await device.app.forceOut()
                if isBack {
                    await device.app.signIn(current)
                    await device.app.directory.load(workspace: "team")
                } else {
                    name = nil
                }
                await device.server.release()
                _ = await until { device.server.sends.withLock { $0.open.values.allSatisfy { $0 == 0 } } }
                try? await Task.sleep(for: .milliseconds(3))
                await device.server.heal()
                person.open.insert(text)
                if isOut, isBack, lostFirst, wasTold, let now = try lost(device).shown.first(where: { $0.text == text }) {
                    if now.mayBeSent { print("seed \(seed): \(log.joined(separator: "; ")) UNSURE") }
                    try #require(!now.mayBeSent)
                }
            case 25 where !isClosed && !dies:
                // The disk is full when the channel goes, and the text waits for its next try; then the access is back.
                let isReply = chance(50)
                log.append("full loss \(text) in \(channel.suffix(2)) \(isReply)")
                let faults = device.app.storage.faults.withLock { $0 }
                // Or it was full before the answer, a clear no, which the record then does not have.
                let isBefore = chance(50)
                let fault: OutboxServer.Fault = isBefore ? .refused : .offline
                if isReply { await device.server.failReplies([fault]) } else { await device.server.fail([fault], in: channel) }
                let gate = isBefore ? await device.server.gate(isReply ? "/replies" : "/api/channels/\(channel)/messages$") : nil
                if isReply { _ = device.app.reply(text, in: channel) } else { _ = device.app.feed(channel).send(text) }
                if let gate {
                    log.append("before")
                    _ = await until { await gate.arrived.raised > 0 || !device.app.isSending(in: channel) }
                    device.app.storage.faults.withLock { ($0.save, $0.revoke, $0.notes, $0.lost) = (true, true, true, true) }
                    await gate.release.raise()
                }
                _ = await until { device.app.everything(channel).contains { $0.message.body == text && $0.message.delivery == .failed } }
                device.app.storage.faults.withLock { ($0.save, $0.revoke, $0.notes, $0.lost) = (true, true, true, true) }
                await remove(channel, on: device)
                if device.told.contains(text) { toldBefore.insert(text) }
                await device.server.heal()
                await device.server.open(channel)
                excuseFullDisk()
                await device.restart()
                device.app.storage.faults.withLock { $0 = faults }
                for _ in 0..<15 {
                    device.clock.advance(by: .seconds(60))
                    try? await Task.sleep(for: .milliseconds(1))
                }
            case 24:
                let isFull = !device.app.storage.faults.withLock { $0.save }
                log.append("full \(isFull)")
                device.app.storage.faults.withLock { ($0.save, $0.revoke, $0.notes, $0.lost) = (isFull, isFull, isFull, isFull) }
            case 20 where !dies:
                log.append("late file")
                device.startFaults.hideLost = true
                excuseFullDisk()
                await device.restart()
                device.startFaults.hideLost = false
            case 21 where !dies:
                log.append("file readable")
                // Maybe only after one more try.
                let tries = chance(50) ? 1 : 0
                device.app.storage.faults.withLock { ($0.hideLost, $0.hiddenLostReads) = (false, tries) }
            case 22 where !isClosed && !dies:
                // The session ends while the answer is on its way, which says yes.
                let lostFirst = chance(70)
                log.append("late yes \(text) in \(channel.suffix(2)) \(lostFirst)")
                await device.server.hold(only: channel)
                _ = device.app.feed(channel).send(text)
                _ = await until { await device.server.isHolding || device.app.session.outbox?.busyChannels.isEmpty != false }
                if lostFirst { await remove(channel, on: device) }
                await device.app.forceOut()
                let isBack = chance(50)
                if isBack {
                    await device.app.signIn(current)
                    await device.app.directory.load(workspace: "team")
                } else {
                    name = nil
                }
                await device.server.release()
                _ = await until { device.server.sends.withLock { $0.open.values.allSatisfy { $0 == 0 } } }
                // The answer is heard a moment after it has come.
                for _ in 0..<20 { await Task.yield() }
                try? await Task.sleep(for: .milliseconds(2))
                person.open.insert(text)
                // Where the device refused to forget it, only this run of the app knows.
                if lostFirst, !stored(device, of: current == "ada" ? World.ada : World.grace).contains(text) {
                    confirmed.insert(text)
                }
            case 23 where !isClosed && !dies:
                // Two texts, saved in turn.
                let texts = [text, text + "b"]
                await device.server.post("old", in: channel, by: current == "ada" ? World.ada : World.grace)
                let feed = device.app.feed(channel)
                await feed.loadLatest()
                guard feed.changes.edit == nil, let id = feed.timeline.last(where: { $0.body == "old" })?.id else { break }
                feed.changes.beginEdit(id)
                guard let token = feed.changes.edit?.token else { break }
                var last = ""
                for _ in 0..<Int.random(in: 1...3, using: &rng) {
                    let (next, status) = (texts.randomElement(using: &rng)!, [429, 503, 403].randomElement(using: &rng)!)
                    log.append("save \(next) \(status) in \(channel.suffix(2))")
                    feed.setComposerText(next, editing: token)
                    await device.server.stub("PATCH", status, #"{"statusCode":\#(status),"code":"access.forbidden","message":"no"}"#)
                    _ = await feed.changes.save(token: token)
                    await device.server.unstub()
                    if status == 503 { unclear.insert(next) }
                    last = next
                }
                if chance(70), feed.changes.edit?.pressed?.text == last {
                    await remove(channel, on: device)
                    log.append("remove \(channel.suffix(2))")
                    // An edit is in no other file: told from memory only, it goes with the app.
                    if stored(device, of: current == "ada" ? World.ada : World.grace).contains(last) {
                        person.waiting[last] = channel
                    } else {
                        person.open.insert(last)
                        try #require(device.told.contains(last))
                    }
                } else {
                    feed.changes.cancelEdit()
                }
            case 0...4 where !isClosed:
                log.append("send \(text) in \(channel.suffix(2))")
                let faults: [OutboxServer.Fault?] = [nil, .refused, .answerLost, .invalid, .unavailable]
                let fault = faults.randomElement(using: &rng)!
                if let fault { await device.server.fail([fault], in: channel) }
                person.waiting[text] = channel
                // On a full disk the text stays in its field, which this test does not have.
                if device.app.feed(channel).send(text).id == nil { person.waiting[text] = nil }
                if chance(70) { await rest(device) }
                if fault != nil { await device.server.heal() }
            case 5...6 where !isClosed:
                log.append("reply \(text) in \(channel.suffix(2))")
                if chance(60) { await device.server.failReplies([.refused]) }
                person.waiting[text] = channel
                // The person types over what could not go out.
                let old = device.app.thread(channel).draft
                if person.waiting.removeValue(forKey: old) != nil { person.open.insert(old) }
                _ = device.app.reply(text, in: channel)
                // One that could not go out is a draft.
                device.app.session.outbox?.saveDrafts()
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
                let isRefused = device.app.storage.faults.withLock { $0.lost || $0.hideLost || $0.hiddenLostReads > 0 }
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
                excuseFullDisk()
                await device.restart()
            } else if name != nil, chance(15) {
                log.append("restart")
                excuseFullDisk()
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
                if let drafts = device.app.session.outbox?.drafts {
                    here.insert(drafts.text(at: DraftPlace(channelID: channel)))
                    // A reply that could not be sent stays in its field.
                    for root in World.roots { here.insert(drafts.text(at: DraftPlace(channelID: channel, rootID: root))) }
                }
            }
            // What a loss could not store is still in its record or draft.
            here.formUnion(device.files.map(\.body) + device.drafts)
            // Nor is what the app cannot read yet.
            here.formUnion(stored(device, of: current == "ada" ? World.ada : World.grace))
            let missing = person.waiting.keys.filter { !here.contains($0) }
            let isRight =
                told.count == Set(told).count && told.allSatisfy { $0.hasPrefix(current) } && person.done.isDisjoint(with: told)
                && confirmed.isDisjoint(with: told) && texts.allSatisfy { $0.mayBeSent || !unclear.contains($0.text) }
                // Nothing that is told goes out by itself.
                && sent.subtracting(sentBefore).isDisjoint(with: toldBefore)
                && missing.isEmpty && texts.allSatisfy { $0.mayBeSent || !sent.contains($0.text) }
            if !isRight { print("seed \(seed): \(log.joined(separator: "; "))\nTOLD \(told) MISSING \(missing) DONE \(person.done) SENT \(sent)") }
            try #require(isRight)
            (toldBefore, sentBefore) = (toldBefore.union(told), sent)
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
