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

/// An open thread (UL-599): the message, then its replies from the oldest on. Over the feed on iPhone,
/// in a column beside it on iPad.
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
            if let user, let feed, let thread = feed.threads[target.rootID] {
                ThreadContent(
                    thread: thread, feed: feed, user: user, attachments: attachments, navigation: navigation,
                    covers: covers)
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

    init(_ geometry: ScrollGeometry) {
        // What a bar over the list covers is not the end.
        let bottom = geometry.contentOffset.y + geometry.containerSize.height - geometry.contentInsets.bottom
        atEnd = bottom >= geometry.contentSize.height - 40
        height = geometry.contentSize.height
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
    let feed: MessageFeed
    let user: CurrentUser
    let attachments: AttachmentStore?
    let navigation: AppNavigation
    let covers: Bool
    @State private var follow = ThreadFollow()
    @State private var onScreen = false
    /// The last reply before a page the reader asked for: VoiceOver goes on after it.
    @State private var continuesAfter: Int?
    @State private var file: DownloadPresentation?
    @State private var downloadFailed = false
    @AccessibilityFocusState private var voiceOverFocus: String?

    private var newCount: Int {
        follow.newCount(in: thread.replies, newestKnown: thread.newestKnown, readerID: user.id)
    }

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                if let root = thread.root { list(root) }
            }
            .onScrollGeometryChange(for: ScrollPlace.self, of: ScrollPlace.init) { old, new in
                guard thread.root != nil else { return }
                follow.moved(atEnd: new.atEnd, growth: new.height - old.height, loading: thread.loadingMore)
                noteShown()
            }
            .overlay { if thread.root == nil { placeholder } }
            .overlay(alignment: .bottom) {
                if newCount > 0 {
                    pill(using: proxy)
                }
            }
            .onChange(of: thread.replies.last?.id) { _, last in
                if let continuesAfter, let next = thread.replies.first(where: { $0.threadSeq > continuesAfter }) {
                    voiceOverFocus = next.id
                    self.continuesAfter = nil
                }
                if follow.following, let last { proxy.scrollTo(last, anchor: .bottom) }
                noteShown()
            }
        }
        .onChange(of: thread.root == nil, initial: true) { _, _ in noteShown() }
        .onChange(of: newCount) { old, new in
            // Once, not for every reply that follows.
            if old == 0, new > 0 { announce(String(localized: "\(new) new replies")) }
        }
        .onChange(of: thread.failure) { _, failure in
            switch failure {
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
        .sheet(item: $file) { $0.view.coversFeed(navigation) }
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
            } else if thread.replies.isEmpty, !thread.hasMore {
                Text("No replies yet").font(.callout).foregroundStyle(.secondary)
            }
            ForEach(thread.replies) { reply in
                row(reply.message)
                    .id(reply.id)
                    .accessibilityFocused($voiceOverFocus, equals: reply.id)
            }
            if thread.hasMore { more }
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
            Text("This message is not available.").foregroundStyle(.secondary).padding()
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
                proxy.scrollTo(last.id, anchor: .bottom)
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

    /// Reading only: a reply has no menu yet.
    private func row(_ message: FeedMessage) -> some View {
        MessageRow(
            message: message, author: feed.authorName(for: message.authorId, readerID: user.id),
            names: feed.mentionNames(readerID: user.id, readerName: user.name), currentUserID: user.id,
            pinned: false, saved: false, attachments: attachments, window: navigation.windowID,
            openImage: { attachments?.openImage($0, of: message, in: feed) }, download: download,
            menuContent: AnyView(EmptyView()), canRetry: false, onRetry: {}, onDiscard: {})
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
        guard let attachments else { return }
        Task {
            do {
                let downloaded = try await attachments.downloaded(attachment)
                if onScreen { file = downloaded }
            } catch {
                if onScreen, !(error is CancellationError) { downloadFailed = true }
            }
        }
    }

    private func announce(_ text: String) {
        if onScreen { AccessibilityNotification.Announcement(text).post() }
    }
}
