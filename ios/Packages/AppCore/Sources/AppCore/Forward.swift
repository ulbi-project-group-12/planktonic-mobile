import APIClient
import Foundation
import Observation

/// The snapshot of the original that a forwarded message carries (UL-607, web UL-200).
public struct ForwardedOriginal: Equatable, Sendable {
    public let messageID: String
    public let channelID: String
    public let body: String
    public let createdAt: Date
    /// The body parsed once.
    public let markdown: MessageMarkdown

    public init(messageID: String, channelID: String, body: String, createdAt: Date) {
        self.messageID = messageID
        self.channelID = channelID
        self.body = body
        self.createdAt = createdAt
        markdown = MessageMarkdown(body)
    }
}

/// `forwarded` of a message in an answer; the generator makes a type for each operation.
protocol RESTForwarded {
    var messageId: String { get }
    var channelId: String { get }
    var body: String { get }
    var createdAt: Date { get }
}

extension Operations.MessagesList.Output.Ok.Body.JsonPayload.MessagesPayloadPayload.ForwardedPayload: RESTForwarded {}
extension Operations.MessagesCreate.Output.Created.Body.JsonPayload.ForwardedPayload: RESTForwarded {}
extension Operations.MessagesUpdate.Output.Ok.Body.JsonPayload.ForwardedPayload: RESTForwarded {}
extension Operations.MessagesDelete.Output.Ok.Body.JsonPayload.ForwardedPayload: RESTForwarded {}
extension Operations.ThreadsList.Output.Ok.Body.JsonPayload.RootPayload.ForwardedPayload: RESTForwarded {}
extension Operations.PinsList.Output.Ok.Body.JsonPayload.PinsPayloadPayload.MessagePayload.ForwardedPayload: RESTForwarded {}
extension Operations.PinsPin.Output.Ok.Body.JsonPayload.MessagePayload.ForwardedPayload: RESTForwarded {}
extension Operations.SavedMessageList.Output.Ok.Body.JsonPayload.ItemsPayloadPayload.MessagePayload.ForwardedPayload:
    RESTForwarded {}

extension ForwardedOriginal {
    init?(_ payload: (some RESTForwarded)?) {
        guard let payload else { return nil }
        self.init(
            messageID: payload.messageId, channelID: payload.channelId, body: payload.body,
            createdAt: payload.createdAt)
    }
}

/// Where a message can be forwarded to.
public struct ForwardTarget: Equatable, Identifiable, Sendable {
    public enum Kind: Equatable, Sendable {
        case publicChannel, privateChannel, direct, group
    }

    /// The channel id.
    public let id: String
    public let kind: Kind
    /// The project of a project channel. Only the key is unique.
    public let projectKey: String?
    public let projectName: String?
    /// The channel's name, or the people of a conversation: empty for a group everyone else has left.
    public let label: String
}

/// The targets in one project, for the sheet.
public struct ForwardProject: Equatable, Identifiable, Sendable {
    /// The key.
    public let id: String
    public let name: String
    /// Another project offered has the same name.
    public let sharesName: Bool
    public let targets: [ForwardTarget]
}

/// The kind and project of a channel: what the server's rule about public channels needs.
struct ForwardPlace: Equatable {
    let kind: ForwardTarget.Kind
    let projectKey: String?
}

enum ForwardUnavailable: Equatable {
    case closedToPublic, otherProject
}

/// The server's rule, mirrored from the web (`forwardUnavailable`): a public channel is open to its
/// project's members only, so a message goes to one only from a public channel of the same project.
/// The server still decides.
func forwardUnavailable(source: ForwardPlace, target: ForwardPlace) -> ForwardUnavailable? {
    guard target.kind == .publicChannel else { return nil }
    guard source.kind == .publicChannel else { return .closedToPublic }
    return source.projectKey == target.projectKey ? nil : .otherProject
}

