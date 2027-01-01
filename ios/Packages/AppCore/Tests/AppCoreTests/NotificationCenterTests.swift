import Foundation
import Testing

@testable import AppCore

private let web = NotificationPlaces.channels["team/WEB"]!
private let api = NotificationPlaces.channels["team/API"]!
private let ops = NotificationPlaces.channels["side/OPS"]!
private let list = "/api/notifications"
private func refusal(_ status: Int, _ code: String) -> (Int, String) { NotificationServer.refusal(status, code) }

// The rows of `NotificationWorld.everything`: 0 mention, 1 reply, 2 replies (API), 3 task, 4 standup, 5 direct message in `team`;
// 6 mention, 7 task, 8 replies in a direct message in `side`; 9 review.

/// The list of the notification centre (UL-670): what may be shown, and when it is read.
@MainActor
struct NotificationCenterTests {
    private func holdList(_ world: NotificationWorld) { world.server.holds = { $0.hasPrefix(list) } }

    /// [cause] takes rows away: they stay in their places without text, one read follows, and its answer names them again.
    private func takes(_ expected: [Int], _ cause: (NotificationWorld) async -> Void) async {
        let world = NotificationWorld()
        await world.open()
        #expect(world.hidden.isEmpty && world.rows.count == 10)
        let (ids, before) = (world.rows.map(\.id), world.server.count(list))
        holdList(world)
        await cause(world)
        #expect(await until { world.server.isHeld(list) })
        #expect(world.hidden == expected)
        #expect(world.rows.map(\.id) == ids)
        #expect(expected.allSatisfy { world.rows[$0].target == nil && world.rows[$0].place == nil })
        world.server.release()
        #expect(await until { world.hidden.isEmpty })
        #expect(await world.settle())
        #expect(world.server.count(list) == before + 1)
    }

