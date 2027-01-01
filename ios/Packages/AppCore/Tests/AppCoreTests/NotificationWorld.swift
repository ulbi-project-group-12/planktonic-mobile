import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

/// Where the notifications of these tests come from: two workspaces, a project channel and a task in each of three projects,
/// and a direct message in each workspace.
enum NotificationPlaces {
    static let me = "00000000-0000-4000-8000-000000000001"
    static let channels = [
        "team/WEB": "0190f5c4-0000-7000-8000-0000000000c1", "team/API": "0190f5c4-0000-7000-8000-0000000000c2",
        "side/OPS": "0190f5c4-0000-7000-8000-0000000000c3",
    ]
    static let direct = ["team": "0190f5c4-0000-7000-8000-0000000000d1", "side": "0190f5c4-0000-7000-8000-0000000000d2"]
    static let projects = ["team": ["WEB", "API"], "side": ["OPS"]]

    static func uuid(_ number: Int) -> String { "0190f5c4-0000-7000-a000-\(String(format: "%012d", number))" }
    /// The workspace and the project of a channel; nil for no project.
    static func home(of channel: String) -> (slug: String, project: String?) {
        if let slug = direct.first(where: { $0.value == channel })?.key { return (slug, nil) }
        let parts = channels.first { $0.value == channel }!.key.split(separator: "/").map(String.init)
        return (parts[0], parts[1])
    }
}

/// One stored notification.
struct StoredNotification: Equatable {
    enum About: Equatable {
        case mention(channel: String), reply(channel: String), replies(channel: String)
        case assigned(slug: String, project: String), standup(slug: String, project: String)
        case review
    }
    let number: Int
    let about: About
    var id: String { NotificationPlaces.uuid(number) }
    var messageID: String { NotificationPlaces.uuid(10_000 + number) }
    var rootID: String { NotificationPlaces.uuid(20_000 + number) }
    var taskID: String { NotificationPlaces.uuid(30_000 + number) }

    var place: (slug: String, project: String?, channel: String?)? {
        switch about {
        case .mention(let channel), .reply(let channel), .replies(let channel):
            let home = NotificationPlaces.home(of: channel)
            return (home.slug, home.project, channel)
        case .assigned(let slug, let project), .standup(let slug, let project): return (slug, project, nil)
        case .review: return nil
        }
    }
}

/// Answers by what is true when the question comes in, for the account of its token; the answer may wait.
@MainActor
final class NotificationServer {
    struct Held {
        let id: Int
        let path: String
        var answer: (Int, String)
        let end: CheckedContinuation<(Int, String), Never>
    }

    nonisolated static let offline = 598
    /// Of each account ("a", "b"), the newest last.
    var items: [String: [StoredNotification]] = [:]
    /// What an account cannot see: "team", "team/WEB" or a channel id; "repo" for the repository.
    var lost: [String: Set<String>] = [:]
    var deleted: Set<String> = []
    /// Of each account, the ids that were read and when.
    private(set) var readAt: [String: [String: String]] = [:]
    /// The events of each account, in the order of the server. Whoever plays the socket delivers them.
    var events: [String: [String]] = [:]
    /// What `unread-count` has answered to each account.
    private(set) var counts: [String: [Int]] = [:]
    /// Requests for the number that the app has ended.
    private(set) var ended = 0
    private var readAlls = 0
    /// Of the last "Read all" of each account.
    private(set) var upTo: [String: String] = [:]
    /// Instead of what is true, by a part of the path.
    var instead: [String: (Int, String)] = [:]
    var holds: (String) -> Bool = { _ in false }
    var pageSize = 3
    private(set) var held: [Held] = []
    private(set) var asked: [String] = []
    /// When the newest page of notifications was made.
    private(set) var listedAt = 0
    /// The refusals with a code of a place, in the order in which they left the server.
    private(set) var refusals: [(account: String, place: String, at: Int, askedAt: Int)] = []
    /// Requests whose answer has not left the server.
    var isHolding: Bool { !held.isEmpty }

    func count(_ part: String) -> Int { asked.count { $0.contains(part) } }
    func isHeld(_ part: String) -> Bool { held.contains { $0.path.contains(part) } }

    func release(_ part: String = "", as answer: (Int, String)? = nil) {
        guard let index = held.firstIndex(where: { part.isEmpty || $0.path.contains(part) }) else {
            Issue.record("\(part) is not held")
            return
        }
        let one = held.remove(at: index)
        one.end.resume(returning: answer ?? one.answer)
    }

