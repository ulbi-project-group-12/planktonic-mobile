import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-00000000000a"
private let linus = "00000000-0000-4000-8000-00000000000b"
private let direct = "0190f5c4-0000-7000-8000-0000000000d1"
private let group = "0190f5c4-0000-7000-8000-0000000000d2"

/// Holds every presence read until the test answers it; the lists are answered at once, unless held.
private actor Server: ClientTransport {
    enum Answer { case online(Set<String>), status(Int), lost }

    private(set) var asked: [String] = []
    private(set) var listsAsked = 0
    private var waiting: [Int: CheckedContinuation<Answer, Never>] = [:]
    private var expected: [Int: (count: Int, end: CheckedContinuation<Void, Never>)] = [:]
    private var readers = 0
    private var heldLists: [(path: String, continuation: CheckedContinuation<Void, Never>)] = []
    private var projects: [String] = []
    var held: Int { heldLists.count }
    private var holdsLists = false
    private var refusesLists = false
    private var refusal = 404
    /// By the end of the path, beside `refuseLists`.
    private var failures: [String: Int] = [:]
    private var heldPath: String?
    private var peerIsActive = true

    func hold() { (holdsLists, heldPath) = (true, nil) }
    func releaseLists() {
        holdsLists = false
        for list in heldLists { list.continuation.resume() }
        heldLists = []
    }
    func releaseFirstList() { heldLists.removeFirst().continuation.resume() }
    func releaseList(_ end: String) {
        guard let index = heldLists.firstIndex(where: { $0.path.hasSuffix(end) }) else { return }
        heldLists.remove(at: index).continuation.resume()
    }
    func setProjects(_ keys: [String]) { projects = keys }
    func refuseLists(_ refuses: Bool, status: Int = 404) { (refusesLists, refusal) = (refuses, status) }
    func fail(_ statuses: [String: Int]) { failures = statuses }
    /// Holds only the lists whose path ends so; `releaseLists` lets them go.
    func hold(only path: String) { (holdsLists, heldPath) = (true, path) }
    func setPeer(active: Bool) { peerIsActive = active }

    /// Answers read number [index], counted from 0.
    func answer(_ index: Int, _ answer: Answer) { waiting.removeValue(forKey: index)?.resume(returning: answer) }

    /// The reads that reached the server, once there are at least [count].
    func reads(atLeast count: Int) async -> Int {
        guard asked.count < count else { return asked.count }
        readers += 1
        let id = readers
        // The read itself ends the wait: the app needs many turns on the main actor for it, which other suites keep busy.
        // The limit only keeps a broken test from hanging.
        let limit = Task {
            try await Task.sleep(for: .seconds(300))
            expected.removeValue(forKey: id)?.end.resume()
        }
        await withCheckedContinuation { expected[id] = (count, $0) }
        limit.cancel()
        return asked.count
    }

    private func noteRead(_ path: String) {
        asked.append(path)
        for (id, one) in expected where one.count <= asked.count {
            expected[id] = nil
            one.end.resume()
        }
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let path = request.path ?? ""
        if path.hasSuffix("/presence") {
            let index = asked.count
            noteRead(path)
            switch await withCheckedContinuation({ waiting[index] = $0 }) {
            case .online(let ids):
                return Self.json(200, #"{"onlineUserIds":[\#(ids.sorted().map { "\"\($0)\"" }.joined(separator: ","))]}"#)
            case .status(let status): return Self.json(status, "{}")
            case .lost: throw URLError(.networkConnectionLost)
            }
        }
        listsAsked += 1
        if holdsLists, heldPath.map(path.hasSuffix) ?? true {
            await withCheckedContinuation { heldLists.append((path, $0)) }
            // As the network does.
            try Task.checkCancellation()
        }
        if let status = failures.first(where: { path.hasSuffix($0.key) })?.value { return Self.json(status, "{}") }
        if refusesLists { return Self.json(refusal, "{}") }
        let person = #"{"userId":"\#(grace)","name":"Grace","active":\#(peerIsActive)}"#
        let counts = #""lastReadSeq":"0","unreadCount":0,"mentionCount":0"#
        if path.hasSuffix("/direct-messages") {
            return Self.json(200, #"[{"channelId":"\#(direct)","peer":\#(person),\#(counts)}]"#)
        }
        if path.hasSuffix("/group-conversations") {
            return Self.json(200, #"[{"channelId":"\#(group)","participants":[\#(person)],\#(counts)}]"#)
        }
        if path.hasSuffix("/projects") {
            let list = projects.map { #"{"id":"\#($0)","name":"\#($0)","key":"\#($0)","description":"","canCreateChannel":true}"# }
            return Self.json(200, "[\(list.joined(separator: ","))]")
        }
        return Self.json(200, "[]")
    }

    private static func json(_ status: Int, _ body: String) -> (HTTPResponse, HTTPBody?) {
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(asOfApi(status, body).utf8)))
    }
}

/// A socket whose `close` lasts until the test lets it go.
private struct SlowToClose: WebSocketConnection {
    let socket = acceptingSocket()
    let closing = Flag()
    let mayClose = Flag()

    func send(_ text: String) async throws { try await socket.send(text) }
    func receive() async throws -> String { try await socket.receive() }
    func close() async {
        await closing.raise()
        await mayClose.untilRaised()
        await socket.close()
    }
}

/// One socket, and after it (or without one) attempts that get no answer.
private actor Dialer: WebSocketConnector {
    private var socket: SlowToClose?
    private(set) var attempts = 0

    init(_ socket: SlowToClose? = nil) { self.socket = socket }

    func connect(to url: URL) async throws -> any WebSocketConnection {
        attempts += 1
        if let socket {
            self.socket = nil
            return socket
        }
        try await Task.sleep(for: .seconds(3600))
        throw URLError(.timedOut)
    }
}

/// The second retry of the attachments lasts until the test lets it go.
@MainActor
private final class SecondRetryHangs: TestAccount {
    private let (attachments, mayFinish): (Flag, Flag)

    init(attachments: Flag, mayFinish: Flag) { (self.attachments, self.mayFinish) = (attachments, mayFinish) }

    override func retryAttachments() async {
        if await attachments.raise() == 2 { await mayFinish.untilRaised() }
    }
}

@MainActor
private struct App {
    let server = Server()
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let time = ManualClock()
    let directory: ChannelDirectory
    let store: RealtimeStore

    init(
        workspace: String? = "team", connector: any WebSocketConnector = FakeConnector([]),
        clock: any SocketClock = TestSocketClock.neverSilent, account: (any RealtimeAccount)? = nil
    ) async {
        directory = ChannelDirectory(client: client(server, tokens), clock: time)
        store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: connector,
            clock: clock, account: account, currentUserID: { ada }, token: { "a1" }, refreshToken: {})
        if let workspace { await directory.load(workspace: workspace) }
    }

    /// Connected, with [online] in the first snapshot.
    static func connected(online: Set<String>) async -> App {
        let app = await App()
        await app.store.connect()
        await app.answer(0, .online(online))
        return app
    }

    /// Answers a read and waits until the app has taken it: the next read is out, or none is.
    func answer(_ index: Int, _ answer: Server.Answer, asksAgain: Bool = false) async {
        _ = await server.reads(atLeast: index + 1)
        await server.answer(index, answer)
        if asksAgain {
            #expect(await server.reads(atLeast: index + 2) == index + 2)
        } else {
            #expect(await eventually { await directory.presence?.isReading != true })
        }
    }

    func changed(_ userID: String, _ status: String) async {
        await store.handle(SocketEvent(payload: #"["presence:changed",{"userId":"\#(userID)","status":"\#(status)"}]"#)!)
    }

    func shown(_ people: [String] = [ada, grace, linus]) -> Set<String> { Set(people.filter(directory.isOnline)) }
}

@MainActor
struct WorkspacePresenceTests {
    @Test func theSnapshotAndTheEventsOverItShowWhoIsOnline() async {
        let app = await App.connected(online: [grace])
        #expect(app.shown() == [grace])
        #expect(app.directory.isPeerOnline(in: direct))
        await app.changed(linus, "online")
        #expect(app.shown() == [grace, linus])
        await app.changed(grace, "offline")
        #expect(app.shown() == [linus])
        #expect(!app.directory.isPeerOnline(in: direct))
        #expect(await app.server.asked == ["/api/workspaces/team/presence"])
    }

    @Test func aGroupHasNoMarkOfItsOwn() async {
        let app = await App.connected(online: [grace])
        #expect(!app.directory.isPeerOnline(in: group))
    }

    @Test func idsAreComparedLowercased() async {
        let app = await App.connected(online: [grace.uppercased()])
        #expect(app.shown() == [grace])
        #expect(app.directory.isOnline(grace.uppercased()))
        await app.changed(grace.uppercased(), "offline")
        #expect(app.shown() == [])
    }

    @Test func nothingIsKnownWithoutASnapshot() async {
        let app = await App()
        await app.changed(grace, "online")
        #expect(app.shown() == [])
        await app.store.connect()
        await app.changed(grace, "online")
        #expect(app.shown() == [])
    }

    @Test(arguments: [RealtimeSocket.Status.reconnecting, .offline, .stopped, .refused])
    func noDotsWhileDisconnected(status: RealtimeSocket.Status) async {
        let app = await App.connected(online: [grace])
        app.store.apply(status)
        #expect(app.shown() == [])
        // An event still on its way does not make the rest known.
        await app.changed(linus, "online")
        #expect(app.shown() == [])
        await app.store.connect()
        await app.answer(1, .online([linus]))
        #expect(app.shown() == [linus])
    }

    @Test func theBackgroundHidesTheDots() async {
        let app = await App.connected(online: [grace])
        await app.store.stop()
        #expect(app.shown() == [])
    }

    @Test func anEventDuringTheSnapshotLoadsItOnceMore() async {
        let app = await App()
        await app.store.connect()
        _ = await app.server.reads(atLeast: 1)
        await app.changed(grace, "offline")
        await app.changed(linus, "online")
        await app.answer(0, .online([grace]), asksAgain: true)
        #expect(app.shown() == [])
        // During the second read: over its answer, and no third one.
        await app.changed(linus, "offline")
        await app.changed(ada, "online")
        // Grace came back before it was asked for: her "offline" was of the first read.
        await app.answer(1, .online([linus, grace]))
        #expect(app.shown() == [ada, grace])
        await quiet()
        #expect(await app.server.asked.count == 2)
    }

    @Test(arguments: [Server.Answer.status(503), .status(429), .status(500), .lost])
    fileprivate func aFailedReadLeavesItUnknownUntilTheNextConnect(answer: Server.Answer) async {
        let app = await App()
        await app.store.connect()
        await app.answer(0, answer)
        await app.changed(grace, "online")
        await app.directory.load(workspace: "team")
        await quiet()
        #expect(app.shown() == [])
        #expect(await app.server.asked.count == 1)
        await app.store.connect()
        await app.answer(1, .online([grace]))
        #expect(app.shown() == [grace])
    }

    @Test func aFailedSecondReadShowsNothingOfTheFirst() async {
        let app = await App()
        await app.store.connect()
        _ = await app.server.reads(atLeast: 1)
        await app.changed(linus, "online")
        await app.answer(0, .online([grace]), asksAgain: true)
        await app.answer(1, .status(503))
        #expect(app.shown() == [])
    }

    @Test func aFailedReadAfterAnotherConnectTakesWhatWasKnown() async {
        let app = await App.connected(online: [grace])
        await app.store.connect()
        await app.answer(1, .status(503))
        #expect(app.shown() == [])
    }

    @Test func aSnapshotOfAnEarlierConnectionIsDropped() async {
        let app = await App()
        await app.store.connect()
        _ = await app.server.reads(atLeast: 1)
        app.store.apply(.reconnecting)
        await app.server.answer(0, .online([grace]))
        await quiet()
        #expect(app.shown() == [])

        await app.store.connect()
        _ = await app.server.reads(atLeast: 2)
        app.store.apply(.reconnecting)
        await app.store.connect()
        await app.answer(2, .online([linus]))
        await app.server.answer(1, .online([grace]))
        await quiet()
        #expect(app.shown() == [linus])
    }

    @Test func theSnapshotIsReadOnceEventsAreHandledAgain() async {
        let app = await App()
        await app.server.hold()
        let listed = await app.server.listsAsked
        let connecting = Task { await app.store.connect() }
        #expect(await eventually { await app.server.listsAsked > listed })
        await quiet()
        #expect(await app.server.asked.isEmpty)
        await app.server.releaseLists()
        await connecting.value
        #expect(await app.server.reads(atLeast: 1) == 1)
    }

    @Test func aConnectionLostDuringItsCatchUpReadsNothing() async {
        let app = await App()
        await app.server.hold()
        let listed = await app.server.listsAsked
        let connecting = Task { await app.store.connect() }
        #expect(await eventually { await app.server.listsAsked > listed })
        app.store.apply(.reconnecting)
        // Up again, and its own catch-up has not begun.
        app.store.apply(.connected)
        await app.server.releaseLists()
        await connecting.value
        await quiet()
        #expect(await app.server.asked.isEmpty)
    }

    @Test func aWorkspaceOpenedAfterTheConnectIsRead() async {
        let app = await App(workspace: nil)
        await app.store.connect()
        #expect(await app.server.asked.isEmpty)
        await app.directory.load(workspace: "team")
        await app.answer(0, .online([grace]))
        #expect(app.shown() == [grace])
    }

    @Test func anotherWorkspaceIsReadAnew() async {
        let app = await App.connected(online: [grace])
        await app.directory.load(workspace: "other")
        #expect(app.shown() == [])
        #expect(await app.server.reads(atLeast: 2) == 2)
        #expect(await app.server.asked.last == "/api/workspaces/other/presence")
        // Back before the answer: that of the workspace left behind says nothing here.
        await app.directory.load(workspace: "team")
        await app.answer(2, .online([linus]))
        await app.server.answer(1, .online([grace]))
        await quiet()
        #expect(app.shown() == [linus])

        app.store.apply(.offline)
        await app.directory.load(workspace: "other")
        await quiet()
        #expect(await app.server.asked.count == 3)
    }

    @Test func aSignOutHidesTheDotsAndDropsALateAnswer() async {
        let app = await App.connected(online: [grace])
        // A second CONNECT, whose read is out at the sign-out.
        await app.store.connect()
        _ = await app.server.reads(atLeast: 2)
        app.tokens.save(nil)
        #expect(app.shown() == [])
        // Another account, before anything here was reset.
        app.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "s1"))
        await app.server.answer(1, .online([linus]))
        await quiet()
        #expect(app.shown() == [])

        app.directory.reset()
        await app.store.reset()
        #expect(app.directory.presence == nil)
        await app.directory.load(workspace: "team")
        #expect(app.shown() == [])
        await quiet()
        #expect(await app.server.asked.count == 2)
    }

    @Test func aRefusedWorkspaceIsUnknownUntilItsListsAreReadAgain() async {
        let app = await App.connected(online: [grace])
        await app.server.refuseLists(true)
        await app.directory.load(workspace: "team")
        #expect(app.shown() == [])
        await app.changed(grace, "online")
        #expect(app.shown() == [])
        #expect(await app.server.asked.count == 1)
        await app.server.refuseLists(false)
        await app.directory.load(workspace: "team")
        await app.answer(1, .online([grace]))
        #expect(app.shown() == [grace])
        // Once.
        await app.directory.load(workspace: "team")
        await quiet()
        #expect(await app.server.asked.count == 2)
    }

    @Test func aWorkspaceThatIsBackIsNotReadWhileDisconnected() async {
        let app = await App.connected(online: [grace])
        await app.server.refuseLists(true)
        await app.directory.load(workspace: "team")
        app.store.apply(.offline)
        await app.server.refuseLists(false)
        await app.directory.load(workspace: "team")
        await quiet()
        #expect(await app.server.asked.count == 1)
    }

    /// The pause before the next attempt can take half a minute; `state` follows only after it.
    @Test func theDotsGoWhenTheSocketBreaksNotAfterThePause() async {
        let socket = acceptingSocket()
        let pause = Flag()
        let app = await App(
            connector: FakeConnector([socket]),
            clock: TestSocketClock(
                wait: { _ in await pause.untilRaised() }, silence: { _ in try await Task.sleep(for: .seconds(3600)) },
                jitter: { 0 }))
        await app.store.start()
        await app.answer(0, .online([grace]))
        #expect(app.shown() == [grace])
        await socket.push("1")
        #expect(await eventually { await app.shown() == [] })
        // The line about the connection comes no sooner than before.
        #expect(app.store.state == .connected)
        await app.store.stop()
        await pause.raise()
    }

    @Test func aCatchUpThatOutlivesItsSocketReadsNothing() async {
        let socket = acceptingSocket()
        let pause = Flag()
        let app = await App(
            connector: FakeConnector([socket]),
            clock: TestSocketClock(
                wait: { _ in await pause.raise(); try await Task.sleep(for: .seconds(3600)) },
                silence: { _ in try await Task.sleep(for: .seconds(3600)) }, jitter: { 0 }))
        await app.server.hold()
        let listed = await app.server.listsAsked
        await app.store.start()
        #expect(await eventually { await app.server.listsAsked > listed })
        await socket.push("1")
        await pause.untilRaised()
        await app.server.releaseLists()
        await quiet()
        #expect(await app.server.asked.isEmpty)
        await app.store.stop()
    }

    @Test func aConnectHandledAfterTheBreakReadsNothing() async {
        let app = await App()
        app.store.apply(.connected)
        await app.store.socketHooks().lost()
        await app.store.connected()
        await quiet()
        #expect(await app.server.asked.isEmpty)
    }

    @Test func aReadReplacedBeforeItWasSentIsNotSent() async {
        let app = await App()
        app.directory.followPresence()
        app.directory.followPresence()
        await app.answer(0, .online([grace]))
        #expect(app.shown() == [grace])
        await quiet()
        #expect(await app.server.asked.count == 1)
    }

    /// The server was down for the lists and the snapshot, and the connection stayed up.
    @Test func aServerThatIsBackOnTheSameConnectionIsReadOnce() async {
        let pause = Flag()
        let app = await App(
            connector: FakeConnector([acceptingSocket()]),
            clock: TestSocketClock(
                wait: { _ in await pause.untilRaised() }, silence: { _ in try await Task.sleep(for: .seconds(3600)) },
                jitter: { 0 }))
        await app.server.refuseLists(true, status: 503)
        await app.store.start()
        await app.answer(0, .status(503))
        await app.server.refuseLists(false)
        await pause.raise()
        #expect(await app.server.reads(atLeast: 2) == 2)
        await app.answer(1, .status(503))
        // Still failing: one more read was the whole of it, also when later catch-ups complete.
        app.directory.catchUpCompleted()
        await quiet()
        #expect(await app.server.asked.count == 2)
        // The next connection has its own.
        app.store.apply(.reconnecting)
        await app.store.connect()
        await app.answer(2, .status(503))
        app.directory.catchUpCompleted()
        await app.answer(3, .online([grace]))
        #expect(app.shown() == [grace])
        await app.store.stop()
    }

    @Test func aServerThatIsBackDuringTheReadIsReadOnceMoreWhenItFails() async {
        let app = await App()
        await app.store.connect()
        _ = await app.server.reads(atLeast: 1)
        app.directory.catchUpCompleted()
        await app.answer(0, .status(503), asksAgain: true)
        app.directory.catchUpCompleted()
        await app.answer(1, .status(503))
        await quiet()
        #expect(await app.server.asked.count == 2)
        // Said of a read that is over: nothing for the next connection's.
        app.store.apply(.reconnecting)
        await app.store.connect()
        await app.answer(2, .status(503))
        await quiet()
        #expect(await app.server.asked.count == 3)
    }

    @Test func aServerThatIsBackDuringTheReadDoesNotLiftARefusal() async {
        let app = await App()
        await app.server.refuseLists(true)
        await app.store.connect()
        _ = await app.server.reads(atLeast: 1)
        app.directory.catchUpCompleted()
        await app.answer(0, .status(503))
        await quiet()
        #expect(await app.server.asked.count == 1)
        app.store.apply(.reconnecting)
        await app.store.connect()
        _ = await app.server.reads(atLeast: 2)
        app.directory.catchUpCompleted()
        await app.answer(1, .status(404))
        await quiet()
        #expect(await app.server.asked.count == 2)
        // Refused, but a newer list has let the reader in: that read is the one more.
        app.store.apply(.reconnecting)
        app.directory.followPresence()
        _ = await app.server.reads(atLeast: 3)
        app.directory.catchUpCompleted()
        await app.server.refuseLists(false)
        await app.directory.load(workspace: "team")
        await app.answer(2, .status(404), asksAgain: true)
        await app.directory.load(workspace: "team")
        await app.answer(3, .status(503))
        await quiet()
        #expect(await app.server.asked.count == 4)
    }

    /// The catch-up of the connection before is still out when this one's fails.
    @Test func aRetryOfAnEarlierConnectionLeavesThisOneItsOwn() async {
        let (first, second) = (Flag(), Flag())
        let (sleeps, attachments, mayFinish) = (Flag(), Flag(), Flag())
        let app = await App(
            connector: FakeConnector([acceptingSocket()]),
            clock: TestSocketClock(
                wait: { _ in await (sleeps.raise() == 1 ? first : second).untilRaised() },
                silence: { _ in try await Task.sleep(for: .seconds(3600)) }, jitter: { 0 }),
            account: SecondRetryHangs(attachments: attachments, mayFinish: mayFinish))
        await app.server.refuseLists(true, status: 503)
        await app.store.start()
        await app.answer(0, .status(503))
        #expect(await eventually { await sleeps.raised == 1 })
        await app.server.refuseLists(false)
        await first.raise()
        #expect(await eventually { await attachments.raised == 2 })

        app.store.apply(.reconnecting)
        await app.server.refuseLists(true, status: 503)
        await app.store.connect()
        await app.answer(1, .status(503))
        await mayFinish.raise()
        await quiet()
        #expect(await app.server.asked.count == 2)
        #expect(app.store.state == .syncing)
        // Its own retry.
        await app.server.refuseLists(false)
        await second.raise()
        await app.answer(2, .online([grace]))
        #expect(app.shown() == [grace])
        #expect(app.store.state == .connected)
        await app.store.stop()
    }

    /// The network changed: the old socket may take its time to close.
    @Test func anExplicitReconnectHidesTheDotsBeforeTheSocketIsClosed() async {
        let socket = SlowToClose()
        let app = await App(connector: Dialer(socket))
        await app.store.start()
        await app.answer(0, .online([grace]))
        // One more read, out when the network changes.
        app.directory.followPresence()
        _ = await app.server.reads(atLeast: 2)
        #expect(app.shown() == [grace])
        let reconnecting = Task { await app.store.reconnect() }
        await socket.closing.untilRaised()
        #expect(app.shown() == [])
        await app.server.answer(1, .online([grace]))
        await quiet()
        #expect(app.shown() == [])
        // The line about the connection comes no sooner than before.
        #expect(app.store.state == .connected)
        await socket.mayClose.raise()
        await reconnecting.value
        #expect(await eventually { await app.store.state == .reconnecting })
        await app.store.stop()
    }

    /// One list says that the reader is out, and another fails otherwise.
    @Test(arguments: ["/projects", "/direct-messages", "/group-conversations"], [false, true])
    func aRefusalOfOneListCountsWhateverTheOthersSay(refusing: String, isLast: Bool) async {
        let app = await App.connected(online: [grace])
        let failing = refusing == "/projects" ? "/direct-messages" : "/projects"
        await app.server.fail([refusing: 404, failing: 503])
        await app.server.hold(only: isLast ? refusing : failing)
        let listed = await app.server.listsAsked
        let loading = Task { _ = await app.directory.load(workspace: "team") }
        #expect(await eventually { await app.server.listsAsked >= listed + 3 })
        await quiet()
        await release(app, loading)
        #expect(app.shown() == [])
        await app.server.fail([:])
        await app.directory.load(workspace: "team")
        await app.answer(1, .online([grace]))
        #expect(app.shown() == [grace])
    }

    @Test func aRefusalOfTheWorkspaceLeftBehindSaysNothingOfThisOne() async {
        let app = await App.connected(online: [grace])
        await app.server.fail(["/team/direct-messages": 404])
        await app.server.hold(only: "/team/direct-messages")
        let listed = await app.server.listsAsked
        let loading = Task { _ = await app.directory.load(workspace: "team") }
        #expect(await eventually { await app.server.listsAsked >= listed + 3 })
        await app.server.hold(only: "/other/direct-messages")
        let switching = Task { _ = await app.directory.load(workspace: "other") }
        #expect(await eventually { await app.server.listsAsked >= listed + 6 })
        await app.answer(1, .status(503))
        await app.server.releaseFirstList()
        await loading.value
        await release(app, switching)
        // A refusal would be over with these lists, and the presence read again.
        await quiet()
        #expect(await app.server.asked.count == 2)
    }

    /// The direct messages take longer to answer than the load waits after the projects failed.
    private func loadIsOver(_ app: App) async {
        await app.server.fail(["/projects": 503, "/direct-messages": 404])
        await app.server.hold(only: "/team/direct-messages")
        let listed = await app.server.listsAsked
        let ended = Flag()
        Task {
            await app.directory.load(workspace: "team")
            await ended.raise()
        }
        #expect(await eventually { await app.server.listsAsked >= listed + 3 })
        #expect(await eventually { app.time.waiting == 1 })
        app.time.advance(by: .seconds(5))
        #expect(await eventually { await ended.raised == 1 })
        #expect(app.directory.loadFailure == .unavailable)
        #expect(app.shown() == [grace])
    }

    @Test(arguments: [false, true]) func aRefusalThatComesAfterItsLoadCounts(newerIsOut: Bool) async {
        let app = await App.connected(online: [grace])
        await loadIsOver(app)
        let listed = await app.server.listsAsked
        let newer = newerIsOut ? Task { _ = await app.directory.load(workspace: "team") } : nil
        if newerIsOut { #expect(await eventually { await app.server.listsAsked >= listed + 3 }) }
        await app.server.releaseFirstList()
        #expect(await eventually { await app.shown() == [] })
        #expect(app.directory.loadFailure == .unavailable)
        await app.server.releaseLists()
        await newer?.value
        await app.server.fail([:])
        await app.directory.load(workspace: "team")
        await app.answer(1, .online([grace]))
        #expect(app.shown() == [grace])
    }

    /// The channel lists of two projects come late, one after the other: whatever the first says, a refusal counts.
    @Test(arguments: [(200, 403), (404, 403), (503, 403), (403, 200)])
    func aLateRefusalOfOneProjectCountsWhateverTheOtherSays(first: Int, second: Int) async {
        let app = await App.connected(online: [grace])
        await app.server.setProjects(["BE", "FE"])
        let answers = ["/BE/channels": first, "/FE/channels": second].filter { $0.value != 200 }
        await app.server.fail(answers.merging(["/direct-messages": 503]) { $1 })
        await app.server.hold(only: "/channels")
        let ended = Flag()
        Task {
            await app.directory.load(workspace: "team")
            await ended.raise()
        }
        #expect(await eventually { await app.server.held == 2 })
        #expect(await eventually { app.time.waiting == 1 })
        app.time.advance(by: .seconds(5))
        #expect(await eventually { await ended.raised == 1 })
        #expect(app.shown() == [grace])
        await app.server.releaseList("/BE/channels")
        await quiet()
        await app.server.releaseList("/FE/channels")
        #expect(await eventually { await app.shown() == [] })
    }

    @Test func aLateRefusalClosesUntilOneMoreRead() async {
        let app = await App.connected(online: [grace])
        await loadIsOver(app)
        await app.server.hold(only: "/none")
        await app.server.fail([:])
        #expect(await app.directory.load(workspace: "team"))
        await app.server.fail(["/direct-messages": 404])
        await app.server.releaseFirstList()
        await quiet()
        // Heard only now, it counts for one read of the lists (UL-1099): what was known before says nothing.
        #expect(app.shown() == [])
        await app.server.fail([:])
        #expect(await app.directory.load(workspace: "team"))
        await app.answer(1, .online([grace]))
        #expect(app.shown() == [grace])
        #expect(app.directory.loadFailure == nil)
    }

    @Test func aLateFailureOfAnotherKindChangesNothing() async {
        let app = await App.connected(online: [grace])
        await loadIsOver(app)
        await app.server.fail(["/direct-messages": 503])
        await app.server.releaseFirstList()
        await quiet()
        #expect(app.shown() == [grace])
    }

    @Test func aLateRefusalOfTheWorkspaceLeftBehindSaysNothingOfThisOne() async {
        let app = await App.connected(online: [grace])
        await loadIsOver(app)
        await app.server.fail(["/team/direct-messages": 404])
        await app.server.hold(only: "/other/direct-messages")
        let listed = await app.server.listsAsked
        let switching = Task { _ = await app.directory.load(workspace: "other") }
        #expect(await eventually { await app.server.listsAsked >= listed + 3 })
        await app.answer(1, .status(503))
        await app.server.releaseFirstList()
        await quiet()
        await release(app, switching)
        // A refusal would be over with these lists, and the presence read again.
        await quiet()
        #expect(await app.server.asked.count == 2)
    }

    @Test func aCompletedRetryReadsOnlyWhatIsUnknownAndWaitedForByNobody() async {
        let app = await App()
        app.directory.catchUpCompleted()
        await app.store.connect()
        _ = await app.server.reads(atLeast: 1)
        app.directory.catchUpCompleted()
        await app.answer(0, .online([grace]))
        app.directory.catchUpCompleted()
        await quiet()
        #expect(await app.server.asked.count == 1)
        // Refused: that waits for the lists.
        await app.server.refuseLists(true)
        await app.directory.load(workspace: "team")
        app.directory.catchUpCompleted()
        await quiet()
        #expect(await app.server.asked.count == 1)
        // Not while disconnected.
        app.store.apply(.reconnecting)
        await app.server.refuseLists(false)
        await app.directory.load(workspace: "team")
        app.directory.catchUpCompleted()
        await quiet()
        #expect(await app.server.asked.count == 1)
    }

    @Test func theAppStoppedDuringACatchUpReadsNothing() async {
        let app = await App()
        await app.server.hold()
        let listed = await app.server.listsAsked
        let connecting = Task { await app.store.connect() }
        #expect(await eventually { await app.server.listsAsked > listed })
        await app.store.stop()
        await app.server.releaseLists()
        await connecting.value
        await quiet()
        #expect(await app.server.asked.isEmpty)
    }

    @Test func aLateLossOfTheLastSignInsSocketChangesNothing() async {
        let app = await App()
        let old = app.store.socketHooks()
        await app.store.reset()
        await app.store.connect()
        await app.answer(0, .online([grace]))
        await old.lost()
        #expect(app.shown() == [grace])
    }

    @Test func accessThatReturnsOnTheSameConnectionIsReadAgain() async {
        let app = await App()
        await app.server.refuseLists(true)
        await app.store.connect()
        await app.answer(0, .status(404))
        await app.server.refuseLists(false)
        await app.directory.load(workspace: "team")
        await app.answer(1, .online([grace]))
        #expect(app.shown() == [grace])
    }

    /// The read of the CONNECT says nothing of the refusal of the lists before it.
    @Test func aRefusalOutlivesAReadThatFailsOtherwise() async {
        let app = await App()
        await app.server.refuseLists(true)
        await app.store.connect()
        await app.answer(0, .status(503))
        await app.server.refuseLists(false)
        await app.directory.load(workspace: "team")
        await app.answer(1, .online([grace]))
        #expect(app.shown() == [grace])
    }

    /// Asks for the lists and holds their answer; the caller lets it go.
    private func askLists(_ app: App) async -> Task<Void, Never> {
        await app.server.hold()
        let listed = await app.server.listsAsked
        let loading = Task { _ = await app.directory.load(workspace: "team") }
        #expect(await eventually { await app.server.listsAsked > listed })
        return loading
    }

    private func release(_ app: App, _ loading: Task<Void, Never>) async {
        await app.server.releaseLists()
        await loading.value
    }

    @Test func aListAskedForBeforeTheRefusalStartsNoRead() async {
        let app = await App()
        let loading = await askLists(app)
        app.directory.followPresence()
        await app.answer(0, .status(404))
        await release(app, loading)
        await quiet()
        #expect(await app.server.asked.count == 1)
        await app.directory.load(workspace: "team")
        #expect(await app.server.reads(atLeast: 2) == 2)
    }

    @Test func aRefusalThatAnswersAfterANewerListIsReadOnceMore() async {
        let app = await App()
        await app.store.connect()
        _ = await app.server.reads(atLeast: 1)
        await app.directory.load(workspace: "team")
        await app.answer(0, .status(404), asksAgain: true)
        await app.answer(1, .status(404))
        await quiet()
        #expect(await app.server.asked.count == 2)
    }

    @Test func aSnapshotAskedForBeforeARefusalWasHeardSaysNothing() async {
        let app = await App()
        var loading = await askLists(app)
        app.directory.followPresence()
        _ = await app.server.reads(atLeast: 1)
        await app.server.refuseLists(true)
        await release(app, loading)
        await app.answer(0, .online([grace]))
        #expect(app.directory.isRefused && app.shown() == [])

        // Let in again, who is online is asked for by itself.
        await app.server.refuseLists(false)
        loading = await askLists(app)
        await release(app, loading)
        await app.answer(1, .online([linus]))
        #expect(app.shown() == [linus])
    }

    @Test func aListTakesSomebodyGoneFromASnapshotAskedForBeforeIt() async {
        let app = await App()
        await app.store.connect()
        _ = await app.server.reads(atLeast: 1)
        await app.server.setPeer(active: false)
        await app.directory.load(workspace: "team")
        await app.answer(0, .online([grace, linus]))
        #expect(app.shown() == [linus])
        await app.server.setPeer(active: true)
        await app.directory.load(workspace: "team")
        #expect(!app.directory.isPeerOnline(in: direct))
    }

    /// The direct messages or the groups say that somebody is gone, and another list fails.
    @Test(arguments: ["/projects", "/direct-messages", "/group-conversations"])
    func aListThatNamesSomebodyGoneCountsWhateverTheOthersSay(failing: String) async {
        let app = await App.connected(online: [grace, linus])
        await app.server.setPeer(active: false)
        await app.server.fail([failing: 503])
        await app.directory.load(workspace: "team")
        #expect(app.directory.loadFailure != nil)
        #expect(app.shown() == [linus])
        #expect(!app.directory.isPeerOnline(in: direct))
        // What was heard after that list was asked for stays, with a failure too.
        let loading = await askLists(app)
        await app.changed(grace, "online")
        await release(app, loading)
        #expect(app.shown() == [grace, linus])
    }

    @Test func anOlderListTakesNobodyFromANewerSnapshot() async {
        let app = await App()
        await app.server.setPeer(active: false)
        let loading = await askLists(app)
        app.directory.followPresence()
        await app.answer(0, .online([grace]))
        await release(app, loading)
        #expect(app.shown() == [grace])
    }

    @Test func aListTakesAnOlderEventAboutSomebodyGone() async {
        let app = await App()
        await app.store.connect()
        _ = await app.server.reads(atLeast: 1)
        await app.changed(grace, "online")
        await app.server.setPeer(active: false)
        await app.directory.load(workspace: "team")
        // Nothing newer than the snapshot's asking is left: it is not asked for again.
        await app.answer(0, .online([grace, linus]))
        #expect(app.shown() == [linus])
    }

    @Test func anEventNewerThanTheListsAskingStays() async {
        let app = await App()
        await app.store.connect()
        _ = await app.server.reads(atLeast: 1)
        await app.server.setPeer(active: false)
        var loading = await askLists(app)
        await app.changed(grace, "online")
        await release(app, loading)
        await app.answer(0, .online([]), asksAgain: true)
        await app.answer(1, .online([grace]))
        #expect(app.shown() == [grace])
        // The same over a known snapshot.
        loading = await askLists(app)
        await app.changed(grace, "offline")
        await app.changed(grace, "online")
        await release(app, loading)
        #expect(app.shown() == [grace])
    }

    @Test func aConversationJustOpenedHasItsPerson() async {
        let app = await App.connected(online: [linus])
        func open(_ id: String, isGroup: Bool) {
            app.directory.noteOpened(
                Conversation(id: id, people: ["Linus"], isGroup: isGroup, active: true),
                members: [MentionCandidate(userId: linus, name: "Linus")])
        }
        open("0190F5C4-0000-7000-8000-0000000000D3", isGroup: false)
        open("0190f5c4-0000-7000-8000-0000000000d4", isGroup: true)
        #expect(app.directory.isPeerOnline(in: "0190f5c4-0000-7000-8000-0000000000d3"))
        #expect(app.directory.isPeerOnline(in: "0190F5C4-0000-7000-8000-0000000000D3"))
        #expect(!app.directory.isPeerOnline(in: "0190f5c4-0000-7000-8000-0000000000d4"))
    }

    @Test func nothingIsSaidOfSomebodyWhoLeftTheWorkspace() async {
        let app = await App.connected(online: [grace, linus])
        await app.server.setPeer(active: false)
        await app.directory.load(workspace: "team")
        #expect(app.shown() == [linus])
        // Back: whether they are online the next event or snapshot tells.
        await app.server.setPeer(active: true)
        await app.directory.load(workspace: "team")
        #expect(!app.directory.isPeerOnline(in: direct))
        await app.changed(grace, "online")
        #expect(app.directory.isPeerOnline(in: direct))
        // Not even when an event names them while they are out.
        await app.server.setPeer(active: false)
        await app.directory.load(workspace: "team")
        await app.changed(grace, "online")
        #expect(!app.directory.isPeerOnline(in: direct))
    }

    @Test func aStatusOfANewerServerIsNotOnlineAndADamagedEventIsNothing() async {
        let app = await App.connected(online: [grace, linus])
        await app.changed(grace, "away")
        #expect(app.shown() == [linus])
        await app.store.handle(SocketEvent(payload: #"["presence:changed",{"userId":"\#(linus)"}]"#)!)
        await app.store.handle(SocketEvent(payload: #"["presence:changed",[1,2]]"#)!)
        #expect(app.shown() == [linus])
    }

    /// People come and go, events arrive late, reads are answered late, out of date or not at all, the
    /// connection drops and the workspace changes. Never a dot without a snapshot of this connection and
    /// workspace; and once every event has been handled, what is known is the truth.
    @Test(arguments: 0..<40) func whatIsShownIsTrueWhateverTheOrder(seed: UInt64) async {
        struct Read {
            /// Who was online when it was asked.
            let then: Set<String>
            var isCurrent = true
            var isSecond = false
            var sawEvent = false
            /// A catch-up completed since it began.
            var sawRecovery = false
        }
        var random = SeededRandom(mixing: seed)
        let people = [ada, grace, linus]
        // Attempts without an answer: the only word of this socket is the store's own, at a reconnect.
        let dialer = Dialer()
        let app = await App(connector: dialer)
        await app.store.start()
        #expect(await eventually { await dialer.attempts == 1 })
        var online: Set<String> = []
        var events: [(id: String, isOnline: Bool)] = []
        var reads: [Int: Read] = [:]
        var (isConnected, isKnown, asked, slug) = (false, false, 0, "team")
        /// The one more read of this connection was made.
        var hasRetried = false

        func ask(second: Bool = false, recovered: Bool = false) async {
            reads[asked] = Read(then: online, isSecond: second, sawRecovery: recovered)
            asked += 1
            #expect(await app.server.reads(atLeast: asked) == asked)
        }
        func forgetReads() { for index in reads.keys { reads[index]?.isCurrent = false } }

        for step in 0..<70 {
            switch Int.random(in: 0..<14, using: &random) {
            case 0 where isConnected:
                let statuses: [RealtimeSocket.Status] = [.reconnecting, .offline, .stopped]
                let index = Int.random(in: 0...statuses.count, using: &random)
                if index < statuses.count {
                    app.store.apply(statuses[index])
                } else {
                    await app.store.reconnect()
                }
                (isConnected, isKnown, events, hasRetried) = (false, false, [], false)
                forgetReads()
            case 1 where isConnected:
                slug = slug == "team" ? "other" : "team"
                forgetReads()
                (isKnown, hasRetried) = (false, false)
                await app.directory.load(workspace: slug)
                await ask()
            case 0...3 where !isConnected:
                await app.store.connect()
                isConnected = true
                await ask()
            case 2...5:
                let id = people.randomElement(using: &random)!
                let isOnline = online.remove(id) == nil
                if isOnline { online.insert(id) }
                if isConnected { events.append((id, isOnline)) }
            case 6...8 where !events.isEmpty:
                let event = events.removeFirst()
                await app.changed(event.id, event.isOnline ? "online" : "offline")
                for index in reads.keys { reads[index]?.sawEvent = true }
            case 12:
                app.directory.catchUpCompleted()
                if let index = reads.first(where: \.value.isCurrent)?.key {
                    reads[index]?.sawRecovery = true
                } else if isConnected, !isKnown, !hasRetried {
                    hasRetried = true
                    await ask()
                }
            default:
                guard let index = reads.keys.sorted().randomElement(using: &random), let read = reads[index] else { continue }
                reads[index] = nil
                let fails = Int.random(in: 0..<5, using: &random) == 0
                let snapshot = Bool.random(using: &random) ? read.then : online
                await app.server.answer(index, fails ? .status(503) : .online(snapshot))
                guard read.isCurrent else {
                    await quiet(rounds: 2)
                    break
                }
                if !fails, read.sawEvent, !read.isSecond {
                    await ask(second: true, recovered: read.sawRecovery)
                } else if fails, read.sawRecovery, !hasRetried {
                    (isKnown, hasRetried) = (false, true)
                    await ask()
                } else {
                    #expect(await eventually { await app.directory.presence?.isReading == false })
                    isKnown = !fails
                }
            }
            let shown = app.shown()
            if !isKnown { #expect(shown == [], "seed \(seed), step \(step)") }
            if isKnown, events.isEmpty { #expect(shown == online, "seed \(seed), step \(step)") }
            #expect(await app.server.asked.count == asked, "seed \(seed), step \(step)")
            // Out of step with the app: the rest would only wait for reads that do not come.
            if await app.server.asked.count != asked { return }
        }
    }
}
