import AppCore
import SwiftUI
#if os(iOS)
import UIKit
#endif

/// A channel's feed (UL-505): history loads upwards, a message shows at once and is marked
/// "sending" until the server stores it, a failed one offers to retry with the same key.
struct ChannelFeedView: View {
    let directory: ChannelDirectory
    let channelID: String
    let user: CurrentUser?
    let attachments: AttachmentStore?
    let navigation: AppNavigation
    /// A thread covers the feed (iPhone); otherwise it stands beside it.
    let threadCovers: Bool

    var body: some View {
        Group {
            if let user, let feed = directory.feed(for: channelID, authorID: user.id) {
                FeedContent(
                    feed: feed, userID: user.id, userName: user.name, unread: directory.unread(for: channelID),
                    archived: directory.isArchived(channelID), directory: directory, attachments: attachments,
                    navigation: navigation, threadCovers: threadCovers)
                    // A new feed (the channel was removed, then asked for again) loads afresh.
                    .id(ObjectIdentifier(feed))
            } else {
                ContentUnavailableView("Choose a channel", systemImage: "text.bubble")
            }
        }
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if directory.isArchived(channelID), !title.isEmpty {
                ToolbarItem(placement: .principal) { ArchivedChannelTitle(name: title) }
            }
            if directory.conversation(for: channelID)?.isGroup == false, !title.isEmpty {
                ToolbarItem(placement: .principal) {
                    DirectMessageTitle(name: title, online: directory.isPeerOnline(in: channelID))
                }
            }
        }
    }

    private var title: String { directory.title(for: channelID) ?? "" }
}

/// An archived channel's name with the web's "Archived" mark on its own line, so that a long name
/// cannot cut the mark off.
private struct ArchivedChannelTitle: View {
    let name: String

    var body: some View {
        VStack(spacing: 0) {
            Text(verbatim: name).font(.headline)
            Label("Archived", systemImage: "archivebox")
                .labelStyle(.titleAndIcon)
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .lineLimit(1)
        // Two lines have to fit the bar, whose own title does not grow with the text size either.
        .dynamicTypeSize(...DynamicTypeSize.large)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
    }
}

private enum FeedAccessibilityFocus: Hashable {
    case message(String)
}

private struct FeedContent: View {
    let feed: MessageFeed
    let userID: String
    let userName: String
    /// The unread state of the moment the channel opens; the feed keeps its own copy afterwards.
    let unread: ChannelUnread?
    /// An archived channel keeps its pins readable but takes no pin or save changes.
    let archived: Bool
    /// Decides whether the composer is open.
    let directory: ChannelDirectory
    /// The sign-in's attachment links, images and downloads.
    let attachments: AttachmentStore?
    /// A saved message to show (UL-605) arrives through here.
    let navigation: AppNavigation
    let threadCovers: Bool
    @Environment(RealtimeStore.self) private var realtime
    @Environment(\.scenePhase) private var scenePhase
    /// The message kept in place while an older page is put above it.
    @State private var anchor: String?
    /// The first page is laid out at the bottom: only then may the top row ask for older ones
    /// (a lazy stack lays out its top rows while it settles).
    @State private var settled = false
    /// How often the channel was opened again: a pause of an earlier time does nothing.
    @State private var reopenings = 0
    @State private var arrivals = FeedArrivals()
    /// This visit's opening navigation failed while cached rows stay on screen (UL-763).
    @State private var openFailed = false
    @State private var pinsOpen: ChannelBound<Bool>?
    @State private var saveFailure: SavedFailure?
    /// A failed message the device could neither delete nor mark as never to send (UL-822).
    @State private var discardFailed = false
    /// Nor could the device note that it is not to be sent.
    @State private var deletedMayGo = false
    /// The stored message whose deletion waits for the confirmation (UL-507).
    @State private var deleting: ChannelBound<FeedMessage>?
    /// The message a reaction is chosen for (UL-601).
    @State private var reacting: ChannelBound<FeedMessage>?
    /// The pin whose part of the history could not be opened, kept so "Try again" goes there.
    @State private var failedJump: ChannelBound<Int64>?
    @State private var markingAllRead = false
    @State private var markAllFailed = false
    /// The scroll view between its bars, in global coordinates; nil until it is laid out.
    @State private var feedFrame: CGRect?
    /// The unread bar's height, measured on a hidden copy so it is known before the bar shows.
    @State private var unreadBarHeight: CGFloat = 0
    /// False once the reader left: a late answer must not speak or move the focus elsewhere.
    @State private var onScreen = false
    @State private var screenID = UUID()
    /// Whether the reader is at the very end, also while the content grows.
    @State private var end = ThreadFollow()
    /// Counts pin jumps, so a jump that a later pick superseded cannot report a failure.
    @State private var pinJumpGeneration = 0
    /// A downloaded file in Quick Look or the share sheet.
    @State private var filePresentation: ChannelBound<DownloadPresentation>?
    @State private var downloadFailed = false
    @FocusState private var composing: Bool
    @AccessibilityFocusState private var voiceOverFocus: FeedAccessibilityFocus?

    /// This screen among those that show the feed.
    private var screen: MessageFeed.ReadingScreen { .init(window: navigation.windowID, id: screenID) }

    /// A thread stands over the feed.
    private var underThread: Bool { threadCovers && navigation.thread != nil }

    /// A sheet or a thread over the feed hides it as much as leaving the app does.
    private var isRead: Bool { scenePhase == .active && !navigation.feedIsCovered && !underThread }

    var body: some View {
        ScrollViewReader { proxy in
            feedScroll(using: proxy)
        }
        .alert("Couldn't open the message.", isPresented: jumpFailurePresented, presenting: failedJump?.shown) { seq in
            Button("Try again") { jumpToMessage(seq) }
            Button("OK", role: .cancel) {
                failedJump = nil
                feed.giveUpJump(to: seq)
            }
        }
        .modifier(SavedFailureAlert(failure: $saveFailure, failed: "Couldn't update your saved messages. Try again."))
        .alert("Couldn't delete the message from this device.", isPresented: $discardFailed) {
            Button("OK", role: .cancel) {}
        } message: {
            if deletedMayGo {
                Text("It stays here, but may be sent after the app restarts. Free up some storage and delete it again.")
            } else {
                Text("It stays here and is not sent unless you tap Retry. Free up some storage and try again.")
            }
        }
        .modifier(PinNotices(
            pins: feed.pins, window: navigation.windowID, shows: onScreen && !navigation.feedIsCovered && !feed.isClosed))
        .alert("Couldn't download the file. Try again.", isPresented: $downloadFailed) {
            Button("OK", role: .cancel) {}
        }
        .modifier(MessageChangeDialogs(
            changes: feed.changes, closed: feed.isClosed, deleting: $deleting.over(feed), authorName: authorName(for:), onDelete: delete))
        .modifier(ReactionDialogs(feed: feed, target: $reacting.over(feed), navigation: navigation, onScreen: onScreen))
        .fullScreenCover(item: lightbox) { selection in
            AttachmentLightbox(selection: selection, store: attachments, window: navigation.windowID)
                .coversFeed(navigation)
        }
        .sheet(item: $filePresentation.over(feed)) { presentation in
            presentation.view.coversFeed(navigation)
        }
    }

