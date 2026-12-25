import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

let savedChannel = "0190f5c4-0000-7000-8000-0000000000d1"
let otherChannel = "0190f5c4-0000-7000-8000-0000000000d2"
let savedAuthor = "00000000-0000-4000-8000-000000000002"
let savedSlug = "acme"
private let idsPath = "/api/channels/\(savedChannel)/saved-messages"
private let listPath = "/api/workspaces/\(savedSlug)/saved-messages"
private let membersPath = "/api/workspaces/\(savedSlug)/members"

func savedMessageID(_ n: Int) -> String {
    String(format: "0190f5c4-0000-7000-9000-%012d", n)
}

func savePath(_ n: Int, channel: String = savedChannel) -> String {
    "/api/channels/\(channel)/messages/\(savedMessageID(n))/saved"
}

func itemJSON(
    _ n: Int, channel: String = savedChannel, type: String = "PUBLIC", name: String? = "general",
    body: String? = nil, edited: Bool = false, deleted: Bool = false, version: Int = 1
) -> String {
    let channelName = name.map { #""\#($0)""# } ?? "null"
    let text = body ?? (deleted ? "" : "note \(n)")
    let editedAt = edited ? #""2026-12-10T10:04:00.000Z""# : "null"
    let deletedAt = deleted ? #""2026-12-10T10:05:00.000Z""# : "null"
    return #"{"savedAt":"2026-12-10T10:10:00.000Z","channel":{"id":"\#(channel)","type":"\#(type)","name":\#(channelName),"projectKey":null},"message":{"id":"\#(savedMessageID(n))","seq":"\#(n)","channelId":"\#(channel)","authorId":"\#(savedAuthor)","clientMsgId":"0190f5c4-0000-7000-8000-\#(String(format: "%012d", n))","body":"\#(text)","createdAt":"2026-12-10T10:00:00.000Z","version":\#(version),"editedAt":\#(editedAt),"deletedAt":\#(deletedAt),"deletedByModerator":false}}"#
}

/// The save endpoints share one path, so this stand-in hands the method to its handler.
actor SavedTransport: ClientTransport {
    typealias Handler = @Sendable (_ method: String, _ path: String) async -> (Int, String)
    private(set) var sent: [String] = []
    private let handler: Handler

    init(_ handler: @escaping Handler) { self.handler = handler }

    func count(_ method: String, _ path: String) -> Int {
        sent.filter { $0 == "\(method) \(path)" }.count
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let method = request.method.rawValue
        let path = String((request.path ?? "").prefix { $0 != "?" })
        sent.append("\(method) \(path)")
        let (status, answer) = await handler(method, request.path ?? "")
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(answer.utf8)))
    }
}

/// The server's saved set for one channel; writes can be told to fail or to wait for a release.
actor SavedBackend {
    private(set) var ids: [Int]
    var failWrites = false
    var failReads = false
    private var held: CheckedContinuation<Void, Never>?
    private var holdNextPut = false
    private var holdNextWrite = false
    private(set) var order: [String] = []

    init(_ ids: [Int] = []) { self.ids = ids }

    func list() -> String {
        #"{"messageIds":[\#(ids.map { #""\#(savedMessageID($0))""# }.joined(separator: ","))]}"#
    }

    func setFailing(_ failing: Bool = true) { failWrites = failing }
    func setFailingReads() { failReads = true }
    func holdPut() { holdNextPut = true }
    func holdWrite() { holdNextWrite = true }

    func release() {
        held?.resume()
        held = nil
    }

    var isHolding: Bool { held != nil }

    func write(_ method: String, _ n: Int) async -> Int {
        if holdNextWrite || (method == "PUT" && holdNextPut) {
            holdNextWrite = false
            holdNextPut = false
            await withCheckedContinuation { held = $0 }
        }
        order.append("\(method) \(n)")
        if failWrites { return 503 }
        if method == "PUT" {
            if !ids.contains(n) { ids.append(n) }
        } else {
            ids.removeAll { $0 == n }
        }
        return 204
    }
}

