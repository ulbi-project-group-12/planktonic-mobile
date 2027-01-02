import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// One message as the feed shows it: stored on the server, or still in this device's outbox.
public struct FeedMessage: Equatable, Identifiable, Sendable {
    public enum Delivery: Equatable, Sendable {
        /// Stored: the server answered.
        case sent
        /// In the outbox, the request is out.
        case sending
        /// In the outbox, the last attempt failed; a retry sends the same `clientMsgId`.
        case failed
    }

    /// The server id once stored; the `clientMsgId` while in the outbox.
    public let id: String
    public let clientMsgId: String
    /// The channel sequence number; nil in the outbox.
    public let seq: Int64?
    public let authorId: String
    public let body: String
    public let createdAt: Date
    public let editedAt: Date?
    public let deletedAt: Date?
    public let deletedByModerator: Bool
    public var delivery: Delivery
    /// In the outbox, failed: the server will never take it with its files (UL-614). It can only be
    /// deleted.
    public internal(set) var filesRefused = false
    /// The server's version (1 and up, +1 per edit and on deletion); 0 in the outbox. A merge
    /// keeps the higher one, so a page fetched before an edit cannot undo it.
    public let version: Int
    /// The body parsed once, not on every redraw of the row.
    public let markdown: MessageMarkdown
    /// Files sent with the message, in the server's order.
    public let attachments: [FeedAttachment]
    /// Its thread, once somebody replied (UL-599). Only a history read and `thread:reply:new` bring it:
    /// nil in any other copy means "not told", never "no replies".
    public internal(set) var thread: ThreadSummary?
    /// The original a forwarded copy quotes (UL-607); [body] is then the note. Every copy of the message
    /// carries it, and it never changes. Nil for a deleted one.
    public let forwarded: ForwardedOriginal?

    /// The body, or for a forwarded copy without a note the original's: what a one-line preview shows.
    public var previewBody: String {
        body.allSatisfy(\.isWhitespace) ? forwarded?.body ?? body : body
    }

    public init(
        id: String, clientMsgId: String, seq: Int64?, authorId: String, body: String, createdAt: Date,
        editedAt: Date? = nil, deletedAt: Date? = nil, deletedByModerator: Bool = false,
        delivery: Delivery = .sent, version: Int = 0, attachments: [FeedAttachment] = [],
        thread: ThreadSummary? = nil, forwarded: ForwardedOriginal? = nil
    ) {
        self.init(
            id: id, clientMsgId: clientMsgId, seq: seq, authorId: authorId, body: body, createdAt: createdAt,
            editedAt: editedAt, deletedAt: deletedAt, deletedByModerator: deletedByModerator, delivery: delivery,
            version: version, attachments: attachments, thread: thread, forwarded: forwarded,
            markdown: MessageMarkdown(deletedAt == nil ? body : ""))
    }

    private init(
        id: String, clientMsgId: String, seq: Int64?, authorId: String, body: String, createdAt: Date,
        editedAt: Date?, deletedAt: Date?, deletedByModerator: Bool, delivery: Delivery, version: Int,
        attachments: [FeedAttachment], thread: ThreadSummary?, forwarded: ForwardedOriginal?,
        markdown: MessageMarkdown
    ) {
        self.id = id
        self.clientMsgId = clientMsgId
        self.seq = seq
        self.authorId = authorId
        self.body = body
        self.createdAt = createdAt
        self.editedAt = editedAt
        self.deletedAt = deletedAt
        self.deletedByModerator = deletedByModerator
        self.delivery = delivery
        self.version = version
        self.attachments = attachments
        self.thread = thread
        self.forwarded = deletedAt == nil ? forwarded : nil
        self.markdown = markdown
    }

    /// Not stored on the server yet. No link can be signed for its files, so the row only names them.
    public var isUnsent: Bool { seq == nil }

    /// The row while the user's own edit has no answer (UL-507).
    func changing(body: String, markdown: MessageMarkdown) -> FeedMessage {
        FeedMessage(
            id: id, clientMsgId: clientMsgId, seq: seq, authorId: authorId, body: body, createdAt: createdAt,
            editedAt: editedAt, deletedAt: deletedAt, deletedByModerator: deletedByModerator, delivery: .sending,
            version: version, attachments: attachments, thread: thread, forwarded: forwarded, markdown: markdown)
    }

    /// The row while the user's own deletion has no answer.
    func deleted(at date: Date, byModerator: Bool) -> FeedMessage {
        FeedMessage(
            id: id, clientMsgId: clientMsgId, seq: seq, authorId: authorId, body: "", createdAt: createdAt,
            editedAt: editedAt, deletedAt: date, deletedByModerator: byModerator, delivery: .sending,
            version: version, attachments: attachments, thread: thread, forwarded: forwarded,
            markdown: MessageMarkdown(""))
    }

    /// The same message with another attachment list; delivery is this device's state, not part
    /// of the server copy, so it carries over.
    public func replacingAttachments(_ attachments: [FeedAttachment]) -> FeedMessage {
        let copy = FeedMessage(
            id: id, clientMsgId: clientMsgId, seq: seq, authorId: authorId, body: body,
            createdAt: createdAt, editedAt: editedAt, deletedAt: deletedAt,
            deletedByModerator: deletedByModerator, delivery: delivery, version: version,
            attachments: attachments, thread: thread, forwarded: forwarded)
        return copy
    }

    /// The copy to keep of this one, just read or heard, and the one already [held]. The higher version
    /// wins and a tombstone is final; of equal copies this one stays. The thread summary goes by its own
    /// rule, whichever copy wins.
    func replacing(_ held: FeedMessage?) -> FeedMessage {
        guard let held else { return self }
        let stale = held.version > version || (held.deletedAt != nil && deletedAt == nil)
        var kept = stale ? held : self
        kept.thread = ThreadSummary.newer(thread, than: held.thread)
        return kept
    }
}

/// A channel's feed (UL-505): the newest page, older pages on scrolling up (`beforeSeq`), and an
/// optimistic outbox. A message shows at once as "sending" and counts as sent only when the
/// server answers; a failed one stays in the outbox and is retried with the same `clientMsgId`,
/// so the server never stores it twice (the POST is idempotent on it).
///
/// The outbox is this channel's part of the sign-in's `Outbox`, which stores and sends it (UL-809).
/// So does the draft (`DraftStore`, UL-611): it outlives the feed, which ends with its workspace.
@MainActor
@Observable
public final class MessageFeed: ComposerDraft {
    /// Stored messages, oldest first, by `seq`.
    public private(set) var messages: [FeedMessage] = []
    /// The outbox, in the order written.
    public var outbox: [FeedMessage] { retired ? [] : unsent.messages(in: channelID) }
    /// Older messages exist before the first one shown.
    public private(set) var hasOlder = false
    /// The feed is a window in the middle of the history: newer messages exist after its last one.
    public private(set) var hasNewer = false {
        didSet { if !hasNewer { beganShort = false } }
    }
    public private(set) var loadedOnce = false
    public private(set) var loadingOlder = false
    public private(set) var loadingNewer = false
    /// The last attempt at an older page failed: the feed offers to try again.
    public private(set) var olderFailed = false
    /// The last attempt at a newer page failed (window mode).
    public private(set) var newerFailed = false
    public private(set) var loadFailure: WorkspaceFailure?
    /// The first seq unread when this visit opened, frozen while reading moves the pointer.
    public private(set) var firstUnreadSeq: Int64?
    /// Where a shared jump-to-seq opened the feed; the view scrolls there when [jumpToken] changes.
    /// nil: to the newest row.
    public private(set) var jumpSeq: Int64?
    public private(set) var jumpToken = 0
    /// Live arrivals kept out of a middle-of-history window.
    public private(set) var newBelowCount = 0
    /// The reader is at the newest row shown, so the next one is scrolled to instead of counted.
    /// It stays true while a new row is on its way to the screen, and ends when the newest row
    /// leaves the screen or another part of the history takes its place. With several screens it is
    /// true while one of them is there; `followsEnd(on:)` tells which.
    public private(set) var followsEnd = true {
        didSet { if !followsEnd { scrolledUp = [] } }
    }
    /// While another screen is at the end: those whose reader is not.
    @ObservationIgnored private var scrolledUp: Set<ReadingScreen> = []
    /// Where the history was last put by a jump or a forward page: rows up to here are no arrivals.
    public private(set) var arrivalBaseline = FeedArrivals.Baseline(token: 0, seq: nil)
    /// How far this device knows the channel is read on the server; nil while the lists have not said.
    public private(set) var lastReadSeq: Int64?
    /// The server/list counters of the same state. They are counts, never seq distances.
    public private(set) var unreadCount = 0
    public private(set) var mentionCount = 0
    /// How far this visit has read contiguously, before the server confirms the mark.
    public private(set) var readThroughSeq: Int64 = 0
    /// Confirmed rows on screen right now. The first one locates the reader for the unread bar.
    public private(set) var visibleSeqs: Set<Int64> = []
    /// Names by user id (the channel's members), for the author line.
    public var names: [String: String] { isClosed ? [:] : knownNames }
    private var knownNames: [String: String] = [:]
    /// What is typed in the composer, kept across a layout switch or a trip to another channel.
    public var draft: String {
        get { retired ? "" : unsent.drafts.text(at: place) }
        set { if !retired { unsent.drafts.setText(newValue, at: place) } }
    }
    /// The mentions picked from the `@` suggestions while this draft was written (UL-595). Only
    /// these labels encode on send; a hand-typed look-alike stays text.
    public var mentionPicks: [MentionPick] {
        get { retired ? [] : unsent.drafts.picks(at: place) }
        set { if !retired { unsent.drafts.setPicks(newValue, at: place) } }
    }
    private var place: DraftPlace { DraftPlace(channelID: channelID) }

    public let channelID: String
    /// The channel's pins, loaded beside the feed so the rows can carry their marks.
    public let pins: ChannelPins
    /// The user's own saved marks for this channel (UL-250).
    public let saved: ChannelSavedMessages
    /// The reactions of the messages (UL-601).
    public let reactions: ChannelReactions
    /// The tasks made from the messages (UL-642).
    let tasks: ChannelTasks
    /// Who types here, and what the server is told of the user's typing (UL-986).
    let typing: ChannelTyping
    /// The user's edits and deletions of stored messages, and the open editor (UL-507).
    public let changes: MessageChanges
    /// The files attached in the composer (UL-614), kept like the draft.
    public let uploads: AttachmentUploads
    /// The threads some window shows (UL-599), by root id. They end with the feed.
    public private(set) var threads: [String: ThreadStore] = [:]
    /// What the reader writes in the threads (UL-988), by root id. The outbox keeps it, also while another
    /// workspace is open.
    public var threadComposers: [String: ThreadComposer] { retired ? [:] : unsent.threadComposers[channelID] ?? [:] }
    /// Set by the directory, which knows it from the lists.
    @ObservationIgnored var isArchived: @MainActor () -> Bool = { false }
    /// The same: the channel is one where the reader may react.
    @ObservationIgnored var allowsReactions: @MainActor () -> Bool = { true }
    /// Which thread each window shows.
    @ObservationIgnored private var shownThreads: [UUID: String] = [:]
    /// The unsent messages of the sign-in, this channel's among them.
    let unsent: Outbox
    /// The load that a stored message of this device asked for.
    @ObservationIgnored private(set) var followUp: Task<Void, Never>?
    private let authorID: String
    private let workspaceSlug: String
    private let client: Client
    /// A DM or group: its people's names came with the conversation list, and the members
    /// endpoint (project channels only) is not asked.
    private let isConversation: Bool
    private let groupConversation: Bool
    /// The channel roster in the server's order, for suggestion labels and ordering.
    private var roster: [MentionCandidate] = []
    private var namesRequested = false
    private(set) var namesAreOut = false
    /// A refusal of the workspace took them, and no read has brought them since: one that fails is asked for again by whatever
    /// reads next.
    private var namesTaken = false
    private var namesTries = RefusedTries()
    /// Bumped when the shown history is replaced: an older page asked for before is dropped.
    private var historyGeneration = 0
    /// Live edits and deletions of messages not shown yet, kept so a page on its way (read
    /// before the change) cannot bring the old copy back. Applied when that id arrives.
    private var pendingChanges: [String: FeedMessage] = [:]
    /// The newest copies of the messages a sheet was opened over (UL-607): the shown rows may go elsewhere,
    /// and a deletion must still reach the sheet. Kept as long as the feed.
    private var held: [String: FeedMessage] = [:]

    func hold(_ message: FeedMessage) { held[message.id] = message.replacing(held[message.id]) }

    func heldCopy(id: String) -> FeedMessage? { held[id] }

    private func updateHeld(_ message: FeedMessage) {
        if held[message.id] != nil { hold(message) }
    }

    /// The same for the summaries of `thread:reply:new`: a page read before the reply counts less.
    private var pendingSummaries: [String: ThreadSummary] = [:]
    /// Of each of the two. Smaller in tests.
    @ObservationIgnored var pendingChangesLimit = 500
    /// `file:ready` settlements, remembered by file id because the worker can finish before the
    /// row carrying the attachment arrives (UL-616). Bounded like pendingChanges.
    private var attachmentSettlements = AttachmentSettlementMemory(limit: 500)
    /// Images a page showed settled: an older page that answers later still says PENDING. Apart from
    /// the events, so a long history cannot push out one whose message is still on its way.
    private var pageSettlements = AttachmentSettlementMemory(limit: 1000)
    private var readTracker: ChannelReadTracker?
    /// The screens that show this feed, in one window or several, and whether the reader sees it there.
    @ObservationIgnored private(set) var readingScreens: [ReadingScreen: Bool] = [:]
    /// The stored rows each of them shows. They can come before the screen says whether it is read.
    @ObservationIgnored private var screenRows: [ReadingScreen: Set<Int64>] = [:]
    /// The rows on a screen where the reader sees them: only these can become read.
    @ObservationIgnored private var seenRows: Set<Int64> = []
    /// The reader sees the feed on one of them. Before the first row or screen it counts as seen.
    private var readingActive = true
    private var highestArrivalSeq: Int64?
    private var missedArrivalSeq: Int64?
    /// A message the reader set out for and has not reached.
    private struct Destination {
        let seq: Int64
        /// The navigation whose window is on its way, or whose target past that window is. Any newer
        /// navigation takes its place.
        var load: Int?
        /// It opens the visit and has a page, but not the target yet: still looking for it, or that
        /// failed. A reconnect goes on with it, unless the reader has gone on by themself.
        var incomplete = false
        /// The last try got no page or no target. The reader decides about the next one.
        var failed = false
        /// What the reader wrote after they set out: once stored, it leads to the live end.
        var written: Set<String> = []
    }
    /// The one owner of the reader's navigation to a message, kept until it is reached or a newer
    /// action of the reader ends it (`endDestination`): another jump, a scroll they chose, a message
    /// written later, "OK" on the failure, leaving the channel. A rotation and the feed's own loads do
    /// not end it.
    private var destination: Destination?
    private var windowLoadInProgress: Bool { destination?.load == historyGeneration }
    /// The newest position proven to exist: pages, own sends, live events, the server's counts. It
    /// stays when a jump replaces the rows, and "Mark all read" goes no further than it was when
    /// pressed. 0: nothing is known.
    private var provenEnd: Int64 = 0
    /// What the server has counted. A press of "Mark all read" may go as far as that proves, past
    /// `provenEnd` when the reader's own messages lie between.
    private var provenUnread = ProvenUnread()
    /// The number of the last press of "Mark all read"; a refusal takes one too, and so ends the press.
    private var presses = 0
    /// How often the reader left the channel: what a press left is told to the visit it was made in.
    private var leaves = 0
    /// "Mark all read" left something unread: the bar stays until that is read too, even when it lies
    /// below the rows shown.
    private var markAllLeftSome = false
    /// A position that only the lookup of a press told of, while the count is 0: the next list says
    /// whether it is unread.
    private var uncountedEnd: Int64?
    /// Messages of other people read here that the server's count still has.
    private var unconfirmedReads = 0
    /// The server refused this channel (403, 404), and has not let the reader in since.
    private(set) var accessRefused = false
    /// The weightiest request refused since the channel was last let in.
    @ObservationIgnored private var refusedRequest = RefusedRequest.part
    /// When the newest read of the channel that succeeded was asked for (`SavedOrder`).
    @ObservationIgnored private(set) var grantedAt = 0
    /// When the last refusal was heard, not when its request went out: the server may have answered one that was asked
    /// for later before the access was lost.
    @ObservationIgnored private var refusedAt = 0
    /// Whether the reader was removed from the channel, or left it. The directory knows.
    @ObservationIgnored var isRemoved: @MainActor () -> Bool = { false }
    /// Told when the server refuses the channel, and when it lets the reader in again.
    /// [asked]: when the refused request went out.
    @ObservationIgnored var onRefused: @MainActor ((asked: Int, heard: Int)?) -> Void = { _ in }
    /// Told when the server refuses the channel to a request of this feed after the feed was over.
    @ObservationIgnored var onRefusedLate: @MainActor (_ askedAt: Int) -> Void = { _ in }
    /// How often the channel was closed: what stood over the rows before is gone (`ChannelBound`).
    private(set) var closings = 0
    private struct Place {
        /// The row on top; for a reader at the end the last one.
        let seq: Int64
        var atEnd = false
    }
    private struct Places {
        /// Where the reader was when the channel closed, unless the screen followed the end in sight.
        var held: Place?
        /// The same as something came over the screen. A thread on a phone takes the rows away with it, so a
        /// refusal that comes then finds none.
        var covered: Place?
    }
    @ObservationIgnored private var places: [ReadingScreen: Places] = [:]
    /// Signed out, another workspace, or access lost: this feed sends and applies no marks.
    private var retired = false
    /// False while the lists do not name the channel: nothing is sent or marked, and the draft and
    /// the outbox wait for it to come back.
    private var available = true
    /// Outbox rows on screen; stored ones are in `visibleSeqs`.
    private var visibleOutbox: [ReadingScreen: Set<String>] = [:]
    /// Bumped by every catch-up. A page asked for before one can miss messages whose events were lost.
    private var catchUps = 0
    /// Loads at the newer end under way. Each looks for missed messages when it ends.
    private var endLoads = 0
    /// Screens showing this feed. Two overlap for a moment when the layout switches.
    private var visits = 0
    var isOnScreen: Bool { visits > 0 }
    /// The screens of the open visits, and with false those that went while the channel stayed open.
    @ObservationIgnored private var visitors: [ReadingScreen: Bool] = [:]
    /// What came while no screen showed the feed, for a return that opens nothing anew: the channel was
    /// listed again, the lists were read again.
    private var unseen = (resumed: false, lists: false)
    /// `visits` counts open ones only, so it cannot tell a return from the first visit.
    private var visitedBefore = false
    /// Events went past this feed, and no page has made up for them yet.
    private var behind = false
    /// How many times changes may have gone past this feed: the channel came back to the lists, the
    /// socket connected again, the server refused the channel, or more changes came than
    /// `pendingChanges` holds.
    private var returns = 0
    /// The returns of the socket and of the channel alone: `returns` also counts forgotten changes.
    @ObservationIgnored private var accessChanges = 0
    /// Loaded rows read before the last return: an edit or a deletion since may not have come here.
    private var unverified: Set<Int64> = []
    /// The socket is down: its next connection asks for the rows that wait.
    private var verificationPaused = false
    var unverifiedSeqsForTests: Set<Int64> { unverified }
    private var verification: Task<Void, Never>?
    /// The pause after its next failure. Kept when it only makes way for another load.
    private var verificationPause = MessageFeed.firstEndPause
    private var attachmentSettling: Task<Void, Never>?
    /// Page re-reads caused by one file, remembered across merges so a chatty channel cannot
    /// restart them forever. A reconnect or a later visit can add one small round, to a hard cap.
    private var attachmentSettleAttempts: [String: Int] = [:]
    private var attachmentSettleBudgets: [String: Int] = [:]
    private var serverCounts = 0
    private var answeredQuestion: EndQuestion?
    private var endCheck: Task<Void, Never>?
    private var endPause = MessageFeed.firstEndPause
    private var endAskedAt: ContinuousClock.Instant?
    private let readPause: Duration
    private let clock: any PauseClock
    private let eventClock: @MainActor () -> Int
    private let onRead: @MainActor (ChannelUnread, _ requestedAt: Int) -> Void
    private let onDoubt: @MainActor (_ newest: Int64?) -> Void
    private let onChanged: @MainActor (FeedMessage) -> Void