extension ChannelDirectory {
    /// Nil for a channel the lists do not know.
    func forwardPlace(of channelID: String) -> ForwardPlace? {
        let id = channelID.lowercased()
        for project in projects {
            if let channel = filterChannels[project.id]?.first(where: { $0.id.lowercased() == id }) {
                return ForwardPlace(
                    kind: channel.access == .public ? .publicChannel : .privateChannel, projectKey: project.key)
            }
        }
        guard let conversation = conversation(for: id) else { return nil }
        return ForwardPlace(kind: conversation.isGroup ? .group : .direct, projectKey: nil)
    }

    /// Every channel and conversation the reader can post to, as the web offers them: the open channels of
    /// the projects they are a member of, direct messages with an active peer, groups. Never [source].
    /// Those the rule about public channels forbids are left out; `hidesPublic` says that some were,
    /// because the source is not public.
    func forwardTargets(from source: String) -> (targets: [ForwardTarget], hidesPublic: Bool) {
        guard let from = forwardPlace(of: source) else { return ([], false) }
        var targets: [ForwardTarget] = []
        var hidesPublic = false
        func offer(_ id: String, _ place: ForwardPlace, _ projectName: String?, _ label: String) {
            guard id.lowercased() != source.lowercased(), reaches(id) else { return }
            switch forwardUnavailable(source: from, target: place) {
            case .closedToPublic?: hidesPublic = true
            case .otherProject?: break
            case nil:
                targets.append(
                    ForwardTarget(
                        id: id, kind: place.kind, projectKey: place.projectKey, projectName: projectName, label: label))
            }
        }
        for project in projects where project.canCreateChannel {
            for channel in project.channels {
                let kind: ForwardTarget.Kind = channel.access == .public ? .publicChannel : .privateChannel
                offer(channel.id, ForwardPlace(kind: kind, projectKey: project.key), project.name, channel.name)
            }
        }
        for conversation in conversations where !conversation.isGroup && conversation.active {
            offer(conversation.id, ForwardPlace(kind: .direct, projectKey: nil), nil, conversation.title)
        }
        for conversation in conversations where conversation.isGroup {
            offer(conversation.id, ForwardPlace(kind: .group, projectKey: nil), nil, conversation.title)
        }
        return (targets, hidesPublic)
    }

    /// Whether the menu offers "Forward": a stored message, not deleted, of a channel the reader can read,
    /// also an archived one.
    public func canForward(_ message: FeedMessage, from feed: MessageFeed) -> Bool {
        offersForward(message, from: feed) && isForwardSource(feed.channelID)
    }

    /// The part of `canForward` about the row: cheap, asked for every one.
    public func offersForward(_ message: FeedMessage, from feed: MessageFeed) -> Bool {
        message.delivery == .sent && !message.isUnsent && message.deletedAt == nil && feed.canSend
            && !feed.accessRefused
    }

    /// The part about the channel: the lists know it. It goes through them, so a screen asks once.
    public func isForwardSource(_ channelID: String) -> Bool { forwardPlace(of: channelID) != nil }

    /// How "Open original" ended without opening anything.
    public enum OriginalOutcome: Equatable, Sendable {
        /// The reader cannot read it, or it is not there.
        case unavailable
        /// No answer: worth another try.
        case failed
    }

    /// "Open original" of a forwarded message: the server says where it is, and whether the reader may see
    /// it. A late answer opens and says nothing: after a sign-out, another workspace, another "Open
    /// original", or once the reader went elsewhere.
    public func openOriginal(_ original: ForwardedOriginal, navigation: AppNavigation) async {
        guard let ticket = requestTicket() else { return }
        let place = navigation.place
        let lookup = navigation.beginOriginalLookup()
        let askedAt = SavedOrder.next()
        var seq: Int64?
        var outcome: OriginalOutcome = .unavailable
        do {
            let page = try await ticket.client.messagesList(
                path: .init(channelId: original.channelID), query: .init(aroundMessageId: original.messageID)
            ).ok.body.json
            seq = page.messages.first { $0.id.lowercased() == original.messageID.lowercased() }
                .flatMap { Int64($0.seq) }
        } catch {
            let status = error.apiError?.status
            if status != 403, status != 404 {
                outcome = .failed
            } else if MessageFeed.closesChannel(error), isSameSignIn(ticket) {
                noteRefused(original.channelID, askedAt: askedAt)
            }
        }
        guard isCurrent(ticket), navigation.place == place, navigation.originalLookup == lookup else { return }
        guard let seq else { return navigation.originalNotOpened(outcome) }
        navigation.open(channel: original.channelID, message: original.messageID, seq: seq)
    }
}

