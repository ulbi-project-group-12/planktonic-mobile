import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// The unsent messages of one sign-in, in all its workspaces (UL-809). It outlives the feeds, which
/// show their channel's part of it, so a message goes out whatever is on screen. Like every store
/// of one sign-in it is retired, never reused: `SessionStore` makes and ends it. It takes over what the
/// same person left unsent when the server ended an earlier sign-in, as not sent (UL-875).
///
/// A message is on the device before its request goes out and until the server's copy has come, so
/// the app may end at any point: the next start sends it again under the same `clientMsgId`, which
/// the server stores once.
///
/// The replies in threads are on the device in the same way (UL-1045), but `ThreadComposer` holds and sends
/// them: they are never among `entries`, whose messages go into the channel.
@MainActor
@Observable
public final class Outbox {
    private struct Entry {
        let channelID: String
        var message: FeedMessage
        /// Written before this start, and not retried since: nobody is waiting for it on screen.
        var restored: Bool
        /// Failed for the network or the server, not refused: the app sends it again by itself at
        /// this time. Stored, so a restart goes on with it (UL-822).
        var retryAt: Date? = nil
        /// The failed attempts in a row of its channel's current run of retries, kept when the app
        /// sends it again by itself; 0 after a success or a Retry in the channel (UL-823).
        var attempts = 0
        /// As in `StoredMessage`.
        var afterSeq: Int64? = nil
        var searchUntil: Date? = nil
        var keptSince: Date? = nil
        /// As in `StoredMessage`.
        var drafts: Set<String>? = nil
        /// As in `StoredMessage`.
        var picks: [MentionPick]? = nil
        /// The ended sign-in that wrote it, while the marks that may name it cannot be read; nil: this one.
        var writtenIn: String? = nil
    }

    /// A channel's pause before its automatic retry, or before the server's time after a Retry.
    /// Nothing of the channel goes out meanwhile.
    private struct Wait {
        let task: Task<Void, Never>
        let deadline: ContinuousClock.Instant
    }

    private struct OpenFeed { weak var feed: MessageFeed? }

    public let accountID: String
    /// `StoredSession.key` of this sign-in: records written under another one are never sent.
    let signIn: String
    /// In the order written.
    private var entries: [Entry] = []
    private let client: Client
    /// nil: in memory only (tests, previews).
    private let storage: (any OutboxStorage)?
    private let clock: any PauseClock
    @ObservationIgnored private var feeds: [String: OpenFeed] = [:]
    /// One per channel at most: its messages go out one after another, in order.
    @ObservationIgnored private var senders: [String: Task<Void, Never>] = [:]
    @ObservationIgnored private var retired = false
    /// The channels the reader may be out of (UL-945).
    @ObservationIgnored let notes: LeaveNotes
    /// What is typed and not sent, in every channel and thread of the sign-in (UL-611).
    let drafts: DraftStore
    /// What went with a lost channel and is still to be told (UL-1105).
    public let lost: LostTexts
    /// When the person last sent or retried each message and reply of this run, by `SavedOrder`.
    @ObservationIgnored private var pressedAt: [String: Int] = [:]
    /// Messages and replies that the server may have: a try of theirs had no clear answer, or an earlier run may have made one.
    @ObservationIgnored private var unclear: Set<String> = []
    /// Those whose request is out.
    @ObservationIgnored private var asked: Set<String> = []
    /// Lost, but the device could not store what is told of them: their records stay until it can.
    @ObservationIgnored private var untold: Set<String> = []
    /// Not to be sent, which the device could not store: held back at the start for a note, or not deleted.
    @ObservationIgnored private var unsaved: Set<String> = []
    /// Whose records on the device say that nothing sends them by itself, whatever this run knows: a write may have been refused.
    @ObservationIgnored private var resting: Set<String> = []
    /// The messages whose records were read at the start or written since; nil: there are no others.
    @ObservationIgnored private var seen: Set<String>?
    /// No question whether a channel is lost goes out before this: the server's time after a 429, for
    /// whoever asks. The limit is the user's.
    @ObservationIgnored private(set) var questionsHeldUntil: ContinuousClock.Instant?
    /// The same for the lists of pins, of every channel.
    let pinsPause = ListsPause()
    /// The server has a message of this sign-in after all: its answer came once the session was over.
    @ObservationIgnored var onStoredLate: (@MainActor (_ clientMsgId: String, _ channelID: String) -> Void)?
    /// The server refused a channel to a message, a reply or a search of this sign-in, asked for at that moment. Most of
    /// them need no feed, so the directory hears it (`ChannelDirectory.noteRefused`), which knows whether there is one.
    @ObservationIgnored var onRefused: (@MainActor (_ channelID: String, _ askedAt: Int) -> Void)?
    /// The server refused the workspace of the channel (UL-1099): nothing leaves for it, and nothing fails. `sendHeld` goes on.
    @ObservationIgnored var isHeld: @MainActor (_ channelID: String) -> Bool = { _ in false }
    /// The workspace of a channel, if it is known.
    @ObservationIgnored var workspaceOf: @MainActor (_ channelID: String) -> String? = { _ in nil }
    /// The same from the records of earlier runs, by lowercased channel id.
    @ObservationIgnored private(set) var storedWorkspaces: [String: String] = [:]
    /// Channels with a record of an older version, which has none. See `adoptWorkspaces`.
    @ObservationIgnored private var withoutWorkspace: Set<String> = []
    /// The channels whose sender has stopped for that.
    @ObservationIgnored private var held: Set<String> = []
    @ObservationIgnored private var search: Task<Void, Never>?
    /// The stored marks could not be read: they are never overwritten in this sign-in, and nothing
    /// restored is sent without the user.
    @ObservationIgnored private var marksUnreadable = false
    /// Per channel: the failed attempts in a row, since its last message went out or the user retried.
    @ObservationIgnored private var attempts: [String: Int] = [:]
    /// Per channel: how often the user sent a message or pressed Retry, also once those are delivered.
    /// A leave tells by it that they are back (UL-624).
    @ObservationIgnored private(set) var writings: [String: Int] = [:]
    /// Per channel: the pending automatic retry.
    @ObservationIgnored private var waits: [String: Wait] = [:]
    /// The send limit is per user: after a 429 no channel sends before this, at most `sharedHold`
    /// ahead. Stored, so a restart holds too (UL-823).
    @ObservationIgnored private var limitedUntil: ContinuousClock.Instant?
    /// Per channel: the time its server named, up to `longestWait`, apart from the app's backoff in
    /// `retryAt`. Nothing of the channel goes before it: not a Retry, not after a restart (UL-823), nor
    /// once the message that met it is gone or given up (UL-824). Stored with `limitedUntil`.
    @ObservationIgnored private var serverUntil: [String: ContinuousClock.Instant] = [:]
    /// The channels that a list of this run names, and not as archived.
    @ObservationIgnored private var listed: Set<String> = []

    /// How long messages wait for their author once the server has ended the session (UL-875).
    nonisolated static let keptFor: TimeInterval = 30 * 24 * 60 * 60
    /// The server's clock may differ from the phone's, and a request may have been on its way at the end.
    static let searchMargin: TimeInterval = 24 * 60 * 60
    /// For one channel at a time; the next profile answer goes on from there.
    static let searchPages = 20
    static let searchPageSize = 100

