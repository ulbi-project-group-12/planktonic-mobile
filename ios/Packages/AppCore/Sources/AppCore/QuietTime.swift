import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// One of the four "do not disturb" choices the screen offers (UL-674).
public enum DndChoice: Equatable, Sendable {
    /// The API has no half-hour preset: send an exact moment half an hour from the device's answer-time.
    case halfHour
    case hour
    case morning
    case until(Date)

    func request(now: Date) -> Operations.DndSet.Input.Body.JsonPayload {
        switch self {
        case .halfHour:
            return .init(preset: .until, until: now.addingTimeInterval(30 * 60))
        case .hour:
            return .init(preset: .hour)
        case .morning:
            return .init(preset: .morning)
        case .until(let date):
            return .init(preset: .until, until: date)
        }
    }
}

/// The end as the api reports it: still ahead of [now], otherwise off.
public func activeDnd(until: Date?, now: Date) -> Date? {
    guard let until, until > now else { return nil }
    return until
}

/// Wall-time conversion in the profile zone (the web's `dnd-time.ts`). An unknown zone id falls
/// back to the device's zone.
public enum QuietTimeZone {
    public static func zone(_ identifier: String) -> TimeZone {
        TimeZone(identifier: identifier) ?? .current
    }

    /// `YYYY-MM-DDTHH:mm`, the shape of the web's `datetime-local` field.
    public static func wallTime(_ date: Date, in zone: TimeZone) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let parts = calendar.dateComponents([.year, .month, .day, .hour, .minute], from: date)
        return String(
            format: "%04d-%02d-%02dT%02d:%02d",
            parts.year ?? 0, parts.month ?? 0, parts.day ?? 0, parts.hour ?? 0, parts.minute ?? 0)
    }

    /// The absolute moment of a `YYYY-MM-DDTHH:mm` wall time read in [zone]. Seconds are zero.
    public static func date(wallTime: String, in zone: TimeZone) -> Date? {
        guard wallTime.count == 16, wallTime[wallTime.index(wallTime.startIndex, offsetBy: 10)] == "T" else {
            return nil
        }
        let datePart = wallTime.prefix(10).split(separator: "-")
        let timePart = wallTime.suffix(5).split(separator: ":")
        guard datePart.count == 3, timePart.count == 2,
            let year = Int(datePart[0]), let month = Int(datePart[1]), let day = Int(datePart[2]),
            let hour = Int(timePart[0]), let minute = Int(timePart[1]),
            (1...12).contains(month), (1...31).contains(day), (0...23).contains(hour), (0...59).contains(minute)
        else { return nil }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        return calendar.date(from: DateComponents(year: year, month: month, day: day, hour: hour, minute: minute))
    }

    public static func isSameDay(_ left: Date, _ right: Date, in zone: TimeZone) -> Bool {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        return calendar.isDate(left, inSameDayAs: right)
    }
}

/// The end label of the web: time only on the same profile-zone day, otherwise weekday, date and time.
public enum QuietTimeEndFormat {
    public static func text(for end: Date, now: Date, zone: TimeZone, locale: Locale = .current) -> String {
        var format = QuietTimeZone.isSameDay(end, now, in: zone)
            ? Date.FormatStyle.dateTime.hour().minute()
            : Date.FormatStyle.dateTime.weekday(.abbreviated).day().month(.abbreviated).hour().minute()
        format.timeZone = zone
        format.locale = locale
        return end.formatted(format)
    }
}

/// Stored working hours as wall-clock minutes of day; days are ISO weekdays, Monday = 1.
public struct WorkHours: Equatable, Sendable {
    public let days: Set<Int>
    public let start: Int
    public let end: Int

    public init(days: Set<Int>, start: Int, end: Int) {
        self.days = days.intersection(1...7)
        self.start = Self.minuteOfDay(start)
        self.end = Self.minuteOfDay(end)
    }

    /// Leniently read from the server: a day outside 1…7 is dropped, while a time that is not
    /// `HH:mm` makes the whole value unreadable (D8).
    public init?(days: [Int], start: String, end: String) {
        guard let startMinute = Self.minutes(of: start), let endMinute = Self.minutes(of: end) else { return nil }
        self.init(days: Set(days), start: startMinute, end: endMinute)
    }