    /// Split out of `body` so the compiler type-checks it in reasonable time.
    private func feedScroll(using proxy: ScrollViewProxy) -> some View {
        ScrollView {
            history(using: proxy)
        }
        .scrollPosition(id: $anchor, anchor: .top)
        .defaultScrollAnchor(.bottom)
        .scrollDismissesKeyboard(.interactively)
        .onScrollGeometryChange(for: ScrollPlace.self, of: ScrollPlace.init) { old, new in
            end.moved(atEnd: new.atEnd, growth: new.height - old.height)
        }
        // A thread line, a reaction or a task that comes under a message pushes the newest row down: a reader at the very end
        // stays there. `defaultScrollAnchor` only "may" see to that, and `scrollPosition` holds the top.
        .onChange(of: FeedRowLines(feed.timeline, reactions: feed.reactions(of:), tasks: feed.tasks(of:))) { old, new in
            if new.grew(since: old), end.following, let last = new.last { proxy.scrollTo(last, anchor: .bottom) }
        }
        // The layout frame leaves out the safe area: the navigation bar, the banner, the composer.
        .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { feedFrame = $0 }
        .background(alignment: .top) {
            unreadBar(using: proxy)
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { unreadBarHeight = $0 }
                .hidden()
                .accessibilityHidden(true)
        }
        .overlay {
            if feed.isClosed, directory.isRefused {
                WorkspaceRefusedView { retryClosed() }
            } else if feed.isClosed {
                ClosedPlace(directory: directory, channelID: feed.channelID) {
                    ContentUnavailableView {
                        Label("This channel is not available to you.", systemImage: "lock")
                    } actions: {
                        Button("Try again") { retryClosed() }
                    }
                }
            } else if !feed.loadedOnce {
                if feed.loadFailure != nil {
                    VStack(spacing: 12) {
                        FeedFailureText(failure: feed.loadFailure)
                        Button("Try again") { retryOpen(using: proxy) }
                    }
                    .padding()
                } else {
                    ProgressView()
                }
            } else if feed.timeline.isEmpty {
                ContentUnavailableView("No messages yet", systemImage: "text.bubble")
            }
        }
        .overlay(alignment: .top) {
            if feed.unreadBar != nil, !feed.isClosed {
                unreadBar(using: proxy)
                    .transition(.move(edge: .top).combined(with: .opacity))
            }
        }
        .overlay(alignment: .bottom) {
            if !feed.isClosed, feed.hasNewer || arrivals.unseen > 0 || feed.newBelowCount > 0 {
                NewMessagesPill(
                    count: max(arrivals.unseen, feed.newBelowCount),
                    backOnly: arrivals.unseen == 0 && feed.newBelowCount == 0
                ) {
                    Task {
                        var returned = true
                        if feed.hasNewer { returned = await feed.jumpToLatest() } else { feed.returnToEnd() }
                        guard returned else { return } // the pill stays up as the retry affordance
                        arrivals.clear()
                        feed.clearNewBelow()
                        scrollToNewest(using: proxy)
                    }
                }
                .padding(.bottom, 8)
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .safeAreaInset(edge: .top, spacing: 0) {
            VStack(spacing: 0) {
                ConnectionBanner(state: realtime.state, refused: realtime.refused)
                // Cached rows stay visible when the window or the newest page this visit
                // opened with could not be fetched; the retry aims at the same destination,
                // and its jump token positions the feed once it succeeds.
                if openFailed, feed.loadedOnce, feed.loadFailure != nil, !feed.isClosed {
                    HStack(spacing: 10) {
                        FeedFailureText(failure: feed.loadFailure)
                        Button("Try again") { retryOpen(using: proxy) }
                            .buttonStyle(.bordered)
                            .controlSize(.mini)
                    }
                    .font(.caption)
                    .padding(.horizontal)
                    .padding(.vertical, 4)
                    .frame(maxWidth: .infinity)
                    .background(.bar)
                }
            }
        }
        .safeAreaInset(edge: .bottom) {
            // Of a closed channel it is out of sight, but not gone: the camera or a picker over it stays, and
            // what the reader picks there is kept with the draft. Not `disabled`: that would reach them too.
            Composer(
                feed: feed, directory: directory, navigation: navigation, focused: $composing,
                typing: TypingLineView(feed: feed, speaks: onScreen && isRead),
                sharesScreen: navigation.thread != nil,
                onSent: { sentID in withAnimation { anchor = sentID } },
                // A save goes on when the reader leaves; its result is not for the next screen.
                announce: { text in if onScreen, !feed.isClosed { announce(text) } })
                .frame(height: feed.isClosed ? 0 : nil)
                .clipped()
                .opacity(feed.isClosed ? 0 : 1)
                .allowsHitTesting(!feed.isClosed)
                .accessibilityHidden(feed.isClosed)
        }
        .task {
            // The screen can be gone before its task starts.
            guard !Task.isCancelled else { return }
            if let target = navigation.takeMessageTarget(for: feed.channelID) {
                // A saved message opened from the "Saved" screen (UL-605) wins over the unread window.
                await feed.beginVisit(unread: unread, target: target, on: screen)
            } else if await feed.returnToVisit(unread: unread, on: screen) {
                // Back from a thread: the rows and the place in them are as they were left.
                if !goToHeldPlace(using: proxy), feed.followsEnd(on: screen) { scrollToNewest(using: proxy) }
                return
            }
            // A feed with cached rows reports its opening failure through the banner instead
            // of the first-load overlay; the retry there re-aims at the same destination.
            openFailed = feed.loadFailure != nil
            // Let the rows of an unread window lay out before bringing its first unread message
            // to the middle; then older pages may start loading at the top.
            try? await Task.sleep(for: .milliseconds(100))
            scrollToJump(using: proxy)
            try? await Task.sleep(for: .milliseconds(300))
            settled = true
        }
        .onChange(of: feed.jumpToken) { _, _ in
            // The jump is the new baseline even when its window ends at the same newest seq, so
            // the next live arrival still counts.
            newestChanged(using: proxy)
            // Past the channel's end there is no row to go to: the end itself is the place.
            if feed.jumpSeq == nil { scrollToNewest(using: proxy) } else { scrollToJump(using: proxy) }
        }
        // A saved message of this channel chosen while it is already open (the iPad columns).
        .onChange(of: navigation.messageTarget) { _, _ in
            if let seq = navigation.takeMessageTarget(for: feed.channelID) { jumpToMessage(seq) }
        }
        // A message written meanwhile took the reader elsewhere: the alert offers a place given up.
        .onChange(of: feed.failedTarget) { _, target in
            if target == nil { failedJump = nil }
        }
        .onChange(of: feed.messages.last?.seq, initial: true) { _, _ in
            newestChanged(using: proxy)
        }
        .onChange(of: feed.messages) { _, _ in closeEndedViewer() }
        .onChange(of: feed.canSend, initial: true) { _, _ in closeEndedViewer() }
        .onChange(of: feed.isClosed, initial: true) { was, closed in
            if closed { hideEverything() } else if was { showAgain(using: proxy) }
        }
        .onChange(of: isRead) { _, reading in
            if onScreen { feed.setReadingActive(reading, on: screen) }
        }
        .onAppear {
            onScreen = true
            feed.setReadingActive(isRead, on: screen)
            attachments?.channelOpened(feed.channelID, window: navigation.windowID)
        }
        .onDisappear {
            onScreen = false
            feed.readingEnded(on: screen)
            // Under a cover or in a rotation this view may go while the channel stays open.
            let leaving = !navigation.keepsOpen(channel: feed.channelID)
            feed.endVisit(leaving: leaving, on: screen)
            if leaving { attachments?.channelLeft(feed.channelID, window: navigation.windowID) }
        }
        .onChange(of: feed.unreadBar == nil) { _, gone in
            // A failure belongs to the bar instance it was shown in; once nothing is skipped the
            // next appearance starts with the plain action again.
            if gone { markAllFailed = false }
        }
        // The thread's column closed (iPad): the focus goes back to where it was opened.
        .onChange(of: navigation.thread) { old, new in
            if onScreen, new == nil, let old { voiceOverFocus = .message(old.rootID) }
        }
        .toolbar {
            if !feed.isClosed {
                ToolbarItem(placement: .topBarTrailing) {
                    Button { pinsOpen = ChannelBound(true, over: feed) } label: {
                        Label(pinnedTitle, systemImage: "pin")
                    }
                    .accessibilityLabel(pinnedTitle)
                }
            }
        }
        .sheet(isPresented: Binding(get: { pinsOpen?.shown == true }, set: { if !$0 { pinsOpen = nil } })) {
            PinnedMessagesSheet(
                pins: feed.pins, window: navigation.windowID, canChange: !archived, authorName: authorName(for:),
                preview: { body in
                    MessageMarkdown.plainPreview(
                        body, names: mentionNames, currentUserID: userID,
                        unknownUserLabel: String(
                            localized: "unknown user", comment: "A mention of a user the client does not know"))
                },
                onJump: { seq in jumpToMessage(seq) })
                .coversFeed(navigation)
        }
    }

    private func unreadBar(using proxy: ScrollViewProxy) -> some View {
        UnreadAboveBar(
            bar: feed.unreadBar, failed: markAllFailed, working: markingAllRead,
            onGo: { goToFirstUnread(using: proxy) }, onMarkAll: markWholeChannelRead)
            .padding(.horizontal, 10)
            .padding(.top, 6)
    }

    /// Where a row counts as shown: rows under the unread bar do not.
    private var viewport: FeedViewport? {
        feedFrame.map {
            FeedViewport(
                top: $0.minY, bottom: $0.maxY, coveredTop: feed.unreadBar == nil ? 0 : unreadBarHeight)
        }
    }

    /// The loaded history with its paging controls at both ends.
    private func history(using proxy: ScrollViewProxy) -> some View {
        let viewport = viewport
        // Once for the whole history: it goes through the lists.
        let forwardSource = directory.isForwardSource(feed.channelID)
        return LazyVStack(alignment: .leading, spacing: 12) {
            if feed.hasOlder, settled, !feed.isClosed {
                if feed.olderFailed {
                    Button("Load earlier messages", systemImage: "arrow.clockwise") { loadOlder() }
                        .frame(maxWidth: .infinity)
                } else {
                    ProgressView()
                        .frame(maxWidth: .infinity)
                        .onAppear { loadOlder() }
                }
            }
            ForEach(feed.timeline) { message in
                row(for: message, in: viewport, forwardSource: forwardSource)
            }
            if feed.hasNewer, settled, !feed.isClosed {
                if feed.newerFailed {
                    Button("Load newer messages", systemImage: "arrow.clockwise") { loadNewer(using: proxy) }
                        .frame(maxWidth: .infinity)
                } else {
                    ProgressView()
                        .frame(maxWidth: .infinity)
                        .onAppear { loadNewer(using: proxy, asked: false) }
                }
            }
    }
    .scrollTargetLayout()
    .padding(.horizontal)
    .padding(.vertical, 8)
    // Room for the floating unread bar above the very first message, or that row could never be
    // scrolled out from under it. Always there, so the bar's coming and going moves nothing.
    .padding(.top, unreadBarHeight)
    }

    /// One message, with the «New» divider above the first unread one and its menu.
    private func row(for message: FeedMessage, in viewport: FeedViewport?, forwardSource: Bool) -> some View {
        FeedRow(viewport: viewport) { shown in
            feed.noteRow(message, shown: shown, on: screen)
            if shown, message.id == feed.timeline.last?.id, !feed.hasNewer {
                arrivals.clear()
                feed.clearNewBelow()
            }
        } header: {
            if message.id == dividerMessageID {
                NewMessagesDivider()
            }
        } message: {
            MessageRow(
                message: message, author: author(of: message), names: mentionNames, currentUserID: userID,
                pinned: feed.pins.isPinned(message.id), saved: feed.saved.mark(of: message.id) == true,
                attachments: attachments, window: navigation.windowID,
                openImage: { openImage($0, of: message) },
                download: { download($0) },
                menuContent: AnyView(messageMenuItems(for: message, forwardSource: forwardSource)),
                canRetry: directory.composerBlock(for: feed) == nil,
                onRetry: { directory.retry(message.clientMsgId, of: feed) },
                onDiscard: {
                    guard !feed.discard(message.clientMsgId) else { return }
                    (discardFailed, deletedMayGo) = (true, feed.mayStillGo(message.clientMsgId))
                },
                onOpenOriginal: { original in
                    Task { await directory.openOriginal(original, navigation: navigation) }
                })
                .contextMenu { messageMenuItems(for: message, forwardSource: forwardSource) }
        } footer: {
            let tasks = feed.tasks(of: message)
            if !tasks.isEmpty { MessageTasksView(tasks: tasks) { navigation.open(task: $0) } }
            let reactions = feed.reactions(of: message)
            if !reactions.isEmpty {
                ReactionChips(
                    reactions: reactions,
                    toggle: feed.canReact(to: message) ? { feed.toggleReaction($0, on: message) } : nil,
                    add: { reacting = ChannelBound(message, over: feed) })
            }
            if let thread = message.thread, thread.replyCount > 0 {
                ThreadLine(thread: thread, name: { $0 == userID ? userName : feed.names[$0] }) {
                    navigation.open(thread: message.id, in: feed.channelID)
                }
            }
        }
        .id(message.id)
        .accessibilityFocused($voiceOverFocus, equals: .message(message.id))
    }

    private var lightbox: Binding<AttachmentLightboxSelection?> {
        Binding(
            // Under a thread the thread shows it.
            get: { underThread ? nil : attachments?.viewer(in: feed.channelID) },
            set: { if $0 == nil { attachments?.closeViewer(in: feed.channelID) } })
    }

    private func closeEndedViewer() {
        attachments?.closeViewerUnlessVisible(
            in: feed.channelID, messages: feed.messages, canSend: feed.canSend && !feed.isClosed)
    }

    /// The channel closed. What stands over the feed goes by itself (`ChannelBound`).
    private func hideEverything() {
        closeEndedViewer()
        composing = false
        (downloadFailed, saveFailure) = (false, nil)
        // A reader who had it open is told.
        if feed.loadedOnce, onScreen { announce(String(localized: "This channel is not available to you.")) }
    }

    /// The channel is open again: the rows are back, and the reader where they were.
    private func showAgain(using proxy: ScrollViewProxy) {
        settled = false
        reopenings += 1
        let reopening = reopenings
        // A jump that failed meanwhile said nothing: the banner offers its place.
        if feed.failedTarget != nil { openFailed = true }
        Task {
            try? await Task.sleep(for: .milliseconds(100))
            // Closed and opened once more meanwhile: the later one goes there, or this would use the place up.
            guard reopening == reopenings else { return }
            if !goToHeldPlace(using: proxy) {
                // A jump can have got there meanwhile.
                if feed.followsEnd(on: screen) { scrollToNewest(using: proxy) } else { scrollToJump(using: proxy) }
            }
            try? await Task.sleep(for: .milliseconds(300))
            if reopening == reopenings { settled = true }
        }
    }

    @discardableResult
    private func goToHeldPlace(using proxy: ScrollViewProxy) -> Bool {
        guard let seq = feed.takeHeldPlace(on: screen),
            let row = feed.messages.first(where: { ($0.seq ?? 0) >= seq }) ?? feed.messages.last
        else { return false }
        proxy.scrollTo(row.id, anchor: .top)
        return true
    }

    /// Moves nothing: `showAgain` brings the reader back to their place.
    private func retryClosed() {
        Task {
            await directory.retryClosed(feed)
            openFailed = feed.loadFailure != nil
        }
    }

    private func openImage(_ attachment: FeedAttachment, of message: FeedMessage) {
        attachments?.openImage(attachment, of: message, in: feed)
    }

    /// Downloads a file card through the sign-in's attachment store, then opens Quick Look when it
    /// can show the type and the share sheet otherwise.
    private func download(_ attachment: FeedAttachment) {
        guard let attachments, let opening = ChannelBound(attachment, over: feed) else { return }
        Task {
            do {
                let file = try await attachments.downloaded(attachment, in: feed)
                // The reader went on: the file is there for the next tap.
                if onScreen, let file = opening.with(file) { filePresentation = file }
            } catch {
                if onScreen, opening.shown != nil, !(error is CancellationError) { downloadFailed = true }
            }
        }
    }

    /// The row above which the frozen «New» divider stands. Own rows immediately after the
    /// pointer were never unread; contiguous loaded rows may advance the divider over them.
    private var dividerMessageID: String? {
        guard let seq = newDividerSeq(
            messages: feed.seqAuthorships, firstUnreadSeq: feed.firstUnreadSeq,
            hasOlder: feed.hasOlder, currentUserID: userID)
        else { return nil }
        return feed.messages.first { $0.seq == seq }?.id
    }

    /// Names mention tokens resolve against: the roster, plus the reader (a conversation's list
    /// may carry only the other people).
    private var mentionNames: [String: String] { feed.mentionNames(readerID: userID, readerName: userName) }

    private var pinnedTitle: LocalizedStringKey {
        if feed.pins.count > 0 { return "Pinned (\(feed.pins.count))" }
        return "Pinned"
    }

    private var jumpFailurePresented: Binding<Bool> {
        Binding(
            get: { failedJump?.shown != nil },
            set: { shown in if !shown { failedJump = nil } })
    }

    /// Opens the history around a chosen pin or saved message. A failed load leaves the shown
    /// history in place, so it says so and offers the same message again. A rotation takes the alert
    /// away: the next screen offers it in its banner, unless the reader pressed "OK".
    /// Only a genuine failure of the latest pick says so: a jump that another navigation superseded
    /// (a later pin, "Back to latest", the visit's retry) stays silent, or its alert would offer the
    /// old pin over the history that replaced it.
    /// Nor does one that was out when the channel closed, also if the channel is open again.
    private func jumpToMessage(_ seq: Int64) {
        failedJump = nil
        pinJumpGeneration += 1
        let (generation, jump) = (pinJumpGeneration, ChannelBound(seq, over: feed))
        Task {
            let outcome = await feed.jump(to: seq)
            if outcome == .failed, generation == pinJumpGeneration { failedJump = jump }
        }
    }

    /// Opens the first foreign unread position. Rows this visit has already read count through
    /// the local frontier before the server confirms them. Already loaded rows are scrolled to in
    /// place; only a position outside the shown history opens a window, so live arrivals keep
    /// joining the live feed whenever possible.
    private func goToFirstUnread(using proxy: ScrollViewProxy) {
        failedJump = nil
        pinJumpGeneration += 1
        let (generation, opening) = (pinJumpGeneration, ChannelBound(true, over: feed))
        Task {
            switch await feed.goToFirstUnread() {
            case .shown(let landing):
                // The middle, as for every jump: at the top the bar would cover it.
                withAnimation { proxy.scrollTo(landing.id, anchor: .center) }
                await focusFirstUnread(landing, after: .milliseconds(100))
            case .opened(let landing?):
                // The window's rows are laid out after the jump token's programmatic scroll.
                await focusFirstUnread(landing, after: .milliseconds(300))
            case .failed(let seq):
                if generation == pinJumpGeneration { failedJump = opening?.with(seq) }
            case .opened(nil), .superseded, .nothing:
                break
            }
        }
    }

    /// Nothing is focused or announced once another jump has replaced the rows.
    private func focusFirstUnread(_ landing: MessageFeed.Landing, after pause: Duration) async {
        try? await Task.sleep(for: pause)
        guard onScreen, feed.isCurrent(landing) else { return }
        voiceOverFocus = .message(landing.id)
        announce(String(localized: "Jumped to the first unread message."))
    }

    /// The bar's explicit escape: mark through the channel's newest message. A failure keeps the
    /// bar and turns the action into its retry.
    private func markWholeChannelRead() {
        guard !markingAllRead else { return }
        markingAllRead = true
        markAllFailed = false
        // Here, not in the task: what arrives before it runs was not there at the press.
        let marking = feed.markAllRead()
        Task {
            let outcome = await marking.value
            markingAllRead = false
            // Kept without a bar, it would stand in the next one.
            markAllFailed = outcome == .failed && feed.unreadBar != nil
            if outcome == .refused || outcome == .failed && !markAllFailed, onScreen {
                // The channel refused the reader: the bar that would say so is gone.
                announce(String(localized: "Couldn't mark the channel read."))
            }
            if outcome == .partly, onScreen {
                // The bar stays, and the focus with it.
                announce(String(localized: "Some messages are still unread."))
            }
            if outcome == .all, onScreen {
                // The pressed button goes away with the bar. The focus stays where the reader is:
                // the newest message may be far from here.
                if let seq = feed.firstVisibleSeq, let row = feed.messages.first(where: { $0.seq == seq }) {
                    voiceOverFocus = .message(row.id)
                }
                announce(String(localized: "Channel marked as read."))
            }
        }
    }

    /// Announcements are action results only, not every count change while scrolling: they must
    /// not chatter over VoiceOver.
    private func announce(_ text: String) {
        #if os(iOS)
        UIAccessibility.post(notification: .announcement, argument: text)
        #endif
    }

    private func authorName(for userId: String) -> String {
        feed.authorName(for: userId, readerID: userID)
    }

    private func author(of message: FeedMessage) -> String {
        authorName(for: message.authorId)
    }

    /// The web's menu rules (UL-248): pin only a delivered, living, not yet pinned message of an
    /// active channel; unpin the pinned ones under the same conditions.
    @ViewBuilder private func pinMenuItems(for message: FeedMessage) -> some View {
        if message.delivery == .sent, message.deletedAt == nil, !archived {
            if feed.pins.isPinned(message.id) {
                Button { unpin(message) } label: {
                    Label("Unpin", systemImage: "pin.slash")
                }
            } else {
                Button { pin(message) } label: {
                    Label("Pin", systemImage: "pin")
                }
            }
        }
    }

    /// The web's rules (UL-250): save or remove a delivered, living message of an active channel. Both are offered
    /// while it is not known whether it is saved.
    @ViewBuilder private func saveMenuItems(for message: FeedMessage) -> some View {
        if message.delivery == .sent, message.deletedAt == nil, !archived {
            let mark = feed.saved.mark(of: message.id)
            if mark != true {
                Button { setSaved(true, message) } label: {
                    Label("Add to saved", systemImage: "bookmark")
                }
            }
            if mark != false {
                Button { setSaved(false, message) } label: {
                    Label("Remove from saved", systemImage: "bookmark.slash")
                }
            }
        }
    }

    @ViewBuilder private func messageMenuItems(for message: FeedMessage, forwardSource: Bool) -> some View {
        if feed.canReact(to: message) {
            Button { reacting = ChannelBound(message, over: feed) } label: {
                Label("Add reaction", systemImage: "face.smiling")
            }
        }
        // The web's rule: an archive takes no replies. A deleted message opens its thread by the line.
        if message.delivery == .sent, message.deletedAt == nil, !archived {
            Button { navigation.open(thread: message.id, in: feed.channelID) } label: {
                Label("Reply in thread", systemImage: "arrowshape.turn.up.left")
            }
        }
        // Also in an archived channel: reading is enough to forward from.
        if forwardSource, directory.offersForward(message, from: feed) {
            Button { navigation.forwarding = ForwardMessage(directory: directory, feed: feed, message: message) } label: {
                Label("Forward", systemImage: "arrowshape.turn.up.right")
            }
        }
        pinMenuItems(for: message)
        saveMenuItems(for: message)
        if directory.offersTask(from: message, in: feed) {
            Button {
                navigation.makingTask = NewTask(directory: directory, feed: feed, message: message)
            } label: {
                Label("Create task", systemImage: "checklist")
            }
        }
        changeMenuItems(for: message)
    }

    /// Edit one's own message, delete it, or somebody else's as a moderator (UL-507, web UL-478).
    @ViewBuilder private func changeMenuItems(for message: FeedMessage) -> some View {
        let actions = feed.changes.actions(for: message, blocked: directory.composerBlock(for: feed) != nil)
        if actions.edit {
            Button { feed.changes.beginEdit(message.id) } label: {
                Label("Edit", systemImage: "pencil")
            }
        }
        if actions.delete {
            Button(role: .destructive) { deleting = ChannelBound(message, over: feed) } label: {
                Label("Delete", systemImage: "trash")
            }
        }
    }

    /// The feed owns the request, so it goes on when the reader leaves the channel.
    private func delete(_ message: FeedMessage) {
        Task {
            if await directory.delete(message, of: feed), onScreen, !feed.isClosed { announce(String(localized: "Message deleted")) }
        }
    }

    private func setSaved(_ saved: Bool, _ message: FeedMessage) {
        let opening = ChannelBound(message, over: feed)
        Task {
            do {
                try await feed.saved.setSaved(saved, messageID: message.id)
            } catch {
                // A sign-out or another workspace is no failure.
                if opening?.shown != nil, let failure = error as? SavedFailure { saveFailure = failure }
            }
        }
    }

    private func pin(_ message: FeedMessage) {
        Task { await feed.pins.pin(messageID: message.id, in: navigation.windowID) }
    }

    private func unpin(_ message: FeedMessage) {
        Task { await feed.pins.unpin(messageID: message.id, in: navigation.windowID) }
    }

    /// Follows a new newest row, or counts it while the reader is up in the history. An own message
    /// always takes the reader to it.
    private func newestChanged(using proxy: ScrollViewProxy) {
        let own = feed.messages.last?.authorId == userID
        if arrivals.newestChanged(
            to: feed.messages.last?.seq, baseline: feed.arrivalBaseline, follows: feed.followsEnd(on: screen) || own)
        {
            scrollToNewest(using: proxy)
        }
    }

    private func scrollToNewest(using proxy: ScrollViewProxy) {
        guard let id = feed.timeline.last?.id else { return }
        feed.followEnd(on: screen)
        withAnimation { proxy.scrollTo(id, anchor: .bottom) }
    }

    private func scrollToJump(using proxy: ScrollViewProxy) {
        guard let seq = feed.jumpSeq else { return }
        guard let target = feed.messages.first(where: { ($0.seq ?? 0) >= seq })?.id else { return }
        withAnimation { proxy.scrollTo(target, anchor: .center) }
    }

    /// Retries the destination this visit chose and re-reads its outcome for the banner. A window
    /// retry positions itself through its jump token; a latest retry has no token, so a success
    /// returns the feed to the newest row itself. A retry superseded by a newer navigation
    /// reports false and moves nothing.
    private func retryOpen(using proxy: ScrollViewProxy) {
        Task {
            let opened = await feed.retryOpen()
            openFailed = feed.loadFailure != nil
            if opened, feed.jumpSeq == nil { scrollToNewest(using: proxy) }
        }
    }

    /// Once a forward page reaches the live end, the arrivals that waited below the window transfer
    /// to the ordinary pill count.
    /// [asked]: pressed, not only scrolled to.
    private func loadNewer(using proxy: ScrollViewProxy, asked: Bool = true) {
        Task {
            if asked { await feed.loadNewer() } else { await feed.newerRowAppeared(on: screen) }
            newestChanged(using: proxy)
            if !feed.hasNewer, feed.newBelowCount > 0 {
                arrivals.add(feed.newBelowCount)
                feed.clearNewBelow()
            }
        }
    }

    private func loadOlder() {
        let first = feed.messages.first?.id
        Task {
            await feed.loadOlder()
            // Keep the message that was on top where it was, instead of jumping to the new top;
            // not if the reader has scrolled away meanwhile.
            if let first, anchor == nil || anchor == first { anchor = first }
        }
    }
}

extension MessageFeed {
    func authorName(for id: String, readerID: String) -> String {
        if id == readerID { return String(localized: "You") }
        return names[id] ?? String(localized: "Member", comment: "The author of a message whose name is not known")
    }

    func mentionNames(readerID: String, readerName: String) -> [String: String] {
        var names = names
        names[readerID.lowercased()] = readerName
        return names
    }
}

extension Binding {
    /// What a view presents over the rows of [feed]: see `ChannelBound`.
    @MainActor func over<Item>(_ feed: MessageFeed) -> Binding<Item?> where Value == ChannelBound<Item>? {
        Binding<Item?>(
            get: { wrappedValue?.shown }, set: { wrappedValue = $0.flatMap { ChannelBound($0, over: feed) } })
    }
}

extension AttachmentStore {
    /// A downloaded file, ready to be shown.
    func downloaded(_ attachment: FeedAttachment, in feed: MessageFeed) async throws -> DownloadPresentation {
        let url = try await download(attachment, in: feed)
        guard FileManager.default.fileExists(atPath: url.path) else { throw CocoaError(.fileNoSuchFile) }
        return DownloadPresentation(url: url, title: attachment.displayName)
    }
}

/// The question before a deletion, and what became of a change that has no editor to say it in.
struct MessageChangeDialogs: ViewModifier {
    let changes: MessageChanges
    /// What failed then waits until the channel is open again.
    let closed: Bool
    @Binding var deleting: FeedMessage?
    let authorName: (String) -> String
    let onDelete: (FeedMessage) -> Void

    func body(content: Content) -> some View {
        content
            .confirmationDialog(
                title, isPresented: asking, titleVisibility: .visible, presenting: deleting
            ) { message in
                Button("Delete", role: .destructive) { onDelete(message) }
                Button("Cancel", role: .cancel) {}
            } message: { message in
                if changes.isOwn(message) {
                    Text("Are you sure you want to delete this message? This action cannot be undone.")
                } else {
                    Text("This is \(authorName(message.authorId))'s message, not yours. Everyone in the channel will see “Message deleted by admin”. This action cannot be undone.")
                }
            }
            .alert(noticeTitle, isPresented: noticed, presenting: changes.notice) { notice in
                if case .deleteFailed(let message) = notice {
                    Button("Try again") { onDelete(message) }
                    Button("Cancel", role: .cancel) {}
                } else {
                    Button("OK", role: .cancel) {}
                }
            }
    }

    private var title: LocalizedStringKey {
        deleting.map(changes.isOwn) == false ? "Delete member's message" : "Delete message"
    }

    private var asking: Binding<Bool> {
        Binding(get: { deleting != nil }, set: { if !$0 { deleting = nil } })
    }

    private var noticed: Binding<Bool> {
        Binding(get: { changes.notice != nil && !closed }, set: { if !$0 { changes.notice = nil } })
    }

    private var noticeTitle: LocalizedStringKey {
        switch changes.notice {
        case .deletedWhileEditing: "The message you were editing was deleted."
        case .deleteForbidden: "You cannot delete this message."
        case .deleteFailed, nil: "Couldn't delete the message."
        }
    }
}

/// The channel's pins (UL-248), newest first. Choosing one closes the sheet and opens that part
/// of the history; opening the sheet refetches the shared list.
private struct PinnedMessagesSheet: View {
    let pins: ChannelPins
    let window: UUID
    let canChange: Bool
    let authorName: (String) -> String
    /// The body as one line of plain text, mentions resolved as in the feed.
    let preview: (String) -> String
    let onJump: (Int64) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            content
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .navigationTitle("Pinned messages")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Close") { dismiss() }
                    }
                }
        }
        .presentationDetents([.medium, .large])
        .task { await pins.load() }
        .announcing(
            whyGone: pins.pins == nil && pins.loadFailure != nil
                ? String(localized: "Couldn't load the pinned messages.") : nil)
        .modifier(PinNotices(pins: pins, window: window, shows: true))
    }

    @ViewBuilder private var content: some View {
        if let list = pins.pins {
            // A refresh that failed keeps the last list on screen, but says it may be out of date.
            VStack(spacing: 0) {
                if pins.loadFailure != nil {
                    HStack(spacing: 12) {
                        Text("Couldn't load the pinned messages.")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                        Spacer(minLength: 0)
                        Button("Try again") { Task { await pins.load() } }
                            .font(.footnote)
                    }
                    .padding(.horizontal)
                    .padding(.vertical, 8)
                }
                loadedList(list)
            }
        } else if pins.loadFailure != nil, !pins.loading {
            VStack(spacing: 12) {
                Text("Couldn't load the pinned messages.")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                Button("Try again") { Task { await pins.load() } }
            }
            .padding()
        } else {
            ProgressView()
                .accessibilityLabel("Loading pinned messages")
        }
    }

    @ViewBuilder private func loadedList(_ list: [ChannelPin]) -> some View {
        if list.isEmpty {
            Text("No pinned messages yet. Pin one from its menu to keep it here for everyone in the channel.")
                .font(.callout)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .padding()
                .frame(maxHeight: .infinity)
        } else {
            List(list) { pin in
                row(pin)
            }
            .listStyle(.plain)
        }
    }

    private func row(_ pin: ChannelPin) -> some View {
        let author = authorName(pin.message.authorId)
        let text = preview(pin.message.previewBody)
        let date = pin.message.createdAt.formatted(.dateTime.day().month().year().hour().minute())
        return Button {
            guard let seq = pin.message.seq else { return }
            dismiss()
            onJump(seq)
        } label: {
            VStack(alignment: .leading, spacing: 3) {
                HStack(alignment: .firstTextBaseline, spacing: 8) {
                    Text(verbatim: author).font(.subheadline.bold())
                    Text(verbatim: date)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Text(verbatim: text)
                    .font(.callout)
                    .foregroundStyle(.primary)
                    .lineLimit(3)
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.vertical, 2)
        }
        .buttonStyle(.plain)
        // Two pins by one author must sound different: the label carries the date and the text.
        .accessibilityLabel("Go to the message by \(author), \(date): \(text)")
        .accessibilityHint("Opens the message in the channel")
        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
            if canChange {
                Button("Unpin", systemImage: "pin.slash") { unpin(pin) }
                    .accessibilityLabel("Unpin the message by \(author): \(text)")
            }
        }
    }

    private func unpin(_ pin: ChannelPin) {
        Task { await pins.unpin(messageID: pin.messageID, in: window) }
    }
}

