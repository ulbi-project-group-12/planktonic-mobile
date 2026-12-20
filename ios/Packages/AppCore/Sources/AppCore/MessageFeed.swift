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
    /// The server's version (1 and up, +1 per edit and on deletion); 0 in the outbox. A merge
    /// keeps the higher one, so a page fetched before an edit cannot undo it.
    public let version: Int
    /// The body parsed once, not on every redraw of the row.
    public let markdown: MessageMarkdown

    public init(
        id: String, clientMsgId: String, seq: Int64?, authorId: String, body: String, createdAt: Date,
        editedAt: Date? = nil, deletedAt: Date? = nil, deletedByModerator: Bool = false,
        delivery: Delivery = .sent, version: Int = 0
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
        markdown = MessageMarkdown(deletedAt == nil ? body : "")
    }
}

/// A channel's feed (UL-505): the newest page, older pages on scrolling up (`beforeSeq`), and an
/// optimistic outbox. A message shows at once as "sending" and counts as sent only when the
/// server answers; a failed one stays in the outbox and is retried with the same `clientMsgId`,
/// so the server never stores it twice (the POST is idempotent on it).
///
/// The outbox lives in memory, per channel, for the life of the process (`ChannelDirectory`
/// keeps the feeds); live updates arrive with UL-506.
@MainActor
@Observable
public final class MessageFeed {
    /// Stored messages, oldest first, by `seq`.
    public private(set) var messages: [FeedMessage] = []
    /// The outbox, in the order written.
    public private(set) var outbox: [FeedMessage] = []
    /// Older messages exist before the first one shown.
    public private(set) var hasOlder = false
    /// The feed is a window in the middle of the history: newer messages exist after its last one.
    public private(set) var hasNewer = false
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
    public private(set) var jumpSeq: Int64?
    public private(set) var jumpToken = 0
    /// Live arrivals kept out of a middle-of-history window.
    public private(set) var newBelowCount = 0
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
    public private(set) var names: [String: String] = [:]
    /// What is typed in the composer, kept across a layout switch or a trip to another channel.
    public var draft = ""
    /// The mentions picked from the `@` suggestions while this draft was written (UL-595). Only
    /// these labels encode on send; a hand-typed look-alike stays text.
    public var mentionPicks: [MentionPick] = []

    public let channelID: String
    /// The channel's pins, loaded beside the feed so the rows can carry their marks.
    public let pins: ChannelPins
    /// The user's own saved marks for this channel (UL-250).
    public let saved: ChannelSavedMessages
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
    /// Bumped when the shown history is replaced: an older page asked for before is dropped.
    private var historyGeneration = 0
    /// Live edits and deletions of messages not shown yet, kept so a page on its way (read
    /// before the change) cannot bring the old copy back. Applied when that id arrives.
    private var pendingChanges: [String: FeedMessage] = [:]
    private static let pendingChangesLimit = 500
    private var readTracker: ChannelReadTracker?
    private var readingActive = true
    private var highestArrivalSeq: Int64?
    private var missedArrivalSeq: Int64?
    private var windowLoadInProgress = false
    /// The newest position proven to exist: pages, own sends, live events, the server's counts. It
    /// stays when a jump replaces the rows, and "Mark all read" goes no further than it was when
    /// pressed. 0: nothing is known.
    private var provenEnd: Int64 = 0
    /// Signed out, another workspace, or access lost: this feed sends and applies no marks.
    private var retired = false
    private var openTarget: Int64?
    private let readPause: Duration
    private let clock: any PauseClock
    private let eventClock: @MainActor () -> Int
    private let onRead: @MainActor (ChannelUnread, _ requestedAt: Int) -> Void

