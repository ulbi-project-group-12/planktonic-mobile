import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let general = "0190f5c4-0000-7000-8000-0000000000c1"
private let direct = "0190f5c4-0000-7000-8000-0000000000d1"

/// The lists of a workspace. One of [hanging] gets no answer, as in a dead network, until it is cancelled.
private actor Lists: ClientTransport {
    private var failures: [String: Int] = [:]
    private var hanging: Set<String> = []
    private(set) var out: Set<String> = []
    private(set) var asked = 0
    /// How often one of [hanging] was asked for, and cancelled.
    private(set) var (hung, cancelled) = (0, 0)

    /// Both by the end of the path.
    func set(failures: [String: Int], hanging: Set<String>) { (self.failures, self.hanging) = (failures, hanging) }
    func answerAll() { hanging = [] }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let path = request.path ?? ""
        asked += 1
        if let end = hanging.first(where: path.hasSuffix) {
            out.insert(end)
            hung += 1
            defer { out.remove(end) }
            while hanging.contains(end) {
                do { try await Task.sleep(for: .milliseconds(2)) } catch {
                    cancelled += 1
                    throw URLError(.cancelled)
                }
            }
        }
        let counts = #""lastReadSeq":"0","unreadCount":0,"mentionCount":0"#
        var (status, text) = (200, "[]")
        if let failure = failures.first(where: { path.hasSuffix($0.key) })?.value {
            (status, text) = (failure, "{}")
        } else if path.hasSuffix("/projects") {
            text = #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#
        } else if path.hasSuffix("/channels") {
            text = #"[{"id":"\#(general)","name":"general","description":"","type":"PUBLIC","archivedAt":null,\#(counts)}]"#
        } else if path.hasSuffix("/direct-messages") {
            text = #"[{"channelId":"\#(direct)","peer":{"userId":"00000000-0000-4000-8000-000000000002","name":"Grace","active":true},\#(counts)}]"#
        }
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(text.utf8)))
    }
}

/// One list fails and another gets no answer (UL-797): the load does not wait for the network to give up. What a late
/// refusal does is in `WorkspacePresenceTests`.
@MainActor
struct ListLoadLimitTests {
    private let lists = Lists()
    private let clock = ManualClock()
    private let api: SessionClient
    private let directory: ChannelDirectory

    init() async {
        api = client(lists, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
        directory = ChannelDirectory(client: api, clock: clock)
        await directory.load(workspace: "team")
    }

    /// Loads the lists again, and returns once only the hanging ones are out and the 5 seconds, if the failure
    /// starts them ([isLimited]), run.
    private func load(
        failing: [String: Int], hanging: String, isLimited: Bool
    ) async -> (task: Task<Bool, Never>, ended: Flag) {
        await lists.set(failures: failing, hanging: [hanging])
        let ended = Flag()
        let task = Task {
            let answer = await directory.load(workspace: "team")
            await ended.raise()
            return answer
        }
        #expect(await eventually { await lists.out == [hanging] })
        if isLimited {
            #expect(await eventually { clock.waiting == 1 })
        } else {
            await quiet(rounds: 10)
            #expect(clock.waiting == 0)
        }
        return (task, ended)
    }

    private func pass(_ time: Duration) async {
        clock.advance(by: time)
        await quiet(rounds: 10)
    }

    /// Everything is as the last whole answer left it.
    private func expectNothingLost() {
        #expect(directory.projects.map { $0.channels.map(\.id) } == [[general]])
        #expect(directory.projects.allSatisfy { $0.channelsAreRead })
        #expect(directory.conversations.map(\.id) == [direct])
        #expect(directory.feed(for: general, authorID: "a")?.canSend == true)
        #expect(directory.feed(for: direct, authorID: "a")?.canSend == true)
        #expect(!directory.lostChannels.isAsking)
    }

    @Test(arguments: [
        ("/projects", "/direct-messages"), ("/channels", "/direct-messages"), ("/direct-messages", "/projects"),
        ("/direct-messages", "/channels"), ("/group-conversations", "/projects"),
    ])
    func aFailureEndsTheLoadAFewSecondsLater(hanging: String, failing: String) async {
        let load = await load(failing: [failing: 503], hanging: hanging, isLimited: true)
        clock.advance(by: .milliseconds(4_900))
        // What is due leaves the clock at once.
        #expect(clock.waiting == 1)
        await quiet(rounds: 10)
        #expect(await load.ended.raised == 0)
        #expect(await lists.out == [hanging])
        await pass(.milliseconds(100))
        #expect(await eventually { await load.ended.raised == 1 })
        // The line tells of the failure; that the rest was not waited for is not one of its own.
        #expect(directory.loadFailure == .unavailable)
        expectNothingLost()
        // The lists are asked for again, and nothing else waits.
        #expect(directory.wantsReload)
        #expect(await eventually { clock.waiting == 1 })

        // It answers after all, for a load that is over.
        let (answers, seen) = (directory.listAnswers, [general, direct].map(api.sightings.count))
        #expect(await lists.cancelled == 0)
        await lists.answerAll()
        #expect(await eventually { await lists.out.isEmpty })
        await quiet(rounds: 10)
        #expect(directory.listAnswers == answers && [general, direct].map(api.sightings.count) == seen)
        #expect(directory.loadFailure == .unavailable)
        expectNothingLost()

        await lists.set(failures: [:], hanging: [])
        #expect(await directory.load(workspace: "team"))
        #expect(directory.loadFailure == nil)
        expectNothingLost()
    }

    @Test func aLoadThatEndedInTimeLeavesNothingWaiting() async {
        await lists.set(failures: ["/direct-messages": 503], hanging: [])
        #expect(await directory.load(workspace: "team") == false)
        // Only the reload that is owed, also a little later.
        #expect(directory.wantsReload)
        #expect(await eventually { clock.waiting == 1 })
        await quiet(rounds: 10)
        #expect(clock.waiting == 1)
    }

    /// The projects answered just before the limit: their channels are not asked for any more.
    @Test func nothingIsAskedForAfterTheLimit() async {
        let rest = RestOfLists(clock: clock, leftBehind: .init())
        let (first, second) = (Flag(), Flag())
        async let waited = rest.result(of: { await first.untilRaised() }, late: { _ in })
        rest.oneFailed()
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .seconds(5))
        let givenUp = await waited
        #expect(throws: CancellationError.self) { try givenUp.get() }
        let next = await rest.result(of: { await second.raise() }, late: { _ in })
        #expect(throws: CancellationError.self) { try next.get() }
        await quiet(rounds: 5)
        #expect(await second.raised == 0)
        await first.raise()
    }

