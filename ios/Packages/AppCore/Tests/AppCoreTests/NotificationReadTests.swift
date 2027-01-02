import Foundation
import Testing

@testable import AppCore

private let web = NotificationPlaces.channels["team/WEB"]!
private let ops = NotificationPlaces.channels["side/OPS"]!
private let list = "/api/notifications"
private let number = NotificationServer.number
private let slow = (429, #"{"statusCode":429,"code":"request.rate_limited","message":"Slow","retryAfterMs":60000}"#)

/// What is unread (UL-1004): the number on the bell, marking one and all, and the events. The rows are those of
/// `NotificationWorld.everything`.
@MainActor
struct NotificationReadTests {
    /// The list is open, the socket is up, and the number is there.
    private func world(_ about: [StoredNotification.About] = NotificationWorld.everything, pageSize: Int = 20) async -> NotificationWorld {
        let world = NotificationWorld()
        await world.open(about, pageSize: pageSize)
        world.server.events = [:]
        world.connect()
        #expect(await until { world.isStill && world.directory.unreadNotifications == about.count })
        await world.pass()
        return world
    }

    private func unread(_ world: NotificationWorld) -> [Int] { world.rows.indices.filter { world.rows[$0].isUnread } }
    private func asks(_ world: NotificationWorld) -> Int { world.server.count(number) }

    // MARK: the number

    /// From the sign-in on, with the list closed.
    @Test func theBellHasItsNumberBeforeTheListIsOpened() async {
        let world = NotificationWorld()
        world.store([.review, .review])
        world.directory.followNotifications()
        #expect(world.directory.unreadNotifications == nil)
        await world.pass()
        #expect(world.directory.unreadNotifications == 2)
        // Another window of the app.
        world.directory.followNotifications()
        await world.pass()
        #expect(asks(world) == 1 && world.server.count(list) == 0)
        world.connect()
        #expect(await until { self.asks(world) == 2 })
        world.server.events = [:]
        world.store([.review])
        world.deliver()
        await world.pass()
        #expect(world.directory.unreadNotifications == 3 && world.server.count(list) == 0)
    }

    @Test func aBurstIsOneRequest() async {
        let world = await world()
        let before = asks(world)
        for _ in 0..<5 { world.store([.review]) }
        world.server.markRead(world.server.items["a"]!.last!.id)
        world.deliver()
        #expect(world.directory.unreadNotifications == 10)
        await world.pass(.milliseconds(299))
        #expect(asks(world) == before)
        await world.pass(.milliseconds(1))
        #expect(world.directory.unreadNotifications == 14 && asks(world) == before + 1)
    }

    /// The answer may be from before the change.
    @Test func whatComesDuringARequestBringsOneMoreAfterIt() async {
        let world = await world()
        let before = asks(world)
        world.server.holds = { $0 == number }
        world.store([.review])
        world.deliver()
        await world.pass()
        #expect(world.server.isHeld(number))
        world.server.markRead(world.rows[3].id)
        world.server.markRead(world.rows[4].id)
        world.deliver()
        await world.pass(.seconds(1))
        #expect(asks(world) == before + 1)
        world.server.holds = { _ in false }
        world.server.release(number)
        #expect(await until { world.directory.unreadNotifications == 11 })
        await world.pass()
        #expect(world.directory.unreadNotifications == 9 && asks(world) == before + 2)
        await world.pass(.seconds(900))
        #expect(asks(world) == before + 2)
    }

    /// It may hang on the connection that is gone. It really ends, so there are never two.
    @Test func aConnectEndsTheRequestThatIsOut() async {
        let world = await world()
        world.server.holds = { $0 == number }
        world.connect()
        #expect(await until { world.server.isHeld(number) })
        world.server.markAllRead()
        world.connect()
        #expect(await until { world.server.ended == 1 && world.server.held.count == 1 })
        #expect(world.directory.unreadNotifications == 10)
        world.server.holds = { _ in false }
        world.server.release(number)
        #expect(await until { world.directory.unreadNotifications == 0 })
        let before = asks(world)
        await world.pass(.seconds(900))
        #expect(asks(world) == before)
    }

    /// The answer comes in the same moment as the connect, too late to be cancelled.
    @Test func anAnswerOfBeforeTheConnectSaysNothing() async {
        let world = await world()
        world.server.holds = { $0 == number }
        world.connect()
        #expect(await until { world.server.isHeld(number) })
        let before = asks(world)
        world.server.markAllRead()
        world.connect()
        world.server.release(number, as: (200, #"{"unreadCount":77}"#))
        #expect(await until { self.asks(world) == before + 1 && world.server.isHeld(number) })
        await quiet()
        #expect(world.directory.unreadNotifications == 10)
        world.server.holds = { _ in false }
        world.server.release(number)
        #expect(await until { world.directory.unreadNotifications == 0 })
    }

    @Test func aFailureKeepsTheNumberAndIsRepeatedLessAndLess() async {
        let world = await world()
        world.server.instead[number] = (503, "{}")
        world.store([.review])
        world.deliver()
        await world.pass()
        var before = asks(world)
        for pause in [10, 20, 40, 80, 160, 300, 300] {
            await world.pass(.seconds(pause - 1))
            // An event does not hurry it.
            world.hear(#"["notification:read",{"id":"\#(NotificationPlaces.uuid(5))","readAt":"2026-12-21T10:00:00.000Z"}]"#)
            await world.pass(.milliseconds(900))
            #expect(asks(world) == before, "\(pause)")
            await world.pass(.milliseconds(100))
            #expect(asks(world) == before + 1, "\(pause)")
            before += 1
        }
        #expect(world.directory.unreadNotifications == 10)
        // A connect asks at once, and the pauses begin anew.
        world.connect()
        #expect(await until { self.asks(world) == before + 1 })
        world.server.instead = [:]
        await world.pass(.seconds(10))
        #expect(world.directory.unreadNotifications == 11 && asks(world) == before + 2)
    }

    @Test func theReaderDoesNotWaitForARepeat() async {
        let world = await world()
        world.server.instead[number] = (503, "{}")
        world.connect()
        await world.pass(.zero)
        await world.pass(.seconds(10))
        world.server.instead = [:]
        world.server.markRead(world.rows[1].id)
        world.center.markRead(world.rows[0].id)
        await world.pass()
        #expect(world.directory.unreadNotifications == 8)
    }

    /// What the reader does during a request that fails does not wait for the repeat of that one.
    @Test func aPressDuringARequestThatFailsIsAskedForAtOnce() async {
        let world = await world()
        world.server.holds = { $0 == number }
        world.connect()
        #expect(await until { world.server.isHeld(number) })
        world.center.markRead(world.rows[0].id)
        #expect(await until { world.server.isRead(world.server.items["a"]!.last!, "a") })
        await quiet(rounds: 12)
        world.server.holds = { _ in false }
        world.server.release(number, as: (503, "{}"))
        #expect(await until { world.directory.unreadNotifications == 9 })
    }

    /// A good answer makes the pause short again.
    @Test func theRepeatsBeginAnewAfterAnAnswer() async {
        let world = await world()
        for _ in 0..<2 {
            world.server.instead[number] = (503, "{}")
            world.store([.review])
            world.deliver()
            await world.pass()
            await world.pass(.seconds(10))
            let before = asks(world)
            world.server.instead = [:]
            await world.pass(.seconds(19))
            #expect(asks(world) == before)
            await world.pass(.seconds(1))
            #expect(asks(world) == before + 1)
        }
        #expect(world.directory.unreadNotifications == 12)
    }

    /// An event during a request that fails does not make its repeat come sooner.
    @Test func anEventDuringARequestThatFailsWaitsForTheRepeat() async {
        let world = await world()
        world.server.holds = { $0 == number }
        world.connect()
        #expect(await until { world.server.isHeld(number) })
        world.store([.review])
        world.deliver()
        world.server.holds = { _ in false }
        world.server.release(number, as: (503, "{}"))
        let before = asks(world)
        await world.pass(.seconds(9))
        #expect(asks(world) == before)
        await world.pass(.seconds(1))
        #expect(asks(world) == before + 1 && world.directory.unreadNotifications == 11)
    }

    /// Each press would put it off.
    @Test func morePressesDoNotDelayTheRequest() async {
        let world = await world()
        let before = asks(world)
        world.center.refresh()
        await world.pass(.milliseconds(200))
        world.center.refresh()
        await world.pass(.milliseconds(100))
        #expect(asks(world) == before + 1)
    }

    /// The pause of another request ends while one for the number is still out, and an event came meanwhile.
    @Test func theEndOfAPauseStartsNoSecondRequest() async {
        let world = await world()
        world.server.holds = { $0 == number }
        world.connect()
        #expect(await until { world.server.isHeld(number) })
        world.server.instead[NotificationServer.read] = (429, #"{"statusCode":429,"code":"request.rate_limited","message":"Slow","retryAfterMs":5000}"#)
        world.center.markRead(world.rows[0].id)
        await quiet(rounds: 12)
        let before = asks(world)
        await world.pass(.seconds(6))
        #expect(asks(world) == before && world.server.held.count { $0.path == number } == 1)
    }

    /// Only the list was told to wait, and nothing has changed the number.
    @Test func theEndOfAPauseAsksNothingThatNobodyWants() async {
        let world = await world()
        world.server.instead[list] = slow
        world.directory.noteRefused(ops, askedAt: 0)
        #expect(await until { world.center.failed })
        world.server.instead = [:]
        let before = (asks(world), world.server.count(list))
        world.directory.noteMayBeBack()
        await world.pass(.seconds(60))
        #expect(asks(world) == before.0 && world.server.count(list) == before.1 + 1)
    }

    @Test func withoutAnAnswerTheRequestEnds() async {
        let world = await world()
        world.server.holds = { $0 == number }
        world.connect()
        #expect(await until { world.server.isHeld(number) && world.clock.waiting >= 1 })
        await world.pass(NotificationCount.limit)
        #expect(world.server.ended == 1)
        await world.pass(.seconds(10))
        #expect(world.server.held.count == 1)
    }

    /// In the background too.
    @Test func withoutAConnectionNothingAsksByItself() async {
        let world = await world()
        world.server.instead[number] = (503, "{}")
        world.connect()
        await world.pass(.zero)
        world.disconnect()
        world.server.instead = [:]
        let before = asks(world)
        await world.pass(.seconds(900))
        #expect(asks(world) == before)
        // The reader still does.
        world.center.refresh()
        await world.pass()
        #expect(asks(world) == before + 1)
        // And once: that one fails.
        world.server.instead[number] = (NotificationServer.offline, "")
        world.center.refresh()
        await world.pass()
        await world.pass(.seconds(900))
        #expect(asks(world) == before + 2)
        world.server.instead = [:]
        world.server.markAllRead()
        world.connect()
        #expect(await until { world.directory.unreadNotifications == 0 })
    }

    /// An event waits its 300 ms when the connection goes.
    @Test func whatAnEventWantedWaitsForTheConnect() async {
        let world = await world()
        let before = asks(world)
        world.store([.review])
        world.deliver()
        world.disconnect()
        await world.pass(.seconds(900))
        #expect(asks(world) == before)
    }

    @Test func aPauseOfTheServerHoldsTheNumberBackWhoeverHeardIt() async {
        for cause in [list, number, NotificationServer.read, NotificationServer.readAll] {
            let world = await world()
            world.server.instead[cause] = slow
            switch cause {
            case list: world.center.refresh()
            case number: world.connect()
            case NotificationServer.read: world.center.markRead(world.rows[0].id)
            default: world.center.readAll()
            }
            await world.pass()
            let before = asks(world)
            world.server.instead = [:]
            world.server.markRead(world.rows[2].id)
            world.deliver()
            await world.pass(.seconds(58))
            #expect(asks(world) == before, "\(cause)")
            // A press still goes out.
            world.center.markRead(world.rows[1].id)
            #expect(await until { world.server.count(NotificationServer.read + world.rows[1].id) == 1 })
            await world.pass(.seconds(3))
            #expect(world.directory.unreadNotifications == 8 && asks(world) == before + 1, "\(cause)")
        }
    }

    @Test func thePauseOfTheNumberHoldsTheListBack() async {
        let world = await world()
        world.server.instead[number] = slow
        world.connect()
        #expect(await until { world.isStill })
        await world.pass(.zero)
        let before = world.server.count(list)
        world.directory.noteRefused(ops, askedAt: 0)
        await world.pass(.seconds(59))
        #expect(world.server.count(list) == before)
        await world.pass(.seconds(1))
        #expect(world.server.count(list) == before + 1)
    }

    /// A press before the connection went is long over by the end of the pause.
    @Test func theEndOfAPauseAsksNothingWithoutAConnection() async {
        let world = await world()
        world.server.instead[number] = slow
        world.connect()
        await world.pass(.zero)
        world.server.instead = [:]
        world.center.markRead(world.rows[0].id)
        await world.pass()
        world.disconnect()
        let before = asks(world)
        await world.pass(.seconds(60))
        await world.pass(.seconds(900))
        #expect(asks(world) == before)
        world.connect()
        #expect(await until { world.directory.unreadNotifications == 9 })
    }

    @Test func aServerThatAnswersAgainIsAskedAtOnce() async {
        let world = await world()
        world.server.instead[number] = (503, "{}")
        world.connect()
        await world.pass(.zero)
        world.server.instead = [:]
        world.server.markAllRead()
        world.directory.catchUpCompleted()
        #expect(await until { world.directory.unreadNotifications == 0 })
        let before = asks(world)
        world.directory.catchUpCompleted()
        await world.pass()
        #expect(asks(world) == before)
    }

    /// The server and the site count what the reader has lost too.
    @Test func aLostPlaceChangesNoNumber() async {
        let world = await world()
        world.server.lost["a"] = [ops]
        world.directory.noteRefused(ops, askedAt: 0)
        #expect(await until { world.isStill && world.hidden == [6] })
        await world.pass()
        #expect(world.directory.unreadNotifications == 10 && world.rows[6].isUnread)
        world.center.markRead(world.rows[6].id)
        await world.pass()
        #expect(world.directory.unreadNotifications == 9 && !world.rows[6].isUnread && world.hidden == [6])
    }

    // MARK: new rows

    @Test func aNewRowTakesItsPlaceWithoutARequest() async {
        let world = await world()
        let before = world.server.count(list)
        world.store([.mention(channel: web), .assigned(slug: "team", project: "WEB")])
        let events = world.server.events["a"]!
        // The older one last, and one of them twice.
        for event in [events[1], events[0], events[1]] { world.hear(event) }
        #expect(world.rows.map(\.id) == world.server.items["a"]!.reversed().map(\.id))
        #expect(world.rows[0].target != nil && world.rows[0].isUnread)
        await world.pass()
        #expect(world.server.count(list) == before)
    }

    /// It would stand alone under a gap; its page brings it.
    @Test func aRowOlderThanThePagesHereIsNotShown() async {
        let world = await world(pageSize: 4)
        let old = world.server.items["a"]![0]
        world.hear(world.server.new(old, "a"))
        #expect(world.rows.count == 4 && world.center.hasOlder)
        world.center.showOlder()
        #expect(await world.settle())
        world.center.showOlder()
        #expect(await world.settle())
        #expect(world.rows.count == 10 && !world.center.hasOlder)
        // With all pages here it is one of them.
        let first = StoredNotification(number: 1, about: .review)
        world.server.items["a"]!.insert(first, at: 0)
        world.hear(world.server.new(first, "a"))
        #expect(world.rows.last?.id == first.id)
    }

    /// The answer was made before it.
    @Test(arguments: [true, false]) func aNewRowOutlivesTheReadThatIsOut(isOlder: Bool) async throws {
        let world = await world(pageSize: 4)
        world.server.holds = { $0.hasPrefix(list) }
        if isOlder { world.center.showOlder() } else { world.center.refresh() }
        #expect(await until { world.server.isHeld(list) })
        world.server.events = [:]
        world.store([.mention(channel: web)])
        world.deliver()
        #expect(world.rows.count == 5)
        // Read meanwhile on another device.
        world.server.markRead(world.server.items["a"]!.last!.id)
        world.deliver()
        world.server.release()
        // One more read would be held, and the wait below has no end then.
        try #require(await world.settle())
        #expect(world.rows.map(\.id) == world.server.items["a"]!.reversed().map(\.id).prefix(isOlder ? 9 : 5).map(\.self))
        #expect(!unread(world).contains(0) && world.rows[0].target != nil)
        // The next answer has it itself.
        world.server.items["a"]!.removeLast()
        world.server.holds = { _ in false }
        await world.center.refreshed()
        #expect(world.rows.first?.id == world.server.items["a"]!.last!.id)
    }

    /// The event was written before the channel was lost and is heard after it.
    @Test func aLateEventNamesNoLostPlace() async {
        let world = await world()
        world.store([.mention(channel: ops)])
        world.server.holds = { $0.hasPrefix(list) }
        world.server.lost["a"] = [ops]
        world.directory.noteRefused(ops, askedAt: 0)
        #expect(await until { world.server.isHeld(list) })
        world.deliver()
        #expect(world.hidden == [0, 7, 10] && world.rows[0].target == nil)
        world.server.holds = { _ in false }
        world.server.release()
        #expect(await until { world.isStill && world.hidden == [0, 7] })
    }

    /// The same after the read that the loss had led to has failed: one more.
    @Test func aLateEventOfALostPlaceHasTheListRead() async {
        let world = await world()
        world.server.instead[list] = (503, "{}")
        world.directory.noteRefused(ops, askedAt: 0)
        #expect(await until { world.center.failed && world.isStill })
        world.server.instead = [:]
        world.store([.mention(channel: ops)])
        world.deliver()
        #expect(world.hidden == [0, 7, 10])
        #expect(await until { world.isStill && world.hidden.isEmpty })
    }

    /// The lists lacked the channel once and have it again, and nothing here was of it: the event is from before that.
    @Test(arguments: [true, false]) func aLateEventNamesNoPlaceThatWasGoneMeanwhile(duringRead: Bool) async throws {
        let world = await world([.mention(channel: web)])
        func lists(_ channels: Set<String>) {
            world.center.listed("side", projects: ["OPS"], joined: ["OPS"], channels: channels, answeredAt: SavedOrder.next())
        }
        lists([ops])
        world.server.holds = { duringRead && $0.hasPrefix(list) }
        if duringRead {
            world.center.refresh()
            try #require(await until { world.server.isHeld(list) })
        }
        // Its answer lacks the row.
        world.store([.mention(channel: ops)])
        lists([])
        lists([ops])
        world.server.holds = { _ in false }
        if duringRead {
            // Closed, so the one more read that this wants does not go out.
            world.center.disappear(in: world.window)
            world.server.release()
        }
        try #require(await world.settle())
        // Nothing is read now, so only the newest lists are kept.
        lists([ops])
        world.server.holds = { $0.hasPrefix(list) }
        world.deliver()
        #expect(world.rows.count == 2 && world.hidden == [0])
        if duringRead { world.center.appear(in: world.window) }
        try #require(await until { world.server.isHeld(list) })
        world.server.holds = { _ in false }
        world.server.release()
        #expect(await until { world.isStill && world.hidden.isEmpty })
        // What was gone before that read bars nothing that comes after it.
        world.store([.mention(channel: ops)])
        let before = world.server.count(list)
        world.deliver()
        #expect(world.rows.count == 3 && world.hidden.isEmpty && world.server.count(list) == before)
    }

    /// Only a read says whether the old rows still hold.
    @Test func anEventEndsNoDoubt() async {
        let world = await world()
        world.server.holds = { $0.hasPrefix(list) }
        world.connect()
        #expect(await until { world.server.isHeld(list) })
        world.server.events = [:]
        world.store([.review])
        world.deliver()
        #expect(world.rows.count == 11)
        await world.pass(.seconds(2))
        #expect(world.center.rows == nil)
        world.server.release()
        #expect(await until { world.rows.count == 11 })
    }

    @Test func anEventThatCannotBeReadHasBothRead() async {
        for event in [#"["notification:new",{"notification":{"id":7}}]"#, #"["notification:read",{"some":1}]"#, #"["notification:read",{"all":true}]"#] {
            let world = await world()
            let before = (world.server.count(list), asks(world))
            world.hear(event)
            #expect(await until { world.server.count(list) == before.0 + 1 && world.isStill })
            await world.pass()
            #expect(asks(world) == before.1 + 1)
            // With the list closed and empty nothing but the number is asked for.
            world.center.disappear(in: world.window)
            world.connect()
            world.hear(event)
            await world.pass()
            #expect(world.server.count(list) == before.0 + 1)
        }
    }

    // MARK: one

    @Test func aTapMarksAtOnceAndOnce() async {
        let world = await world()
        world.server.holds = { $0.hasPrefix(NotificationServer.read) || $0.contains("aroundMessageId") }
        let id = world.rows[0].id
        world.opening.open(world.rows[0])
        #expect(unread(world) == Array(1..<10) && world.opening.openingID == id)
        world.opening.open(world.rows[0])
        world.center.markRead(id)
        #expect(await until { world.server.held.count == 2 })
        #expect(world.server.asked.count { $0 == "PATCH \(NotificationServer.read)\(id)" } == 1)
        // Nothing is taken off the number here.
        #expect(world.directory.unreadNotifications == 10)
        world.server.holds = { _ in false }
        while world.server.isHolding { world.server.release() }
        #expect(await until { world.opening.opened == 1 })
        world.deliver()
        await world.pass()
        #expect(world.directory.unreadNotifications == 9 && unread(world) == Array(1..<10))
    }

    /// Whatever becomes of the opening, and also when there is nothing to open.
    @Test func aTapThatOpensNothingMarksToo() async {
        let world = await world()
        world.server.instead["aroundMessageId"] = (503, "{}")
        await world.tap(0)
        #expect(world.opening.failure != nil)
        await world.tap(4)
        await world.tap(9)
        await world.pass()
        #expect(unread(world) == [1, 2, 3, 5, 6, 7, 8] && world.directory.unreadNotifications == 7)
        #expect(world.opening.opened == 0 && !world.center.readFailed)
    }

    @Test(arguments: [503, 429, 403, NotificationServer.offline]) func whatTheServerDidNotTakeIsUnreadAgain(status: Int) async {
        let world = await world()
        world.server.instead[NotificationServer.read] = status == 403 ? NotificationServer.refusal(403, "auth.email_unverified") : (status, "{}")
        world.center.markRead(world.rows[2].id)
        world.center.markRead(world.rows[3].id)
        #expect(unread(world).count == 8)
        #expect(await until { world.center.readFailed && self.unread(world).count == 10 })
        let before = world.server.count(NotificationServer.read)
        await world.pass(.seconds(900))
        #expect(world.server.count(NotificationServer.read) == before)
        world.server.instead = [:]
        world.center.retryRead()
        #expect(!world.center.readFailed)
        await world.pass()
        #expect(unread(world) == [0, 1, 4, 5, 6, 7, 8, 9] && world.directory.unreadNotifications == 8)
    }

    /// The server has done it, and only its event tells.
    @Test func aLostAnswerIsSettledByTheEvent() async {
        let world = await world()
        world.server.holds = { $0.hasPrefix(NotificationServer.read) }
        world.center.markRead(world.rows[0].id)
        #expect(await until { world.server.isHolding })
        world.server.release(as: (503, "{}"))
        #expect(await until { world.center.readFailed })
        world.deliver()
        #expect(!world.center.readFailed && unread(world) == Array(1..<10))
        await world.pass()
        #expect(world.directory.unreadNotifications == 9)
    }

    enum Otherwise: CaseIterable { case one, all, list }

    /// The row was read in another way while its marking was out. There is nothing to try again, also while the server's pause
    /// holds the number back.
    @Test(arguments: Otherwise.allCases, [503, 429]) func aMarkingThatFailsAfterTheRowWasReadIsNoFailure(how: Otherwise, status: Int) async {
        let world = await world()
        world.server.holds = { $0.hasPrefix(NotificationServer.read) }
        world.center.markRead(world.rows[0].id)
        #expect(await until { world.server.isHolding })
        switch how {
        case .one: world.deliver()
        case .all:
            world.server.markAllRead()
            world.deliver()
        case .list:
            world.center.refresh()
            #expect(await world.settle())
        }
        world.server.release(as: status == 429 ? slow : (503, "{}"))
        await quiet(rounds: 20)
        #expect(!world.center.readFailed && !world.rows[0].isUnread)
    }

    /// The new try finds that the notification is gone. Until the list says so too there is nothing more to try.
    @Test func aFailedRowThatIsGoneIsNoFailure() async {
        let world = await world()
        world.server.instead[NotificationServer.read] = (503, "{}")
        world.center.markRead(world.rows[0].id)
        #expect(await until { world.center.readFailed })
        world.server.instead = [:]
        world.server.items["a"]!.removeLast()
        world.server.holds = { $0.hasPrefix(list) }
        world.center.retryRead()
        #expect(await until { world.server.isHeld(list) })
        #expect(!world.center.readFailed && world.rows.count == 10)
    }

    /// The list says that all was read, and the number does not come. A later row is no part of the old failure.
    @Test func aFailedReadAllEndsWithTheListToo() async {
        let world = await world([])
        world.store([.review])
        world.deliver()
        world.server.instead = [NotificationServer.readAll: (503, "{}"), number: (503, "{}")]
        world.center.readAll()
        #expect(await until { world.center.readFailed })
        world.server.markAllRead()
        world.server.events = [:]
        world.center.refresh()
        #expect(await world.settle())
        #expect(!world.center.readFailed && unread(world).isEmpty)
        world.store([.review])
        world.deliver()
        #expect(unread(world) == [0] && !world.center.readFailed)
    }

    /// "Read all" failed, and the reader marks the only one: nothing is left to try while that is out. The number does not know of it yet.
    @Test(arguments: [true, false]) func aFailedReadAllWaitsForTheMarkingOfTheLastOne(isTaken: Bool) async {
        let world = await world([])
        world.store([.review])
        world.deliver()
        world.server.instead[NotificationServer.readAll] = (503, "{}")
        world.center.readAll()
        #expect(await until { world.center.readFailed })
        world.server.holds = { $0.hasPrefix(NotificationServer.read) }
        world.center.markRead(world.rows[0].id)
        #expect(await until { world.server.isHolding })
        #expect(!world.center.readFailed && !world.center.hasUnread)
        world.server.release(as: isTaken ? nil : (503, "{}"))
        await quiet(rounds: 20)
        #expect(world.center.readFailed == !isTaken)
    }

    /// Neither the answer nor the event has come: the next list tells.
    @Test func aLostAnswerIsSettledByTheList() async {
        let world = await world()
        world.server.holds = { $0.hasPrefix(NotificationServer.read) }
        world.center.markRead(world.rows[0].id)
        #expect(await until { world.server.isHolding })
        world.server.release(as: (503, "{}"))
        #expect(await until { world.center.readFailed })
        world.center.refresh()
        #expect(await world.settle())
        #expect(!world.center.readFailed && unread(world) == Array(1..<10))
    }

    @Test func aPressWithoutAnAnswerEnds() async {
        let world = await world()
        world.server.holds = { $0.hasPrefix(NotificationServer.read) || $0 == NotificationServer.readAll }
        world.center.markRead(world.rows[0].id)
        world.center.readAll()
        #expect(await until { world.server.held.count == 2 })
        await world.pass(NotificationCenterStore.pageLimit)
        #expect(world.center.readFailed && !world.center.isReadingAll && unread(world).count == 10)
    }

    @Test func aRowThatIsNotThereAnyMoreIsNoFailure() async {
        let world = await world()
        let id = world.rows[0].id
        world.server.items["a"]!.removeLast()
        world.center.markRead(id)
        #expect(await until { world.isStill && world.rows.count == 9 })
        #expect(!world.center.readFailed)
    }

    /// A list, or the event of the row itself, from before it was read.
    @Test(arguments: [true, false]) func anOlderAnswerDoesNotTakeAReadingBack(isHere: Bool) async {
        let world = await world()
        world.server.holds = { $0.hasPrefix(list) }
        world.center.refresh()
        #expect(await until { world.server.isHeld(list) })
        let (first, late) = (world.rows[0].id, world.server.new(world.server.items["a"]!.last!, "a"))
        world.server.holds = { _ in false }
        if isHere { world.center.markRead(first) } else { world.server.markRead(first) }
        #expect(await until { world.server.isRead(world.server.items["a"]!.last!, "a") })
        world.deliver()
        await quiet(rounds: 12)
        world.server.release(list)
        #expect(await world.settle())
        #expect(unread(world) == Array(1..<10))
        world.hear(late)
        #expect(unread(world) == Array(1..<10))
    }

    @Test func aReadingThatOvertakesItsRowCounts() async {
        let world = await world()
        world.store([.review])
        world.server.markRead(world.server.items["a"]!.last!.id)
        let events = world.server.events["a"]!
        world.hear(events[1].replacingOccurrences(of: "0190f5c4", with: "0190F5C4"))
        world.hear(events[0])
        #expect(world.rows.count == 11 && !world.rows[0].isUnread)
    }

    // MARK: all

    /// Its answer and its event say the same moment: one read of the list for both. What comes meanwhile stays unread.
    @Test func allAreReadByTheMomentOfTheServer() async {
        let world = await world()
        world.server.holds = { $0 == NotificationServer.readAll }
        world.center.readAll()
        world.center.readAll()
        #expect(world.center.isReadingAll && unread(world).count == 10)
        #expect(await until { world.server.isHolding })
        // Two, so that one is of another minute.
        world.store([.review, .review])
        // The answer comes before the event of the same moment.
        let moment = world.server.events["a"]!.removeFirst()
        world.deliver()
        #expect(unread(world).count == 12)
        let before = world.server.count(list)
        world.server.holds = { $0.hasPrefix(list) }
        world.server.release(NotificationServer.readAll)
        #expect(await until { !world.center.isReadingAll && world.server.isHeld(list) })
        #expect(unread(world).contains(0) && unread(world).allSatisfy { $0 < 2 })
        world.hear(moment)
        world.server.holds = { _ in false }
        world.server.release(list)
        #expect(await world.settle())
        await world.pass()
        #expect(unread(world) == [0, 1] && world.directory.unreadNotifications == 2)
        #expect(world.server.count(list) == before + 1 && world.server.count(NotificationServer.readAll) == 1)
    }

    /// Committed late: of before the moment, and still unread. The list tells, and the moment told again takes nothing back.
    @Test func theSameMomentToldAgainChangesNothing() async {
        let world = await world([.review, .review, .review])
        world.server.markAllRead()
        let event = world.server.events["a"]!.last!
        world.deliver()
        #expect(unread(world).isEmpty)
        #expect(await world.settle())
        // 104 is of a minute of its own, 103 is not.
        world.server.items["a"]!.removeLast()
        world.store([.review])
        let late = StoredNotification(number: 50, about: .review)
        world.server.items["a"]!.insert(late, at: 0)
        await world.center.refreshed()
        #expect(world.rows.last?.id == late.id && world.rows.last?.isUnread == true)
        let before = world.server.count(list)
        world.hear(event)
        await world.pass()
        #expect(world.rows.last?.isUnread == true && world.server.count(list) == before)
        #expect(world.directory.unreadNotifications == 1)
    }

    /// Two "Read all" that cross: the older one changes no row, and the list is read once.
    @Test func anOlderMomentAfterANewerOneHasTheListRead() async {
        let world = await world()
        world.server.markAllRead()
        world.store([.review, .review])
        world.server.markAllRead()
        let events = world.server.events["a"]!
        for event in events where !event.contains("upTo") { world.hear(event) }
        let moments = events.filter { $0.contains("upTo") }
        world.hear(moments[1])
        #expect(await world.settle())
        #expect(unread(world).isEmpty)
        let before = world.server.count(list)
        world.hear(moments[0])
        #expect(await until { world.server.count(list) == before + 1 && world.isStill })
        // The newer one is still the last.
        world.hear(moments[1])
        #expect(await until { world.isStill })
        #expect(world.server.count(list) == before + 1)
    }

    @Test(arguments: [true, false]) func aListOnItsWayIsCorrected(isOlder: Bool) async {
        let world = await world(pageSize: 4)
        world.server.holds = { $0.hasPrefix(list) }
        if isOlder { world.center.showOlder() } else { world.center.refresh() }
        #expect(await until { world.server.isHeld(list) })
        world.server.markAllRead()
        world.deliver()
        world.server.release()
        // The next one is out, as the answer may lack what was committed late.
        #expect(await until { world.server.isHeld(list) && world.rows.count == (isOlder ? 8 : 4) })
        #expect(unread(world).isEmpty)
        world.server.holds = { _ in false }
        world.server.release()
        #expect(await world.settle())
        #expect(unread(world).isEmpty)
    }

    /// A new one came during that read too, before all were read: the answer lacks it.
    @Test func aNewRowThatWasReadWithAllStaysRead() async {
        let world = await world()
        world.server.holds = { $0.hasPrefix(list) }
        world.center.refresh()
        #expect(await until { world.server.isHeld(list) })
        world.store([.review])
        world.server.markAllRead()
        world.deliver()
        world.server.release()
        #expect(await until { world.server.isHeld(list) })
        #expect(world.rows.count == 11 && unread(world).isEmpty)
    }

    @Test func allReadElsewhereChangesTheNumber() async {
        let world = await world()
        world.server.markAllRead()
        world.deliver()
        await world.pass()
        #expect(world.directory.unreadNotifications == 0 && unread(world).isEmpty)
    }

    @Test func allOfThemAlsoWhatIsFurtherDown() async {
        let world = await world(pageSize: 4)
        for row in world.rows { world.server.markRead(row.id) }
        world.deliver()
        await world.pass()
        #expect(unread(world).isEmpty && world.center.hasUnread)
        world.center.readAll()
        #expect(await until { !world.center.isReadingAll && world.isStill })
        await world.pass()
        #expect(world.directory.unreadNotifications == 0 && !world.center.hasUnread)
        world.center.readAll()
        #expect(!world.center.isReadingAll && world.server.count(NotificationServer.readAll) == 1)
    }

    /// Rows that the number does not know of yet.
    @Test func anUnreadRowIsEnoughToReadAll() async {
        let world = await world([])
        #expect(!world.center.hasUnread)
        world.store([.review])
        world.deliver()
        #expect(world.center.hasUnread)
    }

    @Test func aFailedReadAllIsToldUntilAllIsRead() async {
        let world = await world()
        world.server.instead[NotificationServer.readAll] = (503, "{}")
        world.center.readAll()
        #expect(await until { world.center.readFailed && !world.center.isReadingAll })
        #expect(unread(world).count == 10)
        world.center.retryRead()
        #expect(!world.center.readFailed && world.center.isReadingAll)
        #expect(await until { world.center.readFailed })
        // On another device. What comes later is no part of that failure.
        world.server.markAllRead()
        world.deliver()
        await world.pass()
        #expect(!world.center.readFailed)
        world.store([.review, .review])
        world.deliver()
        await world.pass()
        #expect(!world.center.readFailed && unread(world).contains(0))
    }

    /// All were read on another device while it was out. That it fails then is nothing to tell, also not once a new row comes.
    @Test(arguments: [503, 429]) func aReadAllThatFailsWithNothingLeftIsForgotten(status: Int) async {
        let world = await world([.review])
        world.server.holds = { $0 == NotificationServer.readAll }
        world.center.readAll()
        #expect(await until { world.server.isHolding })
        world.server.markAllRead()
        world.deliver()
        await world.pass()
        #expect(world.directory.unreadNotifications == 0 && !world.center.hasUnread)
        world.server.release(as: status == 429 ? slow : (503, "{}"))
        #expect(await until { !world.center.isReadingAll })
        #expect(!world.center.readFailed)
        world.store([.review, .review])
        world.deliver()
        #expect(unread(world) == [0, 1] && !world.center.readFailed)
        await world.pass(.seconds(61))
        await world.pass()
        #expect(world.directory.unreadNotifications == 2 && !world.center.readFailed)
    }

    /// The server has done it, and its event comes before the failure. The number is still the old one, also of what is further down.
    @Test(arguments: [4, 20]) func aReadAllThatItsEventHasSettledIsNoFailure(pageSize: Int) async {
        let world = await world(pageSize: pageSize)
        world.server.holds = { $0 == NotificationServer.readAll }
        world.center.readAll()
        #expect(await until { world.server.isHolding })
        world.store([.review, .review])
        world.deliver()
        world.server.release(as: (503, "{}"))
        #expect(await until { !world.center.isReadingAll })
        #expect(world.directory.unreadNotifications == 10 && !world.center.readFailed && world.center.readFailures == 0)
        await world.pass()
        #expect(!world.center.readFailed && unread(world).contains(0))
    }

    /// An earlier "Read all" of another device, told late: what is further down, but newer than that, is still unread.
    @Test func aLateEventOfAnEarlierReadAllLeavesTheFailure() async {
        let world = await world(pageSize: 4)
        for row in world.rows { world.server.markRead(row.id) }
        world.deliver()
        await world.pass()
        world.server.instead[NotificationServer.readAll] = (503, "{}")
        world.center.readAll()
        #expect(await until { world.center.readFailed })
        world.hear(#"["notification:read",{"all":true,"upTo":"\#(world.server.createdAt(world.server.items["a"]![2])).500Z"}]"#)
        #expect(world.center.readFailed)
    }

    /// Without a list only the number tells that nothing was left, and the next one is not of that failure.
    @Test func aReadAllThatFailsWithNothingLeftIsForgottenWithoutAList() async {
        let world = await world()
        world.server.instead[list] = (503, "{}")
        world.connect()
        #expect(await until { world.center.rows == nil && world.center.failed })
        await world.pass()
        world.server.holds = { $0 == NotificationServer.readAll }
        world.center.readAll()
        #expect(await until { world.server.isHolding })
        world.server.markAllRead()
        world.deliver()
        await world.pass()
        #expect(world.directory.unreadNotifications == 0)
        world.server.release(as: (503, "{}"))
        #expect(await until { !world.center.isReadingAll })
        world.store([.review])
        world.deliver()
        await world.pass()
        #expect(world.directory.unreadNotifications == 1 && world.center.rows == nil && !world.center.readFailed)
    }

    /// An event was lost, so the number told of one more than the rows. The whole list tells all, also before the next number.
    @Test func aFailedReadAllEndsWithTheWholeListBeforeTheNumber() async {
        let world = await world()
        world.store([.review])
        world.server.events = [:]
        world.center.markRead(world.rows[0].id)
        await world.pass()
        #expect(world.directory.unreadNotifications == 10 && unread(world).count == 9)
        world.server.instead[NotificationServer.readAll] = (503, "{}")
        world.center.readAll()
        #expect(await until { world.center.readFailed })
        await world.pass()
        for item in world.server.items["a"]! { world.server.markRead(item.id) }
        world.store([.review])
        world.server.events = [:]
        world.server.holds = { $0 == number }
        world.center.refresh()
        #expect(await until { unread(world) == [0] })
        #expect(!world.center.readFailed && world.directory.unreadNotifications != 1)
    }

    enum Order: CaseIterable { case newFirst, readFirst, listOnly, newDuringThePress }

    /// It failed with unread rows, which are then read one by one elsewhere while a new one comes: the number never says 0, and the new
    /// row is no part of that failure.
    @Test(arguments: Order.allCases, [4, 20]) func aNewRowIsNoPartOfAnEarlierFailure(order: Order, pageSize: Int) async {
        let world = await world(pageSize: pageSize)
        world.server.instead[NotificationServer.readAll] = (503, "{}")
        world.server.holds = { $0 == NotificationServer.readAll }
        world.center.readAll()
        #expect(await until { world.server.isHolding })
        if order == .newDuringThePress {
            world.store([.review])
            world.deliver()
        }
        world.server.release()
        #expect(await until { world.center.readFailed })
        await world.pass()
        let old = world.server.items["a"]!.prefix(10)
        if order == .newFirst { world.store([.review]) }
        for item in old { world.server.markRead(item.id) }
        if order == .readFirst || order == .listOnly { world.store([.review]) }
        if order == .listOnly {
            world.server.events = [:]
            world.center.refresh()
            #expect(await world.settle())
        }
        world.deliver()
        await world.pass()
        #expect(unread(world) == [0] && world.directory.unreadNotifications == 1)
        #expect(!world.center.readFailed && world.center.hasUnread)
    }

    /// What failed may be further down than the rows that are here, or not here at all.
    @Test func aFailedReadAllIsToldForWhatIsFurtherDown() async {
        let world = await world(pageSize: 4)
        for row in world.rows { world.server.markRead(row.id) }
        world.deliver()
        await world.pass()
        world.server.instead[NotificationServer.readAll] = (503, "{}")
        world.center.readAll()
        #expect(await until { world.center.readFailed })
        world.store([.review])
        world.deliver()
        await world.pass()
        #expect(world.center.readFailed && unread(world) == [0])
        world.center.showOlder()
        #expect(await world.settle())
        #expect(world.center.readFailed)
    }

    /// The number that counts the new one comes before the list that holds it.
    @Test func aFailedReadAllEndsWithTheListAfterTheNumber() async {
        let world = await world(pageSize: 4)
        for row in world.rows { world.server.markRead(row.id) }
        world.deliver()
        await world.pass()
        world.server.instead[NotificationServer.readAll] = (503, "{}")
        world.center.readAll()
        #expect(await until { world.center.readFailed })
        await world.pass()
        for item in world.server.items["a"]! { world.server.markRead(item.id) }
        world.store([.review])
        world.server.events = [:]
        world.server.holds = { $0.hasPrefix(list) }
        world.center.refresh()
        await world.pass()
        #expect(await until { world.server.isHolding && world.directory.unreadNotifications == 1 })
        world.server.holds = { _ in false }
        world.server.release(list)
        #expect(await world.settle())
        #expect(unread(world) == [0] && !world.center.readFailed && world.center.hasUnread)
    }

    /// So many came since that no row of then is here: what is unread further down may be new too. "Read all" itself is still there.
    @Test func aFailedReadAllEndsWhenOnlyLaterRowsAreHere() async {
        let world = await world(pageSize: 4)
        world.server.instead[NotificationServer.readAll] = (503, "{}")
        world.center.readAll()
        #expect(await until { world.center.readFailed })
        world.store([.review, .review, .review, .review, .review])
        world.server.events = [:]
        world.center.refresh()
        #expect(await world.settle())
        await world.pass()
        #expect(world.rows.count == 4 && !world.center.readFailed && world.center.hasUnread)
    }

    /// Nothing tells which rows were there at a press without a list: an event may have been lost. So it is told until the list comes.
    @Test(arguments: [4, 20]) func aFailedReadAllWithoutAListEndsWithTheList(pageSize: Int) async {
        let world = await world(pageSize: pageSize)
        world.server.instead = [list: (503, "{}"), NotificationServer.readAll: (503, "{}")]
        world.connect()
        #expect(await until { world.center.rows == nil && world.center.failed })
        await world.pass()
        world.center.readAll()
        #expect(await until { world.center.readFailed })
        world.store([.review])
        world.server.events = [:]
        world.server.instead = [:]
        world.center.refresh()
        #expect(await world.settle())
        #expect(!world.center.readFailed && world.rows.count == min(pageSize, 11) && world.center.hasUnread)
    }

    /// The list comes while that press is out: it is about these rows.
    @Test func aListDuringAReadAllTellsWhatItIsAbout() async {
        let world = await world()
        world.server.instead = [list: (503, "{}"), NotificationServer.readAll: (503, "{}")]
        world.connect()
        #expect(await until { world.center.rows == nil && world.center.failed })
        await world.pass()
        world.server.holds = { $0 == NotificationServer.readAll }
        world.center.readAll()
        #expect(await until { world.server.isHolding })
        world.server.instead[list] = nil
        world.center.refresh()
        #expect(await until { world.rows.count == 10 })
        world.server.release()
        #expect(await until { world.center.readFailed })
        for item in world.server.items["a"]! { world.server.markRead(item.id) }
        world.store([.review])
        world.deliver()
        await world.pass()
        #expect(unread(world) == [0] && !world.center.readFailed)
    }

    /// VoiceOver says a failure once, whatever the list does meanwhile, and the next one again.
    @Test(arguments: [true, false]) func aFailureIsToldOnce(isOfAll: Bool) async {
        let world = await world()
        world.server.instead = [NotificationServer.readAll: (503, "{}"), NotificationServer.read: (503, "{}")]
        let first = world.rows[3].id
        if isOfAll { world.center.readAll() } else { world.center.markRead(first) }
        #expect(await until { world.center.readFailed })
        #expect(world.center.readFailures == 1)
        // A new row, one that is read, a new list, and one that comes after the old rows have gone.
        world.store([.review])
        world.server.markRead(world.rows[0].id)
        world.deliver()
        await world.pass()
        #expect(await { await world.center.refreshed(); return world.center.readFailed }())
        world.server.holds = { $0.hasPrefix(list) }
        world.connect()
        await world.pass(.seconds(2))
        #expect(world.center.rows == nil)
        // The number comes while the rows are away.
        world.store([.review])
        world.deliver()
        await world.pass()
        #expect(world.center.rows == nil && world.center.readFailed == isOfAll)
        world.server.holds = { _ in false }
        world.server.release(list)
        #expect(await until { world.isStill && world.rows.count == 12 })
        // Another one while the first stands.
        world.center.markRead(world.rows[8].id)
        await quiet(rounds: 20)
        #expect(world.center.readFailed && world.center.readFailures == 1)
        // The first is read elsewhere, and the text stays for the other one.
        world.server.markRead(first)
        world.deliver()
        await world.pass()
        #expect(world.center.readFailed && world.center.readFailures == 1)
        world.center.retryRead()
        #expect(await until { world.center.readFailed && world.center.readFailures == 2 })
    }

    /// The text goes while the last row is marked alone, and comes back: that is a failure of its own.
    @Test func aRowThatFailsAfterAFailedReadAllIsToldToo() async {
        let world = await world([.review])
        world.server.instead = [NotificationServer.readAll: (503, "{}"), NotificationServer.read: (503, "{}")]
        world.center.readAll()
        #expect(await until { world.center.readFailed && world.center.readFailures == 1 })
        await world.pass()
        world.center.markRead(world.rows[0].id)
        #expect(!world.center.readFailed)
        #expect(await until { world.center.readFailed })
        #expect(world.center.readFailures == 2)
    }

    /// The marking fails while the rows are away after a connect. Only the list says whether the server took it after all. What was
    /// told before, of another row that was read since, does not speak for it.
    @Test(arguments: [true, false], [true, false]) func aFailureWithoutRowsIsToldWithTheList(isTaken: Bool, isSecond: Bool) async {
        let world = await world([.review, .review])
        world.server.instead[NotificationServer.read] = (503, "{}")
        if isSecond {
            world.center.markRead(world.rows[1].id)
            #expect(await until { world.center.readFailed && world.center.readFailures == 1 })
        }
        let before = world.center.readFailures
        world.server.holds = { $0.hasPrefix(list) || $0.hasPrefix(NotificationServer.read) }
        let id = world.rows[0].id
        world.center.markRead(id)
        #expect(await until { world.server.isHolding })
        world.server.markRead(world.server.items["a"]![0].id)
        if isTaken { world.server.markRead(id) }
        world.server.events = [:]
        world.connect()
        await world.pass(.seconds(2))
        #expect(world.center.rows == nil)
        world.server.holds = { $0.hasPrefix(list) }
        world.server.release(NotificationServer.read, as: (503, "{}"))
        await quiet(rounds: 20)
        #expect(!world.center.readFailed && world.center.readFailures == before)
        world.server.holds = { _ in false }
        while world.server.isHolding { world.server.release() }
        #expect(await until { world.isStill && world.rows.count == 2 })
        #expect(world.center.readFailed == !isTaken && world.center.readFailures == before + (isTaken ? 0 : 1))
    }

    /// "Read all" takes over what a tap could not do.
    @Test func aFailedRowEndsWithReadAll() async {
        let world = await world()
        world.server.instead[NotificationServer.read] = (503, "{}")
        world.center.markRead(world.rows[0].id)
        #expect(await until { world.center.readFailed })
        world.server.holds = { $0 == NotificationServer.readAll }
        world.center.readAll()
        #expect(!world.center.readFailed)
    }

    // MARK: the sign-in

    /// The tokens change first, and the directory hears of it after that.
    @Test func theNumberIsOfThisSignInOnly() async {
        let world = await world()
        world.tokens.save(nil)
        #expect(world.directory.unreadNotifications == nil)
    }

    @Test func theNextPersonHasNothingOfTheLast() async {
        let world = await world()
        world.server.instead[list] = slow
        world.center.refresh()
        #expect(await until { world.center.failed })
        world.server.instead = [:]
        world.server.holds = { _ in true }
        world.center.markRead(world.rows[0].id)
        world.center.readAll()
        #expect(await until { world.server.held.count == 2 })
        let (old, before) = (world.center!, asks(world))
        world.server.events = [:]
        world.store([.review], for: "b")
        world.signIn("b")
        #expect(world.directory.unreadNotifications == nil && old.unreadCount == nil && !old.hasUnread && !old.isReadingAll)
        world.server.holds = { _ in false }
        world.show()
        // No pause of the last person, and none of their answers.
        #expect(await until { world.rows.count == 1 && world.isStill })
        while world.server.isHolding { world.server.release(as: slow) }
        await world.pass()
        #expect(world.directory.unreadNotifications == 1 && asks(world) == before + 1)
        #expect(!old.readFailed && !old.isReadingAll && !world.center.readFailed && unread(world) == [0])
        await world.pass(.seconds(900))
        #expect(asks(world) == before + 1)
    }

    /// Nothing of the last sign-in waits on, whether the server asked for the pause before the sign-out or after it.
    @Test(arguments: [true, false]) func noPauseOutlivesTheSignIn(isLate: Bool) async {
        let world = await world()
        let before = world.clock.waiting
        world.server.instead[NotificationServer.read] = slow
        world.server.holds = { isLate && $0.hasPrefix(NotificationServer.read) }
        world.center.markRead(world.rows[0].id)
        #expect(await until { isLate ? world.server.isHolding : world.center.readFailed })
        world.directory.reset()
        if isLate { world.server.release() }
        await quiet(rounds: 20)
        #expect(world.clock.waiting <= before)
    }

    @Test(arguments: [true, false]) func aRequestForTheNumberEndsWithTheSignIn(isRepeat: Bool) async {
        let world = await world()
        world.server.holds = { $0 == number }
        if isRepeat { world.server.instead[number] = (503, "{}") }
        world.connect()
        #expect(await until { world.server.isHeld(number) })
        if isRepeat {
            world.server.release()
            await quiet(rounds: 12)
        }
        let old = world.center!
        world.directory.reset()
        world.tokens.save(nil)
        let before = asks(world)
        #expect(await until { world.server.ended == (isRepeat ? 0 : 1) })
        await world.pass(.seconds(900))
        #expect(asks(world) == before && old.unreadCount == nil)
        let waiting = world.clock.waiting
        old.heardNew(nil)
        old.heardRead(NotificationPlaces.uuid(1))
        old.heardReadAll(upTo: .now)
        old.heardUnknownRead()
        old.openCount()
        old.markRead(NotificationPlaces.uuid(1))
        old.readAll()
        await world.pass(.seconds(900))
        #expect(asks(world) == before && old.rows == nil)
        // Nor does it try to.
        #expect(world.clock.waiting == waiting)
    }
}