    public init(
        client: Client, workspaceSlug: String, channelID: String, authorID: String,
        conversationNames: [String: String]? = nil, conversationMembers: [MentionCandidate]? = nil,
        conversationIsGroup: Bool = false, unread: ChannelUnread? = nil, provenEnd: Int64? = nil,
        saved: ChannelSavedMessages? = nil,
        readPause: Duration = .seconds(1),
        clock: any PauseClock = SystemPauseClock(),
        eventClock: @escaping @MainActor () -> Int = { 0 },
        onRead: @escaping @MainActor (ChannelUnread, _ requestedAt: Int) -> Void = { _, _ in }
    ) {
        self.client = client
        self.workspaceSlug = workspaceSlug
        self.channelID = channelID
        self.authorID = authorID
        pins = ChannelPins(client: client, channelID: channelID)
        self.saved = saved ?? ChannelSavedMessages(client: client, channelID: channelID)
        isConversation = conversationNames != nil
        groupConversation = conversationIsGroup
        names = conversationNames ?? [:]
        roster = conversationMembers ?? (conversationNames ?? [:])
            .map { MentionCandidate(userId: $0.key, name: $0.value) }
            .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        lastReadSeq = unread?.lastReadSeq
        unreadCount = unread?.unreadCount ?? 0
        mentionCount = unread?.mentionCount ?? 0
        readThroughSeq = unread?.lastReadSeq ?? 0
        // So many unread messages need as many positions above the pointer. That holds for a count
        // the server named; the directory's own can be too high, so it says what is proven.
        self.provenEnd = provenEnd ?? unread.map { $0.lastReadSeq + Int64($0.unreadCount) } ?? 0
        self.readPause = readPause
        self.clock = clock
        self.eventClock = eventClock
        self.onRead = onRead
        readTracker = makeReadTracker()
    }

    /// Everything to show, oldest first: the stored messages, then the outbox.
    public var timeline: [FeedMessage] { messages + outbox }

    /// Whether `@here` is offered: in project channels and groups, not in a direct message.
    public var offersHere: Bool { !isConversation || groupConversation }

    /// Who the `@` suggestions offer. Mentioning yourself notifies nobody, so the reader is left
    /// out; duplicate names get their numbered labels in roster order.
    public var mentionCandidates: [MentionCandidate] {
        withMentionLabels(
            roster.filter { $0.userId.lowercased() != authorID.lowercased() }, keeping: mentionPicks)
    }

    /// A reloaded conversation list changed who is in this DM or group: suggestions and names
    /// follow it. The draft and its picks stay; a pick of someone gone still encodes, and the
    /// server decides whether it notifies. Project channels keep the members endpoint's roster.
    public func updateConversationRoster(_ members: [MentionCandidate], names newNames: [String: String]) {
        guard isConversation else { return }
        roster = members
        names.merge(newNames) { _, new in new }
    }

    /// Keeps only picks whose exact label is still present, after any edit of the draft.
    public func pruneMentionPicks() {
        mentionPicks = keepPresentPicks(draft, picks: mentionPicks)
    }

    /// Remembers a picked suggestion; picking the same label again replaces the earlier pick.
    public func recordMentionPick(label: String, userId: String) {
        mentionPicks.removeAll { $0.label == label }
        mentionPicks.append(MentionPick(label: label, userId: userId))
    }

