import Foundation
import Testing

@testable import AppCore

let openFrame = #"0{"sid":"s1","upgrades":[],"pingInterval":25000,"pingTimeout":20000,"maxPayload":1000000}"#

/// A WebSocket that replays frames: [script] answers each frame the client sends.
actor FakeSocket: WebSocketConnection {
    typealias Script = @Sendable (_ sent: String, _ socket: FakeSocket) async -> Void

    private var inbound: [String]
    private var waiter: CheckedContinuation<String, any Error>?
    private(set) var sent: [String] = []
    private(set) var closed = false
    private let script: Script

    init(_ frames: [String] = [openFrame], script: @escaping Script = { _, _ in }) {
        inbound = frames
        self.script = script
    }

    func push(_ frame: String) {
        if let waiter {
            self.waiter = nil
            waiter.resume(returning: frame)
        } else {
            inbound.append(frame)
        }
    }

    func send(_ text: String) async throws {
        guard !closed else { throw URLError(.networkConnectionLost) }
        sent.append(text)
        await script(text, self)
    }

    func receive() async throws -> String {
        guard !closed else { throw URLError(.networkConnectionLost) }
        if !inbound.isEmpty { return inbound.removeFirst() }
        return try await withCheckedThrowingContinuation { waiter = $0 }
    }

    func close() {
        closed = true
        waiter?.resume(throwing: URLError(.cancelled))
        waiter = nil
    }
}

/// Hands out the next socket for each connect; none left means the network is down.
actor FakeConnector: WebSocketConnector {
    private var sockets: [FakeSocket]
    private(set) var connects = 0

    init(_ sockets: [FakeSocket]) {
        self.sockets = sockets
    }

    func connect(to url: URL) async throws -> any WebSocketConnection {
        connects += 1
        guard !sockets.isEmpty else { throw URLError(.notConnectedToInternet) }
        return sockets.removeFirst()
    }
}

/// What the hooks saw.
actor Recorder {
    private(set) var statuses: [RealtimeSocket.Status] = []
    private(set) var events: [String] = []
    private(set) var connects = 0
    private(set) var refreshes = 0
    private(set) var delays: [Double] = []
    var token = "t1"

    func status(_ status: RealtimeSocket.Status) { statuses.append(status) }
    func event(_ name: String) { events.append(name) }
    func connected() { connects += 1 }
    func refreshed() {
        refreshes += 1
        token = "t2"
    }
    func slept(_ seconds: Double) { delays.append(seconds) }
}

