import Foundation
import Testing

@testable import AppCore

/// UL-809: an unsent message survives the end of the app and a change of workspace, and nothing
/// else.
@MainActor
struct StoredOutboxTests {
    // MARK: written before it is sent

    @Test func aMessageIsOnTheDeviceBeforeItsRequestGoesOut() async throws {
        let device = await Device.started()
        let feed = device.app.feed()
        let id = try #require(feed.enqueue("first"))
        #expect(device.files.map(\.clientMsgId) == [id])
        #expect(await device.server.posts.isEmpty)
        await feed.deliver(id)
        #expect(await device.server.bodies() == ["first"])
        #expect(device.files.isEmpty)
        #expect(feed.timeline.map(\.clientMsgId) == [id])
    }

    /// Also when the write fails only after the record is there.
    @Test(arguments: [false, true]) func aMessageThatCannotBeStoredIsNeitherSentNorShown(late: Bool) async {
        let device = await Device.started()
        device.app.storage.faults.withLock { if late { $0.saveLate = true } else { $0.save = true } }
        let feed = device.app.feed()
        feed.draft = "full disk"
        #expect(feed.send(feed.prepareDraftForSend()) == .notStored)
        #expect(feed.draft == "full disk")
        #expect(feed.outbox.isEmpty)
        #expect(device.files.isEmpty)
        // The user can still send it.
        #expect(feed.send(feed.prepareDraftForSend(), evenIfNotStored: true).id != nil)
        await device.settle()
        #expect(await device.server.bodies() == ["full disk"])
        await device.restart()
        await device.settle()
        #expect(await device.server.posts.count == 1)
    }

    // MARK: after a restart

    /// Two channels of one workspace and one of another, none of them opened. Each channel sends one
    /// request at a time, and no channel waits for another (UL-822).
    @Test func whatWasNotSentGoesOutAfterARestartOnceInOrder() async {
        let device = await Device.started()
        var ids: [String] = []
        for number in 0..<12 {
            ids.append(device.app.feed([World.general, World.random][number % 2]).enqueue("\(number)") ?? "")
        }
        await device.app.directory.load(workspace: "side")
        ids.append(device.app.feed(World.side).enqueue("elsewhere") ?? "")
        await device.server.allow(5)

        await device.restart()
        #expect(device.app.unsent().map(\.delivery).allSatisfy { $0 == .sending })
        await device.settle()
        #expect(await device.server.bodies() == ["0", "2", "4", "6", "8", "10"])
        #expect(await device.server.bodies(in: World.random) == ["1", "3", "5", "7", "9", "11"])
        #expect(await device.server.bodies(in: World.side) == ["elsewhere"])
        #expect(await Set(device.server.rows.map(\.key)) == Set(ids))
        #expect(await device.server.mostAtOnceInAChannel == 1)
        #expect(await device.server.mostAtOnce <= 3)
        #expect(device.files.isEmpty)
    }

    /// The answer was lost with the app: the message is sent again, and the server has it once.
    @Test func aMessageInFlightWhenTheAppEndedIsSentAgain() async {
        let device = await Device.started()
        await device.server.hold()
        let id = device.app.feed().send("in flight").id
        #expect(await eventually { await device.server.isHolding })

        await device.restart()
        // The page has it already, and the request is out again: one row.
        let feed = device.app.feed()
        #expect(feed.outbox.map(\.delivery) == [.sending])
        await feed.loadLatest()
        #expect(feed.timeline.map(\.clientMsgId) == [id])
        #expect(feed.timeline.map(\.delivery) == [.sent])
        #expect(device.files.isEmpty)
        await device.server.release()
        #expect(await until { device.app.session.outbox?.busyChannels.isEmpty == true })
        #expect(feed.timeline.map(\.clientMsgId) == [id])
        #expect(await device.server.bodies() == ["in flight"])
    }