    /// The body this draft sends now: pruned picks encoded as mention tokens. `send` stores this
    /// body in the outbox, so retrying a failure sends exactly it again.
    public func prepareDraftForSend() -> String {
        pruneMentionPicks()
        return encodeMentions(draft, picks: mentionPicks)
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
    public func beginVisit(unread: ChannelUnread?, target: Int64? = nil) async {
        // Rows seen beyond a gap are per-visit memory: a new visit starts with a clean stretch.
        resetReadTracker()
        // The marks and the menu read these lists; a slow answer must not hold the feed.
        pins.refetch()
        saved.refetch()
        // The caller's copy is from its last redraw; the feed itself hears every change, so at the
        // same pointer its own counts are the newer ones.
        if let unread, lastReadSeq.map({ unread.lastReadSeq > $0 }) ?? true { updateReadState(unread) }
        firstUnreadSeq = unreadState.flatMap { $0.unreadCount > 0 ? $0.lastReadSeq + 1 : nil }
        if let target {
            openTarget = target
            _ = await jumpTo(seq: target)
            return
        }
        openTarget = nil
        jumpSeq = nil
        let knewState = unreadState != nil
        let opened = await loadLatest()
        // Opened before the lists said how far the channel is read, the feed stays at the end, even
        // when they say it while the page loads: the bar leads to what was skipped.
        guard opened, knewState else { return }
        // If the loaded live rows contain the first foreign unread the reader may simply read down
        // from here; otherwise open a window at the earliest possible unread position.
        if let state = unreadState,
            let firstUnread = firstUnreadTarget(
                unread: state, liveMessages: seqAuthorships, currentUserID: authorID)
        {
            openTarget = firstUnread
            _ = await jumpTo(seq: firstUnread)
        }
    }

    /// Retries the destination this visit chose: its unread window, or the latest page.
    @discardableResult
    public func retryOpen() async -> Bool {
        if let openTarget {
            return await jumpTo(seq: openTarget)
        } else {
            return await loadLatest()
        }
    }

    /// The shared jump-to-seq mechanism (UL-763): pins, saved messages, search and notifications
    /// open the same history window around their target. A jump replaces the shown pages.
    @discardableResult
    public func jumpTo(seq: Int64) async -> Bool {
        await jump(to: seq) == .opened
    }

    /// How a jump ended. `superseded` means another navigation (a later jump, "Back to latest",
    /// the visit's retry) took over while it was loading, so its caller must not report a failure.
    public enum JumpOutcome: Sendable, Equatable {
        case opened
        case superseded
        case failed
    }

    /// `jumpTo(seq:)` that tells a superseded jump apart from a failed one (UL-603 pins).
    public func jump(to seq: Int64) async -> JumpOutcome {
        guard seq > 0 else { return .failed }
        let outcome = await loadAround(seq)
        if outcome == .opened {
            jumpSeq = seq
            jumpToken += 1
        }
        return outcome
    }

    /// Back to the live end from a history window.
    @discardableResult
    public func jumpToLatest() async -> Bool {
        let fetched = await loadLatest()
        if fetched {
            hasNewer = false
            newBelowCount = 0
            jumpSeq = nil
        }
        return fetched
    }

    /// The page after the newest row of a middle-of-history window.
    public func loadNewer() async {
        guard hasNewer, !loadingNewer, let last = messages.last?.seq else { return }
        loadingNewer = true
        defer { loadingNewer = false }
        let started = historyGeneration
        do {
            let page = try await client.messagesList(
                path: .init(channelId: channelID), query: .init(afterSeq: String(last))
            ).ok.body.json
            guard started == historyGeneration else { return }
            merge(page.messages.compactMap(Self.message))
            var more = page.hasMore
            if !more, let end = messages.last?.seq, let arrival = highestArrivalSeq, arrival > end {
                // A live message arrived after the server read this page but before it was merged:
                // it still waits below, so the window is not at the live end after all.
                more = true
                newBelowCount = Int(arrival - end)
            }
            // Reaching the live end does not clear what arrived live: those rows are still new to
            // a reader who has not scrolled down to them. The view clears or transfers the count.
            hasNewer = more
            newerFailed = false
            highestArrivalSeq = max(highestArrivalSeq ?? 0, messages.last?.seq ?? 0)
        } catch {
            // A page superseded while it was in flight must not mark the newer window's controls.
            if started == historyGeneration, !Self.isCancellation(error) { newerFailed = true }
        }
    }

    private func loadAround(_ seq: Int64) async -> JumpOutcome {
        historyGeneration += 1
        let started = historyGeneration
        windowLoadInProgress = true
        do {
            let page = try await client.messagesList(
                path: .init(channelId: channelID), query: .init(aroundSeq: String(seq), limit: String(Self.livePageSize))
            ).ok.body.json
            // A newer navigation owns the flag now: this stale answer must not clear it, or the
            // request still in flight loses its arrival capture.
            guard started == historyGeneration else { return .superseded }
            windowLoadInProgress = false
            messages = []
            merge(page.messages.compactMap(Self.message))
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
            missedArrivalSeq = nil
            missedWhileLoading = false
            loadedOnce = true
            loadFailure = nil
            if !isConversation, !namesRequested { Task { await loadNames() } }
            return .opened
        } catch {
            // Only the request that still owns the navigation clears the flag or reports its
            // failure; a newer navigation owns the outcome and the banner state now.
            guard started == historyGeneration else { return .superseded }
            windowLoadInProgress = false
            if Self.isCancellation(error) { return .superseded }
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
    }

    /// A stored message entered the viewport. It is read only after staying there for a second
    /// while the app is active (UL-231), and even then only once the contiguous stretch reaches it.
    public func noteVisible(seq: Int64) {
        if !visibleSeqs.contains(seq) { visibleSeqs.insert(seq) }
        readTracker?.update(seq: seq, onScreen: true)
    }

    public func noteHidden(seq: Int64) {
        if visibleSeqs.contains(seq) { visibleSeqs.remove(seq) }
        readTracker?.update(seq: seq, onScreen: false)
    }

    /// The app's foreground state. Time in the background does not count toward the second.
    public func setReadingActive(_ active: Bool) {
        guard readingActive != active else { return }
        readingActive = active
        readTracker?.setActive(active)
    }

    /// The reader left the channel: a mark that failed gets one more try, since nothing on screen
    /// will ask for it again.
    public func endVisit() {
        readTracker?.retryFailed()
    }

    /// The directory dropped this feed (sign-out, another workspace, access lost). The shared
    /// client would sign a late mark as whoever signs in next, and a late answer says nothing
    /// about the next user's lists.
    func retire() {
        retired = true
        readTracker?.dispose(sending: false)
    }

    /// A fresh tracker for a new visit. The old one flushes any frontier it still owes, but its
    /// memory of rows seen beyond a gap does not leak into the next visit.
    private func resetReadTracker() {
        readTracker?.dispose()
        readTracker = makeReadTracker()
        readThroughSeq = lastReadSeq ?? 0
        // Cached pages from the same feed already prove authorship for the new visit's tracker.
        for message in messages where message.authorId.caseInsensitiveCompare(authorID) == .orderedSame {
            if let seq = message.seq { readTracker?.noteOwn(seq: seq) }
        }
        // Rows of a cached feed can already be on screen when the visit task starts; re-register
        // them after the per-visit memory reset, or they would wait forever for a second onAppear.
        for seq in visibleSeqs { readTracker?.update(seq: seq, onScreen: true) }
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
                self?.readThroughSeq = seq
            })
    }

