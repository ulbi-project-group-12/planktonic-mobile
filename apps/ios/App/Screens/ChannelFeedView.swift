import AppCore
import SwiftUI

/// A channel's feed (UL-505): history loads upwards, a message shows at once and is marked
/// "sending" until the server stores it, a failed one offers to retry with the same key.
struct ChannelFeedView: View {
    let directory: ChannelDirectory
    let channelID: String
    let user: CurrentUser?

    var body: some View {
        Group {
            if let user, let feed = directory.feed(for: channelID, authorID: user.id) {
                FeedContent(feed: feed, userID: user.id)
                    .id(channelID)
            } else {
                ContentUnavailableView("Choose a channel", systemImage: "text.bubble")
            }
        }
        .navigationTitle(directory.title(for: channelID) ?? "")
        .navigationBarTitleDisplayMode(.inline)
    }
}

private struct FeedContent: View {
    let feed: MessageFeed
    let userID: String
    @Environment(\.scenePhase) private var scenePhase
    /// The message kept in place while an older page is put above it.
    @State private var anchor: String?
    /// The first page is laid out at the bottom: only then may the top row ask for older ones
    /// (a lazy stack lays out its top rows while it settles).
    @State private var settled = false
    @FocusState private var composing: Bool

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 12) {
                if feed.hasOlder, settled {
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
                    MessageRow(
                        message: message, author: author(of: message),
                        onRetry: { feed.retry(message.clientMsgId) },
                        onDiscard: { feed.discard(message.clientMsgId) })
                }
            }
            .scrollTargetLayout()
            .padding(.horizontal)
            .padding(.vertical, 8)
        }
        .scrollPosition(id: $anchor, anchor: .top)
        .defaultScrollAnchor(.bottom)
        .scrollDismissesKeyboard(.interactively)
        .overlay {
            if !feed.loadedOnce {
                if feed.loadFailure != nil {
                    VStack(spacing: 12) {
                        FeedFailureText(failure: feed.loadFailure)
                        Button("Try again") { Task { await feed.loadLatest() } }
                    }
                    .padding()
                } else {
                    ProgressView()
                }
            } else if feed.timeline.isEmpty {
                ContentUnavailableView("No messages yet", systemImage: "text.bubble")
            }
        }
        .safeAreaInset(edge: .bottom) {
            Composer(feed: feed, focused: $composing) { sentID in
                withAnimation { anchor = sentID }
            }
        }
        .task {
            await feed.loadLatest()
            try? await Task.sleep(for: .milliseconds(400))
            settled = true
        }
        // Back in the foreground: what was posted meanwhile (live updates are UL-506).
        .onChange(of: scenePhase) { _, phase in
            guard phase == .active else { return }
            Task { await feed.loadLatest() }
        }
    }

    private func author(of message: FeedMessage) -> String {
        if message.authorId == userID { return String(localized: "You") }
        return feed.names[message.authorId] ?? String(localized: "Member", comment: "The author of a message whose name is not known")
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

private struct MessageRow: View {
    let message: FeedMessage
    let author: String
    let onRetry: () -> Void
    let onDiscard: () -> Void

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
                Spacer(minLength: 0)
                DeliveryMark(delivery: message.delivery)
            }
            if message.deletedAt != nil {
                Text(message.deletedByModerator ? "Message deleted by a moderator" : "Message deleted")
                    .font(.callout.italic())
                    .foregroundStyle(.secondary)
            } else {
                MarkdownBody(markdown: message.markdown)
                    .opacity(message.delivery == .sent ? 1 : 0.6)
            }
            if message.delivery == .failed {
                HStack {
                    Button("Retry", systemImage: "arrow.clockwise", action: onRetry)
                    Button("Delete", systemImage: "trash", role: .destructive, action: onDiscard)
                }
                .font(.caption)
                .buttonStyle(.borderless)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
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

/// The blocks of a message, drawn with the web's chat styles in mind.
private struct MarkdownBody: View {
    let markdown: MessageMarkdown

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            ForEach(markdown.blocks) { block in
                BlockView(block: block)
            }
        }
        .textSelection(.enabled)
    }
}

private struct BlockView: View {
    let block: MessageMarkdown.Block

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
            Text(block.text)
        case .heading(let level):
            Text(block.text).font(level <= 1 ? .title3.bold() : level == 2 ? .headline : .subheadline.bold())
        case .listItem(let ordinal, let depth):
            HStack(alignment: .firstTextBaseline, spacing: 6) {
                Text(verbatim: ordinal.map { "\($0)." } ?? "\u{2022}")
                    .monospacedDigit()
                Text(block.text)
            }
            .padding(.leading, CGFloat(depth - 1) * 16)
        case .listItemContinuation(let depth):
            Text(block.text).padding(.leading, CGFloat(depth - 1) * 16 + 14)
        case .code:
            ScrollView(.horizontal) {
                Text(block.text).font(.system(.footnote, design: .monospaced)).padding(8)
            }
            .background(.fill.tertiary, in: .rect(cornerRadius: 6))
        case .table:
            ScrollView(.horizontal) {
                Text(block.text).font(.system(.footnote, design: .monospaced))
            }
        case .thematicBreak:
            Divider()
        }
    }
}

private struct Composer: View {
    let feed: MessageFeed
    let focused: FocusState<Bool>.Binding
    /// The outbox id of the message just sent, to scroll to it.
    let onSent: (String) -> Void

    var body: some View {
        @Bindable var feed = feed
        HStack(alignment: .bottom, spacing: 8) {
            TextField("Message", text: $feed.draft, axis: .vertical)
                .lineLimit(1...6)
                .focused(focused)
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(.fill.tertiary, in: .rect(cornerRadius: 18))
            Button(action: send) {
                Image(systemName: "arrow.up.circle.fill").font(.title)
            }
            .disabled(!MessageFeed.fits(feed.draft))
            .keyboardShortcut(.return, modifiers: .command)
            .accessibilityLabel("Send")
        }
        .overlay(alignment: .topTrailing) {
            let length = feed.draft.utf16.count
            if length > MessageFeed.maxLength - 200 {
                Text(verbatim: "\(length)/\(MessageFeed.maxLength)")
                    .font(.caption2)
                    .foregroundStyle(length > MessageFeed.maxLength ? .red : .secondary)
                    .offset(y: -16)
            }
        }
        .padding(.horizontal)
        .padding(.vertical, 8)
        .background(.bar)
    }

    private func send() {
        guard feed.send(feed.draft) else { return }
        feed.draft = ""
        if let sent = feed.outbox.last?.id { onSent(sent) }
    }
}
