import APIClient
import Foundation
import Observation

/// The save of one field, for the card to show next to it.
public struct TaskEdit: Equatable, Sendable {
    public enum Trouble: Equatable, Sendable {
        /// Somebody else changed the field: the card shows theirs.
        case conflict
        /// The card shows what the server had.
        case failed(TaskSaveFailure)
    }

    let id = UUID()
    var save: TaskFieldSave
    /// The value is on the card and its answer is awaited. One save of a field at a time: a second one
    /// would start from a card that shows an unsaved value.
    public internal(set) var isSaving = true
    /// Why the value is kept and not on the card. While a retry is out, what it is a retry of.
    public internal(set) var trouble: Trouble?
    /// The server took the task from the reader since: the answer changes nothing.
    var refused = false

    /// The person's own.
    public var value: TaskFieldValue { save.value }

    public var canRetry: Bool {
        switch trouble {
        case .conflict: true
        case .failed(let failure): failure.canRetry
        case nil: false
        }
    }
}

/// The title or the description while it is typed. Kept by the store, so it outlives the card's screen
/// and a refusal, and both windows show the same one.
public struct TaskDraft: Equatable, Sendable {
    public enum Problem: Equatable, Sendable { case titleRequired, titleTooLong, descriptionTooLong }

    let field: TaskField
    public internal(set) var text: String
    let base: TaskFieldSave.Base
    /// Problems are told after the first try to save, not while the first words are typed.
    var tried = false

    var value: TaskFieldValue {
        let trimmed = text.trimmedAsOnServer
        return field == .title ? .title(trimmed) : .description(trimmed)
    }

    public var problem: Problem? { tried ? invalid : nil }

    var invalid: Problem? {
        let count = text.trimmedAsOnServer.utf16.count
        if field == .title {
            return count == 0 ? .titleRequired : count > NewTask.titleMax ? .titleTooLong : nil
        }
        return count > NewTask.descriptionMax ? .descriptionTooLong : nil
    }

    var isChanged: Bool { !value.isSame(as: base.value) }
}

/// What a picker of the card offers. It belongs to the project.
public struct TaskChoices<Value: Equatable & Sendable>: Equatable, Sendable {
    /// Nil until a read succeeded.
    public internal(set) var items: [Value]?
    public internal(set) var failure: TaskFailure?
}

/// What the person changed in the tasks of one workspace and the server does not have, or not yet, by task
/// key. It belongs to the sign-in, not to the store: each visit to the workspace makes a new store, and all of
/// them share this. So a field still has one save at a time after a switch there and back, and the answer
/// ends the save wherever the person is. Nothing of it shows until the store on screen has read the task.
@MainActor
@Observable
final class UnsavedTasks {
    let signIn: Int
    fileprivate(set) var edits: [String: [TaskField: TaskEdit]] = [:]
    fileprivate(set) var drafts: [String: [TaskField: TaskDraft]] = [:]
    /// What the server said of each task. An edit can have begun on an older one, in another store too.
    @ObservationIgnored private var sightings: [String: TaskSightings] = [:]
    /// The same for the plaques under messages.
    let ledger = TaskLedger()
    /// The new tasks, by the form each is of (UL-1062).
    @ObservationIgnored private var creations: [String: TaskCreation] = [:]
    /// The refusals that no later answer has taken back, of the projects by key and of the workspace (the chats go by the
    /// second one too). What waits for a
    /// token still asks them when the reader has left, and each visit starts with them.
    fileprivate(set) var closed: [String: Closure] = [:]
    var workspace = WorkspaceAccess()
    struct Closure {
        /// When the question was asked that the loss is the answer to; for an event, when it came.
        let askedAt: Int
        /// Only what is asked after this takes it back.
        let heardAt = SavedOrder.next()
        let reason: TaskFailure
    }
    /// The one that shows the workspace now; nil in another workspace.
    @ObservationIgnored weak var store: TaskStore?

    init(signIn: Int) { self.signIn = signIn }