    public init(
        client: Client, workspaceSlug: String, channelID: String, authorID: String,
        conversationNames: [String: String]? = nil, conversationMembers: [MentionCandidate]? = nil,
        conversationIsGroup: Bool = false, unread: ChannelUnread? = nil, provenEnd: Int64? = nil,
        saved: ChannelSavedMessages? = nil, outbox: Outbox? = nil, uploads: UploadSupport = UploadSupport(),
        tasks: TaskLedger? = nil, readPause: Duration = .seconds(1),
        clock: any PauseClock = SystemPauseClock(),
        eventClock: @escaping @MainActor () -> Int = { 0 },
        onRead: @escaping @MainActor (ChannelUnread, _ requestedAt: Int) -> Void = { _, _ in },
        onDoubt: @escaping @MainActor (_ newest: Int64?) -> Void = { _ in },
        onChanged: @escaping @MainActor (FeedMessage) -> Void = { _ in }
    ) {
        self.client = client
        self.workspaceSlug = workspaceSlug
        self.channelID = channelID
        self.authorID = authorID
        pins = ChannelPins(client: client, channelID: channelID, clock: clock)
        self.saved = saved ?? ChannelSavedMessages(client: client, channelID: channelID)
        reactions = ChannelReactions(client: client, channelID: channelID, readerID: authorID)
        self.tasks = ChannelTasks(ledger: tasks ?? TaskLedger())
        typing = ChannelTyping(clock: clock)
        unsent = outbox ?? Outbox(client: client, accountID: authorID)
        self.uploads = AttachmentUploads(client: client, channelID: channelID, support: uploads, clock: clock)
        changes = MessageChanges(
            client: client, workspaceSlug: workspaceSlug, channelID: channelID, authorID: authorID,
            isConversation: conversationNames != nil)
        isConversation = conversationNames != nil
        groupConversation = conversationIsGroup
        knownNames = conversationNames ?? [:]
        roster = conversationMembers ?? (conversationNames ?? [:])
            .map { MentionCandidate(userId: $0.key, name: $0.value) }
            .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        lastReadSeq = unread?.lastReadSeq
        unreadCount = unread?.unreadCount ?? 0
        mentionCount = unread?.mentionCount ?? 0
        readThroughSeq = unread?.lastReadSeq ?? 0
        // So many unread messages need as many positions above the pointer. That holds for a count
        // the server named; the directory's own can be too high, so it says what is proven.
        provenUnread = unread.map { ProvenUnread(pointer: $0.lastReadSeq, count: $0.unreadCount) } ?? ProvenUnread()
        self.provenEnd = provenEnd ?? unread.map { $0.lastReadSeq + Int64($0.unreadCount) } ?? 0
        self.readPause = readPause
        self.clock = clock
        self.eventClock = eventClock
        self.onRead = onRead
        self.onDoubt = onDoubt
        self.onChanged = onChanged
        readTracker = makeReadTracker()
        pins.attach(to: self, pause: unsent.pinsPause)
        self.saved.attach(to: self)
        unsent.attach(self)
        changes.target = self
        changes.lost = unsent.lost
        reactions.feed = self
        self.tasks.feed = self
    }

    /// The channel is closed to the reader: the server refused it, or they were removed. Nothing of it is
    /// shown, neither messages nor names, until a read asked for later succeeds. The rows, the unsent
    /// messages and the draft stay here for that; only a removal ends them.
    public var isClosed: Bool { accessRefused || isRemoved() }

    /// What may stand over the rows now; nil: nothing may.
    fileprivate var opening: Int? { isClosed || retired ? nil : closings }

    /// Everything to show, oldest first: the stored messages, with the user's own changes over them,
    /// then the outbox. Nothing of a closed channel.
    public var timeline: [FeedMessage] {
        isClosed ? [] : (changes.pending.isEmpty ? messages : messages.map(changes.shown)) + outbox
    }

    /// False once the channel is gone, for now or for good.
    public var canSend: Bool { available && !retired }

    /// Whether the reader can put and take back reactions here now. The server decides about each one.
    public var takesReactions: Bool { canSend && !accessRefused && allowsReactions() }

    /// The chips under [message]. None on a deleted one, also while its deletion has no answer.
    public func reactions(of message: FeedMessage) -> [Reaction] {
        guard message.deletedAt == nil else { return [] }
        return reactions.shown(message.id)
    }

    /// Whether [message] takes a reaction now.
    public func canReact(to message: FeedMessage) -> Bool {
        takesReactions && !message.isUnsent && message.deletedAt == nil
    }

    /// Puts [emoji] on [message], or takes it back if the reader has it. What was open or under a finger
    /// may be older than the channel's state, so that is asked again here.
    public func toggleReaction(_ emoji: String, on message: FeedMessage) {
        guard let row = timeline.first(where: { $0.id == message.id }), canReact(to: row) else { return }
        reactions.toggle(emoji, on: row.id)
    }

    /// The plaques under [message], by task number. None on a deleted one.
    public func tasks(of message: FeedMessage) -> [MessageTask] {
        message.deletedAt == nil ? tasks.shown(message.id) : []
    }

    /// A task was made from a message: `task:created`, or with [asked] the answer to its creation. If its
    /// project or the workspace was lost and not read since, a page has to say whether it may show.
    func noteTask(_ key: String, madeFrom messageID: String, asked: Int? = nil) {
        guard !retired else { return }
        tasks.add(key, to: messageID, asked: asked)
        if let task = tasks.ledger.task(key),
            tasks.awaitsPage(messageID) || !tasks.ledger.shows(task, asked: tasks.ledger.moment)
        {
            rereadTasks(of: [messageID.lowercased()])
        }
    }

    /// The tasks of these messages (ids in lower case) may be others now. A page on its way is no answer to it.
    func rereadTasks(of ids: Set<String>) {
        guard !retired else { return }
        returns += 1
        unverified.formUnion(messages.filter { ids.contains($0.id.lowercased()) }.compactMap(\.seq))
        verifyRows()
    }

    func rereadAllTasks() { rereadTasks(of: Set(messages.map { $0.id.lowercased() })) }

    /// `reaction:changed`.
    func apply(_ change: ReactionChange) {
        if !reactions.apply(change) { noteForgottenChanges() }
    }

    /// More messages changed than `ChannelReactions` keeps. As for the edits: the rows of a page on its
    /// way are read again.
    func noteForgottenChanges() { returns += 1 }

    /// Whether `@here` is offered: in project channels and groups, not in a direct message.
    public var offersHere: Bool { !isConversation || groupConversation }

    /// Who the `@` suggestions offer. Mentioning yourself notifies nobody, so the reader is left
    /// out; duplicate names get their numbered labels in roster order.
    public var mentionCandidates: [MentionCandidate] { mentionCandidates(keeping: composerPicks) }

    func mentionCandidates(keeping picks: [MentionPick]) -> [MentionCandidate] {
        withMentionLabels(isClosed ? [] : roster.filter { $0.userId.lowercased() != authorID.lowercased() }, keeping: picks)
    }

    /// Everybody whose name is known, the reader and people who left among them, each with a label
    /// of their own: whom a stored body may mention.
    var knownPeople: [MentionCandidate] {
        let listed = Set(roster.map { $0.userId.lowercased() })
        let others = knownNames.filter { !listed.contains($0.key.lowercased()) }.sorted { $0.key < $1.key }
        return withMentionLabels(roster + others.map { MentionCandidate(userId: $0.key, name: $0.value) })
    }

    /// A stored body as the editor shows it, mentions as names.
    public func editorText(of body: String) -> String {
        decodeMentions(body, candidates: knownPeople).text
    }

    /// A reloaded conversation list changed who is in this DM or group: suggestions and names
    /// follow it. The draft and its picks stay; a pick of someone gone still encodes, and the
    /// server decides whether it notifies. Project channels keep the members endpoint's roster.
    public func updateConversationRoster(_ members: [MentionCandidate], names newNames: [String: String]) {
        guard isConversation else { return }
        roster = members
        knownNames.merge(newNames) { _, new in new }
    }

    /// What Send would take now. "Send anyway" holds only for what was asked about: another window on
    /// the channel may have changed the text or the files meanwhile.
    public struct ReviewedDraft: Equatable, Sendable {
        let body: String
        let files: [UUID]
    }

    public var reviewedDraft: ReviewedDraft {
        ReviewedDraft(
            body: draftBody,
            files: uploads.items.map(\.id))
    }

    /// Messages on the newest page.
    public static let livePageSize = 50

    /// The unread state this feed currently knows, nil until the lists or a mark provide a pointer.
    public var unreadState: ChannelUnread? {
        guard let lastReadSeq else { return nil }
        return ChannelUnread(lastReadSeq: lastReadSeq, unreadCount: unreadCount, mentionCount: mentionCount)
    }

    /// The seq/authorship facts of the loaded stored rows, for the pure unread decisions.
    public var seqAuthorships: [SeqAuthorship] {
        messages.compactMap { message in
            message.seq.map { SeqAuthorship(seq: $0, authorId: message.authorId) }
        }
    }

    /// The first stored row on screen; nil while nothing measurable is visible.
    public var firstVisibleSeq: Int64? { visibleSeqs.min() }

    /// Starts a visit: freezes the «New» divider and opens around [target] when one was asked for
    /// (a saved message, UL-605). Otherwise the newest page loads first; only when its rows prove
    /// that the first foreign unread is somewhere else does the feed jump back to it. The unread
    /// count is never treated as a seq distance.
    ///
    /// A rotation starts a new visit too: a jump under way goes on in it, and one that has failed is
    /// still offered (`retryOpen`).
    public func beginVisit(unread: ChannelUnread?, target: Int64? = nil, on screen: ReadingScreen? = nil) async {
        // The screen was gone before its task started: nobody would end this visit.
        guard !Task.isCancelled else { return }
        visits += 1
        let replaced = target == nil ? screen.flatMap(placeOfReplaced) : nil
        if let screen {
            visitors = visitors.filter { $0.value || $0.key.window != screen.window }
            visitors[screen] = true
        }
        if visitedBefore { grantAttachmentSettlingRound() }
        visitedBefore = true
        unseen = (false, false)
        // Of a visit that is over, or was only covered and does not go on, for a jump under way.
        if let screen { places = places.filter { $0.key.window != screen.window } }
        // A channel opens at its newest row; a window says otherwise below. Another window on it stays
        // where its reader is.
        if let screen { followEnd(on: screen) } else { followsEnd = true }
        if let screen, let replaced {
            places[screen] = Places(held: replaced)
            if !replaced.atEnd { leaveEnd(on: screen) }
        }
        // Rows seen beyond a gap are per-visit memory: a new visit starts with a clean stretch.
        restartReading()
        // The marks and the menu read these lists; a slow answer must not hold the feed.
        renewTries()
        refetchLists()
        refreshRight()
        scheduleAttachmentSettling()
        // The caller's copy is from its last redraw; the feed itself hears every change, so at the
        // same pointer its own counts are the newer ones.
        if let unread, lastReadSeq.map({ unread.lastReadSeq > $0 }) ?? true { updateReadState(unread) }
        firstUnreadSeq = unreadState.flatMap { $0.unreadCount > 0 ? $0.lastReadSeq + 1 : nil }
        if let target { destination = Destination(seq: target) }
        // After a failure the rows shown may be what the reader reads now: only they go on from there.
        if let destination, !destination.failed || !loadedOnce {
            // The rows can be a window that an earlier visit left: if the message cannot be reached, this one wants
            // the end, as below. Nor does the screen go to what an earlier one jumped to.
            jumpSeq = nil
            (owesEnd, beganShort) = (hasNewer, hasNewer)
            _ = await reachDestination(opening: true)
            return
        }
        // The same reader in another layout, back where they were once the channel is open.
        if replaced != nil {
            _ = await askAccess()
            return
        }
        jumpSeq = nil
        // The rows can be a window that an earlier visit left. This one wants the end.
        (owesEnd, beganShort) = (hasNewer, hasNewer)
        let knewState = unreadState != nil
        let opened = await loadLatest()
        // Opened before the lists said how far the channel is read, the feed stays at the end, even
        // when they say it while the page loads: the bar leads to what was skipped.
        guard opened, knewState, destination == nil else { return }
        // If the loaded live rows contain the first foreign unread the reader may simply read down
        // from here; otherwise open a window at the earliest possible unread position.
        if let state = unreadState,
            let firstUnread = firstUnreadTarget(
                unread: state, liveMessages: seqAuthorships, currentUserID: authorID)
        {
            destination = Destination(seq: firstUnread)
            _ = await reachDestination(opening: true)
        }
    }

    /// "Try again": the message the reader has not reached, or the latest page.
    @discardableResult
    public func retryOpen() async -> Bool {
        // What was written before this press is the older wish.
        destination?.written = []
        renewTries()
        // The rows are still there, and the reader's place in them: a newest page could take both away.
        if accessRefused, loadedOnce, destination == nil { return await askAccess() }
        return await openAgain()
    }

    /// Whether the channel may be read now. Brings no row: what the reader missed is asked for once it is open.
    /// Asked twice at most, when an older refusal came while the first answer was on its way.
    private func askAccess() async -> Bool {
        let first = messages.first?.seq ?? 1
        do {
            for attempt in 0..<2 where attempt == 0 || accessRefused {
                _ = try await reading { [client, channelID] in
                    try await client.messagesList(
                        path: .init(channelId: channelID), query: .init(afterSeq: String(first - 1), limit: "1")
                    ).ok
                }
            }
        } catch {
            noteLimit(error)
        }
        return !accessRefused
    }