    /// The server's answer to files it no longer takes: removed after a week, or attached already.
    private static let filesRefusedCode = "message.attachment_invalid"
    /// Answers about the message itself. After any other failure the next message may still go out.
    static let refusals: Set<Int> = [400, 403, 404, 409, 413, 422]
    /// Attempts before the app gives up and leaves the retry to the user, as on Android (UL-822).
    static let maxAttempts = 8
    /// Doubled after every failed attempt, as on Android: about 20 minutes of trying in all.
    static let firstBackoff: Duration = .seconds(10)
    /// A 429 whose wait is no more than this is waited out with the message still "sending". A longer
    /// one shows it failed, retried later by itself.
    static let waitInPlace: Duration = .seconds(10)
    /// A server that asks for a longer wait is not retried by the app, only by the user.
    static let longestWait: Duration = .seconds(24 * 60 * 60)
    /// The most a 429 holds the other channels (UL-823). The api asks for up to a minute; a proxy or
    /// a wrong setting may ask for more, and then the others ask again after this and learn their own.
    static let sharedHold: Duration = .seconds(60)

    public init(
        client: Client, accountID: String, signIn: String = "", storage: (any OutboxStorage)? = nil,
        draftStorage: (any DraftStorage)? = nil, lost carried: [LostText] = [], heardLost: Set<String> = [],
        refusedLost: Set<String> = [], askedLost: Set<String> = [], clock: any PauseClock = SystemPauseClock()
    ) {
        self.client = client
        self.accountID = accountID
        self.signIn = signIn
        self.storage = storage
        self.clock = clock
        var (records, complete): ([StoredMessage], Bool) = ([], true)
        if let storage { (records, complete, marksUnreadable) = storage.settle(signIn: signIn, accountID: accountID) }
        if !complete { seen = Set(records.map(\.clientMsgId)) }
        notes = LeaveNotes(storage: storage, signIn: signIn, accountID: accountID)
        lost = LostTexts(
            storage: storage, signIn: signIn, accountID: accountID, carried: carried, heard: heardLost, refused: refusedLost,
            asked: askedLost)
        let all = records.filter { $0.authorId.caseInsensitiveCompare(accountID) == .orderedSame }
        // The app ended between the two steps of a loss: what is told waits no more.
        let told = lost.keys
        let gone = Set(all.map(\.clientMsgId)).intersection(told)
        // Of an ended sign-in, whose device could not store it either: the records stay until it can.
        let notStored = lost.notStored
        untold = gone.intersection(notStored)
        if gone != untold { notes.lose([], owing: gone.subtracting(untold)) }
        let own = all.filter { !gone.contains($0.clientMsgId) }
        drafts = DraftStore(
            storage: draftStorage, signIn: signIn, accountID: accountID,
            sent: Set(all.flatMap { $0.drafts ?? [] }).union(told.subtracting(notStored)),
            sparing: notStored, clock: clock)
        unclear = Set(own.filter { $0.isUnsent != true }.map(\.clientMsgId))
        resting = Set(own.filter { ($0.signIn ?? "") != signIn || Self.isResting($0) }.map(\.clientMsgId))
        let limit = storage?.loadLimit().flatMap { $0.signIn == signIn ? $0 : nil }
        if let limit {
            limitedUntil = clock.now + Self.left(until: limit.until, savedAt: limit.savedAt, atMost: Self.sharedHold)
            for (channelID, until) in limit.channels ?? [:] {
                restoreServerTime(until, savedAt: limit.savedAt, of: channelID)
            }
        }
        // Another person's wait for them, unseen (UL-875).
        var replies: [DraftPlace: [StoredMessage]] = [:]
        // A record of an older version says nothing of it, and takes nothing back.
        for record in own {
            let id = record.channelId.lowercased()
            if let workspace = record.workspace { storedWorkspaces[id] = workspace } else { withoutWorkspace.insert(id) }
        }
        for record in own.sorted(by: { $0.createdAt < $1.createdAt }) {
            if let rootID = record.rootId {
                replies[DraftPlace(channelID: record.channelId, rootID: rootID), default: []].append(restored(record))
                continue
            }
            var entry = Entry(
                channelID: record.channelId,
                message: FeedMessage(
                    id: record.clientMsgId, clientMsgId: record.clientMsgId, seq: nil, authorId: accountID,
                    body: record.body, createdAt: record.createdAt, delivery: record.failed ? .failed : .sending,
                    attachments: record.files),
                restored: true, afterSeq: record.afterSeq, searchUntil: record.searchUntil,
                keptSince: record.keptSince, drafts: record.drafts, picks: record.picks)
            entry.message.filesRefused = record.filesRefused == true
            guard (record.signIn ?? "") == signIn else {
                // The server ended the sign-in that wrote it: only the user sends it now. From here on it
                // is of this sign-in; if that is not stored, the next start does it again. While the marks
                // cannot be read it stays of its own, which they may name, unless the user retries it.
                if marksUnreadable { entry.writtenIn = record.signIn ?? "" }
                entry.message.delivery = .failed
                let endedAt = record.endedAt ?? .now
                // Another end of the session does not start its days over.
                entry.keptSince = min(record.keptSince ?? endedAt, endedAt)
                entry.searchUntil = entry.afterSeq.map { _ in endedAt.addingTimeInterval(Self.searchMargin) }
                try? save(entry)
                entries.append(entry)
                continue
            }
            // From before UL-824, when only the records had it; before UL-823 as the whole `retryAt`.
            if limit?.channels == nil,
                let until = record.serverUntil ?? (record.serverWait == true ? record.retryAt : nil)
            {
                restoreServerTime(until, savedAt: record.savedAt, of: record.channelId)
            }
            let isNoted =
                notes.isUnreadable || notes.messages(of: record.channelId).contains(record.clientMsgId)
            if marksUnreadable || isNoted {
                // It may have been removed, or be of a group that was left: the user decides.
                entry.message.delivery = .failed
                do { try save(entry) } catch {
                    if isNoted { unsaved.insert(record.clientMsgId) }
                }
            } else {
                // The count goes on after a restart, also for one already "sending" again.
                entry.attempts = record.attempts ?? 0
                // Also of one "sending": a 429 waited out in place (UL-823).
                if let retryAt = record.retryAt {
                    // Saved with what is left now, so it does not start over at each start (UL-824).
                    let left = Self.left(until: retryAt, savedAt: record.savedAt, atMost: Self.longestWait)
                    entry.retryAt = date(clock.now + left)
                    try? save(entry)
                }
            }
            if let keptSince = entry.keptSince, keptSince > .now {
                // The clock has been set back since.
                entry.keptSince = .now
                try? save(entry)
            }
            entries.append(entry)
        }
        for (place, replies) in replies {
            composer(of: place.rootID ?? "", in: place.channelID).restore(replies)
        }
        // With what is left now: a wait does not start over at each start, passed ones go, and those of
        // the records no longer need them.
        if limit != nil || !serverUntil.isEmpty { saveLimit() }
        lost.onStored = { [weak self] in self?.forgetTold() }
        lost.onRead = { [weak self] in self?.takeTold() }
        // Not the unreadable notes: a moment later they may be readable.
        if !notes.owed.isEmpty { retryNotes() }
    }

    /// The record of a reply from an earlier run, as this one goes on with it. The same rules as for a message.
    private func restored(_ stored: StoredMessage) -> StoredMessage {
        var record = stored
        let isOfThisSignIn = (record.signIn ?? "") == signIn
        let isNoted =
            isOfThisSignIn
            && (notes.isUnreadable || notes.messages(of: record.channelId).contains(record.clientMsgId))
        if !isOfThisSignIn {
            // The server ended the sign-in that wrote it: only the user sends it now.
            if !marksUnreadable { record.signIn = signIn }
            record.failed = true
            let endedAt = record.endedAt ?? .now
            record.keptSince = min(record.keptSince ?? endedAt, endedAt)
            record.endedAt = nil
        } else if marksUnreadable || isNoted {
            // It may have been removed, or be of a group that was left: the user decides.
            record.failed = true
        }
        if let keptSince = record.keptSince, keptSince > .now { record.keptSince = .now }
        if record != stored, (try? store(record)) == nil, isNoted { unsaved.insert(record.clientMsgId) }
        return record
    }

