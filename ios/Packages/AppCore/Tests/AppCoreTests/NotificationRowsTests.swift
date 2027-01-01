import Foundation
import Testing

@testable import AppCore

private let message = NotificationPlaces.uuid(1)
private let root = NotificationPlaces.uuid(2)
private let other = NotificationPlaces.uuid(3)
private let channel = NotificationPlaces.channels["team/WEB"]!

/// One item as the server sends it, with the parts that differ.
private func row(
    _ type: String, entity: String = "MESSAGE", id: String = message, payload: String = "{}", actor: String? = "Grace",
    message wire: String = "null", task: String = "null", pull: String = "null", readAt: String = "null"
) throws -> NotificationRow {
    let actor = actor.map { #"{"id":"\#(other)","name":"\#($0)"}"# } ?? "null"
    let json = #"{"id":"\#(NotificationPlaces.uuid(9))","type":"\#(type)","entityType":"\#(entity)","entityId":"\#(id)","payload":\#(payload),"groupKey":null,"createdAt":"2026-12-20T10:00:00.000Z","readAt":\#(readAt),"actor":\#(actor),"message":\#(wire),"task":\#(task),"pullRequest":\#(pull)}"#
    let decoder = JSONDecoder()
    decoder.dateDecodingStrategy = .iso8601withFractions
    return NotificationRow(try decoder.decode(WireNotification.self, from: Data(json.utf8)))
}

private extension JSONDecoder.DateDecodingStrategy {
    static var iso8601withFractions: Self {
        .custom { try ServerDateTranscoder().decode($0.singleValueContainer().decode(String.self)) }
    }
}

private func wire(_ id: String = message, parent: String? = nil, deleted: Bool = false, type: String = "PUBLIC") -> String {
    #"{"id":"\#(id)","channelId":"\#(channel)","parentId":\#(parent.map { "\"\($0)\"" } ?? "null"),"deleted":\#(deleted),"channel":{"type":"\#(type)","name":\#(type == "DM" || type == "GROUP" ? "null" : "\"general\""),"workspaceSlug":"team"}}"#
}
private func mention(_ id: String = message, in channelID: String = channel, parent: String? = nil) -> String {
    #"{"messageId":"\#(id.uppercased())","channelId":"\#(channelID)","parentId":\#(parent.map { "\"\($0)\"" } ?? "null")}"#
}
private func replies(_ count: String = "3", root id: String = root, in channelID: String = channel) -> String {
    #"{"rootMessageId":"\#(id)","channelId":"\#(channelID)","count":\#(count)}"#
}
private let task = #"{"id":"\#(message)","key":"WEB-7","title":"Fix it","projectKey":"WEB","workspaceSlug":"team"}"#
private let pull = #"{"id":"\#(message)","number":12,"title":"Faster","repository":"acme/shop","url":"https://example.com/12"}"#

private func target(_ id: String, thread: Bool, _ kind: SavedMessage.ChannelKind = .publicChannel) -> NotificationTarget {
    .message(slug: "team", channelID: channel, messageID: id, thread: thread, kind: kind)
}

struct NotificationRowsTests {
    @Test func aMentionOpensItsMessageAndAReplyItsThread() throws {
        let plain = try row("mention", payload: mention(), message: wire())
        #expect(plain.text == .mention(author: "Grace", channel: "general") && plain.target == target(message, thread: false))
        #expect(plain.isUnread)
        let reply = try row("mention", payload: mention(parent: root), message: wire(parent: root), readAt: "\"2026-12-20T11:00:00.000Z\"")
        #expect(reply.target == target(root, thread: true) && !reply.isUnread)
        for (type, kind) in [("DM", SavedMessage.ChannelKind.direct), ("GROUP", .group)] {
            let direct = try row("mention", payload: mention(), actor: nil, message: wire(type: type))
            #expect(direct.text == .directMention(author: nil) && direct.target == target(message, thread: false, kind))
            #expect(direct.place == .channel(channel, slug: "team", isOfProject: false))
        }
    }

    @Test func aDeletedMessageLeadsNowhereAndADeletedRootKeepsItsThread() throws {
        let gone = try row("mention", payload: mention(), message: wire(deleted: true))
        #expect(gone.text == .deletedMention(author: "Grace") && gone.target == nil)
        let thread = try row("thread_replies", id: root, payload: replies(), message: wire(root, deleted: true))
        #expect(thread.text == .replies(count: 3, channel: "general") && thread.target == target(root, thread: true))
        let direct = try row("thread_replies", id: root, payload: replies("1"), message: wire(root, type: "DM"))
        #expect(direct.text == .directReplies(count: 1))
    }

    @Test func aTaskOpensItself() throws {
        let place = NotificationTarget.task(slug: "team", TaskRoute(projectKey: "WEB", taskKey: "WEB-7"))
        let assigned = try row("task_assigned", entity: "TASK", task: task)
        #expect(assigned.text == .taskAssigned(author: "Grace", key: "WEB-7", title: "Fix it") && assigned.target == place)
        #expect(try row("task_blocked", entity: "TASK", actor: nil, task: task).text == .taskBlocked(author: nil, key: "WEB-7", title: "Fix it"))
        let due = try row("task_due_soon", entity: "TASK", payload: #"{"dueAt":"2026-12-24T09:00:00.000Z"}"#, task: task)
        #expect(due.text == .taskDue(key: "WEB-7", title: "Fix it", dueAt: Date(timeIntervalSince1970: 1_798_102_800)) && due.target == place)
    }

    /// Of a place the server does not resolve the row says only what it was about.
    @Test func whatTheReaderCannotSeeIsNotNamed() throws {
        for (type, text) in [
            ("mention", NotificationText.hiddenMention), ("thread_replies", .hiddenReplies), ("task_assigned", .hiddenTask),
            ("task_blocked", .hiddenTask), ("task_due_soon", .hiddenTask), ("review_requested", .hiddenReview),
            ("standup_reminder", .hiddenStandup),
        ] {
            let hidden = try row(type, id: "", payload: type == "thread_replies" ? replies() : "{}")
            #expect(hidden.text == text && hidden.target == nil && hidden.place == nil, "\(type)")
        }
    }

    @Test func aReminderAndAReviewRequestLeadNowhere() throws {
        let payload = #"{"workspaceSlug":"team","projectKey":"WEB","localDate":"2026-12-25"}"#
        let standup = try row("standup_reminder", entity: "STANDUP", id: "x", payload: payload, actor: nil)
        #expect(standup.text == .standup(project: "WEB", day: Date(timeIntervalSince1970: 1_798_156_800)) && standup.target == nil)
        let review = try row("review_requested", entity: "PULL_REQUEST", actor: nil, pull: pull)
        #expect(review.text == .review(author: nil, pullRequest: "acme/shop#12", title: "Faster"))
        #expect(review.target == nil && review.place == .repository)
    }

    @Test func whatDoesNotFitTheMessageIsNoLink() throws {
        let bad = [
            try row("mention", entity: "TASK", payload: mention(), message: wire()),
            try row("mention", id: other, payload: mention(), message: wire()),
            try row("mention", payload: mention(other), message: wire()),
            try row("mention", payload: mention(in: other), message: wire()),
            try row("mention", payload: mention(), message: wire(parent: root)),
            try row("mention", payload: mention(parent: root), message: wire()),
            try row("mention", message: wire()),
            try row("thread_replies", entity: "TASK", id: root, payload: replies(), message: wire(root)),
            try row("thread_replies", id: other, payload: replies(), message: wire(root)),
            try row("thread_replies", id: root, payload: replies(root: other), message: wire(root)),
            try row("thread_replies", id: root, payload: replies(in: other), message: wire(root)),
            try row("task_assigned", entity: "MESSAGE", task: task), try row("task_assigned", entity: "TASK", id: other, task: task),
        ]
        for (index, row) in bad.enumerated() {
            #expect(row.target == nil && row.text != .other && !row.text.isHidden && row.place != nil, "\(index)")
        }
    }

    @Test func whatTheAppDoesNotKnowIsANewNotification() throws {
        for strange in [
            try row("poll_closed"), try row("thread_replies", id: root, payload: replies("\"3\""), message: wire(root)),
            try row("thread_replies", id: root, payload: replies("0"), message: wire(root)),
            try row("thread_replies", id: root, payload: replies("true"), message: wire(root)),
            try row("task_due_soon", entity: "TASK", payload: #"{"dueAt":"soon"}"#, task: task),
            try row("task_due_soon", entity: "TASK", payload: #"{"dueAt":5}"#, task: task),
            try row("standup_reminder", id: "x", payload: #"{"workspaceSlug":"team","projectKey":"WEB","localDate":"?"}"#),
            try row("standup_reminder", id: "x", payload: #"{"projectKey":"WEB","localDate":"2026-12-25"}"#),
        ] {
            #expect(strange.text == .other && strange.target == nil && strange.place == nil && !strange.text.isHidden)
        }
    }

    @Test func newRowsMoveNothingUnderTheFinger() throws {
        func made(_ numbers: [Int]) -> [NotificationRow] {
            numbers.map { NotificationRow(id: "\($0)", createdAt: .distantPast, isUnread: true) }
        }
        var hold = NotificationHold()
        #expect(hold.drawn(made([3, 2, 1])).count == 3)
        // At the top they show at once.
        hold.scrolled(atTop: true, over: made([3, 2, 1]))
        #expect(hold.drawn(made([4, 3, 2, 1])).first?.id == "4")
        hold.scrolled(atTop: false, over: made([4, 3, 2, 1]))
        #expect(hold.drawn(made([6, 5, 4, 3])).map(\.id) == ["4", "3"] && hold.hasNew(made([6, 5, 4, 3])))
        // Scrolled to the first one drawn they wait for the button all the same.
        hold.scrolled(atTop: true, over: made([6, 5, 4, 3]))
        #expect(hold.hasNew(made([6, 5, 4, 3])))
        hold.showAll()
        #expect(hold.drawn(made([6, 5, 4, 3])).count == 4 && !hold.hasNew(made([6, 5, 4, 3])))
        // The first one drawn is gone: there is no place to keep.
        hold.scrolled(atTop: false, over: made([6, 5]))
        #expect(hold.drawn(made([9, 8])).count == 2)
    }
}
