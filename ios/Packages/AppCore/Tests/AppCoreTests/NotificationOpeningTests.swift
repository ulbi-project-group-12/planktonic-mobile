import Foundation
import Testing

@testable import AppCore

private let web = NotificationPlaces.channels["team/WEB"]!
private let api = NotificationPlaces.channels["team/API"]!
private let ops = NotificationPlaces.channels["side/OPS"]!
private func refusal(_ status: Int, _ code: String) -> (Int, String) { NotificationServer.refusal(status, code) }

/// A tap on a notification (UL-670). The rows are those of `NotificationWorld.everything`.
@MainActor
struct NotificationOpeningTests {
    private func world() async -> NotificationWorld {
        let world = NotificationWorld()
        await world.open()
        return world
    }

    /// Nothing opened, and the workspace is the one of before.
    private func stays(_ world: NotificationWorld) -> Bool {
        world.opening.opened == 0 && world.navigation.channelID == nil && world.navigation.tasksPath.isEmpty
            && world.workspaces.currentSlug == "team" && world.directory.workspaceSlug == "team"
    }

    /// Of two taps the last one counts, also when it opens nothing.
    @Test(arguments: [4, 9]) func aTapOnARowThatLeadsNowhereEndsTheLookup(index: Int) async {
        let world = await world()
        #expect(world.rows[index].target == nil)
        world.server.holds = { $0.contains("aroundMessageId") }
        world.opening.open(world.rows[0])
        #expect(await until { world.server.isHolding })
        world.opening.open(world.rows[index])
        #expect(world.opening.openingID == nil && !world.rows[index].isUnread)
        world.server.release()
        await quiet(rounds: 20)
        #expect(stays(world) && world.opening.failure == nil)
    }

    /// The same for what an earlier tap had to say.
    @Test func aTapOnARowThatLeadsNowhereEndsTheFailure() async {
        let world = await world()
        world.server.instead["aroundMessageId"] = (503, "{}")
        await world.tap(0)
        #expect(world.opening.failure != nil)
        world.opening.open(world.rows[4])
        #expect(world.opening.failure == nil)
    }

    /// They say nothing of where the reader wants to go.
    @Test func markingEndsNoLookup() async {
        let world = await world()
        world.server.holds = { $0.contains("aroundMessageId") }
        world.opening.open(world.rows[0])
        #expect(await until { world.server.isHolding })
        world.center.markRead(world.rows[4].id)
        world.center.readAll()
        world.server.release()
        #expect(await until { world.opening.opened == 1 })
    }

    @Test func eachRowOpensItsOwnPlace() async {
        for (index, row) in NotificationWorld.everything.enumerated() {
            let world = await world()
            let item = Array(world.server.items["a"]!.reversed())[index]
            let navigation = world.navigation
            navigation.showsNotifications = true
            await world.tap(index)
            // The list stays until a place has opened.
            #expect(navigation.showsNotifications == (world.rows[index].target == nil))
            switch row {
            case .mention(let channel):
                #expect(navigation.channelID == channel && navigation.thread == nil && navigation.section == .chats)
                #expect(navigation.messageTarget?.messageID == item.messageID && navigation.messageTarget?.seq == 5)
            case .reply(let channel), .replies(let channel):
                #expect(navigation.channelID == channel && navigation.messageTarget == nil)
                #expect(navigation.thread == ThreadTarget(channelID: channel, rootID: item.rootID))
                // The shell takes it.
                #expect(world.directory.showThread(navigation.thread, in: navigation.windowID))
            case .assigned(_, let project):
                #expect(navigation.section == .tasks && navigation.channelID == nil)
                #expect(navigation.tasksPath == [TaskRoute(projectKey: project, taskKey: "\(project)-1")])
            case .standup, .review:
                #expect(stays(world) && world.opening.failure == nil && world.opening.openingID == nil)
                continue
            }
            let slug = item.place!.slug
            #expect(world.opening.opened == 1 && world.opening.failure == nil)
            #expect(world.workspaces.currentSlug == slug && world.directory.workspaceSlug == slug, "\(index)")
            // The shell follows, and closes nothing of it.
            let place = (navigation.channelID, navigation.thread, navigation.tasksPath)
            await world.follow()
            #expect(place == (navigation.channelID, navigation.thread, navigation.tasksPath))
            #expect(world.directory.loadedSlug == slug)
        }
    }

