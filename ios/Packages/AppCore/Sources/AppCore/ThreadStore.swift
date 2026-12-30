import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// What the row of a message with replies says about its thread (`ThreadSummary` in
/// packages/contracts/src/message.ts).
public struct ThreadSummary: Equatable, Sendable {
    /// Deleted replies count too, so it only grows.
    public let replyCount: Int
    public let lastReplyAt: Date
    /// Who answered last, the newest first.
    public let recentReplierIDs: [String]

    public init(replyCount: Int, lastReplyAt: Date, recentReplierIDs: [String]) {
        self.replyCount = replyCount
        self.lastReplyAt = lastReplyAt
        self.recentReplierIDs = recentReplierIDs
    }

    /// The count never goes back: events of two replies, or an event and an older page, come in any
    /// order. nil says nothing.
    static func newer(_ incoming: ThreadSummary?, than held: ThreadSummary?) -> ThreadSummary? {
        guard let incoming, let held else { return incoming ?? held }
        return incoming.replyCount >= held.replyCount ? incoming : held
    }
}

/// A reply in a thread. It is no message of the channel: it has no `seq` and is never unread there.
public struct ThreadReply: Equatable, Identifiable, Sendable {
    /// Its place in the thread: 1, 2, 3… without holes, deleted ones included.
    public let threadSeq: Int
    public internal(set) var message: FeedMessage

    public var id: String { message.id }
}

/// One open thread (UL-599): the root and its replies from the first one on, a page at a time.
///
/// One request is out at a time, and `nextRead` alone decides which, so two answers never race. What
/// comes live meanwhile meets the answer in `land`. The store lives while a window shows the thread.
@MainActor
@Observable
public final class ThreadStore {
    public enum Failure: Equatable, Sendable {
        /// The server refused the thread (403, 404).
        case notAvailable
        case notLoaded
    }

    public let channelID: String
    public let rootID: String
    /// nil until a read succeeds, and again after a refusal.
    public private(set) var root: FeedMessage?
    /// Oldest first, from the first reply on, without holes: one that does not join them is read.
    public private(set) var replies: [ThreadReply] = []
    /// The reader's own replies past the last one here, until the pages before them are loaded.
    public private(set) var ahead: [ThreadReply] = []
    /// Replies follow the last one here.
    public private(set) var hasMore = false
    /// Why nothing is shown.
    public private(set) var failure: Failure?
    public enum Notice: Equatable, Sendable {
        case channelClosed
        case notAvailable
        case notLoaded
    }

    /// Refused with the channel again and again while its pages were let in: nothing asks by itself, the reader can.
    /// Not when the message itself has gone.
    public var gaveUp: Bool { root == nil && failure == .notAvailable && tries.isUsedUp }

    /// What VoiceOver is told when it changes. The closed channel is news of its own, also when the thread
    /// was refused before.
    public var notice: Notice? {
        if feed?.isClosed == true { return .channelClosed }
        return switch failure {
        case .notAvailable: .notAvailable
        case .notLoaded: .notLoaded
        case nil: nil
        }
    }
    /// The last try to read further failed: the reader can ask again.
    public private(set) var moreFailed = false
    /// The number of the newest reply known to exist, loaded or not.
    public private(set) var newestKnown = 0

    @ObservationIgnored weak var feed: MessageFeed?
    private let client: Client
    private let clock: any PauseClock
    private var retired = false
    /// The newest summary heard or read. The root can come later than an event about it.
    private var summary: ThreadSummary?

    /// The first page is wanted: on opening, on "Try again" and after a reconnect.
    private var firstWanted = false
    /// Pages the reader wants past the last reply here, and how long each is.
    private var pagesWanted = 0
    private var pageLimit = ThreadStore.pageSize
    /// Pages a catch-up still reads there by itself.
    private var catchUpPagesLeft = 0
    /// The rows after this number may have missed an edit or a deletion, and new ones may follow.
    private var unverifiedAfter: Int?
    /// The socket is down: its next connection asks for what was missed.
    private var paused: Bool
    /// Bumped when events may have been missed: a page asked for before proves nothing about them.
    private var misses = 0
    /// Refused writes that emptied the thread.
    private var refusals = 0
    private var tries = RefusedTries()