    /// The newest of them; the others stay out.
    func releaseLast() {
        guard let one = held.popLast() else {
            Issue.record("Nothing is held")
            return
        }
        one.end.resume(returning: one.answer)
    }

    nonisolated static func refusal(_ status: Int, _ code: String) -> (Int, String) {
        (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"No"}"#)
    }

    func sees(_ account: String, _ place: (slug: String, project: String?, channel: String?)) -> Bool {
        let lost = lost[account] ?? []
        return !lost.contains(place.slug) && !lost.contains("\(place.slug)/\(place.project ?? "")") && !lost.contains(place.channel ?? "")
    }

    func wire(_ item: StoredNotification, _ account: String, stamp: Int) -> String {
        let sees = item.place.map { self.sees(account, $0) } ?? !(lost[account] ?? []).contains("repo")
        let actor = #"{"id":"\#(NotificationPlaces.uuid(1))","name":"Grace"}"#
        var (type, entity, entityID, payload) = ("mention", "MESSAGE", item.messageID, "{}")
        var (message, task, pull) = ("null", "null", "null")
        func told(_ id: String, _ channel: String, parent: String?) -> String {
            let home = NotificationPlaces.home(of: channel)
            let isDirect = home.project == nil
            return #"{"id":"\#(id)","channelId":"\#(channel)","parentId":\#(parent.map { "\"\($0)\"" } ?? "null"),"deleted":\#(deleted.contains(id)),"channel":{"type":"\#(isDirect ? "DM" : "PUBLIC")","name":\#(isDirect ? "null" : "\"general-\(stamp)\""),"workspaceSlug":"\#(home.slug)"}}"#
        }
        switch item.about {
        case .mention(let channel):
            payload = #"{"messageId":"\#(item.messageID)","channelId":"\#(channel)","parentId":null}"#
            message = told(item.messageID, channel, parent: nil)
        case .reply(let channel):
            payload = #"{"messageId":"\#(item.messageID)","channelId":"\#(channel)","parentId":"\#(item.rootID)"}"#
            message = told(item.messageID, channel, parent: item.rootID)
        case .replies(let channel):
            (type, entityID) = ("thread_replies", item.rootID)
            payload = #"{"rootMessageId":"\#(item.rootID)","channelId":"\#(channel)","count":2}"#
            message = told(item.rootID, channel, parent: nil)
        case .assigned(let slug, let project):
            (type, entity, entityID) = ("task_assigned", "TASK", item.taskID)
            task = #"{"id":"\#(item.taskID)","key":"\#(project)-1","title":"Fix \#(stamp)","projectKey":"\#(project)","workspaceSlug":"\#(slug)"}"#
        case .standup(let slug, let project):
            (type, entity, entityID) = ("standup_reminder", "STANDUP", "\(slug)-\(project)")
            payload = #"{"workspaceSlug":"\#(slug)","projectKey":"\#(project)","localDate":"2026-12-25"}"#
        case .review:
            (type, entity, entityID) = ("review_requested", "PULL_REQUEST", item.taskID)
            pull = #"{"id":"\#(item.taskID)","number":7,"title":"Pull \#(stamp)","repository":"acme/shop","url":"https://example.com/7"}"#
        }
        if !sees { (entityID, payload, message, task, pull) = (item.about == .review ? entityID : "", "{}", "null", "null", "null") }
        let readAt = readAt[account]?[item.id].map { "\"\($0)\"" } ?? "null"
        return #"{"id":"\#(item.id)","type":"\#(type)","entityType":"\#(entity)","entityId":"\#(entityID)","payload":\#(payload),"groupKey":null,"createdAt":"\#(createdAt(item)).000Z","readAt":\#(readAt),"actor":\#(sees ? actor : "null"),"message":\#(message),"task":\#(task),"pullRequest":\#(pull)}"#
    }

    /// Two in a row are of the same moment.
    func createdAt(_ item: StoredNotification) -> String {
        String(format: "2026-12-20T%02d:%02d:00", 10 + item.number / 120, item.number / 2 % 60)
    }

    func isRead(_ item: StoredNotification, _ account: String) -> Bool { readAt[account]?[item.id] != nil }
    func unread(_ account: String) -> Int { (items[account] ?? []).count { !isRead($0, account) } }

