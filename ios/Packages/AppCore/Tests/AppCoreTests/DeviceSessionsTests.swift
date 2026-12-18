import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let sessionsPath = "/api/auth/sessions"
private let deviceAccount = "00000000-0000-4000-8000-0000000000a1"

private func sessionID(_ n: Int) -> String {
    String(format: "00000000-0000-4000-8000-%012d", n)
}

private func sessionPath(_ n: Int) -> String {
    "\(sessionsPath)/\(sessionID(n))"
}

private func sessionJSON(_ n: Int) -> String {
    let browser: String?
    let os: String?
    switch n {
    case 1:
        browser = "Chrome 130"
        os = "Windows 11"
    case 2:
        browser = "Safari 18"
        os = "iOS 18"
    case 3:
        browser = nil
        os = nil
    case 4:
        browser = nil
        os = "macOS 15"
    case 5:
        browser = "Firefox 132"
        os = nil
    default:
        browser = "Browser \(n)"
        os = "OS \(n)"
    }
    let browserJSON = browser.map { #""\#($0)""# } ?? "null"
    let osJSON = os.map { #""\#($0)""# } ?? "null"
    let minute = String(format: "%02d", n)
    return #"{"browser":\#(browserJSON),"id":"\#(sessionID(n))","isCurrent":\#(n == 1),"lastActiveAt":"2026-12-10T10:\#(minute):00.000Z","os":\#(osJSON),"signedInAt":"2026-12-09T09:\#(minute):00.000Z"}"#
}

/// Answers from a handler and records the method and path of every request.
private actor SessionsTransport: ClientTransport {
    typealias Handler = @Sendable (_ method: String, _ path: String) async throws -> (Int, String)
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
        let (status, answer) = try await handler(method, path)
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(answer.utf8)))
    }
}