extension String {
    /// As JavaScript's `trim()`, which the server applies to a note: its white space and line ends, by code
    /// point. `.whitespacesAndNewlines` differs (it takes U+0085 and leaves U+FEFF).
    public var trimmedAsOnServer: String {
        func isBlank(_ scalar: Unicode.Scalar) -> Bool {
            switch scalar.value {
            case 0x09...0x0D, 0x2028, 0x2029, 0xFEFF: true
            default: scalar.properties.generalCategory == .spaceSeparator
            }
        }
        let rest = unicodeScalars.drop(while: isBlank)
        guard let last = rest.lastIndex(where: { !isBlank($0) }) else { return "" }
        return String(rest[...last])
    }
}

/// The "Forward" sheet of one message (UL-607). It belongs to the sign-in and workspace it was opened
/// in: after that, a late answer changes nothing and nothing of the message is shown.
@MainActor
@Observable
public final class ForwardMessage: Identifiable {
    /// `MESSAGE_BODY_MAX_LENGTH` in packages/contracts, in UTF-16 units.
    public static var maxNoteLength: Int { MessageFeed.maxLength }

    public enum Failure: Equatable, Sendable {
        /// The request never left.
        case offline
        /// No clear answer: the message may have been forwarded.
        case unclear
        /// The same, and the chosen channel is not there for the reader any more: no retry.
        case unclearTargetGone
        /// The same, and the chosen channel has been archived.
        case unclearTargetArchived
        /// The same, and the chosen channel is readable but not offered any more, as a direct message whose
        /// other person has left.
        case unclearTargetClosed
        /// The same, and the source or the message is gone: no retry. `hidden` says which.
        case unclearSourceGone
        /// `message.send_forbidden`.
        case sendForbidden
        /// `message.forward_forbidden`.
        case forwardForbidden
        /// The chosen channel is not there for the reader any more.
        case targetGone
        case rateLimited
        case failed
    }

    /// The copy the server made.
    public struct Copy: Equatable, Sendable {
        public let channelID: String
        public let messageID: String
        public let seq: Int64?
    }

    /// Sent as typed, as on the web.
    public var note = ""
    public var query = ""
    public private(set) var sending = false
    /// How the last press ended, until the choice changes. Never `unclear`: `doubtful` tells that.
    private var lastFailure: Failure?
    /// Set once forwarded.
    public private(set) var copy: Copy?
    /// The original is gone (`message.not_found`).
    public private(set) var originalGone = false
    /// The server answered "no such channel" and has not said which one: nothing of the source shows until a
    /// read of it succeeds.
    private var sourceInDoubt = false
    /// In lower case, as `refused`: the server compares ids without case.
    private var pickedID: String?
    /// Targets the server refused as unreadable, with the last request for the lists before that: only
    /// lists asked for later can offer one again.
    private var refused: [String: Int] = [:]
    /// What a press was made for, as the server sees it: presses it would store as the same copy are equal.
    /// Swift compares strings by canonical equivalence, so a note in another Unicode normal form, which
    /// reads the same, is the same note too.
    private struct Press: Hashable {
        let target: String
        let note: String

        init(target: String, note: String) {
            self.target = target.lowercased()
            self.note = note.trimmedAsOnServer
        }
    }
    /// One key for each target and note, kept while the sheet lives: going back to a pair whose answer
    /// was lost must send its own key again, or the server makes a second copy.
    private var keys: [Press: String] = [:]
    /// The pairs that got no clear answer: their copy may exist.
    private var doubtful: Set<Press> = []
    private var closed = false