    public static func minutes(of text: String) -> Int? {
        let parts = text.split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 2, parts[0].count == 2, parts[1].count == 2,
            let hours = Int(parts[0]), let minutes = Int(parts[1]),
            (0...23).contains(hours), (0...59).contains(minutes)
        else { return nil }
        return hours * 60 + minutes
    }

    public static func text(of minutes: Int) -> String {
        let minutes = minuteOfDay(minutes)
        return String(format: "%02d:%02d", minutes / 60, minutes % 60)
    }

    private static func minuteOfDay(_ value: Int) -> Int {
        min(max(0, value), 23 * 60 + 59)
    }
}

public enum WorkHoursFormError: Error, Equatable, Sendable {
    case daysRequired
    case endBeforeStart
}

/// The working-hours form. The hours stay in it while the switch is off, so turning it on again
/// restores what was typed, as on the web.
public struct WorkHoursForm: Equatable, Sendable {
    public static let defaultDays: Set<Int> = [1, 2, 3, 4, 5]
    public static let defaultStart = 9 * 60
    public static let defaultEnd = 18 * 60

    public var enabled: Bool
    public var days: Set<Int>
    /// Minutes after midnight in the profile zone.
    public var start: Int
    public var end: Int

    public init(enabled: Bool, days: Set<Int>, start: Int, end: Int) {
        self.enabled = enabled
        self.days = days.intersection(1...7)
        self.start = min(max(0, start), 23 * 60 + 59)
        self.end = min(max(0, end), 23 * 60 + 59)
    }

    /// Null stored hours mean "always allowed" behind the switch; the form starts at weekdays 9–18.
    public init(stored: WorkHours?) {
        self.init(
            enabled: stored != nil,
            days: stored?.days ?? Self.defaultDays,
            start: stored?.start ?? Self.defaultStart,
            end: stored?.end ?? Self.defaultEnd)
    }

    public func validate() -> WorkHoursFormError? {
        guard enabled else { return nil }
        if days.isEmpty { return .daysRequired }
        if end <= start { return .endBeforeStart }
        return nil
    }

    /// The generated request body. `Nullable` is the client's explicit-null mechanism (UL-879):
    /// `.null` is encoded as the required JSON null, never as an absent key.
    public func requestBody() -> Operations.WorkHoursSet.Input.Body.JsonPayload {
        guard enabled else { return .init(workHours: .null) }
        return .init(
            workHours: .value(
                .init(
                    days: days.sorted(),
                    end: WorkHours.text(of: end),
                    start: WorkHours.text(of: start))))
    }
}

/// Why one section of the quiet-time settings could not be read.
public enum QuietTimeReadProblem: Error, Equatable, Sendable {
    case offline
    case unavailable
    /// A 200 answer did not have the shape this version can use.
    case unreadable
    /// 403 or 404: nothing of that section may stay visible until a later read succeeds.
    case gone
}

/// The two reads are independent: one section can be shown while the other asks for Retry.
public struct QuietTimeLoadFailure: Error, Equatable, Sendable {
    public let dnd: QuietTimeReadProblem?
    public let workHours: QuietTimeReadProblem?

    public init(dnd: QuietTimeReadProblem? = nil, workHours: QuietTimeReadProblem? = nil) {
        self.dnd = dnd
        self.workHours = workHours
    }
}

public enum DndFailure: Error, Equatable, Sendable {
    case untilInPast
    case untilTooFar
    case offline
    case general
}

public enum WorkHoursSaveFailure: Error, Equatable, Sendable {
    case daysRequired
    case endBeforeStart
    case daysRepeated
    case offline
    case general
}

private enum DndReadOutcome: Sendable {
    case loaded(Date?)
    case problem(QuietTimeReadProblem)
}

private enum WorkHoursReadOutcome: Sendable {
    case loaded(WorkHours?)
    case unreadable
    case problem(QuietTimeReadProblem)
}