/// The server's answer to CONNECT, then [after].
func acceptingSocket(after: [String] = []) -> FakeSocket {
    FakeSocket { sent, socket in
        guard sent.hasPrefix("40") else { return }
        await socket.push(#"40{"sid":"n1"}"#)
        for frame in after { await socket.push(frame) }
    }
}

func refusingSocket(_ code: String) -> FakeSocket {
    FakeSocket { sent, socket in
        guard sent.hasPrefix("40") else { return }
        await socket.push(#"44{"message":"refused","data":{"code":"\#(code)"}}"#)
    }
}

/// Polls [condition] 400 times, about two seconds on an idle machine. As in `quiet`, every round waits
/// for a turn on the main actor: while other suites keep it busy, nothing awaited can happen either.
func eventually(_ condition: @Sendable () async -> Bool) async -> Bool {
    for _ in 0..<400 {
        if await condition() { return true }
        await MainActor.run {}
        try? await Task.sleep(for: .milliseconds(5))
    }
    return false
}

/// Gives work that should not happen the chance to happen: every round waits for a turn on the main
/// actor, which a fixed sleep does not get while other suites keep it busy.
func quiet(rounds: Int = 60) async {
    for _ in 0..<rounds {
        await MainActor.run {}
        try? await Task.sleep(for: .milliseconds(5))
    }
}

/// The connection is never found dead.
@Sendable private func neverSilent(_: Double) async throws { try await Task.sleep(for: .seconds(3600)) }

private func socket(
    _ connector: FakeConnector, _ recorder: Recorder,
    deadline: @escaping @Sendable (Double) async throws -> Void
) -> RealtimeSocket {
    RealtimeSocket(
        url: URL(string: "ws://localhost/socket.io/?EIO=4&transport=websocket")!, connector: connector,
        hooks: .init(
            token: { await recorder.token },
            refreshToken: { await recorder.refreshed() },
            status: { await recorder.status($0) }, lost: {},
            connected: { await recorder.connected() },
            event: { await recorder.event($0.name) }, arrived: { _ in }),
        clock: TestSocketClock(
            wait: { seconds in
                await recorder.slept(seconds)
                try await Task.sleep(for: .milliseconds(1))
            },
            silence: deadline,
            jitter: { 0.5 }))
}

struct RealtimeSocketTests {
    @Test func handshakeAuthPingAndEvents() async {
        let server = acceptingSocket(after: ["2", #"42["message:new",{"message":{}}]"#, #"423["channel:changed",{}]"#])
        let recorder = Recorder()
        let realtime = socket(FakeConnector([server]), recorder, deadline: neverSilent)
        await realtime.start()

        #expect(await eventually { await recorder.events.count == 2 })
        #expect(await eventually { await server.sent.count == 3 })
        let sent = await server.sent
        // CONNECT with the token, pong to the ping, ack for the event that asked for one.
        #expect(sent == [#"40{"token":"t1"}"#, "3", "433[]"])
        #expect(await recorder.events == ["message:new", "channel:changed"])
        #expect(await recorder.statuses == [.connecting, .connected])
        #expect(await recorder.connects == 1)
        await realtime.stop()
        #expect(await server.closed)
        #expect(await recorder.statuses.last == .stopped)
    }

    @Test func aRefusedTokenIsRefreshedOnceThenUsed() async {
        let connector = FakeConnector([refusingSocket("auth.unauthorized"), acceptingSocket()])
        let recorder = Recorder()
        let realtime = socket(connector, recorder, deadline: neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.connects == 1 })
        #expect(await recorder.refreshes == 1)
        // Retried at once, without a backoff, with the new token.
        #expect(await recorder.delays.isEmpty)
        await realtime.stop()
    }

    @Test func aSecondRefusalBacksOffInsteadOfRefreshingForever() async {
        let connector = FakeConnector([refusingSocket("auth.unauthorized"), refusingSocket("auth.unauthorized")])
        let recorder = Recorder()
        let realtime = socket(connector, recorder, deadline: neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.delays.count >= 2 })
        // Refreshed before each retry after a refusal, not only the first.
        #expect(await recorder.refreshes == 2)
        #expect(await recorder.statuses.contains(.offline))
        await realtime.stop()
    }

    @Test func anUnconfirmedEmailStopsTheAttempts() async {
        let connector = FakeConnector([refusingSocket("auth.email_not_verified"), acceptingSocket()])
        let recorder = Recorder()
        let realtime = socket(connector, recorder, deadline: neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.statuses.last == .refused })
        try? await Task.sleep(for: .milliseconds(50))
        #expect(await connector.connects == 1)
    }

    @Test func aDroppedConnectionReconnectsAndCatchesUpAgain() async {
        let connector = FakeConnector([acceptingSocket(after: ["1"]), acceptingSocket()])
        let recorder = Recorder()
        let realtime = socket(connector, recorder, deadline: neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.connects == 2 })
        #expect(await recorder.statuses == [.connecting, .connected, .reconnecting, .connected])
        // Even after a connection that worked, the next one waits a little.
        #expect(await recorder.delays == [0.5])
        await realtime.stop()
    }

    @Test func aBrokenConnectionIsToldBeforeThePauseAndItsStatusAfterIt() async {
        let (recorder, lost, pause) = (Recorder(), Flag(), Flag())
        let realtime = RealtimeSocket(
            url: URL(string: "ws://localhost/")!,
            connector: FakeConnector([acceptingSocket(after: ["1"]), acceptingSocket()]),
            hooks: .init(
                token: { "t1" }, refreshToken: {}, status: { await recorder.status($0) }, lost: { await lost.raise() },
                connected: { await recorder.connected() }, event: { _ in }, arrived: { _ in }),
            clock: TestSocketClock(
                wait: { _ in await pause.untilRaised() }, silence: { _ in try await Task.sleep(for: .seconds(3600)) },
                jitter: { 0.5 }))
        await realtime.start()
        #expect(await eventually { await lost.raised == 1 })
        #expect(await recorder.statuses == [.connecting, .connected])
        await pause.raise()
        #expect(await eventually { await recorder.connects == 2 })
        #expect(await recorder.statuses == [.connecting, .connected, .reconnecting, .connected])
        await realtime.stop()
        #expect(await lost.raised == 1)
    }

    @Test func connectionsDroppedBeforeTheFirstPingKeepBackingOff() async {
        let connector = FakeConnector([acceptingSocket(after: ["1"]), acceptingSocket(after: ["1"]), acceptingSocket(after: ["1"])])
        let recorder = Recorder()
        let realtime = socket(connector, recorder, deadline: neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.delays.count >= 3 })
        #expect(Array(await recorder.delays.prefix(3)) == [0.5, 1.0, 2.0])
        await realtime.stop()
    }

    @Test func aConnectionThatLivedToAPingResetsTheBackoff() async {
        let connector = FakeConnector([acceptingSocket(after: ["1"]), acceptingSocket(after: ["2", "1"]), acceptingSocket(after: ["1"])])
        let recorder = Recorder()
        let realtime = socket(connector, recorder, deadline: neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.delays.count >= 3 })
        #expect(Array(await recorder.delays.prefix(3)) == [0.5, 0.5, 0.5])
        await realtime.stop()
    }

    @Test func failedAttemptsBackOffAndShowOffline() async {
        let connector = FakeConnector([])
        let recorder = Recorder()
        let realtime = socket(connector, recorder, deadline: neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.delays.count >= 3 })
        let delays = await recorder.delays
        #expect(Array(delays.prefix(3)) == [0.5, 1.0, 2.0])
        #expect(await recorder.statuses.prefix(2) == [.connecting, .offline])
        await realtime.stop()
    }

    @Test func aSilentConnectionIsDroppedAndOpenedAgain() async {
        // The server answers CONNECT and then nothing: no ping within pingInterval + pingTimeout.
        let silent = acceptingSocket()
        let connector = FakeConnector([silent, acceptingSocket()])
        let recorder = Recorder()
        let quiet = Flag()
        let realtime = socket(connector, recorder) { seconds in
            // The liveness deadline (25 s + 20 s) passes once the test has seen the connection.
            if seconds == 45 {
                while await quiet.raised == 0 { try await Task.sleep(for: .milliseconds(2)) }
                return
            }
            try await Task.sleep(for: .seconds(3600))
        }
        await realtime.start()
        #expect(await eventually { await recorder.connects == 1 })
        await quiet.raise()
        #expect(await eventually { await silent.closed })
        #expect(await eventually { await connector.connects >= 2 })
        await realtime.stop()
    }

    @Test func reconnectDropsTheSocketAndConnectsAtOnce() async {
        let first = acceptingSocket()
        let connector = FakeConnector([first, acceptingSocket()])
        let recorder = Recorder()
        let realtime = socket(connector, recorder, deadline: neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.connects == 1 })
        await realtime.reconnect()
        #expect(await first.closed)
        #expect(await eventually { await recorder.connects == 2 })
        #expect(await recorder.delays.isEmpty)
        await realtime.stop()
    }

    // MARK: emit (UL-986)

    private struct Typing: Encodable {
        var channelId = "c1"
    }
    private static let frame = #"42["typing",{"channelId":"c1"}]"#

    @Test func anEmitGoesOutAsOneFrame() async {
        let server = acceptingSocket()
        let recorder = Recorder()
        let realtime = socket(FakeConnector([server]), recorder, deadline: neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.connects == 1 })
        #expect(await realtime.emit("typing", Typing()))
        #expect(await server.sent.last == Self.frame)
        await realtime.stop()
    }

    @Test func nothingIsEmittedBeforeTheServerAccepted() async {
        // Open, but the server has not answered CONNECT.
        let server = FakeSocket()
        let realtime = socket(FakeConnector([server]), Recorder(), deadline: neverSilent)
        await realtime.start()
        #expect(await eventually { await server.sent.count == 1 })
        #expect(await realtime.emit("typing", Typing()) == false)
        #expect(await server.sent.count == 1)
        await realtime.stop()
    }

    @Test func emitWhileDisconnectedSendsNothingAndIsNotReplayedAfterReconnect() async {
        let (first, second, pause, recorder) = (acceptingSocket(), acceptingSocket(), Flag(), Recorder())
        let lost = Flag()
        let realtime = RealtimeSocket(
            url: URL(string: "ws://localhost/")!, connector: FakeConnector([first, second]),
            hooks: .init(
                token: { "t1" }, refreshToken: {}, status: { await recorder.status($0) }, lost: { await lost.raise() },
                connected: { await recorder.connected() }, event: { _ in }, arrived: { _ in }),
            clock: TestSocketClock(
                wait: { _ in await pause.untilRaised() }, silence: { _ in try await Task.sleep(for: .seconds(3600)) },
                jitter: { 0.5 }))
        #expect(await realtime.emit("typing", Typing()) == false)
        await realtime.start()
        #expect(await eventually { await recorder.connects == 1 })
        await first.push("1")
        #expect(await eventually { await lost.raised == 1 })
        // In the pause the status still says "connected".
        #expect(await realtime.status == .connected)
        #expect(await realtime.emit("typing", Typing()) == false)
        await pause.raise()
        #expect(await eventually { await recorder.connects == 2 })
        await quiet(rounds: 10)
        #expect(await first.sent.contains(Self.frame) == false)
        #expect(await second.sent.contains(Self.frame) == false)
        await realtime.stop()
        #expect(await realtime.emit("typing", Typing()) == false)
    }

    @Test func anEmitOfAnEndedRunIsNotWrittenToTheNextConnection() async {
        let (connector, recorder) = (StuckThenWell(), Recorder())
        let first = connector.stuck
        let (asked, answer) = (Flag(), Flag())
        let realtime = RealtimeSocket(
            url: URL(string: "ws://localhost/")!, connector: connector,
            hooks: .init(
                token: { "t1" }, refreshToken: {}, status: { await recorder.status($0) }, lost: {},
                connected: { await recorder.connected() }, event: { _ in }, arrived: { _ in }),
            clock: TestSocketClock.neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.connects == 1 })
        async let emitted = realtime.emit("typing", Typing()) {
            await asked.raise()
            await answer.untilRaised()
            return true
        }
        #expect(await eventually { await asked.raised == 1 })
        await realtime.reconnect()
        #expect(await eventually { await recorder.connects == 2 })
        await answer.raise()
        #expect(await emitted == false)
        // Not even tried on the old one, and not written to the new one.
        #expect(await first.writes.raised == 0)
        #expect(await connector.well.sent.contains(Self.frame) == false)
        await realtime.stop()
    }

    @Test func anUnwantedEmitIsNotWritten() async {
        let (server, recorder) = (acceptingSocket(), Recorder())
        let realtime = socket(FakeConnector([server]), recorder, deadline: neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.connects == 1 })
        #expect(await realtime.emit("typing", Typing(), if: { false }) == false)
        #expect(await server.sent.count == 1)
        #expect(await realtime.emit("typing", Typing()))
        await realtime.stop()
    }

    /// A socket that takes the CONNECT and whose later writes hang until it is let go.
    private struct Stuck: WebSocketConnection {
        let socket = acceptingSocket()
        let writes = Flag()
        let release = Flag()

        func send(_ text: String) async throws {
            if text.hasPrefix("42") {
                await writes.raise()
                await release.untilRaised()
            }
            try await socket.send(text)
        }
        func receive() async throws -> String { try await socket.receive() }
        func close() async { await socket.close() }
    }

    private actor StuckThenWell: WebSocketConnector {
        let stuck = Stuck()
        let well = acceptingSocket()
        private var isFirst = true
        func connect(to url: URL) async throws -> any WebSocketConnection {
            defer { isFirst = false }
            if isFirst { return stuck }
            return well
        }
    }

    @Test func onlyOneWriteIsOutAndAStuckOneDoesNotBlockTheNextConnection() async {
        let (connector, recorder) = (StuckThenWell(), Recorder())
        let realtime = RealtimeSocket(
            url: URL(string: "ws://localhost/")!, connector: connector,
            hooks: .init(
                token: { "t1" }, refreshToken: {}, status: { await recorder.status($0) }, lost: {},
                connected: { await recorder.connected() }, event: { _ in }, arrived: { _ in }),
            clock: TestSocketClock.neverSilent)
        await realtime.start()
        #expect(await eventually { await recorder.connects == 1 })
        async let hanging = realtime.emit("typing", Typing())
        #expect(await eventually { await connector.stuck.writes.raised == 1 })
        #expect(await realtime.emit("typing", Typing()) == false)
        #expect(await connector.stuck.writes.raised == 1)
        await realtime.reconnect()
        #expect(await eventually { await recorder.connects == 2 })
        #expect(await realtime.emit("typing", Typing()))
        await connector.stuck.release.raise()
        #expect(await hanging == false)
        #expect(await connector.well.sent.filter { $0 == Self.frame }.count == 1)
        // The end of the old write frees nothing of the new connection's, and holds nothing either.
        #expect(await realtime.emit("typing", Typing()))
        await realtime.stop()
    }

    @Test func anEventIsToldAsItComesWhileTheQueueWaits() async {
        let (gate, arrived, handled) = (Flag(), Recorder(), Recorder())
        let realtime = RealtimeSocket(
            url: URL(string: "ws://localhost/")!,
            connector: FakeConnector([acceptingSocket(after: [#"42["a",{}]"#, #"42["b",{}]"#])]),
            hooks: .init(
                token: { "t1" }, refreshToken: {}, status: { _ in }, lost: {}, connected: { await gate.untilRaised() },
                event: { await handled.event($0.name) }, arrived: { await arrived.event($0.name) }),
            clock: TestSocketClock.neverSilent)
        await realtime.start()
        #expect(await eventually { await arrived.events == ["a", "b"] })
        #expect(await handled.events == [])
        await gate.raise()
        #expect(await eventually { await handled.events == ["a", "b"] })
        await realtime.stop()
    }
}
