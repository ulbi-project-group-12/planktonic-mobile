import Foundation
import Observation

/// The connection states a screen shows (CONNECTION_STATES in packages/contracts/src/realtime.ts).
public enum ConnectionState: Equatable, Sendable {
    case connecting
    case connected
    /// Connected, still catching up on what was missed.
    case syncing
    case reconnecting
    case offline
}

/// An attachment of a realtime message (`MessageAttachment` in packages/contracts/src/message.ts).
struct RealtimeAttachment: Decodable, Sendable {
    let fileId: String?
    let name: String?
    let mime: String?
    let size: Int?
    let status: String?
    let width: Int?
    let height: Int?

    private enum CodingKeys: String, CodingKey {
        case fileId, name, mime, size, status, width, height
    }

    init(from decoder: any Decoder) {
        guard let container = try? decoder.container(keyedBy: CodingKeys.self) else {
            fileId = nil
            name = nil
            mime = nil
            size = nil
            status = nil
            width = nil
            height = nil
            return
        }
        fileId = try? container.decode(String.self, forKey: .fileId)
        name = try? container.decode(String.self, forKey: .name)
        mime = try? container.decode(String.self, forKey: .mime)
        size = try? container.decode(Int.self, forKey: .size)
        status = try? container.decode(String.self, forKey: .status)
        width = try? container.decode(Int.self, forKey: .width)
        height = try? container.decode(Int.self, forKey: .height)
    }

    var feedAttachment: FeedAttachment? {
        guard let fileId, UUID(uuidString: fileId) != nil, let name, let mime, let size, size >= 0,
            let status
        else { return nil }
        return FeedAttachment(
            fileId: fileId, name: name, mime: mime, size: size,
            status: FeedAttachmentStatus(rawValue: status),
            width: width.flatMap { $0 > 0 ? $0 : nil }, height: height.flatMap { $0 > 0 ? $0 : nil })
    }
}

/// The attachments of a realtime message. Anything but a list counts as none: it must not take the
/// message, or its deletion, down with it.
struct RealtimeAttachments: Decodable, Sendable {
    let entries: [RealtimeAttachment]

    init(from decoder: any Decoder) {
        entries = (try? [RealtimeAttachment](from: decoder)) ?? []
    }
}

/// `forwarded` of a realtime message. A shape this version cannot read counts as none: it must not take
/// the message down with it.
struct RealtimeForwarded: Decodable, Sendable {
    private struct Wire: Decodable {
        let messageId: String
        let channelId: String
        let body: String
        let createdAt: String
    }

    let original: ForwardedOriginal?

    init(from decoder: any Decoder) {
        guard let wire = try? Wire(from: decoder), let date = try? ServerDateTranscoder().decode(wire.createdAt) else {
            original = nil
            return
        }
        original = ForwardedOriginal(
            messageID: wire.messageId, channelID: wire.channelId, body: wire.body, createdAt: date)
    }
}

/// A message of a realtime event: `MessageResponse` (packages/contracts/src/message.ts).
struct RealtimeMessage: Decodable, Sendable {
    let id: String
    let seq: String
    let channelId: String
    let authorId: String
    let clientMsgId: String
    let body: String
    let createdAt: String
    let editedAt: String?
    let deletedAt: String?
    let deletedByModerator: Bool
    let version: Int
    let attachments: RealtimeAttachments?
    let forwarded: RealtimeForwarded?

    var feedMessage: FeedMessage? {
        let dates = ServerDateTranscoder()
        guard let seq = Int64(seq), let created = try? dates.decode(createdAt) else { return nil }
        return FeedMessage(
            id: id, clientMsgId: clientMsgId.lowercased(), seq: seq, authorId: authorId, body: body,
            createdAt: created, editedAt: editedAt.flatMap { try? dates.decode($0) },
            deletedAt: deletedAt.flatMap { try? dates.decode($0) }, deletedByModerator: deletedByModerator,
            version: version, attachments: (attachments?.entries ?? []).compactMap(\.feedAttachment),
            forwarded: forwarded?.original)
    }
}

