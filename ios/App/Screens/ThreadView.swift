import AppCore
import SwiftUI

/// The thread under a message in the feed (UL-599): who answered last, how many replies, how long ago.
/// Tapping it opens the thread.
struct ThreadLine: View {
    let thread: ThreadSummary
    let name: (String) -> String?
    let open: () -> Void

    private var names: [String] {
        thread.recentReplierIDs.prefix(3).map {
            name($0) ?? String(localized: "Member", comment: "The author of a message whose name is not known")
        }
    }

    var body: some View {
        // The time goes on without a change of the thread.
        TimelineView(.everyMinute) { context in
            let ago = Self.ago(thread.lastReplyAt, now: max(context.date, .now))
            Button(action: open) {
                HStack(spacing: 8) {
                    HStack(spacing: -6) {
                        ForEach(Array(names.enumerated()), id: \.offset) { _, name in InitialsCircle(name: name) }
                    }
                    Text("\(thread.replyCount) replies")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(.tint)
                    Text("Last reply \(ago)")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                .frame(minHeight: 44)
                .contentShape(.rect)
            }
            .buttonStyle(.plain)
            .hoverEffect(.highlight)
            .accessibilityLabel("\(String(localized: "\(thread.replyCount) replies")), last reply \(ago). Open thread")
        }
    }

    /// Under a minute it is "now": the line is redrawn once a minute. A server's clock ahead of the
    /// phone's says so too.
    private static func ago(_ date: Date, now: Date) -> String {
        let formatter = RelativeDateTimeFormatter()
        formatter.dateTimeStyle = .named
        let seconds = now.timeIntervalSince(date)
        return formatter.localizedString(fromTimeInterval: seconds < 60 ? 0 : -seconds)
    }
}

private struct InitialsCircle: View {
    let name: String
    @ScaledMetric(relativeTo: .caption) private var size = 24

    var body: some View {
        Text(verbatim: String(name.split(separator: " ").prefix(2).compactMap(\.first)).uppercased())
            .font(.caption2.weight(.semibold))
            .lineLimit(1)
            .minimumScaleFactor(0.6)
            .frame(width: size, height: size)
            .background(.fill.secondary, in: .circle)
            .background(.background, in: .circle)
            .overlay { Circle().strokeBorder(.background, lineWidth: 1.5) }
    }
}

/// An open thread (UL-599): the message, its replies from the oldest on and the field for one (UL-988).
/// Over the feed on iPhone, in a column beside it on iPad.
struct ThreadView: View {
    let directory: ChannelDirectory
    let target: ThreadTarget
    let user: CurrentUser?
    let attachments: AttachmentStore?
    let navigation: AppNavigation
    /// It is pushed over the feed.
    let covers: Bool
    @Environment(RealtimeStore.self) private var realtime

    /// The one the channel has: a thread never makes another, or a removed channel would come back.
    private var feed: MessageFeed? { directory.keptFeed(target.channelID) }

    var body: some View {
        Group {
            if let user, let feed, let thread = feed.threads[target.rootID],
                let composer = feed.threadComposers[target.rootID]
            {
                ThreadContent(
                    thread: thread, composer: composer, feed: feed, directory: directory, user: user,
                    attachments: attachments, navigation: navigation, covers: covers)
                    .id(ObjectIdentifier(thread))
            } else {
                // Until the shell has opened it.
                Color.clear
            }
        }
        .safeAreaInset(edge: .top, spacing: 0) {
            if covers {
                ConnectionBanner(state: realtime.state, refused: realtime.refused)
            } else {
                ThreadColumnHeader { navigation.closeThread() }
            }
        }
        .navigationTitle("Thread")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            // Also back from another tab, where the channel was left.
            if covers { attachments?.channelOpened(target.channelID, window: navigation.windowID) }
        }
        .onDisappear {
            // Another tab, another channel or the list: the feed underneath cannot tell that it was left.
            guard covers, !navigation.keepsOpen(channel: target.channelID) else { return }
            feed?.leftUnderThread(in: navigation.windowID)
            attachments?.channelLeft(target.channelID, window: navigation.windowID)
        }
    }
}

/// Where a list is scrolled to, for `ThreadFollow`.
struct ScrollPlace: Equatable {
    let atEnd: Bool
    let height: CGFloat
    /// What of the list does not fit above the bars: the keyboard and a taller field add to it.
    let overflow: CGFloat

