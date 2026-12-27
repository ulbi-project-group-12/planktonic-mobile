import AppCore
import SwiftUI

/// The parts of the card that change a field (UL-636). The states and the rules are in `TaskStore`; the
/// views show them and hand over the task that was on screen, which is what an edit is based on.
@MainActor
struct TaskEditor {
    let store: TaskStore
    let route: TaskRoute
    /// The task on screen.
    let task: TaskItem

    func edit(_ field: TaskField) -> TaskEdit? { store.edit(of: field, route) }
    func isSaving(_ field: TaskField) -> Bool { edit(field)?.isSaving == true }
    func save(_ value: TaskFieldValue) { store.save(value, of: route, seen: task) }
    func retry(_ field: TaskField) { store.retry(field, of: route, seen: task) }
    func dismiss(_ field: TaskField) { store.dismiss(field, of: route) }
}

extension TaskColumn {
    /// The column's name, translated only for a base column of the project.
    var label: String {
        hasBaseName ? statusKind.label ?? name : name
    }
}

extension TaskStatusKind {
    /// The name of the base column of this category. A plaque under a message tells only the category.
    var label: String? {
        switch self {
        case .todo: String(localized: "task.status.todo")
        case .inProgress: String(localized: "In progress")
        case .review: String(localized: "Review")
        case .done: String(localized: "Done")
        case .unknown: nil
        }
    }
}

extension TaskPriorityKind {
    static func label(_ priority: String) -> String {
        switch TaskPriorityKind(priority) {
        case .low: String(localized: "Low")
        case .medium: String(localized: "Medium")
        case .high: String(localized: "High")
        case .urgent: String(localized: "Urgent")
        case .unknown: priority
        }
    }
}

// MARK: the outcome of a save

/// A field's row with a place for the spinner, so that a save moves nothing. A refusal is announced,
/// and its actions are on the field too.
struct TaskFieldRow: ViewModifier {
    let editor: TaskEditor
    let field: TaskField

    /// What went wrong, once no retry is out.
    private var trouble: TaskEdit.Trouble? {
        guard let edit = editor.edit(field), !edit.isSaving else { return nil }
        return edit.trouble
    }

    func body(content: Content) -> some View {
        content
            .onChange(of: trouble) { _, trouble in
                guard let trouble, let edit = editor.edit(field) else { return }
                AccessibilityNotification.Announcement(
                    "\(String(localized: trouble.title(field))). \(trouble.details(edit.value))"
                ).post()
            }
            .accessibilityActions {
                if trouble != nil, let edit = editor.edit(field) {
                    if edit.canRetry {
                        Button("Retry") { editor.retry(field) }
                    }
                    Button("Dismiss") { editor.dismiss(field) }
                }
            }
    }
}

struct TaskSavingMark: View {
    let editor: TaskEditor
    let field: TaskField

    var body: some View {
        let isSaving = editor.isSaving(field)
        ProgressView()
            .controlSize(.small)
            .opacity(isSaving ? 1 : 0)
            .accessibilityLabel("Saving…")
            .accessibilityHidden(!isSaving)
    }
}

/// Under a field whose value was not saved: what is shown now and the person's own value, with Retry
/// and Dismiss. It stays in place while a retry is out.
struct TaskTroubleRow: View {
    let editor: TaskEditor
    let field: TaskField

    var body: some View {
        if let edit = editor.edit(field), let trouble = edit.trouble {
            VStack(alignment: .leading, spacing: 8) {
                Label {
                    Text(trouble.title(field)).font(.callout.bold())
                } icon: {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .foregroundStyle(trouble == .conflict ? .orange : .red)
                }
                Text(verbatim: trouble.details(edit.value))
                    .font(.callout)
                    .foregroundStyle(.secondary)
                HStack {
                    if edit.canRetry {
                        Button("Retry") { editor.retry(field) }
                    }
                    Button("Dismiss") { editor.dismiss(field) }
                }
                .buttonStyle(.bordered)
                .disabled(edit.isSaving)
            }
        }
    }
}

extension TaskEdit.Trouble {
    func title(_ field: TaskField) -> LocalizedStringResource {
        if self == .conflict { return "Someone else changed the task" }
        return switch field {
        case .title: "Couldn\u{2019}t save the title"
        case .description: "Couldn\u{2019}t save the description"
        case .status: "Couldn\u{2019}t save the status"
        case .assignee: "Couldn\u{2019}t save the assignee"
        case .priority: "Couldn\u{2019}t save the priority"
        case .due: "Couldn\u{2019}t save the due date"
        }
    }

