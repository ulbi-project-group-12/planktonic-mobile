import APIClient
import Foundation
import OpenAPIRuntime

/// What a notification tells (UL-670), by `notification-views.tsx` of the web. A nil author is somebody the server does not
/// name.
public enum NotificationText: Equatable, Sendable {
    case mention(author: String?, channel: String)
    case directMention(author: String?)
    case deletedMention(author: String?)
    case hiddenMention
    case replies(count: Int, channel: String)
    case directReplies(count: Int)
    case hiddenReplies
    case taskAssigned(author: String?, key: String, title: String)
    case taskBlocked(author: String?, key: String, title: String)
    case taskDue(key: String, title: String, dueAt: Date)
    case hiddenTask
    case review(author: String?, pullRequest: String, title: String)
    case hiddenReview
    /// [day]: the start of it in UTC.
    case standup(project: String, day: Date)
    case hiddenStandup
    /// Of a type that this app does not know, or without what its type needs.
    case other

    /// The same once the reader can no longer see what it is about.
    var hidden: NotificationText {
        switch self {
        case .mention, .directMention, .deletedMention, .hiddenMention: .hiddenMention
        case .replies, .directReplies, .hiddenReplies: .hiddenReplies
        case .taskAssigned, .taskBlocked, .taskDue, .hiddenTask: .hiddenTask
        case .review, .hiddenReview: .hiddenReview
        case .standup, .hiddenStandup: .hiddenStandup
        case .other: .other
        }
    }

    public var isHidden: Bool { self == hidden && self != .other }
}

/// Where a tap leads.
public enum NotificationTarget: Equatable, Sendable {
    /// [thread]: the message begins the thread to open; otherwise the conversation opens around it.
    case message(slug: String, channelID: String, messageID: String, thread: Bool, kind: SavedMessage.ChannelKind)
    case task(slug: String, TaskRoute)

    var slug: String {
        switch self {
        case .message(let slug, _, _, _, _), .task(let slug, _): slug
        }
    }

    var subject: LostPlace {
        switch self {
        case .message(_, _, let id, _, _): .message(id)
        case .task(let slug, let route): .task(route.taskKey, slug: slug)
        }
    }
}

/// What the row names is of this place: once the reader has lost it, the row tells nothing of it. Ids are lowercased and
/// project keys uppercased.
enum NotificationPlace: Equatable, Sendable {
    /// Direct messages and groups are of no project.
    case channel(String, slug: String, isOfProject: Bool)
    case task(project: String, slug: String)
    case standup(project: String, slug: String)
    /// Of a pull request the server names neither the workspace nor what lets the reader see it.
    case repository

    var slug: String? {
        switch self {
        case .channel(_, let slug, _), .task(_, let slug), .standup(_, let slug): slug
        case .repository: nil
        }
    }
}

public struct NotificationRow: Equatable, Identifiable, Sendable {
    public let id: String
    public let createdAt: Date
    public internal(set) var isUnread: Bool
    public internal(set) var text = NotificationText.other
    /// Nil when there is nothing to open, or no screen for it in this app.
    public internal(set) var target: NotificationTarget?
    /// Nil when it names nothing.
    var place: NotificationPlace?
    /// The messages or the task it is about: with one of them lost it names nothing either.
    var subjects: [LostPlace] = []

    var hidden: NotificationRow {
        var row = self
        (row.text, row.target, row.place, row.subjects) = (text.hidden, nil, nil, [])
        return row
    }

    var read: NotificationRow {
        var row = self
        row.isUnread = false
        return row
    }
}

// The one place that reads the wire: each type with the fields it needs, and `.other` for all else, so that no row fails its
// page.
typealias WireNotification = Operations.NotificationList.Output.Ok.Body.JsonPayload.ItemsPayloadPayload

struct NotificationNewEvent: Decodable { let notification: WireNotification }

/// Of one, or of all up to a moment.
struct NotificationReadEvent: Decodable {
    let id: String?
    let all: Bool?
    let upTo: Date?
}

extension NotificationRow {
    init(_ item: WireNotification) {
        (id, createdAt, isUnread) = (item.id.lowercased(), item.createdAt, item.readAt == nil)
        switch item._type {
        case "mention": readMention(item)
        case "thread_replies": readReplies(item)
        case "task_assigned", "task_blocked", "task_due_soon": readTask(item)
        case "review_requested": readReview(item)
        case "standup_reminder": readStandup(item)
        default: break
        }
    }