    /// What the reader writes in threads (UL-988), by channel and root. For this sign-in: it outlives the feeds,
    /// which end with their workspace. Also of threads not opened since the start, if replies there are unsent.
    private(set) var threadComposers: [String: [String: ThreadComposer]] = [:]

    private var composers: [ThreadComposer] { threadComposers.values.flatMap(\.values) }

    /// Every unsent reply.
    private var replies: [StoredMessage] { composers.flatMap(\.records.values) }

    @discardableResult
    private func composer(of rootID: String, in channelID: String) -> ThreadComposer {
        if let composer = threadComposers[channelID]?[rootID] { return composer }
        let composer = ThreadComposer(
            client: client, channelID: channelID, rootID: rootID, authorID: accountID, outbox: self, drafts: drafts)
        threadComposers[channelID, default: [:]][rootID] = composer
        return composer
    }

    func openComposer(of rootID: String, in feed: MessageFeed) {
        guard !retired else { return }
        composer(of: rootID, in: feed.channelID).attach(to: feed)
    }

    // MARK: replies

    /// Stores a reply as "sending"; its `ThreadComposer` then sends it. Nil: the device could not, and the text
    /// has to stay where it is. [drafts]: as in `StoredMessage`.
    func addReply(
        _ body: String, picks: [MentionPick] = [], drafts: Set<String>, to rootID: String, in channelID: String,
        evenIfNotStored: Bool
    ) -> StoredMessage? {
        var record = StoredMessage(
            clientMsgId: ClientMessageID.make(), channelId: channelID, authorId: accountID, signIn: signIn,
            body: body, createdAt: nextMoment, failed: false
        ).asReply(to: rootID)
        record.drafts = drafts
        record.picks = picks.isEmpty ? nil : picks
        record.workspace = workspace(of: channelID)
        do { try store(record) } catch {
            // Whatever a failed write left must not be sent later: the text is still in the composer.
            try? storage?.delete(record.clientMsgId)
            if !evenIfNotStored { return nil }
        }
        seen?.insert(record.clientMsgId)
        notePress(record.clientMsgId)
        lost.noteSentAgain(Self.readable(body, picks: picks), in: DraftPlace(channelID: channelID, rootID: rootID))
        return record
    }

    func store(_ reply: StoredMessage) throws {
        var record = reply
        record.isUnsent = isUnsent(reply.clientMsgId, failed: reply.failed)
        try write(record)
    }

    private func write(_ record: StoredMessage) throws {
        do { try storage?.save(record) } catch {
            // The old one may be there still, or this one all the same.
            if !Self.isResting(record) { resting.remove(record.clientMsgId) }
            throw error
        }
        if Self.isResting(record) { resting.insert(record.clientMsgId) } else { resting.remove(record.clientMsgId) }
    }

    /// Nothing sends it after a restart but its own Retry. A failed reply goes with the next one in its thread, if it was not refused.
    private static func isResting(_ record: StoredMessage) -> Bool {
        record.failed && record.retryAt == nil && (record.rootId == nil || record.refused == true)
    }

    /// The server has the reply. As in `confirm`, also once the sign-in is over.
    func replyStored(_ clientMsgId: String, in channelID: String) {
        // The record may be all that says that its draft is sent.
        drafts.retry()
        storage?.drop(clientMsgId, signIn: signIn)
        noteStored([clientMsgId])
        if retired { onStoredLate?(clientMsgId, channelID) }
    }

    /// Marked as never to be sent, and deleted. False when the device could do neither.
    func discardReply(_ clientMsgId: String) -> Bool { !erase([clientMsgId]).isEmpty }

    /// The answer to a message or a reply of the sign-in before this one, of the same person.
    func confirmLate(_ clientMsgId: String, in channelID: String) {
        confirm([clientMsgId], in: channelID)
        for composer in (threadComposers[channelID] ?? [:]).values { composer.noteStoredLate(clientMsgId) }
    }

    enum LimitWait { case free, waited, tooLong }

    /// Before each reply: the send limit is the user's, for messages and replies together. A short time of the
    /// server is waited out, as before a message.
    func waitForLimit(in channelID: String) async -> LimitWait {
        guard let limit = heldUntil(channelID) else { return .free }
        guard limit - clock.now <= Self.waitInPlace else { return .tooLong }
        await clock.pause(until: limit)
        return .waited
    }

    /// The server's own time holds the channel, and after a 429 everything else too. True: it was a 429, so the reply
    /// may be sent again after that.
    func noteReplyFailure(_ error: any Error, in channelID: String) -> Bool {
        guard !retired, let api = error.apiError, !Self.refusals.contains(api.status) else { return false }
        noteServersTime(api, in: channelID)
        return api.status == 429
    }

    /// A list was answered: it names [listed], of which [archived] take nothing, and no longer
    /// [lost]. Replies that an earlier run left "sending" go out only now. Those of another workspace wait for its
    /// lists.
    func noteLists(_ named: Set<String>, archived: Set<String>, lost: Set<String>) {
        adoptWorkspaces()
        listed.subtract(lost.union(archived))
        listed.formUnion(named.subtracting(archived))
        for id in lost { for composer in (threadComposers[id] ?? [:]).values { composer.noteUnlisted() } }
        for id in named {
            for composer in (threadComposers[id] ?? [:]).values {
                composer.noteListed(isArchived: archived.contains(id))
            }
        }
    }

    /// The lists say where a record of an older version belongs, or a newer one beside it does. The next run may meet a
    /// refusal before any list, so it is written down.
    private func adoptWorkspaces() {
        for id in withoutWorkspace {
            guard let slug = workspace(of: id) else { continue }
            storedWorkspaces[id] = slug
            var isStored = true
            for entry in entries where entry.channelID.lowercased() == id { isStored = (try? save(entry)) != nil && isStored }
            for composer in (threadComposers[id] ?? [:]).values { isStored = composer.note(workspace: slug) && isStored }
            if isStored { withoutWorkspace.remove(id) }
        }
    }

    /// The feed of the channel is open again after a refusal.
    func noteReopened(_ channelID: String) {
        guard listed.contains(channelID) else { return }
        for composer in (threadComposers[channelID] ?? [:]).values { composer.noteListed(isArchived: false) }
    }

    /// Also a draft whose thread has not been opened since the start.
    func threadWork(in channelID: String) -> ThreadWork {
        ThreadWork(threadComposers[channelID] ?? [:], drafts: drafts.replies(in: channelID))
    }

    /// Writes the drafts now: the app goes to the background, or the reader leaves the channel.
    public func saveDrafts() {
        lost.save()
        drafts.flush()
    }

    /// The channel is lost, or the sign-in over: nothing of it shows or goes out.
    func endThreads(in channelID: String, cancelling: Bool = false) {
        for composer in (threadComposers.removeValue(forKey: channelID) ?? [:]).values {
            composer.retire(cancelling: cancelling)
        }
    }

    /// All of them, in every channel, replies too.
    var clientMsgIds: Set<String> {
        Set(entries.map(\.message.clientMsgId)).union(replies.map(\.clientMsgId)).union(untold)
    }

    /// The channels in a pause before their automatic retry.
    var pausedChannels: Set<String> { Set(waits.keys) }

    /// The channels paused or sending: once none is, nothing goes out until something new happens.
    var busyChannels: Set<String> { Set(waits.keys).union(senders.keys) }

    /// Without the replies.
    func messages(in channelID: String) -> [FeedMessage] {
        entries.compactMap { $0.channelID == channelID ? $0.message : nil }
    }

    func attach(_ feed: MessageFeed) {
        feeds[feed.channelID] = OpenFeed(feed: feed)
        for composer in (threadComposers[feed.channelID] ?? [:]).values { composer.attach(to: feed) }
    }

