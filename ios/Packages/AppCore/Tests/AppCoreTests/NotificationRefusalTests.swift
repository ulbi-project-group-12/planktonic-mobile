import Foundation
import HTTPTypes
import Testing

@testable import AppCore

private let list = "/api/notifications"
private let web = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")
private let webChannel = NotificationPlaces.channels["team/WEB"]!
private let api = NotificationPlaces.channels["team/API"]!
private func no(_ status: Int, _ code: String) -> (Int, String) { NotificationServer.refusal(status, code) }

/// Whatever the server refuses, and whoever asked for it, the notification centre hears (UL-670). The rows are those of
/// `NotificationWorld.everything`.
@MainActor
struct NotificationRefusalTests {
    enum Asker: CaseIterable { case newTask, savedTask, newChannel, members }

    /// [asker] asks about the project WEB or its channel, and hears [answer], in `side` if the reader has left meanwhile.
    private func world(_ asker: Asker, hears answer: (Int, String), isElsewhere: Bool) async -> NotificationWorld {
        let world = NotificationWorld()
        await world.open()
        let store = world.directory.tasks!
        var part = "/tasks/WEB-1"
        if asker == .savedTask {
            store.show(web, in: UUID(), window: world.window)
            await store.readCard(web).value
        }
        let run: Task<Void, Never>
        switch asker {
        case .newTask:
            part = "/projects/WEB/tasks"
            world.server.holds = { $0.hasSuffix(part) || $0.hasPrefix(list) }
            let form = NewTask(store: store, projectKey: "WEB", clock: world.clock)
            form.title = "New"
            run = Task { _ = await form.submit(opening: world.navigation) }
        case .savedTask:
            world.server.holds = { $0.hasSuffix(part) || $0.hasPrefix(list) }
            run = store.save(.title("Typed"), of: web, seen: store.item(web)!)!
        case .newChannel:
            part = "/projects/WEB/channels"
            world.server.holds = { $0.hasSuffix(part) || $0.hasPrefix(list) }
            let sheet = NewChannel(directory: world.directory, projectKey: "WEB", navigation: world.navigation, clock: world.clock)!
            sheet.name = "plans"
            run = Task { await sheet.submit() }
        case .members:
            part = "/members"
            world.server.holds = { $0.hasSuffix(part) || $0.hasPrefix(list) }
            let feed = world.directory.feed(for: webChannel, authorID: NotificationPlaces.me)!
            run = Task { _ = await feed.loadLatest() }
        }
        #expect(await until { world.server.isHeld(part) })
        if isElsewhere {
            world.workspaces.enter("side")
            await world.follow()
        }
        world.server.holds = { $0.hasPrefix(list) }
        world.server.release(part, as: answer)
        await run.value
        return world
    }

    @Test(arguments: [Asker.newTask, .savedTask, .newChannel], [true, false])
    func aRefusedProjectIsHeardFromWhoeverAsked(asker: Asker, isElsewhere: Bool) async {
        for answer in [no(404, "project.not_found"), no(403, "access.forbidden")] {
            let world = await world(asker, hears: answer, isElsewhere: isElsewhere)
            #expect(await until { Set(world.hidden).isSuperset(of: [0, 1, 3, 4, 9]) }, "\(answer) \(world.hidden)")
            #expect(!world.hidden.contains(5) && !world.hidden.contains(6))
        }
    }

    @Test(arguments: [true, false]) func aTaskThatIsGoneIsHeardFromItsSave(isElsewhere: Bool) async {
        let world = await world(.savedTask, hears: no(404, "task.not_found"), isElsewhere: isElsewhere)
        #expect(await until { world.hidden == [3] })
    }

    /// A part of a channel is refused with the code of the workspace.
    @Test(arguments: [true, false]) func aRefusedWorkspaceIsHeardFromARequestOfAChannel(isElsewhere: Bool) async {
        let world = await world(.members, hears: no(404, "workspace.not_found"), isElsewhere: isElsewhere)
        #expect(await until { world.hidden == [0, 1, 2, 3, 4, 5, 9] })
    }