    /// Takes in what an answer says of a task, also one that nothing shows. [asked]: the ledger's moment when
    /// the request went out.
    @discardableResult
    func note(_ task: TaskItem, asked: Int) -> TaskSightings {
        ledger.learn(task, asked: asked)
        sightings[task.key, default: TaskSightings(task)].note(task)
        return sightings[task.key] ?? TaskSightings(task)
    }

    /// The same for a task that was taken away since: nothing of it is kept.
    fileprivate func judged(_ task: TaskItem) -> TaskSightings {
        var seen = sightings[task.key] ?? TaskSightings(task)
        seen.note(task)
        return seen
    }

    /// [task], or the newer one that another answer brought, perhaps to a store that is gone.
    func newest(_ task: TaskItem, asked: Int) -> TaskItem { note(task, asked: asked).newest }

    fileprivate func mayHaveStored(_ save: TaskFieldSave, _ taskKey: String) {
        sightings[taskKey]?.mayHaveStored(save.value, sentFor: save.version)
    }

    fileprivate func closeUntouched(_ taskKey: String) {
        drafts[taskKey] = drafts[taskKey]?.filter { $0.value.isChanged }
    }

    func creation(_ form: String) -> TaskCreation {
        let creation = creations[form] ?? TaskCreation()
        creations[form] = creation
        return creation
    }

    /// Why nothing may be sent to the project now. Nil: the reader is in it, for all that is known.
    func block(of projectKey: String) -> TaskFailure? { (workspace.closure ?? closed[projectKey])?.reason }

    /// The late word of an older question changes neither when the project was closed nor why: false then.
    @discardableResult
    func shut(_ projectKey: String, reason: TaskFailure, askedAt: Int = SavedOrder.next()) -> Bool {
        if let known = closed[projectKey], known.askedAt > askedAt { return false }
        closed[projectKey] = Closure(askedAt: askedAt, reason: reason)
        return true
    }

    /// True when it was closed.
    func open(_ projectKey: String) -> Bool { closed.removeValue(forKey: projectKey) != nil }

    /// The projects that a new task is on its way to, also one that was sent in an earlier visit.
    var createsIn: Set<String> { Set(creations.values.compactMap { $0.attempt.underWay?.projectKey }) }

    /// Another workspace comes on screen. The card may not have said that it closed.
    func leave(_ left: TaskStore) {
        guard store === left else { return }
        store = nil
        for key in drafts.keys { closeUntouched(key) }
    }

    /// The sign-in is over.
    func clear() {
        store = nil
        edits = [:]
        drafts = [:]
        sightings = [:]
        ledger.clear()
        (closed, workspace) = ([:], WorkspaceAccess())
        creations = [:]
    }
}

extension TaskFieldValue {
    fileprivate var typed: String? {
        switch self {
        case .title(let text), .description(let text): text
        case .status, .assignee, .priority, .due: nil
        }
    }
}

// MARK: editing a card (UL-636)

/// Every save follows the web's rule (`TaskFieldSave`). The values being saved are never written into the
/// server's copy: they are laid over it for display, so a rollback only drops them. What failed is kept in
/// memory until it is retried, dismissed, edited again or found on the server.
extension TaskStore {
    var edits: [String: [TaskField: TaskEdit]] {
        get { unsaved.edits }
        set { unsaved.edits = newValue }
    }

    var drafts: [String: [TaskField: TaskDraft]] {
        get { unsaved.drafts }
        set { unsaved.drafts = newValue }
    }

    public func edit(of field: TaskField, _ route: TaskRoute) -> TaskEdit? { edits[route.taskKey]?[field] }

    public func draft(of field: TaskField, _ route: TaskRoute) -> TaskDraft? { drafts[route.taskKey]?[field] }

    /// Something of the person's is only here: typed and not saved, or refused.
    public func hasUnsaved(_ taskKey: String) -> Bool {
        edits[taskKey]?.values.contains { $0.trouble != nil } == true || hasUnsavedText(taskKey)
    }

    public func hasUnsavedText(_ taskKey: String) -> Bool {
        drafts[taskKey]?.values.contains(where: \.isChanged) == true
    }

    /// The columns to pick from. The task's own is always one: a kept list can lack it.
    public func columnChoices(for task: TaskItem, in projectKey: String) -> [TaskColumn] {
        let known = columns[projectKey]?.items ?? []
        return known.contains { $0.id == task.column.id } ? known : known + [task.column]
    }