    private let directory: ChannelDirectory
    private let feed: MessageFeed
    private let message: FeedMessage
    private let ticket: ChannelDirectory.RequestTicket
    private let clock: any PauseClock

    /// The longest the sheet waits for an answer.
    static let deadline: Duration = .seconds(30)

    public init?(
        directory: ChannelDirectory, feed: MessageFeed, message: FeedMessage, clock: any PauseClock = SystemPauseClock()
    ) {
        guard directory.canForward(message, from: feed), let ticket = directory.requestTicket() else { return nil }
        self.directory = directory
        self.feed = feed
        self.message = message
        self.ticket = ticket
        self.clock = clock
        feed.hold(message)
    }

    private var sourceReadable: Bool {
        directory.isCurrent(ticket) && feed.canSend && !feed.accessRefused
    }

    /// The newest copy the feed has had, also when it shows another part of the history.
    private var current: FeedMessage { feed.heldCopy(id: message.id) ?? message }

    /// Why nothing of the message may be shown, or nil while it may.
    public enum Hidden: Equatable, Sendable {
        case channelUnavailable, messageUnavailable, unconfirmed
    }

    public var hidden: Hidden? {
        if !sourceReadable { return .channelUnavailable }
        if originalGone || current.deletedAt != nil { return .messageUnavailable }
        return sourceInDoubt ? .unconfirmed : nil
    }

    /// What the copy will quote: the original's text, never the note of a copy that is forwarded on.
    public var preview: String? {
        guard hidden == nil else { return nil }
        return current.forwarded?.body ?? current.body
    }

    /// For the mentions of the preview.
    public var names: [String: String] { feed.names }

    private var offered: (targets: [ForwardTarget], hidesPublic: Bool) {
        guard sourceReadable else { return ([], false) }
        let offered = directory.forwardTargets(from: feed.channelID)
        return (offered.targets.filter { !isRefused($0.id) }, offered.hidesPublic)
    }

    private func isRefused(_ id: String) -> Bool {
        refused[id.lowercased()].map { !directory.listsAnswered(after: $0) } ?? false
    }

    /// No lists have confirmed the targets since a connect: none is shown, and nothing goes out. The choice and the note stay.
    public var targetsAreHidden: Bool { directory.listsAreHidden }

    /// Why `targets` cannot be shown.
    public var targetsFailure: WorkspaceFailure? { targetsAreHidden ? directory.loadFailure : nil }

    public func reloadTargets() async { await directory.reload() }

    /// The project channels of [targets], by project.
    public func projects(of targets: [ForwardTarget]) -> [ForwardProject] {
        var keys: [String: Set<String>] = [:]
        for target in offered.targets {
            if let key = target.projectKey, let name = target.projectName { keys[name, default: []].insert(key) }
        }
        var order: [String] = []
        for key in targets.compactMap(\.projectKey) where !order.contains(key) { order.append(key) }
        return order.map { key in
            let rows = targets.filter { $0.projectKey == key }
            let name = rows.first?.projectName ?? key
            return ForwardProject(id: key, name: name, sharesName: (keys[name]?.count ?? 0) > 1, targets: rows)
        }
    }

    /// The targets the search leaves on screen.
    public var targets: [ForwardTarget] {
        guard !targetsAreHidden else { return [] }
        let needle = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !needle.isEmpty else { return offered.targets }
        return offered.targets.filter { $0.label.localizedStandardContains(needle) }
    }

    /// Public channels were left out because the source is not public.
    public var hidesPublic: Bool { !targetsAreHidden && offered.hidesPublic }

    public var isRefused: Bool { directory.isRefused }

    /// The lists of the workspace have not been read yet, or not since a connect.
    public var loadingTargets: Bool { !directory.hasLists(ticket) || targetsAreHidden }

    /// The chosen target, while it is still one: an archived or lost channel is not.
    public var target: ForwardTarget? { offered.targets.first { $0.id.lowercased() == pickedID } }

