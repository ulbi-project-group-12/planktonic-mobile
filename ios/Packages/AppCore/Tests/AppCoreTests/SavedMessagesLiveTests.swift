import Foundation
import Testing

@testable import AppCore

private let savedListPath = "/api/workspaces/\(savedSlug)/saved-messages"
private let savedMembersPath = "/api/workspaces/\(savedSlug)/members"
private let savedIdsPath = "/api/channels/\(savedChannel)/saved-messages"
private let savedMessagesPath = "/api/channels/\(savedChannel)/messages"
private let savedPinsPath = "/api/channels/\(savedChannel)/pins"
private let liveCursor = "2026-12-10T10:10:00.000Z_0190f5c4-0000-7000-9000-000000000003"
private let liveCursor2 = "2026-12-10T10:10:00.000Z_0190f5c4-0000-7000-9000-000000000001"

private func listCursor(_ path: String) -> String? {
    guard let question = path.firstIndex(of: "?") else { return nil }
    for part in path[path.index(after: question)...].split(separator: "&") {
        if part.hasPrefix("cursor=") {
            return String(part.dropFirst("cursor=".count)).removingPercentEncoding
        }
    }
    return nil
}

/// Holds one chosen list answer until the test has placed the event it is racing with.
private actor AnswerGate {
    private var holdNext = false
    private var skipped = 0
    private var held: CheckedContinuation<Void, Never>?

    var isHolding: Bool { held != nil }

    func holdNextAnswer(afterSkipping answers: Int = 0) {
        holdNext = true
        skipped = answers
    }

    func wait() async {
        guard holdNext else { return }
        if skipped > 0 {
            skipped -= 1
            return
        }
        holdNext = false
        await withCheckedContinuation { held = $0 }
    }

    func release() {
        held?.resume()
        held = nil
    }
}

/// The workspace list documents by cursor. Tests change one between a connect and its catch-up.
private actor SavedPages {
    private var pages: [String?: String]
    private(set) var reads: [String?] = []
    private(set) var failing = false

    init(_ pages: [String?: String]) { self.pages = pages }

    func answer(path: String) -> String {
        let cursor = listCursor(path)
        reads.append(cursor)
        return pages[cursor] ?? #"{"items":[],"nextCursor":null}"#
    }

    func setFailing(_ failing: Bool) { self.failing = failing }

    func set(_ document: String, cursor: String? = nil) {
        pages[cursor] = document
    }
}

