import Foundation
import Testing

@testable import AppCore

/// UL-822: what is left of the outbox after UL-809. The app sends again by itself, as Android does,
/// waits as long as the server says and gives up after a bounded number of tries; nothing goes to a
/// channel taken away or from another sign-in.
@MainActor
struct OutboxRetryTests {
    // MARK: the send limit

    /// A short wait is waited out with the message still on its way.
    @Test func aShortLimitWaitsAsLongAsTheServerSays() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":7000"#, header: "7")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.clock.waiting == 1 })
        #expect(device.app.feed().outbox.map(\.delivery) == [.sending])
        device.clock.advance(by: .milliseconds(6_999))
        await quiet(rounds: 5)
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .milliseconds(1))
        #expect(await eventually { await device.server.rows.map(\.key) == [id] })
    }

    /// A long one shows the message failed, so the user may retry or remove it, and the app sends it
    /// once the wait is over.
    @Test func aLongLimitLeavesTheChoiceAndRetriesAfterIt() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":60000"#, header: "60")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        device.clock.advance(by: .seconds(59))
        await quiet(rounds: 5)
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(1))
        #expect(await eventually { await device.server.rows.map(\.key) == [id] })
        #expect(device.app.feed().outbox.isEmpty)
    }

    /// Only the header names the wait.
    @Test func theRetryAfterHeaderIsHonoured() async throws {
        let device = await Device.started()
        await device.server.limit(body: "", header: "30")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        // Not the backoff of 10 s.
        device.clock.advance(by: .seconds(29))
        await quiet(rounds: 5)
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(1))
        #expect(await eventually { await device.server.rows.map(\.key) == [id] })
    }

    /// Longer than a day: no timer, the user decides.
    @Test func aWaitLongerThanADayIsLeftToTheUser() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":172800000"#, header: "172800")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        #expect(device.clock.waiting == 0)
        device.clock.advance(by: .seconds(3 * 86_400))
        await quiet(rounds: 5)
        #expect(await device.server.posts.count == 1)
        device.app.feed().retry(id)
        #expect(await eventually { await device.server.rows.map(\.key) == [id] })
    }

    /// A limit that never lifts is asked eight times, then the user decides.
    @Test func theLimitIsAskedABoundedNumberOfTimes() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":5000"#, header: "5")
        await device.server.allow(0)
        let id = try #require(device.app.feed().send("never").id)
        for _ in 0..<20 {
            if device.app.feed().outbox.first?.delivery == .failed, device.clock.waiting == 0 { break }
            _ = await until { device.clock.waiting > 0 || device.app.feed().outbox.first?.delivery == .failed }
            device.clock.advance(by: .seconds(5))
            await quiet(rounds: 2)
        }
        #expect(device.app.feed().outbox.map(\.delivery) == [.failed])
        #expect(await device.server.posts.count == Outbox.maxAttempts)
        await device.server.allow(5)
        device.app.feed().retry(id)
        #expect(await eventually { await device.server.rows.map(\.key) == [id] })
    }

    // MARK: retried without the user

    /// As on Android: offline or a 5xx, the app tries again with a growing pause, in order.
    @Test(arguments: [OutboxServer.Fault.offline, .unavailable])
    func aMessageThatCouldNotGoOutIsSentAgainByItself(fault: OutboxServer.Fault) async throws {
        let device = await Device.started()
        await device.server.fail([fault, fault], in: World.general)
        let first = try #require(device.app.feed().send("first").id)
        let second = try #require(device.app.feed().send("second").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed, .failed] })
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(10))
        #expect(await eventually { await device.server.posts.count == 2 })
        #expect(await until { device.clock.waiting == 1 })
        // Twice as long the second time.
        device.clock.advance(by: .seconds(19))
        await quiet(rounds: 5)
        #expect(await device.server.posts.count == 2)
        device.clock.advance(by: .seconds(1))
        #expect(await eventually { await device.server.rows.map(\.key) == [first, second] })
        #expect(device.app.feed().outbox.isEmpty && device.files.isEmpty)
    }

    /// Eight tries in about twenty minutes, then the message stays failed until the user retries.
    @Test func theAppGivesUpAfterABoundedNumberOfTries() async throws {
        let device = await Device.started()
        await device.server.fail(Array(repeating: .unavailable, count: 20), in: World.general)
        _ = try #require(device.app.feed().send("down").id)
        var waited: Duration = .zero
        for _ in 0..<200 {
            guard await until({ device.clock.waiting > 0 }) else { break }
            device.clock.advance(by: .seconds(10))
            waited += .seconds(10)
            await quiet(rounds: 2)
        }
        #expect(await device.server.posts.count == Outbox.maxAttempts)
        #expect(device.app.feed().outbox.map(\.delivery) == [.failed])
        #expect(waited >= .seconds(1_270) && waited <= .seconds(1_300))
    }

    /// A refusal is about the message: the app does not send it again by itself.
    @Test func aRefusedMessageIsNotRetriedByItself() async throws {
        let device = await Device.started()
        await device.server.fail([.refused], in: World.general)
        _ = try #require(device.app.feed().send("refused").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        #expect(device.clock.waiting == 0)
    }

    // MARK: channels

    /// A failure in one channel leaves the others alone.
    @Test func aFailureInOneChannelDoesNotTouchAnother() async throws {
        let device = await Device.started()
        await device.server.fail([.unavailable], in: World.general)
        _ = try #require(device.app.feed().send("here").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        let there = try #require(device.app.feed(World.random).send("there").id)
        #expect(await eventually { await device.server.rows(in: World.random).map(\.key) == [there] })
        #expect(device.app.feed().outbox.map(\.delivery) == [.failed])
    }

    /// The server's copy confirms only the message of its own channel.
    @Test func aConfirmationChecksTheChannel() async throws {
        let device = await Device.started()
        let id = try #require(device.app.feed().enqueue("mine"))
        device.app.session.outbox?.confirm([id], in: World.random)
        #expect(device.app.feed().outbox.map(\.clientMsgId) == [id])
        #expect(device.files.map(\.clientMsgId) == [id])
        device.app.session.outbox?.confirm([id], in: World.general)
        #expect(device.app.feed().outbox.isEmpty && device.files.isEmpty)
    }

    /// After a restart a channel whose request hangs does not hold up another.
    @Test func aSlowChannelDoesNotHoldTheOthersAfterARestart() async throws {
        let device = await Device.started()
        _ = try #require(device.app.feed().enqueue("slow"))
        let other = try #require(device.app.feed(World.random).enqueue("other"))
        await device.server.hold(only: World.general)
        await device.restart()
        #expect(await eventually { await device.server.rows(in: World.random).map(\.key) == [other] })
        #expect(await device.server.isHolding)
        await device.server.release()
        await device.settle()
        #expect(await device.server.bodies() == ["slow"])
    }

    /// The channel went and came back while the request was out: its late failure is not about the
    /// message written since, which still goes out.
    @Test func aLateFailureOfAnOldRequestLeavesANewMessageAlone() async throws {
        let device = await Device.started()
        await device.server.fail([.answerLost], in: World.general)
        await device.server.hold()
        _ = try #require(device.app.feed().send("old").id)
        #expect(await eventually { await device.server.isHolding })
        await device.server.close(World.general)
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(World.general)"]}]"#)!)
        await device.server.open(World.general)
        await device.app.directory.load(workspace: "team")
        let new = try #require(device.app.feed().send("new").id)
        await device.server.release()
        #expect(await eventually { await device.server.rows.map(\.key).contains(new) })
        #expect(device.app.feed().outbox.isEmpty)
    }

    // MARK: revoked channels and other sign-ins

    /// The record outlived `channel:removed`: with the access back it is still never sent.
    @Test func aMessageOfARemovedChannelStaysUnsentIfItsRecordStays() async throws {
        let device = await Device.started()
        _ = try #require(device.app.feed().enqueue("gone"))
        device.app.storage.faults.withLock { $0.delete = true }
        await device.server.close(World.general)
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(World.general)"]}]"#)!)
        #expect(device.files.count == 1)
        await device.server.open(World.general)
        await device.restart()
        await device.settle()
        #expect(device.app.feed().outbox.isEmpty)
        #expect(device.files.isEmpty)
        #expect(await device.server.posts.isEmpty)
    }

    /// No wipe worked, at the sign-out nor at the next sign-in of the same account: what the old
    /// sign-in wrote stays unsent.
    @Test func theSameAccountSignedInAgainSendsNothingOfTheLastSignIn() async throws {
        let device = await Device.started()
        _ = try #require(device.app.feed().enqueue("old sign-in"))
        device.app.storage.faults.withLock { $0.wipe = true }
        await device.app.signOut()
        #expect(device.files.count == 1)
        await device.app.signIn("ada")
        await device.app.directory.load(workspace: "team")
        await device.settle()
        #expect(device.app.feed().outbox.isEmpty)
        await device.restart()
        await device.settle()
        #expect(device.app.feed().outbox.isEmpty)
        #expect(await device.server.posts.isEmpty)
    }

    /// A pair stored before UL-822 has no key, nor have the records of its sign-in: they still go.
    @Test func recordsFromBeforeTheKeyGoWithTheirSignIn() async throws {
        let device = await Device.started()
        device.keychainKey("")
        let id = ClientMessageID.make()
        try device.app.storage.save(
            StoredMessage(
                clientMsgId: id, channelId: World.general, authorId: World.ada, body: "before", createdAt: .now,
                failed: false))
        await device.restart()
        await device.settle()
        #expect(await device.server.rows.map(\.key) == [id])
    }

    @Test func the429WaitComesFromTheBodyElseTheHeader() {
        func wait(_ body: String, _ header: String?) -> APIError {
            APIError(status: 429, body: Data(body.utf8), retryAfterHeader: header)
        }
        #expect(wait(#"{"retryAfterMs":4500}"#, "9").retryAfter == 4.5)
        #expect(wait(#"{"retryAfterMs":4500}"#, "9").retryAfterSeconds == 5)
        #expect(wait("{}", " 9 ").retryAfter == 9)
        #expect(wait("{}", " 9 ").retryAfterSeconds == 9)
        // Too long to show, not too long to know.
        #expect(wait(#"{"retryAfterMs":172800000}"#, nil).retryAfter == 172_800)
        #expect(wait(#"{"retryAfterMs":172800000}"#, nil).retryAfterSeconds == nil)
        #expect(wait("{}", "Wed, 21 Oct 2026 07:28:00 GMT").retryAfter == nil)
        #expect(wait("{}", "0").retryAfter == nil)
        #expect(wait("{}", nil).retryAfter == nil)
    }

    @Test func theAppWaitsWhatTheServerAsksOrTheBackoff() {
        #expect(Outbox.wait(after: URLError(.notConnectedToInternet), attempt: 1) == .seconds(10))
        #expect(Outbox.wait(after: URLError(.notConnectedToInternet), attempt: 7) == .seconds(640))
        #expect(Outbox.wait(after: APIError(status: 429, body: Data(#"{"retryAfterMs":1}"#.utf8)), attempt: 3) == .seconds(1))
        #expect(Outbox.wait(after: APIError(status: 429, body: Data(#"{"retryAfterMs":86400000}"#.utf8)), attempt: 1) == .seconds(86_400))
        #expect(Outbox.wait(after: APIError(status: 429, body: Data(#"{"retryAfterMs":86400001}"#.utf8)), attempt: 1) == nil)
        #expect(Outbox.wait(after: APIError(status: 429, body: Data(#"{"retryAfterSeconds":1e300}"#.utf8)), attempt: 1) == nil)
    }

    // MARK: the files

    @Test func deletingAMissingRecordSucceeds() throws {
        let files = OutboxFiles(directory: FileManager.default.temporaryDirectory.appending(path: UUID().uuidString))
        try files.delete(ClientMessageID.make())
        try files.wipe()
    }

    /// A record is replaced whole: a shorter one leaves nothing of the longer one, and no other file.
    @Test func aRecordIsWrittenWhole() throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let files = OutboxFiles(directory: directory)
        let id = ClientMessageID.make()
        func record(_ body: String) -> StoredMessage {
            StoredMessage(
                clientMsgId: id, channelId: World.general, authorId: World.ada, signIn: "k", body: body,
                createdAt: Date(timeIntervalSince1970: 1), failed: false)
        }
        try files.save(record(String(repeating: "long ", count: 200)))
        try files.save(record("short"))
        #expect(files.load() == [record("short")])
        #expect(try FileManager.default.contentsOfDirectory(atPath: directory.path()) == ["\(id).json"])
    }
}

/// Polls [condition] on the main actor for up to two seconds.
@MainActor private func until(_ condition: @MainActor () -> Bool) async -> Bool {
    for _ in 0..<400 {
        if condition() { return true }
        try? await Task.sleep(for: .milliseconds(5))
    }
    return false
}

extension Device {
    /// The key the Keychain holds with the pair, as an older app left it.
    func keychainKey(_ key: String) { keychain.item.withLock { $0.key = key } }
}