/// A pin of a realtime event: `PinResponse` (packages/contracts/src/pin.ts).
struct RealtimePin: Decodable, Sendable {
    let channelId: String
    let messageId: String
    let pinnedById: String
    let pinnedAt: String
    let message: RealtimeMessage

    var channelPin: ChannelPin? {
        let dates = ServerDateTranscoder()
        guard let pinned = try? dates.decode(pinnedAt), let message = message.feedMessage else { return nil }
        return ChannelPin(
            channelID: channelId, messageID: messageId, pinnedByID: pinnedById, pinnedAt: pinned,
            message: message)
    }
}

/// A thread reply of a realtime event: `ThreadReplyResponse` (packages/contracts/src/thread.ts).
private struct RealtimeReply: Decodable {
    let id: String
    let parentId: String
    let threadSeq: Int
    let channelId: String
    let authorId: String
    let clientMsgId: String
    let body: String
    let createdAt: String
    let editedAt: String?
    let deletedAt: String?
    let deletedByModerator: Bool
    let version: Int

    var threadReply: ThreadReply? {
        let dates = ServerDateTranscoder()
        guard threadSeq > 0, let created = try? dates.decode(createdAt) else { return nil }
        return ThreadReply(
            threadSeq: threadSeq,
            message: FeedMessage(
                id: id, clientMsgId: clientMsgId.lowercased(), seq: nil, authorId: authorId, body: body,
                createdAt: created, editedAt: editedAt.flatMap { try? dates.decode($0) },
                deletedAt: deletedAt.flatMap { try? dates.decode($0) }, deletedByModerator: deletedByModerator,
                version: version))
    }
}

private struct ReplyNewEvent: Decodable {
    struct Summary: Decodable {
        let replyCount: Int
        let lastReplyAt: String
        let recentReplierIds: [String]
    }
    let reply: RealtimeReply
    let thread: Summary

    var summary: ThreadSummary? {
        guard let last = try? ServerDateTranscoder().decode(thread.lastReplyAt) else { return nil }
        return ThreadSummary(
            replyCount: thread.replyCount, lastReplyAt: last, recentReplierIDs: thread.recentReplierIds)
    }
}
private struct ReactionChangedEvent: Decodable {
    struct Chip: Decodable {
        let emoji: String
        let count: Int
    }
    let channelId: String
    let messageId: String
    let actorId: String
    let emoji: String
    let actorReacted: Bool
    let reactions: [Chip]

    var change: ReactionChange {
        ReactionChange(
            messageID: messageId, actorID: actorId, emoji: emoji, actorReacted: actorReacted,
            counts: reactions.map { ReactionCount(emoji: $0.emoji, count: $0.count) })
    }
}
private struct ReplyChangedEvent: Decodable { let reply: RealtimeReply }
private struct MessageEvent: Decodable { let message: RealtimeMessage }
/// What every event from inside a channel has in one of four places.
private struct EventInChannel: Decodable {
    struct Part: Decodable { let channelId: String }
    let channelId: String?
    let message: Part?
    let pin: Part?
    let reply: Part?
    var id: String? { channelId ?? message?.channelId ?? pin?.channelId ?? reply?.channelId }
}
private struct PinAddedEventPayload: Decodable { let pin: RealtimePin }
private struct PinRemovedEventPayload: Decodable {
    let channelId: String
    let messageId: String
}
private struct ChannelsRemovedEvent: Decodable { let channelIds: [String] }
private struct ReadUpdatedEvent: Decodable {
    let channelId: String
    let lastReadSeq: String
    let unreadCount: Int?
    let mentionCount: Int?
}
private struct MentionEvent: Decodable {
    let channelId: String
    let messageId: String
    let seq: String
    let authorId: String
    let kind: String
}
private struct ChannelEvent: Decodable {
    let workspaceSlug: String
    let channelId: String
}
private struct ProjectEvent: Decodable {
    let workspaceSlug: String
    let projectKey: String
}
private struct PullRequestsEvent: Decodable { let taskKeys: [String]? }
/// The app sends it without `userId`.
private struct TypingEvent: Decodable {
    let channelId: String
    let userId: String
}
private struct TypingRequest: Encodable { let channelId: String }
/// As little of `message:new` as ends a line of `typing`.
private struct AuthorEvent: Decodable {
    struct Message: Decodable {
        let channelId: String
        let authorId: String
    }
    let message: Message
}
private struct PresenceChangedEvent: Decodable {
    let userId: String
    let status: String
}
private struct FileReadyEventPayload: Decodable {
    let channelId: String
    let messageId: String
    let fileId: String
    let status: String
    let width: Int?
    let height: Int?

