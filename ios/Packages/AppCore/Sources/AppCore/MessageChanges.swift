import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// The user's own change of a stored message, from the tap until the server's answer (UL-507).
enum OwnChange: Equatable, Sendable {
    /// [markdown] is [body] parsed once. The server takes the edit only of [baseVersion].
    case edit(body: String, markdown: MessageMarkdown, baseVersion: Int)
    case delete(at: Date, byModerator: Bool)
}

/// The open editor of one message. It lives beside the channel's draft and never touches it.
public struct MessageEdit: Equatable, Sendable {
    public enum Problem: Equatable, Sendable {
        /// Edited elsewhere since the editor opened. `latest` is that newer copy, once it is known.
        case conflict
        case forbidden
        case notFound
        /// No network, or the server could not take it now: Save tries again.
        case failed
    }

    /// Tells this editor from an earlier or a later one, of the same message too.
    public let token: Int
    public let messageID: String
    let seq: Int64
    /// The stored body and version the user is changing. They move only when the user has seen a
    /// newer copy and chose to save over it: a save of the live version would overwrite unseen text.
    var original: String
    var baseVersion: Int
    /// What the field shows, mentions as `@label`.
    public internal(set) var text: String
    var picks: [MentionPick]
    public internal(set) var saving = false
    public internal(set) var problem: Problem?
    /// The copy to review in a conflict.
    public internal(set) var latest: FeedMessage?
    public internal(set) var readingLatest = false
    /// The newer copy could not be read: it can be asked for again.
    public internal(set) var latestFailed = false

