import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let searchSlug = "acme"
private let searchPath = "/api/workspaces/\(searchSlug)/search/messages"
private let membersPath = "/api/workspaces/\(searchSlug)/members"
private let searchProject = "0190f5c4-0000-7000-8000-0000000000a1"
private let otherProject = "0190f5c4-0000-7000-8000-0000000000a2"
private let searchChannel = "0190f5c4-0000-7000-8000-0000000000c1"
private let archivedChannel = "0190f5c4-0000-7000-8000-0000000000c3"
private let searchAuthor = "00000000-0000-4000-8000-000000000002"

private func searchMessageID(_ n: Int) -> String {
    String(format: "0190f5c4-0000-7000-9000-%012d", n)
}

private func hitJSON(
    _ n: Int, seq: String? = nil, channel: String = searchChannel, type: String = "PUBLIC",
    name: String? = "general", text: String? = nil, fragments: String? = nil
) -> String {
    let body = text ?? "note \(n)"
    let channelName = name.map { #""\#($0)""# } ?? "null"
    let fragmentList = fragments ?? #"[{"text":"\#(body)","match":false}]"#
    return #"{"id":"\#(searchMessageID(n))","seq":"\#(seq ?? String(n))","channel":{"id":"\#(channel)","name":\#(channelName),"type":"\#(type)","projectKey":"BE"},"author":{"id":"\#(searchAuthor)","name":"Ada"},"createdAt":"2026-12-10T10:00:00.000Z","editedAt":null,"text":"\#(body)","fragments":\#(fragmentList)}"#
}

private func pageJSON(_ hits: [String], nextCursor: String? = nil, approximate: Bool = false) -> String {
    let cursor = nextCursor.map { #""\#($0)""# } ?? "null"
    return #"{"items":[\#(hits.joined(separator: ","))],"nextCursor":\#(cursor),"approximate":\#(approximate)}"#
}

private func queryItems(_ path: String) -> [URLQueryItem] {
    URLComponents(string: "http://example.test" + path)?.queryItems ?? []
}

private func queryValues(_ name: String, in path: String) -> [String] {
    queryItems(path).filter { $0.name == name }.compactMap(\.value)
}

/// A server stand-in for these GETs: answers from its handler and records the whole path, query
/// included, so the tests see what really went out.
private actor SearchTransport: ClientTransport {
    typealias Handler = @Sendable (_ path: String) async -> (Int, String)
    private(set) var sent: [String] = []
    private let handler: Handler

    init(_ handler: @escaping Handler) { self.handler = handler }

    /// The answer alone, for a stand-in that wraps this one.
    func answer(_ path: String) async -> (Int, String) { await handler(path) }

    func count(prefix: String) -> Int {
        sent.filter { $0.hasPrefix(prefix) }.count
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let path = request.path ?? ""
        sent.append(path)
        let (status, answer) = await handler(path)
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(asOfApi(status, answer).utf8)))
    }
}

private actor Counter {
    private(set) var value = 0
    func next() -> Int {
        value += 1
        return value
    }
}

/// Holds requests in the order they arrive until the test releases them; no clocks or sleeps.
private actor RequestGate {
    private(set) var entered = 0
    private var continuations: [CheckedContinuation<Void, Never>] = []
    private var watchers: [(count: Int, continuation: CheckedContinuation<Void, Never>)] = []
    private var credits = 0

    func wait() async {
        entered += 1
        notify()
        if credits > 0 {
            credits -= 1
            return
        }
        await withCheckedContinuation { continuations.append($0) }
    }

    /// Suspends until this many requests have reached the gate, so a loaded parallel test run
    /// cannot outpace a fixed spin loop.
    func waitUntilEntered(_ count: Int) async {
        if entered >= count { return }
        await withCheckedContinuation { watchers.append((count, $0)) }
    }

    func release() {
        if continuations.isEmpty {
            credits += 1
        } else {
            continuations.removeFirst().resume()
        }
    }

    private func notify() {
        var waiting: [(count: Int, continuation: CheckedContinuation<Void, Never>)] = []
        for watcher in watchers {
            if entered >= watcher.count {
                watcher.continuation.resume()
            } else {
                waiting.append(watcher)
            }
        }
        watchers = waiting
    }
}