    /// The people to pick from, with somebody who left the project but still has the task.
    public func peopleChoices(for task: TaskItem, in projectKey: String) -> [TaskPerson] {
        let known = people[projectKey]?.items ?? []
        guard let own = task.assignee, !known.contains(where: { $0.id == own.id }) else { return known }
        return known + [own]
    }

    /// Saves [value] over the task the person saw, [seen]. Nothing is sent when it is what they saw.
    /// The returned task ends with the save.
    @discardableResult
    public func save(_ value: TaskFieldValue, of route: TaskRoute, seen: TaskItem) -> Task<Void, Never>? {
        save(value, over: .init(version: seen.version, value: seen.value(of: value.field)), of: route)
    }

    /// After a conflict saves mine over what is shown now, [seen]. After a failure sends the same again
    /// from the same base, so that a change made meanwhile shows as a conflict.
    public func retry(_ field: TaskField, of route: TaskRoute, seen: TaskItem) {
        guard let edit = edit(of: field, route), !edit.isSaving, edit.canRetry else { return }
        let base =
            edit.trouble == .conflict
            ? TaskFieldSave.Base(version: seen.version, value: seen.value(of: field)) : edit.save.base
        begin(TaskFieldSave(edit.value, over: base), of: route, after: edit.trouble)
    }

    /// Forgets the kept value.
    public func dismiss(_ field: TaskField, of route: TaskRoute) {
        guard edit(of: field, route)?.isSaving == false else { return }
        edits[route.taskKey]?[field] = nil
    }

    // MARK: the typed fields

    /// Opens the editor of the title or the description, on the kept text after a failure. The failure
    /// itself stays until something is saved, so Cancel brings it back.
    public func beginTyping(_ field: TaskField, of route: TaskRoute, seen: TaskItem) {
        let edit = edit(of: field, route)
        guard isLive, edit?.isSaving != true, draft(of: field, route) == nil,
            let text = (edit?.value ?? seen.value(of: field)).typed
        else { return }
        drafts[route.taskKey, default: [:]][field] = TaskDraft(
            field: field, text: text, base: .init(version: seen.version, value: seen.value(of: field)))
    }

    public func type(_ text: String, in field: TaskField, of route: TaskRoute) {
        drafts[route.taskKey]?[field]?.text = text
    }

    public func cancelTyping(_ field: TaskField, of route: TaskRoute) {
        drafts[route.taskKey]?[field] = nil
    }

    /// Saves the typed text. A text that cannot be saved stays in its editor, also that of a task that is gone:
    /// the old card can be pressed on until the next frame.
    public func saveTyped(_ field: TaskField, of route: TaskRoute) {
        guard isLive, server(route) != nil, let draft = draft(of: field, route), edit(of: field, route)?.isSaving != true else { return }
        guard draft.invalid == nil else {
            drafts[route.taskKey]?[field]?.tried = true
            return
        }
        drafts[route.taskKey]?[field] = nil
        save(draft.value, over: draft.base, of: route)
    }

    // MARK: saving

    @discardableResult
    private func save(
        _ value: TaskFieldValue, over base: TaskFieldSave.Base, of route: TaskRoute
    ) -> Task<Void, Never>? {
        // The value the edit began with: what failed before is settled by it.
        if value.isSame(as: base.value) {
            dismiss(value.field, of: route)
            return nil
        }
        return begin(TaskFieldSave(value, over: base), of: route, after: nil)
    }

    @discardableResult
    private func begin(
        _ save: TaskFieldSave, of route: TaskRoute, after trouble: TaskEdit.Trouble?
    ) -> Task<Void, Never>? {
        let field = save.value.field
        guard isLive, server(route) != nil, edit(of: field, route)?.isSaving != true else { return nil }
        let edit = TaskEdit(save: save, trouble: trouble)
        edits[route.taskKey, default: [:]][field] = edit
        return Task { await send(edit.id, field, of: route) }
    }