    /// Same edge validation as `FileReadyEvent`: READY needs a positive upright size, REJECTED
    /// carries none. An unknown newer status is ignored rather than guessed.
    var settlement: AttachmentSettlement? {
        guard UUID(uuidString: channelId) != nil, UUID(uuidString: messageId) != nil,
            UUID(uuidString: fileId) != nil
        else { return nil }
        switch status {
        case "READY":
            guard let width, width > 0, let height, height > 0 else { return nil }
            return .ready(width: width, height: height)
        case "REJECTED":
            guard width == nil, height == nil else { return nil }
            return .rejected
        default: return nil
        }
    }
}

/// What the live updates ask of the signed-in account. A protocol for the same reason as `SocketClock`.
@MainActor
public protocol RealtimeAccount {
    /// Asks for the profile again; used while it is not known whose account this is.
    func loadUser() async
    func retryAttachments() async
    /// Whether the open viewer's message was deleted while the socket was down; false: not answered.
    func checkViewer() async -> Bool
}

/// Live updates for the signed-in user (UL-506): one socket while the app is in the foreground,
/// events applied to the open feeds and lists, a catch-up over REST after every connect.
@MainActor
@Observable
public final class RealtimeStore {
    /// Starts as connecting: the socket opens as soon as the main screen appears, and a stopped
    /// socket (signed out, in the background) is about to open again, not waiting for a network.
    public private(set) var state: ConnectionState = .connecting
    /// The server refused the socket for an unconfirmed email: no live updates until confirmed.
    public private(set) var refused = false

    private let directory: ChannelDirectory
    @ObservationIgnored private let currentUserID: () -> String?
    @ObservationIgnored private let account: (any RealtimeAccount)?
    /// Channel and message id of every live deletion, whether or not a feed has the message loaded.
    @ObservationIgnored private let messageDeleted: @MainActor (String, String) -> Void
    @ObservationIgnored private var socket: RealtimeSocket?
    @ObservationIgnored private let makeSocket: (RealtimeSocket.Hooks) -> RealtimeSocket?
    /// The catch-ups of this connection that are out; one of an earlier connection decides nothing here.
    @ObservationIgnored private var catchUps = 0
    /// Between `start` and `stop`: a network change reconnects only a socket that should run.
    @ObservationIgnored private var running = false
    @ObservationIgnored private var networkWatch: Task<Void, Never>?
    /// A catch-up that failed (the api answered 503, the request timed out) is tried again on a
    /// backoff while the socket stays up, instead of waiting for the next CONNECT.
    @ObservationIgnored private var catchUpRetry: Task<Void, Never>?
    /// At most one; it ends with the connection it was started for, and the next one checks anew.
    @ObservationIgnored private var viewerCheck: Task<Void, Never>?
    /// This connection's first catch-up has not reached the feeds yet.
    @ObservationIgnored private var feedsMissedEvents = false
    @ObservationIgnored private let clock: any SocketClock
    /// The socket's last status was `.connected`: only then may a catch-up end in `.connected`.
    @ObservationIgnored private var socketUp = false
    /// The number of the connection that is up; nil from the moment it breaks. `socketUp` and `state` follow
    /// only after the pause before the next attempt, so that a short drop shows no line about it.
    @ObservationIgnored private var liveConnection: Int?
    @ObservationIgnored private var connections = 0
    /// Bumped by `reset`: the hooks of an older socket check it and fall silent.
    @ObservationIgnored private var socketGeneration = 0