@MainActor
private func makeSearch(_ transport: SearchTransport, slug: String = searchSlug) -> MessageSearch {
    MessageSearch(
        client: client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
        workspaceSlug: slug)
}

private func waitForEntries(_ gate: RequestGate, _ count: Int) async {
    await gate.waitUntilEntered(count)
}

private func directoryServer(searchHandler: SearchTransport.Handler? = nil) -> SearchTransport {
    let projects = #"[{"id":"\#(searchProject)","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#
    let channels = #"[{"id":"\#(searchChannel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0},{"id":"\#(archivedChannel)","name":"old","description":"","type":"PUBLIC","archivedAt":"2026-11-01T10:00:00.000Z","lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
    return SearchTransport { path in
        let withoutQuery = String(path.prefix { $0 != "?" })
        if withoutQuery.hasSuffix("/search/messages"), let searchHandler {
            return await searchHandler(path)
        }
        if withoutQuery.hasSuffix("/projects") { return (200, projects) }
        if withoutQuery.hasSuffix("/projects/BE/channels") { return (200, channels) }
        if withoutQuery.hasSuffix("/direct-messages") || withoutQuery.hasSuffix("/group-conversations") {
            return (200, "[]")
        }
        return (404, #"{"statusCode":404,"message":"Not found"}"#)
    }
}

@MainActor
private func makeDirectory(_ transport: SearchTransport) -> ChannelDirectory {
    ChannelDirectory(
        client: client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))), clock: ManualClock())
}

@MainActor
struct MessageSearchValueTests {
    @Test func highlightTreatsMarkupAsTextMarksMatchesAndFallsBackToTheWholeText() {
        let fragments = [
            SearchFragment(text: "<script>alert(1)</script> **bold** ", match: false),
            SearchFragment(text: "deploy", match: true),
            SearchFragment(text: " now", match: false),
        ]
        let hit = SearchHit(
            id: searchMessageID(1), seq: 1, channelID: searchChannel, kind: .publicChannel,
            channelName: "general", authorID: searchAuthor, authorName: "Ada",
            createdAt: Date(timeIntervalSince1970: 1_700_000_000), editedAt: nil,
            text: fragments.map(\.text).joined(), fragments: fragments)

        let highlighted = hit.highlighted
        #expect(String(highlighted.characters) == "<script>alert(1)</script> **bold** deploy now")
        var matched = 0
        for run in highlighted.runs where String(highlighted[run.range].characters) == "deploy" {
            matched += 1
            #expect(run.inlinePresentationIntent?.contains(.stronglyEmphasized) == true)
        }
        #expect(matched == 1)

        let whole = SearchHit(
            id: searchMessageID(2), seq: 2, channelID: searchChannel, kind: .publicChannel,
            channelName: "general", authorID: searchAuthor, authorName: "Ada",
            createdAt: Date(timeIntervalSince1970: 1_700_000_000), editedAt: nil,
            text: "plain **text**", fragments: [])
        #expect(String(whole.highlighted.characters) == "plain **text**")
        #expect(whole.highlighted.runs.allSatisfy { $0.inlinePresentationIntent?.contains(.stronglyEmphasized) != true })
    }

    @Test func matchedWordsAreListedOnceInOrder() {
        let hit = SearchHit(
            id: searchMessageID(1), seq: 1, channelID: searchChannel, kind: .publicChannel,
            channelName: "general", authorID: searchAuthor, authorName: "Ada",
            createdAt: Date(timeIntervalSince1970: 1_700_000_000), editedAt: nil, text: "",
            fragments: [
                SearchFragment(text: "Deploy", match: true), SearchFragment(text: " the ", match: false),
                SearchFragment(text: "plan", match: true), SearchFragment(text: ", ", match: false),
                SearchFragment(text: "deploy", match: true),
            ])
        #expect(hit.matchedWords == ["Deploy", "plan"])
    }

