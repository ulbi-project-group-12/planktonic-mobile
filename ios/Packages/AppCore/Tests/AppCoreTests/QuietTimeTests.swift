import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let dndPath = "/api/users/me/dnd"
private let workHoursPath = "/api/users/me/work-hours"
private let quietAccountID = "00000000-0000-4000-8000-0000000000b2"
private let quietNow = Date(timeIntervalSince1970: 1_800_000_000)

private func quietErrorJSON(_ status: Int, code: String = "server.internal", issue: String? = nil) -> String {
    let issueJSON = issue.map {
        #","issues":[{"path":["until"],"code":"\#($0)","message":"Invalid"}]"#
    } ?? ""
    return #"{"statusCode":\#(status),"code":"\#(code)","error":"Error","message":"Error"\#(issueJSON)}"#
}

private actor QuietGate {
    private var held: CheckedContinuation<Void, Never>?
    var isHolding: Bool { held != nil }

    func wait() async {
        await withCheckedContinuation { held = $0 }
    }

    func release() {
        held?.resume()
        held = nil
    }
}

private struct QuietHours: Equatable, Sendable {
    var days: [Int]
    var start: String
    var end: String
}

/// A stateful server for the two own-row settings routes. Writes can be held so tests exercise an
/// answer already on its way rather than sleeping.
private actor QuietTimeBackend {
    private var dndUntil: String?
    private var hours: QuietHours?
    private var hoursReadRaw: String?
    private var dndUnreadableUntil = false
    private var dndReadFailure: (Int, String)?
    private var hoursReadFailure: (Int, String)?
    private var dndWriteAnswerUntil: String?
    private var dndWriteFailure: (status: Int, body: String, apply: Bool)?
    private var hoursWriteFailure: (status: Int, body: String, apply: Bool)?
    private var gates: [String: QuietGate] = [:]
    private var holdNext: Set<String> = []
    private var cancelNextRequests: Set<String> = []
    private var breakNextRequests: [String: URLError.Code] = [:]

    func setDnd(until: String?) { dndUntil = until }
    func setDndBehindScenes(until: String?) { dndUntil = until }
    func setHours(_ value: QuietHours?) { hours = value }
    func setHoursReadRaw(_ raw: String?) { hoursReadRaw = raw }
    func setUnreadableDndUntil() { dndUnreadableUntil = true }
    func answerDndWrite(until: String?) { dndWriteAnswerUntil = until }

    func failDndReads(status: Int = 503, body: String? = nil) {
        dndReadFailure = (status, body ?? quietErrorJSON(status))
    }

    func failHoursReads(status: Int = 503, body: String? = nil) {
        hoursReadFailure = (status, body ?? quietErrorJSON(status))
    }

    func clearReadFailures() {
        dndReadFailure = nil
        hoursReadFailure = nil
    }

    func failNextDndWrite(status: Int, body: String, apply: Bool = false) {
        dndWriteFailure = (status, body, apply)
    }

    func failNextHoursWrite(status: Int, body: String, apply: Bool = false) {
        hoursWriteFailure = (status, body, apply)
    }

    func hold(_ key: String) { holdNext.insert(key) }

    /// The next request with this key ends as a client cancellation, as leaving a screen does.
    func cancelNext(_ key: String) { cancelNextRequests.insert(key) }

    /// The next request with this key ends without an answer. After a time-out the server has done it all
    /// the same; the other codes mean that it never got there.
    func breakNext(_ key: String, _ code: URLError.Code) { breakNextRequests[key] = code }

    func isHolding(_ key: String) async -> Bool {
        await gates[key]?.isHolding ?? false
    }

    func release(_ key: String) async {
        await gates[key]?.release()
    }

    private func waitIfNeeded(_ key: String) async {
        guard holdNext.remove(key) != nil else { return }
        let gate = gates[key] ?? QuietGate()
        gates[key] = gate
        await gate.wait()
    }

    private func dndBody(_ until: String?) -> String {
        if dndUnreadableUntil { return #"{"until":"not-a-date"}"# }
        let value = until.map { #""\#($0)""# } ?? "null"
        return #"{"until":\#(value)}"#
    }

    private func hoursValue() -> String {
        if let hoursReadRaw { return hoursReadRaw }
        guard let hours else { return "null" }
        let days = hours.days.map(String.init).joined(separator: ",")
        return #"{"days":[\#(days)],"start":"\#(hours.start)","end":"\#(hours.end)"}"#
    }

    private static func writtenHours(_ body: String) -> QuietHours?? {
        guard let object = try? JSONSerialization.jsonObject(with: Data(body.utf8)) as? [String: Any],
            let value = object["workHours"]
        else { return nil }
        if value is NSNull { return .some(nil) }
        guard let hours = value as? [String: Any], let days = hours["days"] as? [Int],
            let start = hours["start"] as? String, let end = hours["end"] as? String
        else { return nil }
        return .some(QuietHours(days: days, start: start, end: end))
    }

    func answer(method: String, path: String, body: String) async throws -> (Int, String) {
        if let key = Self.requestKey(method: method, path: path), cancelNextRequests.remove(key) != nil {
            throw CancellationError()
        }
        if let key = Self.requestKey(method: method, path: path), let code = breakNextRequests.removeValue(forKey: key) {
            if code == .timedOut { _ = try await answer(method: method, path: path, body: body) }
            throw URLError(code)
        }
        switch (method, path) {
        case ("GET", dndPath):
            let answer = dndReadFailure.map { ($0.0, $0.1) } ?? (200, dndBody(dndUntil))
            await waitIfNeeded("dndGet")
            return answer
        case ("GET", workHoursPath):
            let answer = hoursReadFailure.map { ($0.0, $0.1) } ?? (200, #"{"workHours":\#(hoursValue())}"#)
            await waitIfNeeded("hoursGet")
            return answer
        case ("PUT", dndPath):
            await waitIfNeeded("dndPut")
            if let dndWriteFailure {
                self.dndWriteFailure = nil
                if dndWriteFailure.apply { dndUntil = dndWriteAnswerUntil }
                return (dndWriteFailure.status, dndWriteFailure.body)
            }
            dndUntil = dndWriteAnswerUntil
            return (200, dndBody(dndWriteAnswerUntil))
        case ("DELETE", dndPath):
            await waitIfNeeded("dndDelete")
            if let dndWriteFailure {
                self.dndWriteFailure = nil
                if dndWriteFailure.apply { dndUntil = nil }
                return (dndWriteFailure.status, dndWriteFailure.body)
            }
            dndUntil = nil
            return (200, #"{"until":null}"#)
        case ("PUT", workHoursPath):
            await waitIfNeeded("hoursPut")
            let written = Self.writtenHours(body) ?? .some(nil)
            if let hoursWriteFailure {
                self.hoursWriteFailure = nil
                if hoursWriteFailure.apply, let written { hours = written }
                return (hoursWriteFailure.status, hoursWriteFailure.body)
            }
            if let written { hours = written }
            return (200, #"{"workHours":\#(hoursValue())}"#)
        default:
            return (404, quietErrorJSON(404, code: "resource.not_found"))
        }
    }

    private static func requestKey(method: String, path: String) -> String? {
        switch (method, path) {
        case ("GET", dndPath): "dndGet"
        case ("GET", workHoursPath): "hoursGet"
        case ("PUT", dndPath): "dndPut"
        case ("DELETE", dndPath): "dndDelete"
        case ("PUT", workHoursPath): "hoursPut"
        default: nil
        }
    }
}

private actor QuietTimeTransport: ClientTransport {
    struct Sent: Sendable {
        let method: String
        let path: String
        let body: String
    }

    private(set) var sent: [Sent] = []
    private let backend: QuietTimeBackend

    init(_ backend: QuietTimeBackend) { self.backend = backend }

    func count(_ method: String, _ path: String) -> Int {
        sent.filter { $0.method == method && $0.path == path }.count
    }

    func lastBody(_ method: String, _ path: String) -> String? {
        sent.last { $0.method == method && $0.path == path }?.body
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        var text = ""
        if let body { text = String(decoding: try await Data(collecting: body, upTo: 1 << 20), as: UTF8.self) }
        text = text.filter { !$0.isWhitespace }
        let method = request.method.rawValue
        let path = String((request.path ?? "").prefix { $0 != "?" })
        sent.append(Sent(method: method, path: path, body: text))
        let (status, answer) = try await backend.answer(method: method, path: path, body: text)
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(asOfApi(status, answer).utf8)))
    }
}

@MainActor private func quietTimeStore(
    _ backend: QuietTimeBackend, clock: ManualClock = ManualClock(), now: Date = quietNow
) -> (store: QuietTimeStore, transport: QuietTimeTransport) {
    let transport = QuietTimeTransport(backend)
    let api: Client = client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
    return (QuietTimeStore(client: api, accountID: quietAccountID, clock: clock, dateNow: { now }), transport)
}

extension QuietTimeStore {
    /// Saves [form] and returns what the screen then shows, or nil when the server does not hold it.
    fileprivate func saving(_ form: WorkHoursForm) async -> WorkHoursForm? {
        await save(form)
        guard !saving, let workHours, workHours == form.hours else { return nil }
        return workHoursFormState?.form
    }

    /// Saves the form on screen; true when it then shows as saved.
    fileprivate func saveShown() async -> Bool {
        await saveWorkHours()
        return workHoursFormState?.saved == true
    }
}

private func jsonObject(_ body: String) throws -> [String: Any] {
    try #require(JSONSerialization.jsonObject(with: Data(body.utf8)) as? [String: Any])
}

private func isoDate(_ text: String?) -> Date? {
    guard let text else { return nil }
    let formatter = ISO8601DateFormatter()
    formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    return formatter.date(from: text) ?? ISO8601DateFormatter().date(from: text)
}

@MainActor
struct QuietTimeTests {
    @Test func activeDndOnlyReportsAFutureEnd() {
        let now = Date(timeIntervalSince1970: 100)
        #expect(activeDnd(until: now.addingTimeInterval(1), now: now) == now.addingTimeInterval(1))
        #expect(activeDnd(until: now, now: now) == nil)
        #expect(activeDnd(until: now.addingTimeInterval(-1), now: now) == nil)
        #expect(activeDnd(until: nil, now: now) == nil)
    }

    @Test func pickerTimeRoundTripsInTheProfileZoneAcrossAClockChange() throws {
        let zone = try #require(TimeZone(identifier: "Europe/Berlin"))
        // This is the conversion the working-hours DatePicker really uses: minutes of day to the
        // picker's carrier date in the profile zone, and the picker's date back to minutes.
        let before = QuietTimeZone.pickerDate(minutes: 570, in: zone, year: 2026, month: 3, day: 28)
        let clockChange = QuietTimeZone.pickerDate(minutes: 570, in: zone, year: 2026, month: 3, day: 29)

        #expect(QuietTimeZone.pickerMinutes(of: before, in: zone) == 570)
        #expect(QuietTimeZone.pickerMinutes(of: clockChange, in: zone) == 570)
        #expect(isoDate("2026-03-28T08:30:00.000Z") == before)
        #expect(isoDate("2026-03-29T07:30:00.000Z") == clockChange)
        #expect(!QuietTimeZone.isSameDay(before, clockChange, in: zone))
        #expect(QuietTimeZone.zone("not/a zone") == .current)
    }

    @Test func sameDayEndIsTimeOnlyAndLaterDayHasTheDate() throws {
        let zone = try #require(TimeZone(identifier: "Europe/Berlin"))
        // March 29 2026 is already on summer time in Berlin (UTC+2).
        let now = try #require(isoDate("2026-03-29T10:00:00.000Z"))
        let sameDay = try #require(isoDate("2026-03-29T13:30:00.000Z"))
        let nextDay = try #require(isoDate("2026-03-30T07:00:00.000Z"))
        let locale = Locale(identifier: "en_US")

        let same = QuietTimeEndFormat.text(for: sameDay, now: now, zone: zone, locale: locale)
        let next = QuietTimeEndFormat.text(for: nextDay, now: now, zone: zone, locale: locale)

        #expect(same == "3:30 PM")
        #expect(next.contains("Mon"))
        #expect(next.contains("Mar"))
        #expect(next.contains("30"))
        #expect(next.contains("9:00"))
    }

    @Test func workHoursFormDefaultsAndValidation() {
        let empty = WorkHoursForm(stored: nil)
        #expect(!empty.enabled)
        #expect(empty.days == [1, 2, 3, 4, 5])
        #expect(empty.start == 9 * 60)
        #expect(empty.end == 18 * 60)
        #expect(empty.validate() == nil)

        let noDays = WorkHoursForm(enabled: true, days: [], start: 540, end: 1080)
        #expect(noDays.validate() == .daysRequired)
        let backwards = WorkHoursForm(enabled: true, days: [1], start: 1080, end: 540)
        #expect(backwards.validate() == .endBeforeStart)
        let equal = WorkHoursForm(enabled: true, days: [1], start: 540, end: 540)
        #expect(equal.validate() == .endBeforeStart)
    }

    @Test func loadShowsDndAndWorkHours() async throws {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T10:30:00.000Z")
        await backend.setHours(QuietHours(days: [1, 3, 5], start: "08:30", end: "17:45"))
        let (store, transport) = quietTimeStore(backend)

        #expect(await store.load())

        #expect(store.loadFailure == nil)
        #expect(store.dndLoaded)
        #expect(store.activeUntil == isoDate("2027-01-15T10:30:00.000Z"))
        #expect(store.workHours != nil)
        #expect(store.workHours??.days == [1, 3, 5])
        #expect(store.workHours??.start == 8 * 60 + 30)
        #expect(store.workHours??.end == 17 * 60 + 45)
        #expect(await transport.count("GET", dndPath) == 1)
        #expect(await transport.count("GET", workHoursPath) == 1)
    }

    @Test func unparseableUntilReadsAsOff() async {
        let backend = QuietTimeBackend()
        await backend.setUnreadableDndUntil()
        let (store, _) = quietTimeStore(backend)

        #expect(await store.load())

        #expect(store.loadFailure == nil)
        #expect(store.dndLoaded)
        #expect(store.activeUntil == nil)
    }

    @Test func invalidWorkHoursTimesAreARetryableLoadFailure() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T10:30:00.000Z")
        await backend.setHoursReadRaw(#"{"days":[1],"start":"9","end":"18:00"}"#)
        let (store, _) = quietTimeStore(backend)

        #expect(!(await store.load()))
        #expect(store.loadFailure?.workHours == .unreadable)
        #expect(store.loadFailure?.dnd == nil)
        #expect(store.activeUntil != nil)
        #expect(!store.workHoursLoaded)

        await backend.setHoursReadRaw(nil)
        await backend.setHours(QuietHours(days: [1], start: "09:00", end: "18:00"))
        #expect(await store.load())
        #expect(store.loadFailure == nil)
        #expect(store.workHours??.start == 540)
    }

    @Test func storedDayOutsideOneToSevenIsDropped() async {
        let backend = QuietTimeBackend()
        await backend.setHours(QuietHours(days: [0, 1, 7, 9], start: "09:00", end: "18:00"))
        let (store, _) = quietTimeStore(backend)

        #expect(await store.load())

        #expect(store.workHours??.days == [1, 7])
    }

    @Test func failedReloadKeepsLoadedSettings() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T10:30:00.000Z")
        await backend.setHours(QuietHours(days: [1], start: "09:00", end: "18:00"))
        let (store, _) = quietTimeStore(backend)
        #expect(await store.load())

        await backend.failDndReads()
        await backend.failHoursReads()
        await backend.setDndBehindScenes(until: nil)
        #expect(!(await store.load()))

        #expect(store.loadFailure?.dnd == .unavailable)
        #expect(store.loadFailure?.workHours == .unavailable)
        #expect(store.activeUntil != nil)
        #expect(store.workHours??.days == [1])
    }

    @Test func forbiddenLoadHidesOnlyThatSectionUntilReadSucceeds() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T10:30:00.000Z")
        await backend.setHours(QuietHours(days: [1], start: "09:00", end: "18:00"))
        let (store, _) = quietTimeStore(backend)
        #expect(await store.load())

        await backend.failDndReads(status: 404)
        #expect(!(await store.load()))
        #expect(!store.dndLoaded)
        #expect(store.workHours??.days == [1])

        await backend.clearReadFailures()
        #expect(await store.load())
        #expect(store.dndLoaded)
    }

    @Test func forbiddenHoursReadHidesHoursUntilReadSucceeds() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T10:30:00.000Z")
        await backend.setHours(QuietHours(days: [1, 2], start: "10:00", end: "16:00"))
        let (store, _) = quietTimeStore(backend)
        #expect(await store.load())

        await backend.failHoursReads(status: 404)
        #expect(!(await store.load()))
        #expect(!store.workHoursLoaded)
        #expect(store.workHoursFormState == nil)
        #expect(store.activeUntil != nil)

        await backend.clearReadFailures()
        #expect(await store.load())
        #expect(store.workHours??.days == [1, 2])
    }

    @Test func cancelledReadIsDroppedWithoutAFailure() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T10:30:00.000Z")
        await backend.setHours(QuietHours(days: [1], start: "09:00", end: "18:00"))
        await backend.cancelNext("dndGet")
        await backend.cancelNext("hoursGet")
        let (store, _) = quietTimeStore(backend)

        #expect(!(await store.load()))

        #expect(store.loadFailure == nil)
        #expect(!store.dndLoaded)
        #expect(!store.workHoursLoaded)

        #expect(await store.load())
        #expect(store.activeUntil == isoDate("2027-01-15T10:30:00.000Z"))
        #expect(store.workHours??.days == [1])
    }

    @Test func dndChoicesSendTheRightBodies() async throws {
        let backend = QuietTimeBackend()
        await backend.answerDndWrite(until: "2027-01-15T10:30:00.000Z")
        let (store, transport) = quietTimeStore(backend, now: quietNow)

        #expect(await store.setDnd(.hour))
        var body = try await jsonObject(#require(transport.lastBody("PUT", dndPath)))
        #expect(body["preset"] as? String == "hour")
        #expect(body["until"] == nil)

        #expect(await store.setDnd(.morning))
        body = try await jsonObject(#require(transport.lastBody("PUT", dndPath)))
        #expect(body["preset"] as? String == "morning")
        #expect(body["until"] == nil)

        #expect(await store.setDnd(.halfHour))
        body = try await jsonObject(#require(transport.lastBody("PUT", dndPath)))
        #expect(body["preset"] as? String == "until")
        #expect(isoDate(body["until"] as? String) == quietNow.addingTimeInterval(30 * 60))

        let picked = quietNow.addingTimeInterval(3 * 3600)
        #expect(await store.setDnd(.until(picked)))
        body = try await jsonObject(#require(transport.lastBody("PUT", dndPath)))
        #expect(body["preset"] as? String == "until")
        #expect(isoDate(body["until"] as? String) == picked)
    }

    @Test func successfulDndAnswerIsShown() async {
        let backend = QuietTimeBackend()
        await backend.answerDndWrite(until: "2027-01-15T10:30:00.000Z")
        let (store, _) = quietTimeStore(backend)

        #expect(await store.setDnd(.hour))

        #expect(store.activeUntil == isoDate("2027-01-15T10:30:00.000Z"))
        #expect(store.dndFailure == nil)
        #expect(!store.changingDnd)
    }

    @Test func activeDndExpiresOnClockWithoutARequest() async {
        let backend = QuietTimeBackend()
        let until = quietNow.addingTimeInterval(1800)
        await backend.answerDndWrite(until: "2027-01-15T10:30:00.000Z")
        let clock = ManualClock()
        let (store, transport) = quietTimeStore(backend, clock: clock, now: quietNow)
        // Make the server's answer exactly half an hour after the injected device date.
        await backend.answerDndWrite(until: {
            let formatter = ISO8601DateFormatter()
            formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
            return formatter.string(from: until)
        }())

        #expect(await store.setDnd(.halfHour))
        #expect(store.activeUntil == until)
        for _ in 0..<1_000 where clock.waiting == 0 { await Task.yield() }
        #expect(clock.waiting == 1)
        let readsBefore = await transport.count("GET", dndPath)

        clock.advance(by: .seconds(1801))
        for _ in 0..<1_000 where store.activeUntil != nil { await Task.yield() }

        #expect(store.activeUntil == nil)
        #expect(await transport.count("GET", dndPath) == readsBefore)
    }

    @Test func newAnswerReplacesExpiryTimer() async {
        let backend = QuietTimeBackend()
        let first = quietNow.addingTimeInterval(600)
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        await backend.answerDndWrite(until: formatter.string(from: first))
        let clock = ManualClock()
        let (store, _) = quietTimeStore(backend, clock: clock, now: quietNow)
        #expect(await store.setDnd(.halfHour))

        let second = quietNow.addingTimeInterval(3600)
        await backend.answerDndWrite(until: formatter.string(from: second))
        #expect(await store.setDnd(.hour))

        clock.advance(by: .seconds(601))
        await Task.yield()
        #expect(store.activeUntil == second)
        clock.advance(by: .seconds(3000))
        for _ in 0..<1_000 where store.activeUntil != nil { await Task.yield() }
        #expect(store.activeUntil == nil)
    }

    @Test func clearDndSendsDeleteAndTurnsOff() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T10:30:00.000Z")
        let (store, transport) = quietTimeStore(backend)
        #expect(await store.load())
        #expect(store.activeUntil != nil)

        #expect(await store.clearDnd())

        #expect(await transport.count("DELETE", dndPath) == 1)
        #expect(store.activeUntil == nil)
        #expect(store.dndFailure == nil)
    }

    @Test func secondTapWhileDndWriteIsOutSendsNothing() async {
        let backend = QuietTimeBackend()
        await backend.answerDndWrite(until: "2027-01-15T10:30:00.000Z")
        await backend.hold("dndPut")
        let (store, transport) = quietTimeStore(backend)

        let writing = Task { await store.setDnd(.hour) }
        while !(await backend.isHolding("dndPut")) { await Task.yield() }
        #expect(store.changingDnd)
        #expect(!(await store.setDnd(.morning)))
        #expect(!(await store.clearDnd()))
        await backend.release("dndPut")
        #expect(await writing.value)

        #expect(await transport.count("PUT", dndPath) == 1)
        #expect(await transport.count("DELETE", dndPath) == 0)
        #expect(!store.changingDnd)
    }

    @Test func failedDndWriteShowsFailureThenReadDecides() async {
        let backend = QuietTimeBackend()
        await backend.setDndBehindScenes(until: "2027-01-15T12:00:00.000Z")
        await backend.failNextDndWrite(status: 503, body: quietErrorJSON(503))
        let (store, transport) = quietTimeStore(backend)
        #expect(await store.load())

        #expect(!(await store.setDnd(.hour)))

        #expect(store.dndFailure == .general)
        #expect(!store.changingDnd)
        #expect(await transport.count("PUT", dndPath) == 1)
        #expect(await transport.count("GET", dndPath) == 2)
        #expect(store.activeUntil == isoDate("2027-01-15T12:00:00.000Z"))
    }

    @Test func lostDndAnswerThatReachedServerIsFoundByRead() async {
        let backend = QuietTimeBackend()
        await backend.answerDndWrite(until: "2027-01-15T09:00:00.000Z")
        await backend.failNextDndWrite(status: 503, body: quietErrorJSON(503), apply: true)
        let (store, _) = quietTimeStore(backend)
        store.screenOpened(UUID(), window: UUID())

        #expect(await store.setDnd(.hour))

        #expect(store.dndFailure == nil)
        #expect(store.activeUntil == isoDate("2027-01-15T09:00:00.000Z"))
        #expect(store.takeNews() == [.dndOn])
    }

    @Test func failedDndReadAfterWriteKeepsTruthfulFailure() async {
        let backend = QuietTimeBackend()
        await backend.failNextDndWrite(status: 503, body: quietErrorJSON(503))
        await backend.failDndReads()
        let (store, _) = quietTimeStore(backend)

        #expect(!(await store.setDnd(.hour)))

        #expect(store.dndFailure == .unconfirmed)
        #expect(store.loadFailure?.dnd == .unavailable)
        #expect(store.activeUntil == nil)
    }

    @Test func dndValidationIssuesMapToFieldFailures() async {
        let backend = QuietTimeBackend()
        await backend.failNextDndWrite(
            status: 400, body: quietErrorJSON(400, code: "validation.failed", issue: "dnd.until_in_past"))
        let (store, _) = quietTimeStore(backend)

        #expect(!(await store.setDnd(.until(quietNow.addingTimeInterval(3600)))))
        #expect(store.dndFailure == .untilInPast)

        await backend.failNextDndWrite(
            status: 400, body: quietErrorJSON(400, code: "validation.failed", issue: "dnd.until_too_far"))
        #expect(!(await store.setDnd(.until(quietNow.addingTimeInterval(3600)))))
        #expect(store.dndFailure == .untilTooFar)
    }

    @Test func halfHourInPastIsTheGeneralFailure() async {
        let backend = QuietTimeBackend()
        await backend.failNextDndWrite(
            status: 400, body: quietErrorJSON(400, code: "validation.failed", issue: "dnd.until_in_past"))
        let (store, _) = quietTimeStore(backend)

        #expect(!(await store.setDnd(.halfHour)))
        #expect(store.dndFailure == .general)
    }

    @Test func workHoursOffSendsLiteralNull() async throws {
        let backend = QuietTimeBackend()
        let (store, transport) = quietTimeStore(backend)
        let form = WorkHoursForm(stored: nil)

        let saved = await store.saving(form)

        #expect(saved == form)
        let body = try #require(await transport.lastBody("PUT", workHoursPath))
        #expect(body.contains(#""workHours":null"#))
    }

    @Test func workHoursSaveSendsSortedDaysAndAnswerReplacesForm() async throws {
        let backend = QuietTimeBackend()
        let (store, transport) = quietTimeStore(backend)
        let form = WorkHoursForm(enabled: true, days: [7, 6, 5, 4, 3, 2, 1], start: 8 * 60 + 15, end: 17 * 60 + 45)

        let saved = await store.saving(form)

        #expect(saved == form)
        let object = try await jsonObject(#require(transport.lastBody("PUT", workHoursPath)))
        let value = try #require(object["workHours"] as? [String: Any])
        #expect(value["days"] as? [Int] == [1, 2, 3, 4, 5, 6, 7])
        #expect(value["start"] as? String == "08:15")
        #expect(value["end"] as? String == "17:45")
        #expect(store.workHours??.days == [1, 2, 3, 4, 5, 6, 7])
        #expect(store.saveFailure == nil)
    }

    @Test func nullAnswerKeepsHoursTypedBehindTheSwitch() async {
        let backend = QuietTimeBackend()
        let (store, _) = quietTimeStore(backend)
        let form = WorkHoursForm(enabled: false, days: [1, 2], start: 10 * 60, end: 16 * 60)

        let saved = await store.saving(form)

        #expect(saved?.enabled == false)
        #expect(saved?.days == [1, 2])
        #expect(saved?.start == 10 * 60)
        #expect(saved?.end == 16 * 60)
    }

    @Test func storeSaveOfNullKeepsTypedHoursAndSavedVisibleAfterAnEchoRead() async throws {
        let backend = QuietTimeBackend()
        await backend.setHours(QuietHours(days: [1, 2], start: "10:00", end: "16:00"))
        let (store, _) = quietTimeStore(backend)
        #expect(await store.load())
        _ = try #require(store.workHoursFormState)
        store.editWorkHours { $0.enabled = false }

        #expect(await store.saveShown())

        var state = try #require(store.workHoursFormState)
        #expect(state.form.enabled == false)
        #expect(state.form.days == [1, 2])
        #expect(state.form.start == 600)
        #expect(state.form.end == 960)
        #expect(!state.dirty)
        #expect(state.saved)

        // The same server value read afterwards is only an echo of the save: it must neither
        // replace the hours hidden behind the switch nor wipe the saved marker.
        #expect(await store.load())
        state = try #require(store.workHoursFormState)
        #expect(state.form.days == [1, 2])
        #expect(state.form.start == 600)
        #expect(state.form.end == 960)
        #expect(!state.dirty)
        #expect(state.saved)
    }

    @Test func editsMadeWhileStoreSaveIsOutSurviveTheAnswer() async throws {
        let backend = QuietTimeBackend()
        await backend.setHours(QuietHours(days: [1], start: "09:00", end: "18:00"))
        await backend.hold("hoursPut")
        let (store, _) = quietTimeStore(backend)
        #expect(await store.load())
        store.editWorkHours { $0.start = 600 }

        let saving = Task { await store.saveShown() }
        while !(await backend.isHolding("hoursPut")) { await Task.yield() }
        store.editWorkHours { form in
            form.days.insert(2)
            form.end = 900
        }
        await backend.release("hoursPut")
        #expect(!(await saving.value))

        let state = try #require(store.workHoursFormState)
        #expect(state.form.days == [1, 2])
        #expect(state.form.start == 600)
        #expect(state.form.end == 900)
        #expect(state.dirty)
        #expect(!state.saved)
    }

    @Test func workHoursValidationSendsNothing() async {
        let backend = QuietTimeBackend()
        let (store, transport) = quietTimeStore(backend)

        #expect(await store.saving(WorkHoursForm(enabled: true, days: [], start: 540, end: 1080)) == nil)
        #expect(store.saveFailure == .daysRequired)
        #expect(await store.saving(WorkHoursForm(enabled: true, days: [1], start: 1080, end: 540)) == nil)
        #expect(store.saveFailure == .endBeforeStart)
        #expect(await transport.count("PUT", workHoursPath) == 0)
    }

    @Test func workHoursIssueMapsToSameText() async {
        let backend = QuietTimeBackend()
        await backend.failNextHoursWrite(
            status: 400, body: quietErrorJSON(400, code: "validation.failed", issue: "work_hours.end_before_start"))
        let (store, _) = quietTimeStore(backend)

        #expect(await store.saving(WorkHoursForm(enabled: true, days: [1], start: 540, end: 1080)) == nil)
        #expect(store.saveFailure == .endBeforeStart)
        #expect(!store.saving)
    }

    @Test func failedHoursWriteShowsFailureThenReadDecides() async throws {
        let backend = QuietTimeBackend()
        await backend.setHours(QuietHours(days: [1], start: "09:00", end: "18:00"))
        let (store, transport) = quietTimeStore(backend)
        #expect(await store.load())
        store.editWorkHours { form in
            form.days = [2]
            form.start = 600
            form.end = 960
        }
        await backend.failNextHoursWrite(status: 503, body: quietErrorJSON(503))

        #expect(!(await store.saveShown()))

        #expect(await transport.count("GET", workHoursPath) == 2)
        #expect(store.workHours??.days == [1])
        #expect(store.workHours??.start == 540)
        let state = try #require(store.workHoursFormState)
        #expect(state.form.days == [2])
        #expect(state.form.start == 600)
        #expect(state.dirty)
        #expect(!state.saved)
        #expect(store.saveFailure == .general)
    }

    @Test func editingAfterAFailedHoursSaveClearsTheOldFailure() async {
        let backend = QuietTimeBackend()
        await backend.setHours(QuietHours(days: [1], start: "09:00", end: "18:00"))
        await backend.failNextHoursWrite(status: 503, body: quietErrorJSON(503))
        let (store, _) = quietTimeStore(backend)
        #expect(await store.load())
        store.editWorkHours { $0.start = 600 }
        #expect(!(await store.saveShown()))
        #expect(store.saveFailure == .general)

        store.editWorkHours { $0.end = 900 }

        #expect(store.saveFailure == nil)
    }

    @Test func forbiddenDndWriteHidesDndWhenTheReadCannotBringItBack() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T10:30:00.000Z")
        let (store, _) = quietTimeStore(backend)
        #expect(await store.load())
        #expect(store.activeUntil != nil)

        await backend.failNextDndWrite(status: 404, body: quietErrorJSON(404, code: "users.dnd_not_found"))
        await backend.failDndReads(status: 503)
        #expect(!(await store.setDnd(.hour)))

        #expect(!store.dndLoaded)
        #expect(store.activeUntil == nil)
    }

    @Test func forbiddenDndClearHidesDndWhenTheReadCannotBringItBack() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T10:30:00.000Z")
        let (store, _) = quietTimeStore(backend)
        #expect(await store.load())
        #expect(store.activeUntil != nil)

        await backend.failNextDndWrite(status: 404, body: quietErrorJSON(404, code: "users.dnd_not_found"))
        await backend.failDndReads(status: 503)
        #expect(!(await store.clearDnd()))

        #expect(!store.dndLoaded)
        #expect(store.activeUntil == nil)
    }

    @Test func forbiddenHoursWriteHidesHoursWhenTheReadCannotBringItBack() async {
        let backend = QuietTimeBackend()
        await backend.setHours(QuietHours(days: [1, 2], start: "10:00", end: "16:00"))
        let (store, _) = quietTimeStore(backend)
        #expect(await store.load())
        #expect(store.workHours??.days == [1, 2])

        await backend.failNextHoursWrite(status: 404, body: quietErrorJSON(404, code: "users.work_hours_not_found"))
        await backend.failHoursReads(status: 503)
        #expect(await store.saving(WorkHoursForm(enabled: false, days: [1, 2], start: 600, end: 960)) == nil)

        #expect(!store.workHoursLoaded)
        #expect(store.workHoursFormState == nil)
    }

    @Test func cancelledDndWriteShowsNoFailureAndIsReadBack() async {
        let backend = QuietTimeBackend()
        await backend.cancelNext("dndPut")
        let (store, transport) = quietTimeStore(backend)

        #expect(!(await store.setDnd(.hour)))

        #expect(store.dndFailure == nil)
        #expect(await transport.count("GET", dndPath) == 1)
    }

    @Test func cancelledHoursWriteShowsNoFailureAndIsReadBack() async {
        let backend = QuietTimeBackend()
        await backend.cancelNext("hoursPut")
        let (store, transport) = quietTimeStore(backend)

        #expect(await store.saving(WorkHoursForm(enabled: true, days: [1], start: 540, end: 1080)) == nil)

        #expect(store.saveFailure == nil)
        #expect(await transport.count("GET", workHoursPath) == 1)
    }

    @Test func secondSaveWhileSavingSendsNothing() async {
        let backend = QuietTimeBackend()
        await backend.hold("hoursPut")
        let (store, transport) = quietTimeStore(backend)
        let form = WorkHoursForm(enabled: true, days: [1], start: 540, end: 1080)

        let saving = Task { await store.saving(form) }
        while !(await backend.isHolding("hoursPut")) { await Task.yield() }
        #expect(store.saving)
        #expect(await store.saving(form) == nil)
        await backend.release("hoursPut")
        #expect(await saving.value != nil)

        #expect(await transport.count("PUT", workHoursPath) == 1)
        #expect(!store.saving)
    }

    @Test func loadAskedDuringAWriteRunsAfterTheWrite() async {
        let backend = QuietTimeBackend()
        await backend.answerDndWrite(until: "2027-01-15T10:30:00.000Z")
        await backend.hold("dndPut")
        let (store, transport) = quietTimeStore(backend)

        let writing = Task { await store.setDnd(.hour) }
        while !(await backend.isHolding("dndPut")) { await Task.yield() }

        #expect(!(await store.load()))
        #expect(await transport.count("GET", dndPath) == 0)

        await backend.release("dndPut")
        #expect(await writing.value)
        #expect(store.activeUntil == isoDate("2027-01-15T10:30:00.000Z"))
        #expect(await transport.count("GET", dndPath) == 1)
    }

    @Test func writeAnswerOverlappingAReadWinsAndFreshReadFollows() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T09:00:00.000Z")
        await backend.answerDndWrite(until: "2027-01-15T10:30:00.000Z")
        await backend.hold("dndGet")
        await backend.hold("dndPut")
        let (store, transport) = quietTimeStore(backend)

        let loading = Task { await store.load() }
        while !(await backend.isHolding("dndGet")) { await Task.yield() }
        let writing = Task { await store.setDnd(.hour) }
        while !(await backend.isHolding("dndPut")) { await Task.yield() }
        // The overlapping read answers while the write is still out. Its older value must not be
        // applied even for a moment, and no second load is asked for here: the overlap itself must
        // be enough to schedule the authoritative read after the write.
        await backend.release("dndGet")
        _ = await loading.value
        #expect(!store.dndLoaded)
        #expect(store.activeUntil == nil)
        await backend.release("dndPut")
        #expect(await writing.value)

        #expect(store.activeUntil == isoDate("2027-01-15T10:30:00.000Z"))
        #expect(await transport.count("GET", dndPath) == 2)
    }

    @Test func loadAnswerOlderThanNewerLoadIsDropped() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: nil)
        await backend.hold("dndGet")
        let (store, _) = quietTimeStore(backend)

        let stale = Task { await store.load() }
        while !(await backend.isHolding("dndGet")) { await Task.yield() }
        await backend.setDndBehindScenes(until: "2027-01-15T12:00:00.000Z")
        #expect(await store.load())
        #expect(store.activeUntil == isoDate("2027-01-15T12:00:00.000Z"))
        await backend.release("dndGet")
        _ = await stale.value

        await Task.yield()
        #expect(store.activeUntil == isoDate("2027-01-15T12:00:00.000Z"))
    }

    @Test func foregroundOrRefreshReadShowsAnotherDevicesChange() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: nil)
        let (store, _) = quietTimeStore(backend)
        #expect(await store.load())
        #expect(store.activeUntil == nil)

        await backend.setDndBehindScenes(until: "2027-01-15T12:00:00.000Z")
        #expect(await store.load())

        #expect(store.activeUntil == isoDate("2027-01-15T12:00:00.000Z"))
    }

    @Test func answerAfterRetireChangesNothing() async {
        let backend = QuietTimeBackend()
        await backend.answerDndWrite(until: "2027-01-15T10:30:00.000Z")
        await backend.hold("dndPut")
        let (store, transport) = quietTimeStore(backend)

        let writing = Task { await store.setDnd(.hour) }
        while !(await backend.isHolding("dndPut")) { await Task.yield() }
        store.retire()
        await backend.release("dndPut")
        // Not a success for the caller: nothing may be announced after the sign-out.
        #expect(!(await writing.value))

        #expect(!store.dndLoaded)
        #expect(store.activeUntil == nil)
        #expect(store.dndFailure == nil)
        #expect(await transport.count("GET", dndPath) == 0)
    }

    @Test func retiredStoreSendsNothing() async {
        let backend = QuietTimeBackend()
        let (store, transport) = quietTimeStore(backend)
        store.retire()

        #expect(!(await store.load()))
        #expect(!(await store.setDnd(.hour)))
        #expect(!(await store.clearDnd()))
        #expect(await store.saving(WorkHoursForm(stored: nil)) == nil)

        #expect(await transport.sent.isEmpty)
    }

    @Test func retireCancelsExpiryTimer() async {
        let backend = QuietTimeBackend()
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        await backend.answerDndWrite(until: formatter.string(from: quietNow.addingTimeInterval(600)))
        let clock = ManualClock()
        let (store, _) = quietTimeStore(backend, clock: clock, now: quietNow)
        #expect(await store.setDnd(.halfHour))
        for _ in 0..<1_000 where clock.waiting == 0 { await Task.yield() }
        #expect(clock.waiting == 1)

        store.retire()

        for _ in 0..<1_000 where clock.waiting != 0 { await Task.yield() }
        #expect(clock.waiting == 0)
    }

    // MARK: Screens and the form's life

    private static let window = UUID()
    private static let monTue = QuietHours(days: [1, 2], start: "10:00", end: "16:00")
    private static let weekend = QuietHours(days: [6, 7], start: "11:00", end: "12:00")

    private func openedStore(
        _ backend: QuietTimeBackend, _ screen: UUID
    ) async -> (store: QuietTimeStore, transport: QuietTimeTransport) {
        await backend.setHours(Self.monTue)
        let (store, transport) = quietTimeStore(backend)
        store.screenOpened(screen, window: Self.window)
        #expect(await store.load())
        return (store, transport)
    }

    /// The gate's steps: an unsaved "off" was shown as the stored setting on the next visit, and Save
    /// overwrote what another device had saved meanwhile.
    @Test func unsavedHoursDoNotOutliveTheScreenNorOverwriteNewerOnes() async throws {
        let backend = QuietTimeBackend()
        let screen = UUID()
        let (store, transport) = await openedStore(backend, screen)
        store.editWorkHours { $0.enabled = false }
        store.screenClosed(screen)

        await backend.setHours(Self.weekend)
        #expect(await store.load())
        store.screenOpened(screen, window: Self.window)
        #expect(await store.load())

        let state = try #require(store.workHoursFormState)
        #expect(state.form == WorkHoursForm(enabled: true, days: [6, 7], start: 660, end: 720))
        #expect(!state.changedElsewhere)
        #expect(await store.saveShown())
        #expect(try #require(await transport.lastBody("PUT", workHoursPath)).contains("[6,7]"))
    }

    @Test func editsLastUntilTheLastOfTwoScreensCloses() async {
        let backend = QuietTimeBackend()
        let (first, second, otherWindow) = (UUID(), UUID(), UUID())
        let (store, _) = await openedStore(backend, first)
        store.screenOpened(second, window: otherWindow)
        store.editWorkHours { $0.start = 540 }

        store.screenClosed(first)
        #expect(store.workHoursFormState?.phase == .dirty)
        // The scene of the second window ends; the late onDisappear of its screen changes nothing more.
        store.windowClosed(otherWindow)
        #expect(store.workHoursFormState?.phase == .clean)
        store.screenOpened(first, window: Self.window)
        store.editWorkHours { $0.start = 540 }
        store.screenClosed(second)
        #expect(store.workHoursFormState?.phase == .dirty)
    }

    @Test func anotherDevicesChangeUnderEditsIsShownAndSaidOnce() async {
        let backend = QuietTimeBackend()
        let (store, _) = await openedStore(backend, UUID())
        store.editWorkHours { $0.start = 540 }
        await backend.setHours(Self.weekend)

        #expect(await store.load())
        #expect(await store.load())

        #expect(store.workHoursFormState?.form.start == 540)
        #expect(store.workHoursFormState?.changedElsewhere == true)
        #expect(store.takeNews() == [.workHoursChangedElsewhere])
    }

    @Test func lostHoursAnswerThatReachedTheServerSettlesAsSaved() async {
        let backend = QuietTimeBackend()
        let (store, _) = await openedStore(backend, UUID())
        store.editWorkHours { $0.start = 540 }
        await backend.failNextHoursWrite(status: 503, body: quietErrorJSON(503), apply: true)

        #expect(await store.saveShown())

        #expect(store.saveFailure == nil)
        #expect(store.workHoursFormState?.phase == .saved)
        #expect(store.takeNews() == [.workHoursSaved])
    }

    @Test func lostHoursAnswerIsSettledByALaterReadWhenTheFirstFailed() async {
        let backend = QuietTimeBackend()
        let (store, _) = await openedStore(backend, UUID())
        store.editWorkHours { $0.start = 540 }
        await backend.failNextHoursWrite(status: 503, body: quietErrorJSON(503), apply: true)
        await backend.failHoursReads()
        #expect(!(await store.saveShown()))
        #expect(store.saveFailure == .unconfirmed)

        await backend.clearReadFailures()
        #expect(await store.load())

        #expect(store.saveFailure == nil)
        #expect(store.workHoursFormState?.phase == .saved)
        #expect(store.takeNews() == [.workHoursFailed(.unconfirmed), .workHoursSaved])
    }

    @Test(arguments: [false, true])
    func aSaveAnsweredAfterTheScreenClosedSaysNothingWhenItWasStored(answerLost: Bool) async {
        let backend = QuietTimeBackend()
        let screen = UUID()
        let (store, _) = await openedStore(backend, screen)
        store.editWorkHours { $0.start = 540 }
        if answerLost { await backend.failNextHoursWrite(status: 503, body: quietErrorJSON(503), apply: true) }
        await backend.hold("hoursPut")
        let saving = Task { await store.saveShown() }
        while !(await backend.isHolding("hoursPut")) { await Task.yield() }

        store.screenClosed(screen)
        #expect(store.workHoursFormState?.phase == .saving)
        await backend.release("hoursPut")
        #expect(!(await saving.value))
        store.screenOpened(screen, window: Self.window)
        #expect(await store.load())

        #expect(store.workHoursFormState?.phase == .clean)
        #expect(store.workHoursFormState?.form.start == 540)
        #expect(store.takeNews().isEmpty)
    }

    @Test func aSaveThatFailedAfterTheScreenClosedIsSaidOnceOnReturn() async {
        let backend = QuietTimeBackend()
        let screen = UUID()
        let (store, _) = await openedStore(backend, screen)
        store.editWorkHours { $0.start = 540 }
        await backend.failNextHoursWrite(status: 503, body: quietErrorJSON(503))
        await backend.hold("hoursPut")
        let saving = Task { await store.saveShown() }
        while !(await backend.isHolding("hoursPut")) { await Task.yield() }
        store.screenClosed(screen)
        await backend.release("hoursPut")
        #expect(!(await saving.value))
        #expect(store.takeNews().isEmpty)

        store.screenOpened(screen, window: Self.window)
        #expect(store.saveFailure == .general)
        #expect(store.workHoursFormState?.form.start == 600)
        #expect(store.takeNews() == [.workHoursFailed(.general)])

        store.screenClosed(screen)
        store.screenOpened(screen, window: Self.window)
        #expect(store.saveFailure == nil)
        #expect(store.takeNews().isEmpty)
    }

    /// The scene of a window can end before its screen says that it disappeared.
    @Test func aLateGoodbyeOfAClosedScreenDoesNotSwallowTheFailure() async {
        let backend = QuietTimeBackend()
        let screen = UUID()
        let (store, _) = await openedStore(backend, screen)
        store.editWorkHours { $0.start = 540 }
        await backend.failNextHoursWrite(status: 503, body: quietErrorJSON(503))
        await backend.hold("hoursPut")
        let saving = Task { await store.saveShown() }
        while !(await backend.isHolding("hoursPut")) { await Task.yield() }
        store.windowClosed(Self.window)
        await backend.release("hoursPut")
        #expect(!(await saving.value))

        store.screenClosed(screen)

        #expect(store.saveFailure == .general)
    }

    @Test func aChangeElsewhereIsSaidAgainToAScreenOpenedDuringTheSave() async {
        let backend = QuietTimeBackend()
        let screen = UUID()
        let (store, _) = await openedStore(backend, screen)
        store.editWorkHours { $0.start = 540 }
        await backend.setHours(Self.weekend)
        #expect(await store.load())
        await backend.hold("hoursPut")
        let saving = Task { await store.saveShown() }
        while !(await backend.isHolding("hoursPut")) { await Task.yield() }
        store.screenClosed(screen)

        store.screenOpened(screen, window: Self.window)

        #expect(store.takeNews() == [.workHoursChangedElsewhere])
        await backend.release("hoursPut")
        _ = await saving.value
        #expect(store.workHoursFormState?.changedElsewhere == false)
    }

    @Test func anOldDndFailureIsNotTheNextVisitsNews() async {
        let backend = QuietTimeBackend()
        let screen = UUID()
        let (store, _) = await openedStore(backend, screen)
        await backend.failNextDndWrite(status: 503, body: quietErrorJSON(503))
        #expect(!(await store.setDnd(.hour)))
        store.screenOpened(UUID(), window: UUID())
        #expect(store.dndFailure == .general)

        store.windowClosed(Self.window)
        #expect(store.dndFailure == .general)
        let (other, _) = await openedStore(backend, screen)
        await backend.failNextDndWrite(status: 503, body: quietErrorJSON(503))
        #expect(!(await other.setDnd(.hour)))
        other.screenClosed(screen)
        other.screenOpened(screen, window: Self.window)

        #expect(other.dndFailure == nil)
    }

    @Test func savedIsNotSaidOnTheNextVisit() async {
        let backend = QuietTimeBackend()
        let screen = UUID()
        let (store, _) = await openedStore(backend, screen)
        store.editWorkHours { $0.start = 540 }
        #expect(await store.saveShown())

        store.screenClosed(screen)
        store.screenOpened(screen, window: Self.window)

        #expect(store.workHoursFormState?.phase == .clean)
        #expect(store.workHoursFormState?.form.start == 540)
        #expect(store.takeNews().isEmpty)
    }

    @Test func theSameRefusalIsSaidAgainAndTwoWindowsSayItOnce() async {
        let backend = QuietTimeBackend()
        let (store, _) = await openedStore(backend, UUID())
        store.screenOpened(UUID(), window: UUID())
        store.editWorkHours { $0.days = [] }

        for _ in 0..<2 {
            let before = store.newsCount
            #expect(!(await store.saveShown()))
            #expect(store.newsCount == before + 1)
            #expect(store.takeNews() == [.workHoursFailed(.daysRequired)])
            // The other window sees the same change and asks too.
            #expect(store.takeNews().isEmpty)
        }
    }

    @Test func dndNewsIsSaidPerChangeAndNeverAfterTheScreenOrTheSignIn() async {
        let backend = QuietTimeBackend()
        let screen = UUID()
        let (store, _) = await openedStore(backend, screen)
        await backend.answerDndWrite(until: "2027-01-15T10:30:00.000Z")
        #expect(await store.setDnd(.hour))
        #expect(await store.clearDnd())
        #expect(store.takeNews() == [.dndOn, .dndOff])
        for _ in 0..<2 {
            await backend.failNextDndWrite(status: 503, body: quietErrorJSON(503))
            #expect(!(await store.setDnd(.hour)))
            #expect(store.takeNews() == [.dndFailed(.general)])
        }

        store.screenClosed(screen)
        #expect(await store.setDnd(.hour))
        #expect(store.takeNews().isEmpty)

        store.screenOpened(screen, window: Self.window)
        await backend.hold("dndDelete")
        let clearing = Task { await store.clearDnd() }
        while !(await backend.isHolding("dndDelete")) { await Task.yield() }
        store.retire()
        await backend.release("dndDelete")
        #expect(!(await clearing.value))
        #expect(store.takeNews().isEmpty)
    }

    @Test(arguments: [401, 403, 404])
    func aRefusedHoursSaveIsShownAndNothingTypedPassesForStored(status: Int) async {
        let backend = QuietTimeBackend()
        let (store, _) = await openedStore(backend, UUID())
        store.editWorkHours { $0.start = 540 }
        // This client has no session middleware, so a 401 reaches the store as any other refusal; in the
        // app a 401 that cannot be refreshed ends the session, which retires the store.
        await backend.failNextHoursWrite(status: status, body: quietErrorJSON(status))

        #expect(!(await store.saveShown()))

        #expect(store.saveFailure == .general)
        // After a 403 or 404 the hours are shown as read again, without the refused edit.
        #expect(store.workHoursFormState?.form.start == (status == 401 ? 540 : 600))
        #expect(store.workHoursFormState?.dirty == (status == 401))
    }

    @Test func hoursAnswerAfterSignOutChangesNothing() async {
        let backend = QuietTimeBackend()
        let (store, transport) = await openedStore(backend, UUID())
        store.editWorkHours { $0.start = 540 }
        await backend.hold("hoursPut")
        let saving = Task { await store.saving(WorkHoursForm(enabled: true, days: [1], start: 540, end: 960)) }
        while !(await backend.isHolding("hoursPut")) { await Task.yield() }
        let reads = await transport.count("GET", workHoursPath)

        store.retire()
        await backend.release("hoursPut")

        #expect(await saving.value == nil)
        #expect(store.workHoursFormState == nil)
        #expect(!store.workHoursLoaded)
        #expect(store.saveFailure == nil)
        #expect(store.takeNews().isEmpty)
        #expect(await transport.count("GET", workHoursPath) == reads)
        store.screenOpened(UUID(), window: Self.window)
        store.editWorkHours { $0.start = 1 }
        #expect(store.workHoursFormState == nil)
    }

    // MARK: The two sections do not wait for each other

    /// The read that settles a lost answer is the hours' own: a DnD write that is out neither delays it
    /// nor lets the save end without it.
    @Test func aLostHoursAnswerIsSettledWhileADndWriteIsStillOut() async {
        let backend = QuietTimeBackend()
        let (store, transport) = await openedStore(backend, UUID())
        await backend.answerDndWrite(until: "2027-01-15T10:30:00.000Z")
        await backend.hold("dndPut")
        let pausing = Task { await store.setDnd(.hour) }
        while !(await backend.isHolding("dndPut")) { await Task.yield() }
        store.editWorkHours { $0.start = 540 }
        await backend.failNextHoursWrite(status: 503, body: quietErrorJSON(503), apply: true)

        #expect(await store.saveShown())

        #expect(store.changingDnd)
        #expect(!store.saving)
        #expect(store.saveFailure == nil)
        #expect(store.workHoursFormState?.saved == true)
        #expect(store.takeNews() == [.workHoursSaved])
        #expect(await transport.count("GET", workHoursPath) == 2)
        await backend.release("dndPut")
        #expect(await pausing.value)
    }

    /// A refresh asked while that read is out must not take its place and let the save end early.
    @Test func aRefreshDuringTheReadAfterALostAnswerWaitsForIt() async {
        let backend = QuietTimeBackend()
        let (store, transport) = await openedStore(backend, UUID())
        store.editWorkHours { $0.start = 540 }
        await backend.failNextHoursWrite(status: 503, body: quietErrorJSON(503), apply: true)
        await backend.hold("hoursGet")
        let saving = Task { await store.saveShown() }
        while !(await backend.isHolding("hoursGet")) { await Task.yield() }

        #expect(!(await store.load()))
        #expect(await transport.count("GET", workHoursPath) == 2)
        #expect(store.saving)
        #expect(store.takeNews().isEmpty)
        await backend.release("hoursGet")
        _ = await saving.value

        #expect(store.saveFailure == nil)
        #expect(store.takeNews() == [.workHoursSaved])
        // The refresh was asked later than that read, so it is still made.
        #expect(await transport.count("GET", workHoursPath) == 3)
    }

    @Test(arguments: ["dndGet", "hoursGet"])
    func aSlowSectionDoesNotHoldTheOtherBack(slow: String) async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T10:30:00.000Z")
        await backend.setHours(Self.monTue)
        await backend.hold(slow)
        let (store, _) = quietTimeStore(backend)
        let loading = Task { await store.load() }
        while !(await backend.isHolding(slow)) { await Task.yield() }

        for _ in 0..<10_000 where !(slow == "dndGet" ? store.workHoursLoaded : store.dndLoaded) {
            await Task.yield()
        }

        #expect(store.dndLoaded == (slow == "hoursGet"))
        #expect(store.workHoursLoaded == (slow == "dndGet"))
        #expect(store.loadingDnd || store.loadingWorkHours)
        await backend.release(slow)
        #expect(await loading.value)
        #expect(store.dndLoaded && store.workHoursLoaded)
        #expect(!store.loadingDnd && !store.loadingWorkHours)
    }

    @Test func anOlderHoursReadIsDropped() async {
        let backend = QuietTimeBackend()
        await backend.setHours(Self.monTue)
        await backend.hold("hoursGet")
        let (store, _) = quietTimeStore(backend)
        let stale = Task { await store.load() }
        while !(await backend.isHolding("hoursGet")) { await Task.yield() }
        await backend.setHours(Self.weekend)
        #expect(await store.load())

        await backend.release("hoursGet")
        #expect(!(await stale.value))

        #expect(store.workHours??.days == [6, 7])
    }

    @Test func anHoursReadAskedBeforeASaveIsDropped() async {
        let backend = QuietTimeBackend()
        let (store, transport) = await openedStore(backend, UUID())
        await backend.hold("hoursGet")
        let stale = Task { await store.load() }
        while !(await backend.isHolding("hoursGet")) { await Task.yield() }
        store.editWorkHours { $0.start = 540 }
        await backend.hold("hoursPut")
        let saving = Task { await store.saveShown() }
        while !(await backend.isHolding("hoursPut")) { await Task.yield() }

        await backend.release("hoursGet")
        #expect(!(await stale.value))
        #expect(store.workHours??.start == 600)
        await backend.release("hoursPut")
        _ = await saving.value

        #expect(store.workHours??.start == 540)
        #expect(await transport.count("GET", workHoursPath) == 3)
    }

    /// The change was made on a visit that is over: it settles, but it is not the new visit's news.
    @Test(arguments: [false, true], [false, true])
    func aDndChangeOfAnOldVisitSettlesInSilence(turnsOn: Bool, fails: Bool) async {
        let backend = QuietTimeBackend()
        let screen = UUID()
        await backend.setDnd(until: turnsOn ? nil : "2027-01-15T10:30:00.000Z")
        await backend.answerDndWrite(until: "2027-01-15T10:30:00.000Z")
        let (store, _) = await openedStore(backend, screen)
        if fails { await backend.failNextDndWrite(status: 503, body: quietErrorJSON(503)) }
        let key = turnsOn ? "dndPut" : "dndDelete"
        await backend.hold(key)
        let changing = Task { turnsOn ? await store.setDnd(.hour) : await store.clearDnd() }
        while !(await backend.isHolding(key)) { await Task.yield() }

        store.screenClosed(screen)
        store.screenOpened(screen, window: Self.window)
        #expect(store.changingDnd)
        await backend.release(key)
        #expect(await changing.value == !fails)

        #expect(store.takeNews().isEmpty)
        #expect(store.dndFailure == nil)
        #expect(!store.changingDnd)
        #expect((store.activeUntil != nil) == (turnsOn != fails))
    }

    @Test(arguments: ["+9:00", "-0:30", "09:+5", "09:-0", "٠٩:00", "9:00", "24:00", "09:60"])
    func aTimeThatIsNotTwoDigitsEachIsUnreadable(text: String) {
        #expect(WorkHours.minutes(of: text) == nil)
        #expect(WorkHours.minutes(of: "09:05") == 545)
    }

    /// A refusal is an answer: nothing was stored, also when the read after it fails.
    @Test func aRefusedSaveIsNotCalledUnconfirmed() async {
        let backend = QuietTimeBackend()
        let (store, _) = await openedStore(backend, UUID())
        store.editWorkHours { $0.start = 540 }
        await backend.failNextHoursWrite(status: 400, body: quietErrorJSON(400, code: "validation.failed"))
        await backend.failHoursReads()

        #expect(!(await store.saveShown()))

        #expect(store.saveFailure == .general)
    }

    /// A write that fails after the sign-out owes no read: that request would be the next account's.
    @Test(arguments: ["dndPut", "hoursPut"])
    func aWriteThatFailsAfterSignOutAsksForNothing(key: String) async {
        let backend = QuietTimeBackend()
        let (store, transport) = await openedStore(backend, UUID())
        store.editWorkHours { $0.start = 540 }
        await backend.failNextDndWrite(status: 503, body: quietErrorJSON(503))
        await backend.failNextHoursWrite(status: 503, body: quietErrorJSON(503))
        await backend.hold(key)
        let writing = Task { key == "dndPut" ? await store.setDnd(.hour) : await store.saveShown() }
        while !(await backend.isHolding(key)) { await Task.yield() }
        let requests = await transport.sent.count

        store.retire()
        await backend.release(key)

        #expect(!(await writing.value))
        #expect(await transport.sent.count == requests)
        #expect(!store.saving && !store.changingDnd && !store.loadingDnd && !store.loadingWorkHours)
    }

    @Test(arguments: ["dndGet", "hoursGet"])
    func aReadAnsweredAfterSignOutShowsNothing(key: String) async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T10:30:00.000Z")
        await backend.setHours(Self.monTue)
        await backend.hold(key)
        let (store, _) = quietTimeStore(backend)
        let loading = Task { await store.load() }
        while !(await backend.isHolding(key)) { await Task.yield() }

        store.retire()
        await backend.release(key)

        #expect(!(await loading.value))
        #expect(!store.dndLoaded && !store.workHoursLoaded && !store.loadingDnd && !store.loadingWorkHours)
        #expect(store.loadFailure == nil)
    }

    /// Whichever section ends last, the other's outcome stays.
    @Test(arguments: ["dndGet", "hoursGet"], [false, true])
    func eachSectionKeepsItsOwnLoadFailure(last: String, lastFails: Bool) async {
        let backend = QuietTimeBackend()
        let dndIsLast = last == "dndGet"
        if lastFails || !dndIsLast { await backend.failDndReads() }
        if lastFails || dndIsLast { await backend.failHoursReads() }
        await backend.hold(last)
        let (store, _) = quietTimeStore(backend)
        let loading = Task { await store.load() }
        while !(await backend.isHolding(last)) { await Task.yield() }
        for _ in 0..<10_000 where store.loadFailure == nil { await Task.yield() }
        await backend.release(last)
        #expect(!(await loading.value))

        #expect(store.loadFailure?.dnd == (lastFails || !dndIsLast ? .unavailable : nil))
        #expect(store.loadFailure?.workHours == (lastFails || dndIsLast ? .unavailable : nil))
    }

    // MARK: Lost answers of "do not disturb"

    /// What a read after a lost change finds, and what is then said. It is 08:00 in UTC, and the store knew
    /// an end at 12:00 before the change.
    private struct LostDnd: Sendable {
        let choice: DndChoice?
        let found: String?
        let failure: DndFailure?

        init(_ choice: DndChoice?, _ time: String?, _ failure: DndFailure?, day: Int = 15) {
            (self.choice, self.failure) = (choice, failure)
            found = time.map { "2027-01-\(day)T\($0).000Z" }
        }
    }

    private nonisolated static let lostDnd: [LostDnd] = [
        LostDnd(.halfHour, "08:30:00", nil),
        LostDnd(.halfHour, "12:00:00", .offline),
        LostDnd(.halfHour, nil, .offline),
        // The server counts an hour from its own clock.
        LostDnd(.hour, "09:00:40", nil),
        LostDnd(.hour, "12:00:00", .offline),
        // Changed, but not to what this clock expects: another device, or a clock that is wrong.
        LostDnd(.hour, "09:10:00", .unconfirmed),
        LostDnd(.hour, nil, .offline),
        LostDnd(.morning, "09:00:00", nil),
        LostDnd(.morning, "09:30:00", .unconfirmed),
        // Nine o'clock, but days ahead: a time somebody picked.
        LostDnd(.morning, "09:00:00", .unconfirmed, day: 18),
        LostDnd(.morning, "12:00:00", .offline),
        LostDnd(.until(quietNow.addingTimeInterval(3 * 3600)), "11:00:00", nil),
        LostDnd(.until(quietNow.addingTimeInterval(3 * 3600)), "11:30:00", .offline),
        // Over before the read came back: off proves nothing.
        LostDnd(.until(quietNow), nil, .unconfirmed),
        LostDnd(nil, nil, nil),
        LostDnd(nil, "12:00:00", .offline),
    ]

    @Test(arguments: lostDnd.indices)
    func theReadAfterALostDndChangeDecidesWhatIsSaid(index: Int) async {
        let lost = Self.lostDnd[index]
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T12:00:00.000Z")
        let (store, _) = quietTimeStore(backend)
        store.screenOpened(UUID(), window: UUID())
        #expect(await store.load())
        let key = lost.choice == nil ? "dndDelete" : "dndPut"
        await backend.hold(key)
        await backend.breakNext(key, .timedOut)
        let changing = Task {
            if let choice = lost.choice { return await store.setDnd(choice, zone: TimeZone(identifier: "UTC")) }
            return await store.clearDnd()
        }
        while !(await backend.isHolding(key)) { await Task.yield() }
        await backend.hold("dndGet")
        await backend.release(key)
        while !(await backend.isHolding("dndGet")) { await Task.yield() }
        // Another read is asked for, so that the one that decides sees the end of this row.
        await backend.setDndBehindScenes(until: lost.found)
        #expect(!(await store.load()))
        await backend.release("dndGet")

        #expect(await changing.value == (lost.failure == nil))
        #expect(store.dndFailure == lost.failure)
        #expect(store.takeNews() == [lost.failure.map { .dndFailed($0) } ?? (lost.choice == nil ? .dndOff : .dndOn)])
    }

    /// At eight, "until morning" is nine o'clock today. The pause until nine tomorrow was there before.
    @Test func anOlderPauseUntilTomorrowMorningIsNotTheNewOne() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-16T09:00:00.000Z")
        await backend.breakNext("dndPut", .networkConnectionLost)
        let (store, _) = quietTimeStore(backend)
        store.screenOpened(UUID(), window: UUID())
        #expect(await store.load())
        #expect(await store.setDnd(.morning, zone: TimeZone(identifier: "UTC")) == false)
        #expect(store.dndFailure == .offline)
    }

    /// "Until morning" was lost and the end found afterwards. Only the api's nine o'clock is the asked one: in the
    /// profile's zone, also over a night with a clock change.
    @Test(arguments: [
        ("UTC", "2027-01-15T08:00:00.400Z", "2027-01-15T08:59:00.000Z", DndFailure?.some(.offline)),
        ("UTC", "2027-01-15T08:00:00.400Z", "2027-01-15T09:01:00.000Z", .offline),
        ("UTC", "2027-01-15T08:00:00.400Z", "2027-01-15T09:00:00.000Z", nil),
        ("UTC", "2027-01-15T09:00:00.000Z", "2027-01-16T09:00:00.000Z", nil),
        ("Pacific/Auckland", "2026-12-10T10:00:00.400Z", "2026-12-10T20:00:00.000Z", nil),
        ("Europe/Berlin", "2026-03-28T20:00:00.400Z", "2026-03-29T07:00:00.000Z", nil),
        ("Europe/Berlin", "2026-03-28T20:00:00.400Z", "2026-03-29T08:00:00.000Z", .offline),
        ("Europe/Berlin", "2026-10-24T19:00:00.400Z", "2026-10-25T08:00:00.000Z", nil),
    ])
    func onlyNineOClockIsTheAskedMorning(zone: String, now: String, found: String, failure: DndFailure?) async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: found)
        await backend.breakNext("dndPut", .networkConnectionLost)
        let (store, _) = quietTimeStore(backend, now: isoDate(now) ?? quietNow)
        store.screenOpened(UUID(), window: UUID())
        #expect(await store.load())
        #expect(await store.setDnd(.morning, zone: TimeZone(identifier: zone)) == (failure == nil))
        #expect(store.dndFailure == failure)
    }

    /// The device's clock is ahead: the pause looks over here, and the server still has it.
    @Test func aPauseTheServerStillHasIsNotOff() async {
        let backend = QuietTimeBackend()
        await backend.setDnd(until: "2027-01-15T07:30:00.000Z")
        await backend.breakNext("dndDelete", .networkConnectionLost)
        let (store, _) = quietTimeStore(backend)
        store.screenOpened(UUID(), window: UUID())
        #expect(await store.load())
        #expect(store.activeUntil == nil)
        #expect(await store.clearDnd() == false)
        #expect(store.dndFailure == .offline)
    }

    @Test func aMorningInAnUnknownZoneIsNotGuessed() async {
        let backend = QuietTimeBackend()
        await backend.answerDndWrite(until: "2027-01-15T09:00:00.000Z")
        await backend.breakNext("dndPut", .timedOut)
        let (store, _) = await openedStore(backend, UUID())

        #expect(!(await store.setDnd(.morning)))

        #expect(store.dndFailure == .unconfirmed)
    }

    @Test(arguments: [URLError.Code.timedOut, .notConnectedToInternet])
    func aDndChangeNobodyAnsweredIsUnconfirmedOnlyIfItMayHaveLeft(code: URLError.Code) async {
        let backend = QuietTimeBackend()
        let (store, _) = await openedStore(backend, UUID())
        await backend.answerDndWrite(until: "2027-01-15T09:00:00.000Z")
        await backend.breakNext("dndPut", code)
        await backend.failDndReads()
        #expect(!(await store.setDnd(.hour)))
        #expect(store.dndFailure == (code == .timedOut ? .unconfirmed : .offline))

        await backend.clearReadFailures()
        #expect(await store.load())

        // The screen shows what is stored now: there is no doubt left to tell.
        #expect(store.dndFailure == (code == .timedOut ? nil : .offline))
    }

    @Test func aRefusedDndChangeIsNotTakenForALostOne() async {
        let backend = QuietTimeBackend()
        let (store, _) = await openedStore(backend, UUID())
        await backend.failNextDndWrite(status: 429, body: quietErrorJSON(429))
        await backend.failDndReads()

        #expect(!(await store.setDnd(.hour)))

        #expect(store.dndFailure == .general)
    }

    // MARK: Lost answers of the hours, and Retry

    @Test(arguments: [URLError.Code.timedOut, .notConnectedToInternet])
    func hoursThatMayHaveLeftAreUnconfirmedWhenTheReadFailsToo(code: URLError.Code) async {
        let backend = QuietTimeBackend()
        let (store, _) = await openedStore(backend, UUID())
        store.editWorkHours { $0.start = 540 }
        await backend.breakNext("hoursPut", code)
        await backend.failHoursReads()

        #expect(!(await store.saveShown()))

        #expect(store.saveFailure == (code == .timedOut ? .unconfirmed : .offline))
    }

    /// A 408 is a proxy giving up on the answer, not a refusal.
    @Test func aProxyTimeoutLeavesTheHoursUnconfirmed() async {
        let backend = QuietTimeBackend()
        let (store, _) = await openedStore(backend, UUID())
        store.editWorkHours { $0.start = 540 }
        await backend.failNextHoursWrite(status: 408, body: quietErrorJSON(408))
        await backend.failHoursReads()

        #expect(!(await store.saveShown()))

        #expect(store.saveFailure == .unconfirmed)
    }

    @Test(arguments: ["dndGet", "hoursGet"])
    func aSectionIsLoadingOnlyDuringItsOwnRead(slow: String) async {
        let backend = QuietTimeBackend()
        await backend.hold(slow)
        let (store, _) = quietTimeStore(backend)
        let loading = Task { await store.load() }
        while !(await backend.isHolding(slow)) { await Task.yield() }
        for _ in 0..<10_000 where !(slow == "dndGet" ? store.workHoursLoaded : store.dndLoaded) {
            await Task.yield()
        }

        #expect(store.loadingDnd == (slow == "dndGet"))
        #expect(store.loadingWorkHours == (slow == "hoursGet"))
        await backend.release(slow)
        #expect(await loading.value)
        #expect(!store.loadingDnd && !store.loadingWorkHours)
    }

    @Test func aLoadAfterAFinishedDndChangeReadsItAgain() async {
        let backend = QuietTimeBackend()
        let (store, transport) = await openedStore(backend, UUID())
        await backend.answerDndWrite(until: "2027-01-15T09:00:00.000Z")
        #expect(await store.setDnd(.hour))
        await backend.setDndBehindScenes(until: nil)

        #expect(await store.load())

        #expect(store.activeUntil == nil)
        #expect(await transport.count("GET", dndPath) == 2)
    }

    /// Cancelled, and the read after it failed: still nothing to say, as nobody waits for it.
    @Test func aCancelledWriteStaysSilentWhenTheReadFailsToo() async {
        let backend = QuietTimeBackend()
        let (store, _) = await openedStore(backend, UUID())
        store.editWorkHours { $0.start = 540 }
        await backend.cancelNext("dndPut")
        await backend.cancelNext("hoursPut")
        await backend.failDndReads()
        await backend.failHoursReads()

        #expect(!(await store.setDnd(.hour)))
        #expect(!(await store.saveShown()))

        #expect(store.dndFailure == nil)
        #expect(store.saveFailure == nil)
    }
}