/// The frozen boundary above the messages that were unread when the channel opened.
private struct NewMessagesDivider: View {
    var body: some View {
        HStack(spacing: 8) {
            Rectangle().fill(.tint).frame(height: 1)
            Text("New")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.tint)
            Rectangle().fill(.tint).frame(height: 1)
        }
        .frame(maxWidth: .infinity)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("New messages")
    }
}

/// The escape for messages a jump skipped (UL-769): go to the first unread, or explicitly mark
/// the whole channel read. It is an overlay rather than an inset, so it never steals feed height
/// and pushes the newest row off screen.
private struct UnreadAboveBar: View {
    /// Nil while nothing is to be said: the hidden copy is measured then.
    let bar: UnreadBar?
    let failed: Bool
    let working: Bool
    let onGo: () -> Void
    let onMarkAll: () -> Void

    var body: some View {
        ViewThatFits(in: .horizontal) {
            content(vertical: false)
            content(vertical: true)
        }
        .padding(8)
        .background(.bar, in: .rect(cornerRadius: 14))
        .overlay {
            RoundedRectangle(cornerRadius: 14).stroke(.separator, lineWidth: 0.5)
        }
        .shadow(radius: 4, y: 1)
        .accessibilityElement(children: .contain)
    }

    @ViewBuilder private func content(vertical: Bool) -> some View {
        if vertical {
            VStack(alignment: .leading, spacing: 7) { label; actions }
        } else {
            HStack(spacing: 10) { label; Spacer(minLength: 4); actions }
        }
    }