    /// A list asked for after the refusal names the closed channel. Off screen nothing else would ask whether it may
    /// be read again, so this does, once for each list.
    func noteListed() {
        if !needsVerification { checkAccess() }
    }

    /// One read now, or when the server takes requests again, and one more while the answer came too late to count.
    private func checkAccess() {
        isCheckWanted = true
        guard accessCheck == nil else { return }
        accessCheck = Task { [weak self, clock] in
            while self?.isCheckWanted == true {
                await Self.pause(clock) { self?.heldUntil }
                guard let self, accessRefused, canSend else { break }
                isCheckWanted = false
                // Never read: a reader who has it open waits for its first page.
                _ = visits > 0 && !loadedOnce ? await openAgain() : await askAccess()
            }
            self?.accessCheck = nil
        }
    }

    private func openAgain() async -> Bool {
        guard destination != nil else { return await loadLatest() }
        return await reachDestination(opening: true) == .opened
    }

    /// The message whose jump failed, as long as the reader still wants to get there.
    public var failedTarget: Int64? { destination.flatMap { $0.failed ? $0.seq : nil } }

    /// The reader was told that the jump to [seq] failed, and lets it be.
    public func giveUpJump(to seq: Int64) {
        guard failedTarget == seq else { return }
        // Without a page the failure stays: it says why nothing is shown.
        endDestination(keepingFailure: !loadedOnce)
    }

    /// The destination is reached, or the reader wants something newer: a load still on its way for it
    /// is dropped, and "Try again" and what said that it failed go with it.
    private func endDestination(keepingFailure: Bool = false) {
        guard destination != nil else { return }
        if windowLoadInProgress { beginNavigation() }
        destination = nil
        if !keepingFailure { loadFailure = nil }
    }

    /// The reader came to these rows by themself. If the message whose jump failed is among them,
    /// there is nothing left to try. The feed's own loads do not count: the reader may not see it yet.
    private func endFailedJump(reaching seqs: some Sequence<Int64>) {
        if let target = failedTarget, seqs.contains(target) { endDestination() }
    }

    /// The shared jump-to-seq mechanism (UL-763): pins, saved messages, search and notifications
    /// open the same history window around their target. A jump replaces the shown pages.
    @discardableResult
    public func jumpTo(seq: Int64) async -> Bool {
        await jump(to: seq) == .opened
    }

    /// How a jump ended. `superseded` means another navigation of the reader (a later jump, "Back to
    /// latest", the visit's retry, a new message) took over while it was loading, or the feed ended,
    /// so its caller must not report a failure. The feed's own loads never take over (`catchUp`).
    public enum JumpOutcome: Sendable, Equatable {
        case opened
        case superseded
        case failed
    }

    /// `jumpTo(seq:)` that tells a superseded jump apart from a failed one (UL-603 pins). Past the
    /// channel's end it opens the end; an end that could not be confirmed is a failure.
    public func jump(to seq: Int64) async -> JumpOutcome {
        guard seq > 0 else { return .failed }
        destination = Destination(seq: seq)
        return await reachDestination(opening: false)
    }

    /// One try to reach `destination`. [opening]: for the visit itself, not from a place in it.
    private func reachDestination(opening: Bool) async -> JumpOutcome {
        guard let seq = destination?.seq else { return .superseded }
        let deadline = clock.now + Self.jumpDeadline
        let outcome = await loadAround(seq, by: deadline)
        guard outcome == .opened else { return outcome }
        // In a closed channel: the reader goes back to the place they chose, not to the one before it.
        for screen in places.keys { places[screen]?.held = nil }
        let unproven = endUnproven
        endUnproven = false
        guard (messages.last?.seq ?? 0) < seq else {
            endDestination()
            noteJump(to: seq)
            if unproven { Task { await loadForward(toEnd: true) } }
            return .opened
        }
        settleAtEnd()
        jumpToken += 1
        moveArrivalBaseline()
        guard unproven else {
            endDestination()
            return .opened
        }
        // The page may have been read just before the target was posted. The reader waits for it at
        // the newest row there is.
        let started = historyGeneration
        destination?.load = started
        if opening { destination?.incomplete = true }
        let failure = await loadForward(toEnd: true, by: deadline)
        guard started == historyGeneration, !retired else { return .superseded }
        destination?.load = nil
        missedArrivalSeq = nil
        let end = messages.last?.seq ?? 0
        if end >= seq {
            followsEnd = end == seq
            noteJump(to: seq)
        } else if hasNewer {
            if let failure, Self.isCancellation(failure) { return .superseded }
            destination?.failed = true
            loadFailure = failure.map(WorkspaceFailure.init) ?? .unavailable
            return .failed
        } else {
            settleAtEnd()
        }
        endDestination()
        return .opened
    }

    private func noteJump(to seq: Int64) {
        jumpSeq = seq
        jumpToken += 1
        moveArrivalBaseline()
    }

    private func moveArrivalBaseline() {
        arrivalBaseline = .init(token: arrivalBaseline.token + 1, seq: messages.last?.seq)
    }

    private var newestRowIsVisible: Bool {
        if let last = outbox.last { return visibleOutbox.values.contains { $0.contains(last.id) } }
        return messages.last?.seq.map(visibleSeqs.contains) ?? true
    }

    /// The reader chose to go back to the newest row, and it is loaded: the screen scrolls there.
    public func returnToEnd() {
        endDestination()
    }

    /// Back to the live end from a history window.
    @discardableResult
    public func jumpToLatest() async -> Bool {
        endDestination()
        let fetched = await loadLatest()
        if fetched { settleAtEnd() }
        return fetched
    }

    /// The newest page is in and the reader belongs there. When what came since could not be
    /// fetched, the feed stays a window (`hasNewer`) that offers it.
    private func settleAtEnd() {
        jumpSeq = nil
        followsEnd = true
        if !hasNewer { newBelowCount = 0 }
    }

    /// The page after the newest row of a middle-of-history window.
    public func loadNewer() async {
        await loadForward(toEnd: false)
    }

    /// The row below the last message came on screen: it stands for the newer ones. Not a page for somebody who
    /// began the visit in a window that an earlier one left: the feed goes on to the end by itself, and after such a
    /// page it would take them for a reader of the history. Whoever is up in the rows of [screen], or has been, gets it.
    public func newerRowAppeared(on screen: ReadingScreen) async {
        if beganShort, isStuck, followsEnd(on: screen) { return }
        await loadNewer()
    }

    /// The visit began short of the live end, with rows nobody chose in it, and has not been there since. Over once
    /// somebody has scrolled in them: what follows is theirs to read then, and none of it is skipped. A page they asked
    /// for and a jump leave nothing owed (`owesEnd`), so it counts for nothing after them.
    @ObservationIgnored private var beganShort = false
    /// The rows are the newest page, and what followed it did not come, or a visit began and the newest
    /// page did not. Not so in a window, a place in the history that the reader went to: there
    /// `hasNewer` stays until they go on. Without `hasNewer` it says nothing.
    private var owesEnd = false
    /// The connection (`accessChanges`) for which `catchUp` has tried to get to the end.
    @ObservationIgnored private var triedEndAt: Int?
    @ObservationIgnored private var accessCheck: Task<Void, Never>?
    @ObservationIgnored private var isCheckWanted = false

    /// Cut off from the live end while the reader waits at it: the feed goes on by itself. A jump that
    /// failed left them there; one under way is about to take them elsewhere, and a visit that has not
    /// reached its place still wants to (`catchUp`).
    private var isStuck: Bool {
        guard owesEnd, hasNewer, followsEnd, visits > 0 else { return false }
        return destination.map { $0.failed && !$0.incomplete } ?? true
    }

    /// The rest of the way to the live end. False: not there yet.
    private func reachEnd() async -> Bool {
        // Another load is on that way already, and a newest page would throw its answer away.
        guard !loadingNewer else { return false }
        // The visit began with a newest page that did not come.
        if loadFailure != nil, destination == nil { return await loadNewest(byItself: true) && !hasNewer }
        let failure = await loadForward(toEnd: true, byItself: true)
        // Too far behind, as in `catchUp`: the newest page takes over.
        // Not under a reader who is up in these rows, on another screen: then it goes on page by page.
        if failure == nil, isStuck, newerFailed, !someoneIsUp { await loadNewest(byItself: true) }
        return !hasNewer
    }

    /// Requests one step toward the live end may take.
    private static let forwardPages = 5

    /// One page forward; with [toEnd], on to the live end. A page that says nothing follows is asked
    /// for again when it cannot know that: a message came live meanwhile, or events were lost.
    /// Returns the error that stopped it. A [deadline] holds for all its requests together. [byItself]: the reader did
    /// not ask, so each page waits for the time that the server named, also to another request meanwhile.
    @discardableResult
    private func loadForward(
        toEnd: Bool, byItself: Bool = false, by deadline: ContinuousClock.Instant? = nil
    ) async -> (any Error)? {
        guard hasNewer, !loadingNewer, !retired else { return nil }
        loadingNewer = true
        endLoads += 1
        let started = historyGeneration
        defer {
            endLoads -= 1
            // A newer navigation has reset the flag and may be using it.
            if started == historyGeneration { loadingNewer = false }
            checkEnd()
        }
        for _ in 0..<Self.forwardPages {
            // `checkEnd` goes on after the pause.
            if byItself, isHeld { return CancellationError() }
            let last = messages.last?.seq ?? 0
            let catchUpsAtRequest = catchUps
            let asked = askedNow
            do {
                let page = try await answer(by: deadline) { [client, channelID] in
                    try await client.messagesList(
                        path: .init(channelId: channelID), query: .init(afterSeq: String(last))
                    ).ok.body.json
                }
                guard started == historyGeneration, !retired else { return nil }
                let history = History(page)
                merge(history, asked: asked)
                if !toEnd { endFailedJump(reaching: history.rows.compactMap(\.seq)) }
                let end = messages.last?.seq ?? 0
                if !toEnd, end != last {
                    // History the reader asked for, not arrivals: they stay where they are.
                    followsEnd = newestRowIsVisible
                    moveArrivalBaseline()
                }
                let arrival = highestArrivalSeq ?? 0
                if !page.hasMore, arrival > end { newBelowCount = Int(arrival - end) }
                // Reaching the live end does not clear what arrived live: those rows are still new to
                // a reader who has not scrolled down to them. The view clears or transfers the count.
                hasNewer = page.hasMore || arrival > end || catchUpsAtRequest != catchUps
                newerFailed = false
                // More follows a page that the reader asked for: they are in the history now.
                if !hasNewer || !toEnd { owesEnd = false }
                // The reader goes on from here by themself.
                if !windowLoadInProgress { destination?.incomplete = false }
                highestArrivalSeq = max(arrival, end)
                if !hasNewer || (page.hasMore && !toEnd) { return nil }
            } catch {
                noteRefusedPage(error, asked: asked)
                // A page superseded while it was in flight must not mark the newer window's controls.
                if started == historyGeneration, !retired, !Self.isCancellation(error) { newerFailed = true }
                return error
            }
        }
        // Still not at the end: the reader can ask again.
        newerFailed = true
        return nil
    }

    /// The last window says it ends at the live end, but may have been read before newer messages.
    private var endUnproven = false

    /// A navigation takes over: pages still on their way belong to what it replaces.
    private func beginNavigation() {
        historyGeneration += 1
        loadingNewer = false
    }

    /// For all requests of one jump. The feed's own loads wait for it, so a request that hangs must
    /// not hold them for long.
    private static let jumpDeadline: Duration = .seconds(15)

    /// Past the [deadline] the request fails as a timeout. It is not waited for then: a token refresh
    /// shared with other requests does not stop with it.
    private func answer<Page: Sendable>(
        by deadline: ContinuousClock.Instant?, _ request: @escaping @Sendable () async throws -> Page
    ) async throws -> Page {
        guard let deadline else { return try await request() }
        let (outcomes, outcome) = AsyncStream.makeStream(of: Result<Page, any Error>.self)
        let asking = Task {
            do { outcome.yield(.success(try await request())) } catch { outcome.yield(.failure(error)) }
        }
        let waiting = Task { [clock] in
            await clock.pause(until: deadline)
            if !Task.isCancelled { outcome.yield(.failure(URLError(.timedOut))) }
        }
        defer {
            asking.cancel()
            waiting.cancel()
        }
        for await first in outcomes { return try first.get() }
        // Nothing came: the caller itself was cancelled.
        throw CancellationError()
    }

    /// The window around `destination`.
    private func loadAround(_ seq: Int64, by deadline: ContinuousClock.Instant) async -> JumpOutcome {
        beginNavigation()
        let started = historyGeneration
        let catchUpsAtRequest = catchUps
        let asked = askedNow
        destination?.load = started
        destination?.failed = false
        endLoads += 1
        defer {
            endLoads -= 1
            checkEnd()
        }
        do {
            let page = try await answer(by: deadline) { [client, channelID] in
                try await client.messagesList(
                    path: .init(channelId: channelID),
                    query: .init(aroundSeq: String(seq), limit: String(Self.livePageSize))
                ).ok.body.json
            }
            guard started == historyGeneration, !retired else { return .superseded }
            // Pages asked for while this one was on its way belong to the rows it replaces.
            beginNavigation()
            replaceRows(with: History(page), asked: asked)
            hasOlder = page.hasMore
            // The schema lets any answer omit `hasMoreAfter` (only `aroundSeq` sends it). Absent
            // means unknown, not "nothing newer": keep the window's forward navigation — the
            // first newer page corrects it if the window was in fact at the live end.
            hasNewer = page.hasMoreAfter ?? true
            newerFailed = false
            // A failed older page belonged to the replaced window.
            olderFailed = false
            newBelowCount = 0
            highestArrivalSeq = messages.last?.seq
            if let missed = missedArrivalSeq, let end = messages.last?.seq, missed > end {
                hasNewer = true
                newBelowCount = Int(missed - end)
                highestArrivalSeq = missed
            }
            // A reconnect caught up while this page was on its way, and did nothing for a window:
            // what was posted during the drop can be missing here.
            if catchUpsAtRequest != catchUps { hasNewer = true }
            // Whatever this page misses lies past its end now, and the way there fetches it.
            behind = false
            endUnproven = hasNewer && page.hasMoreAfter == false
            owesEnd = endUnproven
            followsEnd = newestRowIsVisible
            missedArrivalSeq = nil
            missedWhileLoading = false
            loadedOnce = true
            loadFailure = nil
            Task { await loadNames() }
            return .opened
        } catch {
            noteRefusedPage(error, asked: asked)
            // Only the request that still owns the navigation reports its failure; a newer navigation
            // owns the outcome and the banner state now.
            guard started == historyGeneration, !retired else { return .superseded }
            destination?.load = nil
            // The screen that asked is gone; the one that takes its place goes on.
            if Self.isCancellation(error) { return .superseded }
            destination?.failed = true
            loadFailure = WorkspaceFailure(error)
            return .failed
        }
    }

    /// The directory learned how far the channel is read. The pointer only moves forward; counts
    /// at the current pointer are server/list facts, not seq arithmetic.
    public func updateReadState(_ state: ChannelUnread) {
        // The list can name the first unread only after the visit has started; freeze the boundary
        // at that first known state, then keep it fixed while reading moves the pointer.
        if firstUnreadSeq == nil, state.unreadCount > 0 { firstUnreadSeq = state.lastReadSeq + 1 }
        if lastReadSeq == nil || state.lastReadSeq >= (lastReadSeq ?? 0) {
            if state.lastReadSeq > (lastReadSeq ?? 0) || lastReadSeq == nil {
                lastReadSeq = state.lastReadSeq
            }
            unreadCount = state.unreadCount
            mentionCount = state.mentionCount
        }
        readTracker?.setReadThrough(state.lastReadSeq)
        unconfirmedReads = readTracker?.unconfirmedReads ?? 0
        if let end = uncountedEnd, end <= state.lastReadSeq { uncountedEnd = nil }
        forgetWhatWasLeft()
        checkEnd()
    }

    /// The directory's facts of the channel. Not [doubtful]: its count has every position known.
    func noteFacts(provenEnd: Int64, provenUnread: ProvenUnread, doubtful: Bool) {
        noteProvenEnd(provenEnd)
        self.provenUnread = provenUnread
        guard !doubtful else { return }
        uncountedEnd = nil
        forgetWhatWasLeft()
    }

    /// Nothing is left of what "Mark all read" left: later messages are no part of it.
    private func forgetWhatWasLeft() {
        if unreadCount == 0, uncountedEnd == nil { markAllLeftSome = false }
    }

    /// The server has counted again: that deserves a new look, even if it is the same number.
    func noteServerCounts() {
        serverCounts += 1
        answeredQuestion = nil
    }

