import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"

/// One project channel, read up to 9. Everything after it is from somebody else and unread.
private actor LossyServer: ClientTransport {
    enum Failure: Sendable { case http, timeout }

    private(set) var newest = 9
    private(set) var listLoads = 0
    private var own: Set<Int> = []
    private var failure: Failure?
    private var failuresLeft = 0
    private var held: [Int: Flag] = [:]

    /// The [load]th list answer is counted at once and sent only when the flag is raised.
    func hold(load: Int) -> Flag {
        let flag = Flag()
        held[load] = flag
        return flag
    }
    func post(_ count: Int = 1) -> Int {
        newest += count
        return newest
    }
    /// The reader's own message from another device; the pointer stays where it is.
    func postOwn() {
        newest += 1
        own.insert(newest)
    }
    var unread: Int { newest - 9 - own.count }
    func fail(_ failure: Failure, times: Int) {
        self.failure = failure
        failuresLeft = times
    }

    static func message(_ seq: Int) -> String {
        #"{"id":"0190f5c4-0000-7000-9000-\#(String(format: "%012d", seq))","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"0190f5c4-0000-7000-8000-\#(String(format: "%012d", seq))","body":"hi","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}"#
    }

    private func page(_ seqs: ClosedRange<Int>?) -> String {
        #"{"messages":[\#((seqs.map(Array.init) ?? []).map(Self.message).joined(separator: ","))],"hasMore":false}"#
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let path = request.path ?? ""
        var (status, answer) = (200, "[]")
        if path == "/api/workspaces/team/projects" {
            answer = #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#
        } else if path == "/api/workspaces/team/projects/BE/channels" {
            listLoads += 1
            if failuresLeft > 0, let failure {
                failuresLeft -= 1
                if failure == .timeout { throw URLError(.timedOut) }
                (status, answer) = (503, #"{"code":"unavailable"}"#)
            } else {
                answer = #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"9","unreadCount":\#(unread),"mentionCount":0}]"#
                if let flag = held[listLoads] { await flag.untilRaised() }
            }
        } else if let after = path.firstMatch(of: /afterSeq=(\d+)/).flatMap({ Int($0.output.1) }) {
            answer = page(after < newest ? after + 1...newest : nil)
        } else if path.hasPrefix("/api/channels/\(channel)/messages") {
            answer = page(1...newest)
        } else if path.hasSuffix("/pins") {
            answer = #"{"pins":[]}"#
        } else if !path.hasPrefix("/api/workspaces/team/") {
            answer = #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#
        }
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(asOfApi(status, answer).utf8)))
    }
}

/// Messages whose events never came: the count must not stay below the server's (UL-769).
@MainActor
struct MissedEventsTests {
    private let clock = ManualClock()
    private let server = LossyServer()

    private func directory() async -> ChannelDirectory {
        let directory = ChannelDirectory(
            client: client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
            clock: clock)
        await directory.load(workspace: "team")
        // Long after the last answer: no event races it any more.
        clock.advance(by: .seconds(60))
        return directory
    }

