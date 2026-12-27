import APIClient
import Foundation

/// A field of a task that its card can change (UL-636).
public enum TaskField: Hashable, Sendable, CaseIterable {
    case title, description, status, assignee, priority, due
}

/// A column of the project's board, which is what a task's status is.
public struct TaskColumn: Equatable, Hashable, Identifiable, Sendable {
    public let id: String
    public let name: String
    public let category: String

    public var statusKind: TaskStatusKind { TaskStatusKind(category) }
    /// A base column is shown under its category's translated name, any other as it was named
    /// (the web's `columnLabel`).
    public var hasBaseName: Bool { name == statusKind.seededName }
}

public struct TaskPerson: Equatable, Hashable, Identifiable, Sendable {
    public let id: String
    public let name: String
}

/// One field's value, whole: a column or a person with the name to show it by.
public enum TaskFieldValue: Equatable, Sendable {
    case title(String)
    case description(String)
    case status(TaskColumn)
    /// Nil: nobody.
    case assignee(TaskPerson?)
    case priority(String)
    /// Nil: no due date.
    case due(Date?)

    public var field: TaskField {
        switch self {
        case .title: .title
        case .description: .description
        case .status: .status
        case .assignee: .assignee
        case .priority: .priority
        case .due: .due
        }
    }

    /// Whether the server would hold the same: a renamed column or person is still that one, and the
    /// instants are compared to the millisecond the api writes.
    func isSame(as other: TaskFieldValue) -> Bool {
        switch (self, other) {
        case (.status(let mine), .status(let theirs)): Self.isSame(mine.id, theirs.id)
        case (.assignee(let mine), .assignee(let theirs)): Self.isSame(mine?.id, theirs?.id)
        case (.due(let mine?), .due(let theirs?)): abs(mine.timeIntervalSince(theirs)) < 0.001
        default: self == other
        }
    }

    private static func isSame(_ mine: String?, _ theirs: String?) -> Bool {
        mine?.lowercased() == theirs?.lowercased()
    }

    /// The PATCH body: this field and the version, nothing else. A cleared field is sent as null.
    func request(version: Int) -> Operations.TaskUpdate.Input.Body.JsonPayload {
        switch self {
        case .title(let text): .init(title: text, version: version)
        case .description(let text): .init(description: text, version: version)
        case .status(let column): .init(columnId: column.id, version: version)
        case .assignee(let person): .init(assigneeId: Nullable(person?.id), version: version)
        case .priority(let priority): .init(priority: .init(rawValue: priority), version: version)
        case .due(let date): .init(dueAt: Nullable(date), version: version)
        }
    }
}

extension TaskItem {
    public func value(of field: TaskField) -> TaskFieldValue {
        switch field {
        case .title: .title(title)
        case .description: .description(description)
        case .status: .status(column)
        case .assignee: .assignee(assignee)
        case .priority: .priority(priority)
        case .due: .due(dueAt)
        }
    }

    func with(_ value: TaskFieldValue) -> TaskItem {
        var task = self
        switch value {
        case .title(let text): task.title = text
        case .description(let text): task.description = text
        case .status(let column): task.column = column
        case .assignee(let person): task.assignee = person
        case .priority(let priority): task.priority = priority
        case .due(let date): task.dueAt = date
        }
        return task
    }
}

/// What the answers of the server told of one task during a sign-in, whichever store asked. It is never shown
/// by itself: it says what is newest, and whose a value found on the server is.
struct TaskSightings {
    /// A value sent from here that the server stored, or may have. It stores one only at the version it was
    /// sent for.
    private struct Own: Equatable {
        let value: TaskFieldValue
        let sentVersion: Int
    }

    private(set) var newest: TaskItem
    /// The last version at which the field had another value than in `newest`.
    private var changed: [TaskField: Int] = [:]
    private var own: [Own] = []

    init(_ task: TaskItem) { newest = task }

    mutating func note(_ task: TaskItem) {
        for field in TaskField.allCases where !task.value(of: field).isSame(as: newest.value(of: field)) {
            changed[field] = max(changed[field] ?? 0, min(task.version, newest.version))
        }
        // The same version can bring a new name of a column or a person.
        if task.version >= newest.version { newest = task }
        own = own.filter { !wasSeenWithout($0.value, after: $0.sentVersion) }
    }

    /// A save of [value] for [version] was stored, or its answer does not tell.
    mutating func mayHaveStored(_ value: TaskFieldValue, sentFor version: Int) {
        let new = Own(value: value, sentVersion: version)
        if !own.contains(new) { own.append(new) }
    }

