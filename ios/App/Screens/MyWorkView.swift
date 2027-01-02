import AppCore
import SwiftUI

/// The workspace was refused: nothing of it shows, in "My work" and in "Projects".
struct WorkspaceRefusedView: View {
    let retry: () -> Void

    var body: some View {
        ContentUnavailableView {
            Text("Workspace not found")
        } description: {
            Text("The workspace was deleted, or you no longer have access to it.")
        } actions: {
            Button("Try again", action: retry)
        }
        .onAppear {
            AccessibilityNotification.Announcement(String(localized: "Workspace not found")).post()
        }
    }
}

/// "My work" (UL-660): the reader's open tasks by project, then the messages that mention them.
struct MyWorkView: View {
    let store: MyWorkStore
    let directory: ChannelDirectory
    let navigation: AppNavigation
    /// Onto the iPhone stack; otherwise the open task's row is marked.
    let pushes: Bool
    let userID: String?
    /// The workspace and its lists, for "Try again" of a workspace that was refused.
    let reloadWorkspace: () async -> Void

    var body: some View {
        Group {
            if store.isRefused || directory.isRefused {
                WorkspaceRefusedView(retry: reload)
            } else {
                List {
                    tasksSections
                    mentionsSection
                }
                .refreshable { await store.refresh().value }
            }
        }
        .task { store.refresh() }
        .onChange(of: store.tasksFailure) { _, failure in
            if failure != nil, store.tasks != nil { announce(String(localized: "Couldn\u{2019}t refresh your tasks")) }
        }
        .announcing(
            whyGone: !directory.isRefused && store.tasks == nil && store.tasksFailure != nil
                ? String(localized: "Couldn\u{2019}t load your tasks.") : nil)
        .announcing(
            whyGone: !directory.isRefused && store.mentions == nil && store.mentionsFailure != nil
                ? String(localized: "Couldn\u{2019}t load your mentions.") : nil)
        .onChange(of: store.mentionsFailure) { _, failure in
            if failure != nil, store.mentions != nil {
                announce(String(localized: "Couldn\u{2019}t refresh your mentions"))
            }
        }
        .onChange(of: store.moreFailed) { _, failed in
            if failed { announce(String(localized: "Couldn\u{2019}t load older mentions")) }
        }
    }

    private func reload() {
        Task {
            await reloadWorkspace()
            store.refresh()
        }
    }

    private func announce(_ text: String) { AccessibilityNotification.Announcement(text).post() }

    // MARK: tasks

    @ViewBuilder private var tasksSections: some View {
        if let groups = store.groups {
            Section {
                if groups.isEmpty, store.tasksAreCut {
                    if store.tasksFailure == nil { loading("Loading your tasks") }
                } else if groups.isEmpty {
                    Text("No open tasks assigned to you in this workspace yet.").foregroundStyle(.secondary)
                }
            } header: {
                header("Tasks", failure: "Couldn\u{2019}t refresh your tasks", isFailed: store.tasksFailure != nil) {
                    store.readTasks()
                }
            }
            ForEach(groups) { group in
                Section {
                    ForEach(group.tasks) { task in row(task) }
                } header: {
                    Text(verbatim: group.projectName).textCase(nil).accessibilityAddTraits(.isHeader)
                }
            }
        } else {
            Section {
                if store.tasksFailure != nil {
                    failureRow("Couldn\u{2019}t load your tasks.") { store.readTasks() }
                } else {
                    loading("Loading your tasks")
                }
            } header: {
                header("Tasks")
            }
        }
    }

