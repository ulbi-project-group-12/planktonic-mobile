import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// What the reader writes in one thread (UL-988): the draft, the replies the server has not confirmed, and
/// the edits and deletions of stored ones. `ThreadStore` has what the server has.
///
/// The outbox has it, for the sign-in: closing the thread, another channel, a refusal or another workspace
/// loses nothing. It works through the channel's feed of the moment and has none while another workspace is
/// open. In memory only, so it ends with the sign-in, the channel's removal and the app. The draft is also on
/// the device (`DraftStore`).
///
/// A reply keeps its `clientMsgId` for every try, so the server stores it once. Its row goes when the
/// server's copy is known, whoever brings it first: the answer, the live event or a read. The user retries;
/// the app does not by itself.
@MainActor
@Observable
public final class ThreadComposer: ComposerDraft {
    public var draft: String {
        get { retired ? "" : drafts.text(at: place) }
        set { if !retired { drafts.setText(newValue, at: place) } }
    }
    public var mentionPicks: [MentionPick] {
        get { retired ? [] : drafts.picks(at: place) }
        set { if !retired { drafts.setPicks(newValue, at: place) } }
    }
    /// Not confirmed yet, in the order written; `id` is the `clientMsgId`.
    public private(set) var unsent: [FeedMessage] = []
    public let changes: MessageChanges

    private let client: Client
    private let channelID: String
    private let rootID: String
    private let authorID: String
    private let drafts: DraftStore
    private let place: DraftPlace
    private weak var feed: MessageFeed?
    /// Without a feed: whether the replies already sent still go out one after another, as the channel's
    /// messages do in another workspace. Not if the lists had lost the channel or had it archived.
    @ObservationIgnored private var sendsAlone = false
    /// One at a time: the replies keep the order they were written in.
    @ObservationIgnored private(set) var sender: Task<Void, Never>?
    /// The server said no to them, and not to those behind them.
    @ObservationIgnored private var refused: Set<String> = []
    /// A retry gets the same refusal.
    private var refusedForGood: Set<String> = []
    /// A try had no clear answer: the server may have them.
    @ObservationIgnored private var maybeStored: Set<String> = []
    /// Numbers of the replies changed here: a deletion can be tried again when the row is not loaded.
    @ObservationIgnored private var positions: [String: Int64] = [:]
    @ObservationIgnored private var retired = false

    init(client: Client, rootID: String, authorID: String, feed: MessageFeed, drafts: DraftStore) {
        self.client = client
        channelID = feed.channelID
        self.rootID = rootID
        self.authorID = authorID
        self.drafts = drafts
        place = DraftPlace(channelID: feed.channelID, rootID: rootID)
        self.feed = feed
        changes = MessageChanges(inThreadOf: feed.changes)
        changes.target = self
    }

    public var mentionCandidates: [MentionCandidate] { feed?.mentionCandidates(keeping: composerPicks) ?? [] }

    private var thread: ThreadStore? { feed?.threads[rootID] }

    // MARK: sending

    /// Sends the draft and clears it. Returns the id of its row; nil: nothing to send, too long, an edit is
    /// open, or no channel to send to.
    func send() -> String? {
        let body = prepareDraftForSend().trimmingCharacters(in: .whitespacesAndNewlines)
        guard canSend, changes.edit == nil, MessageFeed.fits(body) else { return nil }
        let key = ClientMessageID.make()
        unsent.append(
            FeedMessage(
                id: key, clientMsgId: key, seq: nil, authorId: authorID, body: body, createdAt: .now,
                delivery: .sending))
        // Before the request: the reply is in memory only, and once it may be sent its text is no draft.
        drafts.clear(place)
        rearm()
        startSending()
        return key
    }

    public func canRetry(_ id: String) -> Bool { !refusedForGood.contains(id) }

    /// Sends a failed reply again, under its own `clientMsgId`. A refused one goes only when it is asked for.
    func retry(_ id: String) {
        guard canSend, canRetry(id), unsent.contains(where: { $0.id == id && $0.delivery == .failed }) else { return }
        refused.remove(id)
        rearm()
        startSending()
    }

