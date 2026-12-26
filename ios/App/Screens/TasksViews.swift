import AppCore
import SwiftUI

/// The Tasks section (UL-634): a project picked in the title and its tasks. A row opens the card:
/// pushed on iPhone, in the detail column on iPad.
struct TasksRootView: View {
    let workspaces: WorkspaceStore
    let directory: ChannelDirectory
    let navigation: AppNavigation
    /// Onto the iPhone stack; otherwise a row is a selection of the list.
    let pushes: Bool
    let onNewTask: (String) -> Void

    var body: some View {
        Group {
            if let slug = workspaces.currentSlug, let store = directory.tasks, store.workspaceSlug == slug,
                directory.loadedSlug == slug
            {
                if let key = navigation.taskProject(in: slug, of: directory.projects.map(\.key)) {
                    TaskListView(store: store, navigation: navigation, projectKey: key, pushes: pushes)
                        // Its own scroll position and states for each project of each workspace.
                        .id("\(slug)/\(key)")
                        .navigationTitle(directory.projects.first { $0.key == key }?.name ?? key)
                        .toolbarTitleMenu {
                            Picker("Project", selection: picked(slug, key)) {
                                ForEach(directory.projects) { project in
                                    Text(verbatim: project.name).tag(project.key)
                                }
                            }
                        }
                        .toolbar {
                            ToolbarItem(placement: .topBarTrailing) {
                                Button {
                                    onNewTask(key)
                                } label: {
                                    Label("New task", systemImage: "plus")
                                }
                                .disabled(store.lists[key]?.items == nil)
                            }
                        }
                } else {
                    ScrollView {
                        ContentUnavailableView("No projects yet", systemImage: AppSection.tasks.systemImage)
                            .containerRelativeFrame([.horizontal, .vertical])
                    }
                    .refreshable { await reload() }
                    .navigationTitle(AppSection.tasks.title)
                }
            } else {
                Group {
                    if workspaces.current == nil, workspaces.loaded {
                        Text("You are not in any workspace yet.").foregroundStyle(.secondary)
                    } else if let failure = directory.loadFailure ?? workspaces.loadFailure {
                        VStack(spacing: 12) {
                            WorkspaceFailureText(failure: failure)
                            Button("Try again") { Task { await reload() } }
                        }
                    } else {
                        ProgressView()
                    }
                }
                .padding()
                .navigationTitle(AppSection.tasks.title)
            }
        }
        .navigationBarTitleDisplayMode(.inline)
        // A task opened from elsewhere brings its project along, so "back" shows its list.
        .onChange(of: navigation.tasksPath.last?.projectKey, initial: true) { _, project in
            if let project, let slug = workspaces.currentSlug { navigation.taskProjects[slug] = project }
        }
    }

    private func picked(_ slug: String, _ key: String) -> Binding<String> {
        Binding(
            get: { key },
            set: { picked in
                guard picked != key else { return }
                navigation.taskProjects[slug] = picked
                navigation.tasksPath = []
            })
    }

    private func reload() async {
        await workspaces.load()
        if let slug = workspaces.currentSlug { await directory.load(workspace: slug) }
    }
}

private struct TaskListView: View {
    let store: TaskStore
    let navigation: AppNavigation
    let projectKey: String
    let pushes: Bool

    private var list: TaskStore.ProjectList? { store.lists[projectKey] }