    private func store(_ directory: ChannelDirectory) -> RealtimeStore {
        let clock = clock
        return RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory,
            connector: FakeConnector([acceptingSocket()]),
            clock: TestSocketClock(
                wait: {
                    await clock.pause(until: clock.now + .seconds($0))
                    try Task.checkCancellation()
                },
                silence: { _ in try await Task.sleep(for: .seconds(3600)) }, jitter: { 0.5 }),
            currentUserID: { ada }, token: { "a1" }, refreshToken: {})
    }

    private func arrives(_ seq: Int) -> SocketEvent {
        SocketEvent(payload: #"["message:new",{"message":\#(LossyServer.message(seq))}]"#)!
    }

    /// Runs the clock on, a second at a time, until [condition] holds; at most [seconds].
    private func advance(upTo seconds: Int, until condition: () async -> Bool) async -> Bool {
        for _ in 0..<seconds {
            if await condition() { return true }
            clock.advance(by: .seconds(1))
            await quiet(rounds: 3)
        }
        return await condition()
    }

    /// Runs the clock on until [condition] holds, however slowly the answers come: ten seconds of real
    /// time and 50 turns at least, then it gives up.
    private func advance(until condition: () async -> Bool) async -> Bool {
        let deadline = ContinuousClock.now + .seconds(10)
        var turns = 0
        while turns < 50 || ContinuousClock.now < deadline {
            if await condition() { return true }
            turns += 1
            clock.advance(by: .seconds(1))
            await quiet(rounds: 3)
        }
        return await condition()
    }

    enum Failure: CaseIterable { case http, timeout }

    @Test(arguments: Failure.allCases, [0, 1, 5])
    func aReconnectWhoseListFailsStillCountsWhatWasMissed(failure: Failure, live: Int) async {
        for open in [false, true] {
            let test = MissedEventsTests()
            await test.missed(failure: failure == .http ? .http : .timeout, live: live, open: open)
        }
    }

    private func missed(failure: LossyServer.Failure, live: Int, open: Bool) async {
        let directory = await directory()
        let feed = open ? directory.feed(for: channel, authorID: ada) : nil
        await feed?.loadLatest()
        let store = store(directory)
        _ = await server.post(20)
        await server.fail(failure, times: 1)
        await store.start()
        #expect(await eventually { await server.listLoads == 2 })
        // The lists are behind, and the app does not claim otherwise.
        #expect(await eventually { clock.waiting > 0 })
        #expect(store.state == .syncing)
        for _ in 0..<live { await store.handle(arrives(await server.post())) }

        #expect(await advance {
            directory.unread(for: channel)?.unreadCount == 20 + live && store.state == .connected
        })
        #expect(directory.totalUnreadCount == 20 + live)
        if let feed { #expect(feed.unreadState?.unreadCount == 20 + live) }
        // Then nothing more is asked.
        let loads = await server.listLoads
        #expect(loads <= 4)
        clock.advance(by: .seconds(300))
        await quiet()
        #expect(await server.listLoads == loads)
        #expect(directory.totalUnreadCount == 20 + live)
        await store.stop()
    }

    /// Nothing failed and the socket never dropped, yet two events were lost.
    @Test func aHoleLongAfterTheLastAnswerIsFilledByOneReload() async {
        let directory = await directory()
        directory.applyMessage(channelID: channel, seq: Int64(await server.post(3)), own: false)
        #expect(directory.totalUnreadCount == 1)
        #expect(await advance(upTo: 5) { directory.totalUnreadCount == 3 })
        #expect(await server.listLoads == 2)
        // The answer covers the hole. 10 and 11 stay unknown, so the list may have counted each later
        // message already: that is checked, but not once per message.
        clock.advance(by: .seconds(60))
        for _ in 0..<20 {
            directory.applyMessage(channelID: channel, seq: Int64(await server.post()), own: false)
            clock.advance(by: .seconds(30))
            await quiet(rounds: 2)
        }
        #expect(await server.listLoads < 16)
        #expect(directory.totalUnreadCount == 23)
    }

    /// 10 is the reader's own and unknown here; the list has counted 11 and 12 long before the event
    /// for 12 comes (UL-805).
    @Test func anEventLongAfterTheListThatCountedItIsSettled() async {
        await server.postOwn()
        _ = await server.post(2)
        let directory = await directory()
        #expect(directory.totalUnreadCount == 2)
        directory.applyMessage(channelID: channel, seq: 12, own: false)
        #expect(directory.totalUnreadCount == 3)
        #expect(await advance(upTo: 5) { directory.totalUnreadCount == 2 })
        #expect(await server.listLoads == 2)
        // Nothing more arrives: nothing more is asked.
        clock.advance(by: .seconds(600))
        await quiet()
        #expect(await server.listLoads == 2)
    }

    /// The same, and another message comes while the list that is to settle the doubt is on its way: it
    /// may be in that answer or not, so one more list says (UL-927).
    @Test(arguments: [false, true]) func aMessageDuringTheSettlingListIsSettledToo(counted: Bool) async {
        await server.postOwn()
        _ = await server.post(2)
        let directory = await directory()
        directory.applyMessage(channelID: channel, seq: 12, own: false)
        let release = await server.hold(load: 2)
        if counted { _ = await server.post() }
        #expect(await advance(upTo: 5) { await server.listLoads == 2 })
        if !counted { _ = await server.post() }
        directory.applyMessage(channelID: channel, seq: 13, own: false)
        await release.raise()
        #expect(await advance(upTo: 10) { await server.listLoads == 3 && directory.totalUnreadCount == 3 })
        clock.advance(by: .seconds(600))
        await quiet()
        #expect(await server.listLoads == 3)
        #expect(directory.totalUnreadCount == 3)
    }

    /// Every message is in doubt, because 10 is unknown for as long as nobody reads: one request a
    /// minute at most, after the first few, and the count is the server's at the end.
    @Test func tenMinutesOfDoubtfulTrafficMakeNoStorm() async {
        await server.postOwn()
        _ = await server.post()
        let directory = await directory()
        for _ in 1...600 {
            directory.applyMessage(channelID: channel, seq: Int64(await server.post()), own: false)
            clock.advance(by: .seconds(1))
            // As in the test with the failing list: no message comes while a list is on its way.
            guard await until({ !directory.isReadingLists && clock.waiting == (directory.wantsReload ? 1 : 0) }) else {
                return _ = Issue.record("no rest")
            }
        }
        let loads = await server.listLoads
        #expect(loads > 5)
        #expect(loads <= 18)
        let unread = await server.unread
        #expect(await advance(upTo: 61) { await server.listLoads == loads + 1 })
        #expect(await eventually { await directory.totalUnreadCount == unread })
        clock.advance(by: .seconds(600))
        await quiet()
        #expect(await server.listLoads == loads + 1)
    }

    /// 700 messages in a channel nobody opens (UL-927), with every event: the records of the first ones go.
    @Test func liveRecordsOfAnUnopenedChannelAreCapped_andTheCountIsDoubted() async {
        let directory = await directory()
        for count in 1...700 {
            directory.applyMessage(channelID: channel, seq: Int64(await server.post()), own: false)
            if count == 500 {
                #expect(directory.recordCount(of: channel) == 500)
                #expect(clock.waiting == 0)
            }
        }
        #expect(directory.recordCount(of: channel) <= 500)
        #expect(await server.listLoads == 1)
        #expect(await advance(upTo: 5) { await server.listLoads == 2 })
        await quiet(rounds: 10)
        #expect(directory.totalUnreadCount == 700)
        clock.advance(by: .seconds(600))
        await quiet()
        #expect(await server.listLoads == 2)
    }

    @Test func aHoleBelowAnOwnMessageIsFilledToo() async {
        let directory = await directory()
        directory.applyMessage(channelID: channel, seq: Int64(await server.post()), own: false)
        // 11 and 12 were lost; 13 is the reader's own, sent from another device.
        _ = await server.post(2)
        directory.applyMessage(channelID: channel, seq: 13, own: true)
        #expect(directory.totalUnreadCount == 1)
        #expect(await advance(upTo: 5) { directory.totalUnreadCount == 3 })
        #expect(await server.listLoads == 2)
    }

    @Test func aFailedSettlingReloadIsTriedAgainEachTimeLater() async {
        let directory = await directory()
        await server.fail(.http, times: 3)
        directory.applyMessage(channelID: channel, seq: Int64(await server.post(3)), own: false)
        for (index, pause) in [2, 4, 8, 16].enumerated() {
            // Not the wait of the failed load for its other lists.
            #expect(await eventually { await directory.wantsReload && clock.waiting == 1 })
            clock.advance(by: .seconds(pause) - .milliseconds(1))
            #expect(clock.waiting == 1)
            // More messages do not hurry it.
            if index > 0 {
                directory.applyMessage(channelID: channel, seq: Int64(await server.post(2)), own: false)
                await quiet(rounds: 5)
                #expect(clock.waiting == 1)
            }
            #expect(await server.listLoads == index + 1)
            clock.advance(by: .milliseconds(1))
            #expect(await eventually { await server.listLoads == index + 2 })
        }
        let unread = await server.newest - 9
        #expect(await eventually { await directory.totalUnreadCount == unread })
    }

    /// An own message over unknown positions asks at once, but not while the list keeps failing.
    @Test func anOwnMessageDoesNotHurryAReloadThatFailed() async {
        let directory = await directory()
        await server.fail(.http, times: 1)
        _ = await server.post(2)
        directory.applyMessage(channelID: channel, seq: 12, own: true)
        #expect(await eventually { await server.listLoads == 2 })
        #expect(await eventually { clock.waiting == 1 })
        directory.applyMessage(channelID: channel, seq: 14, own: true)
        await quiet()
        #expect(await server.listLoads == 2)
        clock.advance(by: .seconds(2))
        #expect(await eventually { await directory.totalUnreadCount == 2 })
    }

    /// 10 and 11 were lost and 12 is the reader's own: the list on its way had counted none of them.
    @Test func aHoleHeardOfBeforeTheFirstListIsFilled() async {
        let directory = ChannelDirectory(
            client: client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
            clock: clock)
        let release = await server.hold(load: 1)
        let loading = Task { await directory.load(workspace: "team") }
        #expect(await eventually { await server.listLoads == 1 })
        _ = await server.post(2)
        directory.applyMessage(channelID: channel, seq: 12, own: true)
        await release.raise()
        #expect(await loading.value)
        #expect(directory.totalUnreadCount == 0)
        #expect(await advance(upTo: 5) { directory.totalUnreadCount == 2 })
        #expect(await server.listLoads == 2)
    }

    /// A replaced load may claim the lists are fresh only once the newer one has answered.
    @Test(arguments: [false, true]) func aReplacedLoadSaysWhetherTheListsAreFresh(newerFirst: Bool) async {
        let directory = await directory()
        let (older, newer) = (await server.hold(load: 2), await server.hold(load: 3))
        let first = Task { await directory.load(workspace: "team") }
        #expect(await eventually { await server.listLoads == 2 })
        let second = Task { await directory.load(workspace: "team") }
        #expect(await eventually { await server.listLoads == 3 })
        if newerFirst {
            await newer.raise()
            #expect(await second.value)
            await older.raise()
            #expect(await first.value)
        } else {
            await older.raise()
            #expect(await first.value == false)
            await newer.raise()
            #expect(await second.value)
        }
    }

    /// A refresh that fails leaves the same debt, whoever asked for it.
    @Test func aFailedRefreshIsMadeUpFor() async {
        let directory = await directory()
        _ = await server.post(4)
        await server.fail(.timeout, times: 1)
        #expect(await directory.load(workspace: "team") == false)
        #expect(await advance(upTo: 5) { directory.totalUnreadCount == 4 })
        #expect(await server.listLoads == 3)
    }

    /// Nothing is read, and both the lists and the catch-up wait for their next try, or need none. Only then may the clock
    /// go on: with a slow answer still out, the messages that come are in doubt and cost one more read.
    private func isAtRest(_ directory: ChannelDirectory, _ store: RealtimeStore) async -> Bool {
        await until { !directory.isReadingLists && clock.waiting == (store.state == .connected ? 0 : 2) }
    }

    @Test func tenMinutesOfTrafficWithAFailingListMakeNoStorm() async {
        let directory = await directory()
        let store = store(directory)
        _ = await server.post(20)
        await server.fail(.http, times: .max)
        await store.start()
        #expect(await eventually { await server.listLoads == 2 })
        #expect(await isAtRest(directory, store))
        for second in 1...600 {
            if second % 3 == 0 { await store.handle(arrives(await server.post())) }
            clock.advance(by: .seconds(1))
            guard await isAtRest(directory, store) else { return _ = Issue.record("no rest after \(second) s") }
        }
        let loads = await server.listLoads
        #expect(loads > 10)
        #expect(loads < 45)
        #expect(store.state == .syncing)

        await server.fail(.http, times: 0)
        for _ in 1...60 where store.state != .connected {
            clock.advance(by: .seconds(1))
            #expect(await isAtRest(directory, store))
        }
        #expect(store.state == .connected && directory.totalUnreadCount == 220)
        #expect(await server.listLoads == loads + 1)
        // Then nothing more is asked.
        clock.advance(by: .seconds(600))
        await quiet()
        #expect(await server.listLoads == loads + 1)
        await store.stop()
    }

    /// The server is back, but its answer is slow, and a message comes meanwhile: the answer may have counted it or not. The
    /// next try is long due by then, so one more read follows at once, and no other.
    @Test func aMessageDuringTheReadThatRecoversCostsOneMore() async {
        let directory = await directory()
        let store = store(directory)
        _ = await server.post(20)
        await server.fail(.http, times: 1)
        let release = await server.hold(load: 3)
        await store.start()
        #expect(await eventually { await server.listLoads == 2 })
        #expect(await isAtRest(directory, store))
        #expect(await advance(upTo: 5) { await server.listLoads == 3 })
        await store.handle(arrives(await server.post()))
        clock.advance(by: .seconds(60))
        await quiet()
        #expect(await server.listLoads == 3)
        await release.raise()
        #expect(await eventually { await server.listLoads == 4 })
        #expect(await until { store.state == .connected && directory.totalUnreadCount == 21 })
        clock.advance(by: .seconds(600))
        await quiet()
        #expect(await server.listLoads == 4)
        await store.stop()
    }
}