    init(_ geometry: ScrollGeometry) {
        // What a bar over the list covers is not the end.
        let bottom = geometry.contentOffset.y + geometry.containerSize.height - geometry.contentInsets.bottom
        atEnd = bottom >= geometry.contentSize.height - 40
        height = geometry.contentSize.height
        overflow = height + geometry.contentInsets.bottom - geometry.containerSize.height
    }
}

private struct ThreadColumnHeader: View {
    let close: () -> Void
    @AccessibilityFocusState private var focused: Bool

    var body: some View {
        HStack {
            Text("Thread")
                .font(.headline)
                .accessibilityAddTraits(.isHeader)
                .accessibilityFocused($focused)
            Spacer()
            Button("Close thread", systemImage: "xmark", action: close)
                .labelStyle(.iconOnly)
                .frame(minWidth: 44, minHeight: 44)
                .contentShape(.rect)
                .hoverEffect(.highlight)
        }
        .padding(.leading)
        .padding(.trailing, 4)
        .background(.bar)
        // It opened beside the row that was tapped.
        .onAppear { focused = true }
    }
}

private struct ThreadContent: View {
    let thread: ThreadStore
    let composer: ThreadComposer
    let feed: MessageFeed
    let directory: ChannelDirectory
    let user: CurrentUser
    let attachments: AttachmentStore?
    let navigation: AppNavigation
    let covers: Bool
    @State private var follow = ThreadFollow()
    @State private var onScreen = false
    /// The last reply before a page the reader asked for: VoiceOver goes on after it.
    @State private var continuesAfter: Int?
    @State private var file: ChannelBound<DownloadPresentation>?
    @State private var downloadFailed = false
    @State private var discardFailed = false
    /// Nor could the device note that it is not to be sent.
    @State private var deletedMayGo = false
    /// The stored reply whose deletion waits for the confirmation.
    @State private var deleting: ChannelBound<FeedMessage>?
    @FocusState private var composing: Bool
    @AccessibilityFocusState private var voiceOverFocus: String?

    /// The last row, the reader's own unsent reply among them.
    private var lastID: String? {
        composer.unsent.last?.id ?? thread.ahead.last?.id ?? thread.replies.last?.id
    }

