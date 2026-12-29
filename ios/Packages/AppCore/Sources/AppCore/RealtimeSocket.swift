import Foundation

/// One WebSocket, as the realtime client needs it: text frames in and out. A protocol so tests
/// replay recorded frames instead of a server.
public protocol WebSocketConnection: Sendable {
    func send(_ text: String) async throws
    /// The next text frame; throws once the socket is closed or broken.
    func receive() async throws -> String
    /// Closes the socket; a pending `receive` then throws.
    func close() async
}

public protocol WebSocketConnector: Sendable {
    func connect(to url: URL) async throws -> any WebSocketConnection
}

/// `URLSessionWebSocketTask` behind the protocol.
public struct URLSessionWebSocketConnector: WebSocketConnector {
    private let session: URLSession

    public init(session: URLSession = .shared) {
        self.session = session
    }

    public func connect(to url: URL) async throws -> any WebSocketConnection {
        let task = session.webSocketTask(with: url)
        task.resume()
        return URLSessionWebSocketConnection(task: task)
    }
}

private final class URLSessionWebSocketConnection: WebSocketConnection, @unchecked Sendable {
    // URLSessionTask is thread-safe; the class only forwards to it.
    private let task: URLSessionWebSocketTask

    init(task: URLSessionWebSocketTask) {
        self.task = task
    }

    func send(_ text: String) async throws {
        try await task.send(.string(text))
    }

    func receive() async throws -> String {
        while true {
            switch try await task.receive() {
            case .string(let text): return text
            case .data: continue  // binary packets: not used by the api
            @unknown default: continue
            }
        }
    }

    func close() async {
        task.cancel(with: .normalClosure, reason: nil)
    }
}