    /// Those that a failure of the sending stopped go with a Retry or a new reply, in their place: neither
    /// overtakes them, as in the channel.
    private func rearm() {
        for index in unsent.indices where !refused.contains(unsent[index].id) { unsent[index].delivery = .sending }
    }

    /// Drops a failed reply. One the server may have after all is looked for.
    public func discard(_ id: String) {
        guard let index = unsent.firstIndex(where: { $0.id == id && $0.delivery == .failed }) else { return }
        unsent.remove(at: index)
        if maybeStored.contains(id) { thread?.noteMissedEvents() }
    }

    private func startSending() {
        feed?.unsent.noteWriting(in: channelID)
        guard sender == nil else { return }
        sender = Task { await sendAll() }
    }

    private static func takesReplies(_ feed: MessageFeed) -> Bool { feed.canSend && !feed.isArchived() }

    private func sendAll() async {
        while let reply = unsent.first(where: { $0.delivery == .sending }) {
            // The channel was lost or archived after the press.
            guard feed.map(Self.takesReplies) ?? sendsAlone else {
                failAll()
                break
            }
            do {
                let answer = try await client.threadsCreate(
                    path: .init(channelId: channelID, messageId: rootID),
                    body: .json(.init(body: reply.body, clientMsgId: reply.id))
                ).created.body.json
                unsent.removeAll { $0.id == reply.id }
                // In the feed of now, which may not be the one it was sent from.
                if !retired { feed?.showOwn(ThreadReply(answer), rootID: rootID) }
            } catch {
                fail(reply.id, error)
            }
        }
        sender = nil
    }

    private func fail(_ id: String, _ error: any Error) {
        let status = error.apiError?.status
        let isRefusal = status.map(Outbox.refusals.contains) ?? false
        if !retired { thread?.noteRefusedWrite(error, ofReply: false) }
        // Confirmed meanwhile, by the live event or a read: the answer says nothing about the others.
        guard let index = unsent.firstIndex(where: { $0.id == id }) else { return }
        unsent[index].delivery = .failed
        if status.map({ $0 >= 500 }) ?? true { maybeStored.insert(id) }
        // `message.client_msg_id_reused`, `thread.nested_reply`.
        if status == 409 { refusedForGood.insert(id) }
        // Those behind it must not overtake it.
        if isRefusal { refused.insert(id) } else { failAll() }
    }

    private func failAll() {
        for index in unsent.indices { unsent[index].delivery = .failed }
    }

    /// The server's copy of a reply, live or from a read. True: it was one of the unsent, whose row goes.
    @discardableResult
    func noteStored(_ message: FeedMessage) -> Bool {
        changes.noteConfirmed(message)
        guard changes.isOwn(message), let index = unsent.firstIndex(where: { $0.id == message.clientMsgId })
        else { return false }
        unsent.remove(at: index)
        return true
    }

    /// The channel is open again after another workspace.
    func attach(to feed: MessageFeed) {
        self.feed = feed
        changes.channel = feed.changes
    }

    func detach(from feed: MessageFeed) {
        sendsAlone = Self.takesReplies(feed)
        self.feed = nil
    }

    /// Nothing here would be missed.
    var isIdle: Bool {
        sender == nil && unsent.isEmpty && draft.allSatisfy(\.isWhitespace) && changes.edit == nil
            && changes.pending.isEmpty && changes.notice == nil
    }

    /// The channel is lost, or the sign-in over: late answers change nothing. [cancelling]: the reader signed
    /// out, and the reply on its way is given up too, as the channel's messages are.
    func retire(cancelling: Bool = false) {
        retired = true
        if cancelling { sender?.cancel() }
        unsent = []
        changes.retire()
    }
}