    @Test func aFailedMessageStaysFailedUntilItIsRetriedOrRemoved() async throws {
        let device = await Device.started()
        await device.server.fail(.unavailable, .unavailable)
        let retried = try #require(device.app.feed().enqueue("retried"))
        await device.app.feed().deliver(retried)
        let removed = try #require(device.app.feed().enqueue("removed"))
        await device.app.feed().deliver(removed)

        await device.restart()
        await device.settle()
        #expect(device.app.feed().outbox.map(\.delivery) == [.failed, .failed])
        #expect(await device.server.rows.isEmpty)
        device.app.feed().discard(removed)
        // The app ends while the retry is out: it was no longer a failed one.
        #expect(device.app.feed().prepareRetry(retried))

        await device.restart()
        await device.settle()
        #expect(await device.server.rows.map(\.key) == [retried])
        #expect(device.app.feed().outbox.isEmpty)
        #expect(device.files.isEmpty)
    }

    /// Started without a network: the profile, and with it the owner of the messages, comes later.
    @Test func theFirstConnectionAfterAnOfflineStartSendsThem() async {
        let device = await Device.started()
        _ = device.app.feed().enqueue("written before")
        await device.server.failProfile(true)
        await device.restart()
        #expect(device.app.session.user == nil)
        await device.server.failProfile(false)
        await device.app.realtime.connect()
        #expect(await eventually { await device.server.bodies() == ["written before"] })
    }

    /// Nobody is waiting for it: the reader stays in the part of the history they opened.
    @Test func aMessageOfAnEarlierRunDoesNotMoveTheReader() async {
        let device = await Device.started()
        for number in 1...5 { await device.server.post("\(number)") }
        _ = device.app.feed().enqueue("earlier")
        await device.server.hold()
        await device.restart()
        let feed = device.app.feed()
        #expect(await feed.jumpTo(seq: 2))
        #expect(await eventually { await device.server.isHolding })
        await device.server.release()
        await device.settle()
        await feed.followUp?.value
        #expect(feed.messages.map(\.body) == ["2"])
        #expect(feed.hasNewer)
        #expect(feed.outbox.isEmpty)
    }

    /// A connection that fails for the first one must not let the others overtake it. An answer about
    /// one message says nothing about the rest.
    @Test(arguments: [OutboxServer.Fault.offline, .unavailable, .answerLost, .cancelled])
    func nothingOvertakesAMessageThatCouldNotBeSent(fault: OutboxServer.Fault) async {
        let device = await Device.started()
        for body in ["one", "two", "three"] { _ = device.app.feed().enqueue(body) }
        await device.server.fail(fault)
        await device.restart()
        await device.settle()
        #expect(device.app.unsent().map(\.delivery) == [.failed, .failed, .failed])
        #expect(await device.server.posts.count == 1)
        for message in device.app.unsent() { device.app.feed().retry(message.clientMsgId) }
        await device.settle()
        #expect(await device.server.bodies() == ["one", "two", "three"])
    }

    @Test func aRefusedMessageDoesNotStopTheOthers() async {
        let device = await Device.started()
        for body in ["refused", "accepted"] { _ = device.app.feed().enqueue(body) }
        _ = device.app.feed(World.random).enqueue("no channel")
        await device.server.fail([.refused], in: World.general)
        await device.server.close(World.random)
        await device.restart()
        await device.settle()
        #expect(device.app.unsent().map(\.body) == ["refused"])
        #expect(device.app.unsent(World.random).map(\.delivery) == [.failed])
        #expect(await device.server.bodies() == ["accepted"])
    }

    // MARK: confirmed by a page or an event

    /// Only the author's own copy confirms: the key alone is known to everybody who read it.
    @Test func aLiveCopyConfirmsOnlyItsAuthorsMessage() async throws {
        let device = await Device.started()
        let feed = device.app.feed()
        await feed.loadLatest()
        await device.server.fail(.answerLost)
        let id = try #require(feed.enqueue("mine"))
        await device.server.post("theirs", key: id)
        await device.app.realtime.handle(device.server.event(device.server.rows[0]))
        #expect(feed.outbox.map(\.clientMsgId) == [id])
        await feed.deliver(id)
        #expect(feed.outbox.map(\.delivery) == [.failed])
        await device.app.realtime.handle(device.server.event(device.server.rows[1]))
        #expect(feed.outbox.isEmpty)
        #expect(device.files.isEmpty)
    }