    private var label: some View {
        VStack(alignment: .leading, spacing: 2) {
            title
                .font(.caption.weight(.semibold))
            if failed {
                Text("Couldn't mark the channel read.")
                    .font(.caption2)
                    .foregroundStyle(.red)
            }
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder private var title: some View {
        switch bar {
        case .above(let count): Text("\(count) unread above")
        case .left(let count): Text("\(count) still unread")
        case .uncounted:
            Text("Some are still unread")
                .accessibilityLabel("Some messages are still unread.")
        case nil: Text("\(0) unread above")
        }
    }

    private var actions: some View {
        // A narrow phone or large Dynamic Type first turns the bar vertical, then stacks the
        // actions themselves rather than truncating their labels.
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) { goButton; markButton }
            VStack(alignment: .leading, spacing: 7) { goButton; markButton }
        }
    }

    /// Not without a count: then nothing says where the first one is.
    @ViewBuilder private var goButton: some View {
        if bar != .uncounted {
            Button(action: onGo) {
                Label("Go to first unread", systemImage: "arrow.up")
            }
            .buttonStyle(.bordered)
            .controlSize(.small)
            .accessibilityHint("Opens the first unread message")
        }
    }

    private var markButton: some View {
        Button(action: onMarkAll) {
            if working {
                ProgressView().controlSize(.mini)
            } else {
                Label(failed ? "Try again" : "Mark all read", systemImage: "checkmark")
            }
        }
        .buttonStyle(.borderedProminent)
        .controlSize(.small)
        .disabled(working)
        .accessibilityLabel(failed ? "Try again" : "Mark all read")
        .accessibilityHint("Marks every message in this channel read")
    }
}