/// A workspace with [savedChannel], its saved ids and writes in [backend], and its workspace
/// "Saved" pages in [pages]. Endpoints a test does not care about answer empty but validly.
private func workspaceServer(
    backend: SavedBackend, pages: SavedPages, listGate: AnswerGate? = nil, idsGate: AnswerGate? = nil
) -> SavedTransport {
    SavedTransport { method, path in
        if method == "GET", path.hasPrefix(savedListPath) {
            // The document is the answer as read; only its delivery waits, so a test can place
            // an event after the server read but before the client applies the answer.
            let document = await pages.answer(path: path)
            let failing = await pages.failing
            if let listGate { await listGate.wait() }
            return failing ? (503, #"{"statusCode":503,"message":"Unavailable"}"#) : (200, document)
        }
        if method == "GET", path == savedMembersPath {
            return (200, #"[{"userId":"\#(savedAuthor)","name":"Ada","role":"MEMBER"}]"#)
        }
        if method == "GET", path == savedIdsPath {
            if let idsGate { await idsGate.wait() }
            if await backend.failReads { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
            return (200, await backend.list())
        }
        if path.hasSuffix("/saved"), method == "PUT" || method == "DELETE" {
            let n = Int(path.dropLast("/saved".count).suffix(12)) ?? 0
            let status = await backend.write(method, n)
            return status == 204 ? (204, "") : (status, #"{"statusCode":503,"message":"Unavailable"}"#)
        }
        if method == "GET" {
            switch path {
            case "/api/workspaces/\(savedSlug)/projects":
                return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
            case "/api/workspaces/\(savedSlug)/projects/BE/channels":
                return (200, #"[{"id":"\#(savedChannel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
            case "/api/workspaces/\(savedSlug)/direct-messages", "/api/workspaces/\(savedSlug)/group-conversations":
                return (200, "[]")
            case savedMessagesPath:
                return (200, #"{"messages":[],"hasMore":false}"#)
            case savedPinsPath:
                return (200, #"{"pins":[]}"#)
            default:
                break
            }
        }
        return (404, #"{"statusCode":404,"message":"Not found"}"#)
    }
}

@MainActor
private func makeWorld(_ transport: SavedTransport) async -> (RealtimeStore, ChannelDirectory) {
    let directory = ChannelDirectory(client: testClient(transport))
    await directory.load(workspace: savedSlug)
    let store = RealtimeStore(
        apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
        token: { "a1" }, refreshToken: {})
    return (store, directory)
}

private func clientKey(_ n: Int) -> String {
    String(format: "0190f5c4-0000-7000-8000-%012d", n)
}

private func messageJSON(
    _ n: Int, body: String? = nil, edited: Bool = false, deleted: Bool = false, version: Int = 1
) -> String {
    let text = body ?? (deleted ? "" : "note \(n)")
    let editedAt = edited ? #""2026-12-10T10:04:00.000Z""# : "null"
    let deletedAt = deleted ? #""2026-12-10T10:05:00.000Z""# : "null"
    return #"{"id":"\#(savedMessageID(n))","seq":"\#(n)","channelId":"\#(savedChannel)","authorId":"\#(savedAuthor)","clientMsgId":"\#(clientKey(n))","body":"\#(text)","createdAt":"2026-12-10T10:00:00.000Z","version":\#(version),"editedAt":\#(editedAt),"deletedAt":\#(deletedAt),"deletedByModerator":false}"#
}

private func feedMessage(_ n: Int, body: String? = nil, deleted: Bool = false, version: Int) -> FeedMessage {
    FeedMessage(
        id: savedMessageID(n), clientMsgId: clientKey(n), seq: Int64(n), authorId: savedAuthor,
        body: body ?? (deleted ? "" : "note \(n)"), createdAt: Date(timeIntervalSince1970: 1_700_000_000),
        editedAt: version > 1 && !deleted ? Date(timeIntervalSince1970: 1_700_000_240) : nil,
        deletedAt: deleted ? Date(timeIntervalSince1970: 1_700_000_300) : nil,
        version: version)
}

private func liveEvent(_ name: String, _ argument: String) -> SocketEvent {
    SocketEvent(payload: #"["\#(name)",\#(argument)]"#)!
}

/// Counts write-settled callbacks from the store's MainActor closure.
private final class SettledCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    var value: Int { lock.withLock { count } }
    func increment() {
        lock.withLock { count += 1 }
    }
}

@MainActor
struct SavedMessagesLiveListTests {
    @Test func messageEventsPatchTheOpenList() async throws {
        let backend = SavedBackend()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":null}"#
        ])
        let (store, directory) = await makeWorld(workspaceServer(backend: backend, pages: pages))
        let list = try #require(directory.savedMessages())
        await list.load()
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3)])

        await store.handle(liveEvent("message:updated", #"{"message":\#(messageJSON(4, body: "fixed", edited: true, version: 2))}"#))
        #expect(list.items?.first?.message.body == "fixed")
        #expect(list.items?.first?.message.version == 2)
        #expect(list.items?.count == 2)

        await store.handle(liveEvent("message:deleted", #"{"message":\#(messageJSON(3, deleted: true, version: 2))}"#))
        #expect(list.items?.last?.message.deletedAt != nil)
        #expect(list.items?.last?.message.body == "")
        // A deletion is the server's tombstone, not a disappeared row.
        #expect(list.items?.count == 2)
    }

    @Test func aChannelRemovalEventDropsItsRowsFromTheOpenList() async throws {
        let backend = SavedBackend()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3, channel: otherChannel, type: "DM", name: nil))],"nextCursor":null}"#
        ])
        let (store, directory) = await makeWorld(workspaceServer(backend: backend, pages: pages))
        let list = try #require(directory.savedMessages())
        await list.load()

        await store.handle(liveEvent("channel:removed", #"{"channelIds":["\#(savedChannel)"]}"#))
        #expect(list.items?.map(\.id) == [savedMessageID(3)])
    }

    @Test func aStaleReadOrEventNeverReplacesALiveEdit() async {
        let backend = SavedBackend()
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages)))
        await list.load()

        list.applyMessage(feedMessage(4, body: "fixed", version: 2))
        list.applyMessage(feedMessage(4, version: 1))
        #expect(list.items?.first?.message.body == "fixed")

        // The same first page, read before the edit, answers again: version 1 cannot undo version 2.
        await list.load()
        #expect(list.items?.first?.message.body == "fixed")
        #expect(list.items?.first?.message.version == 2)
    }

    @Test func aNewerReadReplacesAnOlderShownCopy() async {
        let backend = SavedBackend()
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages)))
        await list.load()
        #expect(list.items?.first?.message.version == 1)

        await pages.set(#"{"items":[\#(itemJSON(4, body: "server newer", edited: true, version: 3))],"nextCursor":null}"#)
        await list.load()

        // A copy already on screen is only protected while it is the newer one, never over the server's newer read.
        #expect(list.items?.first?.message.body == "server newer")
        #expect(list.items?.first?.message.version == 3)
    }

    @Test func anEditDuringAnOlderPageLoadSurvivesThatStalePage() async {
        let backend = SavedBackend()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4))],"nextCursor":"\#(liveCursor)"}"#,
            liveCursor: #"{"items":[\#(itemJSON(2))],"nextCursor":null}"#,
        ])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))
        await list.load()

        await gate.holdNextAnswer()
        let loading = Task { await list.loadMore() }
        while !(await gate.isHolding) { await Task.yield() }
        list.applyMessage(feedMessage(2, body: "fixed", version: 2))
        await gate.release()
        await loading.value

        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(2)])
        #expect(list.items?.last?.message.body == "fixed")
        #expect(list.items?.last?.message.version == 2)
    }

    @Test func aPageReadBeforeLosingAChannelCannotBringItBack() async {
        let backend = SavedBackend()
        let page = #"{"items":[\#(itemJSON(4)),\#(itemJSON(3, channel: otherChannel, type: "DM", name: nil))],"nextCursor":null}"#
        let pages = SavedPages([nil: page])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))
        await list.load()

        await gate.holdNextAnswer()
        let reread = Task { await list.catchUp() }
        while !(await gate.isHolding) { await Task.yield() }
        list.forget(channels: [savedChannel])
        #expect(list.items?.map(\.id) == [savedMessageID(3)])

        await gate.release()
        await reread.value
        #expect(list.loadFailure == nil)
        // The answer was read before the access event, so its copy of the lost channel stays out.
        #expect(list.items?.map(\.id) == [savedMessageID(3)])

        // A read that starts after the event is the server's truth again: if access is back, so is the entry.
        await list.load()
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3)])
    }

    @Test func aStalePendingEventNeverOverwritesANewerOne() async {
        let backend = SavedBackend()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4))],"nextCursor":"\#(liveCursor)"}"#,
            liveCursor: #"{"items":[\#(itemJSON(2))],"nextCursor":null}"#,
        ])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))
        await list.load()

        await gate.holdNextAnswer()
        let loading = Task { await list.loadMore() }
        while !(await gate.isHolding) { await Task.yield() }
        list.applyMessage(feedMessage(2, body: "fixed", version: 2))
        list.applyMessage(feedMessage(2, body: "stale", version: 1))
        await gate.release()
        await loading.value

        #expect(list.items?.last?.message.body == "fixed")
        #expect(list.items?.last?.message.version == 2)
    }

    @Test func aReadAlreadyNewerThanAPendingEditKeepsTheNewerCopy() async {
        let backend = SavedBackend()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4))],"nextCursor":"\#(liveCursor)"}"#,
            liveCursor: #"{"items":[\#(itemJSON(2, body: "server newer", edited: true, version: 3))],"nextCursor":null}"#,
        ])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))
        await list.load()

        await gate.holdNextAnswer()
        let loading = Task { await list.loadMore() }
        while !(await gate.isHolding) { await Task.yield() }
        list.applyMessage(feedMessage(2, body: "event copy", version: 2))
        await gate.release()
        await loading.value

        // The page was read after another edit, whose own event is not here yet: version 2 must not undo it.
        #expect(list.items?.last?.message.body == "server newer")
        #expect(list.items?.last?.message.version == 3)
    }

    @Test func aNewerDuplicateInALaterPageUpdatesTheShownCopy() async {
        let backend = SavedBackend()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":"\#(liveCursor)"}"#,
            liveCursor: #"{"items":[\#(itemJSON(4, body: "fixed", edited: true, version: 2)),\#(itemJSON(2))],"nextCursor":null}"#,
        ])
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages)))
        await list.load()
        await list.loadMore()

        // The edit happened between the two page reads: the newer duplicate updates the row once.
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3), savedMessageID(2)])
        #expect(list.items?.first?.message.body == "fixed")
        #expect(list.items?.first?.message.version == 2)
    }

    @Test func aReadStartedBeforeARemovalCannotBringItBackAfterItSettles() async throws {
        let backend = SavedBackend([4])
        let page = #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":null}"#
        let pages = SavedPages([nil: page])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))
        await list.load()
        let item = try #require(list.items?.first)

        await backend.holdWrite()
        let removal = Task { try await list.remove(item) }
        while !(await backend.isHolding) { await Task.yield() }
        await gate.holdNextAnswer()
        let reread = Task { await list.catchUp() }
        while !(await gate.isHolding) { await Task.yield() }

        // The write settles while the read that started before it is still waiting for its answer.
        await backend.release()
        try await removal.value
        #expect(list.items?.map(\.id) == [savedMessageID(3)])
        await gate.release()
        await reread.value
        #expect(list.loadFailure == nil)
        #expect(list.items?.map(\.id) == [savedMessageID(3)])

        // Saved again in the channel meanwhile, it is the server's truth for a read that starts
        // after the removal: the clock must not keep the row out forever.
        _ = await backend.write("PUT", 4)
        await list.load()
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3)])
    }

    @Test func aReadAnsweredWhileARemovalIsOutCannotBringItBack() async throws {
        let backend = SavedBackend([4])
        let page = #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":null}"#
        let pages = SavedPages([nil: page])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))
        await list.load()
        let item = try #require(list.items?.first)

        await backend.holdWrite()
        let removal = Task { try await list.remove(item) }
        while !(await backend.isHolding) { await Task.yield() }
        await gate.holdNextAnswer()
        let reread = Task { await list.catchUp() }
        while !(await gate.isHolding) { await Task.yield() }

        // The answer was read before the removal, but the removal is still out: the row stays away.
        await gate.release()
        await reread.value
        #expect(list.loadFailure == nil)
        #expect(list.items?.map(\.id) == [savedMessageID(3)])

        await backend.release()
        try await removal.value
        #expect(list.items?.map(\.id) == [savedMessageID(3)])
    }

    @Test func aNewerLoadWinsOverAnOlderFirstLoad() async {
        let backend = SavedBackend()
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":null}"#])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))

        await gate.holdNextAnswer()
        let older = Task { await list.load() }
        while !(await gate.isHolding) { await Task.yield() }
        await pages.set(#"{"items":[\#(itemJSON(4))],"nextCursor":null}"#)
        let newer = Task { await list.load() }
        await newer.value
        #expect(list.items?.map(\.id) == [savedMessageID(4)])

        await gate.release()
        await older.value
        // The older answer still carries a row the newer server answer no longer has.
        #expect(list.items?.map(\.id) == [savedMessageID(4)])
    }

    @Test func pagingWaitsWhileACatchUpReplacesItsSpan() async throws {
        let backend = SavedBackend()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":"\#(liveCursor)"}"#,
            liveCursor: #"{"items":[\#(itemJSON(2)),\#(itemJSON(1))],"nextCursor":"\#(liveCursor2)"}"#,
            liveCursor2: #"{"items":[],"nextCursor":null}"#,
        ])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))
        await list.load()
        await list.loadMore()

        await gate.holdNextAnswer()
        let refresh = Task { await list.catchUp() }
        while !(await gate.isHolding) { await Task.yield() }
        await list.loadMore()
        await gate.release()
        await refresh.value
        #expect(list.loadFailure == nil)

        // Initial page, initial older page, then the two catch-up pages: no fourth cursor read.
        #expect(await pages.reads == [nil, liveCursor, nil, liveCursor])
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3), savedMessageID(2), savedMessageID(1)])
    }

    @Test func aFailedRemovalDoesNotReturnAfterItsChannelIsLost() async throws {
        let backend = SavedBackend([4])
        await backend.setFailing()
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages)))
        await list.load()
        let item = try #require(list.items?.first)

        await backend.holdWrite()
        let removal = Task { try await list.remove(item) }
        while !(await backend.isHolding) { await Task.yield() }
        list.forget(channels: [savedChannel])
        await backend.release()

        await #expect(throws: (any Error).self) { try await removal.value }
        #expect(list.items == [])
    }

    @Test func aRetiredListDropsALateReadAnswer() async throws {
        let backend = SavedBackend()
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let gate = AnswerGate()
        let ( _, directory) = await makeWorld(workspaceServer(backend: backend, pages: pages, listGate: gate))
        let list = try #require(directory.savedMessages())
        await list.load()

        await gate.holdNextAnswer()
        let reread = Task { await list.catchUp() }
        while !(await gate.isHolding) { await Task.yield() }
        directory.reset()
        await pages.set(#"{"items":[\#(itemJSON(4, body: "fixed", edited: true, version: 2))],"nextCursor":null}"#)
        await gate.release()

        await reread.value
        #expect(list.loadFailure == nil)
        #expect(list.retired)
        #expect(list.items?.first?.message.body == "note 4")
        #expect(list.items?.first?.message.version == 1)
    }

    @Test func aReconnectRefetchesTheLoadedPagesWithoutMovingThem() async throws {
        let backend = SavedBackend()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":"\#(liveCursor)"}"#,
            liveCursor: #"{"items":[\#(itemJSON(2)),\#(itemJSON(1))],"nextCursor":null}"#,
        ])
        let (store, directory) = await makeWorld(workspaceServer(backend: backend, pages: pages))
        let list = try #require(directory.savedMessages())
        await list.load()
        await list.loadMore()
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3), savedMessageID(2), savedMessageID(1)])

        await pages.set(
            #"{"items":[\#(itemJSON(4, body: "fixed", edited: true, version: 2)),\#(itemJSON(3, deleted: true, version: 2))],"nextCursor":"\#(liveCursor)"}"#)
        await store.connected()
        while await pages.reads.count < 4 { await Task.yield() }
        while list.loading { await Task.yield() }

        // Both loaded pages are read again; the rows keep their order and place while the edit lands.
        #expect(await pages.reads == [nil, liveCursor, nil, liveCursor])
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3), savedMessageID(2), savedMessageID(1)])
        #expect(list.items?.first?.message.body == "fixed")
        #expect(list.items?.first?.message.version == 2)
        #expect(list.items?[1].message.deletedAt != nil)
        #expect(store.state == .connected)
    }

    @Test func anEditBetweenCatchUpPagesSurvivesTheRefetch() async throws {
        let backend = SavedBackend()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":"\#(liveCursor)"}"#,
            liveCursor: #"{"items":[\#(itemJSON(2)),\#(itemJSON(1))],"nextCursor":null}"#,
        ])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))
        await list.load()
        await list.loadMore()

        await gate.holdNextAnswer(afterSkipping: 1)
        let refresh = Task { await list.catchUp() }
        while !(await gate.isHolding) { await Task.yield() }
        list.applyMessage(feedMessage(4, body: "fixed", version: 2))
        await gate.release()

        await refresh.value
        #expect(list.loadFailure == nil)
        #expect(list.items?.first?.message.body == "fixed")
        #expect(list.items?.first?.message.version == 2)
    }

    @Test func aDeletionBetweenCatchUpPagesSurvivesTheRefetch() async throws {
        let backend = SavedBackend()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":"\#(liveCursor)"}"#,
            liveCursor: #"{"items":[\#(itemJSON(2)),\#(itemJSON(1))],"nextCursor":null}"#,
        ])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))
        await list.load()
        await list.loadMore()

        await gate.holdNextAnswer(afterSkipping: 1)
        let refresh = Task { await list.catchUp() }
        while !(await gate.isHolding) { await Task.yield() }
        list.applyMessage(feedMessage(3, deleted: true, version: 2))
        await gate.release()

        await refresh.value
        #expect(list.loadFailure == nil)
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3), savedMessageID(2), savedMessageID(1)])
        #expect(list.items?[1].message.deletedAt != nil)
        #expect(list.items?[1].message.version == 2)
    }

    @Test func aChannelLostBetweenCatchUpPagesDoesNotReturn() async throws {
        let backend = SavedBackend()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":"\#(liveCursor)"}"#,
            liveCursor: #"{"items":[\#(itemJSON(2)),\#(itemJSON(1))],"nextCursor":null}"#,
        ])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))
        await list.load()
        await list.loadMore()

        await gate.holdNextAnswer(afterSkipping: 1)
        let refresh = Task { await list.catchUp() }
        while !(await gate.isHolding) { await Task.yield() }
        list.forget(channels: [savedChannel])
        await gate.release()

        await refresh.value
        #expect(list.loadFailure == nil)
        #expect(list.items == [])
    }

    @Test func aFailedRemovalBetweenCatchUpPagesStaysPutBack() async throws {
        let backend = SavedBackend([4])
        await backend.setFailing()
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4)),\#(itemJSON(3))],"nextCursor":"\#(liveCursor)"}"#,
            liveCursor: #"{"items":[\#(itemJSON(2)),\#(itemJSON(1))],"nextCursor":null}"#,
        ])
        let gate = AnswerGate()
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages, listGate: gate)))
        await list.load()
        await list.loadMore()
        let item = try #require(list.items?.first)

        await backend.holdWrite()
        let removal = Task { try await list.remove(item) }
        while !(await backend.isHolding) { await Task.yield() }
        await gate.holdNextAnswer(afterSkipping: 1)
        let refresh = Task { await list.catchUp() }
        while !(await gate.isHolding) { await Task.yield() }
        await backend.release()
        await #expect(throws: (any Error).self) { try await removal.value }
        #expect(list.items?.first?.id == item.id)
        await gate.release()

        await refresh.value
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(3), savedMessageID(2), savedMessageID(1)])
    }

    @Test func aFailedRemovalPutsBackTheNewestCopy() async throws {
        let backend = SavedBackend([4])
        await backend.setFailing()
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages)))
        await list.load()
        let item = try #require(list.items?.first)

        await backend.holdWrite()
        let removal = Task { try await list.remove(item) }
        while !(await backend.isHolding) { await Task.yield() }
        list.applyMessage(feedMessage(4, body: "fixed", version: 2))
        await backend.release()

        await #expect(throws: (any Error).self) { try await removal.value }
        #expect(list.items?.first?.message.body == "fixed")
        #expect(list.items?.first?.message.version == 2)
    }

    @Test func aFailedRemovalAfterAccessReturnsIsPutBack() async throws {
        let backend = SavedBackend([4])
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages)))
        await list.load()

        list.forget(channels: [savedChannel])
        #expect(list.items == [])
        await list.load()
        let item = try #require(list.items?.first)
        await backend.setFailing()

        await #expect(throws: (any Error).self) { try await list.remove(item) }
        #expect(list.items?.map(\.id) == [savedMessageID(4)])
    }

    @Test func aSaveAgainDuringTheRemovalRefetchIsNotHidden() async throws {
        let backend = SavedBackend([4])
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let listGate = AnswerGate()
        let idsGate = AnswerGate()
        let (_, directory) = await makeWorld(
            workspaceServer(backend: backend, pages: pages, listGate: listGate, idsGate: idsGate))
        let list = try #require(directory.savedMessages())
        await list.load()
        let feed = try #require(directory.feed(for: savedChannel, authorID: "u1"))
        let item = try #require(list.items?.first)

        await idsGate.holdNextAnswer()
        let removal = Task { try await list.remove(item) }
        while !(await idsGate.isHolding) { await Task.yield() }
        // The removal's own catch-up finishes first; the next held page is the save's refetch.
        while await pages.reads.count < 2 { await Task.yield() }

        await listGate.holdNextAnswer()
        let save = Task { try await feed.saved.setSaved(true, messageID: item.id) }
        while !(await listGate.isHolding) { await Task.yield() }
        await idsGate.release()
        try await removal.value
        await listGate.release()
        try await save.value
        while list.loading { await Task.yield() }

        #expect(list.items?.map(\.id) == [savedMessageID(4)])
    }

    @Test func aSaveAgainShowsWhileTheRemovalStillRefetchesTheIds() async throws {
        let backend = SavedBackend([4])
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let idsGate = AnswerGate()
        let (_, directory) = await makeWorld(workspaceServer(backend: backend, pages: pages, idsGate: idsGate))
        let list = try #require(directory.savedMessages())
        await list.load()
        let feed = try #require(directory.feed(for: savedChannel, authorID: "u1"))
        let item = try #require(list.items?.first)

        await idsGate.holdNextAnswer()
        let removal = Task { try await list.remove(item) }
        while !(await idsGate.isHolding) { await Task.yield() }
        while await pages.reads.count < 2 { await Task.yield() }
        while list.loading { await Task.yield() }
        let save = Task { try await feed.saved.setSaved(true, messageID: item.id) }
        while await pages.reads.count < 3 { await Task.yield() }
        while list.loading { await Task.yield() }

        #expect(list.items?.map(\.id) == [savedMessageID(4)])
        await idsGate.release()
        try await removal.value
        try await save.value
        #expect(list.items?.map(\.id) == [savedMessageID(4)])
    }

    @Test func aSlowSavedReadDoesNotHoldTheReconnect() async throws {
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let gate = AnswerGate()
        let (store, directory) = await makeWorld(
            workspaceServer(backend: SavedBackend(), pages: pages, listGate: gate))
        let list = try #require(directory.savedMessages())
        await list.load()

        await gate.holdNextAnswer()
        let connect = Task { await store.connected() }
        while !(await gate.isHolding) { await Task.yield() }
        var connected = false
        for _ in 0..<5_000 where !connected {
            connected = store.state == .connected
            await Task.yield()
        }
        #expect(connected)

        await store.handle(liveEvent("channel:removed", #"{"channelIds":["\#(savedChannel)"]}"#))
        #expect(list.items == [])
        await gate.release()
        await connect.value
        while list.loading { await Task.yield() }
        #expect(list.items == [])
    }

    @Test func aFailedReloadKeepsTheRowsAndItsRetryReadsTheWholeSpan() async throws {
        let pages = SavedPages([
            nil: #"{"items":[\#(itemJSON(4))],"nextCursor":"\#(liveCursor)"}"#,
            liveCursor: #"{"items":[\#(itemJSON(2))],"nextCursor":null}"#,
        ])
        let list = standAloneList(testClient(workspaceServer(backend: SavedBackend(), pages: pages)))
        await list.load()
        await list.loadMore()

        await pages.setFailing(true)
        await list.catchUp()
        #expect(list.loadFailure != nil)
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(2)])

        await pages.setFailing(false)
        await list.catchUp()
        #expect(list.loadFailure == nil)
        #expect(list.items?.map(\.id) == [savedMessageID(4), savedMessageID(2)])
    }

    @Test func anEarlierRemovalDoesNotEndTheMarkOfALaterOne() async throws {
        let backend = SavedBackend([4])
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let idsGate = AnswerGate()
        let list = standAloneList(
            testClient(workspaceServer(backend: backend, pages: pages, idsGate: idsGate)))
        await list.load()
        let item = try #require(list.items?.first)

        await idsGate.holdNextAnswer()
        let first = Task { try await list.remove(item) }
        while !(await idsGate.isHolding) { await Task.yield() }
        // Saved again elsewhere: a read that starts now shows it.
        await list.load()
        #expect(list.items?.count == 1)

        await backend.holdWrite()
        let second = Task { try await list.remove(item) }
        while !(await backend.isHolding) { await Task.yield() }
        await idsGate.release()
        try await first.value
        await list.load()
        #expect(list.items == [])

        await backend.release()
        try await second.value
        #expect(list.items == [])
    }

    @Test func aFailedRemovalWaitsForTheSecondTapOnTheSameRow() async throws {
        let backend = SavedBackend([4])
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages)))
        await list.load()
        let item = try #require(list.items?.first)

        await backend.setFailing()
        await backend.holdWrite()
        let first = Task { try await list.remove(item) }
        while !(await backend.isHolding) { await Task.yield() }
        let second = Task { try await list.remove(item) }
        await backend.holdWrite()
        await backend.release()
        while await backend.order.isEmpty { await Task.yield() }
        while !(await backend.isHolding) { await Task.yield() }
        #expect(list.items == [])

        await backend.setFailing(false)
        await backend.release()
        await #expect(throws: (any Error).self) { try await first.value }
        try await second.value
        #expect(list.items == [])
    }

    @Test func aFailedRemovalDoesNotUndoALaterSuccessfulOne() async throws {
        let backend = SavedBackend([4])
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let idsGate = AnswerGate()
        let (_, directory) = await makeWorld(
            workspaceServer(backend: backend, pages: pages, idsGate: idsGate))
        let list = try #require(directory.savedMessages())
        await list.load()
        let feed = try #require(directory.feed(for: savedChannel, authorID: "u1"))
        let item = try #require(list.items?.first)

        await backend.setFailing()
        await idsGate.holdNextAnswer()
        let failed = Task { try await list.remove(item) }
        while !(await idsGate.isHolding) { await Task.yield() }
        await backend.setFailing(false)
        await pages.set(#"{"items":[],"nextCursor":null}"#)
        try await feed.saved.setSaved(false, messageID: item.id)
        // Both writes have settled and the list has been read after them.
        while await pages.reads.count < 3 { await Task.yield() }
        while list.loading { await Task.yield() }
        #expect(list.items == [])

        await idsGate.release()
        await #expect(throws: (any Error).self) { try await failed.value }
        while list.loading { await Task.yield() }
        #expect(list.items == [])
    }

    @Test func manyOtherChangesDoNotDropTheCopyARemovalNeeds() async throws {
        let backend = SavedBackend([4])
        await backend.setFailing()
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let list = standAloneList(testClient(workspaceServer(backend: backend, pages: pages)))
        await list.load()
        let item = try #require(list.items?.first)

        await backend.holdWrite()
        let removal = Task { try await list.remove(item) }
        while !(await backend.isHolding) { await Task.yield() }
        list.applyMessage(feedMessage(4, deleted: true, version: 2))
        for n in 1_000..<1_600 { list.applyMessage(feedMessage(n, version: 2)) }
        await backend.release()

        await #expect(throws: (any Error).self) { try await removal.value }
        #expect(list.items?.first?.message.deletedAt != nil)
    }

    @Test func aRetiredStoreReadsNothing() async {
        let backend = SavedBackend([4])
        let transport = savedServer(backend)
        let saved = ChannelSavedMessages(client: testClient(transport), channelID: savedChannel)
        await backend.holdWrite()
        let save = Task { try await saved.setSaved(true, messageID: savedMessageID(7)) }
        while !(await backend.isHolding) { await Task.yield() }
        saved.retire()
        await backend.release()
        _ = await save.result
        await saved.load()
        #expect(await transport.count("GET", savedIdsPath) == 0)
    }
}