/// The server side of the sessions list: stateful, with deletes and reads that tests can hold on
/// an explicit signal instead of a clock.
private actor SessionsBackend {
    private var ids: [Int]
    private var failOne = false
    private var failOthers = false
    private var failReads = false
    private var holdNextOne = false
    private var holdNextList = false
    private var heldOne: CheckedContinuation<Void, Never>?
    private var heldList: CheckedContinuation<Void, Never>?

    init(_ ids: [Int]) { self.ids = ids }

    var isHoldingOne: Bool { heldOne != nil }
    var isHoldingList: Bool { heldList != nil }

    func holdOne() { holdNextOne = true }
    func holdList() { holdNextList = true }
    func setFailingOne() { failOne = true }
    func setFailingOthers() { failOthers = true }
    func setFailingReads() { failReads = true }

    func releaseOne() {
        heldOne?.resume()
        heldOne = nil
    }

    func releaseList() {
        heldList?.resume()
        heldList = nil
    }

    /// The session was ended elsewhere while this device still shows it.
    func removeBehindScenes(_ n: Int) {
        ids.removeAll { $0 == n }
    }

    func list() async -> (Int, String) {
        if holdNextList {
            holdNextList = false
            await withCheckedContinuation { heldList = $0 }
        }
        if failReads { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
        return (200, "[" + ids.map(sessionJSON).joined(separator: ",") + "]")
    }

    func deleteOne(_ path: String) async -> (Int, String) {
        if holdNextOne {
            holdNextOne = false
            await withCheckedContinuation { heldOne = $0 }
        }
        guard let n = Int(path.suffix(12)), ids.contains(n) else {
            return (404, #"{"statusCode":404,"code":"auth.session_not_found","error":"Not Found","message":"Session not found"}"#)
        }
        ids.removeAll { $0 == n }
        // A lost answer can still have done its work on the server: the reload is what counts.
        if failOne { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
        return (200, "{}")
    }

    func deleteOthers() -> (Int, String) {
        let revoked = ids.filter { $0 != 1 }.count
        ids.removeAll { $0 != 1 }
        if failOthers { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
        return (200, #"{"revokedCount":\#(revoked)}"#)
    }
}

private func sessionsServer(_ backend: SessionsBackend) -> SessionsTransport {
    SessionsTransport { method, path in
        if method == "GET", path == sessionsPath { return await backend.list() }
        if method == "DELETE", path == sessionsPath { return await backend.deleteOthers() }
        if method == "DELETE", path.hasPrefix("\(sessionsPath)/") { return await backend.deleteOne(path) }
        return (404, #"{"statusCode":404,"message":"Not found"}"#)
    }
}

private func deviceClient(_ transport: SessionsTransport) -> Client {
    client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
}

@MainActor
struct DeviceSessionsTests {
    @Test func listKeepsTheServerOrderAndMapsDeviceLabels() async throws {
        let backend = SessionsBackend([2, 4, 5, 1, 3])
        let store = DeviceSessions(client: deviceClient(sessionsServer(backend)), accountID: deviceAccount)

        await store.load()

        #expect(store.sessions?.map(\.id) == [sessionID(2), sessionID(4), sessionID(5), sessionID(1), sessionID(3)])
        #expect(
            store.sessions?.map { $0.label(unknownDevice: "Unknown device") }
                == ["Safari 18 · iOS 18", "macOS 15", "Firefox 132", "Chrome 130 · Windows 11", "Unknown device"])
        #expect(store.sessions?[3].isCurrent == true)
        let dates = Date.ISO8601FormatStyle(includingFractionalSeconds: true)
        let signedInAt = try dates.parse("2026-12-09T09:02:00.000Z")
        let lastActiveAt = try dates.parse("2026-12-10T10:02:00.000Z")
        #expect(store.sessions?.first?.signedInAt == signedInAt)
        #expect(store.sessions?.first?.lastActiveAt == lastActiveAt)
        #expect(store.loadFailure == nil)
    }

    @Test func theCurrentSessionCannotBeEnded() async throws {
        let backend = SessionsBackend([1, 2])
        let transport = sessionsServer(backend)
        let store = DeviceSessions(client: deviceClient(transport), accountID: deviceAccount)
        await store.load()
        let current = try #require(store.sessions?.first { $0.isCurrent })

        #expect(await store.end(current) == false)
        #expect(await transport.count("DELETE", sessionPath(1)) == 0)
    }

    @Test func endingOneSessionReloadsTheList() async throws {
        let backend = SessionsBackend([1, 2])
        let transport = sessionsServer(backend)
        let store = DeviceSessions(client: deviceClient(transport), accountID: deviceAccount)
        await store.load()
        let phone = try #require(store.sessions?.first { $0.id == sessionID(2) })

        #expect(await store.end(phone) == true)

        #expect(await transport.count("DELETE", sessionPath(2)) == 1)
        #expect(store.sessions?.map(\.id) == [sessionID(1)])
        #expect(store.endFailure == nil)
        // The first load and the reload that belongs to the end action.
        #expect(await transport.count("GET", sessionsPath) == 2)
    }

    @Test func anAlreadyEndedSessionCountsAsEnded() async throws {
        let backend = SessionsBackend([1, 2])
        let transport = sessionsServer(backend)
        let store = DeviceSessions(client: deviceClient(transport), accountID: deviceAccount)
        await store.load()
        let phone = try #require(store.sessions?.first { $0.id == sessionID(2) })
        await backend.removeBehindScenes(2)

        #expect(await store.end(phone) == true)

        #expect(await transport.count("DELETE", sessionPath(2)) == 1)
        #expect(store.sessions?.map(\.id) == [sessionID(1)])
        #expect(store.endFailure == nil)
    }

    @Test func aFailedEndReportsItAndKeepsTheReloadedList() async throws {
        let backend = SessionsBackend([1, 2])
        await backend.setFailingOne()
        let transport = sessionsServer(backend)
        let store = DeviceSessions(client: deviceClient(transport), accountID: deviceAccount)
        await store.load()
        let phone = try #require(store.sessions?.first { $0.id == sessionID(2) })

        #expect(await store.end(phone) == false)

        #expect(store.endFailure == .unavailable)
        #expect(store.sessions?.map(\.id) == [sessionID(1)])
        #expect(await transport.count("GET", sessionsPath) == 2)
    }

    @Test func aFailedRefreshKeepsTheListAlreadyShown() async {
        let backend = SessionsBackend([1, 2])
        let store = DeviceSessions(client: deviceClient(sessionsServer(backend)), accountID: deviceAccount)
        await store.load()
        await backend.setFailingReads()
        await backend.removeBehindScenes(2)

        await store.load()

        #expect(store.loadFailure == .unavailable)
        #expect(store.sessions?.map(\.id) == [sessionID(1), sessionID(2)])
        #expect(!store.loading)
    }

    @Test func endingOtherSessionsKeepsOnlyTheCurrentOne() async {
        let backend = SessionsBackend([1, 2, 3])
        let transport = sessionsServer(backend)
        let store = DeviceSessions(client: deviceClient(transport), accountID: deviceAccount)
        await store.load()

        #expect(await store.endOtherSessions() == true)

        #expect(await transport.count("DELETE", sessionsPath) == 1)
        #expect(store.sessions?.map(\.id) == [sessionID(1)])
        #expect(store.endFailure == nil)
    }

    @Test func aFailedEndOfOthersIsReportedUntilTheScreenIsLeft() async {
        let backend = SessionsBackend([1, 2, 3])
        await backend.setFailingOthers()
        let store = DeviceSessions(client: deviceClient(sessionsServer(backend)), accountID: deviceAccount)
        await store.load()

        #expect(await store.endOtherSessions() == false)

        #expect(store.endFailure == .unavailable)
        #expect(store.sessions?.map(\.id) == [sessionID(1)])
        #expect(!store.endInFlight)
        store.dismissEndFailure()
        #expect(store.endFailure == nil)
    }

    @Test func aRefreshDuringTheReloadOfAnEndStillUnlocksTheActions() async throws {
        let backend = SessionsBackend([1, 2])
        let store = DeviceSessions(client: deviceClient(sessionsServer(backend)), accountID: deviceAccount)
        await store.load()
        let phone = try #require(store.sessions?.first { $0.id == sessionID(2) })
        await backend.holdList()

        let ending = Task { await store.end(phone) }
        while !(await backend.isHoldingList) { await Task.yield() }
        await store.load()
        await backend.releaseList()

        #expect(await ending.value)
        #expect(!store.endInFlight)
        #expect(!store.loading)
        #expect(store.sessions?.map(\.id) == [sessionID(1)])
    }

    @Test func onlyOneEndActionRunsAndItsReloadKeepsTheLock() async throws {
        let backend = SessionsBackend([1, 2, 3])
        await backend.holdOne()
        let transport = sessionsServer(backend)
        let store = DeviceSessions(client: deviceClient(transport), accountID: deviceAccount)
        await store.load()
        let phone = try #require(store.sessions?.first { $0.id == sessionID(2) })
        let desktop = try #require(store.sessions?.first { $0.id == sessionID(3) })

        let ending = Task { await store.end(phone) }
        while !(await backend.isHoldingOne) { await Task.yield() }
        #expect(store.endInFlight)
        #expect(store.endingSessionID == sessionID(2))

        #expect(await store.end(desktop) == false)
        #expect(await store.endOtherSessions() == false)
        #expect(await transport.count("DELETE", sessionPath(3)) == 0)
        #expect(await transport.count("DELETE", sessionsPath) == 0)

        await backend.holdList()
        await backend.releaseOne()
        while !(await backend.isHoldingList) { await Task.yield() }
        #expect(store.endInFlight)
        #expect(await store.end(desktop) == false)
        #expect(await store.endOtherSessions() == false)

        await backend.releaseList()
        #expect(await ending.value)
        #expect(!store.endInFlight)
        #expect(await transport.count("DELETE", sessionPath(2)) == 1)
    }

    @Test func anAnswerToAnOlderLoadCannotReplaceANewerOne() async {
        let backend = SessionsBackend([1, 2])
        await backend.holdList()
        let store = DeviceSessions(client: deviceClient(sessionsServer(backend)), accountID: deviceAccount)

        let stale = Task { await store.load() }
        while !(await backend.isHoldingList) { await Task.yield() }
        await backend.removeBehindScenes(2)
        await store.load()
        #expect(store.sessions?.map(\.id) == [sessionID(1)])

        await backend.releaseList()
        await stale.value

        #expect(store.sessions?.map(\.id) == [sessionID(1)])
    }

    @Test func retirementSkipsTheReloadAndStopsEveryLaterSendAndWrite() async throws {
        let backend = SessionsBackend([1, 2])
        await backend.holdOne()
        let transport = sessionsServer(backend)
        let store = DeviceSessions(client: deviceClient(transport), accountID: deviceAccount)
        await store.load()
        let phone = try #require(store.sessions?.first { $0.id == sessionID(2) })

        let ending = Task { await store.end(phone) }
        while !(await backend.isHoldingOne) { await Task.yield() }
        store.retire()
        await backend.releaseOne()
        _ = await ending.value

        // The delete already on the wire finishes, but the reload after it is never sent and its
        // answer writes nothing. Later calls on the retired store send nothing either.
        #expect(await transport.count("DELETE", sessionPath(2)) == 1)
        #expect(await transport.count("GET", sessionsPath) == 1)
        #expect(store.sessions?.map(\.id) == [sessionID(1), sessionID(2)])
        #expect(store.endFailure == nil)

        await store.load()
        #expect(await store.endOtherSessions() == false)
        #expect(await transport.count("GET", sessionsPath) == 1)
        #expect(await transport.count("DELETE", sessionsPath) == 0)
    }

    @Test func cancellationIsNotReportedAsAFailure() async {
        let transport = SessionsTransport { _, _ in throw CancellationError() }
        let store = DeviceSessions(client: deviceClient(transport), accountID: deviceAccount)

        await store.load()

        #expect(store.loadFailure == nil)
        #expect(!store.loading)
    }
}