    var body: some View {
        Group {
            if let items = list?.items {
                List(selection: pushes ? .constant(nil) : selection) {
                    // Above the rows: they are the last loaded ones, and the list can be long.
                    if list?.failure != nil {
                        Section {
                            VStack(alignment: .leading, spacing: 8) {
                                Text("Couldn\u{2019}t refresh the tasks").font(.headline)
                                Text("Showing the last loaded list. Check your connection and try again.")
                                    .font(.callout)
                                    .foregroundStyle(.secondary)
                                Button("Try again") { store.readList(projectKey) }
                                    .buttonStyle(.bordered)
                            }
                        }
                    }
                    ForEach(items) { task in
                        NavigationLink(value: TaskRoute(projectKey: projectKey, taskKey: task.key)) {
                            TaskRow(task: task)
                        }
                        .hoverEffect(.highlight)
                    }
                }
                .overlay {
                    if items.isEmpty, list?.failure == nil {
                        Text("No tasks yet").foregroundStyle(.secondary)
                    }
                }
                .refreshable { await store.readList(projectKey).value }
            } else if let failure = list?.failure {
                TaskFailureView(failure: failure, whole: .list) { store.readList(projectKey) }
            } else {
                ProgressView().accessibilityLabel("Loading tasks")
            }
        }
        .task { store.readList(projectKey) }
        .onChange(of: list?.failure) { _, failure in
            if failure != nil, list?.items != nil {
                AccessibilityNotification.Announcement(String(localized: "Couldn\u{2019}t refresh the tasks")).post()
            }
        }
    }

    private var selection: Binding<TaskRoute?> {
        Binding(
            get: { navigation.tasksPath.last },
            set: { navigation.tasksPath = $0.map { [$0] } ?? [] })
    }
}

private struct TaskRow: View {
    let task: TaskItem

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(verbatim: task.key).font(.caption.monospaced()).foregroundStyle(.secondary)
            Text(verbatim: task.title).lineLimit(2)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { facts }
                VStack(alignment: .leading, spacing: 4) { facts }
            }
            .font(.caption)
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder private var facts: some View {
        TaskStatusChip(task: task)
        if let assignee = task.assigneeName {
            Text(verbatim: assignee).foregroundStyle(.secondary)
        } else {
            Text("Unassigned").foregroundStyle(.secondary)
        }
        if task.dueAt != nil { TaskDue(task: task) }
    }
}

private struct TaskChip: View {
    let text: Text
    let color: Color

    var body: some View {
        text
            .font(.caption.weight(.semibold))
            .padding(.horizontal, 8)
            .padding(.vertical, 2)
            .background(color.opacity(0.18), in: .capsule)
    }
}

/// The column's name in the colour of its category; an unknown category is neutral.
private struct TaskStatusChip: View {
    let task: TaskItem

    var body: some View {
        TaskChip(text: name, color: color)
    }

    private var name: Text {
        guard task.hasBaseName else { return Text(verbatim: task.columnName) }
        return switch task.statusKind {
        case .todo: Text("task.status.todo")
        case .inProgress: Text("In progress")
        case .review: Text("Review")
        case .done: Text("Done")
        case .unknown: Text(verbatim: task.columnName)
        }
    }

    private var color: Color {
        switch task.statusKind {
        case .todo, .unknown: .gray
        case .inProgress: .blue
        case .review: .orange
        case .done: .green
        }
    }
}

private struct TaskPriorityChip: View {
    let task: TaskItem

    var body: some View {
        TaskChip(text: name, color: color)
    }

    private var name: Text {
        switch task.priorityKind {
        case .low: Text("Low")
        case .medium: Text("Medium")
        case .high: Text("High")
        case .urgent: Text("Urgent")
        case .unknown: Text(verbatim: task.priority)
        }
    }

    private var color: Color {
        switch task.priorityKind {
        case .low, .medium, .unknown: .gray
        case .high: .orange
        case .urgent: .red
        }
    }
}

/// A deadline in the device's time zone, marked once it has passed.
private struct TaskDue: View {
    let task: TaskItem

    var body: some View {
        if let dueAt = task.dueAt {
            TimelineView(.everyMinute) { context in
                let overdue = task.isOverdue(now: context.date)
                HStack(spacing: 4) {
                    Text(verbatim: dueAt.formatted(date: .abbreviated, time: .shortened))
                    if overdue { Text("Overdue").fontWeight(.semibold) }
                }
                .foregroundStyle(overdue ? AnyShapeStyle(.red) : AnyShapeStyle(.secondary))
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(
                    overdue
                        ? Text("Due \(dueAt.formatted(date: .long, time: .shortened)), overdue")
                        : Text("Due \(dueAt.formatted(date: .long, time: .shortened))"))
            }
        }
    }
}

