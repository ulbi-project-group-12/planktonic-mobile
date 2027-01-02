import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"
private let readPath = "/api/channels/\(channel)/read"

private func message(_ seq: Int) -> String {
    #"{"id":"0190f5c4-0000-7000-9000-00000000000\#(seq)","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"key-\#(seq)","body":"hello","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}"#
}

private struct Refused: Error {}

/// No network, and how many requests met that.
private actor NoNetwork: ClientTransport {
    private(set) var asked = 0

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        asked += 1
        throw URLError(.notConnectedToInternet)
    }
}

/// A tracker read to 4 whose server answers as `answer` does, and when each mark went out.
@MainActor
private final class Marks {
    struct Mark: Equatable {
        let second: Double
        let seq: Int64
    }

    let clock = ManualClock()
    var answer: @MainActor (Int64) async throws -> Void = { _ in throw Refused() }
    private(set) var sent: [Mark] = []
    private(set) var tracker: ChannelReadTracker!
    private let start: ContinuousClock.Instant
    var seqs: [Int64] { sent.map(\.seq) }
    var seconds: [Double] { sent.map(\.second) }

    init(sendPause: Duration = .milliseconds(500), canRetry: @escaping @MainActor (any Error) -> Bool = { _ in true }) {
        start = clock.now
        tracker = ChannelReadTracker(
            active: true, readThroughSeq: 4, dwellPause: .seconds(1), sendPause: sendPause, clock: clock,
            send: { [weak self] seq in
                guard let self else { return }
                self.sent.append(Mark(second: (self.clock.now - self.start) / .seconds(1), seq: seq))
                try await self.answer(seq)
            },
            canRetry: canRetry)
    }

    /// Runs the clock on, half a second at a time.
    func pass(_ seconds: Double) async {
        await quiet(rounds: 2)
        for _ in 0..<Int(seconds * 2) {
            clock.advance(by: .milliseconds(500))
            await quiet(rounds: 2)
        }
    }

    func works() { answer = { _ in } }
    func fails() { answer = { _ in throw Refused() } }
}

/// UL-838: a growing pause between the attempts of a read mark that failed.
@MainActor
struct ReadMarkRetryTests {
    // MARK: the pause