    @Test func aRefusedChannelTakesItsRowsUntilALaterRead() async {
        // Whoever heard it, also of another workspace. The review may have been seen through it.
        await takes([6, 9]) { $0.directory.noteRefused(ops, askedAt: 0) }
        await takes([6, 9]) { await $0.event(#"["channel:removed",{"channelIds":["\#(ops)"]}]"#) }
    }

    @Test func aChannelRemovedOnScreenIsBackWithTheLists() async {
        let world = NotificationWorld()
        await world.open()
        world.directory.forget(channels: [api.uppercased()])
        #expect(world.hidden == [2, 9])
        // The answer names it, and the chats do not know it yet.
        #expect(await until { world.hidden == [2] && world.isStill })
        await world.directory.load(workspace: "team")
        #expect(await until { world.hidden.isEmpty && world.isStill })
    }

    @Test func aRefusedProjectTakesItsChannelsTasksAndReminders() async {
        await takes([0, 1, 3, 4, 9]) { world in
            let ticket = world.directory.requestTicket()!
            world.directory.projectLost("WEB", ticket)
        }
        // Nobody knows the project of the channel of a workspace that is not on screen.
        await takes([6, 7, 9]) { await $0.event(#"["project:removed",{"workspaceSlug":"side","projectKey":"OPS"}]"#) }
    }

    @Test func aRefusedWorkspaceTakesAllOfIt() async {
        await takes([6, 7, 8, 9]) { world in
            world.directory.workspaceRefused(to: world.directory.ticket(for: "side")!, askedAt: 0)
        }
    }

    @Test func aTaskRefusedToTheTaskScreenTakesItsRow() async {
        let world = NotificationWorld()
        await world.open()
        world.server.instead["/tasks/WEB-1"] = refusal(403, "task.read_forbidden")
        world.server.instead["/projects/WEB/tasks"] = refusal(403, "task.read_forbidden")
        holdList(world)
        world.directory.tasks?.show(TaskRoute(projectKey: "WEB", taskKey: "WEB-1"), in: UUID(), window: world.window)
        await world.directory.tasks?.readCard(TaskRoute(projectKey: "WEB", taskKey: "WEB-1")).value
        #expect(await until { world.hidden == [0, 1, 3, 4, 9] })
    }

    @Test func aRefusalOfAnEarlierVisitCounts() async {
        let world = NotificationWorld()
        await world.open()
        world.server.holds = { $0.contains("/tasks/WEB-1") }
        let read = world.directory.tasks!.readCard(TaskRoute(projectKey: "WEB", taskKey: "WEB-1"))
        #expect(await until { world.server.isHeld("/tasks/WEB-1") })
        world.workspaces.enter("side")
        world.directory.enter(workspace: "side")
        holdList(world)
        world.server.release("/tasks/WEB-1", as: refusal(403, "task.read_forbidden"))
        await read.value
        #expect(await until { world.hidden.contains(3) })
    }

    @Test func listsThatLackAPlaceTakeItsRows() async {
        let world = NotificationWorld()
        await world.open()
        holdList(world)
        world.server.lost["a"] = [api]
        await world.directory.load(workspace: "team")
        #expect(world.hidden == [2, 9])
        #expect(await until { world.server.isHeld(list) })
        world.server.holds = { _ in false }
        world.server.release()
        // The server says the same, and the channel itself too. Back in the lists, the row is read again.
        #expect(await until { world.hidden == [2] && world.isStill })
        world.server.lost["a"] = []
        await world.directory.load(workspace: "team")
        #expect(await until { world.hidden.isEmpty })
    }

    @Test func aLossOfALaterListCountsForAPageOnItsWay() async {
        let world = NotificationWorld()
        await world.open()
        holdList(world)
        world.center.refresh()
        #expect(await until { world.server.isHeld(list) })
        world.server.lost["a"] = [api]
        await world.directory.load(workspace: "team")
        world.server.lost["a"] = []
        await world.directory.load(workspace: "team")
        world.server.release()
        #expect(await until { world.server.held.count == 1 && world.server.count(list) >= 3 })
        #expect(world.hidden == [2, 9])
        world.server.release()
        #expect(await until { world.hidden.isEmpty })
    }

    @Test func anAnswerAskedBeforeALossNamesNothing() async {
        let world = NotificationWorld()
        await world.open()
        holdList(world)
        world.center.refresh()
        #expect(await until { world.server.isHeld(list) })
        let before = world.server.count(list)
        world.directory.noteRefused(ops, askedAt: 0)
        world.server.release()
        #expect(await until { world.server.count(list) == before + 1 && world.server.isHeld(list) })
        #expect(world.hidden == [6, 9])
        world.server.release()
        #expect(await until { world.hidden.isEmpty })
        #expect(await world.settle())
        // One read for the loss, not one for each time it was looked at.
        #expect(world.server.count(list) == before + 1)
    }

    @Test func anEventIsNoRead() async {
        let world = NotificationWorld()
        world.server.lost["a"] = ["side/OPS"]
        await world.open()
        #expect(world.hidden == [6, 7])
        world.server.lost["a"] = []
        holdList(world)
        let before = world.server.count(list)
        for name in ["project:added", "project:changed"] {
            await world.event(#"["\#(name)",{"workspaceSlug":"side","projectKey":"OPS"}]"#)
        }
        #expect(await until { world.server.isHeld(list) })
        #expect(world.hidden == [6, 7])
        world.server.release()
        #expect(await until { world.hidden.isEmpty })
        // With nothing hidden nothing is asked.
        await world.event(#"["project:added",{"workspaceSlug":"side","projectKey":"OPS"}]"#)
        await world.event(#"["channel:changed",{"workspaceSlug":"side","channelId":"\#(ops)"}]"#)
        #expect(await world.settle())
        #expect(world.server.count(list) == before + 1)
    }

    /// A workspace admin sees projects that they are not in: their tasks cannot be read, a reminder can.
    @Test func aProjectTheReaderIsNotInNamesNoTask() async {
        let world = NotificationWorld()
        await world.open()
        holdList(world)
        let channels = Set([web, api, NotificationPlaces.direct["team"]!])
        world.center.listed("team", projects: ["WEB", "API"], joined: ["API"], channels: channels, answeredAt: SavedOrder.next())
        #expect(world.hidden == [3, 9])
    }

    /// The return comes while an answer from before it is on its way: one more read tells.
    @Test func aReturnHeardDuringAReadIsReadAfterIt() async {
        let world = NotificationWorld()
        world.server.lost["a"] = ["side/OPS"]
        world.server.holds = { $0.hasPrefix(list) }
        let opening = Task { await world.open() }
        #expect(await until { world.server.isHeld(list) })
        world.server.lost["a"] = []
        await world.event(#"["project:added",{"workspaceSlug":"side","projectKey":"OPS"}]"#)
        world.server.holds = { _ in false }
        world.server.release()
        await opening.value
        #expect(await until { world.hidden.isEmpty && world.isStill })
        #expect(world.server.count(list) == 2)
    }

    /// Lists that were asked for before the refusal do not let the reader in, so they name nothing.
    @Test func listsFromBeforeARefusalBringNothingBack() async {
        let world = NotificationWorld()
        await world.open()
        world.server.holds = { $0.hasSuffix("/WEB/channels") }
        let load = Task { await world.directory.load(workspace: "team") }
        #expect(await until { world.server.isHeld("/WEB/channels") })
        // The lists that are asked for since do not come.
        world.server.holds = { $0.hasPrefix(list) || $0.contains("/workspaces/team/") }
        world.directory.workspaceRefused(to: world.directory.ticket(for: "team")!, askedAt: SavedOrder.next())
        #expect(world.hidden == [0, 1, 2, 3, 4, 5, 9])
        #expect(await until { world.server.isHeld(list) })
        let before = world.server.count(list)
        world.server.release("/WEB/channels")
        _ = await load.value
        #expect(world.directory.isRefused)
        world.server.release(list)
        #expect(await until { world.isStill })
        #expect(world.hidden == [0, 1, 2, 3, 4, 5] && world.server.count(list) == before)
    }

    /// The answer names it, and the workspace on screen is still closed.
    @Test func aRefusedWorkspaceOnScreenStaysHiddenUntilItsListsCome() async {
        let world = NotificationWorld()
        await world.open()
        world.server.instead["/workspaces/team/"] = refusal(404, "workspace.not_found")
        world.directory.workspaceRefused(to: world.directory.ticket(for: "team")!, askedAt: SavedOrder.next())
        #expect(await until { world.hidden == [0, 1, 2, 3, 4, 5] && world.isStill })
        world.server.instead = [:]
        await world.directory.load(workspace: "team")
        #expect(await until { world.hidden.isEmpty && world.isStill })
    }

    @Test func aRepositoryThatOthersSeeNowTakesTheReviews() async {
        await takes([9]) {
            await $0.event(#"["task:pull-requests:changed",{"workspaceSlug":"side","projectKey":"OPS","taskKeys":null}]"#)
        }
        let world = NotificationWorld()
        await world.open()
        holdList(world)
        await world.event(#"["task:pull-requests:changed",{"workspaceSlug":"side","projectKey":"OPS","taskKeys":["OPS-1"]}]"#)
        #expect(world.hidden.isEmpty && !world.center.isReading)
    }

    /// The channel's own screen is closed until its next read, and so is the row.
    @Test func whatIsClosedOnScreenStaysHidden() async {
        let world = NotificationWorld()
        await world.open()
        world.server.instead["/api/channels/\(web)"] = refusal(404, "channel.not_found")
        let feed = world.directory.feed(for: web, authorID: NotificationPlaces.me)!
        feed.noteRefused()
        #expect(await until { world.hidden == [0, 1] && world.isStill })
        #expect(world.directory.isClosed(web))
        world.server.instead = [:]
        await world.directory.retryClosed(feed)
        #expect(await until { world.hidden.isEmpty })
    }

    /// Opened again while nobody reads the list, the channel does not bring the old row back with it.
    @Test func aChannelThatIsOpenAgainIsNoAnswer() async {
        let world = NotificationWorld()
        await world.open()
        world.directory.windowClosed(world.window)
        world.server.instead["/api/channels/\(web)"] = refusal(404, "channel.not_found")
        let feed = world.directory.feed(for: web, authorID: NotificationPlaces.me)!
        feed.noteRefused()
        #expect(await until { world.directory.isClosed(web) })
        world.server.instead = [:]
        await world.directory.retryClosed(feed)
        #expect(!world.directory.isClosed(web) && world.hidden.contains(0) && world.hidden.contains(1))
    }

    @Test(arguments: ["channel:changed", "channel:updated", "direct-messages:changed"])
    func aChannelEventOfAnotherWorkspaceHasHiddenRowsRead(name: String) async {
        let world = NotificationWorld()
        world.server.lost["a"] = [ops]
        await world.open()
        #expect(world.hidden == [6])
        world.server.lost["a"] = []
        await world.event(#"["\#(name)",{"workspaceSlug":"side","channelId":"\#(ops)"}]"#)
        #expect(await until { world.hidden.isEmpty })
    }

    /// The tasks of the project are closed on screen until their own read or the lists say otherwise.
    @Test func aTaskProjectThatIsStillRefusedOnScreenStaysHidden() async {
        let world = NotificationWorld()
        await world.open()
        world.server.instead["/projects/WEB/tasks"] = refusal(403, "task.read_forbidden")
        let route = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")
        world.directory.taskRefused(route, .forbidden, askedAt: SavedOrder.next(), world.directory.ticket(for: "team")!)
        #expect(world.hidden == [0, 1, 3, 4, 9])
        // The answer names them all.
        #expect(await until { world.hidden == [3, 4] && world.isStill })
        world.server.instead = [:]
        await world.directory.load(workspace: "team")
        #expect(await until { world.hidden.isEmpty && world.isStill })
    }

    @Test func aRepositoryThatMayBeBackHasHiddenReviewsRead() async {
        let world = NotificationWorld()
        world.server.lost["a"] = ["repo"]
        await world.open()
        #expect(world.hidden == [9])
        world.server.lost["a"] = []
        let before = world.server.count(list)
        await world.event(#"["task:pull-requests:changed",{"workspaceSlug":"side","projectKey":"OPS","taskKeys":null}]"#)
        #expect(await until { world.hidden.isEmpty && world.isStill })
        #expect(world.server.count(list) == before + 1)
    }

    /// Lists that lack one place and have another one back: one read for both.
    @Test func aLossAndAReturnInOneListAreReadOnce() async {
        let world = NotificationWorld()
        world.server.lost["a"] = [web]
        await world.open()
        #expect(world.hidden == [0, 1])
        world.server.lost["a"] = [api]
        let before = world.server.count(list)
        await world.directory.load(workspace: "team")
        #expect(await until { world.hidden == [2] && world.isStill })
        #expect(world.server.count(list) == before + 1)
    }

    // MARK: the connection

    /// The two seconds begin with the connection, not once the lists of the catch-up have come.
    @Test func theCatchUpDoesNotHoldTheTwoSecondsBack() async {
        let world = NotificationWorld()
        await world.open()
        world.disconnect()
        world.server.holds = { $0.hasPrefix(list) || $0.hasSuffix("/team/projects") }
        world.realtime.apply(.connected)
        let catchUp = Task { await world.realtime.connected() }
        #expect(await until { world.server.isHeld("/team/projects") && world.server.isHeld(list) })
        #expect(world.rows.count == 10)
        world.clock.advance(by: .seconds(2))
        #expect(await until { world.center.rows == nil })
        world.server.release(list)
        #expect(await until { world.rows.count == 10 })
        // What the catch-up does then begins nothing anew.
        let before = world.server.count(list)
        world.server.holds = { _ in false }
        world.server.release("/team/projects")
        await catchUp.value
        #expect(await world.settle())
        #expect(world.rows.count == 10 && world.server.count(list) == before)
    }

    /// First opened while the catch-up is on its way: the connection is there.
    @Test func aListOpenedDuringTheCatchUpKeepsItsRows() async {
        let world = NotificationWorld()
        world.disconnect()
        world.realtime.apply(.connected)
        await world.open()
        world.directory.noteReconnected()
        world.server.instead[list] = (503, "{}")
        await world.center.refreshed()
        #expect(world.center.failed && world.rows.count == 10)
    }

    /// The connection was lost before the list was first opened.
    @Test func aListOpenedWithoutAConnectionGoesWithAFailedRead() async {
        let world = NotificationWorld()
        world.disconnect()
        await world.open()
        #expect(world.rows.count == 10)
        world.server.instead[list] = (503, "{}")
        await world.center.refreshed()
        #expect(world.center.rows == nil && world.center.couldNotLoad)
    }

    @Test func afterAConnectOldRowsStayTwoSeconds() async {
        let world = NotificationWorld()
        await world.open()
        holdList(world)
        world.disconnect()
        world.connect()
        #expect(await until { world.server.isHeld(list) })
        #expect(world.rows.count == 10)
        #expect(await until { world.clock.waiting >= 1 })
        world.clock.advance(by: .milliseconds(1_999))
        await quiet(rounds: 4)
        #expect(world.rows.count == 10)
        world.clock.advance(by: .milliseconds(1))
        #expect(await until { world.center.rows == nil })
        #expect(world.center.isReading && !world.center.couldNotLoad)
        // The late answer is a good one.
        world.server.release()
        #expect(await until { world.rows.count == 10 })
    }

    /// The connection comes and goes faster than in two seconds: the first connect counts, until a good read.
    @Test func quickReconnectsGiveOldRowsNoMoreTime() async {
        let world = NotificationWorld()
        await world.open()
        holdList(world)
        world.connect()
        #expect(await until { world.clock.waiting >= 1 })
        world.clock.advance(by: .milliseconds(1_900))
        world.disconnect()
        world.connect()
        await quiet(rounds: 3)
        #expect(world.rows.count == 10)
        world.clock.advance(by: .milliseconds(100))
        #expect(await until { world.center.rows == nil })
        // After a good read the next connect begins anew.
        world.server.holds = { _ in false }
        while world.server.isHolding { world.server.release() }
        #expect(await until { world.rows.count == 10 && world.isStill })
        holdList(world)
        world.connect()
        #expect(await until { world.server.isHeld(list) && world.clock.waiting >= 1 })
        world.clock.advance(by: .milliseconds(1_900))
        await quiet(rounds: 3)
        #expect(world.rows.count == 10)
    }

    @Test func aGoodAnswerInTimeKeepsTheRows() async {
        let world = NotificationWorld()
        await world.open()
        world.connect()
        #expect(await world.settle())
        world.clock.advance(by: .seconds(5))
        await quiet(rounds: 4)
        #expect(world.rows.count == 10)
    }

    @Test(arguments: [503, 429, 403, NotificationServer.offline]) func aFailedReadAfterAConnectTakesTheRowsAtOnce(status: Int) async {
        let world = NotificationWorld()
        await world.open()
        world.server.instead[list] = status == 403 ? refusal(403, "auth.email_unverified") : (status, "{}")
        world.connect()
        #expect(await until { world.center.rows == nil && world.center.couldNotLoad })
        world.server.instead = [:]
        // An event brings nothing back.
        await world.event(#"["project:added",{"workspaceSlug":"side","projectKey":"OPS"}]"#)
        #expect(world.center.rows == nil && world.center.couldNotLoad)
        world.center.refresh()
        #expect(await until { world.rows.count == 10 && !world.center.failed })
    }

    @Test func withoutAConnectionTheRowsStayUntilAReadFails() async {
        let world = NotificationWorld()
        await world.open()
        world.disconnect()
        world.clock.advance(by: .seconds(600))
        await quiet(rounds: 4)
        #expect(world.rows.count == 10)
        world.server.instead[list] = (NotificationServer.offline, "")
        world.center.refresh()
        #expect(await until { world.center.rows == nil && world.center.couldNotLoad })
    }

    @Test func connectedAFailedRefreshKeepsTheRowsAndSaysSo() async {
        let world = NotificationWorld()
        await world.open()
        world.server.instead[list] = (503, "{}")
        await world.center.refreshed()
        #expect(world.center.failed && world.rows.count == 10 && !world.center.couldNotLoad)
        // Found to answer again, the server is asked once more.
        world.server.instead = [:]
        world.directory.catchUpCompleted()
        #expect(await until { !world.center.failed && world.isStill })
    }

    @Test func anAnswerAskedBeforeAConnectIsNotUsed() async {
        let world = NotificationWorld()
        await world.open()
        holdList(world)
        world.center.refresh()
        #expect(await until { world.server.isHeld(list) })
        world.connect()
        #expect(await until { world.server.held.count == 2 })
        world.server.release(as: (503, "{}"))
        await quiet(rounds: 4)
        #expect(world.rows.count == 10 && !world.center.failed)
        world.server.release()
        #expect(await world.settle())
        #expect(world.rows.count == 10)
    }

    @Test func offScreenNothingIsAskedAndAConnectDropsTheRows() async {
        let world = NotificationWorld()
        await world.open()
        world.directory.windowClosed(world.window)
        let before = world.server.count(list)
        world.directory.noteRefused(ops, askedAt: 0)
        #expect(world.hidden == [6, 9])
        world.connect()
        #expect(world.center.rows == nil && !world.center.isReading)
        await quiet(rounds: 4)
        #expect(world.server.count(list) == before)
        world.center.appear(in: world.window)
        #expect(await until { world.rows.count == 10 && world.hidden.isEmpty })
    }

    // MARK: accounts

    @Test func anAnswerToAnEarlierSignInShowsNothing() async {
        let world = NotificationWorld()
        await world.open()
        world.store([.review], for: "b")
        holdList(world)
        world.center.refresh()
        #expect(await until { world.server.isHeld(list) })
        let old = world.center!
        world.signIn("b")
        #expect(old.rows == nil && !old.isLive)
        world.show()
        #expect(world.center !== old && world.center.rows == nil)
        #expect(await until { world.server.held.count == 2 })
        world.server.release()
        await quiet(rounds: 4)
        #expect(old.rows == nil && world.center.rows == nil)
        world.server.release()
        #expect(await until { world.rows.count == 1 })
        // The one that is left says nothing to the new one.
        old.appear(in: world.window)
        old.refresh()
        #expect(!old.isReading && old.rows == nil)
    }

    /// Also when nobody has said that the last one ended.
    @Test func anotherSignInHasAListOfItsOwn() async {
        let world = NotificationWorld()
        await world.open()
        let old = world.center!
        world.tokens.save(SessionTokens(accessToken: "b2", refreshToken: "r2"))
        let new = world.directory.notificationCenter()
        #expect(new !== old && new?.rows == nil && old.rows == nil && !old.isLive)
    }

    // MARK: pages

    /// Two rows with one id would break the list on screen.
    @Test func aRowThatComesTwiceShowsOnce() async {
        let world = NotificationWorld()
        await world.open(many(4), pageSize: 3)
        let item = world.server.wire(world.server.items["a"]![1], "a", stamp: 1)
        world.server.instead["cursor="] = (200, #"{"items":[\#(item)],"nextCursor":null}"#)
        let ids = world.rows.map(\.id)
        #expect(ids.last == world.server.items["a"]![1].id)
        world.center.showOlder()
        #expect(await until { !world.center.hasOlder && world.isStill })
        #expect(world.rows.map(\.id) == ids)
    }

    private func many(_ count: Int) -> [StoredNotification.About] { Array(repeating: .mention(channel: ops), count: count) }

    @Test func olderPagesHaveNoDoublesAndNoGaps() async {
        let world = NotificationWorld()
        await world.open(many(8), pageSize: 3)
        let ids = world.server.items["a"]!.reversed().map(\.id)
        #expect(world.rows.map(\.id) == Array(ids.prefix(3)) && world.center.hasOlder)
        // Two that are newer, of one moment, come before the next page.
        world.store(many(2))
        world.center.showOlder()
        #expect(await until { world.rows.map(\.id) == Array(ids.prefix(6)) })
        // All pages that are here are read again, and the next one goes on from there.
        world.center.refresh()
        let now = world.server.items["a"]!.reversed().map(\.id)
        #expect(await until { world.rows.map(\.id) == Array(now.prefix(6)) })
        world.center.showOlder()
        #expect(await world.settle())
        world.center.showOlder()
        #expect(await until { world.rows.map(\.id) == now && !world.center.hasOlder })
        // There is nothing to ask for.
        let before = world.server.asked.count
        world.center.showOlder()
        #expect(!world.center.isReadingOlder && world.server.asked.count == before)
    }

    /// A press for the newest rows during the read of an older page, and the other way round: each goes out after the other.
    @Test(arguments: [true, false]) func aPressDuringTheOtherReadWaitsForIt(isOlderFirst: Bool) async {
        let world = NotificationWorld()
        await world.open(many(8), pageSize: 3)
        holdList(world)
        if isOlderFirst { world.center.showOlder() } else { world.center.refresh() }
        #expect(await until { world.server.isHeld(list) })
        let before = world.server.count(list)
        if isOlderFirst { world.center.refresh() } else { world.center.showOlder() }
        #expect(world.center.isReading && world.center.isReadingOlder)
        // Asked for twice, it is read once.
        world.center.refresh()
        world.center.showOlder()
        await quiet(rounds: 3)
        #expect(world.server.count(list) == before && world.server.held.count == 1)
        world.server.holds = { _ in false }
        world.server.release()
        #expect(await until { world.rows.count == 6 && world.isStill })
        // Both pages again, or the older one.
        #expect(world.server.count(list) == before + (isOlderFirst ? 2 : 1))
    }

    /// 40 pages for one loss: one after the other, and once.
    @Test func aLossInALongListReadsItsPagesOnceOneByOne() async {
        let world = NotificationWorld()
        await world.open(many(200), pageSize: 5)
        while world.center.hasOlder {
            world.center.showOlder()
            #expect(await world.settle())
        }
        let (before, ids) = (world.server.count(list), world.rows.map(\.id))
        holdList(world)
        world.directory.noteRefused(ops, askedAt: 0)
        #expect(world.hidden.count == 200)
        for page in 1...40 {
            #expect(await until { world.server.isHeld(list) })
            #expect(world.server.held.count == 1 && world.server.count(list) == before + page && world.rows.map(\.id) == ids)
            // What else is lost meanwhile joins the next read.
            world.server.release()
        }
        #expect(await until { world.hidden.isEmpty && world.isStill })
        #expect(world.server.count(list) == before + 40 && world.rows.map(\.id) == ids)
    }

    @Test func aFailedOlderPageKeepsWhatIsHere() async {
        let world = NotificationWorld()
        await world.open(many(8), pageSize: 3)
        world.server.instead["cursor="] = (503, "{}")
        world.center.showOlder()
        #expect(await until { world.center.olderFailed && world.isStill })
        #expect(world.rows.count == 3 && !world.center.failed && world.center.hasOlder)
        world.server.instead = [:]
        world.center.showOlder()
        #expect(await until { world.rows.count == 6 && !world.center.olderFailed })
    }

    /// A read that fails without a connection, whichever it is, takes the rows.
    @Test(arguments: [503, NotificationServer.offline]) func aFailedOlderPageWithoutAConnectionTakesTheRows(status: Int) async {
        let world = NotificationWorld()
        await world.open(many(8), pageSize: 3)
        world.disconnect()
        world.server.instead["cursor="] = (status, "{}")
        world.center.showOlder()
        #expect(await until { world.center.rows == nil && world.isStill })
        #expect(world.center.couldNotLoad && !world.center.olderFailed)
        world.server.instead = [:]
        world.center.refresh()
        #expect(await until { world.rows.count == 3 && !world.center.failed })
    }

    /// The rows are of before the connect, and the read of the newest ones waits for a pause.
    @Test func aFailedOlderPageAfterAConnectTakesTheRows() async {
        let world = NotificationWorld()
        await world.open(many(8), pageSize: 3)
        world.server.instead[list] = (429, #"{"statusCode":429,"code":"request.rate_limited","message":"Slow","retryAfterMs":60000}"#)
        await world.center.refreshed()
        world.connect()
        world.center.showOlder()
        #expect(await until { world.center.rows == nil && world.isStill })
        #expect(world.center.couldNotLoad)
    }

    @Test func anOlderPageGoesWithTheRowsItFollows() async {
        let world = NotificationWorld()
        await world.open(many(8), pageSize: 3)
        world.connect()
        #expect(await world.settle())
        holdList(world)
        world.center.refresh()
        #expect(await until { world.server.isHeld(list) })
        world.center.showOlder()
        world.connect()
        #expect(await until { world.server.held.count == 2 && world.clock.waiting >= 1 })
        world.clock.advance(by: .seconds(2))
        #expect(await until { world.center.rows == nil && !world.center.isReadingOlder })
        world.server.release()
        world.server.release()
        #expect(await until { world.rows.count == 3 && world.isStill })
    }

    /// The pull had asked, or waited for the older page that was on its way; its own request never ends.
    @Test(arguments: [true, false]) func aPullEndsWithTheReadThatReplacedItsOwn(duringOlder: Bool) async {
        let world = NotificationWorld()
        await world.open(many(8), pageSize: 3)
        holdList(world)
        if duringOlder {
            world.center.showOlder()
            #expect(await until { world.server.isHeld("cursor=") })
        }
        let pull = Pull(world.center)
        #expect(await until { world.server.isHeld(list) && (!duringOlder || world.center.isReading) })
        world.connect()
        #expect(await until { world.server.held.count == 2 })
        await quiet(rounds: 3)
        #expect(!pull.hasEnded && world.center.isReading)
        world.server.holds = { _ in false }
        world.server.releaseLast()
        #expect(await until { !world.center.isReading })
        #expect(await until { pull.hasEnded })
        #expect(world.server.held.count == 1)
        world.server.release()
    }

    @Test func aPullEndsWithTheSignIn() async {
        let world = NotificationWorld()
        await world.open()
        holdList(world)
        let pull = Pull(world.center)
        #expect(await until { world.server.isHeld(list) })
        world.signIn("b")
        #expect(await until { pull.hasEnded })
        world.server.release()
    }

    /// After a 429 no read goes out at the connect, so the reader's two presses meet the two seconds.
    @Test func aPressThatWaitedForADroppedOlderPageGoesOut() async {
        let world = NotificationWorld()
        await world.open(many(8), pageSize: 3)
        world.server.instead[list] = (429, #"{"statusCode":429,"code":"request.rate_limited","message":"Slow","retryAfterMs":60000}"#)
        await world.center.refreshed()
        world.server.instead = [:]
        holdList(world)
        world.connect()
        world.center.showOlder()
        #expect(await until { world.server.isHeld("cursor=") && world.clock.waiting >= 3 })
        let pull = Pull(world.center)
        #expect(await until { world.center.isReading })
        #expect(world.server.held.count == 1 && world.rows.count == 3)
        world.clock.advance(by: .seconds(2))
        #expect(await until { world.server.held.count == 2 })
        #expect(world.center.rows == nil && !world.center.isReadingOlder)
        world.server.releaseLast()
        #expect(await until { world.rows.count == 3 && world.isStill })
        #expect(await until { pull.hasEnded })
        // The dropped page says nothing.
        world.server.release("cursor=")
        await quiet(rounds: 3)
        #expect(world.rows.count == 3 && world.isStill)
    }

    /// The connect drops the read of an older page, and its answer with it.
    @Test(arguments: [true, false]) func aPressForOlderRowsOutlivesAConnect(isPaused: Bool) async {
        let world = NotificationWorld()
        await world.open(many(8), pageSize: 3)
        if isPaused {
            world.server.instead[list] = (429, #"{"statusCode":429,"code":"request.rate_limited","message":"Slow","retryAfterMs":60000}"#)
            await world.center.refreshed()
            world.server.instead = [:]
        }
        holdList(world)
        world.center.showOlder()
        #expect(await until { world.server.isHeld("cursor=") })
        world.connect()
        #expect(world.center.isReadingOlder)
        #expect(await until { world.server.held.count == 2 })
        world.server.release("cursor=")
        await quiet(rounds: 3)
        #expect(world.rows.count == 3 && world.center.isReadingOlder)
        world.server.holds = { _ in false }
        world.server.release()
        #expect(await until { world.rows.count == 6 && world.isStill })
    }

    // MARK: limits

    @Test func afterA429NothingIsAskedByItself() async {
        let world = NotificationWorld()
        await world.open()
        world.server.instead[list] = (429, #"{"statusCode":429,"code":"request.rate_limited","message":"Slow","retryAfterMs":60000}"#)
        world.center.refresh()
        #expect(await until { world.center.failed && world.isStill })
        world.server.instead = [:]
        let before = world.server.count(list)
        world.directory.noteRefused(ops, askedAt: 0)
        await quiet(rounds: 4)
        #expect(world.server.count(list) == before && world.hidden == [6, 9])
        #expect(await until { world.clock.waiting >= 1 })
        world.clock.advance(by: .seconds(60))
        #expect(await until { world.hidden.isEmpty && !world.center.failed })
        #expect(world.server.count(list) == before + 1)
    }

    /// The server named a minute, and then ten seconds to the reader's own press.
    @Test func theLongestPauseCounts() async {
        let world = NotificationWorld()
        await world.open()
        for wait in [60_000, 10_000] {
            world.server.instead[list] = (429, #"{"statusCode":429,"code":"request.rate_limited","message":"Slow","retryAfterMs":\#(wait)}"#)
            await world.center.refreshed()
        }
        world.server.instead = [:]
        let before = world.server.count(list)
        world.directory.noteRefused(ops, askedAt: 0)
        #expect(await until { world.clock.waiting >= 1 })
        world.clock.advance(by: .seconds(59))
        await quiet(rounds: 4)
        #expect(world.server.count(list) == before && world.hidden == [6, 9])
        world.clock.advance(by: .seconds(1))
        #expect(await until { world.hidden.isEmpty })
    }

    @Test func thePersonsPressGoesOutAfterA429() async {
        let world = NotificationWorld()
        await world.open()
        world.server.instead[list] = (429, "{}")
        world.center.refresh()
        #expect(await until { world.center.failed && world.isStill })
        world.server.instead = [:]
        world.center.refresh()
        #expect(await until { !world.center.failed && world.isStill })
    }

    @Test func aReadWithoutAnAnswerEnds() async {
        let world = NotificationWorld()
        await world.open()
        holdList(world)
        world.center.refresh()
        #expect(await until { world.server.isHeld(list) && world.clock.waiting >= 1 })
        world.clock.advance(by: NotificationCenterStore.pageLimit)
        #expect(await until { world.center.failed && world.isStill })
        world.server.release()
        await quiet(rounds: 4)
        #expect(world.center.failed)
    }

    /// Only a tap marks.
    @Test func lookingMarksNothing() async {
        let world = NotificationWorld()
        await world.open(pageSize: 4)
        world.center.showOlder()
        #expect(await world.settle())
        await world.center.refreshed()
        world.center.disappear(in: world.window)
        #expect(world.server.asked.allSatisfy { $0.hasPrefix("GET ") } && world.rows.allSatisfy(\.isUnread))
    }
}