    /// [token] is the access token of the moment; [refreshToken] renews it (an authenticated
    /// request that meets a 401 refreshes through the client's middleware). Without an [account] there is no
    /// profile, attachment or viewer to ask about.
    public init(
        apiBaseURL: URL, directory: ChannelDirectory, connector: any WebSocketConnector = URLSessionWebSocketConnector(),
        clock: any SocketClock = SystemSocketClock(), account: (any RealtimeAccount)? = nil,
        currentUserID: @escaping () -> String? = { nil },
        messageDeleted: @escaping @MainActor (_ channelID: String, _ messageID: String) -> Void = { _, _ in },
        token: @escaping @Sendable () async -> String?, refreshToken: @escaping @Sendable () async -> Void
    ) {
        self.directory = directory
        self.currentUserID = currentUserID
        self.account = account
        self.messageDeleted = messageDeleted
        self.clock = clock
        let url = RealtimeSocket.url(apiBaseURL: apiBaseURL)
        makeSocket = { partial in
            guard let url else { return nil }
            let hooks = RealtimeSocket.Hooks(
                token: token, refreshToken: refreshToken, status: partial.status, lost: partial.lost, connected: partial.connected,
                event: partial.event, arrived: partial.arrived)
            return RealtimeSocket(url: url, connector: connector, hooks: hooks, clock: clock)
        }
        // Events buffered for a removed channel can never be applied: keeping them would only hold the
        // flush task polling. Ones whose list is still loading stay buffered.
        directory.forgotten = { [weak self] gone in
            self?.pendingMessages.removeAll { gone.contains($0.channelID.lowercased()) }
        }
        directory.typingSender = { [weak self] in self?.typingSender(in: $0) }
    }

    /// Signed in and in the foreground.
    public func start() async {
        running = true
        if !pendingMessages.isEmpty { schedulePendingMessagesFlush() }
        if socket == nil { socket = makeSocket(socketHooks()) }
        await socket?.start()
    }

    /// Hooks for a new socket. They go quiet after `reset`: what the old socket still had on its
    /// way (a status, an event mid-delivery) must not reach the next account's screen.
    func socketHooks() -> RealtimeSocket.Hooks {
        let current = socketGeneration
        return RealtimeSocket.Hooks(
            token: { nil }, refreshToken: {},
            status: { @MainActor [weak self] status in
                guard let self, self.socketGeneration == current else { return }
                self.apply(status)
            },
            lost: { @MainActor [weak self] in
                guard let self, self.socketGeneration == current else { return }
                self.connectionBroke()
            },
            connected: { @MainActor [weak self] in
                guard let self, self.socketGeneration == current else { return }
                await self.connected()
            },
            event: { @MainActor [weak self] event in
                guard let self, self.socketGeneration == current else { return }
                await self.handle(event)
            },
            arrived: { @MainActor [weak self] event in
                guard let self, self.socketGeneration == current else { return }
                self.arrived(event)
            })
    }

    /// Signed out, or in the background: the socket closes (iOS would freeze it anyway).
    public func stop() async {
        running = false
        connectionLost()
        pendingMessagesFlush?.cancel()
        pendingMessagesFlush = nil
        await socket?.stop()
    }

    /// The network changed under a running socket that may be dead without knowing it.
    public func reconnect() async {
        guard running else { return }
        // Closing the old socket takes its time, and nobody else tells of its end.
        connectionBroke()
        await socket?.reconnect()
    }