    /// The lists were read again: after a reconnect, or because something in the workspace changed,
    /// the user's rights here maybe.
    func noteListsLoaded() {
        guard visits > 0 else { return unseen.lists = true }
        guard canSend else { return }
        refreshRight()
        if namesTaken { Task { await loadNames() } }
    }

    /// Not while the channel is closed: `reopen` asks.
    private func refreshRight() {
        if !accessRefused { changes.refreshModeration() }
    }

    // MARK: unread messages past the end

    /// What makes the feed doubt that it shows the newest message. One answer settles one question,
    /// since a count that is too high would otherwise ask for ever.
    private struct EndQuestion {
        let pointer: Int64?
        /// Unread messages that are not among the rows. They are above the first row, or past the
        /// last one, or the count is too high: only the server can tell.
        var unexplained: Int
        /// A proven position past the last row.
        let missingEnd: Int64?
        /// Where the rows have a hole.
        let brokenAt: Int64?
        let behind: Bool
        /// The rows end below the live end, and the reader waits there.
        let stuck: Bool

        /// Whether the answer to this question answers [other] too: it doubts nothing more. Fewer
        /// unexplained messages are no doubt: rows came, live or with an older page.
        func covers(_ other: EndQuestion) -> Bool {
            pointer == other.pointer && other.unexplained <= unexplained
                && (other.missingEnd ?? 0) <= (missingEnd ?? 0)
                && (other.brokenAt == nil || other.brokenAt == brokenAt) && !other.behind && !other.stuck
        }
    }

    /// The first pause lets a live message that is already counted arrive by itself.
    private static let firstEndPause: Duration = .seconds(1)
    private static let longestEndPause: Duration = .seconds(60)

    /// On screen and taken for live: the only state in which the end is watched.
    private var watchesEnd: Bool { visits > 0 && canSend && loadedOnce && (!hasNewer || isStuck) }

    /// Set when the rows do not account for everything that is known. A live message raises the
    /// count and adds a row, so it changes nothing here; a lost one only raises the count.
    private var endQuestion: EndQuestion? {
        // A closed channel is asked by `verifyRows` alone.
        guard watchesEnd, !accessRefused else { return nil }
        let end = messages.last?.seq ?? 0
        let question = EndQuestion(
            pointer: lastReadSeq, unexplained: max(0, unreadCount - foreignRows(after: lastReadSeq ?? end)),
            missingEnd: provenEnd > end ? provenEnd : nil,
            brokenAt: contiguousEnd.flatMap { $0 < end ? $0 : nil }, behind: behind, stuck: hasNewer)
        guard question.unexplained > 0 || question.missingEnd != nil || question.brokenAt != nil || behind || hasNewer
        else { return nil }
        return question
    }

    /// Loaded messages of other people after [seq]; deleted ones count, as they do on the server.
    private func foreignRows(after seq: Int64) -> Int {
        messages.reversed().prefix { ($0.seq ?? 0) > seq }
            .count { $0.authorId.caseInsensitiveCompare(authorID) != .orderedSame }
    }

    /// Runs after everything the question depends on: the read state, the rows, the end of a load.
    private func checkEnd() {
        guard endLoads == 0 else { return }
        verifyRows()
        // A count that is too high again and again keeps its long pause until a minute passes
        // without a request. A check under way decides about the pause itself.
        let quiet = endAskedAt.map { clock.now - $0 >= Self.longestEndPause } ?? true
        if !watchesEnd || (quiet && endCheck == nil) { endPause = Self.firstEndPause }
        guard let question = endQuestion else {
            endCheck?.cancel()
            endCheck = nil
            answeredQuestion = nil
            return
        }
        guard answeredQuestion?.covers(question) != true, endCheck == nil else { return }
        let due = max(clock.now + endPause, heldUntil ?? clock.now)
        endCheck = Task { [weak self, clock] in
            await clock.pause(until: due)
            await Self.pause(clock) { self?.heldUntil }
            guard !Task.isCancelled else { return }
            await self?.lookPastEnd()
        }
    }

    private func lookPastEnd() async {
        // A load under way checks again when it ends.
        guard endLoads == 0, let question = endQuestion, answeredQuestion?.covers(question) != true else {
            endCheck = nil
            return
        }
        let (unbroken, counts) = (contiguousEnd ?? 0, serverCounts)
        let answered = await fetchPastEnd()
        endAskedAt = clock.now
        endCheck = nil
        if answered {
            // Counted again meanwhile: the page may have been read before that count, so it says nothing
            // about the question that the new count asks.
            answeredQuestion = counts == serverCounts ? question : nil
        }
        // Only what was known to be missing is a find. Other new rows may have been posted just now,
        // and a busy channel would be asked without a pause. Finding nothing doubles the pause.
        let filled = question.brokenAt != nil && (contiguousEnd ?? 0) > unbroken
        let reached = question.missingEnd.map { $0 <= messages.last?.seq ?? 0 } ?? false
        let found = answered && (filled || reached)
        endPause = found ? Self.firstEndPause : min(endPause * 2, Self.longestEndPause)
        checkEnd()
    }

    /// False when the server did not answer, or the answer came too late for these rows.
    private func fetchPastEnd() async -> Bool {
        if isStuck { return await reachEnd() }
        if behind { return await catchUp() && !behind }
        guard let end = catchUpEnd else { return await loadLatest() }
        endLoads += 1
        defer { endLoads -= 1 }
        let started = historyGeneration
        let asked = askedNow
        do {
            let page = try await client.messagesList(
                path: .init(channelId: channelID), query: .init(afterSeq: String(end))
            ).ok.body.json
            guard started == historyGeneration, !hasNewer, !retired else { return false }
            // Too far behind, as in `catchUp`: the newest page takes over.
            if page.hasMore { return await loadNewest(byItself: true) }
            merge(History(page), asked: asked)
            highestArrivalSeq = max(highestArrivalSeq ?? 0, messages.last?.seq ?? 0)
            return true
        } catch {
            noteRefusedPage(error, asked: asked)
            return false
        }
    }

    // MARK: history reads

    /// When a page was asked for: what changed since then may be missing in it.
    private struct Asked {
        let returns: Int
        let access: Int
        let reactions: Int
        let tasks: Int
    }

    /// For one request, right before it goes out.
    private var askedNow: Asked {
        Asked(returns: returns, access: SavedOrder.next(), reactions: reactions.moment, tasks: tasks.ledger.tick())
    }

    /// The server said when it takes requests again: the feed's own loads wait for it. What the reader
    /// presses goes out.
    private var heldUntil: ContinuousClock.Instant?
    private var isHeld: Bool { heldUntil.map { $0 > clock.now } ?? false }
    /// Another request can have met a 429 while this one waited for its own pause.
    /// The feed itself is not kept for a day by it.
    private static func pause(_ clock: any PauseClock, until held: () -> ContinuousClock.Instant?) async {
        while !Task.isCancelled, let due = held(), due > clock.now { await clock.pause(until: due) }
    }
    private static let longestHold = 24.0 * 60 * 60

    private func noteLimit(_ error: any Error) {
        guard let api = error.apiError, api.status == 429, let wait = api.retryAfter else { return }
        heldUntil = max(heldUntil ?? clock.now, clock.now + .seconds(min(wait, Self.longestHold)))
    }

    /// Whether [error] says that the channel is closed to the reader. The other refusals are about one
    /// message or pin, the right to one action, or the account.
    static func closesChannel(_ error: any Error) -> Bool {
        guard let api = error.apiError else { return false }
        let code = api.code ?? ""
        if api.status == 404 { return code != "message.not_found" }
        return api.status == 403
            && !["message.", "pin.", "auth.", "impersonation.", "platform."].contains(where: code.hasPrefix)
    }

    /// A page that the server refuses says the same as a refused mark.
    private func noteRefusedPage(_ error: any Error, asked: Asked) {
        noteLimit(error)
        noteRefusal(error, askedAt: asked.access, of: .page)
    }

    /// What a refusal of the channel answered.
    enum RefusedRequest: Int {
        /// Anything beside the history. The next read of a page decides, at once.
        case part
        /// The read mark goes out again by itself, so the checks wait longer and longer, as after a page.
        case mark
        case page
    }

    /// Of any request about this channel that was asked for at [moment].
    func noteRefusal(_ error: any Error, askedAt moment: Int) { noteRefusal(error, askedAt: moment, of: .part) }

    private func noteRefusal(_ error: any Error, askedAt moment: Int, of request: RefusedRequest) {
        if Self.closesChannel(error) { noteRefused(askedAt: moment, of: request) }
    }

    /// The download of a file was refused. The code says so of a channel that is lost and of a link that has run out, so the
    /// channel is asked once, and only its refusal counts.
    func noteDownloadRefused(_ error: any Error) {
        guard error.apiError?.code == "file.download_forbidden", !isAskingAccess else { return }
        isAskingAccess = true
        let askedAt = SavedOrder.next()
        Task {
            do {
                _ = try await client.messagesList(path: .init(channelId: channelID), query: .init(limit: "1")).ok
            } catch {
                noteRefusal(error, askedAt: askedAt)
            }
            isAskingAccess = false
        }
    }

    /// For a request whose other refusals can be about the right to one action (`file.upload_forbidden`).
    static func saysChannelNotFound(_ error: any Error) -> Bool {
        error.apiError?.status == 404 && error.apiError?.code == "channel.not_found"
    }

    /// The pins were refused, but not the channel: the next read tells what holds now.
    func rereadAccess() {
        guard !retired, !accessRefused else { return }
        unverified = Set(messages.compactMap(\.seq))
        verifyRows()
    }

    /// A page of the history. Only such a read has the reactions and the tasks: other copies do not tell them.
    private struct History {
        var rows: [FeedMessage]
        let reactions: [String: [Reaction]]
        let tasks: [String: [MessageTask]]

        init(_ page: Operations.MessagesList.Output.Ok.Body.JsonPayload) {
            rows = page.messages.compactMap(MessageFeed.message)
            reactions = Dictionary(
                page.messages.map { message in
                    (message.id, (message.reactions ?? []).map {
                        Reaction(emoji: $0.emoji, count: $0.count, mine: $0.mine)
                    })
                }, uniquingKeysWith: { _, new in new })
            tasks = Dictionary(
                page.messages.map { message in
                    (message.id, (message.tasks ?? []).map {
                        MessageTask(key: $0.key, projectKey: $0.projectKey, title: $0.title, status: $0.status)
                    })
                }, uniquingKeysWith: { _, new in new })
        }
    }

    private func merge(_ page: History, asked: Asked) {
        tasks.noteRead(asked: asked.tasks)
        for row in page.rows {
            reactions.take(page.reactions[row.id] ?? [], of: row.id, askedAt: asked.reactions)
            tasks.take(page.tasks[row.id] ?? [], of: row.id, asked: asked.tasks)
        }
        merge(page.rows, asked: asked)
    }

    /// Reactions and tasks whose order the answers did not tell are read again, like rows that missed an event:
    /// until it succeeds, and only while the channel is on screen.
    func rereadDoubtful() {
        guard !retired else { return }
        unverified.formUnion(doubtfulSeqs)
        verifyRows()
    }

    private var doubtfulSeqs: [Int64] {
        let ids = reactions.doubtful
        let taskIDs = tasks.doubtful
        guard !ids.isEmpty || !taskIDs.isEmpty else { return [] }
        return messages.filter { ids.contains($0.id) || taskIDs.contains($0.id.lowercased()) }.compactMap(\.seq)
    }

    // MARK: rows kept through an absence

    /// The socket connected again: edits and deletions made while it was down did not come here, and
    /// the catch-up reads only the newest messages. The rows it does not bring are read again after
    /// it, once for this connection.
    func noteReconnected() {
        guard !retired else { return }
        cancelVerification()
        verificationPaused = false
        returns += 1
        accessChanges += 1
        unverified = Set(messages.compactMap(\.seq))
        for thread in threads.values { thread.noteReconnected() }
    }

    /// The socket went down: the next connection reads every row again.
    func noteDisconnected() {
        cancelVerification()
        verificationPaused = true
        for thread in threads.values { thread.noteDisconnected() }
    }

    /// An answer still on its way is dropped. The rows stay unverified while they are shown.
    private func cancelVerification() {
        verification?.cancel()
        verification = nil
        isCheckAsleep = false
        verificationPause = Self.firstEndPause
    }

    /// Fetches the unverified rows again, a page at a time. On screen only: a visit starts it too.
    private func verifyRows() {
        guard verification == nil, needsVerification else { return }
        isCheckAsleep = true
        verification = Task { [weak self, clock] in
            var due = self?.accessPauseEnd ?? clock.now
            while true {
                if due > clock.now { await clock.pause(until: due) }
                await Self.pause(clock) { self?.heldUntil }
                // Cancelled, the next one may be asleep already.
                guard !Task.isCancelled else { return }
                self?.isCheckAsleep = false
                guard let next = await self?.verifyOnce(), !Task.isCancelled else { return }
                self?.isCheckAsleep = true
                due = next
            }
        }
    }

    /// When to go on; nil: nothing is left to do now.
    private func verifyOnce() async -> ContinuousClock.Instant? {
        // Cancelled on its way, it has no say in the pause of the next one.
        guard let fetched = await verifyPage(), !Task.isCancelled else { return nil }
        guard !fetched else {
            verificationPause = Self.firstEndPause
            // Refused while this one was out: the next one keeps the pause between checks.
            return accessRefused ? max(clock.now, accessPauseEnd ?? clock.now) : clock.now
        }
        defer { verificationPause = min(verificationPause * 2, Self.longestEndPause) }
        return max(clock.now + verificationPause, accessPauseEnd ?? clock.now, heldUntil ?? clock.now)
    }

    private var needsVerification: Bool {
        (!unverified.isEmpty || accessRefused && loadedOnce) && !verificationPaused && canSend
            // A thread can cover the feed: it waits for the channel too.
            && (visits > 0 || accessRefused && !threads.isEmpty)
    }

    /// The first refusal is checked at once: if the next read disproves it, the rows are back after one
    /// request. When pages go on disagreeing about the access, each check waits longer. A refused part does not count:
    /// its own tries end (`RefusedTries`).
    /// The end is over with the first read that opens the channel; how long it was counts for the next one.
    private var accessPauseEnd: ContinuousClock.Instant?
    private var accessPause: Duration = .zero
    /// `verification` waits for its next read: for the end of a pause, or for the server's time.
    private var isCheckAsleep = false
    @ObservationIgnored private var isAskingAccess = false

    /// The channel is open by another read: no check waits on for what kept it closed.
    private func endPauseOfChecks() {
        accessPauseEnd = accessPauseEnd.map { min($0, clock.now) }
        if isCheckAsleep { cancelVerification() }
    }

    /// The workspace, refused as a whole, is open again: what waited for that is asked for now, once.
    func noteWorkspaceBack() {
        guard !retired, accessRefused else { return }
        renewTries()
        endPauseOfChecks()
        verifyRows()
    }

    private func pauseBeforeCheck() {
        let isRepeated = accessPauseEnd.map { clock.now - $0 < Self.longestEndPause } ?? false
        accessPause = isRepeated ? min(max(accessPause * 2, Self.firstEndPause), Self.longestEndPause) : .zero
        accessPauseEnd = clock.now + accessPause
    }

    /// nil: nothing to do now. False: the server did not answer.
    private func verifyPage() async -> Bool? {
        // Its place may be taken by the next one already.
        guard !Task.isCancelled else { return nil }
        // A load under way can bring these rows itself, and checks again when it ends.
        guard endLoads == 0, needsVerification else {
            verification = nil
            if !needsVerification { verificationPause = Self.firstEndPause }
            return nil
        }
        // A closed channel without a row to ask for.
        guard let first = unverified.min() else {
            await loadNewest(byItself: true)
            return !accessRefused
        }
        let asked = askedNow
        do {
            let page = try await client.messagesList(
                path: .init(channelId: channelID), query: .init(afterSeq: String(first - 1))
            ).ok.body.json
            guard !Task.isCancelled else { return nil }
            var history = History(page)
            let last = history.rows.last?.seq ?? .max
            let loaded = Set(messages.compactMap(\.seq))
            // Only what is shown: this page says nothing about the end of the feed.
            history.rows.removeAll { !($0.seq.map(loaded.contains) ?? false) }
            merge(history, asked: asked)
            // A row the server no longer has is not asked for again.
            for row in messages where row.seq.map({ $0 >= first && $0 <= last }) ?? false {
                reactions.settleDoubt(row.id, askedAt: asked.reactions)
                if history.tasks[row.id] == nil { tasks.take([], of: row.id, asked: asked.tasks) }
            }
            if asked.returns == returns {
                unverified = unverified.filter { $0 < first || $0 > last }
                // Doubted since this page was asked for.
                unverified.formUnion(doubtfulSeqs)
            }
            return true
        } catch {
            // Also for a reader who has left: the next visit must not begin with these rows.
            noteRefusedPage(error, asked: asked)
            return false
        }
    }