/// A Socket.IO client for the api's realtime channel (UL-506, packages/contracts/src/realtime.ts),
/// written for this app instead of a third-party package: WebSocket transport only, the default
/// namespace. The server sends the events; the app has one of its own, `typing` (`emit`).
///
/// - Handshake: Engine.IO `open` (ping interval and timeout), then CONNECT with `{"token": …}`.
///   The server answers CONNECT (rooms joined) or CONNECT_ERROR with a code.
/// - Liveness: the server pings every `pingInterval`; the client answers `pong`. Nothing heard for
///   `pingInterval + pingTimeout` means the connection is dead (a frozen network, a sleeping
///   radio): it is closed and opened again.
/// - Reconnection: exponential backoff with jitter (0.5 s doubling to 30 s, ±50 %). A refused
///   token is refreshed once, then retried at once; an unconfirmed email stops the attempts.
/// - Delivery is at most once (Socket.IO keeps nothing for an absent client), so every connect is
///   reported through `onConnected` and the owner catches up over REST.
public actor RealtimeSocket {
    public enum Status: Equatable, Sendable {
        /// The first connection is being opened.
        case connecting
        case connected
        /// The connection was lost a moment ago and is being opened again.
        case reconnecting
        /// An attempt failed; attempts continue in the background.
        case offline
        /// The server refused this account (email not confirmed): no more attempts.
        case refused
        case stopped
    }

    public struct Hooks: Sendable {
        public var token: @Sendable () async -> String?
        /// Asked once after `auth.unauthorized`, before the next attempt.
        public var refreshToken: @Sendable () async -> Void
        public var status: @Sendable (Status) async -> Void
        /// A connection ended: before the pause, while `status` changes only after it.
        public var lost: @Sendable () async -> Void
        /// After every CONNECT: the moment to catch up on what was missed.
        public var connected: @Sendable () async -> Void
        public var event: @Sendable (SocketEvent) async -> Void
        /// The same event the moment it comes, before those in the queue of `event`. Short work only: the
        /// connection waits for it.
        public var arrived: @Sendable (SocketEvent) async -> Void

        public init(
            token: @escaping @Sendable () async -> String?,
            refreshToken: @escaping @Sendable () async -> Void,
            status: @escaping @Sendable (Status) async -> Void,
            lost: @escaping @Sendable () async -> Void = {},
            connected: @escaping @Sendable () async -> Void,
            event: @escaping @Sendable (SocketEvent) async -> Void,
            arrived: @escaping @Sendable (SocketEvent) async -> Void = { _ in }
        ) {
            self.token = token
            self.refreshToken = refreshToken
            self.status = status
            self.lost = lost
            self.connected = connected
            self.event = event
            self.arrived = arrived
        }
    }

    public struct Timing: Sendable {
        /// Waits [seconds] between attempts.
        public var sleep: @Sendable (_ seconds: Double) async throws -> Void
        /// Returns after [seconds] of silence: the liveness and handshake deadlines.
        public var deadline: @Sendable (_ seconds: Double) async throws -> Void
        /// A number in 0..<1 for the jitter.
        public var random: @Sendable () -> Double

        public init(
            sleep: @escaping @Sendable (Double) async throws -> Void,
            deadline: @escaping @Sendable (Double) async throws -> Void,
            random: @escaping @Sendable () -> Double
        ) {
            self.sleep = sleep
            self.deadline = deadline
            self.random = random
        }

        public static let live = Timing(
            sleep: { try await Task.sleep(for: .seconds($0)) },
            deadline: { try await Task.sleep(for: .seconds($0)) },
            random: { Double.random(in: 0..<1) })
    }

    /// The handshake must complete within this many seconds.
    static let handshakeTimeout = 20.0
    static let backoffBase = 0.5
    static let backoffCap = 30.0

    /// The delay before attempt number [attempt] (1 for the first retry), with ±50 % jitter.
    public static func backoff(attempt: Int, random: Double) -> Double {
        let exponent = min(max(attempt - 1, 0), 16)
        let base = min(backoffCap, backoffBase * pow(2, Double(exponent)))
        return base * (0.5 + random)
    }

    /// `ws(s)://<api host>/socket.io/?EIO=4&transport=websocket` (SOCKET_PATH).
    public static func url(apiBaseURL: URL) -> URL? {
        guard var components = URLComponents(url: apiBaseURL, resolvingAgainstBaseURL: false) else { return nil }
        switch components.scheme?.lowercased() {
        case "https": components.scheme = "wss"
        case "http": components.scheme = "ws"
        default: return nil
        }
        components.path = "/socket.io/"
        components.queryItems = [URLQueryItem(name: "EIO", value: "4"), URLQueryItem(name: "transport", value: "websocket")]
        components.fragment = nil
        return components.url
    }

    private let url: URL
    private let connector: any WebSocketConnector
    private let hooks: Hooks
    private let timing: Timing

    private var loop: Task<Void, Never>?
    /// Applies connects and events in order, apart from the read loop: a long catch-up must not
    /// stop the pongs and the liveness deadline.
    private var consumer: Task<Void, Never>?
    private var deliveries: AsyncStream<Delivery>.Continuation?
    /// Bumped on every start and stop: a loop from before only cleans up after itself.
    private var generation = 0
    private var current: (any WebSocketConnection)? {
        didSet { emission = nil }
    }
    /// The emit that is out on `current`, by its number.
    private var emission: Int?
    private var emissions = 0
    private var everConnected = false
    public private(set) var status: Status = .stopped

    public init(url: URL, connector: any WebSocketConnector, hooks: Hooks, timing: Timing = .live) {
        self.url = url
        self.connector = connector
        self.hooks = hooks
        self.timing = timing
    }

    /// Starts connecting; does nothing while running.
    public func start() {
        guard loop == nil else { return }
        // A loop that ended by itself (refused) leaves its consumer behind.
        deliveries?.finish()
        consumer?.cancel()
        generation += 1
        let started = generation
        loop = Task { await self.run(started) }
    }

    /// Closes the socket and stops all attempts (sign-out, the app in the background).
    public func stop() async {
        await halt()
        await publish(.stopped, generation)
    }

    /// Drops the current socket and connects again at once, without backoff: back from the
    /// background, or the network changed under a socket that may be dead.
    public func reconnect() async {
        let mine = await halt()
        // A `stop` or another `reconnect` ran while the old socket was closing: it decides.
        guard mine == generation else { return }
        start()
    }

    /// Sends an event on the connection of now, without an ack. False: it was not sent. It is never kept for later
    /// or for another connection, and while one is out another is not sent, so nothing piles up on a connection that
    /// is dying. [isWanted] is asked last.
    public func emit(
        _ name: String, _ argument: some Encodable & Sendable, if isWanted: @Sendable () async -> Bool = { true }
    ) async -> Bool {
        guard status == .connected, let connection = current, emission == nil,
            let payload = SocketEvent.payload(name, argument)
        else { return false }
        emissions += 1
        let mine = emissions
        emission = mine
        defer { if emission == mine { emission = nil } }
        // The connection may end during the question.
        guard await isWanted(), emission == mine else { return false }
        let packet = SocketIOPacket.event(namespace: "/", id: nil, payload: payload)
        return (try? await connection.send(EngineIOPacket.message(packet.encoded).encoded)) != nil
    }

    private enum Delivery: Sendable {
        case connected
        case event(SocketEvent)
    }

    /// Returns the generation it moved to.
    @discardableResult
    private func halt() async -> Int {
        generation += 1
        let mine = generation
        loop?.cancel()
        loop = nil
        deliveries?.finish()
        deliveries = nil
        consumer?.cancel()
        consumer = nil
        if let connection = current {
            current = nil
            await connection.close()
        }
        return mine
    }

    private enum End: Equatable {
        /// The socket closed or broke, or the server ended the session.
        case lost
        case refused(SocketRefusal)
    }

    private func run(_ started: Int) async {
        let (stream, continuation) = AsyncStream<Delivery>.makeStream()
        deliveries = continuation
        let hooks = hooks
        consumer = Task {
            for await delivery in stream {
                switch delivery {
                case .connected: await hooks.connected()
                case .event(let event): await hooks.event(event)
                }
            }
        }
        /// Attempts since the last connection that lived to its first ping.
        var failures = 0
        var refreshed = false
        var lostAfterConnect = false
        while !Task.isCancelled, started == generation {
            let next: Status =
                lostAfterConnect ? .reconnecting : failures > 0 ? .offline : everConnected ? .reconnecting : .connecting
            await publish(next, started)
            var connectedNow = false
            var healthy = false
            let end: End
            do {
                let connection = try await connector.connect(to: url)
                guard started == generation else {
                    await connection.close()
                    return
                }
                current = connection
                end = await session(connection, started, onConnect: { connectedNow = true }, onPing: { healthy = true })
                if started == generation {
                    current = nil
                    await hooks.lost()
                }
                await connection.close()
            } catch {
                end = .lost
            }
            guard !Task.isCancelled, started == generation else { return }
            lostAfterConnect = connectedNow
            // Only a connection that lived to its first ping resets the backoff: one dropped right
            // after CONNECT (a proxy killing WebSockets, a revoked session) keeps backing off.
            if healthy {
                failures = 0
                refreshed = false
            }
            switch end {
            case .refused(.unauthorized):
                // The access token expired or was revoked: refresh it before every retry, the
                // first one at once.
                await hooks.refreshToken()
                guard started == generation else { return }
                if !refreshed {
                    refreshed = true
                    continue
                }
                failures += 1
            case .refused(.emailNotVerified):
                loop = nil
                await publish(.refused, started)
                return
            default:
                if !healthy { failures += 1 }
            }
            do {
                try await timing.sleep(Self.backoff(attempt: max(failures, 1), random: timing.random()))
            } catch {
                return
            }
        }
    }

    /// One connection, from the Engine.IO handshake until it ends.
    private func session(
        _ connection: any WebSocketConnection, _ started: Int, onConnect: () -> Void, onPing: () -> Void
    ) async -> End {
        do {
            guard case .open(let handshake)? = EngineIOPacket(try await receive(connection, within: Self.handshakeTimeout))
            else { return .lost }
            guard let token = await hooks.token() else { return .refused(.unauthorized) }
            try await connection.send(EngineIOPacket.message(SocketIOPacket.connect(namespace: "/", payload: Self.auth(token)).encoded).encoded)
            let silence = Double(handshake.pingInterval + handshake.pingTimeout) / 1000
            while true {
                let frame = try await receive(connection, within: silence)
                guard started == generation else { return .lost }
                switch EngineIOPacket(frame) {
                case .ping?:
                    onPing()
                    try await connection.send(EngineIOPacket.pong.encoded)
                case .close?:
                    return .lost
                case .message(let text)?:
                    switch SocketIOPacket(text) {
                    case .connect(namespace: "/", _)?:
                        everConnected = true
                        onConnect()
                        await publish(.connected, started)
                        // A reconnect during the publish has its own stream: this CONNECT is stale.
                        guard started == generation else { return .lost }
                        deliveries?.yield(.connected)
                    case .connectError(namespace: "/", let payload)?:
                        return .refused(SocketRefusal(payload: payload))
                    case .disconnect(namespace: "/")?:
                        return .lost
                    case .event(namespace: "/", let id, let payload)?:
                        if let event = SocketEvent(payload: payload) {
                            deliveries?.yield(.event(event))
                            await hooks.arrived(event)
                        }
                        if let id {
                            try await connection.send(
                                EngineIOPacket.message(SocketIOPacket.ack(namespace: "/", id: id, payload: "[]").encoded).encoded)
                        }
                    default:
                        continue
                    }
                default:
                    continue
                }
            }
        } catch {
            return .lost
        }
    }

    private struct Silence: Error {}

    /// The next frame, or `Silence` after [seconds] without one (the socket is then closed, which
    /// also ends the pending receive).
    private func receive(_ connection: any WebSocketConnection, within seconds: Double) async throws -> String {
        let deadline = timing.deadline
        return try await withThrowingTaskGroup(of: String?.self) { group in
            group.addTask { try await connection.receive() }
            group.addTask {
                try await deadline(seconds)
                return nil
            }
            defer { group.cancelAll() }
            guard let first = try await group.next(), let frame = first else {
                await connection.close()
                throw Silence()
            }
            return frame
        }
    }

    private static func auth(_ token: String) -> String {
        struct Auth: Encodable { let token: String }
        let data = (try? JSONEncoder().encode(Auth(token: token))) ?? Data("{}".utf8)
        return String(decoding: data, as: UTF8.self)
    }

    private func publish(_ status: Status, _ started: Int) async {
        guard started == generation || status == .stopped, self.status != status else { return }
        self.status = status
        await hooks.status(status)
    }
}
