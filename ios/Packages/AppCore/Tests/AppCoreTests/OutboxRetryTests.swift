import Foundation
import Testing

@testable import AppCore

/// UL-822: what is left of the outbox after UL-809. The app sends again by itself, as Android does,
/// waits at least as long as the server says and gives up after a bounded number of tries; nothing
/// goes to a channel taken away or from another sign-in.
///
/// Time moves only by `ManualClock.advance`, so whatever is not due cannot happen; what is due is
/// waited for as a state, never for a fixed time.
@MainActor
struct OutboxRetryTests {
    // MARK: the send limit

    /// A short wait is waited out with the message still on its way: the server's 7 s or the first
    /// backoff of 10 s, whichever is longer.
    @Test func aShortLimitIsWaitedOutInPlace() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":7000"#, header: "7")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.clock.waiting == 1 })
        #expect(device.app.feed().outbox.map(\.delivery) == [.sending])
        device.clock.advance(by: .milliseconds(9_999))
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .milliseconds(1))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// A long one shows the message failed, so the user may retry or remove it, and the app sends it
    /// once the wait is over.
    @Test func aLongLimitLeavesTheChoiceAndRetriesAfterIt() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":60000"#, header: "60")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] && device.clock.waiting == 1 })
        device.clock.advance(by: .seconds(59))
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(1))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
        #expect(await until { device.app.feed().outbox.isEmpty })
    }

    /// Only the header names the wait.
    @Test func theRetryAfterHeaderIsHonoured() async throws {
        let device = await Device.started()
        await device.server.limit(body: "", header: "30")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] && device.clock.waiting == 1 })
        // Not the backoff of 10 s.
        device.clock.advance(by: .seconds(29))
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(1))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// No time is named: 10 s, for the other channels too.
    @Test func aLimitWithoutATimeHoldsEveryChannel() async throws {
        let device = await Device.started()
        await device.server.limit(body: "", header: nil)
        await device.server.fail([.limited], in: World.general)
        let first = try #require(device.app.feed().send("first").id)
        #expect(await until { device.clock.waiting == 1 })
        #expect(device.app.feed().outbox.map(\.delivery) == [.sending])
        let other = try #require(device.app.feed(World.random).send("other").id)
        await quiet(rounds: 10)
        #expect(await device.server.posts.map(\.key) == [first])
        device.clock.advance(by: .seconds(10))
        #expect(await until { await Set(device.server.rows.map(\.key)) == [first, other] })
    }

    /// One that the device could neither delete nor mark goes only by its own Retry, also when that could not
    /// be written at once.
    @Test(arguments: [false, true]) func aMessageNotDeletedGoesOnlyByItsOwnRetry(recordFails: Bool) async throws {
        let device = await Device.started()
        await device.server.fail([.unavailable], in: World.general)
        let id = try #require(device.app.feed().send("unwanted").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        device.app.storage.faults.withLock { ($0.delete, $0.revoke, $0.save) = (true, true, recordFails) }
        #expect(!device.app.feed().discard(id))
        #expect(device.app.feed().mayStillGo(id) == recordFails)
        device.app.storage.faults.withLock { $0 = .init() }
        await device.app.directory.load(workspace: "team")
        for text in ["now", "after a restart"] {
            _ = device.app.feed().send(text)
            #expect(await until { await device.server.bodies().contains(text) })
            device.clock.advance(by: .seconds(3600))
            await quiet(rounds: 10)
            #expect(await device.server.posts.count { $0.key == id } == 1)
            await device.restart()
        }
        #expect(await until { device.app.unsent().map(\.body) == ["unwanted"] })
        device.app.feed().retry(id)
        #expect(await until { device.files.isEmpty })
    }

    /// The device takes the record at the second Delete.
    @Test func theSecondDeleteOfAMessageTellsTheTruth() async throws {
        let device = await Device.started()
        await device.server.fail([.unavailable], in: World.general)
        let id = try #require(device.app.feed().send("unwanted").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        device.app.storage.faults.withLock { ($0.delete, $0.revoke, $0.save) = (true, true, true) }
        #expect(!device.app.feed().discard(id))
        #expect(device.app.feed().mayStillGo(id))
        device.app.storage.faults.withLock { $0.save = false }
        #expect(!device.app.feed().discard(id))
        #expect(!device.app.feed().mayStillGo(id))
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
        #expect(await device.server.posts.count == 1)
        device.app.feed().retry(id)
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// A limit that never lifts is asked eight times, then the user decides.
    @Test func theLimitIsAskedABoundedNumberOfTimes() async throws {
        let device = await Device.started()
        await device.server.allow(0)
        let id = try #require(device.app.feed().send("never").id)
        for attempt in 1...Outbox.maxAttempts {
            #expect(await until { await device.server.posts.count == attempt })
            if attempt < Outbox.maxAttempts {
                #expect(await until { device.clock.waiting == 1 })
                device.clock.advance(by: .seconds(10 << (attempt - 1)))
            }
        }
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        #expect(device.clock.waiting == 0)
        device.clock.advance(by: .seconds(86_400))
        #expect(await device.server.posts.count == Outbox.maxAttempts)
        await device.server.allow(5)
        device.app.feed().retry(id)
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// The limit is per user: a channel that writes while another waits for it waits too.
    @Test func aLimitHoldsEveryChannel() async throws {
        let device = await Device.started()
        await device.server.fail([.limited], in: World.general)
        let first = try #require(device.app.feed().send("first").id)
        #expect(await until { device.clock.waiting == 1 })
        let other = try #require(device.app.feed(World.random).send("other").id)
        #expect(await until { device.clock.waiting == 2 })
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(10))
        #expect(await until { await Set(device.server.rows.map(\.key)) == [first, other] })
    }

    /// The others wait as long as the server said, not as long as this channel's backoff.
    @Test func otherChannelsWaitOnlyTheServersTime() async throws {
        let device = await Device.started()
        await device.server.fail([.unavailable, .unavailable, .unavailable, .unavailable, .limited], in: World.general)
        _ = try #require(device.app.feed().send("unlucky").id)
        for attempt in 1...4 {
            #expect(await until { await device.server.posts.count == attempt })
            #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
            device.clock.advance(by: .seconds(10 << (attempt - 1)))
        }
        // The fifth answer asks for 5 s; the channel's own backoff is 160 s.
        #expect(await until { await device.server.posts.count == 5 })
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        let other = try #require(device.app.feed(World.random).send("other").id)
        #expect(await until { device.clock.waiting >= 2 })
        device.clock.advance(by: .seconds(5))
        #expect(await until { await device.server.rows(in: World.random).map(\.key) == [other] })
        #expect(await device.server.rows(in: World.general).isEmpty)
    }

    /// The server's wait holds a Retry too, also when the app no longer retries by itself: here a
    /// wait longer than a day, held for a day.
    @Test func aRetryWaitsForTheServerEvenWhenTheAppGaveUp() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":172800000"#, header: "172800")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        device.app.feed().retry(id)
        #expect(await until { device.clock.waiting == 1 })
        device.clock.advance(by: .seconds(86_399))
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(1))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// The count of tries is stored with a message sent again by itself, and goes on after a
    /// restart: a restart cannot buy more than eight.
    @Test func theCountOfTriesSurvivesARestart() async throws {
        let device = await Device.started()
        await device.server.fail([.unavailable], in: World.general)
        await device.server.hold(only: World.general)
        _ = try #require(device.app.feed().send("counted").id)
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        device.clock.advance(by: .seconds(10))
        #expect(await until { await device.server.isHolding })
        #expect(device.files.map(\.attempts) == [1])
        #expect(device.files.map(\.failed) == [false])
        await device.server.release()

        let id = ClientMessageID.make()
        try device.app.storage.save(
            StoredMessage(
                clientMsgId: id, channelId: World.random, authorId: World.ada, signIn: device.app.tokens.session?.key,
                body: "seventh", createdAt: .now, failed: false, attempts: Outbox.maxAttempts - 1))
        await device.server.fail([.unavailable, .unavailable], in: World.random)
        await device.restart()
        #expect(await until { device.app.unsent(World.random).map(\.delivery) == [.failed] })
        #expect(await device.server.posts.filter { $0.key == id }.count == 1)
        #expect(device.app.session.outbox?.pausedChannels.contains(World.random) == false)
    }

    // MARK: retried without the user

    /// As on Android: offline or a 5xx, the app tries again with a growing pause, in order.
    @Test(arguments: [OutboxServer.Fault.offline, .unavailable])
    func aMessageThatCouldNotGoOutIsSentAgainByItself(fault: OutboxServer.Fault) async throws {
        let device = await Device.started()
        await device.server.fail([fault, fault], in: World.general)
        let first = try #require(device.app.feed().send("first").id)
        let second = try #require(device.app.feed().send("second").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed, .failed] && device.clock.waiting == 1 })
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(10))
        #expect(await until { await device.server.posts.count == 2 })
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed, .failed] && device.clock.waiting == 1 })
        // Twice as long the second time.
        device.clock.advance(by: .seconds(19))
        #expect(await device.server.posts.count == 2)
        device.clock.advance(by: .seconds(1))
        #expect(await until { await device.server.rows.map(\.key) == [first, second] })
        #expect(await until { device.app.feed().outbox.isEmpty && device.files.isEmpty })
    }

    /// Eight tries in about twenty minutes, then the message stays failed until the user retries.
    @Test func theAppGivesUpAfterABoundedNumberOfTries() async throws {
        let device = await Device.started()
        await device.server.fail(Array(repeating: .unavailable, count: 20), in: World.general)
        _ = try #require(device.app.feed().send("down").id)
        var waited = 0
        for attempt in 1...Outbox.maxAttempts {
            #expect(await until { await device.server.posts.count == attempt })
            #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
            if attempt < Outbox.maxAttempts {
                #expect(await until { device.clock.waiting == 1 })
                device.clock.advance(by: .seconds(10 << (attempt - 1)))
                waited += 10 << (attempt - 1)
            }
        }
        #expect(device.clock.waiting == 0)
        device.clock.advance(by: .seconds(86_400))
        #expect(await device.server.posts.count == Outbox.maxAttempts)
        #expect(waited == 1_270)
    }

    /// A refusal is about the message: the app does not send it again by itself, also when another
    /// message of its channel is retried.
    @Test func aRefusedMessageIsNotRetriedByItself() async throws {
        let device = await Device.started()
        await device.server.fail([.refused, .unavailable], in: World.general)
        let refused = try #require(device.app.feed().send("refused").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        let other = try #require(device.app.feed().send("other").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed, .failed] && device.clock.waiting == 1 })
        device.clock.advance(by: .seconds(10))
        #expect(await until { await device.server.rows.map(\.key) == [other] })
        #expect(await until { device.app.feed().outbox.map(\.clientMsgId) == [refused] })
        #expect(device.app.feed().outbox.map(\.delivery) == [.failed])
        // Other pauses of the clock (a feed's reading) may run by now: only the outbox's count.
        #expect(device.app.session.outbox?.pausedChannels.isEmpty == true)
    }

    /// While a channel waits, what is written there later waits behind it, under one pause.
    @Test func aMessageWrittenDuringAWaitStaysBehind() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":60000"#, header: "60")
        await device.server.fail([.limited], in: World.general)
        let first = try #require(device.app.feed().send("first").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] && device.clock.waiting == 1 })
        let second = try #require(device.app.feed().send("second").id)
        // Failed too, with Retry and Delete: the server's time is long (UL-824).
        #expect(device.app.feed().outbox.map(\.delivery) == [.failed, .failed])
        #expect(device.clock.waiting == 1)
        device.clock.advance(by: .seconds(59))
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(1))
        #expect(await until { await device.server.rows.map(\.key) == [first, second] })
    }

    /// The server's wait holds against a Retry too; the app's own pause does not.
    @Test func aRetryGoesNoSoonerThanTheServerSaid() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":60000"#, header: "60")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] && device.clock.waiting == 1 })
        device.app.feed().retry(id)
        #expect(device.app.feed().outbox.map(\.delivery) == [.sending])
        device.clock.advance(by: .seconds(59))
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(1))
        #expect(await until { await device.server.rows.map(\.key) == [id] })

        await device.server.fail([.offline], in: World.general)
        let offline = try #require(device.app.feed().send("offline").id)
        #expect(await until {
            device.app.feed().outbox.map(\.delivery) == [.failed]
                && device.app.session.outbox?.pausedChannels == [World.general]
        })
        device.app.feed().retry(offline)
        #expect(await until { await device.server.rows.map(\.key) == [id, offline] })
    }

    // MARK: after a restart

    /// The wait goes on after a restart, for what is left of it.
    @Test func aWaitingMessageIsSentByItselfAfterARestart() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":60000"#, header: "60")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] && device.clock.waiting == 1 })
        await device.restart()
        #expect(device.app.unsent().map(\.delivery) == [.failed])
        #expect(await until { device.clock.waiting >= 1 })
        device.clock.advance(by: .seconds(61))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
        #expect(await device.server.posts.count == 2)
    }

    /// A refused message and one whose tries ran out stay for the user after a restart.
    @Test func aRefusedOrGivenUpMessageStaysManualAfterARestart() async throws {
        let device = await Device.started()
        await device.server.fail([.refused], in: World.general)
        _ = try #require(device.app.feed().send("refused").id)
        await device.server.fail(Array(repeating: .unavailable, count: Outbox.maxAttempts), in: World.random)
        _ = try #require(device.app.feed(World.random).send("given up").id)
        for attempt in 1..<Outbox.maxAttempts {
            #expect(await until { await device.server.posts.count == attempt + 1 && device.clock.waiting == 1 })
            device.clock.advance(by: .seconds(10 << (attempt - 1)))
        }
        #expect(await until { await device.server.posts.count == Outbox.maxAttempts + 1 })
        #expect(await until { device.app.unsent(World.random).map(\.delivery) == [.failed] && device.clock.waiting == 0 })
        await device.restart()
        device.clock.advance(by: .seconds(86_400))
        // Nothing paused or sending is left: nothing can go out any more (UL-823).
        #expect(await until { device.app.session.outbox?.busyChannels.isEmpty == true })
        #expect(await device.server.posts.count == Outbox.maxAttempts + 1)
        #expect(device.app.unsent().map(\.delivery) == [.failed])
        #expect(device.app.unsent(World.random).map(\.delivery) == [.failed])
    }

    /// The send route's 400 is a union (a failed contract, or a code of its own): the status refuses,
    /// whichever it is, and the text stays.
    @Test(arguments: [OutboxServer.Fault.invalid, .unknownCode])
    func everyShapeOfA400RefusesTheMessageAndKeepsItsText(_ fault: OutboxServer.Fault) async throws {
        let device = await Device.started()
        await device.server.fail([fault], in: World.general)
        _ = try #require(device.app.feed().send("kept text").id)
        #expect(await until { device.app.unsent().map(\.delivery) == [.failed] })
        #expect(device.app.unsent().map(\.body) == ["kept text"])
        #expect(await device.server.posts.count == 1)
        #expect(device.clock.waiting == 0)
    }

    /// A refresh rotates the pair within the sign-in: its key, and so its messages, stay.
    @Test func aTokenRefreshKeepsTheSignInAcrossARestart() async throws {
        let device = await Device.started()
        let key = device.app.tokens.session?.key
        let id = try #require(device.app.feed().enqueue("kept"))
        let refresh = try #require(device.app.tokens.tokens?.refreshToken)
        #expect(device.app.tokens.rotate(from: refresh, to: SessionTokens(accessToken: "a2", refreshToken: "a-r2")))
        await device.restart()
        #expect(device.app.tokens.session?.key == key)
        await device.settle()
        #expect(await device.server.rows.map(\.key) == [id])
    }

    // MARK: channels

    /// A failure in one channel leaves the others alone.
    @Test func aFailureInOneChannelDoesNotTouchAnother() async throws {
        let device = await Device.started()
        await device.server.fail([.unavailable], in: World.general)
        _ = try #require(device.app.feed().send("here").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        let there = try #require(device.app.feed(World.random).send("there").id)
        #expect(await until { await device.server.rows(in: World.random).map(\.key) == [there] })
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
        #expect(await until { await device.server.rows(in: World.random).map(\.key) == [other] })
        #expect(await until { await device.server.isHolding })
        await device.server.release()
        await device.settle()
        #expect(await until { await device.server.bodies() == ["slow"] })
    }

    /// The channel went and came back while the request was out: its late failure is not about the
    /// message written since, which still goes out.
    @Test func aLateFailureOfAnOldRequestLeavesANewMessageAlone() async throws {
        let device = await Device.started()
        await device.server.fail([.answerLost], in: World.general)
        await device.server.hold()
        _ = try #require(device.app.feed().send("old").id)
        #expect(await until { await device.server.isHolding })
        await device.server.close(World.general)
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(World.general)"]}]"#)!)
        await device.server.open(World.general)
        await device.app.directory.load(workspace: "team")
        let new = try #require(device.app.feed().send("new").id)
        await device.server.release()
        #expect(await until { await device.server.rows.map(\.key).contains(new) })
        #expect(await until { device.app.feed().outbox.isEmpty })
    }

    // MARK: revoked channels and other sign-ins

    /// A removed channel takes its pause along: written after its return, a message goes at once.
    @Test func aRemovedChannelEndsItsPause() async throws {
        let device = await Device.started()
        await device.server.fail([.offline], in: World.general)
        _ = try #require(device.app.feed().send("lost").id)
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        await device.server.close(World.general)
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(World.general)"]}]"#)!)
        #expect(device.app.session.outbox?.pausedChannels.isEmpty == true)
        await device.server.open(World.general)
        await device.app.directory.load(workspace: "team")
        let new = try #require(device.app.feed().send("new").id)
        #expect(await until { await device.server.rows.map(\.key) == [new] })
    }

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

    /// A start that could not read the record, nor delete it, keeps its mark for the next one.
    @Test func aMarkStaysWhileItsRecordCouldNotBeRead() async throws {
        let device = await Device.started()
        _ = try #require(device.app.feed().enqueue("gone"))
        device.app.storage.faults.withLock { $0.delete = true }
        await device.server.close(World.general)
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(World.general)"]}]"#)!)
        await device.server.open(World.general)
        await device.restart(online: false)
        device.app.storage.faults.withLock { $0.hide = true; $0.delete = true }
        await device.open()
        await device.restart()
        await device.settle()
        #expect(device.app.feed().outbox.isEmpty)
        #expect(device.files.isEmpty)
        #expect(await device.server.posts.isEmpty)
    }

    /// Marks that cannot be read may name anything: nothing restored goes out without the user.
    @Test func unreadableMarksSendNothingRestored() async throws {
        let device = await Device.started()
        let id = try #require(device.app.feed().enqueue("unsure"))
        try Data("{".utf8).write(to: device.directory.appending(path: "revoked.marks"))
        await device.restart()
        await device.settle()
        #expect(await device.server.posts.isEmpty)
        #expect(device.app.feed().outbox.map(\.delivery) == [.failed])
        // Written since, it goes.
        let new = try #require(device.app.feed().send("new").id)
        #expect(await until { await device.server.rows.map(\.key) == [new] })
        device.app.feed().retry(id)
        #expect(await until { await device.server.rows.map(\.key) == [new, id] })
    }

    /// The user asked for it to go: a Delete that failed also stops the automatic retry.
    @Test func aFailedDeleteStopsTheAutomaticRetry() async throws {
        let device = await Device.started()
        await device.server.fail([.offline], in: World.general)
        let id = try #require(device.app.feed().send("unwanted").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] && device.clock.waiting == 1 })
        device.app.storage.faults.withLock { $0.delete = true; $0.revoke = true }
        #expect(!device.app.feed().discard(id))
        device.clock.advance(by: .seconds(10))
        // The pause is over and its sender done (UL-823).
        #expect(await until { device.app.session.outbox?.busyChannels.isEmpty == true })
        #expect(await device.server.posts.count == 1)
        #expect(device.app.feed().outbox.map(\.delivery) == [.failed])
    }

    /// The record could not be deleted, at the sign-out nor at the next sign-in of the same account: its
    /// mark keeps it unsent and unseen.
    @Test func theSameAccountSignedInAgainSendsNothingOfTheLastSignIn() async throws {
        let device = await Device.started()
        _ = try #require(device.app.feed().enqueue("old sign-in"))
        device.app.storage.faults.withLock { $0.wipe = true; $0.delete = true }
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
        #expect(await until { await device.server.rows.map(\.key) == [id] })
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

    @Test func theAppWaitsTheLongerOfTheServersWaitAndTheBackoff() {
        func limited(_ milliseconds: String) -> APIError {
            APIError(status: 429, body: Data(#"{"retryAfterMs":\#(milliseconds)}"#.utf8))
        }
        #expect(Outbox.wait(after: URLError(.notConnectedToInternet), attempt: 1) == .seconds(10))
        #expect(Outbox.wait(after: URLError(.notConnectedToInternet), attempt: 7) == .seconds(640))
        #expect(Outbox.wait(after: limited("1"), attempt: 3) == .seconds(40))
        #expect(Outbox.wait(after: limited("90000"), attempt: 1) == .seconds(90))
        #expect(Outbox.wait(after: limited("86400000"), attempt: 1) == .seconds(86_400))
        #expect(Outbox.wait(after: limited("86400001"), attempt: 1) == nil)
        #expect(Outbox.wait(after: APIError(status: 429, body: Data(#"{"retryAfterSeconds":1e300}"#.utf8)), attempt: 1) == nil)
    }

    // MARK: the files

    @Test func deletingAMissingRecordSucceeds() throws {
        let files = OutboxFiles(directory: FileManager.default.temporaryDirectory.appending(path: UUID().uuidString))
        try files.delete(ClientMessageID.make())
        #expect(try files.loadRevoked() == nil)
        try files.tidy()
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
        #expect(try FileManager.default.contentsOfDirectory(atPath: directory.path(percentEncoded: false)) == ["\(id).json"])
    }
}

/// For a fake server. An app that asks without end ends the whole run here: no answer and no time limit would stop it, as
/// its tasks are not the test's.
func stopAtCap(_ asked: Int, limit: Int = 5_000) {
    if asked > limit { fatalError("\(Test.current?.name ?? "A test"): more than \(limit) requests") }
}

/// Polls [condition] on the main actor until it holds, for up to ten seconds: CI is slow and runs
/// suites side by side.
@MainActor func until(_ condition: @MainActor () async -> Bool) async -> Bool {
    for _ in 0..<2_000 {
        if await condition() { return true }
        try? await Task.sleep(for: .milliseconds(5))
    }
    return false
}

extension Device {
    /// The key the Keychain holds with the pair, as an older app left it.
    func keychainKey(_ key: String) { keychain.item.withLock { $0.key = key } }
}