    /// A row entered or left the screen.
    public func noteRow(_ message: FeedMessage, shown: Bool, on screen: ReadingScreen) {
        if let seq = message.seq {
            if shown { noteVisible(seq: seq, on: screen) } else { noteHidden(seq: seq, on: screen) }
        } else if shown {
            visibleOutbox[screen, default: []].insert(message.id)
            if message.id == outbox.last?.id, places[screen]?.held == nil { arriveAtEnd(on: screen) }
        } else if visibleOutbox[screen]?.remove(message.id) != nil, message.id == outbox.last?.id, !isClosed {
            noteScrolled(on: screen)
            leaveEnd(on: screen)
        }
    }

    /// The reader of [screen] is at the newest row, or was brought there. That moves no other screen.
    public func followEnd(on screen: ReadingScreen) {
        if !followsEnd {
            followsEnd = true
            // One that has yet to go back to its place in the history has no rows.
            scrolledUp = Set(screenRows.keys).union(places.filter { $0.value.held?.atEnd == false }.keys)
        }
        scrolledUp.remove(screen)
        if owesEnd, hasNewer { checkEnd() }
    }

    /// The newest row came on [screen]. Somebody who was up in the rows as the visit of another screen began has read
    /// down to here.
    private func arriveAtEnd(on screen: ReadingScreen) {
        if scrolledUp.contains(screen) { beganShort = false }
        followEnd(on: screen)
    }

    /// The newest row left [screen] by itself. Under a cover, a thread for example, the rows go and nobody scrolled.
    private func noteScrolled(on screen: ReadingScreen) {
        if readingScreens[screen] != false { beganShort = false }
    }

    /// The newest row left [screen]. Another one that still shows it goes on following.
    private func leaveEnd(on screen: ReadingScreen) {
        if newestRowIsVisible { scrolledUp.insert(screen) } else { followsEnd = false }
    }

    /// Whether [screen] is scrolled to the next new row; else it counts it.
    public func followsEnd(on screen: ReadingScreen) -> Bool {
        followsEnd && !scrolledUp.contains(screen)
    }

    /// Whether a reader is somewhere above the end of these rows, on any screen, also one that is covered or has
    /// yet to go back to its place.
    private var someoneIsUp: Bool {
        guard !visitors.isEmpty else { return visits > 0 && !followsEnd }
        return visitors.contains { screen, isHere in
            if let place = placeAway(on: screen, isHere: isHere) { return !place.atEnd }
            return isHere && !followsEnd(on: screen)
        }
    }

    /// Whether a reader is among the rows past [end], on any screen: in sight, or up there on one that is covered or
    /// has yet to go back. The latter does not count while another one is up in the first rows, in sight: only one of
    /// the two can keep the row.
    private func someoneIsPast(_ end: Int64) -> Bool {
        if visibleSeqs.contains(where: { $0 > end }) { return true }
        let isUpInSight = visitors.contains { screen, isHere in
            placeAway(on: screen, isHere: isHere) == nil && !followsEnd(on: screen)
        }
        return !isUpInSight && visitors.contains { screen, isHere in
            placeAway(on: screen, isHere: isHere).map { !$0.atEnd && $0.seq > end } ?? false
        }
    }

    /// Where the reader of [screen] is while it shows none of the rows.
    private func placeAway(on screen: ReadingScreen, isHere: Bool) -> Place? {
        places[screen]?.held ?? (isHere ? nil : places[screen]?.covered)
    }

    private func isNewestRow(_ seq: Int64) -> Bool {
        outbox.isEmpty && messages.last?.seq == seq
    }

    /// A stored message entered the viewport of [screen]. It is read only after staying there for a
    /// second while the reader sees that screen (UL-231), and even then only once the contiguous
    /// stretch reaches it.
    public func noteVisible(seq: Int64, on screen: ReadingScreen) {
        screenRows[screen, default: []].insert(seq)
        if !visibleSeqs.contains(seq) { visibleSeqs.insert(seq) }
        endFailedJump(reaching: CollectionOfOne(seq))
        if isNewestRow(seq), places[screen]?.held == nil { arriveAtEnd(on: screen) }
        updateReading()
    }

    public func noteHidden(seq: Int64, on screen: ReadingScreen) {
        if isNewestRow(seq), !isClosed, screenRows[screen]?.contains(seq) == true { noteScrolled(on: screen) }
        hide(seq, on: screen)
        updateReading()
    }

    private func hide(_ seq: Int64, on screen: ReadingScreen) {
        // A row also reports "not shown" before it was ever on screen: the reader went nowhere then.
        guard screenRows[screen]?.remove(seq) != nil else { return }
        if !screenRows.values.contains(where: { $0.contains(seq) }) { visibleSeqs.remove(seq) }
        // The rows of a closed channel go by themselves: the reader went nowhere.
        if isNewestRow(seq), !isClosed { leaveEnd(on: screen) }
    }

    /// The channel is open again: the row that [screen] had on top when it closed. nil: it follows the end,
    /// or cannot go anywhere now, closed or under a thread. Asked once, right before the screen goes there.
    public func takeHeldPlace(on screen: ReadingScreen) -> Int64? {
        guard !isClosed, visitors[screen] != false, let place = places[screen]?.held else { return nil }
        places[screen]?.held = nil
        // Its last row came on screen while the place was held, and did not count.
        if place.atEnd, newestRowIsVisible(on: screen) { followEnd(on: screen) }
        return place.seq
    }

    /// Another layout replaces the window's screen after the channel closed: the place its reader had there.
    private func placeOfReplaced(by screen: ReadingScreen) -> Place? {
        guard destination == nil else { return nil }
        return places.first { $0.key.window == screen.window && $0.key != screen && visitors[$0.key] != nil }?.value.held
    }

    private func newestRowIsVisible(on screen: ReadingScreen) -> Bool {
        if let unsent = outbox.last { return visibleOutbox[screen]?.contains(unsent.id) == true }
        return messages.last?.seq.map { screenRows[screen]?.contains($0) == true } ?? false
    }


    /// One screen of a feed. A rotation shows two in one window for a moment, so the window is not enough.
    public struct ReadingScreen: Hashable, Sendable {
        let window: UUID
        private let id: UUID

        public init(window: UUID, id: UUID = UUID()) {
            self.window = window
            self.id = id
        }
    }

    /// Whether the reader sees the feed on [screen]: its window is in front and nothing covers it. Time
    /// in the background or under a sheet does not count toward the second.
    public func setReadingActive(_ active: Bool, on screen: ReadingScreen) {
        if !active {
            let (rows, atEnd) = (screenRows[screen], followsEnd(on: screen))
            places[screen, default: Places()].covered = (atEnd ? rows?.max() : rows?.min()).map { Place(seq: $0, atEnd: atEnd) }
        }
        readingScreens[screen] = active
        updateReading()
    }

    /// [screen] is gone, and its rows with it; the others decide.
    public func readingEnded(on screen: ReadingScreen) {
        for seq in screenRows[screen] ?? [] { hide(seq, on: screen) }
        screenRows[screen] = nil
        if let last = outbox.last?.id, visibleOutbox.removeValue(forKey: screen)?.contains(last) == true {
            leaveEnd(on: screen)
        }
        visibleOutbox[screen] = nil
        scrolledUp.remove(screen)
        readingScreens[screen] = nil
        updateReading()
    }

    private func readingEnded(inWindow window: UUID) {
        for screen in Set(readingScreens.keys).union(screenRows.keys) where screen.window == window {
            readingEnded(on: screen)
        }
    }

    /// Tells the tracker what the reader sees now. A row on two such screens stays until it has left
    /// both, so its second neither starts again nor counts twice.
    private func updateReading() {
        let screens = accessRefused ? [] : readingScreens.filter(\.value).keys.map { $0 }
        let seen = screens.reduce(into: Set<Int64>()) { $0.formUnion(screenRows[$1] ?? []) }
        let (gone, new) = (seenRows.subtracting(seen), seen.subtracting(seenRows))
        seenRows = seen
        if readingActive != !screens.isEmpty {
            readingActive.toggle()
            readTracker?.setActive(readingActive)
        }
        for seq in gone { readTracker?.update(seq: seq, onScreen: false) }
        for seq in new { readTracker?.update(seq: seq, onScreen: true) }
    }

    /// The app as a whole is in front again. Only this ends the pause after a failed mark: a closed
    /// sheet or another window that comes to the front does not.
    func noteAppReturned() { readTracker?.noteAppReturned() }

    /// The reader left the channel, and no other screen shows it: a mark that failed gets one more
    /// try. [leaving] is false when only the screen goes (a rotation, a cover over it) and the channel
    /// stays open: the jump under way then waits for the next visit, and so does the read mark's pause.
    /// A [screen] whose visit never began, or has ended with its window, ends nothing.
    public func endVisit(leaving: Bool = true, on screen: ReadingScreen? = nil) {
        if let screen {
            guard visitors[screen] == true else { return }
            visitors[screen] = leaving ? nil : false
            // A rotation's old screen can have gone after the new one came: it holds nothing any more.
            if leaving { visitors = visitors.filter { $0.value || $0.key.window != screen.window } }
            // Another window has the channel open under a cover, a thread for example: nobody left it.
            return endVisits(1, leaving: leaving && visitors.isEmpty)
        }
        endVisits(1, leaving: leaving)
    }

    /// [screen] shows the feed again. True: something had only covered it (a thread on a phone), and the
    /// rows and the place in them stay. False: the reader had left (another tab), was never here, or a
    /// jump was under way, and a visit began.
    public func returnToVisit(unread: ChannelUnread?, on screen: ReadingScreen) async -> Bool {
        guard visitors[screen] == false, loadedOnce, destination == nil, !Task.isCancelled else {
            await beginVisit(unread: unread, on: screen)
            return false
        }
        visits += 1
        visitors[screen] = true
        let missed = unseen
        unseen = (false, false)
        if missed.lists, canSend { refreshRight() }
        if missed.resumed { catchUpAfterResume() }
        pins.noteShown()
        saved.noteShown()
        // Rows whose check waited for a visit.
        checkEnd()
        return true
    }

    /// [window] went elsewhere from the thread over this feed, whose screen had only been covered.
    public func leftUnderThread(in window: UUID) { leave(window) }

    /// `typing` of somebody else. Kept only for a reader: one who opens the channel later starts without it.
    func noteTyping(_ userID: String) {
        guard opening != nil, canSend, !isArchived(), visits > 0 || !visitors.isEmpty,
            userID.caseInsensitiveCompare(authorID) != .orderedSame
        else { return }
        typing.heard(userID)
    }

    // MARK: threads

    /// [window] shows the thread of [rootID] now, or none (nil). A thread that no window shows ends, and
    /// is read afresh when it is opened again.
    func showThread(_ rootID: String?, in window: UUID) {
        shownThreads[window] = retired ? nil : rootID
        let shown = Set(shownThreads.values)
        for (id, thread) in threads where !shown.contains(id) {
            thread.retire()
            threads[id] = nil
        }
        guard let rootID, !retired, threads[rootID] == nil else { return }
        let thread = ThreadStore(
            client: client, channelID: channelID, rootID: rootID, connected: !verificationPaused, clock: clock)
        thread.feed = self
        unsent.openComposer(of: rootID, in: self)
        threads[rootID] = thread
        thread.open()
        if accessRefused { thread.noteChannelRefused() }
    }

    /// `thread:reply:new`. A reply has no `seq`: it touches neither the rows nor what is unread.
    func receive(_ reply: ThreadReply, summary: ThreadSummary, rootID: String) {
        guard !retired else { return }
        noteThread(summary, rootID: rootID)
        let own = threadComposers[rootID]?.noteStored(reply.message) ?? false
        threads[rootID]?.receive(reply, summary: summary, own: own)
    }

    /// `thread:reply:updated`, `thread:reply:deleted`.
    func apply(changed reply: ThreadReply, rootID: String) {
        guard !retired else { return }
        let own = threadComposers[rootID]?.noteStored(reply.message) ?? false
        threads[rootID]?.apply(changed: reply, own: own)
    }

    /// The server's answer to a reply written here. The counter has it before the event comes.
    func showOwn(_ reply: ThreadReply, rootID: String) {
        guard !retired else { return }
        let summary = counting(reply, rootID: rootID)
        noteThread(summary, rootID: rootID)
        threads[rootID]?.receive(reply, summary: summary, own: true)
    }

    /// The summary that [reply] proves, until the server's comes. One that counts more stays: see
    /// `ThreadSummary.newer`. For a root that is not loaded it waits, like a live one.
    private func counting(_ reply: ThreadReply, rootID: String) -> ThreadSummary {
        let row = messages.first { $0.id == rootID }?.thread ?? pendingSummaries[rootID]
        let held = ThreadSummary.newer(row, than: threads[rootID]?.root?.thread)
        let author = reply.message.authorId
        let (repliers, isDeleted) = (held?.recentReplierIDs ?? [], reply.message.deletedAt != nil)
        return ThreadSummary(
            replyCount: reply.threadSeq, lastReplyAt: reply.message.createdAt,
            recentReplierIDs: isDeleted ? repliers : Array(([author] + repliers.filter { $0 != author }).prefix(3)))
    }

    /// The thread of a message as a read or an event has it.
    func noteThread(_ summary: ThreadSummary, rootID: String) {
        guard !retired else { return }
        if let index = messages.firstIndex(where: { $0.id == rootID }) {
            let newest = ThreadSummary.newer(summary, than: messages[index].thread)
            if messages[index].thread != newest { messages[index].thread = newest }
            return
        }
        if pendingSummaries[rootID] == nil, pendingSummaries.count >= pendingChangesLimit {
            pendingSummaries.removeAll()
            // As for the changes: the rows of a page on its way are read again.
            returns += 1
        }
        pendingSummaries[rootID] = ThreadSummary.newer(summary, than: pendingSummaries[rootID])
    }

    /// The window is gone, and its screens may not have said so, or not that the reader left.
    func windowClosed(_ window: UUID) {
        showThread(nil, in: window)
        leave(window)
    }

    private func leave(_ window: UUID) {
        readingEnded(inWindow: window)
        let gone = visitors.filter { $0.key.window == window }
        for screen in gone.keys { visitors[screen] = nil }
        endVisits(gone.values.count { $0 }, leaving: visitors.isEmpty)
    }

    private func endVisits(_ count: Int, leaving: Bool) {
        visits = max(0, visits - count)
        if visits == 0 {
            cancelVerification()
            // Nobody would see where its answer leads.
            if windowLoadInProgress { beginNavigation() }
            if leaving {
                typing.clear()
                unsent.saveDrafts()
                endDestination()
                readTracker?.leave()
                leaves += 1
                markAllLeftSome = false
                uncountedEnd = nil
            }
        }
        checkEnd()
    }

    /// The lists no longer name the channel: its access was lost, or the answer was incomplete. Which
    /// one cannot be told, so nothing goes out, and what was written waits.
    func suspend() {
        available = false
        typing.clear()
        tasks.refuse()
        checkEnd()
    }

    /// The channel is listed again. Its events since then went past this feed.
    func resume() {
        guard !available, !retired else { return }
        available = true
        returns += 1
        accessChanges += 1
        unverified = Set(messages.compactMap(\.seq))
        for thread in threads.values { thread.noteMissedEvents() }
        // Off screen nothing is fetched: the next visit loads the newest page anyway, and a return to
        // this one makes up for it.
        guard visits > 0 else { return unseen.resumed = true }
        catchUpAfterResume()
    }

    private func catchUpAfterResume() {
        refetchLists()
        Task {
            // Set together with the catch-up, so that no page from before the return clears it.
            behind = true
            await catchUp()
            retryVisibleReads()
            checkEnd()
        }
    }

    /// The directory dropped this feed (sign-out, another workspace, the channel removed). What was
    /// read and not marked yet gets one last attempt, since another workspace does not undo the
    /// reading: the client sends it only while its own sign-in lasts, and a channel that is gone
    /// (`suspend`) gets none. No later mark goes out, and a late answer says nothing about the next
    /// user's lists. The unsent messages and the draft are the `Outbox`'s: another workspace does not end them.
    func retire() {
        if let owed = readTracker?.dispose(), canSend {
            Task {
                let askedAt = SavedOrder.next()
                do {
                    _ = try await client.channelMarkRead(
                        path: .init(channelId: channelID), body: .json(.init(seq: String(owed)))).ok
                } catch {
                    noteRefusal(error, askedAt: askedAt)
                }
            }
        }
        for composer in threadComposers.values { composer.detach(from: self) }
        retired = true
        typing.clear()
        pins.retire()
        for thread in threads.values { thread.retire() }
        threads = [:]
        shownThreads = [:]
        unsent.detach(self)
        uploads.retire()
        changes.retire()
        reactions.retire()
        tasks.retire()
        endCheck?.cancel()
        endCheck = nil
        cancelVerification()
        attachmentSettling?.cancel()
        attachmentSettling = nil
        attachmentSettleAttempts = [:]
        attachmentSettleBudgets = [:]
        unverified = []
    }