/// Floating way back down: with a count while new messages wait below, otherwise out of a window.
private struct NewMessagesPill: View {
    let count: Int
    let backOnly: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 5) {
                Image(systemName: "arrow.down")
                if backOnly {
                    Text("Back to latest")
                } else {
                    Text("\(count) new")
                }
            }
            .font(.callout.weight(.medium))
            .padding(.horizontal, 12)
            .padding(.vertical, 7)
        }
        .buttonStyle(.borderedProminent)
        .buttonBorderShape(.capsule)
        .shadow(radius: 3, y: 1)
        .accessibilityHint("Returns to the newest messages")
    }
}

private struct FeedFailureText: View {
    let failure: WorkspaceFailure?

    var body: some View {
        if failure == .workspaceNotFound {
            Text("This channel is not available to you.")
                .font(.callout)
                .foregroundStyle(.red)
        } else {
            WorkspaceFailureText(failure: failure)
        }
    }
}

struct MessageRow: View {
    let message: FeedMessage
    let author: String
    let names: [String: String]
    let currentUserID: String
    let pinned: Bool
    let saved: Bool
    let attachments: AttachmentStore?
    let window: UUID
    let openImage: (FeedAttachment) -> Void
    let download: (FeedAttachment) -> Void
    let menuContent: AnyView
    let canRetry: Bool
    /// False once the server has refused it for good: it can only be deleted.
    var offersRetry = true
    let onRetry: () -> Void
    let onDiscard: () -> Void
    let onOpenOriginal: (ForwardedOriginal) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                Text(verbatim: author).font(.subheadline.bold())
                Text(message.createdAt, format: .dateTime.hour().minute())
                    .font(.caption)
                    .foregroundStyle(.secondary)
                if message.editedAt != nil, message.deletedAt == nil {
                    Text("(edited)").font(.caption).foregroundStyle(.secondary)
                }
                if pinned {
                    Image(systemName: "pin.fill")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .accessibilityLabel("pinned")
                }
                if saved {
                    Image(systemName: "bookmark.fill")
                        .font(.caption2)
                        .foregroundStyle(.tint)
                        .accessibilityLabel("saved")
                }
                Spacer(minLength: 0)
                DeliveryMark(delivery: message.delivery)
            }
            // The menu for VoiceOver. A combined row takes the actions over from here; in a row with
            // attachments the author line keeps them.
            .accessibilityElement(children: .combine)
            .accessibilityActions { menuContent }
            if message.deletedAt != nil {
                Text(message.deletedByModerator ? "Message deleted by admin" : "Message deleted")
                    .font(.callout.italic())
                    .foregroundStyle(.secondary)
            } else {
                // A forwarded copy without a note has an empty body: only the card shows.
                if message.forwarded == nil || !message.body.isEmpty {
                    MarkdownBody(markdown: message.markdown, names: names, currentUserID: currentUserID)
                        .opacity(message.delivery == .sent ? 1 : 0.6)
                }
                if let original = message.forwarded {
                    ForwardedCard(
                        original: original, names: names, currentUserID: currentUserID,
                        open: { onOpenOriginal(original) })
                }
                if message.isUnsent {
                    if !message.attachments.isEmpty {
                        UnsentFiles(files: message.attachments)
                            .opacity(0.6)
                            .padding(.top, 2)
                    }
                } else if !message.attachments.isEmpty {
                    MessageAttachments(
                        attachments: message.attachments, store: attachments, window: window, menuContent: menuContent,
                        onOpenImage: openImage, onDownload: download)
                        .padding(.top, 2)
                }
            }
            if message.filesRefused {
                Text("The files of this message can no longer be sent. Delete it and attach them again.")
                    .font(.caption)
                    .foregroundStyle(.red)
            }
            if message.delivery == .failed {
                HStack {
                    if !message.filesRefused, offersRetry {
                        Button("Retry", systemImage: "arrow.clockwise", action: onRetry)
                            .disabled(!canRetry)
                    }
                    Button("Delete", systemImage: "trash", role: .destructive, action: onDiscard)
                }
                .font(.caption)
                .buttonStyle(.borderless)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        // Attachment buttons must stay separately activatable; a combined element would swallow them.
        // The files of an unsent message are text only.
        .accessibilityElement(
            children: (message.attachments.isEmpty || message.isUnsent) && message.forwarded == nil ? .combine : .contain)
    }
}

