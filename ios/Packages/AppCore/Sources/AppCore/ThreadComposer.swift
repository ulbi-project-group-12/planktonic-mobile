import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// What the reader writes in one thread (UL-988): the draft, the replies the server has not confirmed, and
/// the edits and deletions of stored ones. `ThreadStore` has what the server has.
///
/// The outbox has it, for the sign-in: closing the thread, another channel, a refusal or another workspace
/// loses nothing. It works through the channel's feed of the moment and has none while the channel is not open.
/// It ends with the sign-in and the channel's removal. The draft (`DraftStore`) and the unsent replies
/// (`StoredMessage.rootId`, UL-1045) are also on the device; edits and deletions are in memory only.
///
/// A reply keeps its `clientMsgId` for every try, also after a restart, so the server stores it once. Its row
/// and its record go when the server's copy is known, whoever brings it first: the answer, the live event or a
/// read. The user retries; the app does not by itself, but for a reply that was "sending" when the app ended:
/// that one goes once more, see `noteListed`.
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
    /// The same as the device keeps them, by `clientMsgId`.
    private(set) var records: [String: StoredMessage] = [:]
    public let changes: MessageChanges

    private let client: Client
    private let channelID: String
    private let rootID: String
    private let authorID: String
    private let drafts: DraftStore
    private let place: DraftPlace
    private weak var outbox: Outbox?
    private weak var feed: MessageFeed?
    /// Without a feed: whether replies still go out one after another, as the channel's messages do in another
    /// workspace. Not if the lists had lost the channel or had it archived.
    @ObservationIgnored private var sendsAlone = false
    /// One at a time: the replies keep the order they were written in.
    @ObservationIgnored private(set) var sender: Task<Void, Never>?
    /// From an earlier run, "sending" since: nothing goes before a list of this run names the channel, unless the
    /// reader presses Send or Retry.
    @ObservationIgnored private(set) var isWaiting = false
    /// By its workspace alone: it had been let go before.
    @ObservationIgnored private var isHeldByWorkspace = false
    /// Held so, and going now as a message does, whether a list names the channel or not: the server tells.
    @ObservationIgnored private var isLetGo = false
    /// From an earlier run, and the reader has sent nothing here since.
    @ObservationIgnored private(set) var restored: Set<String> = []
    /// A try had no clear answer: the server may have them.
    @ObservationIgnored private var maybeStored: Set<String> = []
    /// Numbers of the replies changed here: a deletion can be tried again when the row is not loaded.
    @ObservationIgnored private var positions: [String: Int64] = [:]
    @ObservationIgnored private var retired = false

    init(client: Client, channelID: String, rootID: String, authorID: String, outbox: Outbox, drafts: DraftStore) {
        self.client = client
        self.channelID = channelID
        self.rootID = rootID
        self.authorID = authorID
        self.outbox = outbox
        self.drafts = drafts
        place = DraftPlace(channelID: channelID, rootID: rootID)
        changes = MessageChanges(client: client, inThreadOf: channelID, authorID: authorID)
        changes.target = self
        changes.lost = outbox.lost
    }

    public var mentionCandidates: [MentionCandidate] { feed?.mentionCandidates(keeping: composerPicks) ?? [] }

    private var thread: ThreadStore? { feed?.threads[rootID] }

    // MARK: sending

    /// Sends the draft. It leaves the field, and the device, only once the reply is stored there, whose record
    /// names it: the app can end in between. [evenIfNotStored]: as in `MessageFeed.send`. Refused: nothing to send,
    /// too long, an edit is open, or no channel to send to.
    func send(evenIfNotStored: Bool = false) -> MessageFeed.SendOutcome {
        let body = prepareDraftForSend().trimmingCharacters(in: .whitespacesAndNewlines)
        guard canSend, changes.edit == nil, MessageFeed.fits(body), let outbox else { return .refused }
        let added = outbox.addReply(
            body, picks: mentionPicks, drafts: drafts.ids(at: place), to: rootID, in: channelID, evenIfNotStored: evenIfNotStored)
        guard let record = added else {
            drafts.renew(place)
            return .notStored
        }
        append(record)
        drafts.clear(place)
        outbox.noteWriting(in: channelID)
        rearm()
        startSending()
        return .queued(id: record.clientMsgId)
    }

    /// What Send would take now, for "Send anyway".
    public var reviewedDraft: MessageFeed.ReviewedDraft { .init(body: draftBody, files: []) }

    private func append(_ record: StoredMessage) {
        records[record.clientMsgId] = record
        unsent.append(
            FeedMessage(
                id: record.clientMsgId, clientMsgId: record.clientMsgId, seq: nil, authorId: authorID,
                body: record.body, createdAt: record.createdAt, delivery: record.failed ? .failed : .sending))
    }

    /// What an earlier run left, in the order written.
    func restore(_ stored: [StoredMessage]) {
        var isStopped = false
        for var record in stored {
            // The app ended while a failure was being stored: this one was not to overtake the failed one.
            if isStopped, !record.failed {
                record.failed = true
                try? outbox?.store(record)
            }
            isStopped = isStopped || (record.failed && record.refused != true)
            append(record)
            restored.insert(record.clientMsgId)
            maybeStored.insert(record.clientMsgId)
        }
        isWaiting = unsent.contains { $0.delivery == .sending }
    }

    /// False: the device could not take it. After a restart it is as it was before the change.
    @discardableResult
    func save(_ id: String) -> Bool {
        guard let record = records[id], let outbox else { return true }
        return (try? outbox.store(record)) != nil
    }

    /// Of the records that say nothing of it. False: the device could not take one, which still says nothing then.
    func note(workspace: String) -> Bool {
        var isStored = true
        for id in records.filter({ $0.value.workspace == nil }).keys {
            records[id]?.workspace = workspace
            guard !save(id) else { continue }
            records[id]?.workspace = nil
            isStored = false
        }
        return isStored
    }

    public func canRetry(_ id: String) -> Bool { records[id]?.isFinal != true }

    /// Sends a failed reply again, under its own `clientMsgId`. One that was refused, or not deleted, goes only when
    /// it is asked for.
    func retry(_ id: String) {
        guard canSend, canRetry(id), unsent.contains(where: { $0.id == id && $0.delivery == .failed }) else { return }
        records[id]?.refused = nil
        outbox?.noteWriting(in: channelID)
        outbox?.notePress(id)
        rearm()
        startSending()
    }

    /// Those that a failure of the sending stopped go with a Retry or a new reply, in their place: neither
    /// overtakes them, as in the channel.
    private func rearm() {
        for index in unsent.indices {
            let id = unsent[index].id
            guard records[id]?.refused != true else { continue }
            restored.remove(id)
            guard unsent[index].delivery == .failed else { continue }
            unsent[index].delivery = .sending
            records[id]?.failed = false
            // Of an ended sign-in: the reader sends it in this one.
            if let outbox { records[id]?.signIn = outbox.signIn }
            save(id)
        }
    }

    /// Drops a failed reply. One the server may have after all is looked for. False when the device could not
    /// remove it: it stays, and the user is told.
    @discardableResult
    public func discard(_ id: String) -> Bool {
        guard unsent.contains(where: { $0.id == id && $0.delivery == .failed }) else { return true }
        if let outbox, !outbox.discardReply(id) {
            // The user asked for it not to go: only its own Retry sends it now.
            records[id]?.refused = true
            outbox.oweSave(id, !save(id))
            return false
        }
        remove(id)
        if maybeStored.contains(id) { thread?.noteMissedEvents() }
        return true
    }

    /// After a failed `discard`: a restart may send it all the same, which the user is told.
    public func mayStillGo(_ id: String) -> Bool { outbox?.mayStillGo(id) == true }

    func remove(_ id: String) {
        unsent.removeAll { $0.id == id }
        records[id] = nil
    }

    /// The device has let go of [id] already, or the server has it.
    private func settle(_ id: String, in outbox: Outbox?) {
        remove(id)
        outbox?.replyStored(id, in: channelID)
    }

    /// The answer came to the sign-in before this one.
    func noteStoredLate(_ id: String) {
        guard records[id] != nil else { return }
        settle(id, in: outbox)
        thread?.noteMissedEvents()
    }

    /// A list of this run names the channel. What an earlier run left "sending" goes out now, but not into an
    /// archive, nor while the channel is closed: `MessageFeed.reopen` tries again.
    func noteListed(isArchived: Bool) {
        if feed == nil { sendsAlone = !isArchived }
        // What was let go stops at an archive too.
        if isArchived { isLetGo = false }
        guard isWaiting else { return }
        if isArchived { return failAll() }
        if takesReplies { startSending() }
    }

    /// The workspace is open again. Only for what was held by that: a channel opened from a notification may never be in a
    /// list, and its feed may open by nothing else.
    func noteWorkspaceBack() {
        guard isHeldByWorkspace else { return }
        isLetGo = true
        startSending()
    }

    /// The lists have just lost the channel.
    func noteUnlisted() { sendsAlone = false }

    private func startSending() {
        (isWaiting, isHeldByWorkspace) = (false, false)
        guard sender == nil else { return }
        // The outbox too: the answer can come when the sign-in is over.
        sender = Task { [outbox] in await sendAll(in: outbox) }
    }

    private static func takesReplies(_ feed: MessageFeed) -> Bool {
        feed.canSend && !feed.isClosed && !feed.isArchived()
    }

    private var takesReplies: Bool { feed.map(Self.takesReplies) ?? sendsAlone }

    private func sendAll(in outbox: Outbox?) async {
        // The reply whose own 429 has been waited out: a second one in a row stops the thread.
        var limited: String?
        while let reply = unsent.first(where: { $0.delivery == .sending }) {
            // As in the outbox. `noteListed` or `noteWorkspaceBack` goes on.
            guard outbox?.isHeld(channelID) != true else {
                (isWaiting, isHeldByWorkspace) = (true, true)
                break
            }
            // The channel was lost, closed or archived after the press.
            guard takesReplies || isLetGo else {
                failAll()
                break
            }
            switch await outbox?.waitForLimit(in: channelID) ?? .free {
            case .free: break
            // Anything may have happened meanwhile.
            case .waited: continue
            case .tooLong:
                failAll()
                continue
            }
            let askedAt = SavedOrder.next()
            outbox?.noteAsked(reply.id)
            do {
                let request = { @Sendable [client, channelID, rootID] in
                    try await client.threadsCreate(
                        path: .init(channelId: channelID, messageId: rootID),
                        body: .json(.init(body: reply.body, clientMsgId: reply.id))
                    ).created.body.json
                }
                let answer = if let outbox { try await outbox.sending(to: channelID, request) } else { try await request() }
                settle(reply.id, in: outbox)
                // In the feed of now, which may not be the one it was sent from.
                if !retired { feed?.showOwn(ThreadReply(answer), rootID: rootID) }
            } catch where error.isHeldBack {
                outbox?.noteFailed(reply.id, error)
                continue
            } catch {
                outbox?.noteFailed(reply.id, error)
                if outbox?.noteReplyFailure(error, in: channelID) == true, limited != reply.id {
                    limited = reply.id
                } else {
                    fail(reply.id, error, askedAt: askedAt)
                }
            }
        }
        (sender, isLetGo) = (nil, false)
    }

    /// The whole channel closes with a refusal of it, whether it has a feed now or not. Any other is about the thread.
    private func noteRefusal(_ error: any Error, askedAt: Int, ofReply: Bool) {
        if MessageFeed.closesChannel(error) {
            noteRefusal(error, askedAt: askedAt)
        } else if !retired {
            thread?.noteRefusedWrite(error, ofReply: ofReply)
        }
    }

    private func fail(_ id: String, _ error: any Error, askedAt: Int) {
        let status = error.apiError?.status
        let isRefusal = status.map(Outbox.refusals.contains) ?? false
        noteRefusal(error, askedAt: askedAt, ofReply: false)
        // Confirmed meanwhile, by the live event or a read: the answer says nothing about the others.
        guard let index = unsent.firstIndex(where: { $0.id == id }) else { return }
        if status.map({ $0 >= 500 }) ?? true { maybeStored.insert(id) }
        // Those behind it must not overtake it.
        guard isRefusal else { return failAll() }
        unsent[index].delivery = .failed
        records[id]?.failed = true
        records[id]?.refused = true
        // `message.client_msg_id_reused`, `thread.nested_reply`.
        if status == 409 { records[id]?.isFinal = true }
        save(id)
    }

    /// Not stored, one is sent once more after a restart.
    private func failAll() {
        (isWaiting, isHeldByWorkspace) = (false, false)
        for index in unsent.indices where unsent[index].delivery == .sending {
            unsent[index].delivery = .failed
            records[unsent[index].id]?.failed = true
            save(unsent[index].id)
        }
    }

    /// The server's copy of a reply, live or from a read. True: it was one of the unsent, whose row goes.
    @discardableResult
    func noteStored(_ message: FeedMessage) -> Bool {
        changes.noteConfirmed(message)
        if changes.isOwn(message) {
            outbox?.lost.hear([message])
            outbox?.lost.hear([message.clientMsgId])
        }
        guard changes.isOwn(message), unsent.contains(where: { $0.id == message.clientMsgId }) else { return false }
        settle(message.clientMsgId, in: outbox)
        return true
    }

    /// As `MessageChanges.unsaved`.
    func unsavedEdit(signIn: String) -> LostWork? { changes.unsaved(in: channelID, rootID: rootID, signIn: signIn) }

    /// The channel is open, for the first time or again after another workspace.
    func attach(to feed: MessageFeed) {
        self.feed = feed
        changes.join(feed.changes)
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
        (unsent, records) = ([], [:])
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
        let askedAt = SavedOrder.next()
        do { return try await request() } catch {
            noteRefusal(error, askedAt: askedAt, ofReply: true)
            throw error
        }
    }

    func noteRefusal(_ error: any Error, askedAt moment: Int) { outbox?.noteRefusal(error, askedAt: moment, in: channelID) }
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
