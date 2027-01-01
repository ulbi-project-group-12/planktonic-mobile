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

    /// `channel:removed` could neither note, mark nor delete the record: it is stored failed, so after a
    /// restart it waits for the user instead of going out by itself. Told as lost (UL-1105), it does not wait.
    @Test(arguments: [false, true]) func aRemovedChannelsRecordThatStaysIsNotSentByItself(told: Bool) async throws {
        let device = await Device.started()
        let id = try #require(device.app.feed().enqueue("gone"))
        device.app.storage.faults.withLock { $0.notes = true; $0.delete = true; $0.revoke = true }
        await device.server.close(World.general)
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(World.general)"]}]"#)!)
        #expect(device.files.map(\.failed) == [true])
        if !told { device.forgetTold() }
        await device.server.open(World.general)
        await device.restart()
        #expect(await until { device.app.session.outbox?.busyChannels.isEmpty == true })
        #expect(await device.server.posts.isEmpty)
        #expect(device.told == (told ? ["gone"] : []))
        #expect(device.app.unsent().map(\.clientMsgId) == (told ? [] : [id]))
        #expect(device.app.unsent().allSatisfy { $0.delivery == .failed })
    }

    // MARK: the server's time of a channel (UL-824)

    /// What waits in [channel] is to go by itself in about ten minutes, not after the shared minute.
    private func waitsTenMinutes(_ device: Device, _ channel: String = World.general) async -> Bool {
        await until {
            device.app.unsent(channel).last?.delivery == .failed
                && device.app.session.outbox?.pausedChannels == [channel]
                && (device.files.last?.retryAt?.timeIntervalSinceNow ?? 0) > 500
        }
    }

    /// The only message that met the limit was removed: after a restart the channel still waits all of
    /// it, not the shared minute.
    @Test func aChannelsWaitOutlivesItsMessagesAcrossARestart() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":600000"#, header: "600")
        await device.server.fail([.limited], in: World.general)
        let first = try #require(device.app.feed().send("removed").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        #expect(device.app.feed().discard(first))
        #expect(device.files.isEmpty)
        await device.restart()
        let new = try #require(device.app.feed().send("new").id)
        #expect(await waitsTenMinutes(device))
        device.clock.advance(by: .seconds(600))
        #expect(await until { await device.server.rows.map(\.key) == [new] })
        #expect(await device.server.posts.map(\.key) == [first, new])
    }

    /// The limit came at the last try, so the app gave up: a new message of the channel still waits.
    @Test func aNewMessageWaitsForTheServerAfterTheAppGaveUp() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":600000"#, header: "600")
        let failures = Array(repeating: OutboxServer.Fault.unavailable, count: Outbox.maxAttempts - 1)
        await device.server.fail(failures + [.limited], in: World.general)
        let first = try #require(device.app.feed().send("given up").id)
        for attempt in 1..<Outbox.maxAttempts {
            #expect(await until {
                await device.server.posts.count == attempt
                    && device.app.session.outbox?.pausedChannels == [World.general]
            })
            device.clock.advance(by: .seconds(10 << (attempt - 1)))
        }
        #expect(await until {
            await device.server.posts.count == Outbox.maxAttempts
                && device.app.session.outbox?.busyChannels.isEmpty == true
        })
        let new = try #require(device.app.feed().send("new").id)
        #expect(await waitsTenMinutes(device))
        device.clock.advance(by: .seconds(600))
        #expect(await until { await device.server.rows.map(\.key) == [new] })
        // The given-up one stays the user's.
        #expect(await until { device.app.feed().outbox.map(\.clientMsgId) == [first] })
    }

    /// A 503 that names a wait holds a Retry in its channel, also after a restart, and no other channel.
    @Test func aRetryWaitsForTheTimeOfA503() async throws {
        let device = await Device.started()
        await device.server.retryAfter("30", on: 503)
        await device.server.fail([.unavailable], in: World.general)
        let id = try #require(device.app.feed().send("unavailable").id)
        #expect(await until {
            device.app.feed().outbox.map(\.delivery) == [.failed]
                && device.app.session.outbox?.pausedChannels == [World.general]
        })
        device.app.feed().retry(id)
        #expect(device.app.feed().outbox.map(\.delivery) == [.sending])
        #expect(device.app.session.outbox?.pausedChannels == [World.general])
        let other = try #require(device.app.feed(World.random).send("other").id)
        #expect(await until { await device.server.rows.map(\.key) == [other] })
        await device.restart()
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        device.clock.advance(by: .seconds(30))
        #expect(await until { await device.server.rows.map(\.key) == [other, id] })
    }

    /// `limit.wait` of another sign-in, whose wipe failed, holds nobody.
    @Test func theLimitOfAnotherSignInIsIgnored() async throws {
        let device = await Device.started()
        let later = Date.now.addingTimeInterval(600)
        try device.app.storage.saveLimit(
            SendLimit(signIn: "another", until: later, channels: [World.general: later]))
        await device.restart()
        let id = try #require(device.app.feed().send("free").id)
        // Time stands still: a wait would never end.
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// `limit.wait` as 6ac914c5 (UL-823) wrote it still reads, and so does its record: the time on it is
    /// the channel's.
    @Test func filesOfUL823StillHoldTheChannel() async throws {
        let device = await Device.started()
        let id = ClientMessageID.make()
        let key = try #require(device.app.tokens.session?.key)
        let now = Date.now.timeIntervalSinceReferenceDate
        try FileManager.default.createDirectory(at: device.directory, withIntermediateDirectories: true)
        try Data(#"{"signIn":"\#(key)","until":\#(now + 60)}"#.utf8)
            .write(to: device.directory.appending(path: "limit.wait"))
        try Data(
            #"{"version":1,"clientMsgId":"\#(id)","channelId":"\#(World.general)","authorId":"\#(World.ada)","signIn":"\#(key)","body":"old","createdAt":\#(now),"failed":false,"serverUntil":\#(now + 600)}"#
                .utf8
        ).write(to: device.directory.appending(path: "\(id).json"))
        await device.restart()
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        let other = try #require(device.app.feed(World.random).send("other").id)
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general, World.random] })
        device.clock.advance(by: .seconds(60))
        #expect(await until { await device.server.rows.map(\.key) == [other] })
        #expect(device.app.session.outbox?.pausedChannels == [World.general])
        device.clock.advance(by: .seconds(540))
        #expect(await until { await device.server.rows.map(\.key) == [other, id] })
    }

    /// The record that `channel:removed` could neither note, mark nor delete keeps no count: a message written
    /// there later has all its tries, also after a restart.
    @Test func aRemovedChannelsRecordKeepsNoCount() async throws {
        let device = await Device.started()
        let old = ClientMessageID.make()
        try device.app.storage.save(
            StoredMessage(
                clientMsgId: old, channelId: World.general, authorId: World.ada, signIn: device.app.tokens.session?.key,
                body: "old", createdAt: .now, failed: true, retryAt: .now.addingTimeInterval(600),
                attempts: Outbox.maxAttempts - 1))
        await device.restart()
        device.app.storage.faults.withLock { $0.notes = true; $0.delete = true; $0.revoke = true }
        await device.server.close(World.general)
        await device.app.realtime.handle(
            SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(World.general)"]}]"#)!)
        #expect(device.files.map(\.clientMsgId) == [old])
        device.forgetTold()
        await device.server.open(World.general)
        await device.app.directory.load(workspace: "team")
        let new = try #require(device.app.feed().enqueue("new"))
        await device.server.fail([.unavailable], in: World.general)
        await device.restart()
        #expect(await until { device.app.unsent().map(\.delivery) == [.failed, .failed] })
        // Tried once: the app goes on by itself.
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        device.clock.advance(by: .seconds(10))
        #expect(await until { await device.server.rows.map(\.key) == [new] })
    }

    /// A refusal is about its message: a wait it names holds nothing.
    @Test func aRefusalThatNamesAWaitHoldsNothing() async throws {
        let device = await Device.started()
        await device.server.retryAfter("600", on: 400)
        await device.server.fail([.refused], in: World.general)
        _ = try #require(device.app.feed().send("refused").id)
        #expect(await until { device.app.feed().outbox.map(\.delivery) == [.failed] })
        let next = try #require(device.app.feed().send("next").id)
        #expect(await until { await device.server.rows.map(\.key) == [next] })
        #expect(device.app.storage.loadLimit() == nil)
    }

    /// Written under a long wait of its channel: failed at once, with Retry and Delete, and after a
    /// restart. The app sends it when the wait is over, in its order, also behind a Retry.
    @Test func aMessageWrittenUnderALongWaitCanBeRemoved() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":600000"#, header: "600")
        await device.server.fail([.limited], in: World.general)
        let first = try #require(device.app.feed().send("first").id)
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        device.app.feed().retry(first)
        let second = try #require(device.app.feed().send("second").id)
        let third = try #require(device.app.feed().send("third").id)
        // The Retry shows as before; what is new can be removed.
        #expect(device.app.feed().outbox.map(\.delivery) == [.sending, .failed, .failed])
        #expect(device.files.last?.retryAt != nil)
        #expect(device.app.feed().discard(second))
        await device.restart()
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        #expect(device.app.unsent().map(\.delivery) == [.sending, .failed])
        let fourth = try #require(device.app.feed().send("fourth").id)
        #expect(device.app.unsent().map(\.delivery) == [.sending, .failed, .failed])
        #expect(device.app.feed().discard(third))
        device.clock.advance(by: .seconds(600))
        #expect(await until { await device.server.rows.map(\.key) == [first, fourth] })
    }

    /// `limit.wait` written while the clock was three days ahead: no wait gets longer than it was, and
    /// none starts over at the next start.
    @Test func aClockSetBackDoesNotStretchAWait() async throws {
        let device = await Device.started()
        let savedAt = Date.now.addingTimeInterval(3 * 86_400)
        try device.app.storage.saveLimit(
            SendLimit(
                signIn: #require(device.app.tokens.session?.key), until: savedAt.addingTimeInterval(5),
                channels: [World.general: savedAt.addingTimeInterval(36_000), World.random: savedAt.addingTimeInterval(5)],
                savedAt: savedAt))
        for _ in 1...3 {
            await device.restart()
            let limit = try #require(device.app.storage.loadLimit())
            #expect(limit.until.timeIntervalSinceNow < 6)
            #expect((limit.channels?[World.random]?.timeIntervalSinceNow ?? 0) < 6)
            let long = try #require(limit.channels?[World.general])
            #expect(long.timeIntervalSinceNow > 35_000 && long.timeIntervalSinceNow < 36_001)
        }
        let id = try #require(device.app.feed(World.random).send("soon").id)
        device.clock.advance(by: .seconds(6))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// A time that is over leaves `limit.wait`: with the next success, or at the next start.
    @Test(arguments: [false, true]) func aPassedTimeLeavesTheFile(atTheNextStart: Bool) async throws {
        let device = await Device.started()
        if atTheNextStart {
            let past = Date.now.addingTimeInterval(-1)
            try device.app.storage.saveLimit(
                SendLimit(signIn: #require(device.app.tokens.session?.key), until: past, channels: [World.general: past]))
            await device.restart()
        } else {
            await device.server.fail([.limited], in: World.general)
            _ = try #require(device.app.feed().send("limited").id)
            #expect(await until { device.clock.waiting == 1 })
            #expect(device.app.storage.loadLimit()?.channels?.count == 1)
            device.clock.advance(by: .seconds(10))
            #expect(await until { device.app.session.outbox?.busyChannels.isEmpty == true })
        }
        #expect(device.app.storage.loadLimit()?.channels == [:])
    }

    /// The time on a record of UL-823 is taken once: then `limit.wait` has it, also without the record,
    /// and what the record says no longer counts.
    @Test func theTimeOfAnOldRecordMovesToTheFile() async throws {
        let device = await Device.started()
        let key = device.app.tokens.session?.key
        func record(_ id: String, _ channel: String, failed: Bool) -> StoredMessage {
            let until = Date.now.addingTimeInterval(600)
            return StoredMessage(
                clientMsgId: id, channelId: channel, authorId: World.ada, signIn: key, body: "old", createdAt: .now,
                failed: failed, retryAt: failed ? until : nil, serverUntil: until)
        }
        let old = ClientMessageID.make()
        try device.app.storage.save(record(old, World.general, failed: true))
        await device.restart()
        #expect(device.app.feed().discard(old))
        await device.restart()
        _ = try #require(device.app.feed().send("new").id)
        #expect(await waitsTenMinutes(device))

        let stale = ClientMessageID.make()
        try device.app.storage.save(record(stale, World.random, failed: false))
        await device.restart()
        #expect(await until { await device.server.rows.map(\.key) == [stale] })
    }

    /// The same for the time on a message still waiting: the app ended during the wait, then the clock
    /// was set back three days.
    @Test func aClockSetBackDoesNotStretchAMessagesWait() async throws {
        let device = await Device.started()
        let id = ClientMessageID.make()
        let savedAt = Date.now.addingTimeInterval(3 * 86_400)
        try device.app.storage.save(
            StoredMessage(
                clientMsgId: id, channelId: World.general, authorId: World.ada, signIn: device.app.tokens.session?.key,
                body: "limited", createdAt: .now, failed: false, retryAt: savedAt.addingTimeInterval(600), attempts: 1,
                savedAt: savedAt))
        for _ in 1...3 {
            await device.restart()
            #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
            let left = try #require(device.files.first?.retryAt?.timeIntervalSinceNow)
            #expect(left > 500 && left < 601)
        }
        device.clock.advance(by: .seconds(601))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    enum Wait: CaseIterable { case message, channel }

    /// The time while the app is closed counts: of ten minutes written nine minutes ago one is left, for a message and
    /// for its channel.
    @Test(arguments: Wait.allCases) func aWaitGoesOnWhileTheAppIsClosed(of wait: Wait) async throws {
        let device = await Device.started()
        let id = ClientMessageID.make()
        let key = try #require(device.app.tokens.session?.key)
        let savedAt = Date.now.addingTimeInterval(-540)
        let due = savedAt.addingTimeInterval(600)
        try device.app.storage.save(
            StoredMessage(
                clientMsgId: id, channelId: World.general, authorId: World.ada, signIn: key, body: "limited",
                createdAt: savedAt, failed: false, retryAt: wait == .message ? due : nil,
                attempts: wait == .message ? 1 : nil, savedAt: wait == .message ? savedAt : nil))
        if wait == .channel {
            try device.app.storage.saveLimit(
                SendLimit(signIn: key, until: savedAt, channels: [World.general: due], savedAt: savedAt))
        }
        await device.restart(keepsWaits: false)
        // What the start itself took is gone from the minute, however slow the machine is.
        let left = due.timeIntervalSinceNow - 1
        if left > 0 {
            #expect(device.app.session.outbox?.pausedChannels == [World.general])
            device.clock.advance(by: .seconds(left))
            #expect(device.app.session.outbox?.pausedChannels == [World.general])
            #expect(await device.server.posts.isEmpty)
        }
        device.clock.advance(by: .seconds(60 - max(left, 0)))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// The only message the app was to send again is removed, or came another way: a new one does not
    /// wait for the backoff. It does wait for the server.
    @Test(arguments: [false, true]) func theBackoffEndsWithItsLastMessage(confirmed: Bool) async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":600000"#, header: "600")
        for fault in [OutboxServer.Fault.unavailable, .limited] {
            await device.server.fail([fault], in: World.general)
            let old = try #require(device.app.feed().send("old").id)
            #expect(await until {
                device.app.feed().outbox.map(\.delivery) == [.failed]
                    && device.app.session.outbox?.pausedChannels == [World.general]
            })
            if confirmed {
                device.app.session.outbox?.confirm([old], in: World.general)
            } else {
                #expect(device.app.feed().discard(old))
            }
            let new = try #require(device.app.feed().send("new").id)
            // Time stands still.
            if fault == .unavailable {
                #expect(await until { await device.server.rows.map(\.key) == [new] })
                #expect(await until { device.app.session.outbox?.busyChannels.isEmpty == true })
            } else {
                #expect(await waitsTenMinutes(device))
                #expect(await device.server.rows.count == 1)
            }
        }
    }

    /// The app itself writes when it stored a wait: the dates of a real 429, moved three days ahead as
    /// a wrong clock would have written them, hold no longer than the server said.
    @Test func theAppStoresWhenItWroteAWait() async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":600000"#, header: "600")
        await device.server.fail([.limited], in: World.general)
        let id = try #require(device.app.feed().send("limited").id)
        #expect(await until {
            device.app.feed().outbox.map(\.delivery) == [.failed]
                && device.app.session.outbox?.pausedChannels == [World.general]
        })
        func ahead(_ date: Date) -> Date { date.addingTimeInterval(3 * 86_400) }
        var record = try #require(device.files.first)
        record.retryAt = record.retryAt.map(ahead)
        record.serverUntil = record.serverUntil.map(ahead)
        record.savedAt = record.savedAt.map(ahead)
        try device.app.storage.save(record)
        let limit = try #require(device.app.storage.loadLimit())
        try device.app.storage.saveLimit(
            SendLimit(
                signIn: limit.signIn, until: ahead(limit.until), channels: limit.channels?.mapValues(ahead),
                savedAt: limit.savedAt.map(ahead)))
        await device.restart()
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        #expect(try #require(device.files.first?.retryAt?.timeIntervalSinceNow) < 601)
        #expect(try #require(device.app.storage.loadLimit()?.channels?[World.general]?.timeIntervalSinceNow) < 601)
        device.clock.advance(by: .seconds(601))
        #expect(await until { await device.server.rows.map(\.key) == [id] })
    }

    /// Seven tries of a message that is then removed are not the new one's: it gets all eight.
    @Test func aMessageWrittenAfterADeleteGetsAllItsTries() async throws {
        let device = await Device.started()
        let tries = Outbox.maxAttempts
        await device.server.fail(Array(repeating: .unavailable, count: 2 * tries - 1), in: World.general)
        /// Until the app has tried [id] [count] times, with the pauses between.
        func fail(_ id: String, times count: Int) async {
            for attempt in 1...count {
                #expect(await until {
                    await device.server.posts.count { $0.key == id } == attempt
                        && device.app.feed().outbox.map(\.delivery) == [.failed]
                        && device.app.session.outbox?.pausedChannels == (attempt < tries ? [World.general] : [])
                })
                if attempt < count { device.clock.advance(by: .seconds(10 << (attempt - 1))) }
            }
        }
        let old = try #require(device.app.feed().send("old").id)
        await fail(old, times: tries - 1)
        #expect(device.app.feed().discard(old))
        let new = try #require(device.app.feed().send("new").id)
        await fail(new, times: tries)
    }

    /// The device could neither mark nor delete the message: it stays, and a new one does not wait for
    /// the backoff that was its own.
    @Test func aFailedDeleteEndsTheBackoffForANewMessage() async throws {
        let device = await Device.started()
        await device.server.fail([.unavailable], in: World.general)
        let old = try #require(device.app.feed().send("old").id)
        #expect(await until { device.app.session.outbox?.pausedChannels == [World.general] })
        device.app.storage.faults.withLock { $0.delete = true; $0.revoke = true }
        #expect(!device.app.feed().discard(old))
        device.app.storage.faults.withLock { $0 = .init() }
        let new = try #require(device.app.feed().send("new").id)
        // Time stands still.
        #expect(await until { await device.server.rows.map(\.key) == [new] })
        #expect(await until { device.app.feed().outbox.map(\.clientMsgId) == [old] })
    }
}
