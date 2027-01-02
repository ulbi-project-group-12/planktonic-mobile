import AppCore
import SwiftUI

/// The Tasks section: "My work" (UL-660), or a project picked in the title and its tasks (UL-634). A row
/// opens the card: pushed on iPhone, in the detail column on iPad.
struct TasksRootView: View {
    let workspaces: WorkspaceStore
    let directory: ChannelDirectory
    let navigation: AppNavigation
    /// Onto the iPhone stack; otherwise a row is a selection of the list.
    let pushes: Bool
    let onNewTask: (String) -> Void
    var userID: String?

    var body: some View {
        @Bindable var navigation = navigation
        Group {
            if navigation.tasksSegment == .myWork, let slug = workspaces.currentSlug, let store = directory.tasks,
                store.workspaceSlug == slug
            {
                MyWorkView(
                    store: store.myWork, directory: directory, navigation: navigation, pushes: pushes,
                    userID: userID, reloadWorkspace: reload
                )
                .id(slug)
                .navigationTitle("My work")
            } else if navigation.tasksSegment == .projects, let slug = workspaces.currentSlug,
                let store = directory.tasks, store.workspaceSlug == slug, directory.loadedSlug == slug
            {
                let key = navigation.taskProject(in: slug, of: directory.projectKeys)
                if store.isRefused || directory.isRefused {
                    // Without the names of the projects. The one that would be here is read, or nothing might tell that
                    // the reader is back.
                    WorkspaceRefusedView {
                        Task {
                            await reload()
                            store.reopen(key)
                        }
                    }
                    .task { store.reopen(key) }
                    .navigationTitle(AppSection.tasks.title)
                } else if let key {
                    TaskListView(store: store, navigation: navigation, projectKey: key, pushes: pushes)
                        // Its own scroll position and states for each project of each workspace.
                        .id("\(slug)/\(key)")
                        .navigationTitle(directory.projects.first { $0.key == key }?.name ?? key)
                        .toolbarTitleMenu {
                            Picker("Project", selection: picked(slug, key)) {
                                ForEach(directory.listsAreHidden ? [] : directory.projects) { project in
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
                } else if directory.listsAreHidden {
                    HiddenLists(directory: directory)
                        .padding()
                        .navigationTitle(AppSection.tasks.title)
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
        .safeAreaInset(edge: .top, spacing: 0) {
            Picker("Tasks view", selection: $navigation.tasksSegment) {
                Text("My work").tag(TasksSegment.myWork)
                Text("Projects").tag(TasksSegment.projects)
            }
            .pickerStyle(.segmented)
            .padding(.horizontal)
            .padding(.vertical, 8)
            .background(.bar)
        }
        // Here, where it is mounted before the lists go.
        .announcing(hiddenListsOf: directory, isShown: showsHiddenLists)
        // A task opened from elsewhere brings its project along, so "back" shows its list.
        .onChange(of: navigation.tasksPath.last?.projectKey, initial: true) { _, project in
            if let project, let slug = workspaces.currentSlug { navigation.taskProjects[slug] = project }
        }
    }

    /// `HiddenLists` is on screen, and no sheet over it.
    private var showsHiddenLists: Bool {
        guard navigation.section == .tasks, navigation.tasksSegment == .projects, !navigation.feedIsCovered,
            directory.listsAreHidden, let slug = workspaces.currentSlug
        else { return false }
        return navigation.taskProject(in: slug, of: directory.projectKeys) == nil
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
            if let items = store.rows(projectKey) {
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
                            TaskRow(task: task, isUnsaved: store.hasUnsaved(task.key))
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

    /// Rows that are gone are not a wish to close the card that is open beside them.
    private var selection: Binding<TaskRoute?> {
        Binding(
            get: { navigation.tasksPath.last },
            set: { if $0 != nil || store.rows(projectKey) != nil { navigation.tasksPath = $0.map { [$0] } ?? [] } })
    }
}

private struct TaskRow: View {
    let task: TaskItem
    /// The card holds a change that is not on the server.
    let isUnsaved: Bool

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
        if let assignee = task.assignee {
            Text(verbatim: assignee.name).foregroundStyle(.secondary)
        } else {
            Text("Unassigned").foregroundStyle(.secondary)
        }
        if task.dueAt != nil { TaskDue(task: task) }
        if isUnsaved { Label("Not saved", systemImage: "exclamationmark.triangle").foregroundStyle(.orange) }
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
struct TaskStatusChip: View {
    let label: String
    let kind: TaskStatusKind

    var body: some View {
        TaskChip(text: Text(verbatim: label), color: color)
    }

    private var color: Color {
        switch kind {
        case .todo, .unknown: .gray
        case .inProgress: .blue
        case .review: .orange
        case .done: .green
        }
    }
}

extension TaskStatusChip {
    init(task: TaskItem) { self.init(label: task.column.label, kind: task.statusKind) }
}

struct TaskPriorityChip: View {
    let priority: String

    var body: some View {
        TaskChip(text: Text(verbatim: TaskPriorityKind.label(priority)), color: color)
    }

    private var color: Color {
        switch TaskPriorityKind(priority) {
        case .low, .medium, .unknown: .gray
        case .high: .orange
        case .urgent: .red
        }
    }
}

/// A deadline in the device's time zone, marked once it has passed.
struct TaskDue: View {
    let dueAt: Date?
    let isOverdue: (Date) -> Bool

    var body: some View {
        if let dueAt {
            TimelineView(.everyMinute) { context in
                let overdue = isOverdue(context.date)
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

extension TaskDue {
    init(task: TaskItem) { self.init(dueAt: task.dueAt, isOverdue: task.isOverdue) }
}

/// Why there is nothing to show of a list or a card, in the web's words.
private struct TaskFailureView: View {
    enum Screen { case list, card }

    let failure: TaskFailure
    let whole: Screen
    /// The person typed something for this task that was not saved.
    var keepsText = false
    var back: (() -> Void)?
    let retry: () -> Void

    var body: some View {
        ContentUnavailableView {
            Text(title)
        } description: {
            Text(hint)
            if keepsText {
                Text("Your unsaved text is kept until you sign out or close the app. It is back when the task opens again.")
            }
        } actions: {
            Button("Try again", action: retry)
            if let back {
                Button("Back to tasks", action: back)
            }
        }
        // It takes the place of what the reader was on, and its reason can change under them.
        .onChange(of: failure, initial: true) {
            AccessibilityNotification.Announcement(String(localized: title)).post()
        }
    }

    private var title: LocalizedStringResource {
        switch failure {
        case .forbidden: "You can\u{2019}t see the tasks of this project"
        case .projectGone: "Project not found"
        case .taskGone: "Task not found"
        case .workspaceGone: "Workspace not found"
        case .offline, .unavailable: whole == .list ? "Couldn\u{2019}t load tasks" : "Couldn\u{2019}t load the task"
        }
    }

    private var hint: LocalizedStringResource {
        switch failure {
        case .forbidden: "Only project members can open its tasks. Ask a project admin to add you."
        case .projectGone: "The project was deleted or you no longer have access to it."
        case .taskGone: "The task was deleted or the key is wrong."
        case .workspaceGone: "The workspace was deleted, or you no longer have access to it."
        case .offline: "No connection. Check the network and try again."
        case .unavailable: "The server cannot do this right now. Try again later."
        }
    }
}

/// A task and its fields to edit (UL-634, UL-636). The card is a list of sections, so later ones (blocked,
/// checklist, files, linked messages, pull requests, history) slot in.
struct TaskCardView: View {
    let directory: ChannelDirectory
    let route: TaskRoute
    let navigation: AppNavigation
    @State private var viewID = UUID()
    /// The task the due date is picked for, as it was when the sheet opened.
    @State private var dueTask: TaskItem?

    var body: some View {
        Group {
            if let store = directory.tasks {
                content(store)
                    .onAppear { store.show(route, in: viewID, window: navigation.windowID) }
                    .onDisappear { store.show(nil, in: viewID, window: navigation.windowID) }
                    .task { store.open(route) }
            } else {
                ProgressView()
            }
        }
        .navigationTitle(route.taskKey)
        .navigationBarTitleDisplayMode(.inline)
        // A refusal takes the sheet along; it does not come back by itself with the task.
        .onChange(of: directory.tasks?.item(route) == nil) { _, isGone in
            if isGone { dueTask = nil }
        }
    }

    @ViewBuilder private func content(_ store: TaskStore) -> some View {
        let failure = store.failure(route)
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
                let editor = TaskEditor(store: store, route: route, task: task)
                Section {
                    TaskTextRows(editor: editor, field: .title) {
                        Text(verbatim: task.title).font(.title3.bold()).textSelection(.enabled)
                            .accessibilityAddTraits(.isHeader)
                    }
                    LabeledContent("Key") { Text(verbatim: task.key).monospaced().textSelection(.enabled) }
                }
                fields(editor)
                Section("Description") {
                    TaskTextRows(editor: editor, field: .description) {
                        if task.description.isEmpty {
                            Text("No description").foregroundStyle(.secondary)
                        } else {
                            // Plain text, as on the web.
                            Text(verbatim: task.description).textSelection(.enabled)
                        }
                    }
                }
                if let source = store.source(route) {
                    sourceMessage(source)
                }
            }
            .refreshable { await store.readCard(route).value }
            // With the task: a refusal takes the sheet along.
            .sheet(item: $dueTask) { seen in
                TaskDueSheet(editor: TaskEditor(store: store, route: route, task: seen))
            }
        } else if let failure {
            TaskFailureView(
                failure: failure, whole: .card, keepsText: store.hasUnsavedText(route.taskKey),
                back: { navigation.tasksPath = [] }
            ) {
                store.readCard(route)
            }
        } else {
            ProgressView().accessibilityLabel("Loading the task")
        }
    }

    private func fields(_ editor: TaskEditor) -> some View {
        let (store, task, project) = (editor.store, editor.task, route.projectKey)
        return Section {
            TaskPickerRows(
                editor: editor, field: .status, title: "Status",
                options: store.columnChoices(for: task, in: project).map { ($0.id, $0.label, .status($0)) },
                selected: task.column.id, value: task.column.label, isReady: store.columns[project]?.items != nil
            ) {
                TaskStatusChip(task: task)
            }
            if let choices = store.columns[project], choices.items == nil, choices.failure != nil {
                TaskChoicesFailure(text: "Couldn\u{2019}t load the statuses of this project.") {
                    store.readColumns(project)
                }
            }
            TaskPickerRows(
                editor: editor, field: .assignee, title: "Assignee",
                // No person has an empty id.
                options: [("", String(localized: "Unassigned"), .assignee(nil))]
                    + store.peopleChoices(for: task, in: project).map { ($0.id, $0.name, .assignee($0)) },
                selected: task.assignee?.id ?? "", value: task.assignee?.name ?? String(localized: "Unassigned"),
                isReady: store.people[project]?.items != nil
            ) {
                if let assignee = task.assignee {
                    Text(verbatim: assignee.name)
                } else {
                    Text("Unassigned")
                }
            }
            if let choices = store.people[project], choices.items == nil, choices.failure != nil {
                TaskChoicesFailure(text: "Couldn\u{2019}t load the project members") { store.readPeople(project) }
            }
            TaskPickerRows(
                editor: editor, field: .priority, title: "Priority",
                options: ["LOW", "MEDIUM", "HIGH", "URGENT"].map { ($0, TaskPriorityKind.label($0), .priority($0)) },
                selected: task.priority, value: TaskPriorityKind.label(task.priority)
            ) {
                TaskPriorityChip(priority: task.priority)
            }
            due(editor)
            LabeledContent("Author") { Text(verbatim: task.authorName) }
            LabeledContent("Created") {
                Text(verbatim: task.createdAt.formatted(date: .abbreviated, time: .shortened))
            }
        }
    }

    @ViewBuilder private func due(_ editor: TaskEditor) -> some View {
        LabeledContent("Due") {
            HStack {
                TaskSavingMark(editor: editor, field: .due)
                Button {
                    dueTask = editor.task
                } label: {
                    HStack(spacing: 4) {
                        if editor.task.dueAt == nil {
                            Text("No due date")
                        } else {
                            TaskDue(task: editor.task)
                        }
                        Image(systemName: "calendar").font(.caption).foregroundStyle(.secondary)
                    }
                    .frame(minHeight: 44)
                }
                .buttonStyle(.plain)
                .disabled(editor.isSaving(.due))
                .accessibilityHint("Edit")
            }
        }
        .modifier(TaskFieldRow(editor: editor, field: .due))
        TaskTroubleRow(editor: editor, field: .due)
    }

    private func sourceMessage(_ source: TaskSource) -> some View {
        Section("Source message") {
            if let place = source.place, !directory.hidesName(place.channelID) {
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
                    if let seq = directory.loadedSeq(of: place.messageID, in: place.channelID) {
                        navigation.open(channel: place.channelID, message: place.messageID, seq: seq)
                    } else {
                        navigation.open(channel: place.channelID)
                    }
                }
            } else {
                Text("You can\u{2019}t read the channel of this message.").foregroundStyle(.secondary)
            }
        }
    }
}

/// "New task": a title and a description, which is all the route takes.
/// Also "Task from message" (UL-642), which asks for the project and keeps the form as it is while it is sent.
struct NewTaskSheet: View {
    @Bindable var model: NewTask
    let navigation: AppNavigation
    @Environment(\.dismiss) private var dismiss
    @FocusState private var titleFocused: Bool

    var body: some View {
        NavigationStack {
            Form {
                if model.isFromMessage { projectSection }
                // The words of a message that may not be shown; `model.block` says why.
                if !model.hidesTitle {
                    Section {
                        TextField("What needs to be done", text: $model.title)
                            .disabled(model.isLocked)
                            .focused($titleFocused)
                            .accessibilityLabel("Title")
                    } header: {
                        Text("Title")
                    } footer: {
                        TaskTextCounter(value: model.title, max: NewTask.titleMax)
                    }
                }
                if !model.hidesDetails {
                    Section {
                        TextField("Details, links or acceptance criteria", text: $model.details, axis: .vertical)
                            .lineLimit(4...12)
                            .disabled(model.isLocked)
                            .accessibilityLabel("Description")
                    } header: {
                        Text("Description")
                    } footer: {
                        TaskTextCounter(value: model.details, max: NewTask.descriptionMax)
                    }
                }
            }
            .safeAreaInset(edge: .bottom) { footer }
            .navigationTitle(model.isFromMessage ? "Task from message" : "New task")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                        .disabled(!model.canClose)
                }
            }
        }
        .interactiveDismissDisabled(!model.canClose)
        .onAppear { titleFocused = !model.isFromMessage }
        .onDisappear { model.close() }
        .announcing(
            whyGone: model.projectsFailure.map { String(localized: WorkspaceFailureText.message(of: $0)) })
        .onChange(of: model.block) { _, block in
            if let block { AccessibilityNotification.Announcement(String(localized: text(block))).post() }
        }
        .onChange(of: model.shownFailure) { _, failure in
            if let failure { AccessibilityNotification.Announcement(String(localized: text(failure))).post() }
        }
        .onChange(of: model.notice, initial: true) { _, notice in
            if let notice { AccessibilityNotification.Announcement(String(localized: text(notice))).post() }
        }
    }

    /// As in "New message": all that is said is above the button, which stays where it is.
    private var footer: some View {
        VStack(spacing: 8) {
            if let block = model.block { Text(text(block)).foregroundStyle(.red) }
            if let one = model.notice { notice(one) }
            if let failure = model.shownFailure { Text(text(failure)).foregroundStyle(.red) }
            if let key = model.earlierKey {
                Button("Open \(key)") {
                    Task {
                        if await model.openEarlier(in: navigation) { dismiss() }
                    }
                }
                .buttonStyle(.bordered)
                .disabled(model.submitting)
            }
            Button {
                // Not the view's task: a request that is out ends also when the sheet closes.
                Task {
                    if await model.submit(opening: navigation) { dismiss() }
                }
            } label: {
                Group {
                    if model.isCreating {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text("Creating\u{2026}")
                        }
                    } else if model.submitting {
                        ProgressView()
                    } else {
                        Text("Create task")
                    }
                }
                .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(!model.canSubmit)
            .accessibilityLabel(Text(model.isCreating ? "Creating\u{2026}" : "Create task"))
        }
        .font(.callout)
        .multilineTextAlignment(.center)
        // Pinned over the fields: at the largest sizes it would leave none in sight.
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .padding()
        .background(.bar)
    }

    @ViewBuilder private func notice(_ notice: NewTask.Notice) -> some View {
        switch notice {
        case .mayHaveBeenCreated, .earlierMayExist:
            // As tall as the taller of the two: typing switches them.
            ZStack {
                ForEach([NewTask.Notice.mayHaveBeenCreated, .earlierMayExist], id: \.self) { one in
                    Text(text(one))
                        .foregroundStyle(.red)
                        .opacity(one == notice ? 1 : 0)
                        .accessibilityHidden(one != notice)
                }
            }
        case .earlierExists, .sameExists, .earlierHidden:
            Text(text(notice)).foregroundStyle(.red)
        }
    }

    private var projectSection: some View {
        Section {
            if let failure = model.projectsFailure {
                WorkspaceFailureText(failure: failure)
                Button("Try again") { Task { await model.reloadProjects() } }
            } else if model.isLoadingProjects {
                ProgressView().frame(maxWidth: .infinity)
            } else if model.projects.isEmpty {
                Text("There is no project in this workspace where you can create tasks.").foregroundStyle(.secondary)
            } else {
                Picker("Project", selection: Binding(get: { model.projectKey }, set: { model.pick($0) })) {
                    if model.projectKey == nil { Text("Select a project").tag(String?.none) }
                    ForEach(model.offeredProjects) { project in
                        Text(verbatim: "\(project.key) \u{2014} \(project.name)").tag(Optional(project.key))
                    }
                }
                .disabled(model.isLocked)
            }
        }
    }

    private func text(_ notice: NewTask.Notice) -> LocalizedStringResource {
        switch notice {
        case .mayHaveBeenCreated:
            "The task may already be created. “Create task” repeats the same request, so it should find that one, not make another."
        case .earlierMayExist:
            "The task may already be created with the earlier text or project. If it is, this version may not be created, and you will see that here."
        case .earlierExists(let key):
            "An earlier version is already created: \(key). This version was not created. If you create it now, it will be a separate task."
        case .sameExists(let key):
            "\(key) is already created with this text. If you create it again, it will be a separate task."
        case .earlierHidden:
            "The task was already created, but you can’t open it now. If you create it now, it will be a separate task."
        }
    }

    private func text(_ failure: NewTask.Failure) -> LocalizedStringResource {
        switch failure {
        case .projectRequired: "Select a project for the task"
        case .sourceGone: "This message is not available."
        case .channelArchived: "The channel is archived now, so no task can be made from its message."
        case .titleRequired: "Enter a task title"
        case .titleTooLong: "Title must be \(NewTask.titleMax) characters or fewer"
        case .descriptionTooLong: "Description must be \(NewTask.descriptionMax) characters or fewer"
        case .forbidden: "You cannot create or edit tasks in this project."
        case .projectGone: "Project not found"
        case .workspaceGone: "Workspace not found"
        case .refused: "Couldn\u{2019}t create the task"
        case .offline, .notOpenedOffline: "No connection. Check the network and try again."
        case .notOpened: "Couldn\u{2019}t open the task. Try again."
        }
    }
}