    func details(_ value: TaskFieldValue) -> String {
        switch self {
        case .conflict:
            String(localized: "Showing the current value. Your version: “\(value.quote)”. Retry saves it over.")
        case .failed(let failure):
            "\(String(localized: failure.text)) \(String(localized: "Showing the saved value. Your version: “\(value.quote)”."))"
        }
    }
}

extension TaskSaveFailure {
    fileprivate var text: LocalizedStringResource {
        switch self {
        case .offline: "No connection. Check the network and try again."
        case .noAnswer: "The server took too long to answer. The change may have been saved."
        case .forbidden: "You cannot create or edit tasks in this project."
        case .notAMember: "Only a project member can be assigned."
        case .noSuchColumn: "There is no such column in this project. Choose another one."
        case .invalid: "The server did not accept this value."
        case .tooMany: "Too many attempts. Try again a little later."
        case .taskChanged: "The task changed while this was being saved, so it was not saved. Try again."
        case .unavailable: "The server cannot do this right now. Try again later."
        }
    }
}

extension TaskFieldValue {
    /// The value inside a sentence; a long text is cut, as on the web.
    fileprivate var quote: String {
        switch self {
        case .title(let text), .description(let text):
            let words = text.split(whereSeparator: \.isWhitespace).joined(separator: " ")
            if words.isEmpty { return String(localized: "empty") }
            return words.count > 120 ? "\(words.prefix(120))…" : words
        case .status(let column): return column.label
        case .assignee(let person): return person?.name ?? String(localized: "Unassigned")
        case .priority(let priority): return TaskPriorityKind.label(priority)
        case .due(let date):
            return date?.formatted(date: .abbreviated, time: .shortened) ?? String(localized: "No due date")
        }
    }
}

// MARK: the title and the description

/// The title or the description: its text with Edit, or its editor. The typed text is the store's, so it is
/// still here when the card is closed and opened again.
struct TaskTextRows<Shown: View>: View {
    let editor: TaskEditor
    let field: TaskField
    @ViewBuilder let shown: Shown
    @FocusState private var focused: Bool
    /// Edit was tapped here: the keyboard comes up for that, not for an editor found open.
    @State private var opened = false

    private var isTitle: Bool { field == .title }

    var body: some View {
        if let draft = editor.store.draft(of: field, editor.route) {
            typing(draft)
        } else {
            HStack(alignment: .top) {
                shown.frame(maxWidth: .infinity, alignment: .leading)
                TaskSavingMark(editor: editor, field: field)
                Button {
                    opened = true
                    editor.store.beginTyping(field, of: editor.route, seen: editor.task)
                } label: {
                    Image(systemName: "pencil").frame(minWidth: 44, minHeight: 44)
                }
                .buttonStyle(.borderless)
                .accessibilityLabel(isTitle ? "Edit title" : "Edit description")
                .disabled(editor.isSaving(field))
            }
            .modifier(TaskFieldRow(editor: editor, field: field))
            TaskTroubleRow(editor: editor, field: field)
        }
    }

    private func typing(_ draft: TaskDraft) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Group {
                if isTitle {
                    TextField("Title", text: text(draft))
                        .submitLabel(.done)
                        .onSubmit(save)
                } else {
                    // Scrolls inside itself, so the buttons stay near.
                    TextField("Description", text: text(draft), axis: .vertical)
                        .lineLimit(4...8)
                }
            }
            .textFieldStyle(.roundedBorder)
            .focused($focused)
            .accessibilityLabel(isTitle ? "Title" : "Description")
            if let problem = draft.problem {
                Text(problem.text).font(.callout).foregroundStyle(.red)
            }
            HStack {
                Button("Save", action: save).buttonStyle(.borderedProminent)
                Button("Cancel") { editor.store.cancelTyping(field, of: editor.route) }.buttonStyle(.bordered)
                Spacer()
                TaskTextCounter(value: draft.text, max: isTitle ? NewTask.titleMax : NewTask.descriptionMax)
                    .font(.caption)
            }
        }
        .onAppear {
            focused = opened
            opened = false
        }
        .onChange(of: draft.problem) { _, problem in
            if let problem { AccessibilityNotification.Announcement(String(localized: problem.text)).post() }
        }
    }

    private func text(_ draft: TaskDraft) -> Binding<String> {
        Binding(
            get: { editor.store.draft(of: field, editor.route)?.text ?? draft.text },
            set: { editor.store.type($0, in: field, of: editor.route) })
    }

    private func save() { editor.store.saveTyped(field, of: editor.route) }
}