    @ObservationIgnored private var runner: Task<Void, Never>?
    private var reading = false
    /// Edits and deletions heard while a page is on its way, of messages not shown here: the page may
    /// be older. One copy for each message.
    private var heldChanges: [String: FeedMessage] = [:]
    /// More came than are kept: that page is not used.
    private var changesLost = false
    static let heldChangesLimit = 200

    @ObservationIgnored private var retry: Task<Void, Never>?
    private var backingOff = false
    private var pause = ThreadStore.firstPause
    private static let firstPause: Duration = .seconds(1)
    private static let longestPause: Duration = .seconds(60)

    /// Replies a page has when the reader pages, and when the store reads again by itself.
    static let pageSize = 50
    static let rereadPageSize = 100
    /// Pages of new replies a catch-up reads by itself; further ones wait behind "Load more replies".
    static let catchUpPages = 5

    init(client: Client, channelID: String, rootID: String, connected: Bool, clock: any PauseClock) {
        self.client = client
        self.channelID = channelID
        self.rootID = rootID
        self.clock = clock
        paused = !connected
    }

    public var loading: Bool { root == nil && failure == nil }
    /// Not while a catch-up waits to try again: the reader can ask at once.
    public var loadingMore: Bool { pagesWanted > 0 || (catchUpPagesLeft > 0 && !backingOff && !paused) }

    private var composer: ThreadComposer? { feed?.threadComposers[rootID] }

    private var loadedThrough: Int { replies.last?.threadSeq ?? 0 }

    // MARK: what the reader asks for

    func open() {
        tries = RefusedTries()
        firstWanted = true
        run()
    }

    /// "Try again", when nothing is shown.
    public func reload() {
        guard root == nil else { return }
        tries = RefusedTries()
        readFirst()
    }

    private func readFirst() {
        failure = nil
        firstWanted = true
        stopBackingOff()
        run()
    }

    public func loadMore() { want(pages: 1, of: Self.pageSize) }

    /// Everything up to the newest reply.
    public func loadToEnd() { want(pages: .max, of: Self.rereadPageSize) }

    private func want(pages: Int, of limit: Int) {
        guard !retired, hasMore else { return }
        if pages > pagesWanted { (pagesWanted, pageLimit) = (pages, limit) }
        moreFailed = false
        stopBackingOff()
        run()
    }

    // MARK: what the feed tells

    /// [own]: written here just now. The reader sees it, and the thread is read up to it.
    func receive(_ reply: ThreadReply, summary: ThreadSummary?, own: Bool = false) {
        guard !retired else { return }
        allowOneTry()
        note(summary)
        if !take(reply), own { showAhead(reply) }
    }

    func apply(changed reply: ThreadReply, own: Bool = false) {
        guard !retired else { return }
        allowOneTry()
        guard !take(reply) else { return }
        hold(reply.message)
        if own { showAhead(reply) }
    }

    /// The server's copy of a reply changed here.
    func apply(_ message: FeedMessage) {
        if !retired, !replace(message) { hold(message) }
    }

    func reply(_ id: String) -> ThreadReply? { (replies + ahead).first { $0.id == id } }

    /// The server refused to take a reply, an edit or a deletion. When that is about the thread, nothing of
    /// it shows until a read that is asked for now succeeds; that read also tells the channel. A 403 with a
    /// `message.` code is about the right to write only. [ofReply]: `message.not_found` is about the reply,
    /// not about the root.
    func noteRefusedWrite(_ error: any Error, ofReply: Bool) {
        guard !retired, let api = error.apiError else { return }
        switch api.status {
        case 403 where api.code?.hasPrefix("message.") == true: return
        case 404 where ofReply && api.code == "message.not_found": return
        case 403, 404: break
        default: return
        }
        clear()
        failure = .notAvailable
        refusals += 1
        firstWanted = true
        stopBackingOff()
        run()
    }

