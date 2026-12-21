import Foundation
import Testing

@testable import AppCore

/// UL-823: what was left of the outbox after UL-822. The server's wait is kept apart from the app's
/// own backoff and outlives a Retry and a restart; the wait it puts on the other channels is short
/// and shown; the count of tries belongs to the channel's current run of retries; Retry and Delete
/// keep to the feed's channel.
///
/// Time moves only by `ManualClock.advance`; what is due is waited for as a state.
@MainActor
struct OutboxDeadlineTests {
    // MARK: the server's wait across a restart

    /// Retry during the server's wait, then a restart: the message still waits for the server.
    @Test func aRetryDuringTheServersWaitStillWaitsAfterARestart() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":60000"#, header: "60")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] && device.clock.waiting == 1 })
        device.app.feed().retry(id)
        #expect(device.app.feed().outbox.map(\.delivery) == [.sending])
        await device.restart()
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        #expect(device.app.unsent().map(\.delivery) == [.sending])
        device.clock.advance(by: .seconds(59))
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(1))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// The limit is the user's: after a restart another channel waits for it too.
    @Test func anotherChannelWaitsForTheLimitAfterARestart() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":30000"#, header: "30")
        await device.server.fail([.limited], in: World.general)
        let first = try #require(device.app.feed().send("first").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] && device.clock.waiting == 1 })
        await device.restart()
        let other = try #require(device.app.feed(World.random).send("other").id)
        #expect(await until {
            device.app.unsent(World.random).map(\.delivery) == [.failed]
                && device.app.session.outbox?.pausedChannels == [World.general, World.random]
        })
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(30))
        #expect(await until { await Set(device.server.rows.map(\.key)) == [first, other] })
    }

    /// A short 429 waited out "sending" is stored with its count: a restart waits for the rest of it.
    @Test func aShortLimitWaitedInPlaceHoldsAcrossARestart() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":7000"#, header: "7")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until { device.clock.waiting == 1 })
        #expect(device.app.feed().outbox.map(\.delivery) == [.sending])
        #expect(device.files.map(\.attempts) == [1])
        #expect(device.files.map(\.failed) == [false])
        await device.restart()
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        #expect(device.app.unsent().map(\.delivery) == [.sending])
        device.clock.advance(by: .seconds(9))
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(1))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// A record of 0fe0100f whose wait was the server's: a Retry after the upgrade waits for it.
    @Test func aServersWaitStoredBeforeUL823StillHoldsARetry() async throws {
        let device = await Device.started()
        let id = ClientMessageID.make()
        let key = try #require(device.app.tokens.session?.key)
        let retryAt = Date.now.addingTimeInterval(60).timeIntervalSinceReferenceDate
        try FileManager.default.createDirectory(at: device.directory, withIntermediateDirectories: true)
        try Data(
            #"{"version":1,"clientMsgId":"\#(id)","channelId":"\#(World.general)","authorId":"\#(World.ada)","signIn":"\#(key)","body":"old","createdAt":\#(Date.now.timeIntervalSinceReferenceDate),"failed":true,"retryAt":\#(retryAt),"attempts":1,"serverWait":true}"#
                .utf8
        ).write(to: device.directory.appending(path: "\(id).json"))
        await device.restart()
        #expect(device.app.unsent().map(\.delivery) == [.failed])
        // Its automatic retry would end the wait; the user's Retry does not.
        device.app.feed().retry(id)
        #expect(device.app.unsent().map(\.delivery) == [.sending])
        #expect(device.app.session.outbox?.pausedChannels == [World.general])
        device.clock.advance(by: .seconds(59))
        #expect(await device.server.posts.isEmpty)
        device.clock.advance(by: .seconds(1))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// Records of the released app (UL-809) and of 0fe0100f (UL-822) still read.
    @Test func recordsOfEarlierVersionsStillRead() throws {
        let decoder = JSONDecoder()
        let released = try decoder.decode(
            StoredMessage.self,
            from: Data(
                #"{"version":1,"clientMsgId":"k1","channelId":"c","authorId":"a","body":"b","createdAt":10,"failed":false}"#
                    .utf8))
        #expect(released.signIn == nil && released.retryAt == nil && released.serverUntil == nil)
        let ul822 = try decoder.decode(
            StoredMessage.self,
            from: Data(
                #"{"version":1,"clientMsgId":"k2","channelId":"c","authorId":"a","signIn":"s","body":"b","createdAt":10,"failed":true,"retryAt":20,"attempts":3,"serverWait":true}"#
                    .utf8))
        #expect(ul822.retryAt == Date(timeIntervalSinceReferenceDate: 20))
        #expect(ul822.attempts == 3 && ul822.serverWait == true && ul822.serverUntil == nil)
    }

    // MARK: Retry and the app's backoff

    /// After four failures and a 429 of 5 s the app pauses 160 s; a Retry waits only the server's 5 s.
    @Test func aRetryDropsTheAppsBackoffButNotTheServersWait() async throws {
        let device = await Device.started()
        await device.server.fail([.unavailable, .unavailable, .unavailable, .unavailable, .limited], in: World.general)
        let id = try #require(device.app.feed().send("unlucky").id)
        for attempt in 1...4 {
            #expect(await until { await device.server.posts.count == attempt })
            #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
            device.clock.advance(by: .seconds(10 << (attempt - 1)))
        }
        #expect(await until {
            await device.server.posts.count == 5 && device.app.feed().outbox.map(\.delivery) == [.failed]
        })
        device.app.feed().retry(id)
        #expect(device.app.feed().outbox.map(\.delivery) == [.sending])
        // Still the server's time.
        #expect(device.app.session.outbox?.pausedChannels == [World.general])
        device.clock.advance(by: .seconds(5))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    // MARK: the wait of the other channels

    /// A server that asks for ten minutes holds the other channels a minute at most, shown failed
    /// meanwhile, so Retry and Delete are there.
    @Test func aLongLimitHoldsTheOthersBrieflyAndShowsThemFailed() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":600000"#, header: "600")
        await device.server.fail([.limited], in: World.general)
        let first = try #require(device.app.feed().send("first").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] && device.clock.waiting == 1 })
        let other = try #require(device.app.feed(World.random).send("other").id)
        #expect(await until {
            device.app.unsent(World.random).map(\.delivery) == [.failed]
                && device.app.session.outbox?.pausedChannels == [World.general, World.random]
        })
        // Retried by itself at that time.
        #expect(device.files.first { $0.clientMsgId == other }?.retryAt != nil)
        device.clock.advance(by: .seconds(60))
        #expect(await until { await device.server.rows(in: World.random).map(\.key) == [other] })
        #expect(await device.server.rows(in: World.general).isEmpty)
        device.clock.advance(by: .seconds(540))
        #expect(await until { await device.server.rows(in: World.general).map(\.key) == [first] })
    }

    /// The message that met the limit was confirmed before its 429 came: the limit still holds.
    @Test func theLimitHoldsWhenItsMessageIsAlreadyGone() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":30000"#, header: "30")
        await device.server.holdLimit()
        await device.server.fail([.limited], in: World.general)
        let first = try #require(device.app.feed().send("first").id)
        #expect(await until { await device.server.isHolding })
        // Its copy came another way meanwhile.
        device.app.session.outbox?.confirm([first], in: World.general)
        await device.server.release()
        #expect(await until { device.app.session.outbox?.busyChannels.isEmpty == true })
        let other = try #require(device.app.feed(World.random).send("other").id)
        #expect(await until {
            device.app.unsent(World.random).map(\.delivery) == [.failed]
                && device.app.session.outbox?.pausedChannels == [World.random]
        })
        #expect(await device.server.posts.count == 1)
        device.clock.advance(by: .seconds(30))
        #expect(await until { await device.server.rows.map(\.key) == [other] })
    }

    // MARK: the count of tries

    /// A success starts a new count for its channel, on the device too.
    @Test func aSuccessClearsTheStoredCountOfItsChannel() async throws {
        let device = await Device.started()
        await device.server.fail([.unavailable], in: World.general)
        let first = try #require(device.app.feed().send("first").id)
        _ = try #require(device.app.feed().send("second").id)
        #expect(await until {
            device.app.feed().outbox.map(\.delivery) == [.failed, .failed]
                && device.app.session.outbox?.pausedChannels == [World.general]
        })
        #expect(device.files.map(\.attempts) == [1, 1])
        await device.server.hold(only: World.general, after: 1)
        device.clock.advance(by: .seconds(10))
        #expect(await until { await device.server.isHolding })
        #expect(await device.server.rows.map(\.key).first == first)
        #expect(device.files.count == 1)
        #expect(device.files.map(\.attempts) == [nil])
        await device.server.release()
        #expect(await until { device.app.feed().outbox.isEmpty })
    }

    /// So does a Retry.
    @Test func aRetryClearsTheStoredCountOfItsChannel() async throws {
        let device = await Device.started()
        await device.server.fail([.unavailable], in: World.general)
        let first = try #require(device.app.feed().send("first").id)
        let second = try #require(device.app.feed().send("second").id)
        #expect(await until {
            device.app.feed().outbox.map(\.delivery) == [.failed, .failed]
                && device.app.session.outbox?.pausedChannels == [World.general]
        })
        #expect(device.files.map(\.attempts) == [1, 1])
        device.app.feed().retry(first)
        #expect(device.files.map(\.attempts) == [nil, nil])
        #expect(await until { await device.server.rows.map(\.key) == [first, second] })
    }

    // MARK: channels

    /// Retry and Delete act only on a message of the feed's own channel.
    @Test func retryAndDeleteKeepToTheirChannel() async throws {
        let device = await Device.started()
        await device.server.fail([.unavailable], in: World.general)
        let id = try #require(device.app.feed().send("here").id)
        #expect(await until {
            device.app.feed().outbox.map(\.delivery) == [.failed]
                && device.app.session.outbox?.pausedChannels == [World.general]
        })
        device.app.feed(World.random).retry(id)
        #expect(device.app.feed().outbox.map(\.delivery) == [.failed])
        device.app.feed(World.random).discard(id)
        #expect(device.app.feed().outbox.map(\.clientMsgId) == [id])
        #expect(device.files.map(\.clientMsgId) == [id])
        #expect(device.app.session.outbox?.pausedChannels == [World.general])
    }

    /// `channel:removed` could neither mark nor delete the record: it is stored failed, so after a
    /// restart it waits for the user instead of going out by itself.
    @Test func aRemovedChannelsRecordThatStaysIsNotSentByItself() async throws {
        let device = await Device.started()
        let id = try #require(device.app.feed().enqueue("gone"))
        device.app.storage.faults.withLock { $0.delete = true; $0.revoke = true }
        await device.server.close(World.general)
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(World.general)"]}]"#)!)
        #expect(device.files.map(\.failed) == [true])
        await device.server.open(World.general)
        await device.restart()
        #expect(await until { device.app.session.outbox?.busyChannels.isEmpty == true })
        #expect(await device.server.posts.isEmpty)
        #expect(device.app.unsent().map(\.clientMsgId) == [id])
        #expect(device.app.unsent().map(\.delivery) == [.failed])
    }
}