    /// The warning of a lost answer stands whenever the chosen pair is one that got none, also after
    /// other presses. It offers another try only while there can be one.
    public var failure: Failure? {
        guard !sending, copy == nil else { return nil }
        guard let pickedID, doubtful.contains(Press(target: pickedID, note: note)) else {
            // Newer lists offer the target again: what was refused then is not known.
            return lastFailure == .targetGone && target != nil ? .failed : lastFailure
        }
        if hidden == .channelUnavailable || hidden == .messageUnavailable { return .unclearSourceGone }
        if target != nil { return .unclear }
        if isRefused(pickedID) || !directory.reaches(pickedID) { return .unclearTargetGone }
        if directory.isArchived(pickedID) { return .unclearTargetArchived }
        return directory.forwardPlace(of: pickedID) == nil ? .unclearTargetGone : .unclearTargetClosed
    }

    public var noteTooLong: Bool { note.utf16.count > Self.maxNoteLength }

    public var canSubmit: Bool {
        !sending && copy == nil && !noteTooLong && sourceReadable && !originalGone && current.deletedAt == nil
            && target != nil && !targetsAreHidden
    }

    public func pick(_ id: String) {
        guard !sending else { return }
        pickedID = id.lowercased()
        lastFailure = nil
    }

    /// The sheet went away. A request that is out still ends, but nothing is told.
    public func close() { closed = true }

    private var isLive: Bool { !closed && directory.isCurrent(ticket) }

    /// Sends once. A target and note that were tried before go with the key they had.
    public func submit() async {
        guard canSubmit, let target else { return }
        let note = note
        let press = Press(target: target.id, note: note)
        let id = keys[press] ?? ClientMessageID.make()
        keys[press] = id
        sending = true
        defer { sending = false }
        lastFailure = nil
        // One for the POST and the read that may follow it: the sheet cannot be closed meanwhile.
        let deadline = clock.now + Self.deadline
        let askedAt = SavedOrder.next()
        do {
            let copy = try await post(note, to: target.id, key: id, by: deadline)
            guard isLive else { return }
            // Not a proof that the source is readable: for a key it knows the server does not look at it.
            self.copy = copy
        } catch {
            guard isLive else {
                // The feeds of this sign-in hear it without the sheet too.
                if directory.isSameSignIn(ticket), error.apiError?.status == 404, error.apiError?.code == "channel.not_found" {
                    await findWhichIsGone(target: press.target, refusedAt: askedAt, by: deadline)
                }
                return
            }
            await failed(error, of: press, askedAt: askedAt, by: deadline)
        }
    }

    /// [note] goes as typed: the server trims it.
    private func post(
        _ note: String, to target: String, key: String, by deadline: ContinuousClock.Instant
    ) async throws -> Copy {
        let (client, channelID, messageID) = (ticket.client, feed.channelID, message.id)
        // It can wait for a new token, and the workspace be refused meanwhile. The sheet keeps the note.
        let mayLeave = { @MainActor @Sendable [directory] in !directory.isInRefusedWorkspace(target) }
        return try await bounded(by: deadline) {
            let copy = try await Departure.$mayLeave.withValue(mayLeave) {
                try await RefusedPlaces.$unnamed.withValue([.channel(target)]) {
                    try await client.messagesForward(
                        path: .init(channelId: channelID, messageId: messageID),
                        body: .json(.init(clientMsgId: key, note: note, targetChannelId: target))
                    ).created.body.json
                }
            }
            return Copy(channelID: copy.channelId, messageID: copy.id, seq: Int64(copy.seq))
        }
    }

    /// Given up at [deadline], as a lost answer.
    private func bounded<Value: Sendable>(
        by deadline: ContinuousClock.Instant, _ request: @escaping @Sendable () async throws -> Value
    ) async throws -> Value {
        let clock = clock
        let work = Task { try await request() }
        let timer = Task { await clock.pause(until: deadline) }
        defer {
            work.cancel()
            timer.cancel()
        }
        // The first of the two; the other one's word is dropped.
        let (answers, answer) = AsyncStream<Result<Value, any Error>>.makeStream()
        Task { answer.yield(await work.result) }
        Task {
            await timer.value
            answer.yield(.failure(URLError(.timedOut)))
        }
        for await first in answers { return try first.get() }
        throw URLError(.timedOut)
    }