    @Test func aNewPositionDoesNotSkipThePause() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        marks.tracker.noteOwn(seq: 6)
        await marks.pass(1.5)
        #expect(marks.sent == [.init(second: 0, seq: 5)])
        await marks.pass(0.5)
        #expect(marks.sent == [.init(second: 0, seq: 5), .init(second: 2, seq: 6)])
    }

    @Test func aRefusedMarkWaitsTwoSecondsThenFourUpToThirty() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        // A busy channel: something new is read all the time.
        for seq in Int64(6)...97 {
            await marks.pass(1)
            marks.tracker.noteOwn(seq: seq)
        }
        #expect(marks.seconds == [0, 2, 6, 14, 30, 60, 90])
    }

    @Test func aFailedMarkIsRepeatedWithoutAnyEvent() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        marks.works()
        await marks.pass(2)
        #expect(marks.seqs == [5, 5])
        await marks.pass(40)
        #expect(marks.seqs == [5, 5])
    }

    @Test func positionsReadDuringThePauseGoOutAsOneFurthestMark() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        marks.works()
        for seq in Int64(6)...8 { marks.tracker.noteOwn(seq: seq) }
        // On screen beyond a row nobody has seen: never part of the mark.
        marks.tracker.update(seq: 10, onScreen: true)
        await marks.pass(40)
        #expect(marks.seqs == [5, 8])
    }

    /// The pause after a failure and the one between two marks end at the same moment.
    @Test func twoPausesThatEndTogetherSendOneMark() async {
        let marks = Marks(sendPause: ChannelReadTracker.markRetry)
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        #expect(marks.clock.waiting == 2)
        marks.tracker.noteOwn(seq: 6)
        // The second attempt has no answer yet, so nothing but these two pauses could send again.
        marks.answer = { _ in try await Task.sleep(for: .seconds(60)) }
        marks.clock.advance(by: ChannelReadTracker.markRetry)
        await marks.pass(10)
        #expect(marks.seqs == [5, 6])
    }

    @Test func aMarkThatGetsThroughResetsThePause() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(2)
        marks.works()
        await marks.pass(4)
        #expect(marks.seconds == [0, 2, 6])

        marks.fails()
        await marks.pass(4)
        marks.tracker.noteOwn(seq: 6)
        await marks.pass(2)
        #expect(marks.seconds == [0, 2, 6, 10, 12])
    }

    @Test func aLateAnswerOfAnOlderMarkDoesNotReset() async {
        let marks = Marks()
        let late = Flag()
        marks.answer = { seq in
            guard seq == 5 else { throw Refused() }
            await late.untilRaised()
        }
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        marks.tracker.noteOwn(seq: 6)
        // 6 goes out at 0.5 and fails; 5 gets through in the middle of the pause.
        await marks.pass(1)
        await late.raise()
        await quiet(rounds: 10)
        await marks.pass(9)
        #expect(
            marks.sent == [
                .init(second: 0, seq: 5), .init(second: 0.5, seq: 6), .init(second: 2.5, seq: 6),
                .init(second: 6.5, seq: 6),
            ])
    }

    @Test func aLateFailureOfAnOlderMarkChangesNothing() async {
        let marks = Marks()
        let (late, newer) = (Flag(), Flag())
        marks.answer = { seq in
            guard seq == 5 else { return await newer.untilRaised() }
            await late.untilRaised()
            throw Refused()
        }
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        marks.tracker.noteOwn(seq: 6)
        await marks.pass(1)
        // 6 is still under way, and takes 5 with it.
        await late.raise()
        await quiet(rounds: 10)
        await marks.pass(5)
        #expect(marks.seqs == [5, 6])
        await newer.raise()
        await marks.pass(5)
        #expect(marks.seqs == [5, 6])
    }

    @Test func aReconnectSendsAtOnceAndStartsFromTwoSeconds() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(7)
        marks.tracker.retryFailed()
        // Nothing of the pause that was running is left: it would have ended at 14.
        await marks.pass(7.5)
        #expect(marks.seconds == [0, 2, 6, 7, 9, 13])
    }

    @Test func aRefusalForGoodIsNotRepeatedByTheTimer() async {
        let marks = Marks(canRetry: { _ in false })
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(1)
        // A further position is worth asking for, after the same pause.
        marks.tracker.noteOwn(seq: 6)
        await marks.pass(0.5)
        #expect(marks.seqs == [5])
        await marks.pass(0.5)
        #expect(marks.seqs == [5, 6])

        await marks.pass(40)
        marks.tracker.setActive(false)
        marks.tracker.setActive(true)
        await marks.pass(1)
        #expect(marks.seqs == [5, 6])

        marks.tracker.retryFailed()
        await marks.pass(0)
        #expect(marks.seqs == [5, 6, 6])
    }

    // MARK: another device

    @Test func aMarkFromAnotherDeviceEndsTheWaiting() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(3)
        marks.tracker.setReadThrough(5)
        await marks.pass(17)
        #expect(marks.seqs == [5, 5])
        // And the next failure starts from the short pause.
        marks.tracker.noteOwn(seq: 6)
        await marks.pass(2)
        #expect(marks.seconds == [0, 2, 20, 22])
    }

    @Test func whatWasReadBeyondAnotherDevicesMarkIsStillSent() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        marks.tracker.noteOwn(seq: 6)
        await marks.pass(1)
        marks.works()
        marks.tracker.setReadThrough(5)
        await marks.pass(10)
        #expect(marks.sent == [.init(second: 0, seq: 5), .init(second: 1, seq: 6)])
    }

    @Test func anOldPointerToldAgainDoesNotEndThePause() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        marks.tracker.setReadThrough(4)
        await marks.pass(1.5)
        #expect(marks.seqs == [5])
    }

    @Test func aMarkThatFailsThoughTheServerHasItStartsNoPause() async {
        let marks = Marks()
        let lost = Flag()
        marks.answer = { _ in
            await lost.untilRaised()
            throw Refused()
        }
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(1)
        marks.tracker.setReadThrough(5)
        await lost.raise()
        await quiet(rounds: 10)
        marks.works()
        marks.tracker.noteOwn(seq: 6)
        await marks.pass(0)
        #expect(marks.sent == [.init(second: 0, seq: 5), .init(second: 1, seq: 6)])
    }

    // MARK: the reader goes and comes back

    @Test func coveringAndUncoveringTheFeedDoesNotSkipThePause() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        marks.tracker.noteOwn(seq: 6)
        for _ in 1...3 {
            await marks.pass(0.5)
            marks.tracker.setActive(false)
            marks.tracker.setActive(true)
        }
        await marks.pass(0)
        #expect(marks.seqs == [5])
        await marks.pass(0.5)
        #expect(marks.seqs == [5, 6])
    }

    @Test func whatWasReadBeforeLeavingTheAppGoesOutOnceWhenThePauseEnds() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        marks.tracker.noteOwn(seq: 6)
        marks.tracker.setActive(false)
        await marks.pass(40)
        // One attempt with nobody there, no loop in the background.
        #expect(marks.sent == [.init(second: 0, seq: 5), .init(second: 2, seq: 6)])

        marks.works()
        marks.tracker.setActive(true)
        await marks.pass(0)
        #expect(marks.seqs == [5, 6, 6])
    }

    /// Another device marks what waited, so the one attempt is not kept for a message that comes later.
    @Test(arguments: [Int64(6), 7]) func anotherDevicesMarkWhileAwayUsesUpTheLastAttempt(marked: Int64) async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        marks.tracker.noteOwn(seq: 6)
        marks.tracker.setActive(false)
        await marks.pass(1)
        marks.tracker.setReadThrough(marked)
        marks.works()
        marks.tracker.noteOwn(seq: marked + 1)
        await marks.pass(10)
        #expect(marks.seqs == [5])
        marks.tracker.setActive(true)
        await marks.pass(0)
        #expect(marks.seqs == [5, marked + 1])
    }

    /// It marks only a part: the rest still has its attempt.
    @Test func anotherDevicesMarkOfAPartLeavesTheLastAttempt() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(0)
        marks.tracker.noteOwn(seq: 6)
        marks.tracker.setActive(false)
        marks.tracker.setReadThrough(5)
        await marks.pass(10)
        #expect(marks.sent == [.init(second: 0, seq: 5), .init(second: 0.5, seq: 6)])
    }

    @Test func aMarkThatFailsWhileTheReaderIsAwayIsNotRepeatedThere() async {
        let marks = Marks()
        marks.works()
        marks.tracker.noteOwn(seq: 5)
        marks.tracker.noteOwn(seq: 6)
        await marks.pass(0)
        marks.tracker.noteOwn(seq: 7)
        marks.fails()
        marks.tracker.setActive(false)
        await marks.pass(40)
        #expect(marks.seqs.last == 7)
        #expect(marks.seqs.count { $0 == 7 } == 1)
    }

    /// The reader left the channel: one attempt at once, then only an event asks again.
    @Test func leavingTheChannelTriesOnceAndNoMore() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(1)
        marks.tracker.leave()
        marks.tracker.leave()
        await marks.pass(40)
        #expect(marks.seconds == [0, 1])

        marks.tracker.retryFailed()
        await marks.pass(20)
        #expect(marks.seqs.count == 3)

        marks.works()
        marks.tracker.beginVisit()
        await marks.pass(10)
        #expect(marks.seqs == [5, 5, 5, 5])
    }

    @Test func aMarkUnderWayWhenTheReaderLeavesIsRepeatedOnce() async {
        let marks = Marks()
        let gate = Flag()
        marks.answer = { _ in
            await gate.untilRaised()
            throw Refused()
        }
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(1)
        marks.tracker.leave()
        await gate.raise()
        await quiet(rounds: 10)
        await marks.pass(40)
        #expect(marks.seqs == [5, 5])
    }

    /// A rotation: the pause goes on, and so does what is owed, even for rows no longer on screen.
    @Test func aNewVisitWithoutLeavingKeepsThePauseAndWhatIsOwed() async {
        let marks = Marks()
        marks.tracker.update(seq: 5, onScreen: true)
        marks.tracker.update(seq: 6, onScreen: true)
        await marks.pass(1)
        marks.tracker.noteOwn(seq: 7)
        for seq in Int64(5)...6 { marks.tracker.update(seq: seq, onScreen: false) }
        marks.works()
        marks.tracker.beginVisit()
        await marks.pass(1.5)
        #expect(marks.sent == [.init(second: 1, seq: 5)])
        await marks.pass(10)
        #expect(marks.sent == [.init(second: 1, seq: 5), .init(second: 3, seq: 7)])
    }

    @Test func aRowAlreadySeenForASecondIsNotTimedAgainAfterAFailedMark() async {
        let marks = Marks()
        marks.tracker.update(seq: 5, onScreen: true)
        await marks.pass(0.5)
        marks.tracker.update(seq: 6, onScreen: true)
        // 5 fails at 1, 6 has had its second at 1.5.
        await marks.pass(1)
        marks.works()
        marks.tracker.update(seq: 6, onScreen: false)
        marks.tracker.update(seq: 6, onScreen: true)
        await marks.pass(1.5)
        #expect(marks.sent == [.init(second: 1, seq: 5), .init(second: 3, seq: 6)])
    }

    // MARK: the end

    @Test func disposeStopsThePauseAndSaysWhatIsOwed() async {
        let marks = Marks()
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(1)
        marks.tracker.noteOwn(seq: 6)
        #expect(marks.clock.waiting == 1)
        #expect(marks.tracker.dispose() == 6)
        #expect(marks.tracker.dispose() == nil)
        #expect(marks.clock.waiting == 0)
        marks.tracker.retryFailed()
        marks.tracker.leave()
        marks.tracker.beginVisit()
        await marks.pass(40)
        #expect(marks.seqs == [5])
    }

    @Test func aMarkThatFailsAfterDisposeStartsNoPause() async {
        let marks = Marks()
        let gate = Flag()
        marks.answer = { _ in
            await gate.untilRaised()
            throw Refused()
        }
        marks.tracker.noteOwn(seq: 5)
        await marks.pass(1)
        // Its answer may never come: it still counts as owed.
        #expect(marks.tracker.dispose() == 5)
        await gate.raise()
        await quiet(rounds: 10)
        #expect(marks.clock.waiting == 0)
        await marks.pass(10)
        #expect(marks.seqs == [5])
    }
}

