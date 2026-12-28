import AppCore
import SwiftUI

/// The workspace's "Saved" screen (UL-605, the web's UL-250): the messages the user saved for
/// themself, newest save first. Choosing one closes the screen and opens its channel around it;
/// a swipe removes it from the list. Only the user sees this list.
struct SavedMessagesSheet: View {
    let directory: ChannelDirectory
    let navigation: AppNavigation
    let user: CurrentUser?
    @Environment(\.dismiss) private var dismiss
    @State private var list: SavedMessagesList?
    @State private var removeFailed = false

    var body: some View {
        NavigationStack {
            Group {
                if let list {
                    content(list)
                } else {
                    ProgressView()
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .navigationTitle("Saved")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
        .task {
            if list == nil { list = directory.savedMessages() }
            await list?.load()
        }
        .alert("Couldn't remove it from saved. Try again.", isPresented: $removeFailed) {
            Button("OK", role: .cancel) {}
        }
    }

    @ViewBuilder private func content(_ list: SavedMessagesList) -> some View {
        if let items = directory.shown(list) {
            // Removing every loaded entry still leaves "Show older" while older pages exist.
            if directory.savedNote(list) == .nothingSaved {
                Text("Nothing saved yet. Use \u{201C}Add to saved\u{201D} in a message\u{2019}s menu to keep it here.")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .padding()
            } else {
                List {
                    // Above the rows: they are the last known ones, and the list can be long.
                    if list.loadFailure != nil {
                        Section {
                            VStack(spacing: 8) {
                                Text("Couldn\u{2019}t load saved messages.")
                                    .font(.callout)
                                    .foregroundStyle(.secondary)
                                Button("Try again") { Task { await list.catchUp() } }
                            }
                            .frame(maxWidth: .infinity)
                        }
                    }
                    if directory.savedNote(list) == .allHidden {
                        Section {
                            Text("The messages saved here are in channels that are not available to you.")
                                .font(.callout)
                                .foregroundStyle(.secondary)
                                .multilineTextAlignment(.center)
                                .frame(maxWidth: .infinity)
                        }
                    }
                    if !items.isEmpty {
                        Section {
                            ForEach(items) { item in
                                row(item, list: list)
                            }
                        } footer: {
                            Text("Messages you saved for yourself. Only you see this list.")
                        }
                    }
                    if list.hasMore {
                        Button {
                            Task { await list.loadMore() }
                        } label: {
                            HStack {
                                Text(list.moreFailed ? "Couldn\u{2019}t load saved messages. Try again." : "Show older")
                                if list.loadingMore { ProgressView() }
                            }
                            .frame(maxWidth: .infinity)
                        }
                        .disabled(list.loadingMore || list.loading)
                    }
                }
                .listStyle(.insetGrouped)
                .refreshable { await list.load() }
            }
        } else if list.loadFailure != nil {
            VStack(spacing: 12) {
                Text("Couldn\u{2019}t load saved messages.")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                Button("Try again") { Task { await list.load() } }
            }
            .padding()
        } else {
            ProgressView()
                .accessibilityLabel("Loading saved messages")
        }
    }

    private func row(_ item: SavedMessage, list: SavedMessagesList) -> some View {
        let author = authorName(item.message.authorId, names: list.names)
        let channel = channelLabel(item)
        let date = item.message.createdAt.formatted(.dateTime.day().month().year().hour().minute())
        let text = item.message.deletedAt != nil
            ? String(localized: item.message.deletedByModerator ? "Message deleted by admin" : "Message deleted")
            : MessageMarkdown.plainPreview(
                item.message.previewBody, names: list.names, currentUserID: user?.id ?? "",
                unknownUserLabel: String(localized: "unknown user", comment: "A mention of a user the client does not know"))
        return Button {
            open(item)
        } label: {
            VStack(alignment: .leading, spacing: 3) {
                Label {
                    Text(verbatim: channel)
                } icon: {
                    Image(systemName: channelIcon(item.channelKind))
                }
                .font(.caption)
                .foregroundStyle(.secondary)
                HStack(alignment: .firstTextBaseline, spacing: 8) {
                    Text(verbatim: author).font(.subheadline.bold())
                    Text(verbatim: date)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Text(verbatim: text)
                    .font(item.message.deletedAt != nil ? .callout.italic() : .callout)
                    .foregroundStyle(item.message.deletedAt != nil ? .secondary : .primary)
                    .lineLimit(4)
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.vertical, 2)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        // Two saves by one author must sound different: the label carries the place, date and text.
        .accessibilityLabel("Go to the message by \(author) in \(channel), \(date): \(text)")
        .accessibilityHint("Opens the message in the channel")
        .swipeActions(edge: .trailing, allowsFullSwipe: true) {
            Button("Remove from saved", systemImage: "bookmark.slash", role: .destructive) { remove(item, from: list) }
                .accessibilityLabel("Remove from saved the message by \(author): \(text)")
        }
        .contextMenu {
            Button("Open in channel", systemImage: "arrow.right.circle") { open(item) }
            Button("Remove from saved", systemImage: "bookmark.slash", role: .destructive) { remove(item, from: list) }
        }
    }

    private func open(_ item: SavedMessage) {
        dismiss()
        if let seq = item.message.seq {
            navigation.open(channel: item.channelID, message: item.message.id, seq: seq)
        } else {
            navigation.open(channel: item.channelID)
        }
    }

    private func remove(_ item: SavedMessage, from list: SavedMessagesList) {
        Task {
            do {
                try await list.remove(item)
            } catch {
                removeFailed = true
            }
        }
    }

    private func authorName(_ userId: String, names: [String: String]) -> String {
        if userId == user?.id { return String(localized: "You") }
        return names[userId] ?? String(localized: "Member", comment: "The author of a message whose name is not known")
    }

    /// A project channel by its name; a conversation by its people when the sidebar lists it.
    private func channelLabel(_ item: SavedMessage) -> String {
        MessageChannelLabel.title(
            kind: item.channelKind, id: item.channelID, name: item.channelName, directory: directory)
    }

    private func channelIcon(_ kind: SavedMessage.ChannelKind) -> String {
        MessageChannelLabel.systemImage(kind)
    }
}