    /// Before the lists have come a feed knows from the row that it is of a conversation.
    @Test func aDirectMessageOfAnotherWorkspaceIsNoProjectChannel() async {
        let world = await world()
        await world.tap(8)
        let direct = NotificationPlaces.direct["side"]!
        let feed = world.directory.keptFeed(direct)
        #expect(feed != nil && feed?.offersHere == false)
        await world.follow()
        #expect(world.directory.keptFeed(direct) === feed && world.directory.title(for: direct) == "Grace")
        #expect(world.server.count("\(direct)/members") == 0)
    }

    @Test(arguments: [true, false]) func aRefusalIsSaidAndNothingElseOpens(isElsewhere: Bool) async {
        let (mention, task) = isElsewhere ? (6, 7) : (0, 3)
        let (channel, key) = isElsewhere ? (ops, "OPS-1") : (web, "WEB-1")
        for (row, part, answer) in [
            (mention, channel, refusal(404, "channel.not_found")), (mention, channel, refusal(403, "access.forbidden")),
            (mention, channel, refusal(404, "message.not_found")), (task, key, refusal(404, "task.not_found")),
            (task, key, refusal(404, "project.not_found")), (task, key, refusal(403, "task.read_forbidden")),
        ] {
            let world = await world()
            world.server.instead[part] = answer
            world.server.holds = { $0.hasPrefix("/api/notifications") }
            await world.tap(row)
            #expect(world.opening.failure?.reason == .gone && world.opening.failure?.reason.mayRetry == false, "\(answer)")
            #expect(stays(world) && world.hidden.contains(row), "\(answer)")
            // Only the row goes when it was the message or the task alone.
            let isAlone = answer.1.contains("message.not_found") || answer.1.contains("task.not_found")
            #expect((world.hidden == [row]) == isAlone, "\(answer) \(world.hidden)")
        }
    }

    @Test func aRefusedWorkspaceIsSaid() async {
        // Known here, and refused to the task.
        var world = await world()
        world.server.instead["/workspaces/side/"] = refusal(404, "workspace.not_found")
        world.server.holds = { $0.hasPrefix("/api/notifications") }
        await world.tap(7)
        #expect(world.opening.failure?.reason == .workspaceGone && stays(world))
        #expect(world.hidden == [6, 7, 8, 9])
        // Not in the list of workspaces either.
        world = NotificationWorld()
        world.server.lost["a"] = ["side"]
        await world.open()
        world.server.lost["a"] = []
        world.center.refresh()
        #expect(await until { world.hidden.isEmpty })
        world.server.lost["a"] = ["side"]
        world.server.holds = { $0.hasPrefix("/api/notifications") }
        await world.tap(6)
        #expect(world.opening.failure?.reason == .workspaceGone && stays(world) && world.hidden == [6, 7, 8, 9])
    }

    /// The list of workspaces is of before the reader joined this one.
    @Test func aWorkspaceJoinedSinceIsFound() async {
        let world = NotificationWorld()
        world.server.lost["a"] = ["side"]
        await world.open()
        world.server.lost["a"] = []
        world.center.refresh()
        #expect(await until { world.hidden.isEmpty })
        await world.tap(6)
        #expect(world.opening.opened == 1 && world.workspaces.currentSlug == "side" && world.navigation.channelID == ops)
    }

    @Test(arguments: [
        (403, "auth.email_unverified", NotificationOpening.Reason.failed), (403, "", .failed), (404, "", .failed),
        (503, "server.internal", .failed), (429, "request.rate_limited", .rateLimited), (NotificationServer.offline, "", .offline),
    ]) func whatIsNoRefusalTakesNothingAndMayBeTriedAgain(status: Int, code: String, reason: NotificationOpening.Reason) async {
        let world = await world()
        // Not JSON: of a proxy.
        world.server.instead["/messages"] = code.isEmpty ? (status, "no") : refusal(status, code)
        await world.tap(6)
        #expect(world.opening.failure?.reason == reason && reason.mayRetry)
        #expect(stays(world) && world.hidden.isEmpty)
        world.server.instead = [:]
        world.opening.retry()
        #expect(await until { world.opening.opened == 1 })
        #expect(world.opening.failure == nil && world.navigation.channelID == ops)
    }

    @Test func aDeletedMessageIsSaidAndADeletedRootOpensItsThread() async {
        let world = await world()
        let items = Array(world.server.items["a"]!.reversed())
        world.server.deleted = [items[0].messageID, items[2].rootID]
        await world.tap(0)
        #expect(world.opening.failure?.reason == .deleted && stays(world))
        #expect(await until { world.rows[0].text == .deletedMention(author: "Grace") })
        #expect(world.rows[0].target == nil)
        await world.tap(2)
        #expect(world.navigation.thread?.rootID == items[2].rootID)
    }