@MainActor
struct SavedMessagesSharedQueueTests {
    @Test func onlyTheEndOfAMessagesQueueSettlesTheListRefresh() async throws {
        let backend = SavedBackend()
        let transport = savedServer(backend)
        let settled = SettledCounter()
        let saved = ChannelSavedMessages(
            client: testClient(transport), channelID: savedChannel,
            onWriteSettled: { _ in settled.increment() })

        await backend.holdWrite()
        let save = Task { try await saved.setSaved(true, messageID: savedMessageID(7)) }
        while !(await backend.isHolding) { await Task.yield() }
        let remove = Task { try await saved.setSaved(false, messageID: savedMessageID(7)) }
        #expect(await queuedWritesEventually(saved, equals: 1))

        await backend.release()
        try await save.value
        try await remove.value
        // The first answer is not the answer to the user's last tap; it must not refresh the list.
        #expect(settled.value == 1)
    }

    @Test func writesFromTheSavedScreenAndALaterFeedStayInOneOrder() async throws {
        let backend = SavedBackend([4])
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let (_, directory) = await makeWorld(workspaceServer(backend: backend, pages: pages))
        let list = try #require(directory.savedMessages())
        await list.load()
        let item = try #require(list.items?.first)

        await backend.holdWrite()
        let firstRemoval = Task { try await list.remove(item) }
        while !(await backend.isHolding) { await Task.yield() }
        #expect(list.items == [])

        // The channel opens while the removal is still out: it is the same store and the same choice.
        let feed = try #require(directory.feed(for: savedChannel, authorID: "u1"))
        await feed.beginVisit(unread: nil)
        #expect(!feed.saved.isSaved(savedMessageID(4)))

        let secondRemoval = Task { try await feed.saved.setSaved(false, messageID: savedMessageID(4)) }
        #expect(await queuedWritesEventually(feed.saved, equals: 1))
        let saveAgain = Task { try await feed.saved.setSaved(true, messageID: savedMessageID(4)) }
        #expect(await queuedWritesEventually(feed.saved, equals: 2))
        #expect(await backend.order.isEmpty)

        await backend.release()
        try await firstRemoval.value
        try await secondRemoval.value
        try await saveAgain.value

        // Taps for one message reach the server in their tap order, so the last one — saved — wins.
        #expect(await backend.order == ["DELETE 4", "DELETE 4", "PUT 4"])
        #expect(feed.saved.isSaved(savedMessageID(4)))
        #expect(await rowsEventually(list, [savedMessageID(4)]))
    }