    /// The record could not be deleted: after a restart the same answer comes, and it goes.
    @Test func aConfirmedMessageWhoseRecordStayedIsNotDoubled() async {
        let device = await Device.started()
        device.app.storage.faults.withLock { $0.delete = true }
        device.app.feed().send("once")
        await device.settle()
        #expect(device.app.feed().outbox.isEmpty)
        #expect(device.files.count == 1)
        await device.restart()
        await device.settle()
        #expect(await device.server.bodies() == ["once"])
        #expect(device.files.isEmpty)
    }

    /// Neither marked nor deleted, it would be back after a restart: it stays, and the user is told.
    @Test func aFailedMessageThatCannotBeRemovedStaysInSight() async throws {
        let device = await Device.started()
        await device.server.fail(.refused)
        let id = try #require(device.app.feed().enqueue("stuck"))
        await device.app.feed().deliver(id)
        device.app.storage.faults.withLock { $0.delete = true; $0.revoke = true }
        #expect(!device.app.feed().discard(id))
        #expect(device.app.feed().outbox.map(\.clientMsgId) == [id])
        device.app.storage.faults.withLock { $0 = .init() }
        #expect(device.app.feed().discard(id))
        #expect(device.app.feed().outbox.isEmpty)
        #expect(device.files.isEmpty)
    }

    /// UL-822: the mark alone is enough. The record goes with the next start, unsent.
    @Test func aFailedMessageWhoseRecordCannotBeDeletedIsStillRemoved() async throws {
        let device = await Device.started()
        await device.server.fail(.refused)
        let id = try #require(device.app.feed().enqueue("stuck"))
        await device.app.feed().deliver(id)
        device.app.storage.faults.withLock { $0.delete = true }
        #expect(device.app.feed().discard(id))
        #expect(device.app.feed().outbox.isEmpty)
        #expect(device.files.map(\.clientMsgId) == [id])
        await device.restart()
        await device.settle()
        #expect(device.app.unsent().isEmpty)
        #expect(device.files.isEmpty)
        #expect(await device.server.rows.isEmpty)
        #expect((try? device.app.storage.loadRevoked())??.clientMsgIds == [])
    }

    // MARK: workspaces, channels, accounts

    @Test func anotherWorkspaceLosesNothing() async throws {
        let device = await Device.started()
        // Refused: not sent again by itself (UL-822) while the other channel settles.
        await device.server.fail([.refused], in: World.general)
        let failed = try #require(device.app.feed().enqueue("failed"))
        await device.app.feed().deliver(failed)
        await device.server.hold()
        let sending = device.app.feed(World.random).send("sending").id
        let late = device.app.feed(World.random).send("behind it").id
        #expect(await eventually { await device.server.isHolding })

        await device.app.directory.load(workspace: "side")
        #expect(device.app.feed(World.side).outbox.isEmpty)
        await device.server.release()
        await device.settle()
        #expect(await device.server.rows(in: World.random).map(\.key) == [sending, late])
        #expect(await device.server.rows(in: World.side).isEmpty)

        await device.app.directory.load(workspace: "team")
        #expect(device.app.feed().outbox.map(\.clientMsgId) == [failed])
        device.app.feed().retry(failed)
        await device.settle()
        #expect(await device.server.bodies() == ["failed"])
    }

    /// Removed for good; the access may come back, the message does not.
    @Test(arguments: [false, true]) func aRemovedChannelTakesItsMessages(afterRestart: Bool) async {
        let device = await Device.started()
        await device.server.fail(.unavailable)
        device.app.feed().send("gone")
        await device.settle()
        _ = device.app.feed(World.random).enqueue("stays")
        if afterRestart { await device.restart() }
        await device.server.close(World.general)
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(World.general.uppercased())"]}]"#)!)
        #expect(!device.files.contains { $0.channelId == World.general })
        await device.server.open(World.general)
        await device.restart()
        await device.settle()
        #expect(device.app.feed().outbox.isEmpty)
        #expect(await device.server.rows.map(\.body) == ["stays"])
    }

