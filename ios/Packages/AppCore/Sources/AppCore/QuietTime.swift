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

    /// The date carried by a time-only picker for [minutes] after midnight in [zone]. Working
    /// hours have no date; the picker needs one only as a carrier. The default carrier is a plain
    /// winter day, while tests can pass a clock-change day explicitly.
    public static func pickerDate(
        minutes: Int, in zone: TimeZone, year: Int = 2000, month: Int = 1, day: Int = 3
    ) -> Date {
        let minutes = min(max(0, minutes), 23 * 60 + 59)
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        return calendar.date(
            from: DateComponents(year: year, month: month, day: day, hour: minutes / 60, minute: minutes % 60))!
    }

    /// The wall-clock minutes shown by a time-only picker for [date] in [zone].
    public static func pickerMinutes(of date: Date, in zone: TimeZone) -> Int {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let parts = calendar.dateComponents([.hour, .minute], from: date)
        return (parts.hour ?? 0) * 60 + (parts.minute ?? 0)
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

    /// What the server stores for this form: nothing while the switch is off.
    var hours: WorkHours? {
        enabled ? WorkHours(days: days, start: start, end: end) : nil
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

/// The working-hours editor as a state machine; the store feeds it every event. It is separate from the
/// server's value because null stored hours carry no days or times: null changes only the switch.
///
/// Unsaved edits live as long as a settings screen is open (`left`), as on the web. A save that outlives
/// its visit settles the form in silence: "saved" is never said on a later visit, and a failure only once a
/// read shows that the stored hours differ from what was sent.
public struct WorkHoursFormState: Equatable, Sendable {
    public enum Phase: Equatable, Sendable {
        case clean, dirty, saving, savingWithNewerEdits, saved, failed
    }

    /// A save from its request to the end of the read that follows a failed one.
    private struct Save: Equatable, Sendable {
        let sent: WorkHoursForm
        /// It got no good answer; the read after it is out.
        var failed = false
        /// Nil for a cancelled save: nothing is said about it in its own visit.
        var failure: WorkHoursSaveFailure?
    }

    public private(set) var form: WorkHoursForm
    public private(set) var saved = false
    public private(set) var failure: WorkHoursSaveFailure?
    /// A 403 or 404: nothing of the hours may show until a later read succeeds.
    public private(set) var hidden = false
    /// The last settled server state, plus the local hours kept behind an off switch.
    private var baseline: WorkHoursForm
    /// The stored hours the edits on screen started from.
    private var seen: WorkHours?
    private var save: Save?
    /// Forms sent without a good answer, the latest last: the server may have stored any of them.
    private var unconfirmed: [WorkHoursForm] = []
    /// No settings screen is open.
    private var left = false
    /// The last save outlived the visit it was made in.
    private var saveOutlivedVisit = false
    /// Such a save failed, and only a read can tell whether that is worth saying.
    private var awaitsVerdict = false
    /// The form of the last save was dropped since: what is on screen came from the server.
    private var formDropped = false

    public init(stored: WorkHours?) {
        let form = WorkHoursForm(stored: stored)
        self.form = form
        baseline = form
        seen = stored
    }

    public var dirty: Bool { form != baseline }

    var saveIsOut: Bool { save != nil }

    public var phase: Phase {
        if let save { return form == save.sent ? .saving : .savingWithNewerEdits }
        if failure != nil { return .failed }
        if saved { return .saved }
        return dirty ? .dirty : .clean
    }

    /// The stored hours are no longer those the edits started from: Save would overwrite the newer ones.
    public var changedElsewhere: Bool { !hidden && dirty && baseline.hours != seen }

    mutating func edit(_ edit: (inout WorkHoursForm) -> Void) {
        edit(&form)
        saved = false
        failure = nil
        formDropped = false
        if !dirty { seen = baseline.hours }
    }

    /// The form cannot be sent as it is.
    mutating func refusedLocally(_ problem: WorkHoursSaveFailure) {
        saved = false
        failure = problem
        formDropped = false
    }

    /// A server value that is not the answer to this form's own save. One that arrives before that answer
    /// may predate the write, so it is ignored; the store reads again after a write.
    mutating func serverRead(_ stored: WorkHours?) {
        if let save, !save.failed { return }
        if hidden {
            hidden = false
            form = WorkHoursForm(stored: stored)
            baseline = form
            seen = stored
        }
        if let sent = unconfirmed.last, sent.hours == stored {
            settle(as: sent)
            return
        }
        let read = Self.form(for: stored, keepingHoursOf: baseline)
        if read != baseline {
            let keepsForm = !left && (dirty || (!formDropped && (failure != nil || save != nil)))
            baseline = read
            saved = false
            if !keepsForm {
                form = read
                seen = stored
            } else if form.hours == stored {
                // The same hours were set there: nothing is left to save.
                baseline = form
                seen = stored
            } else if unconfirmed.contains(where: { $0.hours == stored }) {
                // An earlier save of ours that got no answer, not another device's change.
                seen = stored
            }
        }
        if awaitsVerdict {
            awaitsVerdict = false
            failure = .general
        }
    }

    mutating func saveStarted(_ sent: WorkHoursForm) {
        save = Save(sent: sent)
        saved = false
        failure = nil
        saveOutlivedVisit = false
        awaitsVerdict = false
        formDropped = false
    }

    /// The answer to the save that is out. Values replace the sent form; null means only "off", and the
    /// days and times stay behind the switch. Anything typed after the form left is newer and is kept.
    mutating func ownSaveSucceeded(answer: WorkHours?) {
        guard let sent = save?.sent else { return }
        settle(as: Self.form(for: answer, keepingHoursOf: sent))
    }

    /// The save got no good answer. Nothing is said yet: the read that follows may find it stored.
    mutating func ownSaveFailed(_ failure: WorkHoursSaveFailure?) {
        guard let sent = save?.sent else { return }
        save?.failed = true
        save?.failure = failure
        unconfirmed.append(sent)
        if saveOutlivedVisit { awaitsVerdict = true }
    }

    /// The read after a failed save has ended, whatever it found.
    mutating func saveChecked() {
        guard let ended = save else { return }
        save = nil
        if left {
            form = baseline
            formDropped = true
        }
        if !saveOutlivedVisit { failure = ended.failure }
    }

    /// 403 or 404: what was typed goes with the hours it belonged to.
    mutating func hide() {
        hidden = true
        saved = false
        form = WorkHoursForm(stored: nil)
        baseline = form
        seen = nil
        formDropped = true
    }

    mutating func screenOpened() {
        left = false
    }

    /// The last settings screen closed. Edits go, except those a save is sending right now.
    mutating func lastScreenClosed() {
        left = true
        saved = false
        failure = nil
        if let save {
            saveOutlivedVisit = true
            if save.failed { awaitsVerdict = true }
            if !hidden { form = save.sent }
        } else {
            form = baseline
            formDropped = true
            seen = baseline.hours
            if !awaitsVerdict { unconfirmed = [] }
        }
    }

    /// The server holds [stored], which came from this form.
    private mutating func settle(as stored: WorkHoursForm) {
        // While the save is out any difference from what it sent is newer typing, even back to the old hours.
        let newer = save.map { form != $0.sent } ?? (dirty && form != unconfirmed.last)
        let keepsForm = !left && !formDropped && newer
        baseline = stored
        if !keepsForm { form = stored }
        seen = stored.hours
        save = nil
        unconfirmed = []
        failure = nil
        awaitsVerdict = false
        saved = !dirty && !saveOutlivedVisit
    }

    private static func form(for stored: WorkHours?, keepingHoursOf current: WorkHoursForm) -> WorkHoursForm {
        guard let stored else {
            return WorkHoursForm(enabled: false, days: current.days, start: current.start, end: current.end)
        }
        return WorkHoursForm(stored: stored)
    }
}

/// Something that happened while a settings screen was open and that VoiceOver says once.
public enum QuietTimeNews: Equatable, Sendable {
    case dndOn
    case dndOff
    case dndFailed(DndFailure)
    case workHoursSaved
    case workHoursFailed(WorkHoursSaveFailure)
    case workHoursChangedElsewhere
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
    case cancelled
}

private enum WorkHoursReadOutcome: Sendable {
    case loaded(WorkHours?)
    case unreadable
    case problem(QuietTimeReadProblem)
    case cancelled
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
    /// The editable form and its dirty/saved rules. This is not the server value itself: null
    /// stored hours do not carry the days and times kept behind an off switch.
    public var workHoursFormState: WorkHoursFormState? {
        guard let hoursForm, !hoursForm.hidden else { return nil }
        return hoursForm
    }
    private var hoursForm: WorkHoursFormState?
    public private(set) var loading = false
    public private(set) var loadFailure: QuietTimeLoadFailure?
    public private(set) var dndFailure: DndFailure?
    public var saveFailure: WorkHoursSaveFailure? { hoursForm?.failure }
    public private(set) var saving = false
    public private(set) var changingDnd = false
    /// Grows with every piece of news; a screen that sees it change calls `takeNews()`.
    public private(set) var newsCount = 0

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
    /// The open settings screens and the window each is in: two iPad windows may show the same store.
    @ObservationIgnored private var screens: [UUID: UUID] = [:]
    @ObservationIgnored private var news: [QuietTimeNews] = []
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
        guard !retired else { return false }
        changingDnd = false
        dndFailure = failure
        if let failure { post(.dndFailed(failure)) }
        if !writeFailed { post(.dndOn) }
        return !writeFailed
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
        guard !retired else { return false }
        changingDnd = false
        dndFailure = failure
        if let failure { post(.dndFailed(failure)) }
        if !writeFailed { post(.dndOff) }
        return !writeFailed
    }

    /// Saves working hours. The returned form is what the server holds now; nil means it was not saved,
    /// and the form on screen stays as typed.
    @discardableResult
    func save(_ form: WorkHoursForm) async -> WorkHoursForm? {
        guard !retired, !saving else { return nil }
        if workHoursFormState == nil {
            hoursForm = WorkHoursFormState(stored: workHours.flatMap { $0 })
            updateHours { state in state.edit { $0 = form } }
        }
        if let invalid = form.validate() {
            // Cleared first: the same refusal again is news again.
            updateHours { $0.edit { _ in } }
            updateHours { $0.refusedLocally(invalid == .daysRequired ? .daysRequired : .endBeforeStart) }
            return nil
        }
        updateHours { $0.saveStarted(form) }
        saving = true
        beginSharedWrite()
        var writeFailed = false
        do {
            let answer = try await client.workHoursSet(body: .json(form.requestBody())).ok.body.json
            if let parsed = Self.parseWorkHours(answer.workHours) {
                if !retired {
                    workHours = .some(parsed)
                    updateHours { $0.ownSaveSucceeded(answer: parsed) }
                }
            } else {
                writeFailed = true
                updateHours { $0.ownSaveFailed(.general) }
            }
        } catch {
            writeFailed = true
            updateHours { $0.ownSaveFailed(Self.workHoursFailure(error)) }
            if hidesAfter(error) { clearWorkHoursState() }
        }
        await finishWrite(failed: writeFailed)
        guard !retired else { return nil }
        // The answer settled the form, or the read after a lost answer found the hours stored.
        let stored = hoursForm?.saveIsOut == false
        updateHours { $0.saveChecked() }
        saving = false
        return stored ? hoursForm?.form : nil
    }

    /// Saves the form currently on screen. True means that exact visible form is settled as saved;
    /// if something newer was typed while the request was out, the answer cannot settle it.
    @discardableResult
    public func saveWorkHours() async -> Bool {
        guard let form = workHoursFormState?.form else { return false }
        _ = await save(form)
        return workHoursFormState?.saved == true
    }

    public func editWorkHours(_ edit: (inout WorkHoursForm) -> Void) {
        guard workHoursFormState != nil else { return }
        updateHours { $0.edit(edit) }
    }

    public func dismissDndFailure() {
        dndFailure = nil
    }

    // MARK: Screens

    /// A settings screen appeared. The app going to the background closes none.
    public func screenOpened(_ screen: UUID, window: UUID) {
        guard !retired else { return }
        let first = screens.isEmpty
        screens[screen] = window
        guard first else { return }
        // An old change's failure is not this visit's news.
        dndFailure = nil
        updateHours { $0.screenOpened() }
        // Found out while no screen was open.
        if let failure = saveFailure { post(.workHoursFailed(failure)) }
        if workHoursFormState?.changedElsewhere == true { post(.workHoursChangedElsewhere) }
    }

    public func screenClosed(_ screen: UUID) {
        guard screens.removeValue(forKey: screen) != nil else { return }
        if screens.isEmpty { lastScreenClosed() }
    }

    /// The window's scene ended; its screens may never say that they disappeared.
    public func windowClosed(_ window: UUID) {
        for (screen, itsWindow) in screens where itsWindow == window { screenClosed(screen) }
    }

    /// What VoiceOver has to say. Whichever window asks first gets it, so that it is said once.
    public func takeNews() -> [QuietTimeNews] {
        defer { news = [] }
        return news
    }

    private func lastScreenClosed() {
        dndFailure = nil
        news = []
        updateHours { $0.lastScreenClosed() }
    }

    private func post(_ item: QuietTimeNews) {
        guard !retired, !screens.isEmpty else { return }
        news.append(item)
        newsCount += 1
    }

    /// Every event of the form goes through here, so that what it changes for the eye is also said.
    private func updateHours(_ event: (inout WorkHoursFormState) -> Void) {
        guard !retired, var state = hoursForm else { return }
        let before = state
        event(&state)
        hoursForm = state
        if state.saved, !before.saved { post(.workHoursSaved) }
        if let failure = state.failure, before.failure != failure { post(.workHoursFailed(failure)) }
        if state.changedElsewhere, !before.changedElsewhere { post(.workHoursChangedElsewhere) }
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
        hoursForm = nil
        loadFailure = nil
        dndFailure = nil
        screens = [:]
        news = []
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
        var cancelled = false
        switch dnd {
        case .loaded(let until):
            applyDnd(until)
        case .problem(let problem):
            if problem == .gone { clearDndState() }
            dndProblem = problem
        case .cancelled:
            cancelled = true
        }
        switch hours {
        case .loaded(let value):
            applyWorkHours(value)
        case .unreadable:
            hoursProblem = .unreadable
        case .problem(let problem):
            if problem == .gone { clearWorkHoursState() }
            hoursProblem = problem
        case .cancelled:
            cancelled = true
        }
        loadFailure = (dndProblem == nil && hoursProblem == nil)
            ? nil
            : QuietTimeLoadFailure(dnd: dndProblem, workHours: hoursProblem)
        return !cancelled && dndProblem == nil && hoursProblem == nil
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
        if hoursForm == nil {
            hoursForm = WorkHoursFormState(stored: value)
        } else {
            updateHours { $0.serverRead(value) }
        }
    }

    private func clearWorkHoursState() {
        workHours = nil
        updateHours { $0.hide() }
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
            if isCancellation(error) { return .cancelled }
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
            if isCancellation(error) { return .cancelled }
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