    /// Network changes, watched once for the whole app (every window shares this store). A burst
    /// of path updates (a Wi-Fi to cellular handover) settles for a second before one reconnect.
    /// [changes] is called only for the first watch, so a window that appears again does not
    /// start a monitor of its own.
    public func watchNetwork(_ changes: () -> AsyncStream<Void>) {
        guard networkWatch == nil else { return }
        let stream = changes()
        networkWatch = Task { [weak self] in
            // Debounced: one reconnect a second after the last change of a burst.
            var pending: Task<Void, Never>?
            for await _ in stream {
                pending?.cancel()
                pending = Task { [weak self] in
                    try? await Task.sleep(for: .seconds(1))
                    guard !Task.isCancelled else { return }
                    await self?.reconnect()
                }
            }
            pending?.cancel()
        }
    }

    /// Signed out: the next sign-in starts from a fresh socket.
    public func reset() async {
        running = false
        connectionLost()
        socketGeneration += 1
        pendingMessagesFlush?.cancel()
        pendingMessagesFlush = nil
        pendingMessages = []
        let old = socket
        socket = nil
        refused = false
        state = .connecting
        await old?.stop()
    }

    func apply(_ status: RealtimeSocket.Status) {
        socketUp = status == .connected
        // The socket went down: its next CONNECT catches up anyway, and a retry now would show
        // "Updating…" (or even "connected") over a socket that is not there.
        if socketUp {
            connections += 1
            catchUps = 0
            liveConnection = connections
            directory.noteConnected()
        } else {
            connectionLost()
        }
        switch status {
        case .connecting: state = .connecting
        // Every connect runs a catch-up, which ends in `.connected`: no connected→syncing blink.
        case .connected: state = .syncing
        case .reconnecting: state = .reconnecting
        case .offline: state = .offline
        case .stopped: state = .connecting
        case .refused:
            state = .offline
            refused = true
        }
    }

    /// Every connect: events sent while the socket was down are lost, so the lists and the open
    /// feeds are fetched again.
    func connected() async {
        // It waits its turn behind the events before it: when its socket has dropped meanwhile, or the
        // app left, the next connection catches up.
        guard socketUp else { return }
        refused = false
        cancelCatchUpTasks()
        // Started without a network: the first connection is also the first chance to learn whose
        // unsent messages wait here (UL-809).
        if currentUserID() == nil, let account {
            Task { await account.loadUser() }
        }
        startViewerCheck()
        feedsMissedEvents = true
        let connection = liveConnection
        await catchUp(attempt: 1)
        // Only now: until here events wait, and a snapshot would go out of date behind them. When the
        // connection was lost meanwhile, the next one reads it.
        if connection != nil, liveConnection == connection { directory.followPresence() }
    }

    private static let viewerChecks = 5

    /// Beside the catch-up: live events wait for that one, and one of them may close the viewer itself.
    private func startViewerCheck() {
        guard let account else { return }
        viewerCheck = Task { [clock] in
            for attempt in 1...Self.viewerChecks {
                if await account.checkViewer() || Task.isCancelled { return }
                let pause = RealtimeSocket.backoff(attempt: attempt, random: clock.jitter())
                do { try await clock.wait(pause) } catch { return }
            }
        }
    }