    func detach(_ feed: MessageFeed) {
        if feeds[feed.channelID]?.feed === feed { feeds[feed.channelID] = nil }
        let kept = threadComposers[feed.channelID]?.filter { !$0.value.isIdle } ?? [:]
        threadComposers[feed.channelID] = kept.isEmpty ? nil : kept
    }

    /// Stores [body] with its uploaded [files] as "sending"; `startSending` then sends it. While its channel is paused and the
    /// server's time is long, as failed until the pause ends, with Retry and Delete (UL-824). [drafts]: as in
    /// `StoredMessage`.
    func add(
        _ body: String, files: [FeedAttachment] = [], picks: [MentionPick] = [], drafts: Set<String>? = nil,
        to channelID: String, evenIfNotStored: Bool
    ) -> MessageFeed.SendOutcome {
        guard !retired else { return .refused }
        let key = ClientMessageID.make()
        var entry = Entry(
            channelID: channelID,
            message: FeedMessage(
                id: key, clientMsgId: key, seq: nil, authorId: accountID, body: body, createdAt: nextMoment,
                delivery: .sending, attachments: files),
            restored: false, afterSeq: knownSeq(in: channelID), drafts: drafts, picks: picks.isEmpty ? nil : picks)
        if let wait = waits[channelID], let until = heldUntil(channelID), until - clock.now > Self.waitInPlace {
            entry.message.delivery = .failed
            (entry.retryAt, entry.attempts) = (date(wait.deadline), attempts[channelID, default: 0])
        }
        do {
            try save(entry)
        } catch {
            // Whatever a failed write left must not be sent later: the text is still in the composer.
            try? storage?.delete(key)
            if !evenIfNotStored { return .notStored }
        }
        entries.append(entry)
        seen?.insert(key)
        writings[channelID, default: 0] += 1
        notePress(key)
        lost.noteSentAgain(Self.readable(body, picks: picks), in: DraftPlace(channelID: channelID))
        return .queued(id: key)
    }

    /// After everything unsent: the clock can stand still or go back between two messages.
    private var nextMoment: Date {
        let last = (replies.map(\.createdAt) + [entries.last?.message.createdAt].compactMap { $0 }).max()
        return last.map { max(.now, $0.addingTimeInterval(0.001)) } ?? .now
    }

    private func workspace(of channelID: String) -> String? {
        workspaceOf(channelID) ?? storedWorkspaces[channelID.lowercased()]
    }

    /// The last position the channel is known to have: a message written now is stored after it.
    private func knownSeq(in channelID: String) -> Int64? {
        guard let feed = feeds[channelID]?.feed else { return nil }
        // Loaded and empty: before its first message.
        let empty: Int64? = feed.loadedOnce && feed.messages.isEmpty && !feed.hasOlder ? 0 : nil
        return [feed.messages.last?.seq, feed.lastReadSeq, empty].compactMap { $0 }.max()
    }

    private func save(_ entry: Entry) throws {
        let serverUntil = serverTime(of: entry.channelID)
        let savedAt: Date? = entry.retryAt == nil && serverUntil == nil ? nil : .now
        var record = StoredMessage(
                clientMsgId: entry.message.clientMsgId, channelId: entry.channelID, authorId: accountID,
                signIn: entry.writtenIn ?? signIn, body: entry.message.body, createdAt: entry.message.createdAt,
                failed: entry.message.delivery == .failed, retryAt: entry.retryAt,
                attempts: entry.attempts > 0 ? entry.attempts : nil,
                serverWait: entry.retryAt == nil ? nil : serverUntil.map { _ in true },
                serverUntil: serverUntil.map(date), savedAt: savedAt, afterSeq: entry.afterSeq,
                searchUntil: entry.searchUntil, keptSince: entry.keptSince
            ).withFiles(entry.message.attachments, refused: entry.message.filesRefused)
        record.drafts = entry.drafts
        record.workspace = workspace(of: entry.channelID)
        record.picks = entry.picks
        record.isUnsent = isUnsent(record.clientMsgId, failed: record.failed)
        try write(record)
    }

    /// The channel's own server time, while it is ahead.
    private func serverTime(of channelID: String) -> ContinuousClock.Instant? {
        serverUntil[channelID].flatMap { $0 > clock.now ? $0 : nil }
    }

    /// What the server lets nothing of the channel go before: its own time or the shared limit.
    private func heldUntil(_ channelID: String) -> ContinuousClock.Instant? {
        [serverUntil[channelID], limitedUntil].compactMap { $0 }.filter { $0 > clock.now }.max()
    }

    private func restoreServerTime(_ date: Date, savedAt: Date?, of channelID: String) {
        let until = clock.now + Self.left(until: date, savedAt: savedAt, atMost: Self.longestWait)
        serverUntil[channelID] = max(until, serverUntil[channelID] ?? until)
    }

    /// [instant] of the pause clock as a time a later run can read.
    private func date(_ instant: ContinuousClock.Instant) -> Date {
        Date.now.addingTimeInterval(Self.seconds(instant - clock.now))
    }

    /// What is left until [date], from 0 to [atMost], and no more than was left at [savedAt].
    private static func left(until date: Date, savedAt: Date? = nil, atMost: Duration) -> Duration {
        let left = min(date.timeIntervalSinceNow, savedAt.map(date.timeIntervalSince) ?? .infinity)
        return min(.milliseconds((max(0, left) * 1000).rounded(.up)), atMost)
    }

    /// The user sent or retried a reply in a thread of the channel (UL-988).
    func noteWriting(in channelID: String) { writings[channelID, default: 0] += 1 }

    /// Marks a failed message of [channelID] "sending" again; false when it is not failed (already
    /// on its way), not of that channel or can never go out with its files. The app's own pause ends; the server's time still holds,
    /// shown as "sending", also across a restart (UL-823).
    func prepareRetry(_ clientMsgId: String, in channelID: String) -> Bool {
        guard
            let index = entries.firstIndex(where: {
                $0.channelID == channelID && $0.message.clientMsgId == clientMsgId && $0.message.delivery == .failed
                    && !$0.message.filesRefused
            })
        else { return false }
        writings[channelID, default: 0] += 1
        notePress(clientMsgId)
        // The user's own try starts a new count, for the whole channel.
        resetCount(channelID)
        waits.removeValue(forKey: channelID)?.task.cancel()
        entries[index].message.delivery = .sending
        entries[index].restored = false
        entries[index].writtenIn = nil
        entries[index].retryAt = nil
        // Those the app was to send again by itself go with it, in their place.
        rearm(channelID)
        // Not stored, it is only shown as failed again after a restart.
        try? save(entries[index])
        if let until = heldUntil(channelID) { pause(channelID, until: until) }
        return true
    }

    /// The channel starts a new count: after a success or a Retry. Also on the device, so a restart
    /// does not go on with the old one (UL-823).
    private func resetCount(_ channelID: String) {
        attempts[channelID] = nil
        for index in entries.indices where entries[index].channelID == channelID && entries[index].attempts > 0 {
            entries[index].attempts = 0
            try? save(entries[index])
        }
    }

    /// Removes a failed message of [channelID]: marked as never to be sent, then deleted, so either is
    /// enough. False when the device could do neither: it stays in sight, since it would be back after
    /// a restart, and is no longer sent by itself. If that last write fails as well, it is tried
    /// again (`retryNotes`); until then the record still holds its automatic retry, and after a restart the app
    /// may send it by itself (UL-823). Nothing on the device can stop that when no write works.
    @discardableResult
    func discard(_ clientMsgId: String, in channelID: String) -> Bool {
        guard
            let index = entries.firstIndex(where: {
                $0.channelID == channelID && $0.message.clientMsgId == clientMsgId && $0.message.delivery == .failed
            })
        else { return true }
        let marked = (try? revoke([clientMsgId])) != nil
        var deleted = true
        do { try storage?.delete(clientMsgId) } catch { deleted = false }
        guard marked || deleted else {
            // The user asked for it not to go: only a Retry sends it now.
            entries[index].retryAt = nil
            oweSave(clientMsgId, (try? save(entries[index])) == nil)
            dropIdlePause(channelID)
            return false
        }
        entries.remove(at: index)
        dropIdlePause(channelID)
        return true
    }