    @Test func normalizationRemovesNULsTrimsAndCutsAtTwoHundredUTF16Units() {
        #expect(normalizeQuery("  deploy\0 plan \n") == "deploy plan")
        #expect(normalizeQuery(" \n\t") == "")

        let exact = String(repeating: "a", count: 198) + "😀" + "ignored"
        #expect(normalizeQuery(exact).utf16.count == 200)
        #expect(normalizeQuery(exact).hasSuffix("😀"))

        // The emoji is two UTF-16 units and would cross the limit as one Character: the cut
        // stops before it rather than splitting it.
        let overflow = String(repeating: "a", count: 199) + "😀zz"
        #expect(normalizeQuery(overflow) == String(repeating: "a", count: 199))
    }

    @Test func apiIntervalUsesWholeCalendarDaysAcrossDSTAndSwapsAReversedRange() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try #require(TimeZone(identifier: "America/New_York"))
        func noon(_ day: Int) -> Date {
            calendar.date(from: DateComponents(timeZone: calendar.timeZone, year: 2026, month: 3, day: day, hour: 12))!
        }

        let filters = SearchFilters(from: noon(7), to: noon(8))
        let interval = filters.apiInterval(calendar: calendar)
        let from = try #require(interval.from)
        let to = try #require(interval.to)
        #expect(calendar.component(.hour, from: from) == 0)
        #expect(calendar.component(.day, from: from) == 7)
        #expect(calendar.component(.hour, from: to) == 0)
        #expect(calendar.component(.day, from: to) == 9)
        // 2026-03-08 is the 23-hour spring-forward day in New York: calendar arithmetic spans
        // 47 hours here, where adding 86,400 seconds would land an hour late.
        #expect(to.timeIntervalSince(from) == 47 * 60 * 60)

        let reversed = SearchFilters(from: noon(8), to: noon(7)).apiInterval(calendar: calendar)
        #expect(reversed.from == from)
        #expect(reversed.to == to)
    }
}

