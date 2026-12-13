import Foundation
import Testing

@testable import AppCore

struct SocketProtocolTests {
    @Test func engineIOFrames() {
        #expect(
            EngineIOPacket(#"0{"sid":"s1","upgrades":[],"pingInterval":25000,"pingTimeout":20000,"maxPayload":1000000}"#)
                == .open(EngineIOHandshake(sid: "s1", pingInterval: 25000, pingTimeout: 20000, maxPayload: 1_000_000)))
        #expect(EngineIOPacket("2") == .ping)
        #expect(EngineIOPacket.pong.encoded == "3")
        #expect(EngineIOPacket("1") == .close)
        #expect(EngineIOPacket(#"42["a"]"#) == .message(#"2["a"]"#))
        #expect(EngineIOPacket("0not json") == nil)
        #expect(EngineIOPacket("") == nil)
        #expect(EngineIOPacket("9") == nil)
    }

    @Test func socketIOPackets() {
        #expect(SocketIOPacket("0") == .connect(namespace: "/", payload: nil))
        #expect(SocketIOPacket(#"0{"sid":"x"}"#) == .connect(namespace: "/", payload: #"{"sid":"x"}"#))
        #expect(SocketIOPacket("1") == .disconnect(namespace: "/"))
        #expect(SocketIOPacket(#"2["message:new",{"a":1}]"#) == .event(namespace: "/", id: nil, payload: #"["message:new",{"a":1}]"#))
        #expect(SocketIOPacket(#"212["ping",{}]"#) == .event(namespace: "/", id: 12, payload: #"["ping",{}]"#))
        #expect(SocketIOPacket(#"2/admin,["x"]"#) == .event(namespace: "/admin", id: nil, payload: #"["x"]"#))
        #expect(SocketIOPacket("1/admin") == .disconnect(namespace: "/admin"))
        #expect(SocketIOPacket(#"35[]"#) == .ack(namespace: "/", id: 5, payload: "[]"))
        #expect(SocketIOPacket("3[]") == nil)  // an ack needs its id
        #expect(SocketIOPacket("2") == nil)  // an event needs its array
        #expect(SocketIOPacket(#"51-["x",{"_placeholder":true,"num":0}]"#) == nil)  // binary
        #expect(SocketIOPacket.connect(namespace: "/", payload: #"{"token":"t"}"#).encoded == #"0{"token":"t"}"#)
        #expect(SocketIOPacket.ack(namespace: "/", id: 7, payload: "[]").encoded == "37[]")
        #expect(SocketIOPacket.event(namespace: "/admin", id: nil, payload: "[]").encoded == "2/admin,[]")
    }

    @Test func connectErrorsByCode() {
        #expect(SocketRefusal(payload: #"{"message":"x","data":{"code":"auth.unauthorized"}}"#) == .unauthorized)
        #expect(SocketRefusal(payload: #"{"message":"x","data":{"code":"auth.email_not_verified"}}"#) == .emailNotVerified)
        #expect(SocketRefusal(payload: #"{"message":"x","data":{"code":"service.unavailable"}}"#) == .unavailable)
        #expect(SocketRefusal(payload: #"{"message":"Invalid namespace"}"#) == .unavailable)
    }

    @Test func eventsDecodeTheirArgument() throws {
        struct Payload: Decodable, Equatable { let channelIds: [String] }
        let event = try #require(SocketEvent(payload: #"["channel:removed",{"channelIds":["c1"]}]"#))
        #expect(event.name == "channel:removed")
        #expect(try event.argument(Payload.self) == Payload(channelIds: ["c1"]))
        #expect(SocketEvent(payload: #"[1,2]"#) == nil)
        #expect(SocketEvent(payload: #"{}"#) == nil)
    }

    @Test func backoffDoublesToACapWithJitter() {
        #expect(RealtimeSocket.backoff(attempt: 1, random: 0.5) == 0.5)
        #expect(RealtimeSocket.backoff(attempt: 2, random: 0.5) == 1.0)
        #expect(RealtimeSocket.backoff(attempt: 4, random: 0.5) == 4.0)
        #expect(RealtimeSocket.backoff(attempt: 40, random: 0.5) == 30.0)
        #expect(RealtimeSocket.backoff(attempt: 3, random: 0) == 1.0)
        #expect(RealtimeSocket.backoff(attempt: 3, random: 0.999) > 2.99)
    }

    @Test func theSocketAddressFollowsTheApi() {
        #expect(
            RealtimeSocket.url(apiBaseURL: URL(string: "http://localhost:3001")!)?.absoluteString
                == "ws://localhost:3001/socket.io/?EIO=4&transport=websocket")
        #expect(
            RealtimeSocket.url(apiBaseURL: URL(string: "https://app.example.com/")!)?.absoluteString
                == "wss://app.example.com/socket.io/?EIO=4&transport=websocket")
        #expect(RealtimeSocket.url(apiBaseURL: URL(string: "ftp://x")!) == nil)
    }
}