    /// Nothing is left that the channel's pause was for: what is written next does not wait for the
    /// app's backoff (UL-824). The server's time still holds: `sendAll` looks at it.
    private func dropIdlePause(_ channelID: String) {
        guard
            !entries.contains(where: {
                $0.channelID == channelID && ($0.message.delivery == .sending || $0.retryAt != nil)
            })
        else { return }
        waits.removeValue(forKey: channelID)?.task.cancel()
        resetCount(channelID)
    }

    /// Its record must say that it is not to be sent. [isOwed]: that could not be written now.
    func oweSave(_ clientMsgId: String, _ isOwed: Bool) {
        if isOwed { unsaved.insert(clientMsgId) } else { unsaved.remove(clientMsgId) }
    }

    /// Not deleted, and the device could not even note that it is not to be sent: if the app ends before it can,
    /// the old record decides after the restart.
    func mayStillGo(_ clientMsgId: String) -> Bool { unsaved.contains(clientMsgId) }

    private func revoke(_ clientMsgIds: Set<String>) throws {
        guard let storage else { return }
        struct Unreadable: Error {}
        // Writing would replace marks that could not be read.
        guard !marksUnreadable else { throw Unreadable() }
        try storage.mark(clientMsgIds, signIn: signIn)
    }

    /// The server has these messages. A record that can be neither deleted nor marked now is sent again
    /// after a restart, gets the same answer and goes then.
    func confirm(_ clientMsgIds: Set<String>, in channelID: String) {
        // The record may be all that says that its draft is sent.
        drafts.retry()
        remove { $0.channelID == channelID && clientMsgIds.contains($0.message.clientMsgId) }
        noteStored(clientMsgIds)
        dropIdlePause(channelID)
    }

    // MARK: what is told of a lost channel

    /// The person sent or retried it just now.
    func notePress(_ clientMsgId: String) { pressedAt[clientMsgId] = SavedOrder.next() }

    /// A request with it goes out.
    func noteAsked(_ clientMsgId: String) {
        asked.insert(clientMsgId)
        lost.noteAsked(clientMsgId)
    }

    /// That one failed. The channel may have been lost meanwhile.
    func noteFailed(_ clientMsgId: String, _ error: any Error) {
        asked.remove(clientMsgId)
        if error.mayHaveWorked { unclear.insert(clientMsgId) } else if !unclear.contains(clientMsgId) { lost.refuse(clientMsgId) }
    }

    private func noteStored(_ clientMsgIds: Set<String>) {
        asked.subtract(clientMsgIds)
        unclear.subtract(clientMsgIds)
        for id in clientMsgIds { pressedAt[id] = nil }
        lost.hear(clientMsgIds)
    }

    /// "Sending", it may go out before its record is written again.
    private func isUnsent(_ clientMsgId: String, failed: Bool) -> Bool? {
        failed && !unclear.contains(clientMsgId) && !asked.contains(clientMsgId) ? true : nil
    }

    /// The text of a body as it was typed.
    private static func readable(_ body: String, picks: [MentionPick], people: [MentionCandidate] = []) -> String {
        // The later of two entries of one person counts.
        decodeMentions(body, candidates: people + picks.map { MentionCandidate(userId: $0.userId, name: $0.label) }).text
    }

    /// Everything that is not sent in [channels], for telling the person. Before any of it is taken away.
    private func work(in channels: Set<String>) -> [LostWork] {
        var work: [LostWork] = []
        func add(_ id: String, _ body: String, _ picks: [MentionPick]?, files: Bool, _ channelID: String, _ rootID: String? = nil) {
            let text = Self.readable(body, picks: picks ?? [], people: feeds[channelID]?.feed?.knownPeople ?? [])
            work.append(
                LostWork(
                    text: LostText(
                        key: id, channelId: channelID, rootId: rootID, signIn: signIn, text: text, hasFiles: files,
                        mayBeSent: unclear.contains(id) || asked.contains(id)),
                    writtenAt: pressedAt[id] ?? 0))
        }
        for entry in entries where channels.contains(entry.channelID) {
            let message = entry.message
            add(message.clientMsgId, message.body, entry.picks, files: !message.attachments.isEmpty, entry.channelID)
        }
        for reply in replies.sorted(by: { $0.createdAt < $1.createdAt }) where channels.contains(reply.channelId) {
            add(reply.clientMsgId, reply.body, reply.picks, files: false, reply.channelId, reply.rootId)
        }
        for id in channels.sorted() {
            // Noted, and its record could not be read at the start: it goes too, maybe unseen.
            if let seen {
                let missing = notes.messages(of: id).subtracting(seen)
                let found = missing.isEmpty ? [] : storage?.load().filter { missing.contains($0.clientMsgId) } ?? []
                for record in found {
                    unclear.insert(record.clientMsgId)
                    add(record.clientMsgId, record.body, record.picks, files: !record.files.isEmpty, id, record.rootId)
                }
                for key in missing.subtracting(found.map(\.clientMsgId)) {
                    work.append(LostWork(text: LostText(key: key, channelId: id, signIn: signIn, text: "", isUnread: true)))
                }
            }
            // First: it reads the drafts once more.
            if drafts.hasUnread(in: id) {
                let text = LostText(key: UUID().uuidString, channelId: id, signIn: signIn, text: "", isUnread: true)
                work.append(LostWork(text: text))
            }
            let feed = feeds[id]?.feed
            let files = feed?.uploads.items ?? []
            var typed = drafts.work(in: id, signIn: signIn)
            if let first = files.first, let feed {
                let index = typed.firstIndex { $0.text.rootId == nil } ?? typed.endIndex
                if index == typed.endIndex {
                    let text = LostText(key: first.id.uuidString, channelId: id, signIn: signIn, text: "")
                    typed.append(LostWork(text: text, isDraft: true))
                }
                typed[index].text.hasFiles = true
                typed[index].writtenAt = max(typed[index].writtenAt, feed.uploads.attachedAt)
            }
            work += typed
            work += feed?.changes.unsaved(in: id, signIn: signIn).map { [$0] } ?? []
            for (_, composer) in (threadComposers[id] ?? [:]).sorted(by: { $0.key < $1.key }) {
                work += composer.unsavedEdit(signIn: signIn).map { [$0] } ?? []
            }
        }
        return work
    }

    /// Read late, the device names what this run took for waiting. Not what is told from memory only.
    private func takeTold() {
        let told = lost.found
        drafts.forget(told: told.subtracting(lost.notStored))
        let ids = Set(entries.map(\.message.clientMsgId)).union(replies.map(\.clientMsgId)).intersection(told)
        entries.removeAll { ids.contains($0.message.clientMsgId) }
        for composer in composers { for id in ids { composer.remove(id) } }
        untold.formUnion(ids)
    }

    /// The device has all that is told by now.
    private func forgetTold() {
        drafts.forgetSpared()
        guard !untold.isEmpty else { return }
        let ids = untold
        untold = []
        notes.lose([], owing: ids)
        notes.settle(erase(ids))
    }

