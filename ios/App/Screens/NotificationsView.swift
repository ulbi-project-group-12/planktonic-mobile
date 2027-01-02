import AppCore
import SwiftUI

/// The notification centre (UL-670): what reached the reader in any of their workspaces, the newest first. A tap opens the
/// message, thread or task, in its own workspace, and marks the row as read (UL-1004); until it has opened, the list stays.
struct NotificationsSheet: View {
    let directory: ChannelDirectory
    let workspaces: WorkspaceStore
    let navigation: AppNavigation
    let userID: @MainActor () -> String?
    @Environment(\.dismiss) private var dismiss
    @State private var opening: NotificationOpening?
    @State private var center: NotificationCenterStore?

    var body: some View {
        NavigationStack {
            Group {
                if let center, let opening {
                    NotificationList(center: center, opening: opening)
                } else {
                    Color.clear
                }
            }
            .navigationTitle("Notifications")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
                ToolbarItem(placement: .primaryAction) {
                    Button("Read all") { center?.readAll() }
                        .disabled(center?.hasUnread != true || center?.isReadingAll == true)
                }
            }
        }
        .presentationDetents([.large])
        .onAppear {
            // Again after something covered the whole screen: the same list.
            if center == nil { center = directory.notificationCenter() }
            guard let center else { return }
            if opening == nil {
                opening = NotificationOpening(
                    center: center, directory: directory, workspaces: workspaces, navigation: navigation, userID: userID)
            }
            center.appear(in: navigation.windowID)
        }
        .onDisappear {
            center?.disappear(in: navigation.windowID)
            opening?.cancel()
        }
    }
}

/// The bell over the list of chats, with the number of unread notifications. The number stands beside the bell and not over
/// it: nothing cuts it off, also with large text.
struct NotificationBell: View {
    let unread: Int?
    let open: () -> Void

    private var count: Int { unread ?? 0 }

    var body: some View {
        Button(action: open) {
            HStack(spacing: 4) {
                Image(systemName: "bell")
                if count > 0 {
                    Text(verbatim: count > 99 ? "99+" : "\(count)")
                        .font(.caption2.weight(.semibold))
                        .monospacedDigit()
                        .foregroundStyle(.white)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(.red, in: .capsule)
                }
            }
            .fixedSize()
            // The bar has no room for more; a long press shows it large.
            .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        }
        .accessibilityLabel("Notifications")
        .accessibilityValue(count > 0 ? spoken : "")
        .accessibilityHint("Shows the notifications from all your workspaces")
        .accessibilityShowsLargeContentViewer {
            Label(count > 0 ? spoken : String(localized: "Notifications"), systemImage: "bell")
        }
        .onChange(of: unread) { old, new in
            // Not the first one, and not a lower one.
            guard let old, let new, new > old else { return }
            var text = AttributedString(spoken)
            text.accessibilitySpeechAnnouncementPriority = .low
            AccessibilityNotification.Announcement(text).post()
        }
    }

    private var spoken: String { String(localized: "\(count) unread notifications") }
}

private struct NotificationList: View {
    let center: NotificationCenterStore
    let opening: NotificationOpening
    @State private var hold = NotificationHold()
    /// The row to go to once the list has it.
    @State private var destination: String?
    @State private var height: CGFloat = 0
    @State private var failuresHeight: CGFloat = 0
    @AccessibilityFocusState private var focused: String?