private struct DeliveryMark: View {
    let delivery: FeedMessage.Delivery

    var body: some View {
        switch delivery {
        case .sent:
            EmptyView()
        case .sending:
            Image(systemName: "clock")
                .font(.caption)
                .foregroundStyle(.secondary)
                .accessibilityLabel("Sending")
        case .failed:
            Image(systemName: "exclamationmark.circle.fill")
                .font(.caption)
                .foregroundStyle(.red)
                .accessibilityLabel("Not sent")
        }
    }
}

/// The quoted original under a forwarded message (UL-607): the mark, its date, the way to it and its text.
private struct ForwardedCard: View {
    let original: ForwardedOriginal
    let names: [String: String]
    let currentUserID: String
    let open: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { mark; openButton }
                VStack(alignment: .leading, spacing: 4) { mark; openButton }
            }
            MarkdownBody(markdown: original.markdown, names: names, currentUserID: currentUserID)
        }
        .padding(.leading, 10)
        .overlay(alignment: .leading) { Rectangle().fill(.tertiary).frame(width: 2) }
    }

    private var mark: some View {
        HStack(spacing: 4) {
            Image(systemName: "arrowshape.turn.up.right")
                .accessibilityHidden(true)
            Text("Forwarded")
            Text(original.createdAt, format: .dateTime.day().month().year().hour().minute())
        }
        .font(.caption)
        .foregroundStyle(.secondary)
        .accessibilityElement(children: .combine)
    }

    private var openButton: some View {
        Button("Open original", action: open)
            .font(.caption)
            .buttonStyle(.borderless)
    }
}