func savedServer(_ backend: SavedBackend) -> SavedTransport {
    SavedTransport { method, path in
        if method == "GET", path == idsPath {
            if await backend.failReads { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
            return (200, await backend.list())
        }
        if path.hasSuffix("/saved"), method == "PUT" || method == "DELETE" {
            let n = Int(path.dropLast("/saved".count).suffix(12)) ?? 0
            let status = await backend.write(method, n)
            return status == 204 ? (204, "") : (status, #"{"statusCode":503,"message":"Unavailable"}"#)
        }
        return (404, #"{"statusCode":404,"message":"Not found"}"#)
    }
}

func testClient(_ transport: SavedTransport) -> Client {
    client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
}


struct SavedWaitTimedOut: Error {}

/// Waits for [condition], but never forever. A timeout throws, so the test ends there and does
/// not go on to await a task that may never finish.
///
/// Time alone says nothing here: every test shares the main actor, and on a busy CI machine one turn of
/// it takes over a second, so ten seconds can be six turns. What is awaited needs its turns too, so
/// it is given up only once both have passed: the time, and turns enough for any of these waits.
@MainActor
func savedEventually(
    _ condition: @MainActor () async -> Bool, sourceLocation: SourceLocation = #_sourceLocation
) async throws {
    let deadline = ContinuousClock.now + .seconds(10)
    var turns = 0
    while turns < 50 || ContinuousClock.now < deadline {
        if await condition() { return }
        turns += 1
        await Task.yield()
    }
    Issue.record("The awaited state was not reached", sourceLocation: sourceLocation)
    throw SavedWaitTimedOut()
}

/// Waits for a queued write by yielding, never by the clock, and never forever. Use it with
/// `#require`, so that a regression ends the test instead of hanging it.
@MainActor
func queuedWritesEventually(_ saved: ChannelSavedMessages, equals count: Int) async -> Bool {
    for _ in 0..<1_000 {
        if saved.queuedWrites == count { return true }
        await Task.yield()
    }
    return false
}

@MainActor
func rowsEventually(_ list: SavedMessagesList, _ ids: [String]) async -> Bool {
    for _ in 0..<1_000 {
        if list.items?.map(\.id) == ids { return true }
        await Task.yield()
    }
    return false
}

/// The per-channel stores behind a list on its own, kept for its life as the directory keeps them.
@MainActor
private final class SavedListStores {
    private let client: Client
    private var stores: [String: ChannelSavedMessages] = [:]

    init(client: Client) { self.client = client }

    func store(for channelID: String) -> ChannelSavedMessages {
        let id = channelID.lowercased()
        if let store = stores[id] { return store }
        let store = ChannelSavedMessages(client: client, channelID: id)
        stores[id] = store
        return store
    }
}

@MainActor
func standAloneList(_ client: Client) -> SavedMessagesList {
    let stores = SavedListStores(client: client)
    return SavedMessagesList(
        client: client, workspaceSlug: savedSlug,
        channelSaves: { stores.store(for: $0) })
}

@MainActor
struct ChannelSavedMessagesTests {
    @Test func saveAndRemoveFlipTheMarkAndRefetch() async throws {
        let backend = SavedBackend([3])
        let transport = savedServer(backend)
        let saved = ChannelSavedMessages(client: testClient(transport), channelID: savedChannel)
        #expect(!saved.isSaved(savedMessageID(3)))
        await saved.load()
        #expect(saved.ids == [savedMessageID(3)])

        try await saved.setSaved(true, messageID: savedMessageID(5))
        try await saved.setSaved(true, messageID: savedMessageID(5))
        #expect(saved.ids == [savedMessageID(3), savedMessageID(5)])
        #expect(await transport.count("PUT", savePath(5)) == 2)

        try await saved.setSaved(false, messageID: savedMessageID(3))
        #expect(saved.ids == [savedMessageID(5)])
        #expect(await transport.count("DELETE", savePath(3)) == 1)
        // The first load and one after each settled write.
        #expect(await transport.count("GET", idsPath) == 4)
    }

    @Test func aFailedWriteRestoresThatMessageAndThrows() async {
        let backend = SavedBackend([3])
        let saved = ChannelSavedMessages(client: testClient(savedServer(backend)), channelID: savedChannel)
        await saved.load()
        await backend.setFailing()

        await #expect(throws: (any Error).self) { try await saved.setSaved(true, messageID: savedMessageID(5)) }
        await #expect(throws: (any Error).self) { try await saved.setSaved(false, messageID: savedMessageID(3)) }
        #expect(saved.ids == [savedMessageID(3)])
    }

    @Test func failedWritesFallBackToWhatTheServerConfirmedEvenIfTheRefetchFails() async throws {
        let backend = SavedBackend()
        let saved = ChannelSavedMessages(client: testClient(savedServer(backend)), channelID: savedChannel)
        await saved.load()
        await backend.setFailing()
        await backend.setFailingReads()
        await backend.holdPut()

        let save = Task { try await saved.setSaved(true, messageID: savedMessageID(7)) }
        try await savedEventually { await backend.isHolding }
        let remove = Task { try await saved.setSaved(false, messageID: savedMessageID(7)) }
        // The queued write has reached its wait for the earlier one.
        try #require(await queuedWritesEventually(saved, equals: 1))
        await backend.release()
        _ = await save.result
        _ = await remove.result
        // Neither write reached the server: the message is not saved, whatever was tapped last.
        #expect(saved.ids == [])
    }

    @Test func aRemoveTappedWhileTheSaveIsOutReachesTheServerAfterIt() async throws {
        let backend = SavedBackend()
        let saved = ChannelSavedMessages(client: testClient(savedServer(backend)), channelID: savedChannel)
        await saved.load()
        await backend.holdPut()

        let save = Task { try await saved.setSaved(true, messageID: savedMessageID(7)) }
        try await savedEventually { await backend.isHolding }
        #expect(saved.isSaved(savedMessageID(7)))
        let remove = Task { try await saved.setSaved(false, messageID: savedMessageID(7)) }
        // The removal flips the mark at once but waits for the save on the wire.
        // The queued write has reached its wait for the earlier one.
        try #require(await queuedWritesEventually(saved, equals: 1))
        #expect(!saved.isSaved(savedMessageID(7)))
        #expect(await backend.order.isEmpty)

        await backend.release()
        try await save.value
        try await remove.value
        #expect(await backend.order == ["PUT 7", "DELETE 7"])
        #expect(saved.ids == [])
    }

    @Test func aWriteStillQueuedWhenTheStoreRetiresIsNeverSent() async throws {
        // Sign-out while a save is out and a removal waits behind it: the removal must not go out
        // later, when the shared client may already sign requests as another account.
        let backend = SavedBackend()
        let transport = savedServer(backend)
        let saved = ChannelSavedMessages(client: testClient(transport), channelID: savedChannel)
        await saved.load()
        await backend.holdPut()

        let save = Task { try await saved.setSaved(true, messageID: savedMessageID(7)) }
        try await savedEventually { await backend.isHolding }
        let remove = Task { try await saved.setSaved(false, messageID: savedMessageID(7)) }
        // The queued write has reached its wait for the earlier one.
        try #require(await queuedWritesEventually(saved, equals: 1))
        saved.retire()
        await backend.release()

        _ = await save.result
        await #expect(throws: (any Error).self) { try await remove.value }
        #expect(await backend.order == ["PUT 7"])
        #expect(await transport.count("DELETE", savePath(7)) == 0)

        // A retired store sends nothing at all.
        await #expect(throws: (any Error).self) { try await saved.setSaved(true, messageID: savedMessageID(8)) }
        #expect(await transport.count("PUT", savePath(8)) == 0)
    }

        @Test func applyRemovedDropsTheMarkOfALoadedSet() async {
        let backend = SavedBackend([3, 5])
        let saved = ChannelSavedMessages(client: testClient(savedServer(backend)), channelID: savedChannel)
        // Nothing loaded: only that message is known, the refetch brings the server's set.
        let first = saved.applyRemoved(messageID: savedMessageID(3))
        #expect(saved.ids == [])
        await first.value
        #expect(saved.ids == [savedMessageID(3), savedMessageID(5)])

        _ = await backend.write("DELETE", 3)
        let second = saved.applyRemoved(messageID: savedMessageID(3))
        #expect(saved.ids == [savedMessageID(5)])
        await second.value
        #expect(saved.ids == [savedMessageID(5)])
    }
}

@MainActor
struct SavedMessagesListTests {
    private static func listServer(
        pages: [String?: String], removeStatus: Int = 204, removed: SavedBackend? = nil
    ) -> SavedTransport {
        SavedTransport { method, path in
            if method == "GET", path == membersPath {
                return (200, #"[{"userId":"\#(savedAuthor)","name":"Ada","role":"MEMBER"}]"#)
            }
            if method == "GET", path.hasPrefix(listPath) {
                let cursor = path.components(separatedBy: "cursor=").dropFirst().first?.removingPercentEncoding
                return (200, pages[cursor] ?? #"{"items":[],"nextCursor":null}"#)
            }
            if method == "DELETE", path.hasSuffix("/saved") {
                if let removed { _ = await removed.write("DELETE", Int(path.dropLast(6).suffix(12)) ?? 0) }
                return removeStatus == 204 ? (204, "") : (removeStatus, #"{"statusCode":503,"message":"Unavailable"}"#)
            }
            if method == "GET", path == idsPath { return (200, #"{"messageIds":[]}"#) }
            return (404, #"{"statusCode":404,"message":"Not found"}"#)
        }
    }

    private static let cursor = "2026-12-10T10:10:00.000Z_0190f5c4-0000-7000-9000-000000000002"

    @Test func loadsPagesNamesAndChannelKinds() async {
        let pages: [String?: String] = [
            nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3, channel: otherChannel, type: "DM", name: nil))],"nextCursor":"\#(Self.cursor)"}"#,
            Self.cursor: #"{"items":[\#(itemJSON(3, channel: otherChannel, type: "DM", name: nil)),\#(itemJSON(1, type: "PRIVATE", name: "secret"))],"nextCursor":null}"#,
        ]
        let list = standAloneList(testClient(Self.listServer(pages: pages)))
        await list.load()
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3)])
        #expect(list.items?.map(\.channelKind) == [.publicChannel, .direct])
        #expect(list.items?.first?.channelName == "general")
        #expect(list.items?.first?.message.seq == 4)
        #expect(list.names[savedAuthor] == "Ada")
        #expect(list.hasMore)

        await list.loadMore()
        // The message both pages carry (a save made while paging) is shown once.
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3), savedMessageID(1)])
        #expect(list.items?.last?.channelKind == .privateChannel)
        #expect(!list.hasMore)
    }

    /// UL-778: a channel type added after this version must not hide the rest of the list.
    @Test func aChannelTypeAddedLaterIsShownInAGeneralWay() async {
        let pages: [String?: String] = [
            nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3, channel: otherChannel, type: "FORUM", name: "ideas"))],"nextCursor":null}"#
        ]
        let list = standAloneList(testClient(Self.listServer(pages: pages)))
        await list.load()
        #expect(list.items?.map(\.channelKind) == [.publicChannel, .other])
        #expect(list.items?.last?.channelName == "ideas")
    }

    @Test func aFailedFirstLoadReportsIt() async {
        let transport = SavedTransport { _, _ in (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
        let list = standAloneList(testClient(transport))
        await list.load()
        #expect(list.items == nil)
        #expect(list.loadFailure != nil)
    }

    @Test func removeDropsTheItemAndPutsItBackWhenTheRequestFails() async throws {
        let pages: [String?: String] = [nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3)),\#(itemJSON(2))],"nextCursor":null}"#]
        let failing = standAloneList(testClient(Self.listServer(pages: pages, removeStatus: 503)))
        await failing.load()
        let middle = try #require(failing.items?[1])
        await #expect(throws: (any Error).self) { try await failing.remove(middle) }
        #expect(failing.items?.map(\.id) == [savedMessageID(4), savedMessageID(3), savedMessageID(2)])

        let transport = Self.listServer(pages: pages)
        let list = standAloneList(testClient(transport))
        await list.load()
        try await list.remove(try #require(list.items?[1]))
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(2)])
        #expect(await transport.count("DELETE", savePath(3)) == 1)
    }

    @Test func aReadOlderThanARemovalCannotBringItBackButALaterOneCan() async throws {
        // The server keeps answering with the entry: as a read from before the removal would,
        // and as a read after it would once the message is saved again on another device.
        let gate = SavedBackend()
        await gate.holdPut()
        let page = #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":null}"#
        let transport = SavedTransport { method, path in
            if method == "GET", path.hasPrefix(listPath) { return (200, page) }
            // The removal waits on the gate (the backend holds its next "PUT").
            if method == "DELETE" { _ = await gate.write("PUT", 4) }
            if method == "DELETE" { return (204, "") }
            return (200, "[]")
        }
        let list = standAloneList(testClient(transport))
        await list.load()
        let removal = Task { try await list.remove(try #require(list.items?.first)) }
        try await savedEventually { await gate.isHolding }

        // A refresh while the removal is out keeps the entry away.
        await list.load()
        #expect(list.items?.map(\.id) == [savedMessageID(3)])

        await gate.release()
        try await removal.value
        #expect(list.items?.map(\.id) == [savedMessageID(3)])
        // A read that starts after the removal settled is the truth again.
        await list.load()
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3)])
    }

    @Test func aSuccessfulWriteIsKeptWhenNoListHasLoaded() async throws {
        let backend = SavedBackend()
        await backend.setFailingReads()
        let saved = ChannelSavedMessages(client: testClient(savedServer(backend)), channelID: savedChannel)
        await saved.load()
        #expect(saved.ids == nil)

        try await saved.setSaved(true, messageID: savedMessageID(7))
        #expect(saved.isSaved(savedMessageID(7)))
        #expect(!saved.isSaved(savedMessageID(8)))
    }

    @Test func removeGoesThroughTheOpenChannelSoItsMarkFollows() async throws {
        let pages: [String?: String] = [nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#]
        let backend = SavedBackend([4])
        let channelTransport = savedServer(backend)
        let channel = ChannelSavedMessages(client: testClient(channelTransport), channelID: savedChannel)
        await channel.load()
        let listTransport = Self.listServer(pages: pages)
        let list = SavedMessagesList(
            client: testClient(listTransport), workspaceSlug: savedSlug,
            channelSaves: { _ in channel })
        await list.load()

        try await list.remove(try #require(list.items?.first))
        #expect(list.items == [])
        #expect(channel.ids == [])
        #expect(await channelTransport.count("DELETE", savePath(4)) == 1)
        #expect(await listTransport.count("DELETE", savePath(4)) == 0)
    }
}