    /// By the person. What the end by the server leaves is in `SessionEndTests`.
    @Test(arguments: ["ada", "grace"])
    func nothingOutlivesTheSignIn(next: String) async throws {
        let device = await Device.started()
        await device.server.fail(.offline)
        let failed = try #require(device.app.feed().send("failed").id)
        await device.settle()
        await device.server.hold()
        device.app.feed(World.random).send("in flight")
        _ = device.app.feed(World.random).send("behind it")
        #expect(await eventually { await device.server.isHolding })
        let old = device.app.feed()

        await device.app.endSession(forced: false)
        // The old screen is still there for a moment, also after the next sign-in.
        for signedIn in [false, true] {
            if signedIn { await device.app.signIn(next) }
            #expect(old.outbox.isEmpty)
            #expect(old.send("from the old screen") == .refused)
            old.retry(failed)
            old.discard(failed)
            #expect(device.files.isEmpty)
        }
        device.app.signedOut()
        await device.server.release()
        await quiet(rounds: 5)
        await device.app.directory.load(workspace: "team")
        #expect(device.app.feed().outbox.isEmpty && device.app.feed(World.random).outbox.isEmpty)
        #expect(device.files.isEmpty)
        await device.restart()
        await device.settle()
        #expect(await device.server.posts.map(\.body) == ["failed", "in flight"])
        #expect(await device.server.posts.allSatisfy { $0.author == World.ada })
    }

    /// The sign-out marked the message, and the disk failed to delete it.
    @Test(arguments: ["ada", "grace"]) func aSignInStartsWithoutTheLeftoversOfTheLastOne(next: String) async {
        let device = await Device.started()
        _ = device.app.feed().enqueue("left over")
        device.app.storage.faults.withLock { $0.wipe = true; $0.delete = true }
        await device.app.signOut()
        #expect(device.files.count == 1)
        await device.restart()
        await device.app.signIn(next)
        await device.settle()
        #expect(device.app.unsent().isEmpty)
        #expect(device.files.isEmpty)
        #expect(await device.server.posts.isEmpty)
    }

    /// It waits for that person (UL-875).
    @Test func aRecordOfAnotherAccountStaysUnseen() async throws {
        let device = await Device.started()
        try device.app.storage.save(
            StoredMessage(
                clientMsgId: ClientMessageID.make(), channelId: World.general, authorId: World.grace, body: "hers",
                createdAt: .now, failed: false))
        await device.restart()
        await device.settle()
        #expect(device.app.unsent().isEmpty)
        #expect(device.files.map(\.body) == ["hers"])
        #expect(await device.server.posts.isEmpty)
    }

    // MARK: the files

