import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let pinsChannel = "0190f5c4-0000-7000-8000-0000000000c1"
private let pinsAuthor = "00000000-0000-4000-8000-000000000002"
private let pinsPath = "/api/channels/\(pinsChannel)/pins"

private func pinsMessageID(_ seq: Int) -> String {
    String(format: "0190f5c4-0000-7000-9000-%012d", seq)
}

private func pinMessageJSON(seq: Int, body: String = "hello", version: Int = 1) -> String {
    #"{"id":"\#(pinsMessageID(seq))","seq":"\#(seq)","channelId":"\#(pinsChannel)","authorId":"\#(pinsAuthor)","clientMsgId":"0190f5c4-0000-7000-8000-\#(String(format: "%012d", seq))","body":"\#(body)","createdAt":"2026-12-10T10:00:00.000Z","version":\#(version),"editedAt":null,"deletedAt":null,"deletedByModerator":false}"#
}

private func pinJSON(seq: Int, body: String = "hello", version: Int = 1) -> String {
    #"{"channelId":"\#(pinsChannel)","messageId":"\#(pinsMessageID(seq))","pinnedById":"00000000-0000-4000-8000-000000000001","pinnedAt":"2026-12-10T10:10:00.000Z","message":\#(pinMessageJSON(seq: seq, body: body, version: version))}"#
}

/// The pin endpoints share one path shape, so this stand-in needs the request method that the
/// generic `ScriptedTransport` does not pass to its handler.
private actor MethodTransport: ClientTransport {
    struct Sent: Sendable {
        let method: String
        let path: String
    }

    typealias Handler = @Sendable (_ method: String, _ path: String) async -> (Int, String)
    private(set) var sent: [Sent] = []
    private let handler: Handler

    init(_ handler: @escaping Handler) { self.handler = handler }

    func count(_ method: String, _ path: String) -> Int {
        sent.filter { $0.method == method && $0.path == path }.count
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let method = request.method.rawValue
        let path = request.path ?? ""
        sent.append(Sent(method: method, path: path))
        let (status, answer) = await handler(method, path)
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(asOfApi(status, answer).utf8)))
    }
}

private actor PinBackend {
    private var seqs: [Int]
    var pinStatus = 200
    var unpinStatus = 204

    init(_ seqs: [Int] = []) { self.seqs = seqs }

    func list() -> String {
        #"{"pins":[\#(seqs.map { pinJSON(seq: $0) }.joined(separator: ","))]}"#
    }

    func pin(_ seq: Int) -> String {
        if !seqs.contains(seq) { seqs.insert(seq, at: 0) }
        return pinJSON(seq: seq)
    }

    func unpin(_ seq: Int) {
        seqs.removeAll { $0 == seq }
    }

    func failWrites() {
        pinStatus = 403
        unpinStatus = 403
    }
}

@MainActor
private func pinsStore(_ transport: MethodTransport) -> ChannelPins {
    ChannelPins(
        client: client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
        channelID: pinsChannel)
}