    /// Lists and open feeds fetched again. Until the lists and every feed are complete the state stays
    /// `.syncing` and a retry is scheduled.
    private func catchUp(attempt: Int) async {
        // A retry whose socket dropped meanwhile: the reconnect's own catch-up takes over.
        guard attempt == 1 || socketUp else { return }
        catchUps += 1
        let connection = connections
        state = .syncing
        // The connect itself has asked for the lists, the pins and "Saved".
        var listed = true
        if attempt == 1 {
            listed = await directory.loadForCatchUp()
        } else if let slug = directory.workspaceSlug {
            listed = await directory.load(workspace: slug)
        }
        await account?.retryAttachments()
        // Not awaited: a slow one must not hold the feeds' syncing state.
        for feed in directory.openFeeds {
            if attempt > 1 { feed.refetchLists() } else { feed.saved.refetch() }
        }
        // Not awaited either: socket events, such as a lost channel, wait for this function. Its
        // failure shows on the Saved screen with its own retry.
        if attempt > 1 { directory.savedMessagesList?.refetch() }
        // Once for a connection, not for each try. The feeds read their older rows again by themselves,
        // after what the catch-up brings: live events do not wait for that.
        if feedsMissedEvents {
            feedsMissedEvents = false
            directory.noteReconnected()
        }
        let complete = await withTaskGroup(of: Bool.self) { group in
            for feed in directory.openFeeds {
                group.addTask { await feed.catchUp() }
            }
            var all = true
            for await done in group where !done { all = false }
            return all
        }
        // A mark whose request failed goes out now: once for the connection, and once the server answers
        // everything again. The tries between leave it to its own pause.
        if attempt == 1 || (complete && listed) {
            for feed in directory.openFeeds { feed.retryVisibleReads() }
        }
        guard connection == connections else { return }
        catchUps -= 1
        guard catchUps == 0, state == .syncing else { return }
        if complete, listed {
            state = .connected
            directory.catchUpCompleted()
        } else {
            scheduleCatchUpRetry(attempt: attempt)
        }
    }

    private func scheduleCatchUpRetry(attempt: Int) {
        guard running, catchUpRetry == nil else { return }
        let delay = RealtimeSocket.backoff(attempt: attempt, random: clock.jitter())
        catchUpRetry = Task { [weak self, clock] in
            do { try await clock.wait(delay) } catch { return }
            guard !Task.isCancelled, let self else { return }
            self.catchUpRetry = nil
            await self.catchUp(attempt: attempt + 1)
        }
    }

    private func connectionLost() {
        liveConnection = nil
        socketUp = false
        cancelCatchUpTasks()
        feedsMissedEvents = false
        directory.noteDisconnected()
    }

    /// The socket broke, and the pause before the next attempt begins. Who is online is not known from here on.
    private func connectionBroke() {
        liveConnection = nil
        directory.eventsStopped()
    }

    private func cancelCatchUpTasks() {
        catchUpRetry?.cancel()
        catchUpRetry = nil
        viewerCheck?.cancel()
        viewerCheck = nil
    }

    /// `message:new` events whose own/foreign call waits for the profile refresh (UL-762).
    @ObservationIgnored private var pendingMessages: [(channelID: String, seq: Int64, authorId: String)] = []
    @ObservationIgnored private var pendingMessagesFlush: Task<Void, Never>?

    private func flushPendingMessages(userID: String) {
        guard !pendingMessages.isEmpty else { return }
        var waiting: [(channelID: String, seq: Int64, authorId: String)] = []
        for pending in pendingMessages {
            // A list snapshot can still be on its way. Without its unread state the event would
            // be dropped, so keep it buffered until that channel exists.
            guard directory.unread(for: pending.channelID) != nil else {
                waiting.append(pending)
                continue
            }
            directory.applyMessage(
                channelID: pending.channelID, seq: pending.seq,
                own: pending.authorId.caseInsensitiveCompare(userID) == .orderedSame)
        }
        pendingMessages = waiting
    }


    /// The own/foreign answer can arrive after the event that needs it. Poll only while such an
    /// event is buffered: once the profile names the user, the buffer is applied without waiting
    /// for another socket event.
    private func schedulePendingMessagesFlush() {
        guard pendingMessagesFlush == nil else { return }
        let generation = socketGeneration
        pendingMessagesFlush = Task { [weak self] in
            var pause: Duration = .milliseconds(100)
            while !Task.isCancelled {
                guard let self, self.socketGeneration == generation else { return }
                if let userID = self.currentUserID() {
                    self.flushPendingMessages(userID: userID)
                    if self.pendingMessages.isEmpty {
                        self.pendingMessagesFlush = nil
                        return
                    }
                }
                try? await Task.sleep(for: pause)
                pause = min(pause * 2, .seconds(2))
            }
        }
    }