    /// The channel is closed to the reader: nothing of the thread shows, and nothing is asked, until
    /// `noteChannelBack`. An answer on its way is dropped.
    func noteChannelRefused() {
        guard !retired else { return }
        clear()
        failure = .notAvailable
        refusals += 1
        stopBackingOff()
    }

    func noteChannelBack() {
        if !retired, root == nil, !tries.isUsedUp { readFirst() }
    }

    func noteChannelGranted() {
        tries.noteLetIn()
        if tries.isUsedUp { firstWanted = false }
    }

    /// A thread that was given up is asked for again, in a closed channel once it is let in.
    func renewTries() {
        let gaveUp = tries.isUsedUp
        tries = RefusedTries()
        if gaveUp { readAgain() }
    }

    /// The same for an event about one of its replies, with one try: a busy thread would close the channel on and on.
    private func allowOneTry() {
        let gaveUp = tries.isUsedUp
        tries.allowOne()
        if gaveUp { readAgain() }
    }

    private func readAgain() {
        if !retired, feed?.accessRefused == false { readFirst() }
    }

    /// An edit or the deletion of the root. Its thread outlives it.
    func applyRoot(_ message: FeedMessage) {
        guard !retired else { return }
        guard let root else { return hold(message) }
        self.root = prepared(message.replacing(root))
    }

    /// A file of the root settled (`file:ready`).
    func settleRoot() {
        if !retired, let root { self.root = prepared(root) }
    }

    func noteDisconnected() { paused = true }

    func noteReconnected() {
        paused = false
        noteMissedEvents()
    }

    /// Everything here is read again, page by page, then what follows it.
    func noteMissedEvents() {
        guard !retired else { return }
        misses += 1
        unverifiedAfter = 0
        if root == nil, !tries.isUsedUp { firstWanted = true }
        stopBackingOff()
        run()
    }

    /// No window shows the thread, or its feed ended: late answers change nothing.
    func retire() {
        retired = true
        runner?.cancel()
        retry?.cancel()
        heldChanges = [:]
    }

    // MARK: live replies

    /// False when the reply is not among the rows and does not join them.
    @discardableResult
    private func take(_ reply: ThreadReply) -> Bool {
        defer { run() }
        newestKnown = max(newestKnown, reply.threadSeq)
        if replace(reply.message) { return true }
        // Past the pages loaded it would stand before the ones that are not.
        guard root != nil, !hasMore, reply.threadSeq == loadedThrough + 1 else { return false }
        replies.append(
            ThreadReply(threadSeq: reply.threadSeq, message: reply.message.replacing(heldChanges[reply.id])))
        joinAhead()
        return true
    }

    private func replace(_ message: FeedMessage) -> Bool {
        if let index = replies.firstIndex(where: { $0.id == message.id }) {
            replies[index].message = message.replacing(replies[index].message)
        } else if let index = ahead.firstIndex(where: { $0.id == message.id }) {
            ahead[index].message = message.replacing(ahead[index].message)
        } else {
            return false
        }
        return true
    }

    private func showAhead(_ reply: ThreadReply) {
        ahead = (ahead + [reply]).sorted { $0.threadSeq < $1.threadSeq }
        loadToEnd()
    }

    /// Those that the replies have reached stand among them now.
    private func joinAhead() {
        while let next = ahead.first, next.threadSeq <= loadedThrough + 1 {
            ahead.removeFirst()
            if next.threadSeq > loadedThrough { replies.append(next) }
        }
    }

    private func hold(_ message: FeedMessage) {
        guard reading, !changesLost else { return }
        heldChanges[message.id] = message.replacing(heldChanges[message.id])
        guard heldChanges.count > Self.heldChangesLimit else { return }
        changesLost = true
        heldChanges = [:]
    }