@MainActor
struct MessageSearchTests {
    @Test func everyFilterGoesOutInTheQueryString() async throws {
        let transport = SearchTransport { path in
            path.hasPrefix(searchPath) ? (200, pageJSON([])) : (404, #"{"statusCode":404,"message":"Not found"}"#)
        }
        let search = makeSearch(transport)
        let filters = SearchFilters(
            projectID: searchProject, channelID: searchChannel, authorID: searchAuthor,
            from: Date(timeIntervalSince1970: 1_773_907_200), to: Date(timeIntervalSince1970: 1_774_166_400))
        #expect(search.applyFilters(filters) == nil)
        search.text = " deploy plan "
        let task = try #require(search.submit())
        await task.value

        let path = try #require(await transport.sent.first)
        #expect(queryValues("q", in: path) == ["deploy plan"])
        #expect(queryValues("limit", in: path) == ["20"])
        #expect(queryValues("projectId", in: path) == [searchProject])
        // The one channel is the oneOf's scalar branch: exactly one ordinary query item.
        #expect(queryValues("channelIds", in: path) == [searchChannel])
        #expect(queryValues("authorId", in: path) == [searchAuthor])
        #expect(queryValues("cursor", in: path).isEmpty)
        for name in ["from", "to"] {
            let value = try #require(queryValues(name, in: path).first)
            #expect(
                value.range(
                    of: #"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$"#, options: .regularExpression) != nil)
        }
    }

    @Test func typingSendsNothingAndFiltersPersistAcrossQueries() async throws {
        let transport = SearchTransport { path in
            let hit = queryValues("q", in: path).first == "first" ? hitJSON(1) : hitJSON(2)
            return (200, pageJSON([hit]))
        }
        let search = makeSearch(transport)
        search.text = "first"
        #expect(await transport.count(prefix: searchPath) == 0)

        let filters = SearchFilters(projectID: searchProject, authorID: searchAuthor)
        #expect(search.applyFilters(filters) == nil)
        #expect(await transport.count(prefix: searchPath) == 0)

        _ = await search.submit()?.value
        search.text = "second"
        #expect(await transport.count(prefix: searchPath) == 1)
        _ = await search.submit()?.value

        let sent = await transport.sent
        #expect(sent.count == 2)
        for path in sent {
            #expect(queryValues("projectId", in: path) == [searchProject])
            #expect(queryValues("authorId", in: path) == [searchAuthor])
        }
        #expect(search.filters == filters)
        #expect(search.hits?.map(\.id) == [searchMessageID(2)])

        search.text = "   "
        #expect(search.submit() == nil)
        #expect(search.query == "second")
        #expect(search.hits?.map(\.id) == [searchMessageID(2)])
    }

    @Test func aChangedProjectDropsItsChannelAndStartsANewSearch() async throws {
        let transport = SearchTransport { path in
            let project = queryValues("projectId", in: path).first
            let hit = project == otherProject ? hitJSON(2) : hitJSON(1)
            return (200, pageJSON([hit]))
        }
        let search = makeSearch(transport)
        search.text = "deploy"
        var draft = SearchFilters(projectID: searchProject, channelID: searchChannel)
        search.applyFilters(draft)
        _ = await search.submit()?.value
        #expect(search.hits?.map(\.id) == [searchMessageID(1)])

        draft.projectID = otherProject
        #expect(draft.channelID == nil)
        let second = try #require(search.applyFilters(draft))
        await second.value

        #expect(search.filters.projectID == otherProject)
        #expect(search.filters.channelID == nil)
        #expect(search.hits?.map(\.id) == [searchMessageID(2)])
        let sent = await transport.sent
        #expect(sent.count == 2)
        #expect(queryValues("channelIds", in: sent[0]) == [searchChannel])
        #expect(queryValues("projectId", in: sent[1]) == [otherProject])
        #expect(queryValues("channelIds", in: sent[1]).isEmpty)
    }

    @Test func pagingUsesTheOpaqueCursorDedupesAndSkipsAnUnparsableSeq() async throws {
        let cursor = "1.5~\(searchMessageID(2))"
        let transport = SearchTransport { path in
            if queryValues("cursor", in: path).isEmpty {
                return (200, pageJSON([hitJSON(1), hitJSON(2), hitJSON(99, seq: "not-a-number")], nextCursor: cursor, approximate: true))
            }
            return (200, pageJSON([hitJSON(2), hitJSON(3)]))
        }
        let search = makeSearch(transport)
        search.applyFilters(
            SearchFilters(projectID: searchProject, channelID: searchChannel, authorID: searchAuthor))
        search.text = "deploy"
        _ = await search.submit()?.value
        #expect(search.hits?.map(\.id) == [searchMessageID(1), searchMessageID(2)])
        #expect(search.approximate)
        #expect(search.hasMore)

        let more = try #require(search.loadMore())
        await more.value
        #expect(search.hits?.map(\.id) == [searchMessageID(1), searchMessageID(2), searchMessageID(3)])
        #expect(!search.hasMore)
        let sent = await transport.sent
        #expect(sent.count == 2)
        #expect(queryValues("cursor", in: sent[1]) == [cursor])
        #expect(queryValues("q", in: sent[1]) == ["deploy"])
        #expect(queryValues("projectId", in: sent[1]) == [searchProject])
        #expect(queryValues("channelIds", in: sent[1]) == [searchChannel])
        #expect(queryValues("authorId", in: sent[1]) == [searchAuthor])
    }

    @Test func aFailedLaterPageKeepsTheHitsAndTheSameButtonRetriesIt() async throws {
        let cursor = "1.5~\(searchMessageID(1))"
        let calls = Counter()
        let transport = SearchTransport { path in
            if queryValues("cursor", in: path).isEmpty {
                return (200, pageJSON([hitJSON(1)], nextCursor: cursor))
            }
            let call = await calls.next()
            if call == 1 { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
            return (200, pageJSON([hitJSON(2)]))
        }
        let search = makeSearch(transport)
        search.text = "deploy"
        _ = await search.submit()?.value

        let failed = try #require(search.loadMore())
        await failed.value
        #expect(search.moreFailed)
        #expect(search.hits?.map(\.id) == [searchMessageID(1)])
        #expect(search.hasMore)

        let retry = try #require(search.loadMore())
        await retry.value
        #expect(!search.moreFailed)
        #expect(search.hits?.map(\.id) == [searchMessageID(1), searchMessageID(2)])
    }

    @Test func aFirstPageErrorIsRetriedAsTheFirstPage() async throws {
        let calls = Counter()
        let transport = SearchTransport { _ in
            if await calls.next() == 1 { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
            return (200, pageJSON([hitJSON(1)]))
        }
        let search = makeSearch(transport)
        search.text = "deploy"
        _ = await search.submit()?.value
        #expect(search.hits == nil)
        #expect(search.loadFailure != nil)

        let retry = try #require(search.retry())
        await retry.value
        #expect(search.loadFailure == nil)
        #expect(search.hits?.map(\.id) == [searchMessageID(1)])
        let sent = await transport.sent
        #expect(sent.count == 2)
        #expect(queryValues("cursor", in: sent[1]).isEmpty)
    }

    @Test func aStaleFirstAnswerIsDroppedAndItsRequestIsCancelled() async throws {
        let gate = RequestGate()
        let transport = SearchTransport { path in
            await gate.wait()
            let query = queryValues("q", in: path).first
            return (200, pageJSON([hitJSON(query == "first" ? 1 : 2)]))
        }
        let search = makeSearch(transport)
        search.text = "first"
        let first = try #require(search.submit())
        await waitForEntries(gate, 1)

        search.text = "second"
        let second = try #require(search.submit())
        #expect(first.isCancelled)
        await waitForEntries(gate, 2)
        await gate.release()
        await gate.release()
        _ = await first.value
        await second.value

        #expect(search.query == "second")
        #expect(search.hits?.map(\.id) == [searchMessageID(2)])
        #expect(search.loadFailure == nil)
    }

    @Test func aStaleLaterPageNeverBlocksOrJoinsANewerSearch() async throws {
        let oldCursor = "1.5~\(searchMessageID(1))"
        let newCursor = "1.5~\(searchMessageID(3))"
        let gate = RequestGate()
        let transport = SearchTransport { path in
            let query = queryValues("q", in: path).first
            let cursor = queryValues("cursor", in: path).first
            if query == "old", cursor == nil {
                return (200, pageJSON([hitJSON(1)], nextCursor: oldCursor))
            }
            if query == "old", cursor == oldCursor {
                await gate.wait()
                return (200, pageJSON([hitJSON(2)]))
            }
            if query == "new", cursor == nil {
                return (200, pageJSON([hitJSON(3)], nextCursor: newCursor))
            }
            if query == "new", cursor == newCursor {
                return (200, pageJSON([hitJSON(4)]))
            }
            return (404, #"{"statusCode":404,"message":"Not found"}"#)
        }
        let search = makeSearch(transport)
        search.text = "old"
        _ = await search.submit()?.value
        #expect(search.hits?.map(\.id) == [searchMessageID(1)])

        let oldMore = try #require(search.loadMore())
        await waitForEntries(gate, 1)
        search.text = "new"
        let newFirst = try #require(search.submit())
        #expect(oldMore.isCancelled)
        await newFirst.value
        #expect(search.hits?.map(\.id) == [searchMessageID(3)])

        // The old page is still held, but the new search owns a fresh loadingMore flag and pages.
        let newMore = try #require(search.loadMore())
        await newMore.value
        #expect(search.hits?.map(\.id) == [searchMessageID(3), searchMessageID(4)])

        await gate.release()
        _ = await oldMore.value
        #expect(search.hits?.map(\.id) == [searchMessageID(3), searchMessageID(4)])
        #expect(!search.moreFailed)
    }

    @Test func forgetDropsHitsAndAnInFlightPageCannotBringThemBackButANewSearchCan() async throws {
        let gate = RequestGate()
        let transport = SearchTransport { path in
            if queryValues("q", in: path).first == "held" { await gate.wait() }
            return (200, pageJSON([hitJSON(1)]))
        }
        let search = makeSearch(transport)
        search.text = "first"
        _ = await search.submit()?.value
        #expect(search.hits?.map(\.id) == [searchMessageID(1)])
        search.forget(channels: [searchChannel.uppercased()])
        #expect(search.hits == [])

        search.text = "held"
        let held = try #require(search.submit())
        await waitForEntries(gate, 1)
        search.forget(channels: [searchChannel.uppercased()])
        await gate.release()
        await held.value
        #expect(search.hits == [])

        // Added back to the channel: the server's answer to a new search is the truth again.
        search.text = "first"
        _ = await search.submit()?.value
        #expect(search.hits?.map(\.id) == [searchMessageID(1)])
    }

    @Test func retireCancelsClearsAndNeverSendsOrAppliesAgain() async throws {
        let gate = RequestGate()
        let transport = SearchTransport { path in
            if path.hasPrefix(membersPath) { return (200, #"[]"#) }
            await gate.wait()
            return (200, pageJSON([hitJSON(1)]))
        }
        let search = makeSearch(transport)
        search.text = "deploy"
        let task = try #require(search.submit())
        await waitForEntries(gate, 1)

        search.retire()
        #expect(search.retired)
        #expect(task.isCancelled)
        await gate.release()
        _ = await task.value
        #expect(search.hits == nil)
        #expect(search.query == "")
        #expect(search.text == "")
        #expect(search.filters.isEmpty)
        #expect(search.members.isEmpty)
        #expect(!search.loading)

        search.text = "again"
        #expect(search.submit() == nil)
        #expect(search.loadMembers() == nil)
        #expect(await transport.count(prefix: searchPath) == 1)
        #expect(await transport.count(prefix: membersPath) == 0)
    }

    @Test func membersLoadFailureIsRetried() async throws {
        let calls = Counter()
        let transport = SearchTransport { path in
            #expect(path.hasPrefix(membersPath))
            if await calls.next() == 1 { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
            return (200, #"[{"userId":"\#(searchAuthor)","name":"Ada","role":"MEMBER"}]"#)
        }
        let search = makeSearch(transport)
        let failed = try #require(search.loadMembers())
        await failed.value
        #expect(search.membersFailed)
        #expect(search.members.isEmpty)

        let retry = try #require(search.loadMembers())
        await retry.value
        #expect(!search.membersFailed)
        #expect(search.members == [SearchAuthor(id: searchAuthor, name: "Ada")])
    }
}

@MainActor
struct MessageSearchDirectoryTests {
    @Test func aSameWorkspaceReloadKeepsTheSearchAndItsText() async {
        let directory = makeDirectory(directoryServer())
        await directory.load(workspace: "team")
        let search = directory.search
        search?.text = "deploy"

        await directory.load(workspace: "team")
        #expect(directory.search === search)
        #expect(directory.search?.text == "deploy")
    }

    @Test func resetRetiresASearchInFlightAndNothingIsAppliedOrSentAfterwards() async throws {
        let gate = RequestGate()
        let transport = directoryServer { path in
            await gate.wait()
            return (200, pageJSON([hitJSON(1)]))
        }
        let directory = makeDirectory(transport)
        await directory.load(workspace: "team")
        let search = try #require(directory.search)
        search.text = "deploy"
        let task = try #require(search.submit())
        await waitForEntries(gate, 1)

        directory.reset()
        #expect(directory.search == nil)
        #expect(search.retired)
        #expect(task.isCancelled)
        await gate.release()
        _ = await task.value
        #expect(search.hits == nil)

        search.text = "again"
        #expect(search.submit() == nil)
        #expect(await transport.count(prefix: "/api/workspaces/team/search/messages") == 1)
    }

    @Test func aWorkspaceSwitchRetiresTheOldSearchInFlight() async throws {
        let gate = RequestGate()
        let transport = directoryServer { path in
            await gate.wait()
            return (200, pageJSON([hitJSON(1)]))
        }
        let directory = makeDirectory(transport)
        await directory.load(workspace: "team")
        let old = try #require(directory.search)
        old.text = "deploy"
        let task = try #require(old.submit())
        await waitForEntries(gate, 1)

        await directory.load(workspace: "other")
        let current = try #require(directory.search)
        #expect(current !== old)
        #expect(old.retired)
        #expect(task.isCancelled)
        await gate.release()
        _ = await task.value
        #expect(old.hits == nil)
        #expect(current.hits == nil)

        old.text = "again"
        #expect(old.submit() == nil)
        #expect(await transport.count(prefix: "/api/workspaces/team/search/messages") == 1)
    }

    @Test func forgetForwardsToTheSearchCaseInsensitively() async throws {
        let transport = directoryServer { _ in (200, pageJSON([hitJSON(1)])) }
        let directory = makeDirectory(transport)
        await directory.load(workspace: "team")
        let search = try #require(directory.search)
        search.text = "deploy"
        _ = await search.submit()?.value
        #expect(search.hits?.count == 1)

        directory.forget(channels: [searchChannel.uppercased()])
        #expect(search.hits == [])
    }

    @Test func aRemovedChannelLeavesTheFilterAndTheSearchRunsAgainWithoutIt() async throws {
        let transport = directoryServer { path in
            (200, pageJSON(queryValues("channelIds", in: path).isEmpty ? [hitJSON(2, channel: archivedChannel)] : [hitJSON(1)]))
        }
        let directory = makeDirectory(transport)
        await directory.load(workspace: "team")
        let search = try #require(directory.search)
        search.applyFilters(SearchFilters(projectID: searchProject, channelID: searchChannel))
        search.text = "deploy"
        _ = await search.submit()?.value
        #expect(search.hits?.map(\.id) == [searchMessageID(1)])

        directory.forget(channels: [searchChannel.uppercased()])
        #expect(directory.filterChannels[searchProject]?.map(\.id) == [archivedChannel])
        #expect(search.filters == SearchFilters(projectID: searchProject))
        #expect(search.loading)
        await search.settle()
        #expect(search.hits?.map(\.id) == [searchMessageID(2)])
        let last = try #require(await transport.sent.last)
        #expect(queryValues("projectId", in: last) == [searchProject])
        #expect(queryValues("channelIds", in: last).isEmpty)
    }

    @Test func aReloadWithoutTheProjectDropsItsHitsAndItsFilter() async throws {
        let lost = Flag()
        let full = directoryServer { _ in (200, pageJSON([hitJSON(1)])) }
        let transport = SearchTransport { path in
            if path.hasSuffix("/projects"), await lost.raised > 0 { return (200, "[]") }
            return await full.answer(path)
        }
        let directory = makeDirectory(transport)
        await directory.load(workspace: "team")
        let search = try #require(directory.search)
        search.text = "deploy"
        _ = await search.submit()?.value
        #expect(search.hits?.count == 1)

        // The removal event was missed; the reload after a reconnect is what tells.
        await lost.raise()
        await directory.load(workspace: "team")
        #expect(search.hits == [])

        var filters = SearchFilters(projectID: searchProject, channelID: searchChannel, authorID: searchAuthor)
        filters.keep(within: directory.filterChannels)
        #expect(filters == SearchFilters(authorID: searchAuthor))
    }

    @Test func theFilterOffersAnArchivedChannelThatStaysOutOfProjects() async throws {
        let directory = makeDirectory(directoryServer())
        await directory.load(workspace: "team")
        let project = try #require(directory.projects.first)
        #expect(project.channels.map(\.id) == [searchChannel])
        #expect(directory.filterChannels[project.id]?.map(\.id) == [searchChannel, archivedChannel])
    }
}