    /// Whether [value] on the server is no change by somebody else since [base]: it is the one the person saw,
    /// or the person's own. A value that was seen replaced was put back by somebody.
    func isNoChange(_ value: TaskFieldValue, since base: TaskFieldSave.Base) -> Bool {
        if value.isSame(as: base.value), !wasSeenWithout(value, after: base.version) { return true }
        return own.contains { $0.value.isSame(as: value) }
    }

    private func wasSeenWithout(_ value: TaskFieldValue, after version: Int) -> Bool {
        let isNewest = newest.value(of: value.field).isSame(as: value)
        return (isNewest ? changed[value.field] ?? 0 : newest.version) > version
    }
}

/// One save of one field: what is sent, and what a version conflict means for it. The rule of the web's
/// `use-task-field-mutation.ts`, without requests.
struct TaskFieldSave: Equatable, Sendable {
    /// What the person saw when the edit began. It tells a change of this field by somebody else from a
    /// change of another field. Sending the same again keeps it, so a change made meanwhile still shows.
    struct Base: Equatable, Sendable {
        var version: Int
        var value: TaskFieldValue
    }

    enum Verdict: Equatable {
        /// The task has the value already: an earlier answer was lost, or another device was first.
        case saved
        /// Only other fields changed: the same value goes out at the newer version.
        case again
        /// The same, too many times in a row.
        case tooOften
        case conflict
    }

    /// How often a conflict caused by other fields is answered by sending again.
    static let maxRepeats = 3

    let value: TaskFieldValue
    let base: Base
    /// Of the last request.
    private(set) var version: Int
    private var repeats = 0

    init(_ value: TaskFieldValue, over base: Base) {
        self.value = value
        self.base = base
        version = base.version
    }

    /// The server had a newer task than the last request named; it is noted in [sightings]. The answer can be
    /// late: the newest version known by now decides.
    mutating func refused(_ sightings: TaskSightings) -> Verdict {
        let current = sightings.newest
        let theirs = current.value(of: value.field)
        if theirs.isSame(as: value) { return .saved }
        guard sightings.isNoChange(theirs, since: base) else { return .conflict }
        guard repeats < Self.maxRepeats else { return .tooOften }
        repeats += 1
        version = current.version
        return .again
    }
}

/// Why a save failed; the kept value stays with it.
public enum TaskSaveFailure: Equatable, Sendable {
    /// The request never left the device.
    case offline
    /// It left, and no answer came: the value may be stored.
    case noAnswer
    case forbidden
    case gone
    case notAMember
    case noSuchColumn
    case invalid
    case tooMany
    /// Other fields changed meanwhile, by whomever, and it was not sent again.
    case taskChanged
    case unavailable

    init(_ error: any Error) {
        guard let api = error.apiError else {
            // Only a repeat after a conflict of other fields is kept with this: its workspace was left.
            self = error.isHeldBack ? .taskChanged : error.neverLeft ? .offline : error.isOffline ? .noAnswer : .unavailable
            return
        }
        switch (api.status, api.code) {
        case (400, "task.assignee_not_member"?): self = .notAMember
        case (400, "task.column_not_in_project"?): self = .noSuchColumn
        case (400, _): self = .invalid
        case (403, _): self = .forbidden
        case (404, _): self = .gone
        case (408, _): self = .noAnswer
        case (429, _): self = .tooMany
        default: self = .unavailable
        }
    }

    /// Whether sending the same again can help.
    public var canRetry: Bool {
        switch self {
        case .offline, .noAnswer, .tooMany, .taskChanged, .unavailable: true
        case .forbidden, .gone, .notAMember, .noSuchColumn, .invalid: false
        }
    }
}

extension Error {
    /// Whether this failure leaves open that the server did what it was asked.
    var mayHaveLanded: Bool {
        guard let status = apiError?.status else { return !neverLeft }
        return status == 408 || status >= 500
    }
}

/// The due date as the picker gives it: an instant, kept to the minute.
public enum TaskDueInput {
    /// The one to save for [picked]. A stored one of the same minute stays as it is, so opening and
    /// saving changes nothing.
    public static func due(picked: Date, stored: Date?) -> Date {
        if let stored, minute(stored) == minute(picked) { return stored }
        return minute(picked)
    }

    /// Where the picker starts: at the stored one, else at the next whole hour.
    public static func start(stored: Date?, now: Date, calendar: Calendar = .current) -> Date {
        stored ?? calendar.nextDate(after: now, matching: DateComponents(minute: 0), matchingPolicy: .nextTime) ?? now
    }

    private static func minute(_ date: Date) -> Date {
        Date(timeIntervalSince1970: (date.timeIntervalSince1970 / 60).rounded(.down) * 60)
    }
}