    /// The tracker stays with the feed, so a rotation keeps what is still owed and the pause after a
    /// failed mark; its memory of rows seen beyond a gap does not leak into the next visit.
    private func restartReading() {
        readTracker?.beginVisit()
        // Rows of a cached feed can already be on screen when the visit task starts; re-register
        // them after the per-visit memory reset, or they would wait forever for a second onAppear.
        for seq in seenRows { readTracker?.update(seq: seq, onScreen: true) }
    }

    private func makeReadTracker() -> ChannelReadTracker {
        ChannelReadTracker(
            active: readingActive, readThroughSeq: lastReadSeq, dwellPause: readPause, sendPause: readPause,
            clock: clock,
            send: { [weak self] seq in
                guard let self else { throw CancellationError() }
                try await self.postReadMark(seq)
            },
            onReadThrough: { [weak self] seq in
                guard let self else { return }
                self.readThroughSeq = seq
                self.unconfirmedReads = self.readTracker?.unconfirmedReads ?? 0
            },
            canRetry: Self.canRetryMark)
    }

    /// A refusal of a read mark stays one: no access, no channel, a sign-in or a feed that is over. An
    /// outage, a full queue or a timeout passes, and so does a 401 whose session is still here.
    private static func canRetryMark(_ error: any Error) -> Bool {
        if let status = error.apiError?.status { return status >= 500 || [401, 408, 429].contains(status) }
        return error.isOffline
    }

    /// Posts one contiguous read frontier. The server's answer carries the exact counters.
    func postReadMark(_ seq: Int64) async throws {
        guard canSend else { throw CancellationError() }
        let requestedAt = eventClock()
        let answer = try await reading(as: .mark) { [client, channelID] in
            try await client.channelMarkRead(
                path: .init(channelId: channelID), body: .json(.init(seq: String(seq)))
            ).ok.body.json
        }
        guard !retired, let pointer = Int64(answer.lastReadSeq) else { return }
        noteProvenEnd(pointer + Int64(answer.unreadCount))
        if pointer > provenUnread.pointer {
            provenUnread = ProvenUnread(pointer: pointer, count: answer.unreadCount)
        } else if pointer == provenUnread.pointer {
            provenUnread.count = max(provenUnread.count, answer.unreadCount)
        }
        let state = ChannelUnread(
            lastReadSeq: pointer, unreadCount: answer.unreadCount, mentionCount: answer.mentionCount)
        // `read:updated` can bring the same pointer first, and messages counted since then are not
        // in this answer: only a newer pointer replaces the counts here. At a known one the
        // directory decides whether the answer settles them.
        if lastReadSeq.map({ pointer > $0 }) ?? true { updateReadState(state) }
        onRead(state, requestedAt)
        checkEnd()
    }

    /// The marking pause of [seq] finished. Separated from the timer task so a test decides the
    /// exact order in which simultaneous pauses finish.
    func completeMarkWait(_ seq: Int64) async {
        readTracker?.completeDwell(seq)
    }

    /// After a reconnect a failed mark goes out at once.
    public func retryVisibleReads() {
        readTracker?.retryFailed()
    }

    public enum MarkAllOutcome: Sendable, Equatable {
        /// Nothing is unread any more.
        case all
        /// Marked as far as was known at the press, and something is still unread.
        case partly
        case failed
        /// The channel is closed to the reader, and the bar is gone: a failure is not kept for the next one.
        case refused
    }

    /// Marks the channel read: the explicit action of the unread-above bar. It goes no further than
    /// the newest message proven to exist at the press: nobody agreed to what came later. In a
    /// history window that end may be old, so the real one is looked up. The answer never raises
    /// this mark; it is remembered, so a second press covers the rest.
    /// Not async on purpose: call it from the press itself, so that a message handled before the
    /// work starts is not covered.
    @discardableResult
    public func markAllRead() -> Task<MarkAllOutcome, Never> {
        presses += 1
        let press = Press(number: presses, leaves: leaves, end: provenEnd, unread: provenUnread)
        return Task { await markRead(press) }
    }

    /// What was known to exist when the reader pressed.
    private struct Press {
        let number: Int
        let leaves: Int
        let end: Int64
        let unread: ProvenUnread
    }

    private func markRead(_ press: Press) async -> MarkAllOutcome {
        do {
            guard canSend else { throw CancellationError() }
            var end = press.end
            var newest = end
            if !loadedOnce || hasNewer {
                let page = try await reading { [client, channelID] in
                    try await client.messagesList(
                        path: .init(channelId: channelID), query: .init(limit: "1")
                    ).ok.body.json
                }
                guard canSend else { throw CancellationError() }
                // The newer press looks for its end itself.
                guard press.number == presses else { return outcomeNow }
                newest = page.messages.compactMap { Self.message($0)?.seq }.last ?? 0
                noteProvenEnd(newest)
                end = min(end, newest)
            }
            if end > (lastReadSeq ?? 0) {
                try await postReadMark(end)
                // The answer counts what came since the press as well.
                noteLeft(by: press)
            } else {
                noteLeft(by: press, uncounted: newest > max(end, lastReadSeq ?? 0) ? newest : nil)
            }
            if unreadCount > 0 { try await markWhatTheCountProves(press, marked: end) }
            return outcomeNow
        } catch {
            guard canSend, !accessRefused else { return .refused }
            // The newer press goes on, and says how it ends.
            return press.number == presses ? .failed : outcomeNow
        }
    }

    private var outcomeNow: MarkAllOutcome { unreadCount == 0 && uncountedEnd == nil ? .all : .partly }

    /// The first mark went as far as the known positions. The reader's own messages without events
    /// push what the server had counted further, and the rows say how far: one more mark, unless the
    /// reader pressed again.
    private func markWhatTheCountProves(_ press: Press, marked: Int64) async throws {
        guard press.number == presses else { return }
        let end = try await self.end(of: press)
        guard press.number == presses, end > max(marked, lastReadSeq ?? 0) else { return }
        try await postReadMark(end)
        noteLeft(by: press)
    }

    /// Requests that one press may make to find its end, and the rows of each.
    private static let endPages = 10
    private static let endPageSize = 100

    /// The position of the last message that the count before [press] has: it and all below it were
    /// there at that count. Authors and positions never change, so rows read later say the same.
    private func end(of press: Press) async throws -> Int64 {
        var walk = CountedEnd(press.unread, currentUserID: authorID)
        walk.pass(seqAuthorships.drop { $0.seq <= press.unread.pointer }, holes: false)
        for _ in 0..<Self.endPages where walk.left > 0 && canSend && press.number == presses {
            let after = walk.end
            let page = try await reading { [client, channelID] in
                try await client.messagesList(
                    path: .init(channelId: channelID),
                    query: .init(afterSeq: String(after), limit: String(Self.endPageSize))
                ).ok.body.json
            }
            walk.pass(page.messages.compactMap(Self.message).compactMap { message in
                message.seq.map { SeqAuthorship(seq: $0, authorId: message.authorId) }
            }, holes: true)
            if !page.hasMore { break }
        }
        return walk.end
    }

    /// What the last mark left unread. [uncounted]: a position that no count has yet; the next list
    /// settles it.
    private func noteLeft(by press: Press, uncounted end: Int64? = nil) {
        if press.leaves == leaves, press.number == presses {
            uncountedEnd = unreadCount == 0 ? end : nil
            markAllLeftSome = unreadCount > 0 || uncountedEnd != nil
        }
        if let end { onDoubt(end) }
    }

    /// Tells whether the server let the reader in. After a refusal the bar is gone until an answer to a
    /// later request, and the lists are asked what became of the channel.
    private func reading<Answer: Sendable>(
        as kind: RefusedRequest = .page, _ request: @Sendable () async throws -> Answer
    ) async throws -> Answer {
        let askedAt = SavedOrder.next()
        do {
            let answer = try await request()
            noteGranted(askedAt: askedAt)
            return answer
        } catch {
            noteRefusal(error, askedAt: askedAt, of: kind)
            throw error
        }
    }

    /// The server let the reader in. Only a request asked for after the last refusal was heard opens the channel.
    func noteGranted(askedAt moment: Int) {
        guard moment > refusedAt else {
            // The refusal may be the older news, so one more read decides. On screen it comes by itself (`verifyRows`).
            if accessRefused, canSend, !needsVerification { checkAccess() }
            return
        }
        grantedAt = max(grantedAt, moment)
        // The access was lost and came back: whatever was refused meanwhile says nothing of now.
        if refusedRequest == .page { renewTries() }
        refusedRequest = .part
        let wasClosed = accessRefused && !retired
        // Before the pins hear it: they ask for nothing in a closed channel.
        if wasClosed {
            accessRefused = false
            endPauseOfChecks()
        }
        namesTries.noteLetIn()
        changes.noteChannelGranted()
        for thread in threads.values { thread.noteChannelGranted() }
        pins.noteChannelGranted()
        saved.noteChannelGranted(askedAt: moment)
        // The channel may have another feed by now, with an answer of its own.
        guard wasClosed else { return }
        onRefused(nil)
        reopen()
    }

    /// What the refusal hid is back. Nothing tells which events were missed meanwhile.
    private func reopen() {
        behind = true
        // The rows never went from this screen, so it does not go back to them either.
        for screen in places.keys where screenRows[screen]?.isEmpty == false {
            places[screen]?.held = nil
        }
        if !readingScreens.isEmpty { updateReading() }
        for thread in threads.values { thread.noteChannelBack() }
        uploads.noteChannelBack()
        if visits > 0 {
            refreshRight()
            Task { await loadNames() }
        }
        checkEnd()
        // The first page was refused, and a read of something else opened the channel.
        if visits > 0, !loadedOnce, endLoads == 0 { Task { await openAgain() } }
        unsent.noteReopened(channelID)
    }

    /// The rows go from the screen: the reader reads none of them, and their place is kept.
    private func close() {
        // One that is still held stays: the channel closed again before the screen went back to it.
        for screen in Set(screenRows.keys).union(places.keys) where places[screen]?.held == nil {
            if visitors[screen] == false {
                let covered = places[screen]?.covered
                places[screen]?.held = covered
            } else if !followsEnd(on: screen) {
                places[screen, default: Places()].held = screenRows[screen]?.min().map { Place(seq: $0) }
            }
        }
        closings += 1
        accessRefused = true
        typing.clear()
        if !readingScreens.isEmpty { updateReading() }
        for thread in threads.values { thread.noteChannelRefused() }
    }

    /// The server refused the channel just now.
    func noteRefused() { noteRefused(askedAt: SavedOrder.next()) }

    /// Made for a channel that was refused while it had no feed: closed until its first page, or until the read that a
    /// list naming the channel leads to.
    func startClosed() {
        refusedAt = SavedOrder.next()
        pins.noteChannelRefused()
        close()
    }

    /// The same for the whole workspace: who is in the channel is for a later read to say as well. One that is out asks once
    /// more by itself. A conversation has its people from the lists.
    func noteWorkspaceRefused(askedAt moment: Int) {
        noteRefused(askedAt: moment)
        guard !isConversation else { return }
        (knownNames, roster, namesTaken) = ([:], [], true)
        if !namesAreOut { namesRequested = false }
    }

    /// The first refusal of an open channel.
    private func lose() {
        close()
        // A press under way ends here: its answers bring no bar back.
        presses += 1
        markAllLeftSome = false
        uncountedEnd = nil
        // The lists may end that.
        onDoubt(nil)
        // What a check of the rows waits for is no reason to keep the channel closed.
        if isCheckAsleep { cancelVerification() }
        verifyRows()
    }

    /// The server refused the channel to a request that was asked for at [moment]: a page, a mark, a thread, a
    /// reaction, the pins, the saved marks, the members, "About". Everything goes, also what a later request brought. The
    /// feed's next read tells what holds now.
    func noteRefused(askedAt moment: Int, of request: RefusedRequest = .part) {
        // The channel may have another feed by now.
        guard !retired else { return onRefusedLate(moment) }
        // Once until the channel is let in: the check itself waits longer with each refusal.
        if request != .part, refusedRequest == .part { pauseBeforeCheck() }
        if request.rawValue > refusedRequest.rawValue { refusedRequest = request }
        saved.noteChannelRefused(askedAt: moment)
        // Nothing asked for until now opens the channel.
        refusedAt = SavedOrder.next()
        // A page that is out may lack what no event told since.
        returns += 1
        unverified = Set(messages.compactMap(\.seq))
        // No reaction or task shows until a read asked for from now on brings it.
        reactions.refuse()
        tasks.refuse()
        onRefused((moment, refusedAt))
        pins.noteChannelRefused()
        changes.noteChannelRefused()
        if !accessRefused { lose() }
    }

    /// What the bar over the feed says; nil: there is nothing to say.
    public var unreadBar: UnreadBar? {
        guard canSend, !accessRefused else { return nil }
        let above = UnreadAboveCounter(
            unread: unreadState, messages: seqAuthorships, currentUserID: authorID,
            liveReachesEnd: loadedOnce && !hasNewer
        ).count(firstVisibleSeq: firstVisibleSeq, readThroughSeq: readThroughSeq, readHere: unconfirmedReads)
        if above > 0 { return .above(above) }
        guard markAllLeftSome else { return nil }
        if unreadCount > unconfirmedReads { return .left(unreadCount - unconfirmedReads) }
        return uncountedEnd.map { $0 > readThroughSeq } == true ? .uncounted : nil
    }

    /// Where "go to the first unread" leads, and whether that row is already loaded. Rows read in
    /// this visit count before the server confirms them. Loaded rows that merely start later do
    /// not stand in for the first unread one: going there would skip the messages in between.
    public var firstUnreadDestination: (seq: Int64, loaded: Bool)? {
        guard let state = unreadState else { return nil }
        let basis = ChannelUnread(
            lastReadSeq: max(readThroughSeq, state.lastReadSeq), unreadCount: state.unreadCount,
            mentionCount: state.mentionCount)
        guard let seq = firstUnreadPosition(unread: basis, messages: seqAuthorships, currentUserID: authorID)
        else { return nil }
        return (seq, messages.contains { $0.seq == seq })
    }

    /// The channel has a message at [seq], whether or not it is shown here.
    func noteProvenEnd(_ seq: Int64) {
        provenEnd = max(provenEnd, seq)
    }

    /// A row a navigation led to. It is worth acting on only while that navigation is the last one.
    public struct Landing: Equatable, Sendable {
        public let id: String
        public let seq: Int64
        fileprivate let generation: Int
    }

    public enum FirstUnreadOutcome: Equatable, Sendable {
        /// Already among the shown rows; nothing was replaced.
        case shown(Landing)
        /// A window was opened. nil: it does not show who the first unread message is from.
        case opened(Landing?)
        case superseded
        case failed(seq: Int64)
        /// Nothing is unread any more.
        case nothing
    }

    /// Goes to the first unread message of somebody else. The position asked for can turn out to be
    /// the reader's own message; then the loaded rows lead on from there.
    public func goToFirstUnread() async -> FirstUnreadOutcome {
        guard let first = firstUnreadDestination else { return .nothing }
        if first.loaded {
            endDestination()
            if let landing = landing(on: first.seq) { return .shown(landing) }
        }
        var target = first.seq
        for _ in 0..<Self.firstUnreadWindows {
            switch await jump(to: target) {
            case .failed: return .failed(seq: target)
            case .superseded: return .superseded
            case .opened: break
            }
            guard let next = firstUnreadDestination else { return .opened(nil) }
            if next.loaded, let landing = landing(on: next.seq) {
                if next.seq != target { noteJump(to: next.seq) }
                return .opened(landing)
            }
            // A whole window of own messages: what comes after it is the next candidate.
            guard next.seq > target else { break }
            target = next.seq
        }
        return .opened(nil)
    }

    /// Windows one press may open in search of somebody else's message.
    private static let firstUnreadWindows = 4

    private func landing(on seq: Int64) -> Landing? {
        messages.first { $0.seq == seq }.map { Landing(id: $0.id, seq: seq, generation: historyGeneration) }
    }

    /// Whether no other navigation has taken over since [landing] was reached, and the channel is open.
    public func isCurrent(_ landing: Landing) -> Bool {
        !isClosed && landing.generation == historyGeneration && messages.contains { $0.id == landing.id }
    }

    /// Clears the pill's count when the reader returns to the newest end.
    public func clearNewBelow() {
        newBelowCount = 0
    }

    /// The newest page (on open, and again on return). Keeps older pages already loaded when the
    /// new page overlaps them. False when the page could not be fetched.
    @discardableResult
    public func loadLatest() async -> Bool { await loadNewest(byItself: false) }