    /// On another device, or for the request of this one.
    @discardableResult
    func markRead(_ id: String, _ account: String = "a") -> (Int, String) {
        guard items[account]?.contains(where: { $0.id == id }) == true else { return Self.refusal(404, "notification.not_found") }
        let known = readAt[account]?[id]
        let at = known ?? "2026-12-21T10:00:00.000Z"
        readAt[account, default: [:]][id] = at
        if known == nil { events[account, default: []].append(#"["notification:read",{"id":"\#(id)","readAt":"\#(at)"}]"#) }
        return (200, #"{"id":"\#(id)","readAt":"\#(at)"}"#)
    }

    /// Its moment is a little after the newest one: what comes next may be of the same minute, as if it had been committed late.
    @discardableResult
    func markAllRead(_ account: String = "a") -> (Int, String) {
        readAlls += 1
        let upTo = (items[account]?.last).map(createdAt) ?? "2026-12-20T10:00:00"
        let at = "\(upTo).\(String(format: "%03d", readAlls))Z"
        self.upTo[account] = at
        let unread = (items[account] ?? []).filter { !isRead($0, account) }
        for item in unread { readAt[account, default: [:]][item.id] = at }
        if !unread.isEmpty { events[account, default: []].append(#"["notification:read",{"all":true,"upTo":"\#(at)"}]"#) }
        return (200, #"{"readCount":\#(unread.count),"upTo":"\#(at)"}"#)
    }

    func new(_ item: StoredNotification, _ account: String) -> String {
        #"["notification:new",{"notification":\#(wire(item, account, stamp: SavedOrder.next()))}]"#
    }

    private func truth(_ path: String, _ account: String) -> (Int, String) {
        let lost = lost[account] ?? []
        let parts = path.prefix { $0 != "?" }.split(separator: "/").map(String.init)
        let query = path.drop { $0 != "?" }
        if path == Self.number {
            counts[account, default: []].append(unread(account))
            return (200, #"{"unreadCount":\#(unread(account))}"#)
        }
        if path == Self.readAll { return markAllRead(account) }
        if path.hasPrefix(Self.read) { return markRead(parts[2], account) }
        if path.hasPrefix("/api/notifications") {
            let cursor = query.components(separatedBy: "cursor=").dropFirst().first
            let older = (items[account] ?? []).reversed().filter { cursor == nil || $0.id < cursor! }
            let page = older.prefix(pageSize)
            let next = older.count > pageSize ? "\"\(page.last!.id)\"" : "null"
            let stamp = SavedOrder.next()
            listedAt = stamp
            return (200, #"{"items":[\#(page.map { wire($0, account, stamp: stamp) }.joined(separator: ","))],"nextCursor":\#(next)}"#)
        }
        if path == "/api/workspaces" {
            let mine = ["team", "side"].filter { !lost.contains($0) }
            return (200, "[" + mine.map { #"{"id":"\#(NotificationPlaces.uuid($0 == "team" ? 61 : 62))","name":"\#($0)","slug":"\#($0)","role":"MEMBER"}"# }.joined(separator: ",") + "]")
        }
        if parts.count > 2, parts[1] == "channels" {
            let channel = parts[2]
            let home = NotificationPlaces.home(of: channel)
            guard sees(account, (home.slug, home.project, channel)) else { return Self.refusal(404, "channel.not_found") }
            guard let id = query.components(separatedBy: "aroundMessageId=").dropFirst().first else {
                return path.contains("/messages") ? (200, #"{"messages":[],"hasMore":false}"#) : (200, "[]")
            }
            return (200, #"{"messages":[{"id":"\#(id)","seq":"5","channelId":"\#(channel)","authorId":"\#(NotificationPlaces.uuid(1))","clientMsgId":"k","body":"hi","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":\#(deleted.contains(id) ? "\"2026-12-10T11:00:00.000Z\"" : "null"),"deletedByModerator":false}],"hasMore":false}"#)
        }
        guard parts.count > 3, parts[1] == "workspaces" else { return (200, "[]") }
        let slug = parts[2]
        guard !lost.contains(slug) else { return Self.refusal(404, "workspace.not_found") }
        switch parts[3] {
        case "projects" where parts.count == 4:
            let mine = NotificationPlaces.projects[slug]!.filter { !lost.contains("\(slug)/\($0)") }
            return (200, "[" + mine.map { #"{"id":"\#(NotificationPlaces.uuid(800 + $0.utf8.reduce(0) { $0 + Int($1) }))","name":"\#($0)","key":"\#($0)","description":"","canCreateChannel":true}"# }.joined(separator: ",") + "]")
        case "projects":
            let project = parts[4]
            guard !lost.contains("\(slug)/\(project)") else { return Self.refusal(404, "project.not_found") }
            if parts.last == "channels" {
                let id = NotificationPlaces.channels["\(slug)/\(project)"]!
                return (200, lost.contains(id) ? "[]" : #"[{"id":"\#(id)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
            }
            guard parts.count == 7, parts[5] == "tasks" else { return (200, "[]") }
            return (200, #"{"id":"\#(NotificationPlaces.uuid(40))","key":"\#(project)-1","number":1,"title":"Fix it","description":"","status":"TODO","column":{"id":"0190f5c4-0000-7000-b000-000000000001","name":"To do","category":"TODO"},"author":{"id":"\#(NotificationPlaces.me)","name":"Ada"},"assignee":null,"version":1,"createdAt":"2026-12-10T10:00:00.000Z","priority":"LOW","dueAt":null,"blockedReason":null}"#)
        case "direct-messages":
            let id = NotificationPlaces.direct[slug]!
            return (200, lost.contains(id) ? "[]" : #"[{"channelId":"\#(id)","peer":{"userId":"\#(NotificationPlaces.uuid(1))","name":"Grace","active":true},"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
        case "presence": return (200, #"{"onlineUserIds":[]}"#)
        case "my-mentions", "saved-messages": return (200, #"{"items":[],"nextCursor":null}"#)
        default: return (200, "[]")
        }
    }

    // The requests beside the list have names of their own here: what begins with "/api/notifications" is the list.
    nonisolated static let (number, readAll, read) = ("/api/unread-count", "/api/read-all", "/api/read-one/")

    private static func name(_ path: String) -> String {
        let parts = path.split(separator: "/")
        guard path.hasPrefix("/api/notifications/") else { return path }
        return parts.last == "unread-count" ? number : parts.last == "read-all" ? readAll : "\(read)\(parts[2])"
    }

    /// The app gives up on a request for the number that is out.
    private func end(_ id: Int) {
        guard let index = held.firstIndex(where: { $0.id == id }) else { return }
        ended += 1
        held.remove(at: index).end.resume(returning: (Self.offline, ""))
    }

    private func hold(_ path: String, _ answer: (Int, String)) async -> (Int, String) {
        let id = SavedOrder.next()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { held.append(Held(id: id, path: path, answer: answer, end: $0)) }
        } onCancel: {
            if path == Self.number { Task { @MainActor in self.end(id) } }
        }
    }

    func answer(_ method: String, _ path: String, _ account: String) async -> (Int, String) {
        let path = Self.name(path)
        asked.append("\(method) \(path)")
        stopAtCap(asked.count, limit: 20_000)
        let answer = instead.first { path.contains($0.key) }?.value ?? truth(path, account)
        let askedAt = SavedOrder.next()
        let sent = holds(path) ? await hold(path, answer) : answer
        if [403, 404].contains(sent.0) { noteRefusal(sent.1, path, account, askedAt) }
        return sent
    }

    private func noteRefusal(_ text: String, _ path: String, _ account: String, _ askedAt: Int) {
        let parts = path.prefix { $0 != "?" }.split(separator: "/").map(String.init)
        let place: String? =
            text.contains("workspace.not_found") ? parts[2]
            : text.contains("project.not_found") ? "\(parts[2])/\(parts[4])"
            : text.contains("channel.not_found") ? parts[2] : nil
        if let place { refusals.append((account, place, SavedOrder.next(), askedAt)) }
    }
}

private struct NotificationTransport: ClientTransport {
    let server: NotificationServer

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let account = request.headerFields[.authorization].map { String($0.dropFirst("Bearer ".count).prefix(1)) } ?? ""
        let (status, text) = await server.answer(request.method.rawValue, request.path ?? "", account)
        if status == NotificationServer.offline { throw URLError(.notConnectedToInternet) }
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(asOfApi(status, text).utf8)))
    }
}

@MainActor
final class NotificationWorld {
    let server = NotificationServer()
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let clock = ManualClock()
    let directory: ChannelDirectory
    let workspaces: WorkspaceStore
    let realtime: RealtimeStore
    let navigation = AppNavigation()
    let window = UUID()
    private(set) var center: NotificationCenterStore!
    private(set) var opening: NotificationOpening!

    init() {
        let session: SessionClient = client(NotificationTransport(server: server), tokens)
        directory = ChannelDirectory(client: session, clock: clock)
        workspaces = WorkspaceStore(client: session, defaults: InMemoryDefaults())
        realtime = RealtimeStore(
            apiBaseURL: configuration.apiBaseURL, directory: directory, currentUserID: { NotificationPlaces.me }, token: { nil },
            refreshToken: {})
    }

    /// Everything a person can have, the newest first as the list shows it: one of each kind in `team`, then of `side`.
    static let everything: [StoredNotification.About] = [
        .mention(channel: NotificationPlaces.channels["team/WEB"]!), .reply(channel: NotificationPlaces.channels["team/WEB"]!),
        .replies(channel: NotificationPlaces.channels["team/API"]!), .assigned(slug: "team", project: "WEB"),
        .standup(slug: "team", project: "WEB"), .mention(channel: NotificationPlaces.direct["team"]!),
        .mention(channel: NotificationPlaces.channels["side/OPS"]!), .assigned(slug: "side", project: "OPS"),
        .replies(channel: NotificationPlaces.direct["side"]!), .review,
    ]

    func store(_ about: [StoredNotification.About], for account: String = "a") {
        for one in about.reversed() {
            let item = StoredNotification(number: (server.items[account]?.last?.number ?? 100) + 1, about: one)
            server.items[account, default: []].append(item)
            server.events[account, default: []].append(server.new(item, account))
        }
    }

    /// The shell of `team` with the centre on screen.
    func open(_ about: [StoredNotification.About] = everything, pageSize: Int = 20) async {
        server.pageSize = pageSize
        store(about)
        await workspaces.load()
        workspaces.enter("team")
        await follow()
        show()
        _ = await until { self.isStill }
    }

    /// As the shell does after the choice changed.
    func follow() async {
        navigation.shows(workspace: workspaces.currentSlug)
        if let slug = workspaces.currentSlug { await directory.load(workspace: slug) }
    }

    func show() {
        center = directory.notificationCenter()
        opening = NotificationOpening(
            center: center, directory: directory, workspaces: workspaces, navigation: navigation,
            userID: { NotificationPlaces.me }, clock: clock)
        center.appear(in: window)
    }

    var isStill: Bool { !center.isReading && !center.isReadingOlder && opening.openingID == nil }
    func settle() async -> Bool { await until { self.isStill } }

    var rows: [NotificationRow] { center.rows ?? [] }
    /// The places in the list whose text shows nothing.
    var hidden: [Int] { rows.indices.filter { rows[$0].text.isHidden } }

    func signIn(_ account: String) {
        directory.reset()
        tokens.save(SessionTokens(accessToken: "\(account)2", refreshToken: "r2"))
    }

    func disconnect() { realtime.apply(.reconnecting) }

    /// The socket is up, and its catch-up has come to the feeds at once.
    func connect() {
        realtime.apply(.connected)
        directory.noteReconnected()
    }

    func event(_ json: String) async { await realtime.handle(SocketEvent(payload: json)!) }

    /// Over the socket, which must be up.
    func hear(_ json: String) { realtime.arrived(SocketEvent(payload: json)!) }

    /// The socket brings all that the server has sent to the account since.
    func deliver(_ account: String = "a") {
        for event in server.events.removeValue(forKey: account) ?? [] { hear(event) }
    }

    /// Time goes by, and what it starts goes out.
    func pass(_ time: Duration = NotificationCount.gather) async {
        await quiet(rounds: 12)
        clock.advance(by: time)
        await quiet(rounds: 12)
    }

    /// Opens the row at [index] and waits for what comes of it.
    func tap(_ index: Int) async {
        opening.open(rows[index])
        _ = await until { self.opening.openingID == nil }
    }
}

/// The reader has pulled the list down.
@MainActor
final class Pull {
    private(set) var hasEnded = false

    init(_ center: NotificationCenterStore) {
        Task {
            await center.refreshed()
            hasEnded = true
        }
    }
}