    private var newCount: Int {
        follow.newCount(in: thread.replies + thread.ahead, newestKnown: thread.newestKnown, readerID: user.id)
    }

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                if let root = thread.root { list(root) }
            }
            .onScrollGeometryChange(for: ScrollPlace.self, of: ScrollPlace.init) { old, new in
                guard thread.root != nil else { return }
                follow.moved(atEnd: new.atEnd, growth: new.overflow - old.overflow, loading: thread.loadingMore)
                // The keyboard or a taller field came over the end.
                if new.height == old.height, new.overflow > old.overflow { followEnd(using: proxy) }
                noteShown()
            }
            .scrollDismissesKeyboard(.interactively)
            .overlay {
                // On iPad the closed channel beside it tells what was lost there.
                if thread.root == nil, covers, feed.isClosed, !directory.isRefused {
                    ClosedPlace(directory: directory, channelID: feed.channelID) { placeholder }
                } else if thread.root == nil {
                    placeholder
                }
            }
            .overlay(alignment: .bottom) {
                if newCount > 0 {
                    pill(using: proxy)
                }
            }
            .onChange(of: thread.replies.last?.id) { _, _ in
                if let continuesAfter, let next = thread.replies.first(where: { $0.threadSeq > continuesAfter }) {
                    voiceOverFocus = next.id
                    self.continuesAfter = nil
                }
                followEnd(using: proxy)
                noteShown()
            }
            .onChange(of: lastID) { _, _ in followEnd(using: proxy) }
            .safeAreaInset(edge: .bottom) {
                if thread.root != nil {
                    Composer(
                        feed: feed, thread: composer, directory: directory, navigation: navigation,
                        focused: $composing, sharesScreen: !covers,
                        // The reader's own reply leads to the end.
                        onSent: { id in
                            follow.goToEnd()
                            withAnimation { proxy.scrollTo(id, anchor: .bottom) }
                        },
                        announce: announce)
                }
            }
        }
        .modifier(MessageChangeDialogs(
            changes: composer.changes, closed: feed.isClosed, deleting: $deleting.over(feed),
            authorName: { feed.authorName(for: $0, readerID: user.id) }, onDelete: delete))
        .onChange(of: thread.root == nil, initial: true) { _, hidden in
            if hidden { (deleting, file, downloadFailed, discardFailed) = (nil, nil, false, false) }
            noteShown()
        }
        .onChange(of: newCount) { old, new in
            // Once, not for every reply that follows.
            if old == 0, new > 0 { announce(String(localized: "\(new) new replies")) }
        }
        .onChange(of: thread.notice) { _, notice in
            switch notice {
            // The feed beside the thread says it itself.
            case .channelClosed?:
                if covers || !feed.loadedOnce { announce(String(localized: "This channel is not available to you.")) }
            case .notAvailable?: announce(String(localized: "This message is not available."))
            case .notLoaded?: announce(String(localized: "Couldn't load the thread."))
            case nil: break
            }
        }
        .onChange(of: thread.moreFailed) { _, failed in
            if failed { announce(String(localized: "Couldn't load the thread.")) }
        }
        .onAppear { onScreen = true }
        .onDisappear { onScreen = false }
        .alert("Couldn't download the file. Try again.", isPresented: $downloadFailed) {
            Button("OK", role: .cancel) {}
        }
        .alert("Couldn't delete the message from this device.", isPresented: $discardFailed) {
            Button("OK", role: .cancel) {}
        } message: {
            if deletedMayGo {
                Text("It stays here, but may be sent after the app restarts. Free up some storage and delete it again.")
            } else {
                Text("It stays here and is not sent unless you tap Retry. Free up some storage and try again.")
            }
        }
        .sheet(item: $file.over(feed)) { $0.view.coversFeed(navigation) }
        .fullScreenCover(item: lightbox) { selection in
            AttachmentLightbox(selection: selection, store: attachments, window: navigation.windowID)
                .coversFeed(navigation)
        }
    }

    private func list(_ root: FeedMessage) -> some View {
        LazyVStack(alignment: .leading, spacing: 12) {
            row(root)
            if let count = root.thread?.replyCount, count > 0 {
                HStack {
                    Text("\(count) replies")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .fixedSize()
                    VStack { Divider() }
                }
                .accessibilityElement(children: .combine)
                .accessibilityAddTraits(.isHeader)
            } else if lastID == nil, !thread.hasMore {
                Text("No replies yet").font(.callout).foregroundStyle(.secondary)
            }
            ForEach(thread.replies) { replyRow($0.message) }
            if thread.hasMore { more }
            ForEach(thread.ahead) { replyRow($0.message) }
            ForEach(composer.unsent) { replyRow($0) }
        }
        .padding(.horizontal)
        .padding(.vertical, 8)
    }

    /// The button and the wait have the same place, and the failure stands under them, so that its coming
    /// and going does not move the button under a finger.
    private var more: some View {
        VStack(spacing: 4) {
            Button {
                follow.stay()
                continuesAfter = thread.replies.last?.threadSeq
                thread.loadMore()
            } label: {
                Text("Load more replies")
                    .opacity(thread.loadingMore ? 0 : 1)
                    .overlay { if thread.loadingMore { ProgressView() } }
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .contentShape(.rect)
            }
            .disabled(thread.loadingMore)
            if thread.moreFailed {
                Text("Couldn't load the thread.").font(.caption).foregroundStyle(.red)
            }
        }
    }

    @ViewBuilder private var placeholder: some View {
        switch thread.failure {
        case nil:
            ProgressView().accessibilityLabel("Loading thread")
        case .notAvailable?:
            VStack(spacing: 12) {
                Text(
                    !feed.isClosed
                        ? "This message is not available."
                        : directory.isRefused ? "Workspace not found" : "This channel is not available to you.")
                    .foregroundStyle(.secondary)
                if feed.isClosed {
                    // The feed's own button is under this screen on a phone.
                    Button("Try again") { Task { await directory.retryClosed(feed) } }
                } else if thread.gaveUp {
                    Button("Try again") { thread.reload() }
                }
            }
            .padding()
        case .notLoaded?:
            VStack(spacing: 12) {
                Text("Couldn't load the thread.").foregroundStyle(.red)
                Button("Try again") { thread.reload() }
            }
            .padding()
        }
    }

    private func pill(using proxy: ScrollViewProxy) -> some View {
        Button {
            follow.goToEnd()
            if thread.hasMore {
                thread.loadToEnd()
            } else if let last = thread.replies.last {
                followEnd(using: proxy)
                voiceOverFocus = last.id
            }
            noteShown()
        } label: {
            Label("\(newCount) new replies", systemImage: "arrow.down")
                .font(.callout.weight(.medium))
                .padding(.horizontal, 12)
                .padding(.vertical, 7)
        }
        .buttonStyle(.borderedProminent)
        .buttonBorderShape(.capsule)
        .shadow(radius: 3, y: 1)
        .padding(.bottom, 8)
    }

    /// A reply as the reader's own change leaves it, with its menu.
    private func replyRow(_ message: FeedMessage) -> some View {
        let shown = composer.changes.shown(message)
        return row(shown, menu: AnyView(menuItems(for: shown)))
            .contextMenu { menuItems(for: shown) }
            .id(message.id)
            .accessibilityFocused($voiceOverFocus, equals: message.id)
    }

    /// The root has no menu here: the feed has it.
    private func row(_ message: FeedMessage, menu: AnyView = AnyView(EmptyView())) -> some View {
        MessageRow(
            message: message, author: feed.authorName(for: message.authorId, readerID: user.id),
            names: feed.mentionNames(readerID: user.id, readerName: user.name), currentUserID: user.id,
            pinned: false, saved: false, attachments: attachments, window: navigation.windowID,
            openImage: { attachments?.openImage($0, of: message, in: feed) }, download: download,
            menuContent: menu, canRetry: directory.composerBlock(for: feed) == nil,
            offersRetry: composer.canRetry(message.id),
            onRetry: { directory.retry(message.id, of: feed, thread: composer) },
            onDiscard: {
                guard !composer.discard(message.id) else { return }
                (discardFailed, deletedMayGo) = (true, composer.mayStillGo(message.id))
            },
            onOpenOriginal: { original in Task { await directory.openOriginal(original, navigation: navigation) } })
    }

    /// The web's two actions: a reply takes no pins, saves or reactions.
    @ViewBuilder private func menuItems(for message: FeedMessage) -> some View {
        let actions = composer.changes.actions(for: message, blocked: directory.composerBlock(for: feed) != nil)
        if actions.edit {
            Button { composer.changes.beginEdit(message.id) } label: {
                Label("Edit", systemImage: "pencil")
            }
        }
        if actions.delete {
            Button(role: .destructive) { deleting = ChannelBound(message, over: feed) } label: {
                Label("Delete", systemImage: "trash")
            }
        }
    }

    /// The composer owns the request, so it goes on when the thread closes.
    private func delete(_ message: FeedMessage) {
        Task {
            if await directory.delete(message, of: feed, thread: composer), !feed.isClosed {
                announce(String(localized: "Message deleted"))
            }
        }
    }

    private func followEnd(using proxy: ScrollViewProxy) {
        if follow.following, let lastID { proxy.scrollTo(lastID, anchor: .bottom) }
    }

    private func noteShown() {
        guard thread.root != nil else { return }
        follow.shown(loadedThrough: thread.replies.last?.threadSeq ?? 0, newestKnown: thread.newestKnown)
    }

    /// Beside the feed the feed shows it.
    private var lightbox: Binding<AttachmentLightboxSelection?> {
        Binding(
            get: { covers ? attachments?.viewer(in: feed.channelID) : nil },
            set: { if $0 == nil { attachments?.closeViewer(in: feed.channelID) } })
    }

    private func download(_ attachment: FeedAttachment) {
        guard let attachments, let opening = ChannelBound(attachment, over: feed) else { return }
        Task {
            do {
                let downloaded = try await attachments.downloaded(attachment, in: feed)
                if onScreen, thread.root != nil, let bound = opening.with(downloaded) { file = bound }
            } catch {
                if onScreen, thread.root != nil, opening.shown != nil, !(error is CancellationError) { downloadFailed = true }
            }
        }
    }

    private func announce(_ text: String) {
        if onScreen { AccessibilityNotification.Announcement(text).post() }
    }
}