    /// Channels the user was removed from: nothing written there comes back, even with the access,
    /// even if its record stays. Its messages are noted as owed first (UL-945), so also those of a note whose
    /// record cannot be read now, and each stays so until it is marked or deleted, whatever ends the app. If
    /// both fail, the record is stored as failed without an automatic retry (UL-823). Only if the notes and
    /// the record cannot be written either may it go out after a restart, once the access is back: nothing
    /// on the device can stop that when no write works. The server's time for the channel stays: it is not
    /// about these messages. The drafts there go too, those of threads included (UL-611).
    ///
    /// What goes is told (`LostTexts`, UL-1105), and that is stored first: from then on a start takes the records for
    /// forgotten. What the device cannot store now keeps its record until it can, as failed. [leftAt]: as in `LostTexts.add`.
    func forget(channels: Set<String>, leftAt: Int? = nil) {
        retryNotes()
        let notStored = lost.add(work(in: channels), leftAt: leftAt)
        drafts.forget(channels: channels, sparing: notStored)
        listed.subtract(channels)
        let replies = replies.filter { channels.contains($0.channelId) }
        for channelID in channels {
            endThreads(in: channelID)
            waits.removeValue(forKey: channelID)?.task.cancel()
            attempts[channelID] = nil
        }
        let gone = entries.filter { channels.contains($0.channelID) }
        let unsent = Set(gone.map(\.message.clientMsgId)).union(replies.map(\.clientMsgId))
        let all = channels.reduce(into: unsent) { $0.formUnion(notes.messages(of: $1)) }
        // Only the notes name these. What cannot be read now was told as deleted, and goes.
        let unseen = all.intersection(notStored).subtracting(unsent)
        let read = unseen.isEmpty ? [] : storage?.load().filter { unseen.contains($0.clientMsgId) } ?? []
        let untold = all.intersection(notStored).subtracting(unseen.subtracting(read.map(\.clientMsgId)))
        let lost = all.subtracting(untold)
        notes.lose(channels, owing: lost)
        guard !all.isEmpty else { return }
        self.untold.formUnion(untold)
        entries.removeAll { all.contains($0.message.clientMsgId) }
        let done = erase(lost)
        for var entry in gone where !done.contains(entry.message.clientMsgId) {
            entry.message.delivery = .failed
            entry.retryAt = nil
            // Its run of retries is over: what is written there later starts its own (UL-824).
            entry.attempts = 0
            layToRest(entry.message.clientMsgId) { try save(entry) }
        }
        for var reply in replies where !done.contains(reply.clientMsgId) {
            // Its own Retry only, as the messages above.
            (reply.failed, reply.refused) = (true, true)
            layToRest(reply.clientMsgId) { try store(reply) }
        }
        for var record in read {
            if Self.isResting(record) { resting.insert(record.clientMsgId) }
            (record.failed, record.retryAt, record.attempts) = (true, nil, nil)
            if record.rootId != nil { record.refused = true }
            layToRest(record.clientMsgId) { try store(record) }
        }
        notes.settle(done)
    }

    /// A full disk takes no "failed", and the record that it has may go out after a restart. Then it goes, told from memory.
    private func layToRest(_ clientMsgId: String, _ save: () throws -> Void) {
        if (try? save()) == nil, !resting.contains(clientMsgId) { try? storage?.delete(clientMsgId) }
    }

    /// Marks and deletes. Returns those of which the device did at least one.
    private func erase(_ clientMsgIds: Set<String>) -> Set<String> {
        guard !clientMsgIds.isEmpty else { return [] }
        let marked = (try? revoke(clientMsgIds)) != nil
        let deleted = clientMsgIds.filter { id in (try? storage?.delete(id)) != nil || storage == nil }
        return marked ? clientMsgIds : deleted
    }

    /// Once more what the device refused: noted messages as not sent, the notes, the deletions.
    ///
    /// Notes that could not be read are read again. If they still cannot be, they are given up once nothing
    /// they may name could go out by itself: every record was read, and each is stored as not sent. Until
    /// then they stay, and so every start shows what it finds as not sent, for its author to send.
    func retryNotes() {
        // The entries are gone then, but not because their messages were forgotten.
        guard !retired else { return }
        lost.expire()
        drafts.retry()
        unsaved = unsaved.filter { id in
            // As it is now, not to be sent.
            if let entry = entries.first(where: { $0.message.clientMsgId == id }) { return (try? save(entry)) == nil }
            if let composer = composers.first(where: { $0.records[id] != nil }) { return !composer.save(id) }
            return erase([id]).isEmpty
        }
        if notes.isUnreadable {
            notes.read()
            if notes.isUnreadable, seen == nil, unsaved.isEmpty { notes.replace() }
        }
        notes.write()
        guard !notes.owed.isEmpty else { return }
        // Learned of late, a message may be in sight again. One retried since is its author's.
        let retried = composers.reduce(into: Set(entries.filter { !$0.restored }.map(\.message.clientMsgId))) {
            $0.formUnion($1.records.keys.filter { [restored = $1.restored] in !restored.contains($0) })
        }
        let owed = notes.owed.subtracting(retried)
        entries.removeAll { owed.contains($0.message.clientMsgId) }
        for composer in composers { for id in owed { composer.remove(id) } }
        notes.settle(erase(owed).union(retried))
    }

    /// A read that has these channels, asked for at [askedAt] of `SavedOrder`. A note made later stays, and so
    /// does one whose leave is out. A message stays noted until the device has it as not sent: not when the
    /// write failed, nor when its record could not be read.
    func noteReadable(_ channels: Set<String>, askedAt: Int) {
        retryNotes()
        for id in channels where !notes.isLeaving(id) && notes.number(of: id).map({ $0 < askedAt }) ?? false {
            notes.end(id, except: notes.messages(of: id).filter { unsaved.contains($0) || seen?.contains($0) == false })
        }
    }

    /// [moment]: when it was pressed, of `SavedOrder`.
    func leaveBegan(_ channelID: String, at moment: Int = SavedOrder.next()) {
        let id = channelID.lowercased()
        retryNotes()
        lost.leaveBegan(id, at: moment)
        notes.leaveBegan(id, unsent: threadWork(in: id).unsent.union(messages(in: id).map(\.clientMsgId)))
    }

    /// A leave or a check only found what a removal has already emptied: nothing is left to ask about. What is here is
    /// newer and stays; it is never owed, not even until the next write, since the app may end in between. A noted message
    /// that is not here is one that the removal could not read.
    func foundRemoval(_ channelID: String) {
        let id = channelID.lowercased()
        let newer = threadWork(in: id).unsent.union(messages(in: id).map(\.clientMsgId))
        notes.lose([id], owing: notes.messages(of: id).subtracting(newer))
        retryNotes()
    }

    /// The leave pressed at [moment] is over. [readableAt]: when the read was asked for that has the group. [isLeft]: as in
    /// `LostTexts.leaveEnded`.
    func leaveEnded(_ channelID: String, at moment: Int = 0, isLeft: Bool = false, readableAt: Int?) {
        let id = channelID.lowercased()
        lost.leaveEnded(id, at: moment, isLeft: isLeft)
        let isOver = readableAt.flatMap { at in notes.number(of: id).map { $0 < at } } ?? false
        notes.leaveEnded(id)
        if isOver { noteReadable([id], askedAt: SavedOrder.next()) }
    }

    /// The channels with unsent messages. A draft in a thread not opened since the start is none: a stored draft is
    /// no reason to ask the server about a channel.
    var channels: Set<String> {
        Set(entries.map(\.channelID)).union(
            threadComposers.filter { id, composers in
                let open = drafts.replies(in: id).filter { composers[$0.key] != nil }
                return ThreadWork(composers, drafts: open) != ThreadWork()
            }.keys)
    }

    enum Reading: Equatable {
        case readable, lost, unclear, offline
        /// A 429, now or before: see `questionsHeldUntil`.
        case limited
    }