private let window = MessageFeed.ReadingScreen(window: UUID())

extension MessageFeed {
    /// The feed on its only screen.
    func setReadingActive(_ active: Bool) { setReadingActive(active, on: window) }

    /// It is in front unless the test said otherwise.
    func noteVisible(seq: Int64) {
        inFront()
        noteVisible(seq: seq, on: window)
    }

    func noteHidden(seq: Int64) { noteHidden(seq: seq, on: window) }

    func noteRow(_ message: FeedMessage, shown: Bool) {
        inFront()
        noteRow(message, shown: shown, on: window)
    }

    func newerRowAppeared() async { await newerRowAppeared(on: window) }

    /// The screen scrolls to the newest row.
    func followEnd() { followEnd(on: window) }

    private func inFront() {
        if readingScreens[window] == nil { setReadingActive(true) }
    }
}

/// The same through the feed, the directory and the socket, with one server for all of them.
@MainActor
struct ReadMarkRetryFeedTests {
    private actor Server {
        private let clock: ManualClock
        init(_ clock: ManualClock) { self.clock = clock }

        /// What a mark is answered with.
        var status = 503
        var listed = true
        /// Pages fail before that moment.
        private var pagesFrom: ContinuousClock.Instant?
        private(set) var marks: [(seq: String, at: ContinuousClock.Instant)] = []
        var count: Int { marks.count }

        private var refusal = #"{"message":"no"}"#
        func answerMarks(_ status: Int, _ body: String? = nil) { (self.status, refusal) = (status, body ?? refusal) }
        func list(_ listed: Bool) { self.listed = listed }
        func failPages(until end: ContinuousClock.Instant) { pagesFrom = end }
        func forget() { marks = [] }

        func answer(_ path: String, _ body: String) -> (Int, String) {
            if path == readPath {
                let seq = body.firstMatch(of: /"seq":"(\d+)"/).map { String($0.output.1) } ?? "0"
                marks.append((seq, clock.now))
                guard status == 200 else { return (status, refusal) }
                return (200, #"{"channelId":"\#(channel)","lastReadSeq":"\#(seq)","unreadCount":0,"mentionCount":0}"#)
            }
            if path.hasSuffix("/projects") {
                return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
            }
            if path == "/api/workspaces/team/projects/BE/channels", listed {
                return (200, #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"4","unreadCount":3,"mentionCount":0}]"#)
            }
            if path.contains("/messages") {
                if let pagesFrom, clock.now < pagesFrom { return (503, refusal) }
                let rows = path.contains("afterSeq") ? "" : (1...7).map(message).joined(separator: ",")
                return (200, #"{"messages":[\#(rows)],"hasMore":false}"#)
            }
            if path.hasSuffix("/pins") { return (200, #"{"pins":[]}"#) }
            if path.hasSuffix("/members") {
                return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
            }
            if path.hasPrefix("/api/workspaces/") { return (200, "[]") }
            return (503, refusal)
        }
    }

    private let server: Server
    private let clock = ManualClock()
    private let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    private let directory: ChannelDirectory
    private let store: RealtimeStore

    init() {
        let clock = clock
        let server = Server(clock)
        self.server = server
        let transport = ScriptedTransport { path, _, body in await server.answer(path, body) }
        directory = ChannelDirectory(client: client(transport, tokens), clock: clock)
        store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory,
            connector: FakeConnector([acceptingSocket()]),
            clock: TestSocketClock(
                wait: { _ in
                    // A second between two tries of the catch-up, on the feed's clock.
                    await quiet(rounds: 4)
                    clock.advance(by: .seconds(1))
                    await quiet(rounds: 4)
                },
                silence: { _ in try await Task.sleep(for: .seconds(3600)) }, jitter: { 0 }),
            currentUserID: { ada }, token: { "a1" }, refreshToken: {})
    }

    private func pass(_ seconds: Int) async {
        for _ in 0..<seconds {
            await quiet(rounds: 3)
            clock.advance(by: .seconds(1))
        }
        await quiet(rounds: 4)
    }

    /// The channel is open, 5 was on screen for a second and its mark has just failed.
    private func failedMark() async throws -> MessageFeed {
        await directory.load(workspace: "team")
        let feed = try #require(directory.feed(for: channel, authorID: ada))
        await feed.beginVisit(unread: directory.unread(for: channel))
        await read(5, feed)
        #expect(await eventually { await server.count == 1 })
        await quiet(rounds: 10)
        return feed
    }

    /// [seq] was on screen for its second.
    private func read(_ seq: Int64, _ feed: MessageFeed) async {
        feed.noteVisible(seq: seq)
        await feed.completeMarkWait(seq)
    }

    @Test(arguments: [500, 503, 401, 408, 429]) func anAnswerThatMayChangeIsAskedForAgain(status: Int) async throws {
        await server.answerMarks(status)
        _ = try await failedMark()
        // A 401 is repeated by nobody else: the refresh fails as well here.
        await server.forget()
        await pass(1)
        #expect(await server.count == 0)
        await pass(1)
        #expect(await server.count == 1)
    }

    /// A proxy or a deploy answers so (UL-1099).
    @Test(arguments: [403, 404]) func anAnswerWithoutACodeIsAskedForAgain(status: Int) async throws {
        await server.answerMarks(status, "<html></html>")
        let feed = try await failedMark()
        await pass(2)
        #expect(await server.count == 2 && !feed.isClosed)
    }

    @Test(arguments: [400, 403, 404, 409, 422]) func aRefusalIsNotAskedForAgain(status: Int) async throws {
        await server.answerMarks(status)
        let feed = try await failedMark()
        await pass(40)
        #expect(await server.count == 1)
        feed.retryVisibleReads()
        await pass(1)
        #expect(await server.count == 2)
    }

    @Test func aMarkWithoutANetworkIsAskedForAgain() async {
        let network = NoNetwork()
        let failing: Client = client(network, tokens)
        let feed = MessageFeed(
            client: failing, workspaceSlug: "team", channelID: channel, authorID: ada,
            unread: ChannelUnread(lastReadSeq: 4, unreadCount: 1), clock: clock)
        await read(5, feed)
        #expect(await eventually { await network.asked == 1 })
        await pass(1)
        #expect(await network.asked == 1)
        await pass(1)
        #expect(await network.asked == 2)
    }

    @Test(arguments: [false, true])
    func comingBackToTheAppSendsAtOnceAndStartsFromTwoSeconds(windowFirst: Bool) async throws {
        let feed = try await failedMark()
        await pass(7)
        #expect(await server.count == 3)
        feed.setReadingActive(false)
        // The app and its window say it in either order.
        if windowFirst { feed.setReadingActive(true) }
        directory.noteAppReturned()
        if !windowFirst { feed.setReadingActive(true) }
        await pass(0)
        #expect(await server.count == 4)
        await pass(1)
        #expect(await server.count == 4)
        await pass(1)
        #expect(await server.count == 5)
    }

    @Test func aClosedSheetDoesNotEndThePause() async throws {
        let feed = try await failedMark()
        await pass(1)
        feed.setReadingActive(false)
        feed.setReadingActive(true)
        await quiet(rounds: 10)
        #expect(await server.count == 1)
        await pass(1)
        #expect(await server.count == 2)
    }

    /// The app comes back with the sheet still open: the mark waits for the sheet, not for the pause.
    @Test func theReturnUnderASheetEndsThePauseForWhenItCloses() async throws {
        let feed = try await failedMark()
        await pass(3)
        #expect(await server.count == 2)
        feed.setReadingActive(false)
        directory.noteAppReturned()
        await pass(10)
        #expect(await server.count == 2)
        feed.setReadingActive(true)
        await quiet(rounds: 10)
        #expect(await server.count == 3)
    }

    /// The channel is open in two windows. One of them goes to the back and returns: the app never left.
    @Test func anotherWindowsReturnDoesNotEndThePause() async throws {
        let feed = try await failedMark()
        let second = MessageFeed.ReadingScreen(window: UUID())
        feed.setReadingActive(true)
        feed.setReadingActive(true, on: second)
        await pass(1)
        feed.setReadingActive(false, on: second)
        feed.setReadingActive(true, on: second)
        await quiet(rounds: 10)
        #expect(await server.count == 1)
        await pass(1)
        #expect(await server.count == 2)
    }

    /// A second window in the back does not stop the one in front.
    @Test func aWindowInTheBackLeavesTheOtherRetrying() async throws {
        let feed = try await failedMark()
        feed.setReadingActive(true)
        feed.setReadingActive(false, on: MessageFeed.ReadingScreen(window: UUID()))
        await pass(14)
        #expect(await server.count == 4)
    }

    enum WindowGone: CaseIterable { case screen, scene }

    /// The second window went to the back before it closed: the first one still shows the channel.
    @Test(arguments: WindowGone.allCases) func aWindowThatClosedInTheBackLeavesTheOtherRetrying(gone: WindowGone) async throws {
        let feed = try await failedMark()
        let id = UUID()
        let second = MessageFeed.ReadingScreen(window: id)
        feed.setReadingActive(true)
        feed.setReadingActive(true, on: second)
        feed.setReadingActive(false, on: second)
        switch gone {
        case .screen: feed.readingEnded(on: second)
        case .scene: directory.windowClosed(id)
        }
        await pass(14)
        #expect(await server.count == 4)
    }

    /// The window in front closes, and the one left is in the back: one attempt, no loop.
    @Test(arguments: WindowGone.allCases) func theLastWindowInFrontThatClosesEndsTheReading(gone: WindowGone) async throws {
        let feed = try await failedMark()
        let id = UUID()
        let front = MessageFeed.ReadingScreen(window: id)
        feed.setReadingActive(true, on: front)
        feed.setReadingActive(false)
        switch gone {
        case .screen: feed.readingEnded(on: front)
        case .scene: directory.windowClosed(id)
        }
        await pass(40)
        #expect(await server.count == 2)
    }

    /// A channel left earlier is nobody's return.
    @Test func theReturnToTheAppDoesNotAskForAChannelThatWasLeft() async throws {
        let feed = try await failedMark()
        feed.endVisit()
        await pass(5)
        #expect(await server.count == 2)
        directory.noteAppReturned()
        await pass(5)
        #expect(await server.count == 2)
    }

    /// Two windows show the channel: one of them closing is not the reader leaving it.
    @Test func aSecondWindowThatClosesDoesNotEndThePause() async throws {
        let feed = try await failedMark()
        await feed.beginVisit(unread: nil)
        feed.endVisit()
        await quiet(rounds: 10)
        #expect(await server.count == 1)
        await pass(3)
        #expect(await server.count == 2)
        feed.endVisit()
        await quiet(rounds: 10)
        #expect(await server.count == 3)
        await pass(40)
        #expect(await server.count == 3)
    }

    /// Its view said nothing, said that only the screen went, or says so late: one exit attempt.
    @Test(arguments: [nil, false, true] as [Bool?])
    func theOnlyWindowThatClosesLeavesTheChannel(viewLate: Bool?) async throws {
        let feed = try await failedMark()
        await pass(1)
        let screen = MessageFeed.ReadingScreen(window: UUID())
        await feed.beginVisit(unread: nil, on: screen)
        feed.endVisit()
        feed.setReadingActive(true, on: screen)
        if viewLate == false { feed.endVisit(leaving: false, on: screen) }
        directory.windowClosed(screen.window)
        if viewLate == true { feed.endVisit(leaving: false, on: screen) }
        await quiet(rounds: 10)
        #expect(await server.count == 2)
        await pass(40)
        #expect(await server.count == 2)
        // The next visit starts at once.
        await feed.beginVisit(unread: nil, on: MessageFeed.ReadingScreen(window: UUID()))
        await quiet(rounds: 10)
        #expect(await server.count == 3)
    }

    /// The other window shows the channel, or something covers it there: nobody left.
    @Test(arguments: [false, true]) func aClosedWindowDoesNotEndTheVisitOfAnother(covered: Bool) async throws {
        let feed = try await failedMark()
        await pass(1)
        let (closing, other) = (
            MessageFeed.ReadingScreen(window: UUID()), MessageFeed.ReadingScreen(window: UUID()))
        for screen in [closing, other] {
            await feed.beginVisit(unread: nil, on: screen)
            feed.setReadingActive(true, on: screen)
        }
        feed.endVisit()
        if covered { feed.endVisit(leaving: false, on: other) }
        directory.windowClosed(closing.window)
        feed.endVisit(leaving: true, on: closing)
        await quiet(rounds: 10)
        #expect(await server.count == 1)
        await pass(1)
        #expect(await server.count == 2)
    }

    /// A rotation's old screen is forgotten: the channel is then left as usual when its window closes.
    @Test func aRotatedWindowThatClosesDoesNotHoldTheChannel() async throws {
        let feed = try await failedMark()
        await pass(1)
        let window = UUID()
        let (old, new, other) = (
            MessageFeed.ReadingScreen(window: window), MessageFeed.ReadingScreen(window: window),
            MessageFeed.ReadingScreen(window: UUID()))
        for screen in [old, other] { await feed.beginVisit(unread: nil, on: screen) }
        feed.endVisit()
        feed.endVisit(leaving: false, on: old)
        await feed.beginVisit(unread: nil, on: new)
        feed.endVisit(on: new)
        #expect(await server.count == 1)
        directory.windowClosed(other.window)
        await quiet(rounds: 10)
        #expect(await server.count == 2)
    }

    /// The same when the new screen came before the old one went: the old one's record stays behind
    /// until its window leaves the channel (UL-942).
    @Test func aRotatedWindowThatLeavesDoesNotHoldTheChannel() async throws {
        let feed = try await failedMark()
        await pass(1)
        let window = UUID()
        let (old, new, other) = (
            MessageFeed.ReadingScreen(window: window), MessageFeed.ReadingScreen(window: window),
            MessageFeed.ReadingScreen(window: UUID()))
        for screen in [old, other, new] { await feed.beginVisit(unread: nil, on: screen) }
        feed.endVisit()
        feed.endVisit(leaving: false, on: old)
        feed.endVisit(on: new)
        #expect(await server.count == 1)
        directory.windowClosed(other.window)
        await quiet(rounds: 10)
        #expect(await server.count == 2)
    }

    /// Another tab and back, with and without a thread over the feed (UL-599): the reader left, so the
    /// mark gets its extra try, and the way back is a new visit with its own retries (UL-838).
    @Test(arguments: [false, true]) func aFailedMarkIsRetriedAfterATabSwitch(underThread: Bool) async throws {
        let feed = try await failedMark()
        await pass(1)
        let screen = MessageFeed.ReadingScreen(window: UUID())
        await feed.beginVisit(unread: nil, on: screen)
        feed.endVisit()
        feed.setReadingActive(true, on: screen)
        if underThread {
            feed.endVisit(leaving: false, on: screen)
            feed.leftUnderThread(in: screen.window)
        } else {
            feed.endVisit(leaving: true, on: screen)
        }
        await quiet(rounds: 10)
        #expect(await server.count == 2)
        await pass(40)
        #expect(await server.count == 2)
        #expect(await !feed.returnToVisit(unread: nil, on: screen))
        await quiet(rounds: 10)
        #expect(await server.count == 3)
        // And again by itself.
        await pass(10)
        #expect(await server.count > 3)
    }

    /// The other window left the channel; here a thread stands over it.
    @Test func aWindowThatLeavesDoesNotLeaveForOneUnderAThread() async throws {
        let feed = try await failedMark()
        await pass(1)
        let (leaving, covered) = (
            MessageFeed.ReadingScreen(window: UUID()), MessageFeed.ReadingScreen(window: UUID()))
        for screen in [leaving, covered] { await feed.beginVisit(unread: nil, on: screen) }
        feed.endVisit()
        feed.endVisit(leaving: false, on: covered)
        feed.endVisit(leaving: true, on: leaving)
        await quiet(rounds: 10)
        #expect(await server.count == 1)
        #expect(await feed.returnToVisit(unread: nil, on: covered))
        await pass(1)
        #expect(await server.count == 2)
    }

    /// A full-screen cover takes the feed's view away, but the channel stays open.
    @Test func theReturnToTheAppEndsThePauseUnderACover() async throws {
        let feed = try await failedMark()
        await pass(1)
        feed.endVisit(leaving: false)
        directory.noteAppReturned()
        await quiet(rounds: 10)
        #expect(await server.count == 2)
    }

    @Test(arguments: [false, true]) func aRotationKeepsThePause(newScreenFirst: Bool) async throws {
        let feed = try await failedMark()
        await read(6, feed)
        if newScreenFirst {
            await feed.beginVisit(unread: nil)
            feed.endVisit(leaving: false)
        } else {
            feed.endVisit(leaving: false)
            await feed.beginVisit(unread: nil)
        }
        await pass(1)
        #expect(await server.count == 1)
        await server.answerMarks(200)
        await pass(40)
        #expect(await server.marks.map(\.seq) == ["5", "6"])
        #expect(feed.lastReadSeq == 6)
    }

    @Test func aChannelMissingFromTheListsIsNotAskedForUntilItIsBack() async throws {
        let feed = try await failedMark()
        await server.list(false)
        await directory.load(workspace: "team")
        #expect(!feed.canSend)
        await pass(40)
        #expect(await server.count == 1)
        // The feed's own refusal is final too: no pause goes on for a channel that is not there.
        #expect(clock.waiting == 0)
        await server.answerMarks(200)
        await server.list(true)
        await directory.load(workspace: "team")
        #expect(await eventually { await server.count == 2 })
    }

    @Test func triesOfOneCatchUpDoNotEndThePauseEachTime() async throws {
        let start = clock.now
        _ = try await failedMark()
        await server.failPages(until: start + .seconds(10))
        await pass(1)
        await store.start()
        #expect(await eventually { await MainActor.run { store.state == .connected } })
        await quiet(rounds: 10)
        let seconds = await server.marks.map { ($0.at - start) / .seconds(1) }
        // The first one; at the connection; after pauses of 2 and 4 seconds; when the server answers.
        #expect(seconds == [0, 1, 3, 7, 10])
        await store.stop()
    }

    // MARK: the end of the feed

    @Test(arguments: [false, true]) func anotherWorkspaceSendsTheMarkThatWaits(leftFirst: Bool) async throws {
        let feed = try await failedMark()
        await read(6, feed)
        #expect(await server.count == 1)
        await server.answerMarks(200)
        // The screen goes before or after the directory drops the feed.
        if leftFirst { feed.endVisit() }
        await directory.load(workspace: "other")
        if !leftFirst { feed.endVisit() }
        #expect(await eventually { await server.count >= 2 })
        await pass(40)
        #expect(Set(await server.marks.dropFirst().map(\.seq)) == ["6"])
        #expect(await server.count <= (leftFirst ? 3 : 2))
        // The answer says nothing to the feed that ended.
        if !leftFirst { #expect(feed.lastReadSeq == 4) }
    }

    @Test func anotherWorkspaceGetsNoSecondAttempt() async throws {
        let feed = try await failedMark()
        await directory.load(workspace: "other")
        feed.endVisit()
        await pass(40)
        #expect(await server.count == 2)
    }

    enum NextSignIn: CaseIterable { case nobody, somebodyElse }

    /// The sign-in ends during the pause: nothing goes out, neither by the pause nor by the feed's end.
    @Test(arguments: NextSignIn.allCases, [false, true])
    func theEndOfTheSignInSendsNothingLater(next: NextSignIn, switches: Bool) async throws {
        let feed = try await failedMark()
        await read(6, feed)
        tokens.save(next == .nobody ? nil : SessionTokens(accessToken: "b1", refreshToken: "s1"))
        await pass(5)
        if switches { await directory.load(workspace: "other") } else { directory.reset() }
        feed.endVisit()
        feed.setReadingActive(false)
        feed.setReadingActive(true)
        await pass(40)
        #expect(await server.count == 1)
    }

    /// Lost by the event, or dropped by the directory itself, as when the reader leaves a group.
    @Test(arguments: [false, true]) func aLostChannelGetsNoLastMark(byEvent: Bool) async throws {
        let feed = try await failedMark()
        if byEvent {
            await store.handle(SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(channel)"]}]"#)!)
        } else {
            directory.forget(channels: [channel])
        }
        feed.endVisit()
        await pass(40)
        #expect(await server.count == 1)
    }
}

/// Several windows show one channel: a message is read only where the reader sees it.
@MainActor
struct ReadingScreensTests {
    private let clock = ManualClock()
    private let transport = ScriptedTransport { path, _, body in
        guard path == readPath else {
            return (200, #"{"messages":[\#((1...5).map(message).joined(separator: ","))],"hasMore":false}"#)
        }
        let seq = body.firstMatch(of: /"seq":"(\d+)"/).map { String($0.output.1) } ?? "0"
        return (200, #"{"channelId":"\#(channel)","lastReadSeq":"\#(seq)","unreadCount":0,"mentionCount":0}"#)
    }
    private let feed: MessageFeed
    private let first = MessageFeed.ReadingScreen(window: UUID())
    private let second = MessageFeed.ReadingScreen(window: UUID())

    init() {
        feed = MessageFeed(
            client: client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
            workspaceSlug: "team", channelID: channel, authorID: ada,
            unread: ChannelUnread(lastReadSeq: 4, unreadCount: 1), clock: clock)
    }

    /// Runs the clock on, half a second at a time.
    private func pass(_ seconds: Double) async {
        for _ in 0..<Int(seconds * 2) {
            await quiet(rounds: 2)
            clock.advance(by: .milliseconds(500))
        }
        await quiet(rounds: 4)
    }

    /// The first window is in front, scrolled up; only the second one, under a sheet or in the back,
    /// has the new row.
    @Test(arguments: [false, true]) func aRowOnlyAnUnseenWindowShowsIsNotRead(unseenLast: Bool) async {
        if !unseenLast { feed.setReadingActive(false, on: second) }
        feed.setReadingActive(true, on: first)
        if unseenLast { feed.setReadingActive(false, on: second) }
        feed.noteVisible(seq: 5, on: second)
        await pass(5)
        #expect(feed.readThroughSeq == 4)
        // The sheet closes, or the window comes to the front: now its second begins.
        feed.setReadingActive(true, on: second)
        await pass(0.5)
        #expect(feed.readThroughSeq == 4)
        await pass(0.5)
        #expect(feed.readThroughSeq == 5)
        #expect(await transport.count(readPath) == 1)
    }

    /// A visit that begins meanwhile does not take the unseen row either.
    @Test func aNewVisitDoesNotCountWhatAnUnseenWindowShows() async {
        feed.setReadingActive(true, on: first)
        feed.setReadingActive(false, on: second)
        feed.noteVisible(seq: 5, on: second)
        await feed.beginVisit(unread: nil)
        await pass(5)
        #expect(feed.readThroughSeq == 4)
    }

    /// The window is covered in the middle of the second.
    @Test func aRowWhoseWindowIsCoveredStopsCounting() async {
        feed.setReadingActive(true, on: first)
        feed.setReadingActive(true, on: second)
        feed.noteVisible(seq: 5, on: second)
        await pass(0.5)
        feed.setReadingActive(false, on: second)
        await pass(5)
        #expect(feed.readThroughSeq == 4)
    }

    @Test(arguments: [false, true]) func aWindowThatClosedTakesItsRowsAlong(sceneEnds: Bool) async {
        feed.setReadingActive(true, on: first)
        feed.setReadingActive(true, on: second)
        feed.noteVisible(seq: 5, on: second)
        await pass(0.5)
        if sceneEnds { feed.windowClosed(second.window) } else { feed.readingEnded(on: second) }
        #expect(feed.visibleSeqs.isEmpty)
        // A row reports late.
        feed.noteHidden(seq: 5, on: second)
        await pass(5)
        #expect(feed.readThroughSeq == 4)
        // A new visit takes only what is seen.
        await feed.beginVisit(unread: nil)
        await pass(5)
        #expect(feed.readThroughSeq == 4)
    }

    enum Leaving: CaseIterable { case covered, scrolled, closed }

    /// In both windows, half a second apart. One of them stops showing it: the second goes on.
    @Test(arguments: Leaving.allCases, [false, true])
    func aRowInTwoWindowsKeepsItsSecond(leaving: Leaving, olderLeaves: Bool) async {
        feed.setReadingActive(true, on: first)
        feed.setReadingActive(true, on: second)
        feed.noteVisible(seq: 5, on: first)
        await pass(0.5)
        feed.noteVisible(seq: 5, on: second)
        let gone = olderLeaves ? first : second
        switch leaving {
        case .covered: feed.setReadingActive(false, on: gone)
        case .scrolled: feed.noteHidden(seq: 5, on: gone)
        case .closed: feed.readingEnded(on: gone)
        }
        #expect(feed.visibleSeqs == [5])
        #expect(feed.readThroughSeq == 4)
        await pass(0.5)
        #expect(feed.readThroughSeq == 5)
    }

    /// A rotation's old screen, or another window, goes while this one shows the newest row.
    @Test func aScreenThatGoesLeavesTheOtherAtTheEnd() async {
        await feed.beginVisit(unread: nil)
        feed.setReadingActive(true, on: first)
        feed.setReadingActive(true, on: second)
        feed.noteVisible(seq: 5, on: first)
        feed.noteVisible(seq: 5, on: second)
        feed.readingEnded(on: first)
        #expect(feed.followsEnd)
        feed.noteHidden(seq: 5, on: second)
        #expect(!feed.followsEnd)
    }

    /// A row can come before its screen says whether it is read; the window closes in between.
    @Test func aWindowThatClosesBeforeItsScreenSpokeTakesItsRowsAlong() async {
        feed.setReadingActive(true, on: first)
        feed.noteVisible(seq: 5, on: second)
        feed.windowClosed(second.window)
        #expect(feed.visibleSeqs.isEmpty)
    }

    /// Both show the newest row and one of them scrolls up: only the other is taken to the next one.
    @Test func aWindowThatScrolledUpLeavesTheOtherFollowing() async {
        await feed.beginVisit(unread: nil)
        feed.noteVisible(seq: 5, on: first)
        feed.noteVisible(seq: 5, on: second)
        feed.noteHidden(seq: 5, on: first)
        #expect(!feed.followsEnd(on: first))
        #expect(feed.followsEnd(on: second))
        // The other is brought to the next row: that moves only itself.
        feed.followEnd(on: second)
        #expect(!feed.followsEnd(on: first))
        feed.noteVisible(seq: 5, on: first)
        #expect(feed.followsEnd(on: first))
    }

    /// The first window is up in the history when the second one opens the channel (UL-942).
    @Test(arguments: [false, true]) func aSecondWindowDoesNotTakeTheFirstToTheEnd(turnedLater: Bool) async {
        await feed.beginVisit(unread: nil, on: first)
        feed.noteVisible(seq: 2, on: first)
        feed.noteVisible(seq: 5, on: first)
        feed.noteHidden(seq: 5, on: first)
        await feed.beginVisit(unread: nil, on: second)
        #expect(feed.followsEnd(on: second))
        #expect(!feed.followsEnd(on: first))
        feed.noteVisible(seq: 5, on: second)
        if turnedLater {
            // A rotation of the second window is a visit too.
            let turned = MessageFeed.ReadingScreen(window: second.window)
            await feed.beginVisit(unread: nil, on: turned)
            feed.noteVisible(seq: 5, on: turned)
            feed.readingEnded(on: second)
            feed.endVisit(leaving: false, on: second)
            #expect(feed.followsEnd(on: turned))
        }
        #expect(!feed.followsEnd(on: first))
        // Its own return to the channel starts at the end.
        feed.readingEnded(on: first)
        feed.endVisit(on: first)
        await feed.beginVisit(unread: nil, on: first)
        #expect(feed.followsEnd(on: first))
    }

    /// Both are up in the history; one comes back to the end.
    @Test func aWindowThatReturnsToTheEndDoesNotTakeTheOtherAlong() async {
        await feed.beginVisit(unread: nil)
        for screen in [first, second] {
            feed.noteVisible(seq: 2, on: screen)
            feed.noteVisible(seq: 5, on: screen)
        }
        for screen in [first, second] { feed.noteHidden(seq: 5, on: screen) }
        #expect(!feed.followsEnd(on: first) && !feed.followsEnd(on: second))
        feed.noteVisible(seq: 5, on: second)
        #expect(feed.followsEnd(on: second))
        #expect(!feed.followsEnd(on: first))
        // Once nobody is at the end, the next to be brought there starts clean.
        feed.noteHidden(seq: 5, on: second)
        #expect(!feed.followsEnd)
        await feed.beginVisit(unread: nil)
        #expect(feed.followsEnd(on: first))
    }

    /// The same with an own message on its way.
    @Test(arguments: [false, true]) func anUnsentRowThatLeavesOneWindowLeavesTheOtherFollowing(closes: Bool) async throws {
        await feed.beginVisit(unread: nil)
        #expect(feed.put("hi") != .refused)
        let own = try #require(feed.timeline.last)
        feed.noteRow(own, shown: true, on: first)
        feed.noteRow(own, shown: true, on: second)
        if closes { feed.readingEnded(on: first) } else { feed.noteRow(own, shown: false, on: first) }
        #expect(feed.followsEnd(on: first) == closes)
        #expect(feed.followsEnd(on: second))
        feed.readingEnded(on: second)
        #expect(!feed.followsEnd)
    }

    /// Half a second in one window and, later, half a second in the other are not a second.
    @Test func timeInTwoWindowsDoesNotAddUp() async {
        feed.setReadingActive(true, on: first)
        feed.setReadingActive(true, on: second)
        feed.noteVisible(seq: 5, on: first)
        await pass(0.5)
        feed.noteHidden(seq: 5, on: first)
        feed.noteVisible(seq: 5, on: second)
        await pass(0.5)
        #expect(feed.readThroughSeq == 4)
        await pass(0.5)
        #expect(feed.readThroughSeq == 5)
    }

    /// One window: its rows can report before it does, and a new visit counts them again.
    @Test func rowsThatComeBeforeTheirScreenCountFromItsStart() async {
        feed.noteVisible(seq: 5, on: first)
        await pass(3)
        #expect(feed.readThroughSeq == 4)
        feed.setReadingActive(true, on: first)
        await pass(0.5)
        await feed.beginVisit(unread: nil)
        await pass(0.5)
        #expect(feed.readThroughSeq == 4)
        await pass(0.5)
        #expect(feed.readThroughSeq == 5)
    }
}