    private func note(_ incoming: ThreadSummary?) {
        summary = ThreadSummary.newer(incoming, than: summary)
        root?.thread = summary
        newestKnown = max(newestKnown, summary?.replyCount ?? 0)
    }

    private func prepared(_ message: FeedMessage) -> FeedMessage {
        feed?.applyingKnownSettlements(to: message) ?? message
    }

    // MARK: reading

    private struct Read {
        let after: Int
        let limit: Int
        /// Past the last reply: the reader asked for it, or a catch-up goes on.
        var paging: Paging?
    }

    private enum Paging {
        case reader, catchUp
    }

    private var nextRead: Read? {
        // While the lists miss the channel or it is closed nothing is asked; the feed tells when it is back.
        guard !retired, !backingOff, let feed, feed.canSend, !feed.accessRefused else { return nil }
        guard root != nil else { return firstWanted && !tries.isUsedUp ? Read(after: 0, limit: Self.pageSize) : nil }
        if hasMore, pagesWanted > 0 {
            return Read(after: loadedThrough, limit: pageLimit, paging: .reader)
        }
        guard !paused else { return nil }
        if let unverifiedAfter { return Read(after: unverifiedAfter, limit: Self.rereadPageSize) }
        if hasMore, catchUpPagesLeft > 0 {
            return Read(after: loadedThrough, limit: Self.rereadPageSize, paging: .catchUp)
        }
        // A live reply past a missed one.
        return !hasMore && newestKnown > loadedThrough
            ? Read(after: loadedThrough, limit: Self.rereadPageSize) : nil
    }

    private func run() {
        guard runner == nil, nextRead != nil else { return }
        runner = Task { [weak self] in
            while !Task.isCancelled, let self, let read = self.nextRead { await self.perform(read) }
            self?.runner = nil
        }
    }

    private func perform(_ read: Read) async {
        reading = true
        heldChanges = [:]
        changesLost = false
        defer {
            reading = false
            heldChanges = [:]
        }
        let (missesAtRequest, knownAtRequest, askedAt) = (misses, newestKnown, SavedOrder.next())
        let refusalsAtRequest = refusals
        // Another workspace can release the feed before the answer, which counts for the channel's next one.
        let asker = feed
        do {
            let page = try await client.threadsList(
                path: .init(channelId: channelID, messageId: rootID),
                query: .init(afterThreadSeq: String(read.after), limit: String(read.limit))
            ).ok.body.json
            // From before a refusal it proves nothing: the next one is asked for already.
            guard !retired, refusalsAtRequest == refusals else { return }
            guard !changesLost, var root = FeedMessage(page.root) else { return backOff() }
            root.thread = page.root.thread.map {
                ThreadSummary(
                    replyCount: $0.replyCount, lastReplyAt: $0.lastReplyAt, recentReplierIDs: $0.recentReplierIds)
            }
            pause = Self.firstPause
            land(
                root, page.replies.map(ThreadReply.init), more: page.hasMore, of: read,
                nothingMissed: missesAtRequest == misses, knownAtRequest: knownAtRequest)
        } catch {
            guard !retired, refusalsAtRequest == refusals else {
                // Nothing of the thread is left to hide, but the channel may be closed for longer than was known.
                guard MessageFeed.closesChannel(error) else { return }
                if !retired { tries.noteRefused() }
                asker?.noteRefused(askedAt: askedAt)
                return
            }
            fail(error, of: read, missed: missesAtRequest != misses, askedAt: askedAt, toldTo: asker)
        }
    }