/// Why there is nothing to show of a list or a card, in the web's words.
private struct TaskFailureView: View {
    enum Screen { case list, card }

    let failure: TaskFailure
    let whole: Screen
    var back: (() -> Void)?
    let retry: () -> Void

    var body: some View {
        ContentUnavailableView {
            Text(title)
        } description: {
            Text(hint)
        } actions: {
            Button("Try again", action: retry)
            if let back {
                Button("Back to tasks", action: back)
            }
        }
        .onAppear {
            AccessibilityNotification.Announcement(String(localized: title)).post()
        }
    }

    private var title: LocalizedStringResource {
        switch failure {
        case .forbidden: "You can\u{2019}t see the tasks of this project"
        case .projectGone: "Project not found"
        case .taskGone: "Task not found"
        case .offline, .unavailable: whole == .list ? "Couldn\u{2019}t load tasks" : "Couldn\u{2019}t load the task"
        }
    }

    private var hint: LocalizedStringResource {
        switch failure {
        case .forbidden: "Only project members can open its tasks. Ask a project admin to add you."
        case .projectGone: "The project was deleted or you no longer have access to it."
        case .taskGone: "The task was deleted or the key is wrong."
        case .offline: "No connection. Check the network and try again."
        case .unavailable: "The server cannot do this right now. Try again later."
        }
    }
}

/// A task, read only (UL-634). The card is a list of sections, so later ones (blocked, checklist,
/// files, linked messages, pull requests, history) slot in.
struct TaskCardView: View {
    let directory: ChannelDirectory
    let route: TaskRoute
    let navigation: AppNavigation
    @State private var viewID = UUID()

    var body: some View {
        Group {
            if let store = directory.tasks {
                content(store)
                    .onAppear { store.show(route, in: viewID, window: navigation.windowID) }
                    .onDisappear { store.show(nil, in: viewID, window: navigation.windowID) }
                    .task { store.readCard(route) }
            } else {
                ProgressView()
            }
        }
        .navigationTitle(route.taskKey)
        .navigationBarTitleDisplayMode(.inline)
    }

    @ViewBuilder private func content(_ store: TaskStore) -> some View {
        let failure = store.cards[route.taskKey]?.failure
        if let task = store.item(route) {
            List {
                if failure != nil {
                    Section {
                        VStack(alignment: .leading, spacing: 8) {
                            Text("Couldn\u{2019}t load the task")
                            Button("Try again") { store.readCard(route) }
                                .buttonStyle(.bordered)
                        }
                    }
                }
                Section {
                    Text(verbatim: task.title).font(.title3.bold()).textSelection(.enabled)
                        .accessibilityAddTraits(.isHeader)
                    LabeledContent("Key") { Text(verbatim: task.key).monospaced().textSelection(.enabled) }
                }
                fields(task)
                Section("Description") {
                    if task.description.isEmpty {
                        Text("No description").foregroundStyle(.secondary)
                    } else {
                        // Plain text, as on the web.
                        Text(verbatim: task.description).textSelection(.enabled)
                    }
                }
                if let source = store.source(route) {
                    sourceMessage(source)
                }
            }
            .refreshable { await store.readCard(route).value }
        } else if let failure {
            TaskFailureView(failure: failure, whole: .card, back: { navigation.tasksPath = [] }) {
                store.readCard(route)
            }
        } else {
            ProgressView().accessibilityLabel("Loading the task")
        }
    }

    private func fields(_ task: TaskItem) -> some View {
        Section {
            LabeledContent("Status") { TaskStatusChip(task: task) }
            LabeledContent("Assignee") {
                if let assignee = task.assigneeName {
                    Text(verbatim: assignee)
                } else {
                    Text("Unassigned")
                }
            }
            LabeledContent("Priority") { TaskPriorityChip(task: task) }
            LabeledContent("Due") {
                if task.dueAt == nil {
                    Text("No due date")
                } else {
                    TaskDue(task: task)
                }
            }
            LabeledContent("Author") { Text(verbatim: task.authorName) }
            LabeledContent("Created") {
                Text(verbatim: task.createdAt.formatted(date: .abbreviated, time: .shortened))
            }
        }
    }