    /// [byItself]: nobody asked for it. Then it takes no row from a reader who is up in the history: too far
    /// behind, the feed stays short of its end, and goes on once they are at its last row.
    @discardableResult
    private func loadNewest(byItself: Bool) async -> Bool {
        var fetched = false
        endLoads += 1
        defer {
            endLoads -= 1
            checkEnd()
        }
        let catchUpsAtRequest = catchUps
        let asked = askedNow
        beginNavigation()
        // This load owns the navigation while the generation stays at its own increment. The
        // gap branch advances it once more for itself; anyone else's advance means the rows and
        // the window state now belong to a newer navigation, however this page turned out.
        var ownership = historyGeneration
        do {
            let page = try await client.messagesList(path: .init(channelId: channelID)).ok.body.json
            // A window requested after this page must not be replaced by the older answer.
            guard ownership == historyGeneration else { return false }
            let arrivalBeforeCommit = highestArrivalSeq
            let latest = History(page)
            let gapAfter = contiguousEnd.flatMap { end in latest.rows.first?.seq.map { $0 > end + 1 } == true ? end : nil }
            let staysShort = byItself && someoneIsUp && gapAfter.map { !someoneIsPast($0) } ?? false
            if let gapAfter, staysShort {
                stayShort(at: gapAfter, of: latest, asked: asked)
            } else if gapAfter != nil {
                // A gap: what was shown is no longer contiguous with the newest page.
                beginNavigation()
                ownership = historyGeneration
                replaceRows(with: latest, asked: asked)
                hasOlder = page.hasMore
                olderFailed = false
            } else {
                let wasEmpty = messages.isEmpty
                merge(latest, asked: asked)
                if !loadedOnce || wasEmpty { hasOlder = page.hasMore }
            }
            loadedOnce = true
            if !staysShort {
                hasNewer = false
                newBelowCount = 0
                highestArrivalSeq = messages.last?.seq
            }
            newerFailed = false
            // What arrived before this commit is either in the page or reconciled below: a
            // capture left over from an abandoned window load must not leak into the next one.
            missedArrivalSeq = nil
            let end = messages.last?.seq ?? 0
            let arrival = messages.isEmpty ? 0 : arrivalBeforeCommit ?? 0
            if !staysShort, arrival > end || catchUpsAtRequest != catchUps {
                // A live event arrived while this page was in flight, or a reconnect found a window
                // here and fetched nothing. Fetch it now instead of hiding it until another event.
                hasNewer = true
                owesEnd = true
                if arrival > end { newBelowCount = Int(arrival - end) }
                highestArrivalSeq = max(arrival, end)
                await loadForward(toEnd: true, byItself: byItself)
            }
            // The reconciliation await may have cost this load the navigation; only the owner
            // may clear a failure a newer opening reported.
            if ownership == historyGeneration {
                // The newest page is not what a reader waits for whose jump failed.
                if destination?.failed != true { loadFailure = nil }
                destination?.incomplete = false
                if !hasNewer { behind = false }
            }
            fetched = true
        } catch {
            noteRefusedPage(error, asked: asked)
            if ownership == historyGeneration, !Self.isCancellation(error) { loadFailure = WorkspaceFailure(error) }
        }
        await loadNames()
        // A live message that came while the first page was on its way.
        if loadedOnce, missedWhileLoading {
            missedWhileLoading = false
            missedArrivalSeq = nil
            if !(await catchUp()) {
                missedWhileLoading = true
                fetched = false
            }
        }
        // True only while this load still owns the outcome: the awaits above give a newer
        // navigation (a jump, or this feed's own catch-up chain) the chance to supersede it,
        // and the caller clears window state only for the navigation that is still in charge.
        return fetched && ownership == historyGeneration
    }

    /// The rows end at [end], far from the newest page. What came live past the hole goes with it: the way to the
    /// end brings it.
    private func stayShort(at end: Int64, of page: History, asked: Asked) {
        let newest = max(page.rows.last?.seq ?? 0, highestArrivalSeq ?? 0, messages.last?.seq ?? 0)
        messages.removeAll { ($0.seq ?? 0) > end }
        noteProvenEnd(newest)
        (hasNewer, owesEnd) = (true, true)
        newBelowCount = Int(newest - end)
        highestArrivalSeq = newest
        // Nothing of the page joins the rows, but it was let in.
        var none = page
        none.rows = []
        merge(none, asked: asked)
    }

    /// A `message:new` arrived before the first page: caught up once that page is in.
    private var missedWhileLoading = false

    /// The last `seq` of the unbroken run from the first message shown: a message sent here can
    /// land past messages not loaded yet.
    private var contiguousEnd: Int64? {
        guard var end = messages.first?.seq else { return nil }
        for message in messages.dropFirst() {
            guard let seq = message.seq, seq == end + 1 else { break }
            end = seq
        }
        return end
    }

    /// Where a catch-up starts: the contiguous end, or 0 for a channel known to be empty (its
    /// first live message may already be past messages never seen).
    private var catchUpEnd: Int64? {
        if let contiguousEnd { return contiguousEnd }
        return loadedOnce && messages.isEmpty && !hasOlder ? 0 : nil
    }

    /// A message that arrived live (UL-506, `message:new`). One that does not join what is shown
    /// (messages were missed) triggers a catch-up instead of leaving a hole. False when that
    /// catch-up did not get to the end: the message is shown anyway, unless the rows are short of the end now, and
    /// the caller tries the catch-up again.
    @discardableResult
    public func receive(_ message: FeedMessage) async -> Bool {
        guard let seq = message.seq else { return true }
        noteProvenEnd(seq)
        // The answer to the send may be lost: then this is all that tells about it.
        if endsJump(message) { return await showOwn(message)?.value ?? true }
        guard loadedOnce else {
            // The page on its way may have been taken before this message.
            missedWhileLoading = true
            missedArrivalSeq = max(missedArrivalSeq ?? 0, seq)
            return true
        }
        if windowLoadInProgress { missedArrivalSeq = max(missedArrivalSeq ?? 0, seq) }
        if hasNewer {
            // A window is a snapshot: a live row is never appended across the gap below it. Its
            // seq counts what waits below; repeated or out-of-order events do not count twice.
            countBelow(seq)
            return true
        }
        if let end = catchUpEnd, seq > end + 1 {
            if await catchUp() { return true }
            if hasNewer {
                // The catch-up kept the rows for a reader up in them: the message waits below, as above.
                countBelow(seq)
                return false
            }
            merge([message])
            highestArrivalSeq = max(highestArrivalSeq ?? 0, seq)
            return false
        }
        merge([message])
        highestArrivalSeq = max(highestArrivalSeq ?? 0, seq)
        return true
    }

    private func countBelow(_ seq: Int64) {
        let countedThrough = highestArrivalSeq ?? messages.last?.seq ?? 0
        guard seq > countedThrough else { return }
        newBelowCount += Int(seq - countedThrough)
        highestArrivalSeq = seq
    }

    /// The reader wrote [message] after they set out for the destination: the newer wish.
    private func endsJump(_ message: FeedMessage) -> Bool {
        destination?.written.contains(message.clientMsgId.lowercased()) ?? false
    }

    /// The worker settled an image (`file:ready`). The settlement is remembered even when this
    /// feed does not have its message yet; a page or a live row read before it is then corrected
    /// as it arrives instead of staying PENDING.
    public func settleAttachment(fileID: String, messageID: String, settlement: AttachmentSettlement) {
        guard !retired else { return }
        attachmentSettlements.remember(settlement, for: fileID)
        threads[messageID]?.settleRoot()
        guard let messageIndex = messages.firstIndex(where: { $0.id == messageID }) else { return }
        let message = messages[messageIndex]
        guard let attachmentIndex = message.attachments.firstIndex(where: { $0.fileId == fileID }),
            let settled = message.attachments[attachmentIndex].applying(settlement)
        else { return }
        var attachments = message.attachments
        attachments[attachmentIndex] = settled
        merge([message.replacingAttachments(attachments)])
    }

    private func rememberSettledImages(of message: FeedMessage) {
        for attachment in message.attachments where attachment.isInlineImage {
            switch attachment.status {
            case .ready:
                pageSettlements.remember(
                    .ready(width: attachment.width, height: attachment.height), for: attachment.fileId)
            case .rejected: pageSettlements.remember(.rejected, for: attachment.fileId)
            case .pending, .unknown: break
            }
        }
    }

    func applyingKnownSettlements(to message: FeedMessage) -> FeedMessage {
        var attachments = message.attachments
        var changed = false
        for index in attachments.indices {
            let fileID = attachments[index].fileId
            guard let settlement = attachmentSettlements[fileID] ?? pageSettlements[fileID],
                let settled = attachments[index].applying(settlement)
            else { continue }
            attachments[index] = settled
            changed = true
        }
        return changed ? message.replacingAttachments(attachments) : message
    }

    /// An edit or a deletion that arrived live (`message:updated`, `message:deleted`): the shown
    /// copy is replaced in place; a message not loaded is left to its page.
    public func replace(_ message: FeedMessage) {
        threads[message.id]?.applyRoot(message)
        updateHeld(message)
        // Also of a message that is not loaded.
        if changes.isOwn(message) { unsent.lost.hear([message]) }
        guard messages.contains(where: { $0.id == message.id }) else {
            if let kept = pendingChanges[message.id], kept.version >= message.version { return }
            if pendingChanges.count >= pendingChangesLimit {
                pendingChanges.removeAll()
                // A page on its way may be from before them: its rows are read again once it is in.
                returns += 1
            }
            pendingChanges[message.id] = message
            changes.noteConfirmed(message)
            return
        }
        merge([message])
    }

    /// One message as the server has it now; nil when the server does not show it. The caller decides
    /// what to do with it: the feed may be showing another part of the history.
    func storedCopy(id: String, seq: Int64) async throws -> FeedMessage? {
        let page = try await reading { [client, channelID] in
            try await client.messagesList(
                path: .init(channelId: channelID), query: .init(afterSeq: String(seq - 1), limit: "1")
            ).ok.body.json
        }
        return page.messages.compactMap(Self.message).first { $0.id == id }
    }

    /// After a reconnect: what was posted while the socket was down, by `afterSeq` from the last
    /// message shown, then the newest page again, so edits and deletions made meanwhile show too
    /// (the version-aware merge keeps whichever copy is newer). Too far behind (`hasMore`), the
    /// newest page replaces the feed. False when a request failed: the caller tries again.
    @discardableResult
    public func catchUp() async -> Bool {
        // Tried once for a connection: from there the feed goes on by itself (`checkEnd`), and the caller only
        // hears that it is not at the end yet.
        if isStuck, isHeld || triedEndAt == accessChanges { return false }
        catchUps += 1
        grantAttachmentSettlingRound()
        endLoads += 1
        defer {
            endLoads -= 1
            checkEnd()
        }
        // A history window does not follow the live end; leaving it fetches the newest page. Its own
        // rows are read again beside the catch-up (`noteReconnected`).
        if hasNewer {
            if isStuck {
                triedEndAt = accessChanges
                _ = await reachEnd()
                return !isStuck
            }
            // The visit has not reached the place it was opened for: the caller keeps its retry. A
            // reader who has scrolled up from the newest row is reading, and is left there.
            // Between two screens nobody is there to be taken anywhere.
            guard visits > 0, destination?.incomplete == true, windowLoadInProgress || followsEnd else { return true }
            return windowLoadInProgress || isHeld ? false : await openAgain()
        }
        // The reader is on the way to another place: this load must not take that over. The window
        // makes up for what was missed; if it fails, the look past the end does (`behind`). Nothing
        // looks there before the first page, so then the caller keeps its retry.
        if windowLoadInProgress {
            behind = true
            return loadedOnce
        }
        // The server said when it takes requests again; the caller tries once more.
        guard !isHeld else { return false }
        // The visit has not opened yet: at the place it was opened for, if there is one.
        guard loadedOnce else { return visits > 0 ? await openAgain() : await loadLatest() }
        guard let end = catchUpEnd else {
            return await loadLatest()
        }
        let started = historyGeneration
        let asked = askedNow
        do {
            let page = try await client.messagesList(
                path: .init(channelId: channelID), query: .init(afterSeq: String(end))
            ).ok.body.json
            guard started == historyGeneration else {
                // The navigation that took over may fail and leave these rows as they are.
                behind = true
                // Not there yet, unless the reader is at another place now.
                return windowLoadInProgress || hasNewer && !isStuck
            }
            if !page.hasMore { merge(History(page), asked: asked) }
            // The rows can have stayed for a reader up in them, on another screen.
            return await loadNewest(byItself: true) && !isStuck
        } catch {
            noteRefusedPage(error, asked: asked)
            return Self.isCancellation(error)
        }
    }

    /// The page before the first message shown (scrolling up).
    public func loadOlder() async {
        guard hasOlder, !loadingOlder, let first = messages.first?.seq else { return }
        loadingOlder = true
        defer { loadingOlder = false }
        let started = historyGeneration
        let asked = askedNow
        do {
            let page = try await client.messagesList(
                path: .init(channelId: channelID), query: .init(beforeSeq: String(first))
            ).ok.body.json
            guard started == historyGeneration else { return }
            let basis = lastReadSeq ?? messages.last?.seq ?? 0
            let foreign = foreignRows(after: basis)
            let history = History(page)
            merge(history, asked: asked)
            endFailedJump(reaching: history.rows.compactMap(\.seq))
            // These rows explain a part of the settled count, and nothing that was lost since.
            answeredQuestion?.unexplained -= foreignRows(after: basis) - foreign
            hasOlder = page.hasMore
            olderFailed = false
        } catch {
            noteRefusedPage(error, asked: asked)
            if started == historyGeneration, !Self.isCancellation(error) { olderFailed = true }
        }
    }

    public enum SendOutcome: Equatable, Sendable {
        /// Stored and on its way.
        case queued(id: String)
        /// Nothing to send, too long, a file that is not uploaded, or no channel to send to.
        case refused
        /// The device could not store it, so it is not sent either: the text has to stay where it is.
        case notStored
    }

    /// Sends [text] with the attached files: onto the device and into the outbox at once, then to the server. With
    /// [evenIfNotStored] a full disk does not stop it; it is then lost if the app ends first.
    @discardableResult
    public func send(_ text: String, evenIfNotStored: Bool = false) -> SendOutcome {
        let outcome = put(text, evenIfNotStored: evenIfNotStored)
        if case .queued = outcome { unsent.startSending(in: channelID) }
        return outcome
    }

    /// Sends the draft with the attached files. It leaves the composer, and the device, only once the message is in
    /// the outbox, whose record names it: the app can end in between.
    func sendDraft(evenIfNotStored: Bool) -> SendOutcome {
        let text = prepareDraftForSend()
        let outcome = put(text, evenIfNotStored: evenIfNotStored, drafts: unsent.drafts.ids(at: place))
        switch outcome {
        case .queued:
            unsent.drafts.clear(place)
            unsent.startSending(in: channelID)
        case .notStored: unsent.drafts.renew(place)
        case .refused: break
        }
        return outcome
    }

    /// Puts [text] and the attached files into the outbox as "sending". `send` then delivers it. The
    /// files leave the composer only once the message is there. [drafts]: as in `Outbox.add`.
    func put(_ text: String, evenIfNotStored: Bool = false, drafts: Set<String>? = nil) -> SendOutcome {
        let body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard canSend, let files = uploads.ready, Self.fits(body, hasFiles: !files.isEmpty) else { return .refused }
        let outcome = unsent.add(
            body, files: files, picks: mentionPicks, drafts: drafts, to: channelID, evenIfNotStored: evenIfNotStored)
        if case .queued(let id) = outcome {
            uploads.clear()
            destination?.written.insert(id.lowercased())
            // Writing takes the reader to the end, where the message is.
            followsEnd = true
        }
        return outcome
    }

    /// Sends a failed message again, with its own `clientMsgId`.
    public func retry(_ clientMsgId: String) {
        guard prepareRetry(clientMsgId) else { return }
        unsent.startSending(in: channelID)
    }

    /// Marks a failed message "sending" again; false when it is not failed (already on its way).
    func prepareRetry(_ clientMsgId: String) -> Bool {
        canSend && unsent.prepareRetry(clientMsgId, in: channelID)
    }

    /// Drops a failed message from the outbox. False when the device could not remove it: it stays,
    /// and the user is told.
    @discardableResult
    public func discard(_ clientMsgId: String) -> Bool {
        unsent.discard(clientMsgId, in: channelID)
    }

    /// After a failed `discard`: a restart may send it all the same, which the user is told.
    public func mayStillGo(_ clientMsgId: String) -> Bool { unsent.mayStillGo(clientMsgId) }

    /// Longest body (MESSAGE_BODY_MAX_LENGTH), counted as the server counts: UTF-16 units.
    public static let maxLength = 4000

    /// A message with files needs no text.
    public static func fits(_ text: String, hasFiles: Bool = false) -> Bool {
        let body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return (hasFiles || !body.isEmpty) && body.utf16.count <= maxLength
    }