/// The signed-in account's "do not disturb" period and working hours (UL-674). Nothing is
/// optimistic: a write shows the server's answer, and after a failed or lost one the status is read
/// again because the server may have stored it. One store belongs to one sign-in; retirement makes
/// every late answer inert.
@MainActor
@Observable
public final class QuietTimeStore {
    /// The server's DnD end. Outer nil means "not read yet"; inner nil means off. An expired end
    /// stays here, while `activeUntil` already reads as off.
    public private(set) var dndUntil: Date??
    /// Outer nil means "not read yet"; inner nil means always allowed.
    public private(set) var workHours: WorkHours??
    public private(set) var loading = false
    public private(set) var loadFailure: QuietTimeLoadFailure?
    public private(set) var dndFailure: DndFailure?
    public private(set) var saveFailure: WorkHoursSaveFailure?
    public private(set) var saving = false
    public private(set) var changingDnd = false

    public let accountID: String
    private let client: Client
    private let clock: any PauseClock
    private let dateNow: @Sendable () -> Date
    private var loadGeneration = 0
    private var activeLoads = 0
    private var writesInFlight = 0
    private var loadAfterWrite = false
    private var expiryTask: Task<Void, Never>?
    private var dndExpired = true
    @ObservationIgnored public private(set) var retired = false

    public init(
        client: Client, accountID: String, clock: any PauseClock = SystemPauseClock(),
        dateNow: @escaping @Sendable () -> Date = { Date.now }
    ) {
        self.client = client
        self.accountID = accountID
        self.clock = clock
        self.dateNow = dateNow
    }

    /// The active end, or nil before the first read, when off, and after the clock reaches it.
    public var activeUntil: Date? {
        guard let loaded = dndUntil, let until = loaded, !dndExpired else { return nil }
        return until
    }

    public var dndLoaded: Bool { dndUntil != nil }
    public var workHoursLoaded: Bool { workHours != nil }

    /// Loads both settings. The sections answer independently: one can be retried without hiding
    /// the other. While a write is out the read is coalesced and runs after it, so no answer that
    /// overlapped the write can pass it.
    @discardableResult
    public func load() async -> Bool {
        guard !retired else { return false }
        guard writesInFlight == 0 else {
            loadAfterWrite = true
            return false
        }
        return await performLoad()
    }

    /// Switches DnD on. True means the server's answer was applied.
    @discardableResult
    public func setDnd(_ choice: DndChoice) async -> Bool {
        guard beginDndWrite() else { return false }
        let failure: DndFailure?
        var writeFailed = false
        do {
            let answer = try await client.dndSet(body: .json(choice.request(now: dateNow()))).ok.body.json
            if !retired { applyDnd(answer.until) }
            failure = nil
        } catch {
            writeFailed = true
            if hidesAfter(error) { clearDndState() }
            failure = Self.dndFailure(error, choice: choice)
        }
        await finishWrite(failed: writeFailed)
        guard !retired else { return failure == nil }
        changingDnd = false
        dndFailure = failure
        return failure == nil && !writeFailed
    }

    /// Switches DnD off. True means the server's answer was applied.
    @discardableResult
    public func clearDnd() async -> Bool {
        guard beginDndWrite() else { return false }
        let failure: DndFailure?
        var writeFailed = false
        do {
            let answer = try await client.dndClear().ok.body.json
            if !retired { applyDnd(answer.until) }
            failure = nil
        } catch {
            writeFailed = true
            if hidesAfter(error) { clearDndState() }
            failure = Self.dndFailure(error, choice: nil)
        }
        await finishWrite(failed: writeFailed)
        guard !retired else { return failure == nil }
        changingDnd = false
        dndFailure = failure
        return failure == nil && !writeFailed
    }