    /// What the server says of the channel itself. A 403 or 404 that does not name the channel is a proxy's, or
    /// about the account.
    func read(_ channelID: String) async -> Reading {
        if let until = questionsHeldUntil, until > clock.now { return .limited }
        do {
            _ = try await client.messagesList(path: .init(channelId: channelID), query: .init(limit: "1")).ok
            return .readable
        } catch {
            guard let api = error.apiError else { return error.isOffline ? .offline : .unclear }
            if api.status == 429 {
                questionsHeldUntil = max(clock.now + api.limitedFor, questionsHeldUntil ?? clock.now)
                return .limited
            }
            let isLost =
                (api.status == 404 && api.code == "channel.not_found")
                || (api.status == 403 && api.code?.hasPrefix("channel.") == true)
            return isLost ? .lost : .unclear
        }
    }

    private func remove(where gone: (Entry) -> Bool) {
        guard entries.contains(where: gone) else { return }
        for entry in entries where gone(entry) { storage?.drop(entry.message.clientMsgId, signIn: signIn) }
        entries.removeAll(where: gone)
    }

    /// Sends what an earlier run of the app left: every channel at once, each in its order, so a
    /// slow one holds up only itself (UL-822). A channel that was waiting goes on waiting, up to the
    /// time stored.
    func resume() {
        var channels: [String] = []
        for entry in entries where !channels.contains(entry.channelID) {
            if entry.message.delivery == .sending || entry.retryAt != nil { channels.append(entry.channelID) }
        }
        for channelID in channels {
            let counted = entries.filter { $0.channelID == channelID }.map(\.attempts).max() ?? 0
            // Not a message left to the user: its time holds only its own Retry.
            let channel = entries.filter {
                $0.channelID == channelID && ($0.message.delivery == .sending || $0.retryAt != nil)
            }
            if counted > 0 { attempts[channelID] = counted }
            // The app's own time, and the server's, which outlives a Retry (UL-823).
            let times =
                channel.compactMap { $0.retryAt.map { clock.now + Self.left(until: $0, atMost: Self.longestWait) } }
                + [serverTime(of: channelID)].compactMap { $0 }
            if let until = times.max() {
                pause(channelID, until: until)
            } else {
                startSending(in: channelID)
            }
        }
    }

    /// Does nothing while the channel waits: its pause ends by sending all of it, in order.
    @discardableResult
    func startSending(in channelID: String) -> Task<Void, Never> {
        if waits[channelID] != nil { return Task {} }
        // A running one takes what was added since.
        if let running = senders[channelID] { return running }
        let sender = Task { await sendAll(in: channelID) }
        senders[channelID] = sender
        return sender
    }

    /// A workspace is open again.
    func sendHeld() {
        guard !retired else { return }
        for channelID in held where !isHeld(channelID) {
            held.remove(channelID)
            startSending(in: channelID)
        }
        for (channelID, composers) in threadComposers where !isHeld(channelID) {
            for composer in composers.values { composer.noteWorkspaceBack() }
        }
    }

    /// Makes a request that may wait for a new token: right before each sending it is asked whether it may still leave.
    func sending<Answer: Sendable>(
        to channelID: String, _ request: @Sendable () async throws -> Answer
    ) async throws -> Answer {
        try await Departure.$mayLeave.withValue({ @MainActor [weak self] in self?.isHeld(channelID) != true }) {
            try await request()
        }
    }

    private func sendAll(in channelID: String) async {
        while waits[channelID] == nil,
            let entry = entries.first(where: { $0.channelID == channelID && $0.message.delivery == .sending })
        {
            let key = entry.message.clientMsgId
            guard !isHeld(channelID) else {
                held.insert(channelID)
                break
            }
            // The channel was lost after the press.
            if let feed = feeds[channelID]?.feed, !feed.canSend {
                fail { $0.channelID == channelID }
                continue
            }
            // The send limit is the user's; the channel may have a longer time of its own (UL-824). A
            // short one is waited out "sending"; a longer one shows the channel failed until then, with
            // Retry and Delete (UL-823).
            if let limit = heldUntil(channelID) {
                if limit - clock.now <= Self.waitInPlace {
                    await clock.pause(until: limit)
                    guard !retired else { return }
                } else {
                    // From here on it is this channel's too, also after a restart.
                    serverUntil[channelID] = limit
                    saveLimit()
                    fail(retryAt: date(limit), attempts: attempts[channelID, default: 0]) { $0.channelID == channelID }
                    pause(channelID, until: limit)
                }
                continue
            }
            let askedAt = SavedOrder.next()
            noteAsked(key)
            do {
                let files = entry.message.attachments.map(\.fileId)
                let stored = try await sending(to: channelID) { [client] in
                    try await client.messagesCreate(
                        path: .init(channelId: channelID),
                        body: .json(
                            .init(
                                attachmentIds: files.isEmpty ? nil : files, body: entry.message.body, clientMsgId: key))
                    ).created.body.json
                }
                guard !retired else {
                    // The session ended meanwhile, and the message must not wait as unsent.
                    storage?.drop(key, signIn: signIn)
                    noteStored([key])
                    onStoredLate?(key, channelID)
                    return
                }
                // A retry may have been pressed, or the message confirmed or forgotten, meanwhile.
                confirm([key], in: channelID)
                resetCount(channelID)
                // One that is not over came while this message was on its way: a reply met the limit.
                if let until = serverUntil[channelID], until <= clock.now {
                    serverUntil[channelID] = nil
                    saveLimit()
                }
                if let message = MessageFeed.message(stored) {
                    feeds[channelID]?.feed?.showStored(message, restored: entry.restored)
                }
            } catch {
                // Also when the sign-in is over: what is told of it may be more certain now.
                noteFailed(key, error)
                guard !retired else { return }
                // It has not left: the loop holds it, or sends it if the workspace is back.
                if error.isHeldBack { continue }
                noteRefusal(error, askedAt: askedAt, in: channelID)
                let status = error.apiError?.status
                let refused = status.map(Self.refusals.contains) ?? false
                // The server's own wait, whatever became of this message meanwhile, as long as the sign-in
                // is the same (UL-823). A refusal is about its message only. This channel's backoff is no
                // reason for the others to wait.
                if !refused, let api = error.apiError { noteServersTime(api, in: channelID) }
                // Forgotten or confirmed meanwhile: the answer says nothing else about what waits now.
                guard entries.contains(where: { $0.message.clientMsgId == key && $0.message.delivery == .sending })
                else { continue }
                if refused {
                    if error.apiError?.code == Self.filesRefusedCode,
                        let index = entries.firstIndex(where: { $0.message.clientMsgId == key })
                    {
                        entries[index].message.filesRefused = !entry.message.attachments.isEmpty
                    }
                    fail { $0.message.clientMsgId == key }
                    continue
                }
                let tries = attempts[channelID, default: 0] + 1
                attempts[channelID] = tries
                let wait = tries < Self.maxAttempts ? Self.wait(after: error, attempt: tries) : nil
                if let wait, status == 429, wait <= Self.waitInPlace {
                    // Still "sending", and stored, so a restart waits and counts too (UL-823).
                    let until = clock.now + wait
                    for index in entries.indices
                    where entries[index].channelID == channelID && entries[index].message.delivery == .sending {
                        (entries[index].retryAt, entries[index].attempts) = (date(until), tries)
                        try? save(entries[index])
                    }
                    await clock.pause(until: until)
                    guard !retired else { return }
                    continue
                }
                // Those behind it must not overtake it.
                if let wait {
                    let retryAt = Date.now.addingTimeInterval(Self.seconds(wait))
                    fail(retryAt: retryAt, attempts: tries) { $0.channelID == channelID }
                    pause(channelID, until: clock.now + wait)
                } else {
                    attempts[channelID] = nil
                    fail { $0.channelID == channelID }
                }
            }
        }
        senders[channelID] = nil
    }

