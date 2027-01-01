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
    /// What Save was last pressed on. Nil once the server has it.
    var pressed: Press?

    struct Press: Equatable, Sendable {
        var key = UUID().uuidString
        /// As it was typed: the field may have more since.
        let text: String
        let body: String
        let version: Int
        let at = SavedOrder.next()
        /// It is out, or had no clear answer: the server may have it.
        var mayBeSaved = true

        func saved(_ messageID: String) -> LostText.Edit {
            LostText.Edit(messageId: messageID, body: body, version: version)
        }
    }

    /// The body the server would get.
    public var body: String {
        encodeMentions(text, picks: keepPresentPicks(text, picks: picks))
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

/// Whose messages are changed: a channel's (`MessageFeed`) or a thread's replies (`ThreadComposer`).
@MainActor
protocol ChangeTarget: AnyObject {
    var canSend: Bool { get }
    var knownPeople: [MentionCandidate] { get }
    /// The server's copy as it is shown.
    func confirmed(_ messageID: String) -> FeedMessage?
    /// Where `storedCopy` finds it; nil: not stored.
    func position(of message: FeedMessage) -> Int64?
    func storedCopy(id: String, seq: Int64) async throws -> FeedMessage?
    func update(_ messageID: String, body: String, version: Int) async throws -> (copy: FeedMessage?, version: Int)
    func delete(_ messageID: String) async throws -> FeedMessage?
    /// A copy the server gave goes where the live event goes: that one may not come, or come later,
    /// and is then the same version again. An older copy than the known one changes nothing.
    func take(_ message: FeedMessage)
    /// The server's refusal of a request about the channel, asked for at [moment].
    func noteRefusal(_ error: any Error, askedAt moment: Int)
}

/// Edits and deletions of stored messages (UL-507), owned by the `MessageFeed`, or of the replies of one
/// thread (UL-988), owned by its `ThreadComposer`.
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
    public var canModerate: Bool { channel?.canModerate ?? moderates }
    private var moderates = false
    /// In a thread: the channel's changes, which know the right. They end with each feed.
    private(set) weak var channel: MessageChanges?
    /// Changes without an answer, by message id.
    private(set) var pending: [String: OwnChange] = [:]

    /// Saves whose result never came, by message id, with the version they were made on: the server
    /// may hold their text. A newer version settles it.
    @ObservationIgnored private var unsettled: [String: Int] = [:]

    /// The server's copies heard while a change of theirs is out. A thread may be closed by then, and would not
    /// have them (UL-988).
    @ObservationIgnored private(set) var heard: [String: FeedMessage] = [:]

    @ObservationIgnored weak var target: (any ChangeTarget)?
    /// Hears what became of a save whose channel was lost meanwhile.
    @ObservationIgnored var lost: LostTexts?
    /// The texts of each message that the server may have from a save without a clear answer, until one has succeeded.
    @ObservationIgnored private var unclear: [String: Set<String>] = [:]
    /// The server refused the workspace to a read asked for at this moment.
    @ObservationIgnored var onWorkspaceRefused: @MainActor (Int) -> Void = { _ in }
    private let client: Client
    private var workspaceSlug: String
    private let channelID: String
    private let authorID: String
    private var isConversation: Bool
    private var retired = false
    private var editors = 0
    @ObservationIgnored private(set) var moderationRead: Task<Void, Never>?
    private var moderationWanted = false
    /// Bumped by a refusal: an answer asked for before it no longer counts.
    private var refusals = 0
    private var tries = RefusedTries()
    /// When the channel was last refused, whoever had asked.
    @ObservationIgnored private var refusedAt = 0

    init(
        client: Client, workspaceSlug: String, channelID: String, authorID: String, isConversation: Bool
    ) {
        self.client = client
        self.workspaceSlug = workspaceSlug
        self.channelID = channelID
        self.authorID = authorID
        self.isConversation = isConversation
    }

    /// For the replies of a thread, whose channel may not be open yet: see `join`.
    init(client: Client, inThreadOf channelID: String, authorID: String) {
        self.client = client
        workspaceSlug = ""
        self.channelID = channelID
        self.authorID = authorID
        isConversation = false
    }

    /// The channel of the thread is open.
    func join(_ channel: MessageChanges) {
        (workspaceSlug, isConversation, self.channel) = (channel.workspaceSlug, channel.isConversation, channel)
    }

    /// The feed is over (sign-out, another workspace, the channel removed): late answers change nothing.
    func retire() {
        retired = true
        edit = nil
        notice = nil
        moderates = false
        pending = [:]
        unsettled = [:]
        moderationRead?.cancel()
    }

    // MARK: what the feed shows

    /// [message] with the user's own change over it.
    public func shown(_ message: FeedMessage) -> FeedMessage {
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
        guard message.delivery == .sent, message.deletedAt == nil, !blocked, !changing else {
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
        guard !retired, edit == nil, pending[messageID] == nil, let target, target.canSend,
            let message = target.confirmed(messageID), let seq = target.position(of: message),
            isOwn(message), message.deletedAt == nil
        else { return }
        editors += 1
        let (text, picks) = decodeMentions(message.body, candidates: target.knownPeople)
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
        guard !retired, let target, target.canSend, var current = edit, current.token == token, !current.saving,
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
        let id = current.messageID
        let base = current.baseVersion
        let wasUnclear = unclear[id]?.contains(body) == true
        let press = MessageEdit.Press(text: current.text, body: body, version: base)
        current.pressed = press
        edit = current
        pending[id] = .edit(body: body, markdown: MessageMarkdown(body), baseVersion: base)
        // Not that of a deletion begun since the edit was given up.
        defer { if pending[id] == nil { heard[id] = nil } }
        do {
            let answer = try await target.update(id, body: body, version: base)
            lost?.hear([press.key])
            unclear[id] = nil
            guard !retired else { return .superseded }
            pending[id] = nil
            if let message = answer.copy { target.take(message) }
            return finishSave(current.token, body: body, version: answer.version)
        } catch {
            if error.mayHaveWorked {
                unclear[id, default: []].insert(body)
            } else if !wasUnclear {
                lost?.refuse(press.key)
                if edit?.pressed?.key == press.key { edit?.pressed?.mayBeSaved = false }
            }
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
            stored = try? await target?.storedCopy(id: sent.messageID, seq: sent.seq)
            guard !retired else { return .superseded }
        }
        pending[sent.messageID] = nil
        // Deleted: this ends the editor.
        if let stored { target?.take(stored) }
        // The answer got lost, but the edit itself has come, live or with a page.
        if let copy = confirmed(sent.messageID), copy.version > sent.baseVersion, copy.deletedAt == nil, copy.body == body {
            target?.take(copy)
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
            edit?.pressed = nil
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
        let copy = try? await target?.storedCopy(id: current.messageID, seq: current.seq)
        guard !retired else { return .superseded }
        // The feed keeps the newer copy, and tells `noteConfirmed`.
        if let copy { target?.take(copy) }
        guard edit?.token == token else { return .superseded }
        edit?.readingLatest = false
        if let copy { noteConfirmed(copy) }
        if let sentBody, let latest = edit?.latest, latest.body == sentBody {
            target?.take(latest)
            return finishSave(token, body: sentBody, version: latest.version)
        }
        // Read first: reading `edit` inside its own assignment is an exclusivity violation.
        let unknown = edit?.latest == nil
        edit?.latestFailed = unknown
        return .failed
    }

    /// The server's copy of a message as the feed now has it, from a page, a live event or an answer.
    func noteConfirmed(_ copy: FeedMessage) {
        if pending[copy.id] != nil { heard[copy.id] = copy.replacing(heard[copy.id]) }
        guard let current = edit, current.messageID == copy.id else { return }
        // The server has what Save was pressed on: it is not lost with the channel.
        if let press = current.pressed, !current.saving, press.saved(copy.id).isIn(copy) { edit?.pressed = nil }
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

    /// The open edit, if Save was pressed on it and the server is not known to have that text. What was typed since, or without
    /// a press, is not told, as on Android.
    func unsaved(in channelID: String, rootID: String? = nil, signIn: String) -> LostWork? {
        guard let edit, let press = edit.pressed else { return nil }
        let saved = press.saved(edit.messageID)
        if let copy = confirmed(edit.messageID), saved.isIn(copy) { return nil }
        return LostWork(
            text: LostText(
                key: press.key, channelId: channelID, rootId: rootID, signIn: signIn, text: press.text, edit: saved,
                mayBeSent: press.mayBeSaved),
            writtenAt: press.at)
    }

    private func confirmed(_ messageID: String) -> FeedMessage? {
        let shown = target?.confirmed(messageID)
        return heard[messageID]?.replacing(shown) ?? shown
    }

    // MARK: deletion

    /// Deletes the message for everyone. True once it is deleted; otherwise it shows again and
    /// `notice` says why.
    @discardableResult
    public func delete(_ message: FeedMessage) async -> Bool {
        let known = confirmed(message.id) ?? message
        guard !retired, let target, target.canSend, let seq = target.position(of: known), known.deletedAt == nil,
            pending[known.id] == nil, edit?.messageID != known.id
        else { return false }
        let own = isOwn(known)
        pending[known.id] = .delete(at: Date(), byModerator: !own)
        defer { heard[known.id] = nil }
        do {
            let answer = try await target.delete(known.id)
            guard !retired else { return false }
            pending[known.id] = nil
            if let answer { target.take(answer) }
            return true
        } catch {
            guard !retired else { return false }
            let status = error.apiError?.status
            // Already gone, or no longer the user's to see: the stored copy says which.
            var stored: FeedMessage?
            if status == 404 { stored = try? await target.storedCopy(id: known.id, seq: seq) }
            guard !retired else { return false }
            pending[known.id] = nil
            if let stored { target.take(stored) }
            // Deleted by then, whoever told the feed: a page tells only the feed.
            if let gone = [confirmed(known.id), stored].compactMap({ $0 }).first(where: { $0.deletedAt != nil }) {
                target.take(gone)
                return true
            }
            if status == 403 {
                notice = .deleteForbidden
                if !own { (channel ?? self).loseModeration() }
            } else {
                notice = .deleteFailed(known)
            }
            return false
        }
    }

    // MARK: moderation

    /// The server refused what only a moderator may do.
    private func loseModeration() {
        moderates = false
        refusals += 1
        refreshModeration()
    }

    /// Reads again whether the user moderates here. One request at a time; a failure keeps what is
    /// known, and the next visit or list load asks again.
    func refreshModeration() {
        guard !retired, !tries.isUsedUp else { return }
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

    func noteChannelGranted() { tries.noteLetIn() }

    func noteChannelRefused() { refusedAt = SavedOrder.next() }

    func renewTries() { tries = RefusedTries() }

    private func readModeration() async {
        let (refusalsAtRequest, askedAt) = (refusals, SavedOrder.next())
        var answer: Bool?
        do {
            answer = try await isConversation ? isWorkspaceAdmin() : managesChannel()
        } catch {
            if error.apiError?.status == 404 { answer = false }
        }
        // The feed asks anew when it opens after a refusal.
        guard !retired, refusalsAtRequest == refusals, askedAt > refusedAt, let answer, answer != moderates else { return }
        moderates = answer
    }

    private func managesChannel() async throws -> Bool {
        let (askedAt, target) = (SavedOrder.next(), target)
        let channel: Operations.ChannelGetById.Output.Ok.Body.JsonPayload
        do {
            channel = try await client.channelGetById(path: .init(slug: workspaceSlug, channelId: channelID)).ok.body.json
        } catch {
            if MessageFeed.closesChannel(error) {
                tries.noteRefused()
                // Asked for meanwhile, it would go to a closed channel. The return asks, if there are tries left.
                moderationWanted = false
            }
            target?.noteRefusal(error, askedAt: askedAt)
            throw error
        }
        // From before the last refusal it proves nothing.
        if askedAt > refusedAt { renewTries() }
        // Opened before the lists said what it is.
        if ["DM", "GROUP"].contains(channel._type) { return try await isWorkspaceAdmin() }
        return channel.canManageChannel
    }

    /// Direct messages and groups have no admins of their own. An unknown role is a "no".
    private func isWorkspaceAdmin() async throws -> Bool {
        let askedAt = SavedOrder.next()
        do {
            let workspace = try await client.workspaceGetBySlug(path: .init(slug: workspaceSlug)).ok.body.json
            return ["OWNER", "ADMIN"].contains(workspace.role)
        } catch {
            if ChannelDirectory.isRefusal(error) { onWorkspaceRefused(askedAt) }
            throw error
        }
    }
}

// MARK: the answers

/// The message fields these answers and a thread's root (`ThreadStore`) share: the generator makes a type for each operation.
protocol RESTMessage {
    associatedtype Attachment: RESTMessageAttachment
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
    associatedtype Forwarded: RESTForwarded
    var forwarded: Forwarded? { get }
}

protocol RESTMessageAttachment {
    var fileId: String { get }
    var name: String { get }
    var mime: String { get }
    var size: Int { get }
    var status: String { get }
    var width: Int? { get }
    var height: Int? { get }
}

extension Operations.MessagesUpdate.Output.Ok.Body.JsonPayload: RESTMessage {}
extension Operations.MessagesUpdate.Output.Ok.Body.JsonPayload.AttachmentsPayloadPayload: RESTMessageAttachment {}
extension Operations.MessagesDelete.Output.Ok.Body.JsonPayload: RESTMessage {}
extension Operations.MessagesDelete.Output.Ok.Body.JsonPayload.AttachmentsPayloadPayload: RESTMessageAttachment {}

extension FeedMessage {
    init?<Payload: RESTMessage>(_ payload: Payload) {
        guard let seq = Int64(payload.seq) else { return nil }
        self.init(
            id: payload.id, clientMsgId: payload.clientMsgId.lowercased(), seq: seq, authorId: payload.authorId,
            body: payload.body, createdAt: payload.createdAt, editedAt: payload.editedAt,
            deletedAt: payload.deletedAt, deletedByModerator: payload.deletedByModerator, version: payload.version,
            attachments: (payload.attachments ?? []).map {
                FeedAttachment(
                    fileId: $0.fileId, name: $0.name, mime: $0.mime, size: $0.size,
                    status: FeedAttachmentStatus(rawValue: $0.status), width: $0.width, height: $0.height)
            }, forwarded: ForwardedOriginal(payload.forwarded))
    }
}