    /// Sends until the server has the last word. Nothing is sent under another sign-in. A conflict is
    /// answered by sending again only while the workspace is on screen and the task was not taken away.
    private func send(_ id: UUID, _ field: TaskField, of route: TaskRoute) async {
        var isRepeat = false
        while isSameSignIn, let save = edit(of: field, route)?.save {
            var problem: (any Error)?
            var current: TaskItem?
            let asked = unsaved.ledger.tick()
            let askedAt = SavedOrder.next()
            defer { unsaved.ledger.settle() }
            do {
                let mayLeave: @Sendable () async -> Bool = { [isRepeat] in
                    await self.mayLeave(id, field, of: route, isRepeat: isRepeat)
                }
                current = TaskItem(
                    try await Departure.$mayLeave.withValue(mayLeave) {
                        try await client.taskUpdate(
                            path: .init(slug: workspaceSlug, key: route.projectKey, taskKey: route.taskKey),
                            body: .json(save.value.request(version: save.version))
                        ).ok.body.json
                    })
            } catch {
                problem = error
            }
            guard isSameSignIn, var edit = edit(of: field, route), edit.id == id else { return }
            // The workspace can have been left, and opened again with another store.
            let store = unsaved.store
            if let problem, let theirs = problem.apiError?.currentTask {
                // Of a task that was taken away since, nothing is learned.
                let sightings = edit.refused ? unsaved.judged(theirs) : unsaved.note(theirs, asked: asked)
                switch edit.save.refused(sightings) {
                case .saved: current = theirs
                case .again where !edit.refused && store != nil:
                    edits[route.taskKey]?[field] = edit
                    isRepeat = true
                    continue
                case .again, .tooOften: return end(edit, of: route, .failed(.taskChanged), showing: theirs, asked: asked)
                case .conflict: return end(edit, of: route, .conflict, showing: theirs, asked: asked)
                }
            }
            let isOfWorkspace = problem.map { self.isOfWorkspace($0, askedAt: askedAt) } == true
            if isOfWorkspace {
                // That has taken the edits of all tasks away, this one too.
                guard let taken = self.edit(of: field, route), taken.id == id else { return }
                edit = taken
            }
            let loss = isOfWorkspace ? nil : problem.map(TaskFailure.init)
            // The reader was let into the project later than this was asked: the read after it tells.
            let isOutdated = loss?.isLoss == true && store?.isOutdated(route.projectKey, askedAt: askedAt) == true
            // The server has no such task for the person: nothing of it shows until it is read again.
            if let loss, !edit.refused, loss == .taskGone || loss == .projectGone && !isOutdated {
                edits[route.taskKey]?[field]?.isSaving = false
                guard let store else { return refuseEdits { loss.takes($0, with: route) } }
                store.takeAway(route, loss, askedAt: askedAt)
                return store.read(route.projectKey)
            }
            // Who may read a task may write it: this is of the project. The value is kept with its reason, in case the
            // task is back at once. A project not found comes here only when that is the older news.
            if let loss, loss == .forbidden || loss == .projectGone, !edit.refused {
                store?.projectRefused(route.projectKey, loss, askedAt: askedAt)
            }
            if let loss, edit.refused { store?.refusedLate(route.projectKey, loss, askedAt: askedAt) }
            guard let current else {
                if problem?.mayHaveLanded == true { unsaved.mayHaveStored(save, route.taskKey) }
                // Held back by a loss that was heard while another workspace was on screen: the task has not changed.
                let isLost = problem?.isHeldBack == true && block(of: route.projectKey) != nil
                let failure = isLost ? .forbidden : problem.map(TaskSaveFailure.init) ?? .unavailable
                return end(edit, of: route, .failed(failure), showing: nil, asked: asked)
            }
            edits[route.taskKey]?[field] = nil
            if problem == nil { unsaved.mayHaveStored(save, route.taskKey) }
            if !edit.refused {
                // Another field's answer can have brought a newer one, which may have decided here. A store that
                // has not read the task yet finds it here, once it has.
                let newest = unsaved.newest(current, asked: asked)
                store?.put(newest, in: route.projectKey)
            }
            // The answer can be older than the card in what has no version (files, checklist), and a
            // refused task shows only what a read brings.
            store?.readAfterSave(edit, of: route)
            return
        }
    }