    /// Saves working hours. The returned form is the server's answer; nil means a failure is in
    /// `saveFailure` and the form on screen must stay as typed.
    @discardableResult
    public func save(_ form: WorkHoursForm) async -> WorkHoursForm? {
        if let invalid = form.validate() {
            saveFailure = invalid == .daysRequired ? .daysRequired : .endBeforeStart
            return nil
        }
        guard !retired, !saving else { return nil }
        saving = true
        saveFailure = nil
        beginSharedWrite()
        var writeFailed = false
        var failure: WorkHoursSaveFailure?
        var saved: WorkHoursForm?
        do {
            let answer = try await client.workHoursSet(body: .json(form.requestBody())).ok.body.json
            if let parsed = Self.parseWorkHours(answer.workHours) {
                if !retired { applyWorkHours(parsed) }
                saved = WorkHoursForm(stored: parsed)
            } else {
                writeFailed = true
                failure = .general
            }
        } catch {
            writeFailed = true
            if hidesAfter(error) { workHours = nil }
            failure = Self.workHoursFailure(error)
        }
        await finishWrite(failed: writeFailed)
        guard !retired else { return saved }
        saving = false
        saveFailure = failure
        return saved
    }

    public func dismissDndFailure() {
        dndFailure = nil
    }

    public func dismissSaveFailure() {
        saveFailure = nil
    }

    /// The user left the screen or sheet: an old write failure is not the next visit's news.
    public func dismissFailures() {
        dismissDndFailure()
        dismissSaveFailure()
    }

    /// Ends the store with its sign-in. Requests not sent yet are never sent, answers already on
    /// their way change nothing, and the expiry timer is cancelled.
    public func retire() {
        retired = true
        loadGeneration += 1
        activeLoads = 0
        writesInFlight = 0
        loadAfterWrite = false
        loading = false
        changingDnd = false
        saving = false
        expiryTask?.cancel()
        expiryTask = nil
        dndUntil = nil
        workHours = nil
        loadFailure = nil
        dndFailure = nil
        saveFailure = nil
    }

    private func beginDndWrite() -> Bool {
        guard !retired, !changingDnd else { return false }
        changingDnd = true
        dndFailure = nil
        beginSharedWrite()
        return true
    }

    /// A write invalidates every read already out. If one was out, or one is asked for during the
    /// write, a fresh read follows the write so the other section cannot be left unknowingly stale.
    private func beginSharedWrite() {
        if loading { loadAfterWrite = true }
        loadGeneration += 1
        writesInFlight += 1
    }

    private func finishWrite(failed: Bool) async {
        guard !retired else { return }
        writesInFlight = max(0, writesInFlight - 1)
        loadGeneration += 1
        if failed { loadAfterWrite = true }
        guard writesInFlight == 0, loadAfterWrite else { return }
        loadAfterWrite = false
        _ = await performLoad()
    }

    @discardableResult
    private func performLoad() async -> Bool {
        guard !retired else { return false }
        loadGeneration += 1
        let started = loadGeneration
        activeLoads += 1
        loading = true
        defer {
            if activeLoads > 0 { activeLoads -= 1 }
            if activeLoads == 0 { loading = false }
        }
        async let dndOutcome = Self.readDnd(client)
        async let hoursOutcome = Self.readWorkHours(client)
        let dnd = await dndOutcome
        let hours = await hoursOutcome
        guard started == loadGeneration, !retired else { return false }

        var dndProblem: QuietTimeReadProblem?
        var hoursProblem: QuietTimeReadProblem?
        switch dnd {
        case .loaded(let until):
            applyDnd(until)
        case .problem(let problem):
            if problem == .gone { clearDndState() }
            dndProblem = problem
        }
        switch hours {
        case .loaded(let value):
            applyWorkHours(value)
        case .unreadable:
            hoursProblem = .unreadable
        case .problem(let problem):
            if problem == .gone { workHours = nil }
            hoursProblem = problem
        }
        loadFailure = (dndProblem == nil && hoursProblem == nil)
            ? nil
            : QuietTimeLoadFailure(dnd: dndProblem, workHours: hoursProblem)
        return dndProblem == nil && hoursProblem == nil
    }

    private func applyDnd(_ until: Date?) {
        dndUntil = .some(until)
        expiryTask?.cancel()
        expiryTask = nil
        guard let until, activeDnd(until: until, now: dateNow()) != nil else {
            dndExpired = true
            return
        }
        dndExpired = false
        let left = until.timeIntervalSince(dateNow())
        let deadline = clock.now + Duration.milliseconds((max(0, left) * 1000).rounded(.up))
        expiryTask = Task { [weak self, clock] in
            await clock.pause(until: deadline)
            guard !Task.isCancelled else { return }
            self?.expireDnd()
        }
    }