    /// Posts one contiguous read frontier. The server's answer carries the exact counters.
    func postReadMark(_ seq: Int64) async throws {
        guard !retired else { throw CancellationError() }
        let requestedAt = eventClock()
        let answer = try await client.channelMarkRead(
            path: .init(channelId: channelID), body: .json(.init(seq: String(seq)))
        ).ok.body.json
        guard !retired, let pointer = Int64(answer.lastReadSeq) else { return }
        noteProvenEnd(pointer + Int64(answer.unreadCount))
        let state = ChannelUnread(
            lastReadSeq: pointer, unreadCount: answer.unreadCount, mentionCount: answer.mentionCount)
        // `read:updated` can bring the same pointer first, and messages counted since then are not
        // in this answer: only a newer pointer replaces the counts here. At a known one the
        // directory decides whether the answer settles them.
        if lastReadSeq.map({ pointer > $0 }) ?? true { updateReadState(state) }
        onRead(state, requestedAt)
    }

    /// The marking pause of [seq] finished. Separated from the timer task so a test decides the
    /// exact order in which simultaneous pauses finish.
    func completeMarkWait(_ seq: Int64) async {
        readTracker?.completeDwell(seq)
    }

    /// Rows still visible after a reconnect try a failed mark again.
    public func retryVisibleReads() {
        readTracker?.retryFailed()
    }

    public enum MarkAllOutcome: Sendable, Equatable {
        /// Nothing is unread any more.
        case all
        /// Marked as far as was known at the press, and something is still unread.
        case partly
        case failed
    }

    /// Marks the channel read: the explicit action of the unread-above bar. It goes no further than
    /// the newest message proven to exist at the press: nobody agreed to what came later. In a
    /// history window that end may be old, so the real one is looked up. The answer never raises
    /// this mark; it is remembered, so a second press covers the rest.
    /// Not async on purpose: call it from the press itself, so that a message handled before the
    /// work starts is not covered.
    @discardableResult
    public func markAllRead() -> Task<MarkAllOutcome, Never> {
        let bound = provenEnd
        return Task { await markRead(through: bound) }
    }