    private func sourceMessage(_ source: TaskSource) -> some View {
        Section("Source message") {
            if !source.readable {
                Text("You can\u{2019}t read the channel of this message.").foregroundStyle(.secondary)
            } else {
                if source.deleted {
                    Text("The message was deleted.").foregroundStyle(.secondary)
                } else {
                    VStack(alignment: .leading, spacing: 4) {
                        if let author = source.authorName {
                            Text(verbatim: author).font(.callout.bold())
                        }
                        if let preview = source.preview {
                            Text(verbatim: preview)
                        }
                    }
                    .accessibilityElement(children: .combine)
                }
                Button("Open in channel") {
                    if let seq = directory.loadedSeq(of: source.messageID, in: source.channelID) {
                        navigation.open(channel: source.channelID, message: source.messageID, seq: seq)
                    } else {
                        navigation.open(channel: source.channelID)
                    }
                }
            }
        }
    }
}

/// "New task": a title and a description, which is all the route takes.
struct NewTaskSheet: View {
    @Bindable var model: NewTask
    let navigation: AppNavigation
    @Environment(\.dismiss) private var dismiss
    @FocusState private var titleFocused: Bool

    var body: some View {
        NavigationStack {
            Form {
                if let failure = model.failure {
                    Section {
                        Text(text(failure)).foregroundStyle(.red)
                    }
                }
                Section {
                    TextField("What needs to be done", text: $model.title)
                        .focused($titleFocused)
                        .accessibilityLabel("Title")
                } header: {
                    Text("Title")
                } footer: {
                    counter(model.title, NewTask.titleMax)
                }
                Section {
                    TextField("Details, links or acceptance criteria", text: $model.details, axis: .vertical)
                        .lineLimit(4...12)
                        .accessibilityLabel("Description")
                } header: {
                    Text("Description")
                } footer: {
                    counter(model.details, NewTask.descriptionMax)
                }
                Section {
                    Button {
                        // Not the view's task: a request that is out ends also when the sheet closes.
                        Task {
                            if await model.submit(opening: navigation) { dismiss() }
                        }
                    } label: {
                        Group {
                            if model.submitting {
                                ProgressView()
                            } else {
                                Text("Create task")
                            }
                        }
                        .frame(maxWidth: .infinity)
                    }
                    .disabled(model.submitting)
                    .accessibilityLabel("Create task")
                }
            }
            .navigationTitle("New task")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                        .disabled(model.submitting)
                }
            }
        }
        // While the POST is out, its answer is the only word on whether the task exists.
        .interactiveDismissDisabled(model.submitting)
        .onAppear { titleFocused = true }
        .onDisappear { model.close() }
        .onChange(of: model.failure) { _, failure in
            if let failure { AccessibilityNotification.Announcement(String(localized: text(failure))).post() }
        }
    }

    /// Shown near the limit and over it.
    @ViewBuilder private func counter(_ value: String, _ max: Int) -> some View {
        let count = value.trimmingCharacters(in: .whitespacesAndNewlines).utf16.count
        if count * 5 >= max * 4 {
            Text(verbatim: "\(count)/\(max)")
                .foregroundStyle(count > max ? AnyShapeStyle(.red) : AnyShapeStyle(.secondary))
                .accessibilityLabel(Text("\(count) of \(max) characters"))
        }
    }

    private func text(_ failure: NewTask.Failure) -> LocalizedStringResource {
        switch failure {
        case .titleRequired: "Enter a task title"
        case .titleTooLong: "Title must be \(NewTask.titleMax) characters or fewer"
        case .descriptionTooLong: "Description must be \(NewTask.descriptionMax) characters or fewer"
        case .forbidden: "You cannot create or edit tasks in this project."
        case .projectGone: "Project not found"
        case .refused: "Couldn\u{2019}t create the task"
        case .offline: "No connection. Check the network and try again."
        case .mayHaveBeenCreated: "The task may have been created. Check the list."
        }
    }
}
