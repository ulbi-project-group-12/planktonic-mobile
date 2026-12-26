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

/// One save of one field: what is sent, and what a version conflict means for it. The rule of the web's
/// `use-task-field-mutation.ts`, without requests.
struct TaskFieldSave: Equatable, Sendable {
    /// What the person saw when the edit began. It tells a change of this field by somebody else from a
    /// change of another field.
    struct Base: Equatable, Sendable {
        var version: Int
        var value: TaskFieldValue
        /// The person's own earlier values that may have reached the server without an answer: one of
        /// them there is not somebody else's change.
        var unconfirmed: [Unconfirmed] = []
    }

    /// The server refuses a save at an older version than the task has. So a task newer than
    /// `sentVersion` without the value says that it did not land and will not.
    struct Unconfirmed: Equatable, Sendable {
        let value: TaskFieldValue
        let sentVersion: Int
    }

    enum Verdict: Equatable {
        /// The task has the value already: an earlier answer was lost, or another device was first.
        case saved
        /// Only other fields changed: the same value goes out at the newer version.
        case again
        case conflict
    }

    /// How often a conflict caused by other fields is answered by sending again.
    static let maxRepeats = 3

    let value: TaskFieldValue
    let base: Base
    /// Of the last request.
    private(set) var version: Int
    /// What may be on the server once this save has ended without success.
    private(set) var unconfirmed: [Unconfirmed]
    private var seen: TaskFieldValue
    private var known: [Unconfirmed]
    private var repeats = 0

    init(_ value: TaskFieldValue, over base: Base) {
        self.value = value
        self.base = base
        version = base.version
        seen = base.value
        known = base.unconfirmed
        unconfirmed = base.unconfirmed
    }

    /// The server has [current], newer than what the last request named.
    mutating func refused(by current: TaskItem) -> Verdict {
        let theirs = current.value(of: value.field)
        if theirs.isSame(as: value) { return .saved }
        guard repeats < Self.maxRepeats, theirs.isSame(as: seen) || known.contains(where: { theirs.isSame(as: $0.value) })
        else { return .conflict }
        repeats += 1
        version = current.version
        // An older value that comes back later was put there by somebody else.
        seen = theirs
        known = Self.open(known, at: version)
        return .again
    }

    /// The last request got no answer that tells whether the value was stored.
    mutating func lostAnswer() {
        unconfirmed.append(Unconfirmed(value: value, sentVersion: version))
    }

    /// Those of [values] that a task of [version] does not rule out.
    static func open(_ values: [Unconfirmed], at version: Int) -> [Unconfirmed] {
        values.filter { $0.sentVersion >= version }
    }

    /// For sending the same again: a change made meanwhile still shows as a conflict.
    var sameBase: Base { Base(version: base.version, value: base.value, unconfirmed: unconfirmed) }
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
    case unavailable

    init(_ error: any Error) {
        guard let api = error.apiError else {
            self = error.neverLeft ? .offline : error.isOffline ? .noAnswer : .unavailable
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
        case .offline, .noAnswer, .tooMany, .unavailable: true
        case .forbidden, .gone, .notAMember, .noSuchColumn, .invalid: false
        }
    }
}

extension Error {
    /// Whether this failure leaves open that the server did what it was asked.
    var mayHaveLanded: Bool {
        guard let status = apiError?.status else { return true }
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