    private func expireDnd() {
        guard !retired else { return }
        dndExpired = true
        expiryTask = nil
    }

    private func clearDndState() {
        dndUntil = nil
        dndExpired = true
        expiryTask?.cancel()
        expiryTask = nil
    }

    private func applyWorkHours(_ value: WorkHours?) {
        workHours = .some(value)
    }

    private func hidesAfter(_ error: any Error) -> Bool {
        guard let status = error.apiError?.status else { return false }
        return status == 403 || status == 404
    }

    private nonisolated static func parseWorkHours(
        _ payload: Operations.WorkHoursGet.Output.Ok.Body.JsonPayload.WorkHoursPayload?
    ) -> WorkHours?? {
        guard let payload else { return .some(nil) }
        guard let parsed = WorkHours(days: payload.days, start: payload.start, end: payload.end) else { return nil }
        return .some(parsed)
    }

    private nonisolated static func parseWorkHours(
        _ payload: Operations.WorkHoursSet.Output.Ok.Body.JsonPayload.WorkHoursPayload?
    ) -> WorkHours?? {
        guard let payload else { return .some(nil) }
        guard let parsed = WorkHours(days: payload.days, start: payload.start, end: payload.end) else { return nil }
        return .some(parsed)
    }

    private nonisolated static func readDnd(_ client: Client) async -> DndReadOutcome {
        do {
            let answer = try await client.dndGet().ok.body.json
            return .loaded(answer.until)
        } catch {
            // An `until` this version cannot parse is off (D8); every other malformed answer is a failure.
            if isUnreadableDate(error) { return .loaded(nil) }
            return .problem(readProblem(error))
        }
    }

    private nonisolated static func readWorkHours(_ client: Client) async -> WorkHoursReadOutcome {
        do {
            let answer = try await client.workHoursGet().ok.body.json
            guard let parsed = parseWorkHours(answer.workHours) else { return .unreadable }
            return .loaded(parsed ?? nil)
        } catch {
            return .problem(readProblem(error))
        }
    }

    private nonisolated static func readProblem(_ error: any Error) -> QuietTimeReadProblem {
        if let api = error.apiError {
            if api.status == 403 || api.status == 404 { return .gone }
            return .unavailable
        }
        if error.isOffline { return .offline }
        if (error as? ClientError)?.response?.status.code == 200 { return .unreadable }
        return .unavailable
    }

    private nonisolated static func isUnreadableDate(_ error: any Error) -> Bool {
        guard let error = error as? ClientError, error.response?.status.code == 200,
            case .dataCorrupted(let context)? = error.underlyingError as? DecodingError
        else { return false }
        return context.underlyingError is ServerDateTranscoder.UnreadableDate
    }

    private static func dndFailure(_ error: any Error, choice: DndChoice?) -> DndFailure? {
        if isCancellation(error) { return nil }
        if let api = error.apiError, api.status == 400 {
            switch api.issueCode ?? api.code {
            case "dnd.until_in_past":
                if case .halfHour? = choice { return .general }
                return .untilInPast
            case "dnd.until_too_far": return .untilTooFar
            default: return .general
            }
        }
        return error.isOffline ? .offline : .general
    }

    private static func workHoursFailure(_ error: any Error) -> WorkHoursSaveFailure? {
        if isCancellation(error) { return nil }
        if let api = error.apiError, api.status == 400 {
            switch api.issueCode ?? api.code {
            case "work_hours.days_repeated": return .daysRepeated
            case "work_hours.end_before_start": return .endBeforeStart
            default: return .general
            }
        }
        return error.isOffline ? .offline : .general
    }

    private nonisolated static func isCancellation(_ error: any Error) -> Bool {
        if error is CancellationError { return true }
        if let error = error as? ClientError { return isCancellation(error.underlyingError) }
        return (error as? URLError)?.code == .cancelled
    }
}