    /// Its channel WEB is open with the message of the first row.
    private func reading() async throws -> (NotificationWorld, MessageFeed, FeedMessage) {
        let world = NotificationWorld()
        await world.open()
        let id = world.server.items["a"]!.last!.messageID
        world.server.instead["\(webChannel)/messages"] = (200, #"{"messages":[{"id":"\#(id)","seq":"5","channelId":"\#(webChannel)","authorId":"\#(NotificationPlaces.uuid(1))","clientMsgId":"k","body":"hi","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false,"attachments":[{"fileId":"\#(NotificationPlaces.uuid(77))","name":"a.png","mime":"image/png","size":5,"status":"READY","width":5,"height":5}]}],"hasMore":false}"#)
        let feed = try #require(world.directory.feed(for: webChannel, authorID: NotificationPlaces.me))
        await feed.loadLatest()
        world.server.instead = [:]
        return (world, feed, try #require(feed.messages.first))
    }

    private enum Gone: CaseIterable { case source, target, unknown }

    /// The answer does not tell whether the channel of the message or the chosen one is gone, and only the body names that one.
    /// Both rows go at once, whatever the sheet finds out; the next list brings back the one that can be read.
    @Test(arguments: Gone.allCases) private func aRefusedForwardTakesBothChannelsUntilTheNextList(gone: Gone) async throws {
        let (world, feed, message) = try await reading()
        let direct = NotificationPlaces.direct["team"]!
        world.server.instead["/forward"] = no(404, "channel.not_found")
        if gone == .unknown { world.server.instead["aroundMessageId"] = (503, "{}") }
        world.server.lost["a"] = [gone == .source ? webChannel : direct]
        let sheet = try #require(ForwardMessage(directory: world.directory, feed: feed, message: message, clock: world.clock))
        sheet.pick(direct)
        world.server.holds = { $0.contains("aroundMessageId") || $0.hasPrefix(list) }
        let press = Task { await sheet.submit() }
        #expect(await until { world.server.isHeld("aroundMessageId") && world.server.isHeld(list) })
        #expect(world.hidden == [0, 1, 5, 9])
        world.server.release("aroundMessageId")
        await press.value
        #expect(world.hidden == [0, 1, 5, 9])
        world.server.holds = { _ in false }
        world.server.release(list)
        #expect(await until { world.isStill && world.hidden == (gone == .source ? [0, 1] : [5]) }, "\(world.hidden)")
    }

    /// Only the body names the message.
    @Test func aRefusedSourceOfATaskTakesItsMessage() async throws {
        let (world, feed, message) = try await reading()
        let form = try #require(NewTask(directory: world.directory, feed: feed, message: message, clock: world.clock))
        form.title = "New"
        world.server.instead["/projects/WEB/tasks"] = no(403, "task.source_message_forbidden")
        world.server.holds = { $0.hasPrefix(list) }
        #expect(await !form.submit(opening: world.navigation))
        #expect(form.failure == .sourceGone && world.hidden == [0])
    }

    /// Neither path of an upload names its channel.
    @Test(arguments: ["/files/upload-url", "/complete"]) func aRefusedUploadTakesItsChannel(part: String) async throws {
        let world = NotificationWorld()
        await world.open()
        world.server.holds = { $0.hasPrefix(list) }
        world.server.instead["/files/upload-url"] = (
            201, UploadAnswers.issued(NotificationPlaces.uuid(77), name: "a.txt", mime: "text/plain", size: 5)
        )
        world.server.instead[part] = no(404, "channel.not_found")
        let root = FileManager.default.temporaryDirectory.appending(path: "uploads-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let uploads = AttachmentUploads(
            client: try #require(world.directory.requestTicket()).client, channelID: webChannel,
            support: UploadSupport(root: root, network: FakeUploadNetwork()), clock: world.clock)
        uploads.attach([.bytes("a.txt")])
        #expect(await until { world.hidden == [0, 1, 9] })
    }

    private enum Download: CaseIterable { case lost, linkRanOut, noAnswer, otherCode }

    /// The code of a refused download does not tell a lost channel from a link that has run out: the channel is asked once.
    @Test(arguments: Download.allCases, [true, false]) private func aRefusedDownloadHasTheChannelAsked(why: Download, inViewer: Bool) async throws {
        let (world, feed, _) = try await reading()
        let store = AttachmentStore(client: try #require(world.directory.requestTicket()).client, accountID: "a")
        defer { store.retire() }
        let file = FeedAttachment(fileId: NotificationPlaces.uuid(77), name: "a.png", mime: "image/png", size: 5, status: .ready, width: 5, height: 5)
        if inViewer { store.openImage(file, of: try #require(feed.messages.first), in: feed) }
        #expect((store.viewer != nil) == inViewer)
        world.server.instead["/files/"] = no(403, why == .otherCode ? "auth.email_unverified" : "file.download_forbidden")
        if why == .lost { world.server.lost["a"] = [webChannel] }
        if why == .noAnswer { world.server.instead["\(webChannel)/messages"] = (503, "{}") }
        world.server.holds = { $0.hasPrefix(list) }
        let before = world.server.count("\(webChannel)/messages")
        await #expect(throws: (any Error).self) { try await store.download(file, in: inViewer ? nil : feed) }
        #expect(await until { world.server.count("\(webChannel)/messages") == before + (why == .otherCode ? 0 : 1) })
        await quiet(rounds: 12)
        #expect(world.hidden == (why == .lost ? [0, 1, 9] : []) && feed.isClosed == (why == .lost))
    }

    /// Several refused at once ask once. A later one asks again.
    @Test func refusedDownloadsAskOnceAtATime() async throws {
        let (world, feed, _) = try await reading()
        let store = AttachmentStore(client: try #require(world.directory.requestTicket()).client, accountID: "a")
        defer { store.retire() }
        let file = FeedAttachment(fileId: NotificationPlaces.uuid(77), name: "a.png", mime: "image/png", size: 5, status: .ready, width: 5, height: 5)
        world.server.instead["/files/"] = no(403, "file.download_forbidden")
        let messages = "\(webChannel)/messages"
        world.server.holds = { $0.contains(messages) }
        let before = world.server.count(messages)
        for _ in 0..<2 {
            await #expect(throws: (any Error).self) { try await store.download(file, in: feed) }
            await quiet(rounds: 12)
        }
        #expect(world.server.count(messages) == before + 1)
        world.server.holds = { _ in false }
        world.server.release()
        await quiet(rounds: 12)
        await #expect(throws: (any Error).self) { try await store.download(file, in: feed) }
        #expect(await until { world.server.count(messages) == before + 2 })
    }

    /// What is asked for because of a refusal is not about the things that the refused request was about.
    @Test func theListReadAfterARefusalNamesNothing() async {
        let places = RefusedPlaces()
        var heard: [(lost: [LostPlace], unnamed: [LostPlace])] = []
        places.listen { _, lost in heard.append((lost, RefusedPlaces.unnamed)) }
        let middleware = RefusedPlacesMiddleware(places: places, signIn: 1)
        _ = await RefusedPlaces.$unnamed.withValue([.channel(api)]) {
            try? await middleware.intercept(
                .init(method: .post, scheme: nil, authority: nil, path: "/api/files/upload-url"), body: nil,
                baseURL: URL(string: "https://example.com")!, operationID: "x"
            ) { _, _, _ in throw APIError(status: 404, code: "channel.not_found") }
        }
        #expect(heard.count == 1 && heard.first?.lost == [.channel(api)] && heard.first?.unnamed == [])
    }

    /// The first message of a thread, without the channel: the reply's row leads there.
    @Test func aThreadThatIsLostTakesTheRowsOfItsReplies() async {
        let world = NotificationWorld()
        await world.open()
        world.server.holds = { $0.hasPrefix(list) }
        world.center.lost([.message(Array(world.server.items["a"]!.reversed())[1].rootID)])
        #expect(world.hidden == [1])
    }

    /// A code that does not say what is lost takes the row that was tapped.
    @Test func aTapRefusedWithAnotherCodeTakesItsRow() async {
        let world = NotificationWorld()
        await world.open()
        world.server.instead["aroundMessageId"] = no(403, "message.edit_forbidden")
        world.server.holds = { $0.hasPrefix(list) }
        await world.tap(0)
        #expect(world.opening.failure?.reason == .gone && world.hidden == [0])
    }

    @Test func aTaskThatIsGoneIsHeardFromItsCard() async {
        let world = NotificationWorld()
        await world.open()
        let store = world.directory.tasks!
        world.server.instead["/tasks/WEB-1"] = no(404, "task.not_found")
        world.server.holds = { $0.hasPrefix(list) }
        store.show(web, in: UUID(), window: world.window)
        await store.readCard(web).value
        #expect(store.cards["WEB-1"]?.failure == .taskGone && world.hidden == [3])
    }

    /// Nobody of this invitation tells the directory.
    @Test func aRefusedWorkspaceIsHeardFromAnInvitation() async {
        let world = NotificationWorld()
        await world.open()
        let id = NotificationPlaces.uuid(77)
        world.workspaces.open(channelInvite: .channelInvite(workspaceSlug: "side", channelId: id, inviteId: id))
        let sheet = ChannelInvitation(invite: world.workspaces.channelInvite!, workspaces: world.workspaces, directory: world.directory)
        world.server.instead["/side/channels"] = no(404, "workspace.not_found")
        world.server.holds = { $0.hasPrefix(list) }
        await sheet.accept(opening: world.navigation)
        #expect(world.hidden == [6, 7, 8, 9])
    }

    /// Two notifications of one task or message: a refused tap hides both, and a failed read names none again.
    @Test(arguments: [true, false]) func allRowsOfWhatWasRefusedGo(isTask: Bool) async {
        let world = NotificationWorld()
        let about: StoredNotification.About = isTask ? .assigned(slug: "team", project: "WEB") : .mention(channel: webChannel)
        await world.open([about, about, .mention(channel: api)])
        if !isTask {
            // Both are of the message of the newest one.
            let item = world.server.items["a"]!.last!
            let other = world.server.items["a"]![1]
            let wire = { (one: StoredNotification) in world.server.wire(one, "a", stamp: 1) }
            let twin = wire(item).replacingOccurrences(of: #"{"id":"\#(item.id)","type""#, with: #"{"id":"\#(other.id)","type""#)
            world.server.instead[list] = (200, #"{"items":[\#(wire(item)),\#(twin),\#(wire(world.server.items["a"]![0]))],"nextCursor":null}"#)
            await world.center.refreshed()
        }
        world.server.instead[isTask ? "/tasks/WEB-1" : "aroundMessageId"] = no(404, isTask ? "task.not_found" : "message.not_found")
        world.server.instead[list] = (503, "{}")
        await world.tap(0)
        #expect(await world.settle())
        #expect(world.opening.failure?.reason == .gone && world.hidden == [0, 1])
    }

    /// The api, the one that asked and the directory say it, and one read follows.
    @Test(arguments: [(0, webChannel, "channel.not_found"), (3, "/tasks/WEB-1", "project.not_found"), (3, "/tasks/WEB-1", "task.not_found")])
    func aRefusalIsReadOnce(row: Int, part: String, code: String) async {
        let world = NotificationWorld()
        await world.open()
        let before = world.server.count(list)
        world.server.instead[part] = no(404, code)
        await world.tap(row)
        #expect(world.opening.failure?.reason == .gone)
        #expect(await world.settle())
        #expect(world.server.count(list) == before + 1)
    }

    /// Asked by another sign-in, it says nothing to this one.
    @Test func aRefusalOfAnotherSignInSaysNothing() async {
        let world = NotificationWorld()
        await world.open()
        world.store([.mention(channel: webChannel), .assigned(slug: "team", project: "WEB")], for: "b")
        let feed = world.directory.feed(for: webChannel, authorID: NotificationPlaces.me)!
        world.server.holds = { $0.contains(webChannel) || $0.contains("/tasks/WEB-1") }
        let page = Task { _ = await feed.loadLatest() }
        let card = world.directory.tasks!.readCard(web)
        #expect(await until { world.server.isHeld(webChannel) && world.server.isHeld("/tasks/WEB-1") })
        world.signIn("b")
        await world.follow()
        world.show()
        #expect(await until { world.rows.count == 2 && world.isStill })
        let before = world.server.count(list)
        while world.server.isHeld(webChannel) { world.server.release(webChannel, as: no(404, "channel.not_found")) }
        world.server.release("/tasks/WEB-1", as: no(404, "project.not_found"))
        await page.value
        await card.value
        await quiet(rounds: 4)
        #expect(world.hidden.isEmpty && !world.directory.isClosed(webChannel) && world.server.count(list) == before)
    }

    @Test func whatIsNoRefusalSaysNothing() async {
        for answer in [no(403, "auth.email_unverified"), (404, "no"), (403, "no"), no(403, "message.send_forbidden")] {
            let world = await world(.newTask, hears: answer, isElsewhere: true)
            await quiet(rounds: 4)
            #expect(world.hidden.isEmpty && !world.center.isReading, "\(answer)")
        }
    }

    /// Which thing a refusal is about.
    @Test func theCodeTellsWhatOfThePathIsLost() {
        func lost(_ status: Int, _ code: String?, _ path: String) -> [LostPlace] {
            RefusedPlacesMiddleware.lost(by: APIError(status: status, code: code), at: "/api" + path)
        }
        let task = "/workspaces/team/projects/WEB/tasks/WEB-1"
        #expect(lost(404, "workspace.not_found", task) == [.workspace("team")])
        #expect(lost(404, "project.not_found", task) == [.project("WEB", slug: "team")])
        #expect(lost(404, "task.not_found", task + "/events") == [.task("WEB-1", slug: "team")])
        #expect(lost(404, "channel.not_found", "/workspaces/team/channels/c/invites/i/accept") == [.channel("c")])
        #expect(lost(404, "workspace.not_found", "/channels/c/messages") == [.channel("c")])
        // Named in the body only.
        func lost(_ code: String, also: [LostPlace], _ path: String) -> [LostPlace] {
            RefusedPlacesMiddleware.lost(by: APIError(status: 404, code: code), at: "/api" + path, unnamed: also)
        }
        let forward = "/channels/c/messages/m/forward"
        #expect(lost("channel.not_found", also: [.channel("t")], forward) == [.channel("c"), .channel("t")])
        #expect(lost("message.not_found", also: [.channel("t")], forward) == [.message("m")])
        #expect(lost("channel.not_found", also: [.channel("t")], "/files/upload-url") == [.channel("t")])
        #expect(lost("task.source_message_forbidden", also: [.message("m")], "/workspaces/team/projects/WEB/tasks") == [.message("m")])
        #expect(lost("task.write_forbidden", also: [.message("m")], "/workspaces/team/projects/WEB/tasks") == [.project("WEB", slug: "team")])
        #expect(lost(404, "message.not_found", "/channels/c/messages/m/replies/r") == [.message("m"), .message("r")])
        #expect(lost(404, "message.not_found", "/channels/c/messages?limit=2&aroundMessageId=m") == [.message("m")])
        #expect(lost(404, "message.not_found", "/channels/c/pins/m") == [.message("m")])
        for code in ["task.read_forbidden", "task.write_forbidden", "access.forbidden", "channel.create_forbidden"] {
            #expect(lost(403, code, task) == [.project("WEB", slug: "team")])
        }
        #expect(lost(403, "access.forbidden", "/channels/c/read") == [.channel("c")])
        #expect(lost(403, "access.forbidden", "/workspaces/team/my-tasks") == [.workspace("team")])
        #expect(lost(404, "resource.not_found", "/workspaces/team/channels/c") == [.channel("c")])
        // The account, no code, a right to one action, a part, and what has no place.
        for (status, code) in [
            (403, "auth.email_unverified"), (403, "impersonation.read_only"), (403, "platform.two_factor_required"), (403, nil), (404, nil),
            (403, "message.edit_forbidden"), (403, "pin.forbidden"), (404, "task.checklist_item_not_found"), (409, "project.not_found"),
            (403, "channel.invite_forbidden"),
        ] as [(Int, String?)] {
            #expect(lost(status, code, "/workspaces/team/projects/WEB/channels/c").isEmpty, "\(status) \(code ?? "-")")
        }
        #expect(lost(403, "access.forbidden", "/me/push-devices").isEmpty)
        #expect(lost(404, "workspace.not_found", "/admin/workspaces/5").isEmpty)
    }
}