    private mutating func readMention(_ item: WireNotification) {
        guard let message = item.message else { return text = .hiddenMention }
        let (author, kind) = (item.actor?.name, SavedMessage.ChannelKind(serverType: message.channel._type))
        (place, subjects) = (message.place, [message.id, message.parentId].compactMap(\.self).map { .message($0.lowercased()) })
        text =
            message.deleted ? .deletedMention(author: author)
            : kind.isConversation ? .directMention(author: author)
            : .mention(author: author, channel: message.channel.name ?? "")
        // The payload is of when the notification was written. What does not fit the message is not guessed at.
        guard !message.deleted, item.entityType == "MESSAGE", item.entityId.isSameID(message.id),
            item.id("messageId") == message.id.lowercased(), item.id("channelId") == message.channelId.lowercased(),
            item.id("parentId") == message.parentId?.lowercased()
        else { return }
        target = .message(
            slug: message.channel.workspaceSlug, channelID: message.channelId.lowercased(),
            messageID: (message.parentId ?? message.id).lowercased(), thread: message.parentId != nil, kind: kind)
    }

    /// `message` is the one that began the thread. Deleted, it keeps its thread.
    private mutating func readReplies(_ item: WireNotification) {
        guard let message = item.message else { return text = .hiddenReplies }
        guard let count = item.payload.additionalProperties["count"]?.value as? Int, count > 0 else { return }
        let kind = SavedMessage.ChannelKind(serverType: message.channel._type)
        (place, subjects) = (message.place, [.message(message.id.lowercased())])
        text = kind.isConversation ? .directReplies(count: count) : .replies(count: count, channel: message.channel.name ?? "")
        guard item.entityType == "MESSAGE", item.entityId.isSameID(message.id),
            item.id("rootMessageId") == message.id.lowercased(), item.id("channelId") == message.channelId.lowercased()
        else { return }
        target = .message(
            slug: message.channel.workspaceSlug, channelID: message.channelId.lowercased(), messageID: message.id.lowercased(),
            thread: true, kind: kind)
    }

    private mutating func readTask(_ item: WireNotification) {
        guard let task = item.task else { return text = .hiddenTask }
        switch item._type {
        case "task_assigned": text = .taskAssigned(author: item.actor?.name, key: task.key, title: task.title)
        case "task_blocked": text = .taskBlocked(author: item.actor?.name, key: task.key, title: task.title)
        default:
            guard let due = item.text("dueAt").flatMap({ try? ServerDateTranscoder().decode($0) }) else { return }
            text = .taskDue(key: task.key, title: task.title, dueAt: due)
        }
        place = .task(project: task.projectKey.uppercased(), slug: task.workspaceSlug)
        subjects = [.task(task.key.uppercased(), slug: task.workspaceSlug)]
        guard item.entityType == "TASK", item.entityId.isSameID(task.id) else { return }
        target = .task(slug: task.workspaceSlug, TaskRoute(projectKey: task.projectKey, taskKey: task.key))
    }

    /// No link yet: UL-1002.
    private mutating func readReview(_ item: WireNotification) {
        guard let pull = item.pullRequest else { return text = .hiddenReview }
        text = .review(author: item.actor?.name, pullRequest: "\(pull.repository)#\(pull.number)", title: pull.title)
        place = .repository
    }

    /// The app has no screen of a standup, so the row leads nowhere.
    private mutating func readStandup(_ item: WireNotification) {
        // The server says so of one whose project the reader cannot see.
        if item.entityId.isEmpty { return text = .hiddenStandup }
        guard let slug = item.text("workspaceSlug"), let project = item.text("projectKey"),
            let day = item.text("localDate").flatMap({ try? Date($0, strategy: .iso8601.year().month().day()) })
        else { return }
        text = .standup(project: project, day: day)
        place = .standup(project: project.uppercased(), slug: slug)
    }
}

extension SavedMessage.ChannelKind {
    /// A direct message or a group: of no project, and without a name of its own.
    var isConversation: Bool { self == .direct || self == .group }
}

private extension WireNotification.MessagePayload {
    var place: NotificationPlace {
        .channel(
            channelId.lowercased(), slug: channel.workspaceSlug,
            isOfProject: !SavedMessage.ChannelKind(serverType: channel._type).isConversation)
    }
}

private extension WireNotification {
    func text(_ name: String) -> String? {
        (payload.additionalProperties[name]?.value as? String).flatMap { $0.isEmpty ? nil : $0 }
    }
    func id(_ name: String) -> String? { text(name)?.lowercased() }
}

private extension String {
    func isSameID(_ other: String) -> Bool { caseInsensitiveCompare(other) == .orderedSame }
}

/// Keeps what is under the reader's finger in its place: while they are further down, rows that came above the first one drawn
/// wait for a press of "New notifications". At the top they show at once.
public struct NotificationHold: Equatable, Sendable {
    /// The first row drawn; nil at the top.
    private var first: String?

    public init() {}

    public func drawn(_ rows: [NotificationRow]) -> [NotificationRow] {
        guard let first, let index = rows.firstIndex(where: { $0.id == first }) else { return rows }
        return Array(rows[index...])
    }

    public func hasNew(_ rows: [NotificationRow]) -> Bool { drawn(rows).count < rows.count }

    public mutating func scrolled(atTop: Bool, over rows: [NotificationRow]) {
        if atTop, !hasNew(rows) { first = nil } else if first == nil, !atTop { first = rows.first?.id }
    }

    public mutating func showAll() { first = nil }
}