/// What the reader has in a channel's threads and only here.
struct ThreadWork: Equatable {
    var unsent: Set<String> = []
    /// The drafts and the open edits, as the server would get them.
    var typed: [String] = []
    /// The same without their text.
    var items: Set<String> = []
}

extension ThreadWork {
    @MainActor
    init(_ composers: [String: ThreadComposer], drafts: [String: String]) {
        for (id, body) in drafts.sorted(by: { $0.key < $1.key }) {
            typed.append("\(id) \(body)")
            items.insert("draft \(id)")
        }
        for (id, composer) in composers.sorted(by: { $0.key < $1.key }) {
            unsent.formUnion(composer.unsent.map(\.id))
            if let edit = composer.changes.edit {
                typed.append("\(id) \(edit.token) \(edit.body)")
                items.insert("edit \(id) \(edit.token)")
            }
        }
    }
}

extension ThreadComposer: ChangeTarget {
    var canSend: Bool { !retired && feed?.canSend == true }

    var knownPeople: [MentionCandidate] { feed?.knownPeople ?? [] }

    func confirmed(_ messageID: String) -> FeedMessage? { thread?.reply(messageID)?.message }

    func position(of message: FeedMessage) -> Int64? {
        if let reply = thread?.reply(message.id) { positions[message.id] = Int64(reply.threadSeq) }
        return positions[message.id]
    }

    func storedCopy(id: String, seq: Int64) async throws -> FeedMessage? {
        try await noting {
            try await client.threadsList(
                path: .init(channelId: channelID, messageId: rootID),
                query: .init(afterThreadSeq: String(seq - 1), limit: "1")
            ).ok.body.json.replies.first { $0.id == id }.map { ThreadReply($0).message }
        }
    }

    func update(_ messageID: String, body: String, version: Int) async throws -> (copy: FeedMessage?, version: Int) {
        try await noting {
            let answer = try await client.threadsUpdate(
                path: .init(channelId: channelID, messageId: rootID, replyId: messageID),
                body: .json(.init(body: body, version: version))
            ).ok.body.json
            return (ThreadReply(answer).message, answer.version)
        }
    }

    func delete(_ messageID: String) async throws -> FeedMessage? {
        try await noting {
            ThreadReply(
                try await client.threadsDelete(
                    path: .init(channelId: channelID, messageId: rootID, replyId: messageID)
                ).ok.body.json
            ).message
        }
    }

    func take(_ message: FeedMessage) {
        changes.noteConfirmed(message)
        thread?.apply(message)
    }

    private func noting<Answer>(_ request: () async throws -> Answer) async throws -> Answer {
        do { return try await request() } catch {
            if !retired { thread?.noteRefusedWrite(error, ofReply: true) }
            throw error
        }
    }
}

/// The fields every answer with a reply has: the generator makes a type for each operation.
protocol RESTReply {
    var id: String { get }
    var threadSeq: Int { get }
    var authorId: String { get }
    var clientMsgId: String { get }
    var body: String { get }
    var createdAt: Date { get }
    var editedAt: Date? { get }
    var deletedAt: Date? { get }
    var deletedByModerator: Bool { get }
    var version: Int { get }
}

extension Operations.ThreadsList.Output.Ok.Body.JsonPayload.RepliesPayloadPayload: RESTReply {}
extension Operations.ThreadsCreate.Output.Created.Body.JsonPayload: RESTReply {}
extension Operations.ThreadsUpdate.Output.Ok.Body.JsonPayload: RESTReply {}
extension Operations.ThreadsDelete.Output.Ok.Body.JsonPayload: RESTReply {}

extension ThreadReply {
    init(_ payload: some RESTReply) {
        self.init(
            threadSeq: payload.threadSeq,
            message: FeedMessage(
                id: payload.id, clientMsgId: payload.clientMsgId.lowercased(), seq: nil, authorId: payload.authorId,
                body: payload.body, createdAt: payload.createdAt, editedAt: payload.editedAt,
                deletedAt: payload.deletedAt, deletedByModerator: payload.deletedByModerator,
                version: payload.version))
    }
}