/// The blocks of a message, drawn with the web's chat styles in mind.
struct MarkdownBody: View {
    let markdown: MessageMarkdown
    let names: [String: String]
    let currentUserID: String

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            ForEach(markdown.blocks) { block in
                BlockView(block: block, names: names, currentUserID: currentUserID)
            }
        }
        .textSelection(.enabled)
    }
}

private struct BlockView: View {
    let block: MessageMarkdown.Block
    let names: [String: String]
    let currentUserID: String

    /// Display text with mention tokens replaced. Mentions are bold (or italic placeholders for
    /// unknown users) in the string itself; the tinted background is a SwiftUI attribute here.
    private var text: AttributedString {
        var resolved = MessageMarkdown.resolveMentions(
            in: block.text, names: names, currentUserID: currentUserID,
            unknownUserLabel: String(localized: "unknown user", comment: "A mention of a user the client does not know"))
        for run in resolved.runs {
            guard let mention = run.mention else { continue }
            let reader = MessageMarkdown.isReaderMention(mention, currentUserID: currentUserID)
            resolved[run.range].swiftUI.backgroundColor = reader ? .orange.opacity(0.28) : .accentColor.opacity(0.14)
            resolved[run.range].swiftUI.foregroundColor = reader ? .primary : .accentColor
        }
        return resolved
    }

    var body: some View {
        content
            .padding(.leading, block.quoted ? 10 : 0)
            .overlay(alignment: .leading) {
                if block.quoted {
                    Rectangle().fill(.tertiary).frame(width: 2)
                }
            }
            .foregroundStyle(block.quoted ? .secondary : .primary)
    }

    @ViewBuilder private var content: some View {
        switch block.kind {
        case .paragraph:
            Text(text)
        case .heading(let level):
            Text(text).font(level <= 1 ? .title3.bold() : level == 2 ? .headline : .subheadline.bold())
        case .listItem(let ordinal, let depth):
            HStack(alignment: .firstTextBaseline, spacing: 6) {
                Text(verbatim: ordinal.map { "\($0)." } ?? "\u{2022}")
                    .monospacedDigit()
                Text(text)
            }
            .padding(.leading, CGFloat(depth - 1) * 16)
        case .listItemContinuation(let depth):
            Text(text).padding(.leading, CGFloat(depth - 1) * 16 + 14)
        case .code:
            ScrollView(.horizontal) {
                Text(text).font(.system(.footnote, design: .monospaced)).padding(8)
            }
            .background(.fill.tertiary, in: .rect(cornerRadius: 6))
        case .table:
            ScrollView(.horizontal) {
                Text(text).font(.system(.footnote, design: .monospaced))
            }
        case .thematicBreak:
            Divider()
        }
    }
}

/// The field of a channel, or of a [thread] in it (UL-988): without files then.
struct Composer: View {
    let feed: MessageFeed
    var thread: ThreadComposer?
    let directory: ChannelDirectory
    let navigation: AppNavigation
    let focused: FocusState<Bool>.Binding
    /// Who types in the channel. A thread has no such line, as on the web.
    var typing: TypingLineView?
    /// Another composer stands beside this one: ⌘↩ belongs to the one with the focus.
    let sharesScreen: Bool
    /// The id of the row of the message just sent, to scroll to it.
    let onSent: (String) -> Void
    /// The result of an action, spoken while this channel is still on screen.
    let announce: (String) -> Void
    /// The device could not store the message: the text stays, and the user decides.
    @State private var notStored = false
    /// The draft that question is about.
    @State private var notStoredDraft: MessageFeed.ReviewedDraft?
    /// What the field tells of its caret; it can be older than the text.
    @State private var selection: TextSelection?

    private var field: any ComposerDraft { thread ?? feed }

    /// The end of the text while the field has not told its caret.
    private var caret: Int {
        let text = field.composerText
        return selection?.offsets(in: text)?.upperBound ?? text.utf16.count
    }

    private var trigger: MentionTrigger? { findMentionTrigger(field.composerText, caret: caret) }

    private var block: ChannelDirectory.ComposerBlock? { directory.composerBlock(for: feed) }

    private var suggestions: [MentionCandidate] {
        guard block != .archived, let trigger else { return [] }
        return filterMentionCandidates(field.mentionCandidates, query: trigger.query, offerHere: feed.offersHere)
    }

    private var edit: MessageEdit? { field.changes.edit }

    /// The draft, or the open edit. The field writes only into the one it was drawn for.
    private var text: Binding<String> {
        let token = edit?.token
        return Binding(get: { field.composerText }, set: { directory.take($0, in: feed, thread: thread, editing: token) })
    }

    /// Never a selection of an older text: another window can have changed it.
    private var validSelection: Binding<TextSelection?> {
        Binding(
            get: { selection?.offsets(in: field.composerText) == nil ? nil : selection }, set: { selection = $0 })
    }

    private var canFormat: Bool { focused.wrappedValue && block == nil }