    // MARK: the newest wish

    private func lookingUp(_ row: Int, _ part: String = "aroundMessageId") async -> NotificationWorld {
        let world = await world()
        world.server.holds = { $0.contains(part) }
        world.opening.open(world.rows[row])
        #expect(await until { world.server.isHeld(part) })
        return world
    }

    @Test func aNewerWishOfTheReaderWins() async {
        let wishes: [@MainActor (NotificationWorld) -> Void] = [
            { $0.opening.cancel() }, { $0.navigation.section = .search }, { $0.navigation.open(channel: api) },
            { $0.navigation.noteWish() }, { $0.navigation.shellIsGone() }, { $0.navigation.showsChannelSwitcher = true },
        ]
        for (index, wish) in wishes.enumerated() {
            let world = await lookingUp(6)
            wish(world)
            let place = world.navigation.place
            world.server.release("aroundMessageId")
            #expect(await until { world.opening.openingID == nil })
            await quiet(rounds: 3)
            #expect(world.opening.opened == 0 && world.opening.failure == nil, "\(index)")
            #expect(world.navigation.place == place && world.workspaces.currentSlug == "team", "\(index)")
        }
    }

    @Test func aTapOnAnotherRowReplacesTheFirst() async {
        let world = await lookingUp(6)
        // Once more on the same one: it goes on.
        world.opening.open(world.rows[6])
        world.opening.open(world.rows[2])
        #expect(await until { world.server.held.count == 2 })
        #expect(world.opening.openingID == world.rows[2].id)
        world.server.release("aroundMessageId", as: refusal(503, "server.internal"))
        await quiet(rounds: 3)
        #expect(world.opening.failure == nil && world.opening.openingID == world.rows[2].id)
        world.server.release("aroundMessageId")
        #expect(await until { world.opening.opened == 1 })
        #expect(world.navigation.channelID == api && world.workspaces.currentSlug == "team")
    }

    /// The reader left, and what the server said of the place counts all the same.
    @Test func aRefusalCountsAfterTheListWasClosed() async {
        let world = await lookingUp(6)
        world.opening.cancel()
        world.center.disappear(in: world.window)
        world.server.release("aroundMessageId", as: refusal(404, "channel.not_found"))
        #expect(await until { world.hidden.contains(6) })
        #expect(world.opening.failure == nil && stays(world))
    }

    @Test func aPlaceLostDuringTheLookupDoesNotOpen() async {
        let world = await lookingUp(6)
        world.directory.noteRefused(ops, askedAt: 0)
        world.server.release("aroundMessageId")
        #expect(await until { world.opening.failure?.reason == .gone })
        #expect(stays(world))
    }

    /// Lists without it came during the lookup, and others that have it again: the reader was out meanwhile.
    @Test(arguments: [(2, api, "aroundMessageId"), (3, "team/WEB", "/tasks/WEB-1")])
    func aPlaceLostAndBackDuringTheLookupDoesNotOpen(index: Int, lost: String, part: String) async {
        let world = await lookingUp(index, part)
        world.server.lost["a"] = [lost]
        await world.directory.load(workspace: "team")
        #expect(await until { !world.center.isReading })
        world.server.lost["a"] = []
        await world.directory.load(workspace: "team")
        #expect(await until { !world.center.isReading })
        #expect(await until { world.hidden.isEmpty })
        world.server.release(part)
        #expect(await until { world.opening.failure?.reason == .gone })
        #expect(stays(world))
        // It counts for that lookup only.
        world.server.holds = { _ in false }
        await world.tap(index)
        #expect(world.opening.opened == 1)
    }

    private enum Choice: CaseIterable { case picked, pickedAgain, created, joined }