extension TaskDraft.Problem {
    fileprivate var text: LocalizedStringResource {
        switch self {
        case .titleRequired: "Enter a task title"
        case .titleTooLong: "Title must be \(NewTask.titleMax) characters or fewer"
        case .descriptionTooLong: "Description must be \(NewTask.descriptionMax) characters or fewer"
        }
    }
}

/// Shown near the limit and over it.
struct TaskTextCounter: View {
    let value: String
    let max: Int

    var body: some View {
        let count = value.trimmedAsOnServer.utf16.count
        if count * 5 >= max * 4 {
            Text(verbatim: "\(count)/\(max)")
                .foregroundStyle(count > max ? AnyShapeStyle(.red) : AnyShapeStyle(.secondary))
                .accessibilityLabel(Text("\(count) of \(max) characters"))
        }
    }
}

// MARK: the picked fields

/// Status, assignee or priority: the current value opens a menu of the others.
struct TaskPickerRows<Shown: View>: View {
    let editor: TaskEditor
    let field: TaskField
    let title: LocalizedStringKey
    let options: [(id: String, label: String, value: TaskFieldValue)]
    let selected: String
    /// The current value in words, for VoiceOver.
    let value: String
    /// The options are here.
    var isReady = true
    @ViewBuilder let shown: Shown

    var body: some View {
        LabeledContent(title) {
            HStack {
                TaskSavingMark(editor: editor, field: field)
                Menu {
                    Picker(title, selection: picked) {
                        ForEach(options, id: \.id) { option in
                            Text(verbatim: option.label).tag(option.id)
                        }
                    }
                    .pickerStyle(.inline)
                } label: {
                    HStack(spacing: 4) {
                        shown
                        Image(systemName: "chevron.up.chevron.down").font(.caption).foregroundStyle(.secondary)
                    }
                    .frame(minHeight: 44)
                }
                .buttonStyle(.plain)
                .disabled(!isReady || editor.isSaving(field))
                .accessibilityLabel(title)
                .accessibilityValue(Text(verbatim: value))
            }
        }
        .modifier(TaskFieldRow(editor: editor, field: field))
        TaskTroubleRow(editor: editor, field: field)
    }

    private var picked: Binding<String> {
        Binding(
            get: { selected },
            set: { id in
                // Also the one shown: that settles an older failure, and nothing is sent.
                guard let option = options.first(where: { $0.id == id }) else { return }
                editor.save(option.value)
            })
    }
}

/// The options of a picker did not load: the current value stays, this says why it cannot be changed.
struct TaskChoicesFailure: View {
    let text: LocalizedStringKey
    let retry: () -> Void

    var body: some View {
        HStack {
            Text(text).font(.callout).foregroundStyle(.secondary)
            Spacer()
            Button("Try again", action: retry).buttonStyle(.bordered)
        }
    }
}

/// The due date in the device's time zone, to the minute.
struct TaskDueSheet: View {
    /// The task as it was when the sheet opened: what the edit is based on.
    let editor: TaskEditor
    @State private var picked: Date
    @Environment(\.dismiss) private var dismiss

    init(editor: TaskEditor) {
        self.editor = editor
        _picked = State(initialValue: TaskDueInput.start(stored: editor.task.dueAt, now: .now))
    }

    var body: some View {
        NavigationStack {
            Form {
                DatePicker("Due", selection: $picked, displayedComponents: [.date, .hourAndMinute])
                    .datePickerStyle(.graphical)
                if editor.task.dueAt != nil {
                    Button("Remove", role: .destructive) { save(nil) }
                        .disabled(editor.isSaving(.due))
                }
            }
            .navigationTitle("Due")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { save(TaskDueInput.due(picked: picked, stored: editor.task.dueAt)) }
                        // The other window can be saving this field.
                        .disabled(editor.isSaving(.due))
                }
            }
        }
    }

    private func save(_ due: Date?) {
        editor.save(.due(due))
        dismiss()
    }
}