private func methodServer(_ backend: PinBackend) -> MethodTransport {
    MethodTransport { method, path in
        if method == "GET", path == pinsPath { return (200, await backend.list()) }
        if method == "PUT", path.hasPrefix(pinsPath + "/") {
            let seq = Int(path.suffix(12)) ?? 0
            if await backend.pinStatus != 200 {
                return (await backend.pinStatus, #"{"statusCode":403,"code":"pin.forbidden","message":"Forbidden"}"#)
            }
            return (200, await backend.pin(seq))
        }
        if method == "DELETE", path.hasPrefix(pinsPath + "/") {
            let seq = Int(path.suffix(12)) ?? 0
            if await backend.unpinStatus != 204 {
                return (await backend.unpinStatus, #"{"statusCode":403,"code":"pin.forbidden","message":"Forbidden"}"#)
            }
            await backend.unpin(seq)
            return (204, "")
        }
        return (404, #"{"statusCode":404,"message":"Not found"}"#)
    }
}

@MainActor
private func makePin(seq: Int, body: String = "hello", version: Int = 1) -> ChannelPin {
    ChannelPin(
        channelID: pinsChannel, messageID: pinsMessageID(seq), pinnedByID: "00000000-0000-4000-8000-000000000001",
        pinnedAt: Date(timeIntervalSince1970: 1_700_000_000),
        message: FeedMessage(
            id: pinsMessageID(seq), clientMsgId: pinsMessageID(seq), seq: Int64(seq), authorId: pinsAuthor,
            body: body, createdAt: Date(timeIntervalSince1970: 1_700_000_000), version: version))
}

@MainActor
struct ChannelPinsTests {
    @Test func pinUpdatesTheListFromTheAnswerAndStaysIdempotent() async {
        let backend = PinBackend([3])
        let transport = methodServer(backend)
        let pins = pinsStore(transport)
        await pins.load()
        #expect(pins.pins?.map(\.messageID) == [pinsMessageID(3)])
        let before = await transport.count("GET", pinsPath)

        await pins.pin(messageID: pinsMessageID(5))
        await pins.pin(messageID: pinsMessageID(5))

        #expect(pins.pins?.map(\.messageID) == [pinsMessageID(5), pinsMessageID(3)])
        #expect(pins.pinnedIDs == [pinsMessageID(3), pinsMessageID(5)])
        #expect(await transport.count("PUT", pinsPath + "/" + pinsMessageID(5)) == 2)
        // Every settled write refetches: the patch is instant, the server's list is the truth.
        #expect(await transport.count("GET", pinsPath) == before + 2)
    }

    @Test func pinAndUnpinSurfaceTheApisRefusal() async {
        let backend = PinBackend([3])
        await backend.failWrites()
        let pins = pinsStore(methodServer(backend))
        await pins.load()

        await pins.pin(messageID: pinsMessageID(5))
        #expect(pins.notice == .forbidden)
        pins.notice = nil
        await pins.unpin(messageID: pinsMessageID(3))
        #expect(pins.notice == .forbidden)
        // The channel can still be read.
        #expect(pins.pins?.map(\.messageID) == [pinsMessageID(3)])
    }

    @Test func unpinDropsThePinAndStaysIdempotent() async {
        let backend = PinBackend([5, 3])
        let transport = methodServer(backend)
        let pins = pinsStore(transport)
        await pins.load()
        let before = await transport.count("GET", pinsPath)

        await pins.unpin(messageID: pinsMessageID(5))
        await pins.unpin(messageID: pinsMessageID(5))

        #expect(pins.pins?.map(\.messageID) == [pinsMessageID(3)])
        #expect(await transport.count("DELETE", pinsPath + "/" + pinsMessageID(5)) == 2)
        #expect(await transport.count("GET", pinsPath) == before + 2)
    }

    @Test func withPinDeduplicatesAndKeepsTheNewestFirst() {
        let three = makePin(seq: 3)
        let five = makePin(seq: 5)
        let seven = makePin(seq: 7)
        #expect(ChannelPins.withPin([three, five], seven).map(\.messageID) == [seven, three, five].map(\.messageID))
        #expect(ChannelPins.withPin([three, five], five).map(\.messageID) == [five, three].map(\.messageID))
        // A late event of an earlier pin does not put it on top.
        let old = ChannelPin(
            channelID: pinsChannel, messageID: seven.messageID, pinnedByID: pinsAuthor,
            pinnedAt: seven.pinnedAt.addingTimeInterval(-1), message: seven.message)
        #expect(ChannelPins.withPin([three, five], old).map(\.messageID) == [three, five, seven].map(\.messageID))
    }

    @Test func pinEventsPatchALoadedListAndRefetchIt() async {
        let backend = PinBackend([3])
        let transport = methodServer(backend)
        let pins = pinsStore(transport)
        await pins.load()
        var reads = await transport.count("GET", pinsPath)

        await backend.pin(5)
        pins.applyPinAdded(makePin(seq: 5))
        await pins.idle()
        #expect(pins.pins?.map(\.messageID) == [pinsMessageID(5), pinsMessageID(3)])
        #expect(await transport.count("GET", pinsPath) == reads + 1)

        reads = await transport.count("GET", pinsPath)
        await backend.unpin(5)
        pins.applyPinRemoved(messageID: pinsMessageID(5))
        await pins.idle()
        #expect(pins.pins?.map(\.messageID) == [pinsMessageID(3)])
        #expect(await transport.count("GET", pinsPath) == reads + 1)
    }

    @Test func messageEventsUpdateThePinnedCopyAndDeleteDropsThePin() async {
        let backend = PinBackend([3])
        let transport = methodServer(backend)
        let pins = pinsStore(transport)
        await pins.load()
        let reads = await transport.count("GET", pinsPath)

        pins.applyMessageUpdated(makePin(seq: 3, body: "fixed", version: 2).message)
        #expect(pins.pins?.first?.message.body == "fixed")
        #expect(pins.pins?.first?.message.version == 2)
        pins.applyMessageUpdated(makePin(seq: 3, body: "stale", version: 1).message)
        #expect(pins.pins?.first?.message.body == "fixed")
        // An edit alone needs no refetch.
        #expect(await transport.count("GET", pinsPath) == reads)

        await backend.unpin(3)
        pins.applyMessageDeleted(messageID: pinsMessageID(3))
        await pins.idle()
        #expect(pins.pins == [])
        #expect(await transport.count("GET", pinsPath) == reads + 1)
    }

    @Test func aListAnswerNeverPutsBackACopyOlderThanAnEditAlreadySeen() async {
        // The edit arrives while the first load is still out: there is no list to patch yet.
        let backend = PinBackend([3])
        let pins = pinsStore(methodServer(backend))
        pins.applyMessageUpdated(makePin(seq: 3, body: "fixed", version: 2).message)

        await pins.load()
        #expect(pins.pins?.first?.message.body == "fixed")
        #expect(pins.pins?.first?.message.version == 2)

        // A later answer and a late pin:added carrying version 1 keep the edit too.
        await pins.load()
        pins.applyPinAdded(makePin(seq: 3, body: "hello", version: 1))
        await pins.idle()
        #expect(pins.pins?.map(\.message.body) == ["fixed"])
    }

    @Test func aPinOfAnotherChannelIsIgnored() async {
        let backend = PinBackend([])
        let transport = methodServer(backend)
        let pins = pinsStore(transport)
        await pins.load()
        var foreign = makePin(seq: 9)
        foreign = ChannelPin(
            channelID: "0190f5c4-0000-7000-8000-0000000000c2", messageID: foreign.messageID,
            pinnedByID: foreign.pinnedByID, pinnedAt: foreign.pinnedAt, message: foreign.message)
        let reads = await transport.count("GET", pinsPath)

        pins.applyPinAdded(foreign)
        await pins.idle()

        #expect(pins.pins == [])
        #expect(await transport.count("GET", pinsPath) == reads)
    }
}