    /// Whatever the network does, only so many requests nobody waits for are out.
    @Test func onlySoManyLoadsLeaveRequestsBehind() async {
        await lists.set(failures: ["/direct-messages": 503], hanging: ["/projects"])
        func fail(_ number: Int, waiting: Int) async {
            let ended = Flag()
            Task {
                await directory.load(workspace: "team")
                await ended.raise()
            }
            #expect(await eventually { await lists.hung == number })
            // The limit, and the reload that the load before is owed.
            #expect(await eventually { clock.waiting == waiting })
            clock.advance(by: .seconds(5))
            #expect(await eventually { await ended.raised == 1 })
            #expect(await eventually { clock.waiting == 1 })
        }
        for number in 1...RestOfLists.LeftBehind.most { await fail(number, waiting: number == 1 ? 1 : 2) }
        #expect(await lists.cancelled == 0)
        await fail(5, waiting: 2)
        #expect(await eventually { await lists.cancelled == 1 })
        // The earlier ones have ended: there is room again.
        await lists.answerAll()
        await quiet(rounds: 10)
        await lists.set(failures: ["/direct-messages": 503], hanging: ["/projects"])
        await fail(6, waiting: 2)
        await quiet(rounds: 10)
        #expect(await lists.cancelled == 1)
        await lists.answerAll()
    }

    /// A refusal is of the whole workspace: what the others say is waited for.
    @Test(arguments: [403, 404]) func aRefusalAloneCancelsNothing(status: Int) async {
        let load = await load(failing: ["/direct-messages": status], hanging: "/projects", isLimited: false)
        await pass(.seconds(30))
        #expect(clock.waiting == 0)
        #expect(await load.ended.raised == 0)
        #expect(await lists.out == ["/projects"])
        await lists.answerAll()
        #expect(await load.task.value == false)
        #expect(directory.loadFailure != nil)
    }

    @Test func aSlowLoadWithoutAFailureIsNotGivenUp() async {
        let load = await load(failing: [:], hanging: "/projects", isLimited: false)
        await pass(.seconds(30))
        #expect(clock.waiting == 0)
        #expect(await load.ended.raised == 0)
        await lists.answerAll()
        #expect(await load.task.value)
        #expect(directory.loadFailure == nil)
    }

    /// A pull to refresh that was let go takes its requests with it, and shows no failure.
    @Test func aCancelledLoadCancelsItsRequests() async {
        let load = await load(failing: [:], hanging: "/direct-messages", isLimited: false)
        load.task.cancel()
        #expect(await eventually { await load.ended.raised == 1 })
        #expect(await eventually { await lists.cancelled == 1 })
        await lists.answerAll()
        #expect(await load.task.value == false)
        #expect(directory.loadFailure == nil)
        expectNothingLost()
    }
}
