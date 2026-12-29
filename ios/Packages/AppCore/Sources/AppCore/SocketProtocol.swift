import Foundation

/// The two wire layers of a Socket.IO connection over a WebSocket (UL-506), text frames only:
/// Engine.IO v4 (https://socket.io/docs/v4/engine-io-protocol/) carries Socket.IO v5 packets
/// (https://socket.io/docs/v4/socket-io-protocol/). Binary packets are not used by the api.
public enum EngineIOPacket: Equatable, Sendable {
    case open(EngineIOHandshake)
    case close
    case ping
    case pong
    case message(String)
    case upgrade
    case noop

    /// Nil for a frame this client does not understand.
    public init?(_ text: String) {
        guard let type = text.first else { return nil }
        let rest = String(text.dropFirst())
        switch type {
        case "0":
            guard let handshake = try? JSONDecoder().decode(EngineIOHandshake.self, from: Data(rest.utf8))
            else { return nil }
            self = .open(handshake)
        case "1": self = .close
        case "2": self = .ping
        case "3": self = .pong
        case "4": self = .message(rest)
        case "5": self = .upgrade
        case "6": self = .noop
        default: return nil
        }
    }

    public var encoded: String {
        switch self {
        case .open: return "0"
        case .close: return "1"
        case .ping: return "2"
        case .pong: return "3"
        case .message(let text): return "4" + text
        case .upgrade: return "5"
        case .noop: return "6"
        }
    }
}

/// The open packet's data. Intervals are in milliseconds.
public struct EngineIOHandshake: Decodable, Equatable, Sendable {
    public let sid: String
    public let pingInterval: Int
    public let pingTimeout: Int
    public let maxPayload: Int?

    public init(sid: String, pingInterval: Int, pingTimeout: Int, maxPayload: Int? = nil) {
        self.sid = sid
        self.pingInterval = pingInterval
        self.pingTimeout = pingTimeout
        self.maxPayload = maxPayload
    }
}

/// A Socket.IO packet: `<type>[/<namespace>,][<ack id>][<JSON>]`. The payload stays raw JSON text.
public enum SocketIOPacket: Equatable, Sendable {
    case connect(namespace: String, payload: String?)
    case disconnect(namespace: String)
    case event(namespace: String, id: Int?, payload: String)
    case ack(namespace: String, id: Int, payload: String)
    case connectError(namespace: String, payload: String)

    public init?(_ text: String) {
        guard let type = text.first?.wholeNumberValue else { return nil }
        var rest = Substring(text.dropFirst())
        var namespace = "/"
        if rest.first == "/" {
            if let comma = rest.firstIndex(of: ",") {
                namespace = String(rest[..<comma])
                rest = rest[rest.index(after: comma)...]
            } else {
                // `1/chat` (no payload) is allowed without a comma.
                namespace = String(rest)
                rest = ""
            }
        }
        let digits = rest.prefix { $0.isASCII && $0.isNumber }
        let id = digits.isEmpty ? nil : Int(digits)
        rest = rest.dropFirst(digits.count)
        guard let packet = Self.make(type: type, namespace: namespace, id: id, payload: String(rest)) else { return nil }
        self = packet
    }

    private static func make(type: Int, namespace: String, id: Int?, payload: String) -> SocketIOPacket? {
        switch type {
        case 0: return .connect(namespace: namespace, payload: payload.isEmpty ? nil : payload)
        case 1: return .disconnect(namespace: namespace)
        case 2: return payload.isEmpty ? nil : .event(namespace: namespace, id: id, payload: payload)
        case 3: return id.map { .ack(namespace: namespace, id: $0, payload: payload) }
        case 4: return .connectError(namespace: namespace, payload: payload)
        default: return nil  // 5 and 6: binary event and ack
        }
    }

    public var encoded: String {
        func prefix(_ type: Int, _ namespace: String) -> String {
            namespace == "/" ? String(type) : "\(type)\(namespace),"
        }
        switch self {
        case .connect(let namespace, let payload): return prefix(0, namespace) + (payload ?? "")
        case .disconnect(let namespace): return prefix(1, namespace)
        case .event(let namespace, let id, let payload): return prefix(2, namespace) + (id.map(String.init) ?? "") + payload
        case .ack(let namespace, let id, let payload): return prefix(3, namespace) + String(id) + payload
        case .connectError(let namespace, let payload): return prefix(4, namespace) + payload
        }
    }
}

/// A server event: its name and the whole `["name", payload]` array, decoded on demand.
public struct SocketEvent: Sendable {
    public let name: String
    let json: Data

    /// Nil when the payload is not a JSON array starting with a string.
    public init?(payload: String) {
        let data = Data(payload.utf8)
        guard let name = try? JSONDecoder().decode(NameOnly.self, from: data).name else { return nil }
        self.name = name
        json = data
    }

    /// `["name", argument]`, for an event that the app sends.
    static func payload(_ name: String, _ argument: some Encodable) -> String? {
        (try? JSONEncoder().encode(Outgoing(name: name, argument: argument))).map { String(decoding: $0, as: UTF8.self) }
    }

    /// The first argument after the name.
    public func argument<T: Decodable>(_ type: T.Type, decoder: JSONDecoder = JSONDecoder()) throws -> T {
        try decoder.decode(Envelope<T>.self, from: json).argument
    }

    private struct Outgoing<Argument: Encodable>: Encodable {
        let name: String
        let argument: Argument

        func encode(to encoder: any Encoder) throws {
            var container = encoder.unkeyedContainer()
            try container.encode(name)
            try container.encode(argument)
        }
    }

    private struct NameOnly: Decodable {
        let name: String
        init(from decoder: any Decoder) throws {
            var container = try decoder.unkeyedContainer()
            name = try container.decode(String.self)
        }
    }

    private struct Envelope<T: Decodable>: Decodable {
        let argument: T
        init(from decoder: any Decoder) throws {
            var container = try decoder.unkeyedContainer()
            _ = try container.decode(String.self)
            argument = try container.decode(T.self)
        }
    }
}

/// Why the server refused the Socket.IO CONNECT (`SOCKET_CONNECT_ERROR_CODES` in
/// packages/contracts/src/realtime.ts).
public enum SocketRefusal: Equatable, Sendable {
    case unauthorized
    case emailNotVerified
    case unavailable

    /// From a CONNECT_ERROR payload, `{"message": …, "data": {"code": …}}`.
    init(payload: String) {
        struct Body: Decodable {
            struct Inner: Decodable { let code: String? }
            let data: Inner?
        }
        switch (try? JSONDecoder().decode(Body.self, from: Data(payload.utf8)))?.data?.code {
        case "auth.unauthorized": self = .unauthorized
        case "auth.email_not_verified": self = .emailNotVerified
        default: self = .unavailable
        }
    }
}