    /// Who types, at once: `handle` waits for a catch-up, which can take longer than the line lives. In the order of
    /// the server, so the message that ends the line is heard here too. The notifications are of no catch-up either.
    func arrived(_ event: SocketEvent) {
        // Of a connection that has ended.
        guard liveConnection != nil else { return }
        switch event.name {
        case "typing":
            guard let typing = try? event.argument(TypingEvent.self) else { return }
            directory.openFeed(typing.channelId)?.noteTyping(typing.userId)
        case "message:new":
            guard let message = try? event.argument(AuthorEvent.self).message else { return }
            directory.openFeed(message.channelId)?.typing.wrote(message.authorId)
        case "notification:new", "notification:read": directory.notificationHeard(event)
        default: break
        }
    }

    /// Only over the connection that is up now, as the user types, and only while it is.
    private func typingSender(in channelID: String) -> SendTyping? {
        guard let socket, let connection = liveConnection else { return nil }
        return { [weak self] isWanted in
            await socket.emit("typing", TypingRequest(channelId: channelID)) { @MainActor in
                isWanted() && self?.liveConnection == connection
            }
        }
    }

    func handle(_ event: SocketEvent) async {
        if let userID = currentUserID() { flushPendingMessages(userID: userID) }
        let channelID = (try? event.argument(EventInChannel.self))?.id
        // To readers too, but they only say that a list has changed: the list read for it may fail.
        let isAboutTheChannel = event.name == "direct-messages:changed" || event.name.hasPrefix("channel:")
        switch event.name {
        case "channel:removed": break
        case "project:added": directory.sightings.noteProjectJoined()
        case _ where isAboutTheChannel: if let channelID { directory.sightings.noteChange(channelID) }
        // From inside a channel, so the reader is in it.
        default: if let channelID { directory.noteSeen([channelID]) }
        }
        switch event.name {
        case "message:new":
            guard let message = try? event.argument(MessageEvent.self).message, let feed = message.feedMessage,
                let seq = feed.seq
            else { return }
            if let userID = currentUserID() {
                let own = message.authorId.caseInsensitiveCompare(userID) == .orderedSame
                directory.applyMessage(channelID: message.channelId, seq: seq, own: own)
            } else {
                // The profile refresh has not named the user yet: whose message it is decides
                // whether the counter moves, so the event waits rather than guessing.
                if pendingMessages.count < 500 {
                    pendingMessages.append((channelID: message.channelId, seq: seq, authorId: message.authorId))
                    schedulePendingMessagesFlush()
                }
            }
            if let open = directory.openFeed(message.channelId), !(await open.receive(feed)) {
                scheduleCatchUpRetry(attempt: 1)
            }
        case "read:updated":
            guard let read = try? event.argument(ReadUpdatedEvent.self), let seq = Int64(read.lastReadSeq) else { return }
            directory.applyRead(
                channelID: read.channelId, lastReadSeq: seq, unreadCount: read.unreadCount,
                mentionCount: read.mentionCount)
        case "pin:added":
            guard let added = try? event.argument(PinAddedEventPayload.self), let pin = added.pin.channelPin,
                let pins = directory.openFeed(pin.channelID)?.pins
            else { return }
            pins.applyPinAdded(pin)
        case "pin:removed":
            guard let removed = try? event.argument(PinRemovedEventPayload.self),
                let pins = directory.openFeed(removed.channelId)?.pins
            else { return }
            pins.applyPinRemoved(messageID: removed.messageId)
        case "message:updated", "message:deleted":
            guard let message = try? event.argument(MessageEvent.self).message, let feed = message.feedMessage else { return }
            if event.name == "message:deleted" { messageDeleted(message.channelId, feed.id) }
            directory.savedMessagesList?.applyMessage(feed)
            directory.tasks?.myWork.messageChanged(feed.id, isDeleted: event.name == "message:deleted")
            if let open = directory.keptFeed(message.channelId) {
                open.replace(feed)
                if event.name == "message:updated" {
                    open.pins.applyMessageUpdated(feed)
                } else {
                    open.pins.applyMessageDeleted(messageID: feed.id)
                }
            }
            // An edit can remove a mention and a deletion always does: the server list is the
            // count that knows, so the badge cannot wait for a restart or a reconnect.
            await reloadLists()
        case "reaction:changed":
            guard let changed = try? event.argument(ReactionChangedEvent.self) else { return }
            directory.keptFeed(changed.channelId)?.apply(changed.change)
        case "thread:reply:new":
            guard let new = try? event.argument(ReplyNewEvent.self), let reply = new.reply.threadReply,
                let summary = new.summary
            else { return }
            directory.keptFeed(new.reply.channelId)?.receive(reply, summary: summary, rootID: new.reply.parentId)
        case "thread:reply:updated", "thread:reply:deleted":
            guard let changed = try? event.argument(ReplyChangedEvent.self), let reply = changed.reply.threadReply
            else { return }
            directory.keptFeed(changed.reply.channelId)?.apply(changed: reply, rootID: changed.reply.parentId)
            directory.tasks?.myWork.messageChanged(changed.reply.id, isDeleted: event.name == "thread:reply:deleted")
        case "file:ready":
            guard let ready = try? event.argument(FileReadyEventPayload.self), let settlement = ready.settlement,
                let feed = directory.keptFeed(ready.channelId)
            else { return }
            feed.settleAttachment(fileID: ready.fileId, messageID: ready.messageId, settlement: settlement)
        case "mention:new":
            guard let mention = try? event.argument(MentionEvent.self), let seq = Int64(mention.seq) else { return }
            directory.applyMention(channelID: mention.channelId, seq: seq)
            await reloadLists()
        case "channel:removed":
            guard let removed = try? event.argument(ChannelsRemovedEvent.self) else { return }
            directory.savedMessagesList?.forget(channels: removed.channelIds)
            directory.forget(channels: removed.channelIds)
            await reloadLists()
        case "direct-messages:changed", "channel:updated", "channel:changed":
            if let channelID {
                directory.noteChanged(channelID)
                directory.keptFeed(channelID)?.noteMembershipChanged()
            }
            guard let changed = try? event.argument(ChannelEvent.self) else { return }
            // The lists say what it means for the workspace on screen.
            guard changed.workspaceSlug == directory.workspaceSlug else { return directory.noteMayBeBack() }
            await reloadLists()
        // Shown as it came: `arrived`.
        case "typing", "notification:new", "notification:read": break
        case "presence:changed":
            guard let changed = try? event.argument(PresenceChangedEvent.self) else { return }
            // A status of a newer server does not say "online".
            directory.presence?.apply(userID: changed.userId, isOnline: changed.status == "online")
        // Not awaited: a slow task read must not hold up the messages behind it.
        case "task:created", "task:updated":
            directory.tasks?.handle(event)
        case "project:added", "project:removed":
            directory.tasks?.handle(event)
            // The list of projects follows too, also for a project without channels.
            guard let changed = try? event.argument(ProjectEvent.self) else { return }
            if event.name == "project:added" { directory.noteMayBeBack() }
            guard changed.workspaceSlug == directory.workspaceSlug else {
                if event.name == "project:removed" { directory.projectRemoved(changed.projectKey, elsewhere: changed.workspaceSlug) }
                return
            }
            directory.noteProjectsChanged()
        // Null for the whole project: who sees its repository may have changed.
        case "task:pull-requests:changed":
            guard let changed = try? event.argument(PullRequestsEvent.self), changed.taskKeys == nil else { return }
            directory.noteRepositoriesChanged()
        default:
            break
        }
    }

    private func reloadLists() async {
        if let slug = directory.workspaceSlug { await directory.load(workspace: slug) }
    }
}