    /// The body the server would get.
    public var body: String {
        encodeMentions(text, picks: keepPresentPicks(text, picks: picks))
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

/// Edits and deletions of a channel's stored messages (UL-507), owned by its `MessageFeed`.
///
/// A change is an overlay: `MessageFeed.messages` holds only copies the server confirmed, so a
/// refused change leaves nothing to take back, and the feed's version rule stays true whatever page
/// or live event comes meanwhile.
@MainActor
@Observable
public final class MessageChanges {
    /// Something to tell the user that has no editor to show it in.
    public enum Notice: Equatable, Sendable {
        /// The edited message was deleted elsewhere: the editor closed.
        case deletedWhileEditing
        case deleteForbidden
        /// Nothing is queued for later; the user can try again.
        case deleteFailed(FeedMessage)
    }

    public enum SaveOutcome: Equatable, Sendable {
        case saved
        /// The same text: nothing was sent.
        case unchanged
        /// Nothing to save now: no text, too long, a conflict to review, a save already out.
        case refused
        /// The editor says why.
        case failed
        /// A newer copy than the reviewed one has come: nothing was sent, the conflict shows it.
        case outdated
        /// The editor, or the sign-in, had ended before the answer.
        case superseded
    }

    /// What a message's menu offers.
    public struct Actions: Equatable, Sendable {
        public let edit: Bool
        public let delete: Bool
    }

    public private(set) var edit: MessageEdit?
    public var notice: Notice?
    /// The user may delete other people's messages here. False until the server has said so, and the
    /// server still decides about each one.
    public private(set) var canModerate = false
    /// Changes without an answer, by message id.
    private(set) var pending: [String: OwnChange] = [:]

    /// Saves whose result never came, by message id, with the version they were made on: the server
    /// may hold their text. A newer version settles it.
    @ObservationIgnored private var unsettled: [String: Int] = [:]

    @ObservationIgnored weak var feed: MessageFeed?
    private let client: Client
    private let workspaceSlug: String
    private let channelID: String
    private let authorID: String
    private let isConversation: Bool
    private let onChanged: @MainActor (FeedMessage) -> Void
    private var retired = false
    private var editors = 0
    @ObservationIgnored private(set) var moderationRead: Task<Void, Never>?
    private var moderationWanted = false
    /// Bumped by a refusal: an answer asked for before it no longer counts.
    private var refusals = 0

    init(
        client: Client, workspaceSlug: String, channelID: String, authorID: String, isConversation: Bool,
        onChanged: @escaping @MainActor (FeedMessage) -> Void
    ) {
        self.client = client
        self.workspaceSlug = workspaceSlug
        self.channelID = channelID
        self.authorID = authorID
        self.isConversation = isConversation
        self.onChanged = onChanged
    }

    /// The feed is over (sign-out, another workspace, the channel removed): late answers change nothing.
    func retire() {
        retired = true
        edit = nil
        notice = nil
        canModerate = false
        pending = [:]
        unsettled = [:]
        moderationRead?.cancel()
    }

    // MARK: what the feed shows

    /// [message] with the user's own change over it.
    func shown(_ message: FeedMessage) -> FeedMessage {
        guard let change = pending[message.id], message.deletedAt == nil else { return message }
        switch change {
        case .edit(let body, let markdown, let baseVersion):
            // Past the version it was made on, the newer copy shows: the server refuses the edit, or
            // this is the edit itself, come live before its answer.
            guard message.version <= baseVersion else { return message }
            return message.changing(body: body, markdown: markdown)
        case .delete(let date, let byModerator):
            return message.deleted(at: date, byModerator: byModerator)
        }
    }

    /// What the menu of [message] (as shown) offers; [blocked]: the composer is closed.
    public func actions(for message: FeedMessage, blocked: Bool) -> Actions {
        Self.actions(
            for: message, own: isOwn(message), canModerate: canModerate, blocked: blocked,
            editing: edit?.messageID, changing: pending[message.id] != nil)
    }

    nonisolated static func actions(
        for message: FeedMessage, own: Bool, canModerate: Bool, blocked: Bool, editing: String?, changing: Bool
    ) -> Actions {
        guard message.delivery == .sent, message.seq != nil, message.deletedAt == nil, !blocked, !changing else {
            return Actions(edit: false, delete: false)
        }
        return Actions(edit: own && editing == nil, delete: (own || canModerate) && editing != message.id)
    }

    public func isOwn(_ message: FeedMessage) -> Bool {
        message.authorId.caseInsensitiveCompare(authorID) == .orderedSame
    }

    // MARK: the editor

    /// Opens the editor on the confirmed copy of the message, and freezes its version.
    public func beginEdit(_ messageID: String) {
        guard !retired, edit == nil, pending[messageID] == nil, let feed, feed.canSend,
            let message = feed.messages.first(where: { $0.id == messageID }), let seq = message.seq,
            isOwn(message), message.deletedAt == nil
        else { return }
        editors += 1
        let (text, picks) = decodeMentions(message.body, candidates: feed.knownPeople)
        edit = MessageEdit(
            token: editors, messageID: messageID, seq: seq, original: message.body, baseVersion: message.version,
            text: text, picks: picks)
    }

    /// Not while a save is out: it can no longer be taken back.
    public func cancelEdit() {
        guard edit?.saving != true else { return }
        edit = nil
    }

    func setText(_ text: String, token: Int) {
        guard edit?.token == token, edit?.text != text else { return }
        edit?.text = text
    }

    func setPicks(_ picks: [MentionPick]) {
        guard edit?.picks != picks else { return }
        edit?.picks = picks
    }

    /// Saves the text over the version the editor opened on; with [reviewed], over that version of
    /// the newer copy. Both come from the screen as it was at the press: [token] names its editor, and
    /// a copy that came after it was never seen, so it is shown first. The editor stays open until the
    /// server has the text.
    @discardableResult
    public func save(token: Int, over reviewed: Int? = nil) async -> SaveOutcome {
        guard !retired, let feed, feed.canSend, var current = edit, current.token == token, !current.saving,
            pending[current.messageID] == nil
        else { return .refused }
        if let reviewed {
            guard let latest = current.latest else { return .refused }
            guard latest.version == reviewed else { return .outdated }
            current.original = latest.body
            current.baseVersion = latest.version
        } else if current.problem == .conflict {
            return .refused
        }
        let body = current.body
        guard MessageFeed.fits(body) else { return .refused }
        // The old text typed back is a change when an earlier save may have been stored.
        let settled = unsettled[current.messageID].map { $0 < current.baseVersion } ?? true
        if settled, body == current.original.trimmingCharacters(in: .whitespacesAndNewlines) {
            edit = nil
            return .unchanged
        }
        current.problem = nil
        current.latest = nil
        current.latestFailed = false
        current.saving = true
        edit = current
        let id = current.messageID
        let base = current.baseVersion
        pending[id] = .edit(body: body, markdown: MessageMarkdown(body), baseVersion: base)
        do {
            let answer = try await client.messagesUpdate(
                path: .init(channelId: channelID, messageId: id), body: .json(.init(body: body, version: base))
            ).ok.body.json
            guard !retired else { return .superseded }
            pending[id] = nil
            if let message = FeedMessage(answer) { apply(message) }
            return finishSave(current.token, body: body, version: answer.version)
        } catch {
            guard !retired else { return .superseded }
            return await saveRefused(error, current, body: body)
        }
    }

    private func saveRefused(_ error: any Error, _ sent: MessageEdit, body: String) async -> SaveOutcome {
        let status = error.apiError?.status
        // No answer, one that cannot be read, or a server error: the edit may be stored all the same.
        if status.map({ $0 >= 500 }) ?? true { unsettled[sent.messageID] = sent.baseVersion }
        var stored: FeedMessage?
        if status == 404 {
            stored = try? await feed?.storedCopy(id: sent.messageID, seq: sent.seq)
            guard !retired else { return .superseded }
        }
        pending[sent.messageID] = nil
        // Deleted: this ends the editor.
        if let stored { apply(stored) }
        // The answer got lost, but the edit itself has come, live or with a page.
        if let copy = confirmed(sent.messageID), copy.version > sent.baseVersion, copy.deletedAt == nil, copy.body == body {
            apply(copy)
            return finishSave(sent.token, body: body, version: copy.version)
        }
        guard edit?.token == sent.token else { return .superseded }
        edit?.saving = false
        switch status {
        case 409:
            edit?.problem = .conflict
            if let copy = confirmed(sent.messageID), copy.version > sent.baseVersion { edit?.latest = copy }
            return await readLatest(sent.token, sentBody: body)
        case 403: edit?.problem = .forbidden
        case 404: edit?.problem = .notFound
        default: edit?.problem = .failed
        }
        return .failed
    }

    private func finishSave(_ token: Int, body: String, version: Int) -> SaveOutcome {
        guard let current = edit, current.token == token else { return .saved }
        if current.body == body {
            edit = nil
        } else {
            // Typed on while it was out: the rest is a further edit of what was just saved.
            edit?.saving = false
            edit?.problem = nil
            edit?.latest = nil
            edit?.latestFailed = false
            edit?.original = body
            edit?.baseVersion = version
        }
        return .saved
    }

    /// Asks again for the newer copy of a conflict.
    public func retryLatest() async {
        guard let edit, edit.problem == .conflict, !edit.readingLatest else { return }
        _ = await readLatest(edit.token, sentBody: nil)
    }

    /// The 409 does not carry the current copy. [sentBody]: the text just refused, which is already
    /// stored when an earlier answer was lost.
    private func readLatest(_ token: Int, sentBody: String?) async -> SaveOutcome {
        guard let current = edit, current.token == token else { return .superseded }
        edit?.readingLatest = true
        edit?.latestFailed = false
        let copy = try? await feed?.storedCopy(id: current.messageID, seq: current.seq)
        guard !retired else { return .superseded }
        // The feed keeps the newer copy, and tells `noteConfirmed`.
        if let copy { apply(copy) }
        guard edit?.token == token else { return .superseded }
        edit?.readingLatest = false
        if let copy { noteConfirmed(copy) }
        if let sentBody, let latest = edit?.latest, latest.body == sentBody {
            apply(latest)
            return finishSave(token, body: sentBody, version: latest.version)
        }
        // Read first: reading `edit` inside its own assignment is an exclusivity violation.
        let unknown = edit?.latest == nil
        edit?.latestFailed = unknown
        return .failed
    }

    /// The server's copy of a message as the feed now has it, from a page, a live event or an answer.
    func noteConfirmed(_ copy: FeedMessage) {
        guard let current = edit, current.messageID == copy.id else { return }
        if copy.deletedAt != nil {
            edit = nil
            notice = .deletedWhileEditing
        } else if current.problem == .conflict, copy.version > current.baseVersion,
            copy.version > current.latest?.version ?? 0
        {
            edit?.latest = copy
            edit?.latestFailed = false
        }
    }

    private func confirmed(_ messageID: String) -> FeedMessage? {
        feed?.messages.first { $0.id == messageID }
    }

    // MARK: deletion

    /// Deletes the message for everyone. True once it is deleted; otherwise it shows again and
    /// `notice` says why.
    @discardableResult
    public func delete(_ message: FeedMessage) async -> Bool {
        let known = confirmed(message.id) ?? message
        guard !retired, let feed, feed.canSend, let seq = known.seq, known.deletedAt == nil,
            pending[known.id] == nil, edit?.messageID != known.id
        else { return false }
        let own = isOwn(known)
        pending[known.id] = .delete(at: Date(), byModerator: !own)
        do {
            let answer = try await client.messagesDelete(
                path: .init(channelId: channelID, messageId: known.id)
            ).ok.body.json
            guard !retired else { return false }
            pending[known.id] = nil
            if let message = FeedMessage(answer) { apply(message) }
            return true
        } catch {
            guard !retired else { return false }
            let status = error.apiError?.status
            // Already gone, or no longer the user's to see: the stored copy says which.
            var stored: FeedMessage?
            if status == 404 { stored = try? await feed.storedCopy(id: known.id, seq: seq) }
            guard !retired else { return false }
            pending[known.id] = nil
            if let stored { apply(stored) }
            // Deleted by then, whoever told the feed: a page tells only the feed.
            if let gone = [confirmed(known.id), stored].compactMap({ $0 }).first(where: { $0.deletedAt != nil }) {
                apply(gone)
                return true
            }
            if status == 403 {
                notice = .deleteForbidden
                if !own {
                    canModerate = false
                    refusals += 1
                    refreshModeration()
                }
            } else {
                notice = .deleteFailed(known)
            }
            return false
        }
    }

    /// A copy the server gave goes where the live event goes: that one may not come, or come later,
    /// and is then the same version again. An older copy than the known one changes nothing.
    private func apply(_ message: FeedMessage) {
        feed?.replace(message)
        if message.deletedAt != nil {
            feed?.pins.applyMessageDeleted(messageID: message.id)
        } else {
            feed?.pins.applyMessageUpdated(message)
        }
        onChanged(message)
    }

    // MARK: moderation

    /// Reads again whether the user moderates here. One request at a time; a failure keeps what is
    /// known, and the next visit or list load asks again.
    func refreshModeration() {
        guard !retired else { return }
        moderationWanted = true
        guard moderationRead == nil else { return }
        moderationRead = Task {
            while moderationWanted, !retired {
                moderationWanted = false
                await readModeration()
            }
            moderationRead = nil
        }
    }

    private func readModeration() async {
        let refusalsAtRequest = refusals
        var moderates: Bool?
        do {
            moderates = try await isConversation ? isWorkspaceAdmin() : managesChannel()
        } catch {
            if error.apiError?.status == 404 { moderates = false }
        }
        guard !retired, refusalsAtRequest == refusals, let moderates, moderates != canModerate else { return }
        canModerate = moderates
    }

    private func managesChannel() async throws -> Bool {
        let channel = try await client.channelGetById(
            path: .init(slug: workspaceSlug, channelId: channelID)
        ).ok.body.json
        // Opened before the lists said what it is.
        if ["DM", "GROUP"].contains(channel._type) { return try await isWorkspaceAdmin() }
        return channel.canManageChannel
    }

    /// Direct messages and groups have no admins of their own. An unknown role is a "no".
    private func isWorkspaceAdmin() async throws -> Bool {
        let workspace = try await client.workspaceGetBySlug(path: .init(slug: workspaceSlug)).ok.body.json
        return ["OWNER", "ADMIN"].contains(workspace.role)
    }
}

// MARK: the answers

/// The message fields both answers share: the generator makes a type for each operation.
private protocol RESTChangedMessage {
    associatedtype Attachment: RESTChangedAttachment
    var id: String { get }
    var clientMsgId: String { get }
    var seq: String { get }
    var authorId: String { get }
    var body: String { get }
    var createdAt: Date { get }
    var editedAt: Date? { get }
    var deletedAt: Date? { get }
    var deletedByModerator: Bool { get }
    var version: Int { get }
    var attachments: [Attachment]? { get }
}

private protocol RESTChangedAttachment {
    var fileId: String { get }
    var name: String { get }
    var mime: String { get }
    var size: Int { get }
    var status: String { get }
    var width: Int? { get }
    var height: Int? { get }
}

extension Operations.MessagesUpdate.Output.Ok.Body.JsonPayload: RESTChangedMessage {}
extension Operations.MessagesUpdate.Output.Ok.Body.JsonPayload.AttachmentsPayloadPayload: RESTChangedAttachment {}
extension Operations.MessagesDelete.Output.Ok.Body.JsonPayload: RESTChangedMessage {}
extension Operations.MessagesDelete.Output.Ok.Body.JsonPayload.AttachmentsPayloadPayload: RESTChangedAttachment {}

extension FeedMessage {
    fileprivate init?<Payload: RESTChangedMessage>(_ payload: Payload) {
        guard let seq = Int64(payload.seq) else { return nil }
        self.init(
            id: payload.id, clientMsgId: payload.clientMsgId.lowercased(), seq: seq, authorId: payload.authorId,
            body: payload.body, createdAt: payload.createdAt, editedAt: payload.editedAt,
            deletedAt: payload.deletedAt, deletedByModerator: payload.deletedByModerator, version: payload.version,
            attachments: (payload.attachments ?? []).map {
                FeedAttachment(
                    fileId: $0.fileId, name: $0.name, mime: $0.mime, size: $0.size,
                    status: FeedAttachmentStatus(rawValue: $0.status), width: $0.width, height: $0.height)
            })
    }
}