    private func row(_ task: MyTask) -> some View {
        let isOpen = !pushes && navigation.tasksPath.last == task.route
        return Button {
            store.open(task, in: navigation)
        } label: {
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: task.key).font(.caption.monospaced()).foregroundStyle(.secondary)
                Text(verbatim: task.title).lineLimit(2).multilineTextAlignment(.leading)
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 8) { facts(task) }
                    VStack(alignment: .leading, spacing: 4) { facts(task) }
                }
                .font(.caption)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(isOpen ? .isSelected : [])
        .listRowBackground(isOpen ? Color.accentColor.opacity(0.15) : nil)
        .hoverEffect(.highlight)
    }

    @ViewBuilder private func facts(_ task: MyTask) -> some View {
        TaskStatusChip(label: task.column.label, kind: task.column.statusKind)
        TaskPriorityChip(priority: task.priority)
        if task.dueAt != nil { TaskDue(dueAt: task.dueAt, isOverdue: task.isOverdue) }
        if directory.tasks?.hasUnsaved(task.key) == true {
            Label("Not saved", systemImage: "exclamationmark.triangle").foregroundStyle(.orange)
        }
    }

    // MARK: mentions

    private var mentionsSection: some View {
        Section {
            if let mentions = store.shownMentions {
                switch store.mentionsNote {
                case .nobody:
                    Text("Nobody has mentioned you in this workspace yet.").foregroundStyle(.secondary)
                case .allHidden:
                    Text("The messages that mention you are in channels that are not available to you.")
                        .foregroundStyle(.secondary)
                case .reading: loading("Loading your mentions")
                case nil: EmptyView()
                }
                ForEach(mentions) { mention in row(mention) }
                if store.moreFailed {
                    Text("Couldn\u{2019}t load older mentions").font(.callout).foregroundStyle(.red)
                }
                if store.hasMore {
                    Button {
                        store.showOlder()
                    } label: {
                        HStack(spacing: 8) {
                            Text("Show older mentions")
                            if store.loadingMore { ProgressView() }
                        }
                        .frame(maxWidth: .infinity)
                    }
                    .disabled(store.loadingMore)
                }
            } else if store.mentionsFailure != nil {
                failureRow("Couldn\u{2019}t load your mentions.") { store.readMentions() }
            } else {
                loading("Loading your mentions")
            }
        } header: {
            header(
                "Mentions", failure: "Couldn\u{2019}t refresh your mentions",
                isFailed: store.mentions != nil && store.mentionsFailure != nil
            ) { store.readMentions() }
        }
    }

    private func row(_ mention: MyMention) -> some View {
        let channel = MessageChannelLabel.title(
            kind: mention.channelKind, id: mention.channelID, name: mention.channelName, directory: directory)
        let date = mention.createdAt.formatted(.dateTime.day().month().year().hour().minute())
        return Button {
            store.open(mention, in: navigation, userID: userID)
        } label: {
            VStack(alignment: .leading, spacing: 3) {
                Label {
                    Text(verbatim: channel)
                } icon: {
                    Image(systemName: MessageChannelLabel.systemImage(mention.channelKind))
                }
                .font(.caption)
                .foregroundStyle(.secondary)
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .firstTextBaseline, spacing: 8) { who(mention, date: date) }
                    VStack(alignment: .leading, spacing: 2) { who(mention, date: date) }
                }
                Text(verbatim: mention.shownExcerpt)
                    .font(.callout)
                    .lineLimit(3)
                    .multilineTextAlignment(.leading)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .hoverEffect(.highlight)
        .accessibilityElement(children: .combine)
        .accessibilityHint("Opens the message in the channel")
    }

    @ViewBuilder private func who(_ mention: MyMention, date: String) -> some View {
        Text(verbatim: mention.authorName).font(.subheadline.bold())
        Text(verbatim: date).font(.caption).foregroundStyle(.secondary)
        if mention.isHere { Text("Mentioned everyone in the channel").font(.caption).foregroundStyle(.secondary) }
        if mention.isInThread { Text("In a thread").font(.caption).foregroundStyle(.secondary) }
    }

    // MARK: shared

    private func header(_ title: LocalizedStringKey) -> some View {
        Text(title).font(.headline).textCase(nil).accessibilityAddTraits(.isHeader)
    }

    /// A refresh that failed is said in the place of the title. Both are always laid out and neither wraps, so nothing below
    /// moves under a finger when one takes the place of the other, and the title stands over no gap. Where the text has no
    /// room for one line its sign stands for it, and VoiceOver reads the text.
    private func header(
        _ title: LocalizedStringKey, failure: LocalizedStringKey, isFailed: Bool, retry: @escaping () -> Void
    ) -> some View {
        ZStack(alignment: .leading) {
            header(title).lineLimit(1).minimumScaleFactor(0.6).opacity(isFailed ? 0 : 1).accessibilityHidden(isFailed)
            HStack(spacing: 12) {
                ViewThatFits(in: .horizontal) {
                    Text(failure).lineLimit(1)
                    Image(systemName: "exclamationmark.triangle").accessibilityLabel(Text(failure))
                }
                .accessibilityAddTraits(.isHeader)
                Spacer(minLength: 0)
                Button(action: retry) {
                    Text("Try again").lineLimit(1).frame(minWidth: 44, minHeight: 44).contentShape(.rect)
                }
                .buttonStyle(.borderless)
                .fixedSize()
            }
            .font(.callout)
            .textCase(nil)
            .opacity(isFailed ? 1 : 0)
            .disabled(!isFailed)
            .accessibilityHidden(!isFailed)
        }
    }

    private func loading(_ label: LocalizedStringKey) -> some View {
        ProgressView().frame(maxWidth: .infinity).accessibilityLabel(Text(label))
    }

    private func failureRow(_ title: LocalizedStringKey, retry: @escaping () -> Void) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title).font(.callout)
            Button("Try again", action: retry).buttonStyle(.bordered)
        }
    }
}