    private func failed(
        _ error: any Error, of press: Press, askedAt: Int, by deadline: ContinuousClock.Instant
    ) async {
        let status = error.apiError?.status
        let code = error.apiError?.code
        guard let status, status != 408, (400..<500).contains(status) else {
            // `failure` says so for as long as this pair is chosen.
            if !error.neverLeft { doubtful.insert(press) }
            lastFailure = doubtful.contains(press) ? nil : .offline
            return
        }
        // The server looks for a stored copy first, so only what it answers after that says there is none.
        // Any other refusal says nothing about an earlier try: a 401, a limit, a request that did not
        // pass the checks before, or "no such channel", which may be about the target of a stored copy.
        switch code {
        case "message.not_found", "message.send_forbidden", "message.forward_forbidden",
            "message.client_msg_id_reused":
            doubtful.remove(press)
        default: break
        }
        if status == 429 { return lastFailure = .rateLimited }
        switch (status, code) {
        case (404, "message.not_found"): originalGone = true
        case (404, "channel.not_found"): await findWhichIsGone(target: press.target, refusedAt: askedAt, by: deadline)
        case (403, "message.send_forbidden"), (403, "message.forward_forbidden"):
            lastFailure = code == "message.send_forbidden" ? .sendForbidden : .forwardForbidden
            // The server answers these only after it has read the source and found the message.
            sourceInDoubt = false
            // The channel may be archived, or public, by now.
            refreshLists()
        case (409, "message.client_msg_id_reused"):
            keys[press] = nil
            lastFailure = .failed
        default: lastFailure = .failed
        }
    }

    /// The source or the target is not readable, and the answer does not say which: the source is asked.
    /// [refusedAt]: when the copy was asked for.
    private func findWhichIsGone(target: String, refusedAt: Int, by deadline: ContinuousClock.Instant) async {
        sourceInDoubt = true
        let (client, channelID, messageID) = (ticket.client, feed.channelID, message.id)
        let askedAt = SavedOrder.next()
        do {
            let copy = try await bounded(by: deadline) {
                try await client.messagesList(
                    path: .init(channelId: channelID), query: .init(aroundMessageId: messageID, limit: "1")
                ).ok.body.json.messages.first { $0.id.lowercased() == messageID.lowercased() }
                    .flatMap { MessageFeed.message($0) }
            }
            if directory.isSameSignIn(ticket) { directory.noteRefused(target, askedAt: refusedAt) }
            guard isLive else { return }
            // It may be a deleted one, or edited since: the feed takes it before the text may show again.
            if let copy {
                feed.replace(copy)
                sourceInDoubt = false
            }
            refused[target] = directory.listsAsked
            lastFailure = .targetGone
        } catch {
            // Also without the sheet: the feed is still there.
            let isClosed = directory.isSameSignIn(ticket) && MessageFeed.closesChannel(error)
            if isClosed { feed.noteRefused(askedAt: askedAt) }
            guard isLive else { return }
            if error.apiError?.code == "message.not_found" {
                originalGone = true
                sourceInDoubt = false
            } else if isClosed {
                // `hidden` says it.
            } else {
                lastFailure = .failed
            }
        }
        refreshLists()
    }

    private func refreshLists() {
        Task { [directory, ticket] in
            if directory.isCurrent(ticket) { await directory.reload() }
        }
    }

    /// "Open" after success. False when the copy's channel is not there for the reader any more.
    public func openCopy(_ navigation: AppNavigation) -> Bool {
        guard let copy, isLive, directory.reaches(copy.channelID) else { return false }
        navigation.forwarding = nil
        if let seq = copy.seq {
            navigation.open(channel: copy.channelID, message: copy.messageID, seq: seq)
        } else {
            navigation.open(channel: copy.channelID)
        }
        return true
    }
}