    private func markRead(through bound: Int64) async -> MarkAllOutcome {
        do {
            var end = bound
            var newest = bound
            if !loadedOnce || hasNewer {
                let page = try await client.messagesList(
                    path: .init(channelId: channelID), query: .init(limit: "1")
                ).ok.body.json
                newest = page.messages.compactMap { Self.message($0)?.seq }.last ?? 0
                noteProvenEnd(newest)
                end = min(bound, newest)
            }
            guard end > (lastReadSeq ?? 0) else { return unreadCount == 0 && newest <= end ? .all : .partly }
            try await postReadMark(end)
            // The answer counts what came since the press as well.
            return unreadCount == 0 ? .all : .partly
        } catch {
            return .failed
        }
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
        guard let destination = firstUnreadDestination else { return .nothing }
        if destination.loaded, let landing = landing(on: destination.seq) { return .shown(landing) }
        var target = destination.seq
        for _ in 0..<Self.firstUnreadWindows {
            switch await jump(to: target) {
            case .failed: return .failed(seq: target)
            case .superseded: return .superseded
            case .opened: break
            }
            guard let next = firstUnreadDestination else { return .opened(nil) }
            if next.loaded, let landing = landing(on: next.seq) {
                if next.seq != target {
                    jumpSeq = next.seq
                    jumpToken += 1
                }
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

    /// Whether no other navigation has taken over since [landing] was reached.
    public func isCurrent(_ landing: Landing) -> Bool {
        landing.generation == historyGeneration && messages.contains { $0.id == landing.id }
    }

    /// Clears the pill's count when the reader returns to the newest end.
    public func clearNewBelow() {
        newBelowCount = 0
    }

    /// The newest page (on open, and again on return). Keeps older pages already loaded when the
    /// new page overlaps them. False when the page could not be fetched.
    @discardableResult
    public func loadLatest() async -> Bool {
        var fetched = false
        historyGeneration += 1
        // This load owns the navigation while the generation stays at its own increment. The
        // gap branch advances it once more for itself; anyone else's advance means the rows and
        // the window state now belong to a newer navigation, however this page turned out.
        var ownership = historyGeneration
        do {
            let page = try await client.messagesList(path: .init(channelId: channelID)).ok.body.json
            // A window requested after this page must not be replaced by the older answer.
            guard ownership == historyGeneration else { return false }
            // No window load in flight can still commit over this page, so none may keep the
            // arrival capture switched on either.
            windowLoadInProgress = false
            let arrivalBeforeCommit = highestArrivalSeq
            let latest = page.messages.compactMap(Self.message)
            if let oldestNew = latest.first?.seq, let newestKept = contiguousEnd, oldestNew > newestKept + 1 {
                // A gap: what was shown is no longer contiguous with the newest page.
                historyGeneration += 1
                ownership = historyGeneration
                messages = []
                merge(latest)
                hasOlder = page.hasMore
                olderFailed = false
            } else {
                let wasEmpty = messages.isEmpty
                merge(latest)
                if !loadedOnce || wasEmpty { hasOlder = page.hasMore }
            }
            loadedOnce = true
            hasNewer = false
            newerFailed = false
            newBelowCount = 0
            highestArrivalSeq = messages.last?.seq
            // What arrived before this commit is either in the page or reconciled below: a
            // capture left over from an abandoned window load must not leak into the next one.
            missedArrivalSeq = nil
            if let arrival = arrivalBeforeCommit, let end = messages.last?.seq, arrival > end {
                // A live event arrived while this page was in flight. Fetch it now instead of
                // hiding it until another event or reconnect.
                hasNewer = true
                newBelowCount = max(newBelowCount, Int(arrival - end))
                highestArrivalSeq = arrival
                await loadNewer()
            }
            // The reconciliation await may have cost this load the navigation; only the owner
            // may clear a failure a newer opening reported.
            if ownership == historyGeneration { loadFailure = nil }
            fetched = true
        } catch {
            if ownership == historyGeneration, !Self.isCancellation(error) { loadFailure = WorkspaceFailure(error) }
        }
        if !isConversation, !namesRequested { await loadNames() }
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
    /// catch-up failed: the message is shown anyway and the caller tries the catch-up again.
    @discardableResult
    public func receive(_ message: FeedMessage) async -> Bool {
        guard let seq = message.seq else { return true }
        noteProvenEnd(seq)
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
            let countedThrough = highestArrivalSeq ?? messages.last?.seq ?? 0
            if seq > countedThrough {
                newBelowCount += Int(seq - countedThrough)
                highestArrivalSeq = seq
            }
            return true
        }
        if let end = catchUpEnd, seq > end + 1 {
            if await catchUp() { return true }
            merge([message])
            highestArrivalSeq = max(highestArrivalSeq ?? 0, seq)
            return false
        }
        merge([message])
        highestArrivalSeq = max(highestArrivalSeq ?? 0, seq)
        return true
    }

    /// An edit or a deletion that arrived live (`message:updated`, `message:deleted`): the shown
    /// copy is replaced in place; a message not loaded is left to its page.
    public func replace(_ message: FeedMessage) {
        guard messages.contains(where: { $0.id == message.id }) else {
            if let kept = pendingChanges[message.id], kept.version >= message.version { return }
            if pendingChanges.count >= Self.pendingChangesLimit { pendingChanges.removeAll() }
            pendingChanges[message.id] = message
            return
        }
        merge([message])
    }

    /// After a reconnect: what was posted while the socket was down, by `afterSeq` from the last
    /// message shown, then the newest page again, so edits and deletions made meanwhile show too
    /// (the version-aware merge keeps whichever copy is newer). Too far behind (`hasMore`), the
    /// newest page replaces the feed. False when a request failed: the caller tries again.
    @discardableResult
    public func catchUp() async -> Bool {
        // A history window is deliberately a snapshot; leaving it fetches the newest page.
        if hasNewer { return true }
        guard loadedOnce, let end = catchUpEnd else {
            return await loadLatest()
        }
        let started = historyGeneration
        do {
            let page = try await client.messagesList(
                path: .init(channelId: channelID), query: .init(afterSeq: String(end))
            ).ok.body.json
            guard started == historyGeneration else { return true }
            if !page.hasMore { merge(page.messages.compactMap(Self.message)) }
            return await loadLatest()
        } catch {
            return Self.isCancellation(error)
        }
    }

    /// The page before the first message shown (scrolling up).
    public func loadOlder() async {
        guard hasOlder, !loadingOlder, let first = messages.first?.seq else { return }
        loadingOlder = true
        defer { loadingOlder = false }
        let started = historyGeneration
        do {
            let page = try await client.messagesList(
                path: .init(channelId: channelID), query: .init(beforeSeq: String(first))
            ).ok.body.json
            guard started == historyGeneration else { return }
            merge(page.messages.compactMap(Self.message))
            hasOlder = page.hasMore
            olderFailed = false
        } catch {
            if started == historyGeneration, !Self.isCancellation(error) { olderFailed = true }
        }
    }

    /// Sends [text]: into the outbox at once, then to the server. Returns false for an empty text.
    @discardableResult
    public func send(_ text: String) -> Bool {
        guard let key = enqueue(text) else { return false }
        Task { await deliver(key) }
        return true
    }

    /// Puts [text] into the outbox as "sending"; returns its `clientMsgId`, or nil for a text that
    /// cannot be sent. `send` then delivers it.
    func enqueue(_ text: String) -> String? {
        let body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard Self.fits(body) else { return nil }
        let key = ClientMessageID.make()
        outbox.append(
            FeedMessage(
                id: key, clientMsgId: key, seq: nil, authorId: authorID, body: body, createdAt: .now,
                delivery: .sending))
        return key
    }

    /// Sends a failed message again, with its own `clientMsgId`.
    public func retry(_ clientMsgId: String) {
        guard prepareRetry(clientMsgId) else { return }
        Task { await deliver(clientMsgId) }
    }

    /// Marks a failed message "sending" again; false when it is not failed (already on its way).
    func prepareRetry(_ clientMsgId: String) -> Bool {
        guard let index = outbox.firstIndex(where: { $0.clientMsgId == clientMsgId }),
            outbox[index].delivery == .failed
        else { return false }
        outbox[index].delivery = .sending
        return true
    }

    /// Drops a failed message from the outbox.
    public func discard(_ clientMsgId: String) {
        outbox.removeAll { $0.clientMsgId == clientMsgId && $0.delivery == .failed }
    }

    /// Longest body (MESSAGE_BODY_MAX_LENGTH), counted as the server counts: UTF-16 units.
    public static let maxLength = 4000

    public static func fits(_ text: String) -> Bool {
        let body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return !body.isEmpty && body.utf16.count <= maxLength
    }

    func deliver(_ clientMsgId: String) async {
        guard let pending = outbox.first(where: { $0.clientMsgId == clientMsgId }) else { return }
        do {
            let stored = try await client.messagesCreate(
                path: .init(channelId: channelID),
                body: .json(.init(body: pending.body, clientMsgId: clientMsgId))
            ).created.body.json
            outbox.removeAll { $0.clientMsgId == clientMsgId }
            guard let message = Self.message(stored), let seq = message.seq else { return }
            if hasNewer {
                // An own send belongs to the live end: writing leaves the history window. Keep the
                // stored copy even if that fetch fails, rather than losing it with the outbox row.
                historyGeneration += 1
                messages = []
                hasOlder = true
                merge([message])
                // The window state is cleared only when this return to the live end still owns
                // the navigation: a jump that superseded it keeps its target and its controls.
                if await loadLatest() {
                    jumpSeq = nil
                    hasNewer = false
                    newBelowCount = 0
                }
                return
            }
            let joins = contiguousEnd.map { seq <= $0 + 1 } ?? true
            merge([message])
            // Others wrote in between: fetch the newest page so no hole is left above the message.
            if !joins { await loadLatest() }
        } catch {
            if let index = outbox.firstIndex(where: { $0.clientMsgId == clientMsgId }) {
                outbox[index].delivery = .failed
            }
        }
    }

    private func loadNames() async {
        namesRequested = true
        guard
            let members = try? await client.channelListMembers(
                path: .init(slug: workspaceSlug, channelId: channelID)
            ).ok.body.json.members
        else { return }
        names = Dictionary(members.map { ($0.userId, $0.name) }, uniquingKeysWith: { first, _ in first })
        roster = members.map { MentionCandidate(userId: $0.userId, name: $0.name) }
    }

    /// Adds [incoming] by `seq`, a stored message replacing its older copy (same id).
    private func merge(_ incoming: [FeedMessage]) {
        var byID = Dictionary(messages.map { ($0.id, $0) }, uniquingKeysWith: { _, new in new })
        for var message in incoming {
            if let change = pendingChanges.removeValue(forKey: message.id), change.version > message.version {
                message = change
            }
            if let shown = byID[message.id], shown.version > message.version { continue }
            byID[message.id] = message
            if let seq = message.seq, message.authorId.caseInsensitiveCompare(authorID) == .orderedSame {
                readTracker?.noteOwn(seq: seq)
            }
        }
        messages = byID.values.sorted { ($0.seq ?? 0) < ($1.seq ?? 0) }
        noteProvenEnd(messages.last?.seq ?? 0)
        // A wholesale jump can replace rows without SwiftUI delivering every disappearance (for
        // example while the app is inactive). Only rows still loaded may keep a dwell timer.
        let loadedSeqs = Set(messages.compactMap(\.seq))
        for seq in Array(visibleSeqs) where !loadedSeqs.contains(seq) {
            visibleSeqs.remove(seq)
            readTracker?.update(seq: seq, onScreen: false)
        }
        // A message stored from another attempt (or seen in a page first) leaves the outbox.
        let stored = Set(incoming.map(\.clientMsgId))
        outbox.removeAll { stored.contains($0.clientMsgId) }
    }

    private nonisolated static func message(
        _ payload: Operations.MessagesList.Output.Ok.Body.JsonPayload.MessagesPayloadPayload
    ) -> FeedMessage? {
        guard let seq = Int64(payload.seq) else { return nil }
        return FeedMessage(
            id: payload.id, clientMsgId: payload.clientMsgId.lowercased(), seq: seq, authorId: payload.authorId,
            body: payload.body, createdAt: payload.createdAt, editedAt: payload.editedAt,
            deletedAt: payload.deletedAt, deletedByModerator: payload.deletedByModerator,
            version: payload.version)
    }

    private nonisolated static func message(
        _ payload: Operations.MessagesCreate.Output.Created.Body.JsonPayload
    ) -> FeedMessage? {
        guard let seq = Int64(payload.seq) else { return nil }
        return FeedMessage(
            id: payload.id, clientMsgId: payload.clientMsgId.lowercased(), seq: seq, authorId: payload.authorId,
            body: payload.body, createdAt: payload.createdAt, editedAt: payload.editedAt,
            deletedAt: payload.deletedAt, deletedByModerator: payload.deletedByModerator,
            version: payload.version)
    }

    private nonisolated static func isCancellation(_ error: any Error) -> Bool {
        if error is CancellationError { return true }
        if let error = error as? ClientError { return isCancellation(error.underlyingError) }
        return (error as? URLError)?.code == .cancelled
    }
}