    var body: some View {
        // The body the server would get, including mention tokens; the server limit counts this.
        let body = field.composerBody
        // An edit cannot add files: they wait, out of sight, until it ends.
        let takesFiles = edit == nil && thread == nil
        let sendWaits = takesFiles ? UploadTexts.sendWaits(feed.uploads) : nil
        let hasFiles = takesFiles && !feed.uploads.items.isEmpty
        VStack(alignment: .leading, spacing: 6) {
            if let typing {
                // Beside the words, not over them.
                HStack(spacing: 8) {
                    typing
                    counter(body.utf16.count).fixedSize()
                }
            }
            if let edit {
                EditBar(
                    edit: edit, latestText: edit.latest.map { feed.editorText(of: $0.body) },
                    blocked: block != nil, fits: MessageFeed.fits(body),
                    onCancel: { field.changes.cancelEdit() }, onOverwrite: { save(token: edit.token, over: $0) },
                    onRetryLatest: { Task { await field.changes.retryLatest() } })
            }
            if !suggestions.isEmpty {
                VStack(spacing: 0) {
                    ForEach(suggestions, id: \.userId) { option in
                        Button {
                            pick(option)
                        } label: {
                            MentionSuggestionRow(candidate: option)
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(option.userId == mentionHerePickID ? "@here" : (option.label ?? option.name))
                    }
                }
                .padding(4)
                .background(.background, in: .rect(cornerRadius: 12))
                .overlay {
                    RoundedRectangle(cornerRadius: 12).stroke(.separator, lineWidth: 0.5)
                }
                .shadow(radius: 8, y: 2)
                .accessibilityElement(children: .contain)
                .accessibilityLabel("People to mention")
            }
            // The draft stays in both cases: the channel may come back.
            switch block {
            case .unavailable:
                Text("This channel is not available to you.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            case .archived:
                Label("This channel is archived. Sending messages is disabled.", systemImage: "lock")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            case nil:
                EmptyView()
            }
            if takesFiles, hasFiles || feed.uploads.skipped != nil {
                UploadStrip(uploads: feed.uploads, announce: announce)
            }
            HStack(alignment: .bottom, spacing: 8) {
                if takesFiles {
                    AttachButton(uploads: feed.uploads, navigation: navigation, enabled: block == nil)
                }
                TextField(thread == nil ? "Message" : "Reply…", text: text, selection: validSelection, axis: .vertical)
                    .lineLimit(1...6)
                    .focused(focused)
                    // As on the web: an archived channel shows the draft but takes no typing. Nor does the
                    // hidden field of a closed one.
                    .disabled(block == .archived || feed.isClosed)
                    .focusedValue(\.formatText, canFormat ? FormatText(composer: ObjectIdentifier(field), format: format) : nil)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(.fill.tertiary, in: .rect(cornerRadius: 18))
                    .accessibilityLabel(edit != nil ? "Edit message" : thread == nil ? "Message" : "Reply…")
                Button {
                    if let edit { save(token: edit.token) } else { send() }
                } label: {
                    Image(systemName: edit == nil ? "arrow.up.circle.fill" : "checkmark.circle.fill").font(.title)
                }
                .disabled(
                    block != nil || !MessageFeed.fits(body, hasFiles: hasFiles) || sendWaits != nil
                        || edit?.saving == true || edit?.problem == .conflict)
                .keyboardShortcut(
                    focused.wrappedValue || !sharesScreen ? KeyboardShortcut(.return, modifiers: .command) : nil)
                .accessibilityLabel(edit == nil ? "Send" : "Save")
                .accessibilityValue(Text(verbatim: sendWaits ?? ""))
            }
        }
        .overlay(alignment: .topTrailing) {
            if typing == nil { counter(body.utf16.count).offset(y: -16) }
        }
        .padding(.horizontal)
        .padding(.top, typing == nil ? 8 : 4)
        .padding(.bottom, 8)
        .background(.bar)
        .toolbar {
            if canFormat { FormattingBar { format($0) } }
        }
        .onChange(of: field.composerText) { _, _ in
            field.pruneMentionPicks()
        }
        // Not in the strip: too many files picked at once are left out before it is there.
        .onChange(of: feed.uploads.skipped) { _, skipped in
            if thread == nil, let skipped { announce(String(localized: UploadTexts.skipped(skipped))) }
        }
        .onChange(of: edit?.token) { _, token in
            // Another text is in the field now: its caret is not known yet.
            selection = nil
            if token != nil { focused.wrappedValue = true }
        }
        .onChange(of: edit?.problem) { _, problem in
            #if os(iOS)
            if let problem {
                UIAccessibility.post(notification: .announcement, argument: String(localized: EditBar.text(of: problem)))
            }
            #endif
        }
        .onChange(of: block) { _, block in
            guard block == .archived else { return }
            // The field may close under the reader's hands: say why.
            focused.wrappedValue = false
            #if os(iOS)
            UIAccessibility.post(
                notification: .announcement,
                argument: String(localized: "This channel is archived. Sending messages is disabled."))
            #endif
        }
        .alert("Couldn't save the message on this device.", isPresented: $notStored) {
            // After the alert is gone: a draft changed meanwhile is asked about again.
            Button("Send anyway") { Task { send(evenIfNotStored: notStoredDraft) } }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("If you send it anyway and the app closes before it goes out, the message is lost.")
        }
    }

    /// Near the limit only.
    @ViewBuilder private func counter(_ length: Int) -> some View {
        if length > MessageFeed.maxLength - 200 {
            Text(verbatim: "\(length)/\(MessageFeed.maxLength)")
                .font(.caption2)
                .foregroundStyle(length > MessageFeed.maxLength ? .red : .secondary)
        }
    }

    private func format(_ format: MarkdownFormat) {
        let offsets = selection?.offsets(in: field.composerText)
        guard let result = field.format(format, selection: offsets, editing: edit?.token) else { return }
        selection = TextSelection(offsets: result.selection, in: result.text)
        announce(result.unwrapped ? String(localized: "Formatting removed") : String(localized: "Formatting added"))
    }

    private func pick(_ option: MentionCandidate) {
        guard let trigger else { return }
        let label = option.userId == mentionHerePickID ? mentionHerePickID : (option.label ?? option.name)
        let text = field.composerText
        let result = insertMention(text, trigger: trigger, caret: caret, label: label)
        field.setComposerText(result.value, editing: edit?.token)
        selection = TextSelection(offsets: result.caret..<result.caret, in: result.value)
        field.recordMentionPick(label: label, userId: option.userId)
        focused.wrappedValue = true
    }

    private func save(token: Int, over reviewed: Int? = nil) {
        Task {
            switch await directory.saveEdit(of: feed, thread: thread, token: token, over: reviewed) {
            case .saved: announce(String(localized: "Changes saved."))
            case .outdated: announce(String(localized: EditBar.text(of: .conflict)))
            case .unchanged, .refused, .failed, .superseded: break
            }
        }
    }

    private func send(evenIfNotStored reviewed: MessageFeed.ReviewedDraft? = nil) {
        let outcome =
            if let thread { directory.sendReply(of: thread, in: feed, evenIfNotStored: reviewed) } else {
                directory.sendDraft(of: feed, evenIfNotStored: reviewed)
            }
        switch outcome {
        case .queued(let id):
            onSent(id)
        case .notStored:
            notStoredDraft = thread?.reviewedDraft ?? feed.reviewedDraft
            notStored = true
        case .refused: break
        }
    }
}

/// Above the field while a message is edited: what is edited, the way out, and what went wrong.
private struct EditBar: View {
    let edit: MessageEdit
    /// The newer copy of a conflict, mentions as names.
    let latestText: String?
    let blocked: Bool
    /// The text is neither empty nor too long.
    let fits: Bool
    let onCancel: () -> Void
    /// With the version shown when the button was drawn.
    let onOverwrite: (Int) -> Void
    let onRetryLatest: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Label("Editing message", systemImage: "pencil")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.tint)
                Spacer(minLength: 0)
                if edit.saving {
                    ProgressView()
                        .controlSize(.mini)
                        .accessibilityLabel("Saving")
                }
                Button("Cancel", action: onCancel)
                    .font(.caption)
                    // A save under way cannot be taken back.
                    .disabled(edit.saving)
            }
            if let problem = edit.problem {
                Text(Self.text(of: problem))
                    .font(.caption)
                    .foregroundStyle(.red)
            }
            if edit.problem == .conflict { conflict }
        }
    }

    @ViewBuilder private var conflict: some View {
        if let latest = edit.latest {
            VStack(alignment: .leading, spacing: 4) {
                Text("Latest saved version")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Text(verbatim: latestText ?? latest.body)
                    .font(.callout)
                    .lineLimit(6)
            }
            .accessibilityElement(children: .combine)
            Button("Save my text over it") { onOverwrite(latest.version) }
                .font(.caption)
                .buttonStyle(.bordered)
                .disabled(blocked || !fits || edit.readingLatest)
        } else if edit.readingLatest {
            ProgressView().controlSize(.mini)
        } else if edit.latestFailed {
            HStack(spacing: 8) {
                Text("Couldn't load the latest saved version.")
                    .foregroundStyle(.secondary)
                Button("Try again", action: onRetryLatest)
            }
            .font(.caption)
        }
    }

    static func text(of problem: MessageEdit.Problem) -> LocalizedStringResource {
        switch problem {
        case .conflict: "The message was edited elsewhere. Review it and try again."
        case .forbidden: "You cannot edit this message."
        case .notFound: "Message not found."
        case .failed: "Couldn't save the message. Try again."
        }
    }
}

/// One row of the `@` suggestions: an initial for a person, a symbol and the channel explanation
/// for `@here`.
private struct MentionSuggestionRow: View {
    let candidate: MentionCandidate

    private var here: Bool { candidate.userId == mentionHerePickID }

    var body: some View {
        HStack(spacing: 10) {
            if here {
                Image(systemName: "megaphone")
                    .font(.caption.weight(.semibold))
                    .frame(width: 26, height: 26)
                    .background(.tint.opacity(0.14), in: Circle())
            } else if let initial = candidate.name.first {
                Text(verbatim: String(initial).uppercased())
                    .font(.caption.weight(.semibold))
                    .frame(width: 26, height: 26)
                    .background(.fill.secondary, in: Circle())
            } else {
                Image(systemName: "person")
                    .font(.caption)
                    .frame(width: 26, height: 26)
                    .background(.fill.secondary, in: Circle())
            }
            VStack(alignment: .leading, spacing: 1) {
                Text(verbatim: here ? "@here" : (candidate.label ?? candidate.name))
                    .font(.callout)
                    .foregroundStyle(.primary)
                if here {
                    Text("Everyone in this channel")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 6)
        .contentShape(.rect)
    }
}

/// The state of the live connection (UL-506), shown only while it is not simply up.
struct ConnectionBanner: View {
    let state: ConnectionState
    let refused: Bool

    var body: some View {
        if let text {
            HStack(spacing: 6) {
                if state != .offline { ProgressView().controlSize(.mini) }
                Text(text)
            }
            .font(.caption)
            .foregroundStyle(.secondary)
            .frame(maxWidth: .infinity)
            .padding(.vertical, 4)
            .background(.bar)
            .accessibilityElement(children: .combine)
            .transition(.move(edge: .top).combined(with: .opacity))
        }
    }

    private var text: LocalizedStringKey? {
        if refused { return "Confirm your email to get messages live." }
        switch state {
        case .connected: return nil
        case .connecting: return "Connecting\u{2026}"
        case .syncing: return "Updating\u{2026}"
        case .reconnecting: return "Reconnecting\u{2026}"
        // Offline after failed attempts: the network, the api or a timeout; the cause is not known.
        case .offline: return "No connection. Trying again\u{2026}"
        }
    }
}