    @Test func aRecreatedFeedJoinsTheSameWriteQueue() async throws {
        let backend = SavedBackend()
        let pages = SavedPages([nil: #"{"items":[],"nextCursor":null}"#])
        let (_, directory) = await makeWorld(workspaceServer(backend: backend, pages: pages))
        let firstFeed = try #require(directory.feed(for: savedChannel, authorID: "u1"))

        await backend.holdWrite()
        let save = Task { try await firstFeed.saved.setSaved(true, messageID: savedMessageID(7)) }
        while !(await backend.isHolding) { await Task.yield() }

        // The feed is dropped and made again before the second tap: the store — and its queue — is not.
        directory.forget(channels: [savedChannel])
        let recreated = try #require(directory.feed(for: savedChannel, authorID: "u1"))
        let remove = Task { try await recreated.saved.setSaved(false, messageID: savedMessageID(7)) }
        #expect(await queuedWritesEventually(recreated.saved, equals: 1))

        await backend.release()
        try await save.value
        try await remove.value
        #expect(await backend.order == ["PUT 7", "DELETE 7"])
        #expect(!recreated.saved.isSaved(savedMessageID(7)))
    }

    @Test func aFailedWriteFallsBackInBothViews() async throws {
        let backend = SavedBackend([4])
        let pages = SavedPages([nil: #"{"items":[\#(itemJSON(4))],"nextCursor":null}"#])
        let (_, directory) = await makeWorld(workspaceServer(backend: backend, pages: pages))
        let list = try #require(directory.savedMessages())
        await list.load()
        let feed = try #require(directory.feed(for: savedChannel, authorID: "u1"))
        await feed.saved.load()
        #expect(feed.saved.isSaved(savedMessageID(4)))

        await backend.setFailing()
        await #expect(throws: (any Error).self) { try await list.remove(try #require(list.items?.first)) }
        #expect(list.items?.map(\.id) == [savedMessageID(4)])
        #expect(feed.saved.isSaved(savedMessageID(4)))

        await #expect(throws: (any Error).self) {
            try await feed.saved.setSaved(false, messageID: savedMessageID(4))
        }
        #expect(feed.saved.isSaved(savedMessageID(4)))
        #expect(list.items?.map(\.id) == [savedMessageID(4)])
    }

    @Test func retiringTheDirectoryDropsAQueuedSavedWrite() async throws {
        let backend = SavedBackend()
        let pages = SavedPages([nil: #"{"items":[],"nextCursor":null}"#])
        let transport = workspaceServer(backend: backend, pages: pages)
        let (_, directory) = await makeWorld(transport)
        let feed = try #require(directory.feed(for: savedChannel, authorID: "u1"))

        await backend.holdWrite()
        let save = Task { try await feed.saved.setSaved(true, messageID: savedMessageID(7)) }
        while !(await backend.isHolding) { await Task.yield() }
        let remove = Task { try await feed.saved.setSaved(false, messageID: savedMessageID(7)) }
        #expect(await queuedWritesEventually(feed.saved, equals: 1))

        directory.reset()
        await backend.release()
        _ = await save.result
        await #expect(throws: (any Error).self) { try await remove.value }
        #expect(feed.saved.retired)
        #expect(await backend.order == ["PUT 7"])
        #expect(await transport.count("DELETE", savePath(7)) == 0)
    }
}