    /// The server stored a message of this outbox. [restored]: from before the app's start, so it must
    /// not take the reader anywhere.
    func showStored(_ message: FeedMessage, restored: Bool) {
        guard !retired, message.seq != nil else { return }
        if restored {
            followUp = Task { await receive(message) }
            return
        }
        showOwn(message)
    }

    /// Shows a stored message written in this visit. The reader belongs with it at the live end, unless
    /// they set out for another place after writing it. Returns the load a catch-up can make up for if
    /// it fails; a window is not caught up, it offers its end itself.
    @discardableResult
    private func showOwn(_ message: FeedMessage) -> Task<Bool, Never>? {
        guard let seq = message.seq else { return nil }
        let takesOver = endsJump(message)
        let leaving = destination != nil && !takesOver
        if hasNewer, leaving {
            followUp = Task { await receive(message) }
            return nil
        }
        if takesOver { endDestination() }
        if hasNewer {
            // An own send belongs to the live end: writing leaves the history window. Keep the
            // stored copy even if that fetch fails, rather than losing it with the outbox row.
            cancelVerification()
            messages = []
            hasOlder = true
            merge([message])
            // The window state is cleared only when this return to the live end still owns
            // the navigation: a jump that superseded it keeps its target and its controls.
            owesEnd = true
            _ = followToEnd(settling: true)
            return nil
        }
        let joins = contiguousEnd.map { seq <= $0 + 1 } ?? true
        merge([message])
        // Others wrote in between: fetch the newest page so no hole is left above the message. The
        // same when this message took over the jump that was to open the feed.
        guard !joins || (takesOver && !loadedOnce) else { return nil }
        guard leaving else { return followToEnd(settling: false) }
        followUp = Task { await catchUp() }
        return nil
    }

    /// Loads the newest page for a stored message, unless a newer navigation starts before the load
    /// does: that one has the feed. False when the page did not come.
    private func followToEnd(settling: Bool) -> Task<Bool, Never> {
        let queued = historyGeneration
        let loading = Task {
            guard queued == historyGeneration else { return true }
            let loaded = await loadLatest()
            if loaded, settling { settleAtEnd() }
            return loaded
        }
        followUp = Task { _ = await loading.value }
        return loading
    }

    private static let attachmentSettlePauses: [Duration] = [.seconds(2), .seconds(5), .seconds(10)]
    private static let attachmentSettleTargets = 3
    private static let attachmentSettleBaseBudget = 3
    private static let attachmentSettleRoundBudget = 3
    private static let attachmentSettleMaximumBudget = 9

    private func attachmentSettleBudget(for fileID: String) -> Int {
        attachmentSettleBudgets[fileID] ?? Self.attachmentSettleBaseBudget
    }

    /// One extra small round for files still pending, capped for the life of the feed. `merge`
    /// deliberately never calls this: ordinary new messages must not reset the budget.
    private func grantAttachmentSettlingRound() {
        for message in messages {
            for attachment in message.attachments where attachment.isInlineImage && attachment.status == .pending {
                let budget = attachmentSettleBudget(for: attachment.fileId)
                attachmentSettleBudgets[attachment.fileId] = min(
                    Self.attachmentSettleMaximumBudget, budget + Self.attachmentSettleRoundBudget)
            }
        }
        scheduleAttachmentSettling()
    }

    private func scheduleAttachmentSettling() {
        guard !retired, attachmentSettling == nil,
            !pendingAttachmentTargets(covered: []).isEmpty
        else { return }
        attachmentSettling = Task { await self.settlePendingAttachments() }
    }

    /// The messages with a pending inline image that still has budget, newest first. [covered]
    /// holds files already read by another target in this one round.
    private func pendingAttachmentTargets(covered: Set<String>) -> [(seq: Int64, fileIDs: [String])] {
        messages.compactMap { message in
            guard let seq = message.seq else { return nil }
            let fileIDs = message.attachments.filter {
                $0.isInlineImage && $0.status == .pending && !covered.contains($0.fileId)
                    && (attachmentSettleAttempts[$0.fileId] ?? 0) < attachmentSettleBudget(for: $0.fileId)
            }.map(\.fileId)
            return fileIDs.isEmpty ? nil : (seq, fileIDs)
        }.sorted { $0.seq > $1.seq }
    }

    private func settlePendingAttachments() async {
        defer {
            attachmentSettling = nil
            // A reconnect or revisit during this round may have added budget. It gets its own
            // delayed round here rather than being lost because the old task was still active.
            scheduleAttachmentSettling()
        }
        for pause in Self.attachmentSettlePauses {
            await clock.pause(until: clock.now + pause)
            await Self.pause(clock) { heldUntil }
            guard !Task.isCancelled, !retired else { return }
            var covered: Set<String> = []
            var reads = 0
            while reads < Self.attachmentSettleTargets {
                guard let target = pendingAttachmentTargets(covered: covered).first else { break }
                await rereadAttachmentPage(around: target.seq, fileIDs: target.fileIDs, covered: &covered)
                reads += 1
                guard !Task.isCancelled, !retired else { return }
            }
            guard messages.contains(where: { message in
                message.attachments.contains { $0.isInlineImage && $0.status == .pending }
            }) else { return }
        }
    }

    private func rereadAttachmentPage(around seq: Int64, fileIDs: [String], covered: inout Set<String>) async {
        let started = historyGeneration
        let asked = askedNow
        // Even a failed read is one of the file's bounded attempts, and it is never chosen again
        // in this round. Colocated files are counted below only when the page really covers them.
        var counted: Set<String> = []
        for fileID in fileIDs {
            counted.insert(fileID)
            covered.insert(fileID)
            attachmentSettleAttempts[fileID, default: 0] += 1
        }
        do {
            let page = try await client.messagesList(
                path: .init(channelId: channelID),
                query: .init(aroundSeq: String(seq), limit: String(Self.livePageSize))
            ).ok.body.json
            guard started == historyGeneration, !retired else { return }
            let history = History(page)
            for row in history.rows {
                for attachment in row.attachments where attachment.isInlineImage && attachment.status == .pending {
                    covered.insert(attachment.fileId)
                    if counted.insert(attachment.fileId).inserted {
                        attachmentSettleAttempts[attachment.fileId, default: 0] += 1
                    }
                }
            }
            merge(history, asked: asked)
        } catch {
            noteRefusedPage(error, asked: asked)
        }
    }

    /// The pins and the saved marks: a visit, a reconnect, a return. Not one whose tries are used up.
    func refetchLists() {
        pins.refetch()
        saved.refetch()
    }

    /// Every part may be asked for again, also one that was refused again and again: see `RefusedTries`.
    func renewTries() {
        namesTries = RefusedTries()
        changes.renewTries()
        pins.renewTries()
        saved.renewTries()
        uploads.renewTries(isOpen: !accessRefused && canSend)
        for thread in threads.values { thread.renewTries() }
    }

    /// Something about the channel or its members has changed. What was given up is asked for now, and nothing else.
    func noteMembershipChanged() {
        guard !retired else { return }
        let (pinsWait, savedWait, namesWait) = (pins.gaveUp, saved.gaveUp, namesTries.isUsedUp)
        renewTries()
        // A closed channel asks when it is let in.
        guard !accessRefused, canSend else { return }
        if pinsWait { pins.refetch() }
        if savedWait { saved.refetch() }
        if namesWait { Task { await loadNames() } }
    }

    /// Asked again by the next load when the channel was closed to this request.
    private func loadNames() async {
        guard !isConversation, !namesRequested, !accessRefused, !namesTries.isUsedUp else { return }
        (namesRequested, namesAreOut) = (true, true)
        let askedAt = SavedOrder.next()
        let members: [Operations.ChannelListMembers.Output.Ok.Body.JsonPayload.MembersPayloadPayload]
        do {
            members = try await client.channelListMembers(
                path: .init(slug: workspaceSlug, channelId: channelID)
            ).ok.body.json.members
        } catch {
            namesAreOut = false
            if Self.closesChannel(error) {
                namesRequested = false
                namesTries.noteRefused()
                noteRefused(askedAt: askedAt)
            } else if Self.isCancellation(error) {
                // The screen has gone, and the names are still owed: the next load asks.
                namesRequested = false
            } else if askedAt < refusedAt {
                // It says nothing of now, as an answer of before the refusal.
                namesRequested = false
                await loadNames()
            } else if namesTaken {
                namesRequested = false
            }
            return
        }
        namesAreOut = false
        guard askedAt > refusedAt else {
            // Of before the last refusal: asked for once more, now or when the channel opens.
            namesRequested = false
            return await loadNames()
        }
        namesTaken = false
        knownNames = Dictionary(members.map { ($0.userId, $0.name) }, uniquingKeysWith: { first, _ in first })
        roster = members.map { MentionCandidate(userId: $0.userId, name: $0.name) }
    }

    /// Puts [page] in the place of the rows shown. A row in both keeps its newer version: its edit or
    /// deletion can have come after the page was read.
    private func replaceRows(with page: History, asked: Asked) {
        cancelVerification()
        let shown = Dictionary(messages.map { ($0.id, $0) }, uniquingKeysWith: { _, new in new })
        var page = page
        page.rows = page.rows.map { $0.replacing(shown[$0.id]) }
        messages = []
        merge(page, asked: asked)
    }

    /// Adds [incoming] by `seq`, a stored message replacing its older copy (same id). [asked]:
    /// when their page was.
    private func merge(_ incoming: [FeedMessage], asked: Asked? = nil) {
        var byID = Dictionary(messages.map { ($0.id, $0) }, uniquingKeysWith: { _, new in new })
        /// Rows whose reactions and tasks only a read may tell.
        var unread: [FeedMessage] = []
        for var message in incoming {
            rememberSettledImages(of: message)
            message = message.replacing(pendingChanges.removeValue(forKey: message.id))
            // Of equal ones the page's: the other may be from an own reply, which knows no other repliers.
            message.thread = ThreadSummary.newer(
                message.thread, than: pendingSummaries.removeValue(forKey: message.id))
            message = applyingKnownSettlements(to: message)
            if asked == nil, byID[message.id] == nil {
                if accessRefused {
                    unread.append(message)
                } else {
                    reactions.begin(message.id)
                    if !tasks.begin(message.id) { unread.append(message) }
                }
            }
            byID[message.id] = message.replacing(byID[message.id])
            updateHeld(message)
            if let seq = message.seq, message.authorId.caseInsensitiveCompare(authorID) == .orderedSame {
                readTracker?.noteOwn(seq: seq)
            }
        }
        reactions.keep(Set(byID.keys))
        tasks.keep(Set(byID.keys))
        messages = byID.values.sorted { ($0.seq ?? 0) < ($1.seq ?? 0) }
        noteProvenEnd(messages.last?.seq ?? 0)
        if let edited = changes.edit?.messageID, let copy = byID[edited] { changes.noteConfirmed(copy) }
        // A wholesale jump can replace rows without SwiftUI delivering every disappearance (for
        // example while the app is inactive). Only rows still loaded may keep a dwell timer.
        let loadedSeqs = Set(messages.compactMap(\.seq))
        if let asked {
            let seqs = incoming.compactMap(\.seq)
            if asked.returns == returns { unverified.subtract(seqs) } else { unverified.formUnion(seqs) }
            noteGranted(askedAt: asked.access)
        }
        unverified.formUnion(unread.compactMap(\.seq))
        unverified.formUnion(doubtfulSeqs)
        unverified.formIntersection(loadedSeqs)
        verifyRows()
        if !visibleSeqs.isSubset(of: loadedSeqs) {
            visibleSeqs.formIntersection(loadedSeqs)
            for screen in Array(screenRows.keys) { screenRows[screen]?.formIntersection(loadedSeqs) }
            updateReading()
        }
        // A message stored from another attempt (or seen in a page first) leaves the outbox.
        let own = incoming.filter { $0.authorId.caseInsensitiveCompare(authorID) == .orderedSame }
        unsent.confirm(Set(own.map(\.clientMsgId)), in: channelID)
        unsent.lost.hear(own)
        pins.learn(incoming)
        scheduleAttachmentSettling()
    }

    nonisolated static func message(
        _ payload: Operations.MessagesList.Output.Ok.Body.JsonPayload.MessagesPayloadPayload
    ) -> FeedMessage? {
        guard let seq = Int64(payload.seq) else { return nil }
        return FeedMessage(
            id: payload.id, clientMsgId: payload.clientMsgId.lowercased(), seq: seq, authorId: payload.authorId,
            body: payload.body, createdAt: payload.createdAt, editedAt: payload.editedAt,
            deletedAt: payload.deletedAt, deletedByModerator: payload.deletedByModerator,
            version: payload.version, attachments: attachments(payload.attachments),
            thread: payload.thread.map {
                ThreadSummary(
                    replyCount: $0.replyCount, lastReplyAt: $0.lastReplyAt, recentReplierIDs: $0.recentReplierIds)
            }, forwarded: ForwardedOriginal(payload.forwarded))
    }

    private nonisolated static func attachments(
        _ payloads: Operations.MessagesList.Output.Ok.Body.JsonPayload.MessagesPayloadPayload.AttachmentsPayload?
    ) -> [FeedAttachment] {
        (payloads ?? []).map {
            FeedAttachment(
                fileId: $0.fileId, name: $0.name, mime: $0.mime, size: $0.size,
                status: FeedAttachmentStatus(rawValue: $0.status), width: $0.width, height: $0.height)
        }
    }

    nonisolated static func message(
        _ payload: Operations.MessagesCreate.Output.Created.Body.JsonPayload
    ) -> FeedMessage? {
        guard let seq = Int64(payload.seq) else { return nil }
        return FeedMessage(
            id: payload.id, clientMsgId: payload.clientMsgId.lowercased(), seq: seq, authorId: payload.authorId,
            body: payload.body, createdAt: payload.createdAt, editedAt: payload.editedAt,
            deletedAt: payload.deletedAt, deletedByModerator: payload.deletedByModerator,
            version: payload.version, attachments: attachments(payload.attachments),
            forwarded: ForwardedOriginal(payload.forwarded))
    }

    private nonisolated static func attachments(
        _ payloads: Operations.MessagesCreate.Output.Created.Body.JsonPayload.AttachmentsPayload?
    ) -> [FeedAttachment] {
        (payloads ?? []).map {
            FeedAttachment(
                fileId: $0.fileId, name: $0.name, mime: $0.mime, size: $0.size,
                status: FeedAttachmentStatus(rawValue: $0.status), width: $0.width, height: $0.height)
        }
    }

    private nonisolated static func isCancellation(_ error: any Error) -> Bool {
        if error is CancellationError { return true }
        if let error = error as? ClientError { return isCancellation(error.underlyingError) }
        return (error as? URLError)?.code == .cancelled
    }
}

extension MessageFeed: ChangeTarget {
    func confirmed(_ messageID: String) -> FeedMessage? { messages.first { $0.id == messageID } }

    func position(of message: FeedMessage) -> Int64? { message.seq }

    func update(_ messageID: String, body: String, version: Int) async throws -> (copy: FeedMessage?, version: Int) {
        try await telling {
            let answer = try await client.messagesUpdate(
                path: .init(channelId: channelID, messageId: messageID), body: .json(.init(body: body, version: version))
            ).ok.body.json
            return (FeedMessage(answer), answer.version)
        }
    }

    func delete(_ messageID: String) async throws -> FeedMessage? {
        try await telling {
            FeedMessage(
                try await client.messagesDelete(path: .init(channelId: channelID, messageId: messageID)).ok.body.json)
        }
    }

    /// A change says nothing of access when it succeeds, but its refusal does.
    private func telling<Answer>(_ request: () async throws -> Answer) async throws -> Answer {
        let askedAt = SavedOrder.next()
        do { return try await request() } catch {
            noteRefusal(error, askedAt: askedAt)
            throw error
        }
    }

    /// Also to the pins and the Saved list, where the live event goes.
    func take(_ message: FeedMessage) {
        replace(message)
        if message.deletedAt != nil {
            pins.applyMessageDeleted(messageID: message.id)
        } else {
            pins.applyMessageUpdated(message)
        }
        onChanged(message)
    }
}

/// Something of a channel that stands over its rows: a sheet, a question, an open file, the image viewer. A
/// refusal of the channel ends it for good, also when the channel comes back at once, and none is made while the
/// channel is closed, as for a download that ends then.
@MainActor
public struct ChannelBound<Item> {
    private let item: Item
    private let opening: Int
    private weak var feed: MessageFeed?

    public init?(_ item: Item, over feed: MessageFeed) {
        guard let opening = feed.opening else { return nil }
        (self.item, self.opening, self.feed) = (item, opening, feed)
    }

    var source: MessageFeed? { feed }

    public var shown: Item? { feed?.opening == opening ? item : nil }

    /// What came of it, a downloaded file for example. Nil when the channel closed meanwhile, also if it is open
    /// again.
    public func with<Result>(_ result: Result) -> ChannelBound<Result>? {
        guard let feed, shown != nil else { return nil }
        return ChannelBound<Result>(result, over: feed)
    }
}