    /// Also one of another window, and before this window's shell has followed it.
    @Test(arguments: Choice.allCases) private func aNewerChoiceOfAWorkspaceWins(choice: Choice) async {
        let world = await lookingUp(choice == .pickedAgain ? 6 : 0)
        switch choice {
        case .picked: await world.workspaces.select("side")
        case .pickedAgain: await world.workspaces.select("team")
        case .created:
            world.server.instead["/api/workspaces"] = (201, #"{"id":"\#(NotificationPlaces.uuid(63))","name":"New","slug":"new","role":"OWNER"}"#)
            #expect(await world.workspaces.create(name: "New", slug: "new") == nil)
        case .joined:
            world.server.instead["/accept"] = (200, #"{"workspaceSlug":"side","outcome":"joined"}"#)
            #expect(await world.workspaces.accept(PendingInvite(token: "t")) == nil)
        }
        let slug = world.workspaces.currentSlug
        #expect(slug == ["side", "team", "new", "side"][Choice.allCases.firstIndex(of: choice)!])
        world.server.release("aroundMessageId")
        #expect(await until { world.opening.openingID == nil })
        await quiet(rounds: 3)
        #expect(world.opening.opened == 0 && world.opening.failure == nil && world.navigation.channelID == nil)
        #expect(world.workspaces.currentSlug == slug)
    }

    /// The tap is the newer wish than a choice that still waits for the list of workspaces.
    @Test func anOlderChoiceThatIsStillWaitingYieldsToTheTap() async {
        let world = NotificationWorld()
        world.server.lost["a"] = ["side"]
        await world.open()
        world.server.lost["a"] = []
        world.server.holds = { $0 == "/api/workspaces" || $0.contains("aroundMessageId") }
        let older = Task { await world.workspaces.select("side") }
        #expect(await until { world.server.isHeld("/api/workspaces") })
        world.opening.open(world.rows[0])
        #expect(await until { world.server.isHeld("aroundMessageId") })
        world.server.release("/api/workspaces")
        await older.value
        #expect(world.workspaces.currentSlug == "team")
        world.server.release("aroundMessageId")
        #expect(await until { world.opening.opened == 1 })
        #expect(world.navigation.channelID == web && world.workspaces.currentSlug == "team")
    }

    /// It was asked for before the tap and is answered after it. The workspace is there, but not the current one.
    @Test(arguments: [Choice.created, .joined]) private func aWorkspaceThatIsStillBeingMadeYieldsToTheTap(choice: Choice) async {
        let world = NotificationWorld()
        world.server.lost["a"] = ["side"]
        await world.open()
        let part = choice == .created ? "/api/workspaces" : "/accept"
        world.server.instead[part] =
            choice == .created
            ? (201, #"{"id":"\#(NotificationPlaces.uuid(62))","name":"side","slug":"side","role":"OWNER"}"#)
            : (200, #"{"workspaceSlug":"side","outcome":"joined"}"#)
        world.server.holds = { $0.hasSuffix(part) || $0.contains("aroundMessageId") }
        let invite = PendingInvite(token: "t")
        world.workspaces.pendingInvite = invite
        let older = Task {
            choice == .created
                ? await world.workspaces.create(name: "side", slug: "side") : await world.workspaces.accept(invite)
        }
        #expect(await until { world.server.isHeld(part) })
        world.opening.open(world.rows[0])
        #expect(await until { world.server.isHeld("aroundMessageId") })
        world.server.lost["a"] = []
        world.server.holds = { $0.contains("aroundMessageId") }
        world.server.release(part)
        #expect(await older.value == nil)
        #expect(world.workspaces.currentSlug == "team" && world.workspaces.workspaces.map(\.slug) == ["team", "side"])
        #expect((world.workspaces.pendingInvite == nil) == (choice == .joined))
        world.server.release("aroundMessageId")
        #expect(await until { world.opening.opened == 1 })
        #expect(world.navigation.channelID == web && world.workspaces.currentSlug == "team")
    }

    @Test func aSignOutEndsIt() async {
        let world = await lookingUp(6)
        world.signIn("b")
        world.show()
        world.server.release("aroundMessageId", as: refusal(404, "channel.not_found"))
        #expect(await world.settle())
        await quiet(rounds: 3)
        #expect(world.navigation.channelID == nil && world.opening.failure == nil)
        // What the other account was refused closes nothing here.
        #expect(!world.directory.isClosed(ops))
    }

    /// The page around it has come without it.
    @Test func aMessageThatIsNotInItsPageTakesItsRow() async {
        let world = await world()
        world.server.instead["aroundMessageId"] = (200, #"{"messages":[],"hasMore":false}"#)
        world.server.holds = { $0.hasPrefix("/api/notifications") }
        await world.tap(0)
        #expect(world.opening.failure?.reason == .gone && stays(world) && world.hidden == [0])
    }

    /// The task alone leaves "Tasks", and its project in another workspace is closed for what waits to be sent there.
    @Test func aRefusedTaskIsPassedOnToTheTasks() async {
        var world = await world()
        let route = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")
        let store = world.directory.tasks!
        await store.readCard(route).value
        #expect(store.item(route) != nil)
        world.server.instead["/tasks/WEB-1"] = refusal(404, "task.not_found")
        await world.tap(3)
        #expect(store.item(route) == nil && store.cards["WEB-1"]?.failure == .taskGone)
        world = await self.world()
        world.workspaces.enter("side")
        await world.follow()
        let side = world.directory.tasks!.unsaved
        world.workspaces.enter("team")
        await world.follow()
        world.server.instead["/tasks/OPS-1"] = refusal(403, "task.read_forbidden")
        await world.tap(7)
        #expect(side.closed["OPS"] != nil && stays(world))
    }

    /// A conversation that no list has named yet: as a group it opens as one, and the lists are asked for it.
    @Test func aGroupThatNoListHasNamedIsAskedForAndOpensAsAGroup() async {
        let world = await world()
        let group = NotificationPlaces.uuid(99)
        let before = world.server.count("GET /api/workspaces/team/projects")
        world.directory.expect(group, .group)
        let feed = world.directory.feed(for: group, authorID: NotificationPlaces.me)
        #expect(feed?.offersHere == true)
        #expect(await until { world.server.count("GET /api/workspaces/team/projects") > before })
    }

    /// The shell hears of the old thread's end after the new one has opened: that one stays. It ends with its channel.
    @Test func aThreadOfAnotherWorkspaceOutlivesTheEndOfTheOneBefore() async {
        let world = await world()
        let (navigation, directory) = (world.navigation, world.directory)
        func show() { _ = directory.showThread(navigation.thread, in: navigation.windowID) }
        await world.tap(1)
        show()
        #expect(directory.shownThread(in: navigation.windowID) != nil)
        await world.tap(8)
        show()
        let thread = navigation.thread
        navigation.followThread(in: directory)
        #expect(thread != nil && navigation.thread == thread)
        directory.forget(channels: [NotificationPlaces.direct["side"]!])
        navigation.followThread(in: directory)
        #expect(navigation.thread == nil)
    }

    @Test func aLookupWithoutAnAnswerEnds() async {
        let world = await lookingUp(6)
        #expect(await until { world.clock.waiting >= 1 })
        world.clock.advance(by: NotificationOpening.limit)
        #expect(await until { world.opening.failure?.reason == .failed })
        world.server.release("aroundMessageId")
        await quiet(rounds: 3)
        #expect(stays(world) && world.opening.failure?.reason == .failed)
    }

    // MARK: the switch

    @Test func whatTheSwitchWouldDeleteIsAskedAboutFirst() async {
        let world = await world()
        let feed = world.directory.feed(for: web, authorID: NotificationPlaces.me)!
        feed.uploads.attach([.bytes("a.txt")])
        #expect(await until { feed.uploads.items.count == 1 })
        // In the same workspace nothing is lost.
        await world.tap(2)
        #expect(world.opening.confirming == nil && world.opening.opened == 1)
        await world.tap(6)
        #expect(world.opening.confirming?.losing.count == 1 && world.opening.confirming?.workspaceName == "side")
        #expect(world.opening.opened == 1 && world.workspaces.currentSlug == "team")
        // More was attached since: it is asked about again.
        feed.uploads.attach([.bytes("b.txt")])
        #expect(await until { feed.uploads.items.count == 2 })
        world.opening.confirm()
        #expect(await until { world.opening.confirming?.losing.count == 2 })
        #expect(world.workspaces.currentSlug == "team" && feed.uploads.items.count == 2)
        world.opening.confirm()
        #expect(await until { world.opening.opened == 2 })
        #expect(world.opening.confirming == nil && world.workspaces.currentSlug == "side" && world.navigation.channelID == ops)
    }

    /// Lists of the workspace that was left come late.
    @Test func anOlderLoadDoesNotTakeTheSwitchBack() async {
        let world = await world()
        world.server.holds = { $0.hasSuffix("/team/projects") }
        let load = Task { await world.directory.load(workspace: "team") }
        #expect(await until { world.server.isHeld("/team/projects") })
        await world.tap(6)
        world.server.release("/team/projects")
        _ = await load.value
        #expect(world.directory.workspaceSlug == "side" && world.directory.loadedSlug == nil && world.directory.projects.isEmpty)
        #expect(world.navigation.channelID == ops)
    }

    @Test func anOlderChoiceOfAWorkspaceDoesNotTakeItBack() async {
        let world = NotificationWorld()
        world.server.lost["a"] = ["side"]
        await world.open()
        world.server.lost["a"] = []
        world.server.holds = { $0 == "/api/workspaces" }
        let older = Task { await world.workspaces.select("side") }
        #expect(await until { world.server.isHeld("/api/workspaces") })
        await world.tap(0)
        #expect(world.opening.opened == 1)
        world.server.release("/api/workspaces")
        await older.value
        #expect(world.workspaces.currentSlug == "team" && world.navigation.channelID == web)
    }
}