    /// Asked as the PATCH goes out. What was picked goes with a task that was taken away. A repeat after a
    /// conflict is not the person's own act: it does not go out behind their back.
    private func mayLeave(_ id: UUID, _ field: TaskField, of route: TaskRoute, isRepeat: Bool) -> Bool {
        guard let edit = edit(of: field, route), edit.id == id, !edit.refused, block(of: route.projectKey) == nil else { return false }
        return !isRepeat || unsaved.store != nil
    }

    /// The value goes off the card and is kept with [trouble], also while another workspace is shown.
    private func end(_ ended: TaskEdit, of route: TaskRoute, _ trouble: TaskEdit.Trouble, showing current: TaskItem?, asked: Int) {
        var edit = ended
        edit.isSaving = false
        edit.trouble = trouble
        let store = unsaved.store
        if edit.refused {
            keepText(of: edit, route.taskKey)
            edits[route.taskKey]?[edit.value.field] = nil
        } else {
            edits[route.taskKey]?[edit.value.field] = edit
            if let current { store?.put(unsaved.newest(current, asked: asked), in: route.projectKey) }
            store?.settle(route.taskKey, in: route.projectKey)
        }
        switch trouble {
        case .failed(.notAMember): store?.askPeople(route.projectKey)
        case .failed(.noSuchColumn): store?.askColumns(route.projectKey)
        // Nothing reached the server, and the reconnect reads the card.
        case .failed(.offline): return
        default: break
        }
        store?.readAfterSave(edit, of: route)
    }

    private func readAfterSave(_ edit: TaskEdit, of route: TaskRoute) {
        if !edit.refused || isShown(route) { askCard(route) }
    }

    /// The values being saved, over what the server said.
    func overlaid(_ task: TaskItem) -> TaskItem {
        guard let saves = edits[task.key]?.values else { return task }
        return saves.reduce(task) { $1.isSaving && !$1.refused ? $0.with($1.value) : $0 }
    }

    /// The server turns out to have a kept value: a lost answer, or the same change made elsewhere.
    func settle(_ taskKey: String, in projectKey: String) {
        guard let kept = edits[taskKey], !kept.isEmpty,
            let task = server(TaskRoute(projectKey: projectKey, taskKey: taskKey))
        else { return }
        for (field, edit) in kept where !edit.isSaving && task.value(of: field).isSame(as: edit.value) {
            edits[taskKey]?[field] = nil
        }
    }

    /// The server took these tasks from the reader. What was picked goes with them. What was typed is the
    /// person's own: it waits, unseen, as a draft and is back when the task can be read again.
    func refuseEdits(where isTaken: (String) -> Bool) {
        for (key, saves) in edits where isTaken(key) {
            for (field, edit) in saves {
                if edit.isSaving {
                    edits[key]?[field]?.refused = true
                } else {
                    keepText(of: edit, key)
                    edits[key]?[field] = nil
                }
            }
        }
    }

    private func keepText(of edit: TaskEdit, _ taskKey: String) {
        // An open editor without a change holds nothing of the person's.
        guard let text = edit.value.typed, drafts[taskKey]?[edit.value.field]?.isChanged != true else { return }
        drafts[taskKey, default: [:]][edit.value.field] = TaskDraft(
            field: edit.value.field, text: text, base: edit.save.base)
    }

    /// The card left the screen: an editor nothing was typed in closes with it.
    func closeUntouched(_ taskKey: String) { unsaved.closeUntouched(taskKey) }
}

extension APIError {
    /// The task as the server has it, which `task.version_conflict` carries.
    var currentTask: TaskItem? {
        struct Conflict: Decodable {
            let task: Operations.TaskUpdate.Output.Conflict.Body.JsonPayload.TaskPayload
        }
        guard status == 409, let body = conflictBody else { return nil }
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .custom { decoder in
            try ServerDateTranscoder().decode(decoder.singleValueContainer().decode(String.self))
        }
        return (try? decoder.decode(Conflict.self, from: body)).map { TaskItem($0.task) }
    }
}