    var body: some View {
        ScrollViewReader { scroll in
            List {
                if let rows = center.rows {
                    if rows.isEmpty {
                        Text("No notifications yet. Mentions and replies in your threads show up here.")
                            .foregroundStyle(.secondary)
                    }
                    ForEach(hold.drawn(rows)) { row in
                        NotificationRowView(row: row, isOpening: opening.openingID == row.id) { opening.open(row) }
                            .accessibilityFocused($focused, equals: row.id)
                            // Without opening it. VoiceOver has it among the actions of the row.
                            .swipeActions(edge: .leading) {
                                if row.isUnread {
                                    Button("Mark read", systemImage: "checkmark") { center.markRead(row.id) }.tint(.accentColor)
                                }
                            }
                    }
                    if center.hasOlder || center.olderFailed { older }
                } else if center.couldNotLoad {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("Could not load notifications.")
                        Button("Try again") { center.refresh() }.buttonStyle(.borderless).frame(minHeight: 44)
                    }
                } else {
                    ProgressView().frame(maxWidth: .infinity).accessibilityLabel("Loading notifications")
                }
            }
            .refreshable { await center.refreshed() }
            .onScrollGeometryChange(for: Bool.self) { $0.contentOffset.y + $0.contentInsets.top <= 1 } action: { _, atTop in
                hold.scrolled(atTop: atTop, over: center.rows ?? [])
            }
            // Both lie over the list, so no row moves under a finger when they come.
            .overlay(alignment: .top) {
                if hold.hasNew(center.rows ?? []) {
                    Button {
                        hold.showAll()
                        destination = center.rows?.first?.id
                    } label: {
                        Label("New notifications", systemImage: "arrow.up").frame(minHeight: 32)
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .padding(8)
                }
            }
            .safeAreaInset(edge: .bottom) {
                if center.failed && center.rows != nil || center.readFailed { failures }
            }
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
            // It runs after the update that put the held rows into the list: before it there is no such row to scroll to, and
            // VoiceOver can go only to one that is on screen.
            .task(id: destination) {
                guard let row = destination else { return }
                scroll.scrollTo(row, anchor: .top)
                await Task.yield()
                guard !Task.isCancelled else { return }
                focused = row
                destination = nil
            }
        }
        .onChange(of: hold.hasNew(center.rows ?? [])) { _, hasNew in
            if hasNew { announce(String(localized: "New notifications")) }
        }
        .onChange(of: center.failed) { _, failed in
            if failed { announce(String(localized: "Could not load notifications.")) }
        }
        // Once for each failure: its text can go with the rows after a connect and come back with them.
        .onChange(of: center.readFailures) { announce(String(localized: "Could not mark notifications as read.")) }
        .onChange(of: center.olderFailed) { _, failed in
            if failed { announce(String(localized: "Couldn\u{2019}t load older notifications")) }
        }
        .alert(
            opening.confirming.map { Text("The app will switch to the workspace \($0.workspaceName).") } ?? Text(verbatim: ""),
            isPresented: shown(opening.confirming != nil), presenting: opening.confirming
        ) { change in
            Button("Not now", role: .cancel) { close(change.row) }
            Button("Open", role: .destructive) { opening.confirm() }
        } message: { change in
            Text(verbatim: NotificationTexts.warning(change.losing))
        }
        .alert("Couldn\u{2019}t open the notification", isPresented: shown(opening.failure != nil), presenting: opening.failure) { failure in
            if failure.reason.mayRetry { Button("Try again") { opening.retry() } }
            Button("Close", role: .cancel) { close(failure.row) }
        } message: { failure in
            Text(NotificationTexts.reason(failure))
        }
    }

    /// Every button of an alert ends what it shows. Written here as well, its closing would stop what the button has started.
    private func shown(_ isShown: Bool) -> Binding<Bool> { Binding(get: { isShown }, set: { _ in }) }

    /// VoiceOver goes back to the row that was tapped.
    private func close(_ row: NotificationRow) {
        opening.cancel()
        focused = row.id
    }

    private func announce(_ text: String) { AccessibilityNotification.Announcement(text).post() }

    @ViewBuilder private var older: some View {
        if center.olderFailed {
            Text("Couldn\u{2019}t load older notifications").font(.callout).foregroundStyle(.red)
        }
        Button {
            center.showOlder()
        } label: {
            HStack(spacing: 8) {
                Text("Show older notifications")
                if center.isReadingOlder { ProgressView() }
            }
            .frame(maxWidth: .infinity)
        }
        .disabled(center.isReadingOlder)
    }

    /// At most half of the list: in a short window with large text the rest is scrolled to.
    private var failures: some View {
        ScrollView {
            VStack(spacing: 4) {
                if center.failed, center.rows != nil {
                    failure("Could not load notifications.", isBusy: center.isReading) { center.refresh() }
                }
                if center.readFailed {
                    failure("Could not mark notifications as read.", isBusy: false) { center.retryRead() }
                }
            }
            .font(.callout)
            .padding(.horizontal)
            .frame(maxWidth: .infinity)
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { failuresHeight = $0 }
        }
        .scrollBounceBehavior(.basedOnSize)
        .frame(height: min(failuresHeight, height / 2))
        .background(.bar)
    }

    private func failure(_ text: LocalizedStringKey, isBusy: Bool, retry: @escaping () -> Void) -> some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) { failureParts(text, isBusy, retry) }
            VStack(spacing: 4) { failureParts(text, isBusy, retry) }
        }
    }

    @ViewBuilder private func failureParts(_ text: LocalizedStringKey, _ isBusy: Bool, _ retry: @escaping () -> Void) -> some View {
        Text(text)
        Button("Try again", action: retry).frame(minHeight: 44).disabled(isBusy)
    }
}

private struct NotificationRowView: View {
    let row: NotificationRow
    let isOpening: Bool
    let open: () -> Void

    /// A row that leads nowhere is marked by its tap. Read, it stays what it is for the finger and for VoiceOver's place in the
    /// list, and does nothing.
    private var isButton: Bool { row.target != nil || row.isUnread }