    /// A damaged file, one of a newer version and one under another name hide nothing and stay until the
    /// session ends. The newer one stays after it too: whose it is is not known here (UL-875).
    @Test func oneBadRecordDoesNotHideTheOthers() async throws {
        let device = await Device.started()
        _ = device.app.feed().enqueue("good")
        let good = try #require(try FileManager.default.contentsOfDirectory(
            at: device.directory, includingPropertiesForKeys: nil).first { $0.pathExtension == "json" })
        let data = try Data(contentsOf: good)
        func put(_ name: String, _ data: Data) throws { try data.write(to: device.directory.appending(path: name)) }
        try put("cut.json", data.prefix(20))
        try put("empty.json", Data())
        try put("renamed.json", data)
        let newer = ClientMessageID.make()
        try put("\(newer).json", Data(
            String(decoding: data, as: UTF8.self)
                .replacingOccurrences(of: good.deletingPathExtension().lastPathComponent, with: newer)
                .replacingOccurrences(of: #""version":1"#, with: #""version":4"#).utf8))
        #expect(device.files.map(\.body) == ["good"])

        await device.restart()
        await device.settle()
        #expect(await device.server.bodies() == ["good"])
        // The three, the newer one and the marks.
        #expect(try FileManager.default.contentsOfDirectory(atPath: device.directory.path(percentEncoded: false)).count == 5)
        await device.app.signOut()
        #expect(Set(try FileManager.default.contentsOfDirectory(atPath: device.directory.path(percentEncoded: false)))
            == ["\(newer).json", "revoked.marks"])
    }

    @Test func aFileHoldsOnlyWhatIsNeededAndStaysOutOfBackups() async throws {
        let device = await Device.started()
        _ = device.app.feed().enqueue("hi")
        let file = try #require(try FileManager.default.contentsOfDirectory(
            at: device.directory, includingPropertiesForKeys: nil).first { $0.pathExtension == "json" })
        let fields = try #require(try JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
        #expect(Set(fields.keys) == [
            "version", "clientMsgId", "channelId", "authorId", "signIn", "body", "createdAt", "failed", "afterSeq",
            "workspace",
        ])
        #expect(try device.directory.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
    }

    /// The request after a restart is the one written: mentions, emoji and line ends included.
    @Test func theBodySurvivesExactly() async {
        let device = await Device.started()
        let feed = device.app.feed()
        feed.draft = "@Grace, @here \u{1F469}\u{200D}\u{1F4BB} \"quoted\" \\ /\r\n\tПривет\u{0}."
        feed.recordMentionPick(label: "Grace", userId: World.grace)
        feed.recordMentionPick(label: mentionHerePickID, userId: mentionHerePickID)
        let body = feed.prepareDraftForSend()
        #expect(body.contains("<@\(World.grace)>") && body.contains("<!here>"))
        let written = feed.enqueue(body)
        await device.restart()
        await device.settle()
        #expect(await device.server.posts.map(\.body) == [body])
        #expect(await device.server.posts.map(\.key) == [written])
    }

    /// The clock went back between two messages.
    @Test func theOrderDoesNotDependOnTheClock() async throws {
        let device = await Device.started()
        try device.app.storage.save(
            StoredMessage(
                clientMsgId: ClientMessageID.make(), channelId: World.general, authorId: World.ada,
                signIn: device.app.tokens.session?.key, body: "first", createdAt: .now.addingTimeInterval(86_400),
                failed: false))
        // The send limit keeps all three on the device until the last start.
        await device.server.allow(0)
        await device.restart()
        for body in ["second", "third"] { _ = device.app.feed().enqueue(body) }
        await device.restart()
        await device.settle()
        #expect(await device.server.bodies() == ["first", "second", "third"])
    }

    // MARK: the end of the app between any two steps

    /// Two messages sent, one that fails and is retried, one that fails and is removed. The app ends
    /// before step 0, 1, 2… of it, and once more during the next start.
    @Test func theAppMayEndBetweenAnyTwoSteps() async throws {
        var ended = 0
        for steps in 0..<60 {
            let device = await Device.started()
            let app = device.app!
            let feed = app.feed()
            app.life.end(after: steps)
            var sent: [String] = []
            var removed: String?
            func send(_ body: String) -> String? {
                // Once the app is over nobody is told anything: what counts is the record.
                let id = feed.send(body).id
                if let id { sent.append(id) }
                return id
            }
            _ = send("one")
            _ = send("two")
            await device.settle()
            await device.server.fail(.unavailable)
            let third = send("three")
            await device.settle()
            if let third, !app.life.over { feed.retry(third) }
            await device.settle()
            await device.server.heal()
            await device.server.fail(.offline)
            let fourth = send("four")
            await device.settle()
            if let fourth, !app.life.over {
                feed.discard(fourth)
                if app.unsent().isEmpty { removed = fourth }
            }
            let over = app.life.over
            await device.server.heal()
            if over { ended += 1 }

            for next in [steps % 5, nil] {
                await device.restart(stepsLeft: next)
                await device.settle()
            }
            let rows = await device.server.rows.map(\.key)
            let visible = device.app.unsent().map(\.clientMsgId)
            #expect(Set(rows).count == rows.count)
            #expect(Set(rows + visible) == Set(sent).subtracting([removed].compactMap { $0 }), "ended before step \(steps)")
            #expect(Set(rows).isDisjoint(with: visible))
            #expect(rows.filter(Set(sent.prefix(2)).contains) == Array(sent.prefix(2)))
            #expect(device.files.map(\.clientMsgId) == visible)
            if !over { break }
        }
        #expect(ended > 12 && ended < 60)
    }
}