    /// Messages of a session the server ended may be stored there with the answer lost: then they are not
    /// unsent (UL-875). The newest page shows only a recent one, so the messages since each was written
    /// are read, up to the end of that session. Sends nothing. Called with every profile answer, so what
    /// failed or is not finished goes on then.
    func findStored() {
        guard !retired, search == nil, entries.contains(where: Self.sought) else { return }
        search = Task {
            var channels: [String] = []
            for entry in entries where Self.sought(entry) && !channels.contains(entry.channelID) {
                channels.append(entry.channelID)
            }
            var connected = true
            for channelID in channels where connected { connected = await findStored(in: channelID) }
            search = nil
        }
    }

    /// The channels with a message kept for its author for as long as unseen ones are. If the channel is
    /// lost nobody can see it there, so the server is asked also while no list says that anything is missing.
    var overdueChannels: Set<String> {
        func isOverdue(_ keptSince: Date?) -> Bool {
            keptSince.map { -$0.timeIntervalSinceNow >= Self.keptFor } ?? false
        }
        return Set(entries.filter { isOverdue($0.keptSince) }.map(\.channelID))
            .union(replies.filter { isOverdue($0.keptSince) }.map(\.channelId))
    }

    private static func sought(_ entry: Entry) -> Bool { entry.searchUntil != nil && entry.afterSeq != nil }

    /// False: no connection now, for the other channels neither, or the sign-in is over.
    private func findStored(in channelID: String) async -> Bool {
        for _ in 0..<Self.searchPages {
            let open = entries.filter { $0.channelID == channelID && Self.sought($0) }
            guard let from = open.compactMap(\.afterSeq).min(), let until = open.compactMap(\.searchUntil).max()
            else { return true }
            let askedAt = SavedOrder.next()
            do {
                let page = try await client.messagesList(
                    path: .init(channelId: channelID),
                    query: .init(afterSeq: String(from), limit: String(Self.searchPageSize))
                ).ok.body.json
                guard !retired else { return false }
                let own = page.messages.filter { $0.authorId.caseInsensitiveCompare(accountID) == .orderedSame }
                confirm(Set(own.map { $0.clientMsgId.lowercased() }), in: channelID)
                let last = page.messages.last
                let read = max(from, last.flatMap { Int64($0.seq) } ?? from)
                let over = !page.hasMore || read == from || last.map { $0.createdAt > until } ?? true
                let asked = Set(open.map(\.message.clientMsgId))
                for index in entries.indices where asked.contains(entries[index].message.clientMsgId) {
                    entries[index].afterSeq = max(read, entries[index].afterSeq ?? read)
                    if over { entries[index].searchUntil = nil }
                    // Not stored, it is looked for again after a restart.
                    try? save(entries[index])
                }
                if over { return true }
            } catch {
                noteRefusal(error, askedAt: askedAt, in: channelID)
                // A refusal or a server error in this channel says nothing about the others.
                return !retired && error.apiError?.status != nil
            }
        }
        return true
    }

    /// The answer to a request about the channel that was asked for at [moment], also of a thread's.
    func noteRefusal(_ error: any Error, askedAt moment: Int, in channelID: String) {
        guard MessageFeed.closesChannel(error) else { return }
        // Without a directory (tests, previews) there is one feed.
        if let onRefused { onRefused(channelID, moment) } else { feeds[channelID]?.feed?.noteRefused(askedAt: moment) }
    }

    /// How long to wait before attempt [attempt] + 1: the backoff, or what the server asked for if
    /// that is longer. nil: longer than the app waits by itself.
    static func wait(after error: any Error, attempt: Int) -> Duration? {
        let backoff = firstBackoff * (1 << (attempt - 1))
        guard let asked = error.apiError?.retryAfter else { return backoff }
        let wait = Duration.milliseconds((min(asked, 1e9) * 1000).rounded(.up))
        return wait <= longestWait ? max(wait, backoff) : nil
    }

    private static func seconds(_ duration: Duration) -> Double {
        Double(duration.components.seconds) + Double(duration.components.attoseconds) / 1e18
    }

    /// What an answer that is no refusal says about the time. A 429 that names none holds for a short one
    /// (`APIError.limitedFor`), or everything else would go on asking.
    private func noteServersTime(_ api: APIError, in channelID: String) {
        let isLimit = api.status == 429
        guard let asked = isLimit ? Self.seconds(api.limitedFor) : api.retryAfter else { return }
        hold(channelID, for: asked, everyone: isLimit)
    }

    /// The channel waits for [asked], up to a day; after a 429 [everyone] does, at most `sharedHold`.
    /// Stored apart from the messages, for a restart.
    private func hold(_ channelID: String, for asked: Double, everyone: Bool) {
        let asked = Duration.milliseconds((min(asked, 1e9) * 1000).rounded(.up))
        let own = clock.now + min(asked, Self.longestWait)
        serverUntil[channelID] = max(own, serverUntil[channelID] ?? own)
        if everyone {
            let shared = clock.now + min(asked, Self.sharedHold)
            limitedUntil = max(shared, limitedUntil ?? shared)
        }
        saveLimit()
    }

    /// The shared limit and the times of the channels, as far as they are ahead.
    private func saveLimit() {
        let savedAt = Date.now
        let channels = serverUntil.filter { $0.value > clock.now }.mapValues(date)
        try? storage?.saveLimit(
            SendLimit(signIn: signIn, until: limitedUntil.map(date) ?? savedAt, channels: channels, savedAt: savedAt))
    }

    /// One pause per channel; a later one never ends it sooner.
    private func pause(_ channelID: String, until: ContinuousClock.Instant) {
        var deadline = until
        if let current = waits[channelID] {
            deadline = max(deadline, current.deadline)
            current.task.cancel()
        }
        let task = Task { [weak self, clock] in
            await clock.pause(until: deadline)
            guard !Task.isCancelled else { return }
            self?.endPause(channelID)
        }
        waits[channelID] = Wait(task: task, deadline: deadline)
    }

    private func endPause(_ channelID: String) {
        waits[channelID] = nil
        guard !retired else { return }
        rearm(channelID)
        startSending(in: channelID)
    }

    /// What failed for the network or the server is "sending" again, in its place.
    private func rearm(_ channelID: String) {
        for index in entries.indices
        where entries[index].channelID == channelID && entries[index].retryAt != nil
            && entries[index].message.delivery == .failed
        {
            entries[index].message.delivery = .sending
            entries[index].retryAt = nil
            try? save(entries[index])
        }
    }

    private func fail(retryAt: Date? = nil, attempts: Int = 0, where failed: (Entry) -> Bool) {
        for index in entries.indices where entries[index].message.delivery == .sending && failed(entries[index]) {
            entries[index].message.delivery = .failed
            (entries[index].retryAt, entries[index].attempts) = (retryAt, attempts)
            // Not stored, it is sent once more after a restart.
            try? save(entries[index])
        }
    }

    /// The sign-in is over: nothing more is sent, shown or written. `SessionStore` sees to the records.
    /// The files in the composers end at once too, before their feeds do. [awaitingAnswers]: a request on
    /// its way is not cancelled, since its answer says whether the message is still unsent (UL-875).
    ///
    /// Returns what is told of lost channels and could not be stored.
    @discardableResult
    func retire(awaitingAnswers: Bool = false) -> [LostText] {
        let notStored = lost.retire()
        retired = true
        for channelID in threadComposers.keys { endThreads(in: channelID, cancelling: !awaitingAnswers) }
        notes.retire()
        drafts.retire()
        for open in feeds.values { open.feed?.uploads.retire() }
        entries = []
        search?.cancel()
        if !awaitingAnswers { for sender in senders.values { sender.cancel() } }
        senders = [:]
        for wait in waits.values { wait.task.cancel() }
        waits = [:]
        return notStored
    }
}