    var body: some View {
        Button(action: open) { label.contentShape(.rect) }
            .buttonStyle(.plain)
            .hoverEffect(.highlight, isEnabled: isButton)
            .allowsHitTesting(isButton)
            .accessibilityElement(children: .combine)
            .accessibilityRemoveTraits(isButton ? [] : .isButton)
            .accessibilityHint(isButton ? Text(hint) : Text(verbatim: ""))
    }

    private var label: some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            // Its room stays when the row is read.
            Image(systemName: "circle.fill")
                .font(.system(size: 8))
                .foregroundStyle(.tint)
                .opacity(row.isUnread ? 1 : 0)
                .accessibilityLabel("Unread")
                .accessibilityHidden(!row.isUnread)
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: NotificationTexts.text(row.text))
                    .fontWeight(row.isUnread ? .semibold : .regular)
                    .foregroundStyle(row.text.isHidden ? .secondary : .primary)
                    .multilineTextAlignment(.leading)
                Text(row.createdAt, format: .dateTime.day().month().year().hour().minute())
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            ProgressView().opacity(isOpening ? 1 : 0).accessibilityHidden(!isOpening)
        }
    }

    private var hint: LocalizedStringResource {
        switch row.target {
        case nil: "Marks it as read"
        case .task?: "Opens the task"
        case .message(_, _, _, thread: true, _)?: "Opens the thread"
        default: "Opens the message in the channel"
        }
    }
}

/// The words of the web's notification centre.
private enum NotificationTexts {
    static func text(_ text: NotificationText) -> String {
        let someone = String(localized: "Someone", comment: "Instead of the name of a person, in a notification")
        switch text {
        case .mention(let author, let channel): return String(localized: "\(author ?? someone) mentioned you in #\(channel)")
        case .directMention(let author): return String(localized: "\(author ?? someone) mentioned you in a direct message")
        case .deletedMention(let author):
            return String(localized: "\(author ?? someone) mentioned you in a message that was deleted")
        case .hiddenMention: return String(localized: "\(someone) mentioned you in a channel you can no longer see")
        case .replies(let count, let channel): return String(localized: "\(count) new replies in a thread in #\(channel)")
        case .directReplies(let count): return String(localized: "\(count) new replies in a thread in direct messages")
        case .hiddenReplies: return String(localized: "New replies in a thread in a channel you can no longer see")
        case .taskAssigned(let author, let key, let title):
            return String(localized: "\(author ?? someone) assigned you \(key): \(title)")
        case .taskBlocked(let author, let key, let title):
            return String(localized: "\(author ?? someone) blocked \(key): \(title)")
        case .taskDue(let key, let title, let dueAt):
            return String(localized: "\(key) is due \(dueAt.formatted(date: .abbreviated, time: .shortened)): \(title)")
        case .hiddenTask: return String(localized: "A task you can no longer see")
        case .review(let author?, let pullRequest, let title):
            return String(localized: "\(author) asked for your review of \(pullRequest): \(title)")
        case .review(nil, let pullRequest, let title):
            return String(localized: "You were asked for a review of \(pullRequest): \(title)")
        case .hiddenReview: return String(localized: "A pull request you can no longer see")
        case .standup(let project, let day):
            // A calendar day, not a moment.
            var format = Date.FormatStyle(date: .abbreviated, time: .omitted)
            format.timeZone = .gmt
            return String(localized: "Time to fill in the standup: \(project), \(day.formatted(format))")
        case .hiddenStandup: return String(localized: "A standup of a project you can no longer see")
        case .other: return String(localized: "New notification")
        }
    }

    static func reason(_ failure: NotificationOpening.Failure) -> LocalizedStringResource {
        switch failure.reason {
        case .gone: if case .task = failure.row.target { "This task is not available." } else { "This message is not available." }
        case .deleted: "Message deleted"
        case .workspaceGone: "The workspace was deleted, or you no longer have access to it."
        case .offline: "No connection. Check the network and try again."
        case .rateLimited: "You are going too fast. Try again in a few seconds."
        case .failed: "Something went wrong. Try again."
        }
    }

    static func warning(_ losing: Set<UnsentItem>) -> String {
        var (file, edit) = (false, false)
        for item in losing {
            switch item {
            case .file: file = true
            case .edit: edit = true
            }
        }
        return [
            file ? String(localized: "Your attached files that are not sent will be lost.") : nil,
            edit ? String(localized: "Your unsaved edit of a message will be lost.") : nil,
            String(localized: "To keep it, choose \u{201C}Not now\u{201D} and send or save it first."),
        ].compactMap { $0 }.joined(separator: " ")
    }
}