    private func land(
        _ root: FeedMessage, _ page: [ThreadReply], more: Bool, of read: Read, nothingMissed: Bool, knownAtRequest: Int
    ) {
        let wasAtEnd = self.root != nil && !hasMore
        firstWanted = false
        failure = nil
        tries = RefusedTries()
        self.root = prepared(root.replacing(heldChanges[rootID]).replacing(self.root))
        note(root.thread)
        feed?.pins.learn([root])
        if let summary { feed?.noteThread(summary, rootID: rootID) }

        var byID = Dictionary(replies.map { ($0.id, $0) }, uniquingKeysWith: { _, new in new })
        for reply in page {
            let message = reply.message.replacing(heldChanges[reply.id]).replacing(self.reply(reply.id)?.message)
            byID[reply.id] = ThreadReply(threadSeq: reply.threadSeq, message: message)
            composer?.noteStored(message)
        }
        replies = byID.values.sorted { $0.threadSeq < $1.threadSeq }

        let through = page.last?.threadSeq ?? read.after
        // A page that brings nothing ends the thread, whatever it says: asking on would never end.
        let more = more && through > read.after
        if through >= loadedThrough {
            hasMore = more
            // Asked for after the newest reply was known: the thread really ends here.
            if !more, newestKnown == knownAtRequest { newestKnown = loadedThrough }
        }
        joinAhead()
        switch read.paging {
        case .reader?:
            moreFailed = false
            pagesWanted -= 1
        case .catchUp?:
            moreFailed = false
            catchUpPagesLeft -= 1
        case nil:
            // The reader had the whole thread: a catch-up goes on, within reason.
            if wasAtEnd, hasMore { catchUpPagesLeft = Self.catchUpPages - 1 }
            // Written before the thread was opened again.
            if !ahead.isEmpty { loadToEnd() }
        }
        if !hasMore { (pagesWanted, catchUpPagesLeft) = (0, 0) }
        // A reconnect meanwhile started it over.
        if nothingMissed, unverifiedAfter == read.after {
            unverifiedAfter = more && through < loadedThrough ? through : nil
        }
    }

    /// [missed]: a reconnect came since the request. [askedAt]: when it went out.
    private func fail(_ error: any Error, of read: Read, missed: Bool, askedAt: Int, toldTo feed: MessageFeed?) {
        if let api = error.apiError, api.status == 403 || api.status == 404 {
            clear()
            failure = .notAvailable
            if MessageFeed.closesChannel(error) {
                // Not only this message: the channel itself.
                tries.noteRefused()
                feed?.noteRefused(askedAt: askedAt)
            } else if missed || feed?.grantedAt ?? 0 > askedAt {
                // An old answer hides the thread, but does not decide: it is asked for again.
                firstWanted = true
            }
        } else if root == nil {
            // The reconnect asks once more.
            firstWanted = missed
            if !missed { failure = .notLoaded }
        } else if read.paging == .reader {
            // The reader took over what a catch-up had left.
            (pagesWanted, catchUpPagesLeft) = (0, 0)
            moreFailed = true
        } else {
            backOff()
        }
    }

    /// Refused: nothing of the thread shows again until a read succeeds.
    private func clear() {
        root = nil
        replies = []
        ahead = []
        hasMore = false
        summary = nil
        newestKnown = 0
        firstWanted = false
        (pagesWanted, catchUpPagesLeft) = (0, 0)
        moreFailed = false
        unverifiedAfter = nil
    }

    /// The same read again after a pause that doubles until one succeeds.
    private func backOff() {
        let due = clock.now + pause
        pause = min(pause * 2, Self.longestPause)
        backingOff = true
        retry?.cancel()
        retry = Task { [weak self, clock] in
            await clock.pause(until: due)
            guard !Task.isCancelled, let self else { return }
            self.backingOff = false
            self.run()
        }
    }

    private func stopBackingOff() {
        retry?.cancel()
        backingOff = false
    }
}

extension Operations.ThreadsList.Output.Ok.Body.JsonPayload.RootPayload: RESTMessage {}
extension Operations.ThreadsList.Output.Ok.Body.JsonPayload.RootPayload.AttachmentsPayloadPayload:
    RESTMessageAttachment
{}
