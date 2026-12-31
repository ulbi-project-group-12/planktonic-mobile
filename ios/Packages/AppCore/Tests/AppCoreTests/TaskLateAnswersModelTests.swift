import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let me = "00000000-0000-4000-8000-000000000001"
private let projectPath = "/api/workspaces/team/projects/WEB"
private let web = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")
private let noAnswer = 599
private let noNetwork = 598

private struct Broken: ClientTransport {
    let base: ScriptedTransport

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let (response, answer) = try await base.send(request, body: body, baseURL: baseURL, operationID: operationID)
        if response.status.code == noAnswer { throw URLError(.timedOut) }
        if response.status.code == noNetwork { throw URLError(.notConnectedToInternet) }
        return (response, answer)
    }
}

/// One field of one task, edited here and by others, in any order of questions, answers, refusals, expired
/// tokens and workspace switches, against what a person may be shown and told (UL-1047).
@MainActor
struct TaskLateAnswersModelTests {
    /// More with `TASK_SEEDS=5000 swift test --filter TaskLateAnswers`.
    nonisolated static let seeds = ProcessInfo.processInfo.environment["TASK_SEEDS"].flatMap(UInt64.init) ?? 150

    @Test(arguments: 0..<seeds) func whatIsShownAndToldIsTrue(seed: UInt64) async throws {
        let model = TaskModel(seed: seed)
        try await model.start()
        for _ in 0..<50 { try await model.step() }
        try await model.finish()
    }
}

@MainActor
private final class TaskModel {
    enum Kind { case list, card, patch, refresh }

    /// A request that left the device. The server takes it first, and its answer comes later.
    final class Request {
        let kind: Kind
        let asked: Int
        let visit: Int
        let value: Int
        let version: Int
        var answer: (status: Int, body: String)?
        var lostProject: Bool { answer?.body.contains("project.not_found") == true }
        /// What the answer says of the task.
        var told: (version: Int, value: Int)?
        var resume: CheckedContinuation<(Int, String), Never>?

        init(_ kind: Kind, asked: Int, visit: Int, value: Int, version: Int) {
            (self.kind, self.asked, self.visit, self.value, self.version) = (kind, asked, visit, value, version)
        }
    }

    enum Access { case open, taskGone, projectGone, forbidden }

    let seed: UInt64
    let typed: Bool
    var random: SeededRandom
    var directory: ChannelDirectory!
    var stores: [TaskStore] = []
    var requests: [Request] = []
    var log: [String] = []
    var now = 0

    // The server: the value of each version, and who wrote it at which version.
    var history: [Int: (value: Int, mine: Bool, written: Int)] = [1: (0, false, 1)]
    var version = 1
    var access = Access.open
    var values = 0

    // What the person may see.
    var visit = 0
    var hasLists = false
    var away = false
    var projectLoss = 0
    /// When the newest read was asked that let the person into the project: an older refusal of it takes nothing.
    var proof = 0
    /// When this visit asked for its lists, which have the project. Its own reads go out after them.
    var listed = 0
    var taskLoss = 0
    var isGone = false
    var hasCard = false
    var hasRow = false

    // The attempt that is out.
    var mine = 0
    var refused = false
    var isRepeat = false
    /// It was sent again with a new token: another 401 is the last word.
    var isRefreshed = false
    /// When it was sent first.
    var firstSent = 0
    /// The newest copy an answer brought that was not dropped.
    var known = (version: 0, value: 0)

    init(seed: UInt64) {
        self.seed = seed
        typed = seed % 2 == 0
        random = SeededRandom(mixing: seed)
    }

    var field: TaskField { typed ? .title : .assignee }
    var store: TaskStore { stores[stores.count - 1] }
    var edit: TaskEdit? { store.edits[web.taskKey]?[field] }
    var draft: TaskDraft? { store.drafts[web.taskKey]?[field] }
    func chance(_ percent: Int) -> Bool { Int.random(in: 0..<100, using: &random) < percent }

    static func person(_ value: Int) -> String { "00000000-0000-4000-8000-\(String(format: "%012d", 100 + value))" }
    func fieldValue(_ value: Int) -> TaskFieldValue {
        typed ? .title("T\(value)") : .assignee(value == 0 ? nil : TaskPerson(id: Self.person(value), name: "P"))
    }
    func number(_ value: TaskFieldValue) -> Int {
        switch value {
        case .title(let text): Int(text.dropFirst())!
        case .assignee(let person): person.map { Int($0.id.suffix(12))! - 100 } ?? 0
        default: -1
        }
    }

    func check(_ holds: Bool, _ what: String) throws {
        guard !holds else { return }
        Issue.record("seed \(seed): \(what)\n\(log.joined(separator: "\n"))")
        throw CancellationError()
    }

    // MARK: the wire

    func arrived(_ path: String, _ body: String) async -> (Int, String) {
        let kind: Kind
        var (value, version) = (0, 0)
        switch path {
        case "\(projectPath)/tasks": kind = .list
        case "\(projectPath)/tasks/WEB-1" where body.isEmpty: kind = .card
        case "\(projectPath)/tasks/WEB-1":
            kind = .patch
            let json = try! JSONSerialization.jsonObject(with: Data(body.utf8)) as! [String: Any]
            version = json["version"] as! Int
            value =
                typed ? number(.title(json["title"] as! String))
                : (json["assigneeId"] as? String).map { number(.assignee(TaskPerson(id: $0, name: ""))) } ?? 0
        case "/api/auth/refresh": kind = .refresh
        // Only the ones of the visit: later lists have their own test.
        case "/api/workspaces/team/projects" where hasLists: return (500, "{}")
        case "/api/workspaces/team/projects":
            hasLists = true
            return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Web","key":"WEB","description":"","canCreateChannel":true}]"#)
        // The pickers are always answered, and that lets the person in too.
        case "\(projectPath)/columns", "\(projectPath)/assignees":
            if !away { proof = max(proof, now) }
            return (200, "[]")
        default: return (200, "[]")
        }
        // Sent again with a new token, a save is still the question of its first sending.
        if kind == .patch, !isRefreshed { firstSent = now }
        let request = Request(kind, asked: kind == .patch ? firstSent : now, visit: visit, value: value, version: version)
        requests.append(request)
        log.append("  \(kind) leaves\(kind == .patch ? " \(value) for \(version)" : "")")
        return await withCheckedContinuation { request.resume = $0 }
    }

    /// Every read and save that runs has its request on the wire, and nothing else moves.
    func quiet() async throws {
        for turn in 0..<20_000 {
            let reads = requests.filter { $0.kind == .list || $0.kind == .card }.count
            let saves = requests.count - reads
            if reads == stores.map(\.readsOut).reduce(0, +), saves == (edit?.isSaving == true ? 1 : 0),
                requests.allSatisfy({ $0.resume != nil })
            {
                return
            }
            if turn < 500 { await Task.yield() } else { try await Task.sleep(for: .milliseconds(1)) }
        }
        try check(false, "does not come to rest")
    }

    // MARK: the server

    func json() -> String {
        let value = history[version]!.value
        let person = typed || value == 0 ? "null" : #"{"id":"\#(Self.person(value))","name":"P"}"#
        return
            #"{"id":"0190f5c4-0000-7000-a000-000000000001","key":"WEB-1","number":1,"title":"\#(typed ? "T\(value)" : "t")","description":"","status":"TODO","column":{"id":"0190f5c4-0000-7000-b000-000000000001","name":"To do","category":"TODO"},"author":{"id":"\#(me)","name":"Ada"},"assignee":\#(person),"version":\#(version),"createdAt":"2026-12-10T10:00:00.000Z","priority":"LOW","dueAt":null,"blockedReason":null}"#
    }

    func write(_ value: Int?, mine: Bool) {
        let before = history[version]!
        version += 1
        history[version] = value.map { ($0, mine, version) } ?? before
    }

    func serve(_ request: Request) {
        let trouble = Int.random(in: 0..<100, using: &random)
        func refusal(_ status: Int, _ code: String) -> (Int, String) {
            (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"No"}"#)
        }
        if request.kind == .refresh {
            values += 1
            request.answer = (200, #"{"accessToken":"a\#(values)","refreshToken":"r\#(values)"}"#)
            return
        }
        if trouble < 8 { request.answer = (500, "{}"); return }
        if trouble < 12 { request.answer = (noNetwork, ""); return }
        if request.kind == .patch, !isRefreshed, trouble < 35 { request.answer = refusal(401, "auth.token_expired"); return }
        switch access {
        case .forbidden: request.answer = refusal(403, "task.read_forbidden"); return
        case .projectGone: request.answer = refusal(404, "project.not_found"); return
        case .taskGone where request.kind == .list: request.answer = (200, "[]"); return
        case .taskGone: request.answer = refusal(404, "task.not_found"); return
        case .open: break
        }
        var status = 200
        if request.kind == .patch {
            if request.version == version { write(request.value, mine: true) } else { status = 409 }
        }
        request.told = (version, history[version]!.value)
        let task = json()
        request.answer =
            status == 409
            ? (409, #"{"statusCode":409,"code":"task.version_conflict","message":"No","error":"Conflict","task":\#(task)}"#)
            : (200, request.kind == .list ? "[\(task)]" : task)
        // Stored, and the answer is lost.
        if request.kind == .patch, chance(20) { (request.answer, request.told) = ((noAnswer, ""), nil) }
    }

    // MARK: steps

    func start() async throws {
        let transport = ScriptedTransport { [weak self] path, _, body in await self?.arrived(path, body) ?? (500, "{}") }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a", refreshToken: "r"))
        directory = ChannelDirectory(client: client(Broken(base: transport), tokens), clock: ManualClock())
        await enter()
        try await quiet()
    }

    func enter() async {
        visit += 1
        away = false
        (projectLoss, taskLoss, isGone, hasCard, hasRow) = (0, 0, false, false, false)
        (proof, listed, hasLists) = (0, now, false)
        await directory.load(workspace: "team")
        stores.append(directory.tasks!)
        store.show(web, in: UUID(), window: UUID())
        store.readList("WEB")
        store.readCard(web)
    }

    func step() async throws {
        now += 1
        switch Int.random(in: 0..<100, using: &random) {
        case ..<12: someoneElse()
        case ..<20:
            access = access == .open ? [.taskGone, .projectGone, .forbidden].randomElement(using: &random)! : .open
            log.append("\(now) access \(access)")
        case ..<27:
            if away {
                log.append("\(now) back")
                await enter()
            } else {
                log.append("\(now) away")
                await directory.load(workspace: "other")
                away = true
                visit += 1
            }
        case ..<31 where !away:
            log.append("\(now) removed from the project")
            store.handle(SocketEvent(payload: #"["project:removed",{"workspaceSlug":"team","projectKey":"WEB"}]"#)!)
            loseProject()
        case ..<39 where !away:
            log.append("\(now) read")
            store.readList("WEB")
            store.readCard(web)
        case ..<42 where !away && access == .open && !isGone && (hasCard || hasRow):
            // The 409 of another field, answered by a repeat: known here, and nothing has shown it.
            log.append("\(now) another field's answer: \(version) is \(history[version]!.value)")
            store.unsaved.note(try currentTask(), asked: 0)
            learn((version, history[version]!.value))
        case ..<58 where !away: try person()
        case ..<76:
            if let request = requests.filter({ $0.answer == nil }).randomElement(using: &random) {
                serve(request)
                log.append("\(now) \(request.kind) of \(request.asked) served: \(request.answer!.status) \(request.told.map { "\($0)" } ?? "")")
            }
        default:
            if let request = requests.filter({ $0.answer != nil }).randomElement(using: &random) {
                return try await deliver(request)
            }
        }
        try await quiet()
        try checkShown()
    }

    func someoneElse() {
        values += 1
        // Another field, a new value, or one that was there before.
        let value = chance(40) ? nil : chance(30) ? history.values.map(\.value).sorted().randomElement(using: &random) : values
        write(value, mine: false)
        log.append("\(now) somebody else: \(version) is \(history[version]!.value)")
    }

    /// What the screen had last.
    var onScreen: TaskItem?

    func person() throws {
        let before = edit?.id
        if let item = store.item(web) { onScreen = item } else if let onScreen, edit == nil {
            // The task is gone, and the old card is still there to press on.
            log.append("\(now) save on the old card")
            let text = draft?.text
            store.saveTyped(field, of: web)
            store.save(fieldValue(values + 1), of: web, seen: onScreen)
            try check(edit == nil && draft?.text == text, "a save of a task that is gone")
            return
        }
        if let edit, !edit.isSaving, let seen = store.item(web), chance(70) {
            guard edit.canRetry else { return store.dismiss(field, of: web) }
            log.append("\(now) retry over \(seen.version)")
            store.retry(field, of: web, seen: seen)
        } else if let draft, edit?.isSaving != true, store.item(web) != nil {
            log.append("\(now) save the text over \(draft.base.version)")
            store.saveTyped(field, of: web)
        } else if edit == nil, let seen = store.item(web) {
            values += 1
            log.append("\(now) save \(values) over \(seen.version)")
            store.save(fieldValue(values), of: web, seen: seen)
        }
        if let edit, edit.isSaving, edit.id != before {
            (mine, refused, isRepeat, isRefreshed) = (number(edit.value), false, false, false)
        }
    }

    func currentTask() throws -> TaskItem {
        let body = Data(#"{"task":\#(json())}"#.utf8)
        return try #require(APIError(status: 409, body: body, retryAfterHeader: nil).currentTask)
    }

    func loseTask() { (taskLoss, isGone, hasCard, hasRow, refused) = (now, true, false, false, true) }

    func loseProject() {
        (projectLoss, hasCard, hasRow, isGone, refused) = (now, false, false, false, true)
    }

    // MARK: answers

    func deliver(_ request: Request) async throws {
        requests.removeAll { $0 === request }
        log.append("\(now) \(request.kind) of \(request.asked) answered: \(request.answer!.status)")
        let before = edit
        let isLive = !away && request.visit == visit
        let isRefused = refused
        let mayLeave = !isRefused && (!isRepeat || !away)
        let isOfProject = request.answer!.status == 403 || request.lostProject
        // Asked in one step with the proof: the order of the two is the app's to tell.
        let isUnclear = isOfProject && request.asked == proof && proof >= projectLoss
        let isOutdated = isOfProject && request.asked < max(proof, listed)
        if isLive, request.kind == .list || request.kind == .card, !isUnclear, !isOutdated { takeRead(request) }
        if request.kind == .patch, !isRefused, let told = request.told { learn(told) }
        let isLoss = request.answer!.status == 404 || request.answer!.status == 403 && !away
        if request.kind == .patch, !isRefused, isLoss, !isUnclear, away || !isOutdated {
            if isOfProject { loseProject() } else { loseTask() }
        }
        if request.kind == .patch || request.kind == .refresh { isRefreshed = request.kind == .refresh }
        request.resume!.resume(returning: request.answer!)
        try await quiet()
        if isUnclear, !away, isLive, !isRefused || request.kind != .patch, store.rows("WEB") == nil, store.server(web) == nil { loseProject() }
        if request.kind == .patch || request.kind == .refresh {
            // The refusal of a project that a later answer let the reader into takes nothing. Nil: the order of the two is
            // not known here.
            let stays = isRefused || away || !isOfProject ? false : isUnclear ? nil : isOutdated
            try checkSave(request, before!, isRefused: isRefused, mayLeave: mayLeave, stays: stays)
            // The answer that ended the save is on the card, if the task is on screen.
            if !away, !isRefused, request.told != nil, edit?.isSaving != true, !isGone, hasRow { hasCard = true }
        } else if isLive, request.kind == .list, request.asked < max(projectLoss, taskLoss), request.told != nil {
            try check(requests.contains { $0.kind == .list && $0.asked == now }, "the list is not read again")
        }
        try checkShown()
    }

    func learn(_ told: (version: Int, value: Int)) { if told.version >= known.version { known = told } }

    /// The one rule of reads: only an answer asked after the loss shows what was lost.
    func takeRead(_ request: Request) {
        guard request.asked >= projectLoss else { return }
        switch (request.kind, request.answer!.status) {
        case (_, 403): loseProject()
        case (_, 404): if request.lostProject { loseProject() } else { loseTask() }
        case (.card, 200) where request.asked >= taskLoss:
            learn(request.told!)
            (isGone, hasCard) = (false, true)
            proof = max(proof, request.asked)
        case (.list, 200):
            proof = max(proof, request.asked)
            hasRow = request.told != nil && request.asked >= taskLoss
            if hasRow { learn(request.told!) }
        default: break
        }
    }

    func checkShown() throws {
        // A choice is on its way, kept, or was settled when its answer came (`checkSave`).
        guard !away else { return }
        try check((store.rows("WEB") ?? []).isEmpty == !hasRow, "the row is \(hasRow ? "missing" : "back")")
        try check((store.item(web) != nil) == (!isGone && (hasCard || hasRow)), "the card is wrong")
        guard let server = store.server(web) else { return }
        // Nothing that is only on its way is in the server's copy.
        try check(history[server.version]!.value == number(server.value(of: field)), "the server never had this")
        if let edit, !edit.isSaving { try check(number(edit.value) != number(server.value(of: field)), "a kept value is shown as the server's") }
    }

    func checkSave(_ request: Request, _ sent: TaskEdit, isRefused: Bool, mayLeave: Bool, stays: Bool?) throws {
        let next = requests.first { $0.kind == .patch || $0.kind == .refresh }
        if request.kind == .patch, request.answer!.status == 401 {
            return try check(next?.kind == .refresh, "no refresh")
        }
        // What decided is what is shown.
        if !away, !isRefused, next == nil, request.told != nil, let shown = store.server(web) {
            try check(shown.version >= known.version, "version \(shown.version) is shown, \(known.version) is known")
        }
        let kept = edit.map { number($0.value) == mine && !$0.isSaving } == true
        let text = draft.map { $0.text == "T\(mine)" } == true
        if request.kind == .refresh {
            if mayLeave { return try check(next?.kind == .patch, "the save did not leave") }
            try check(next == nil, "a save left that may not")
            try check(isRefused ? edit == nil && text == typed : kept && edit?.canRetry == true, "a held save was lost")
            return
        }
        let base = sent.save.base
        switch request.answer!.status {
        case 200:
            try check(next == nil && edit == nil && !text, "a saved value is kept")
        case 409:
            let told = request.told!
            let newest = told.version >= known.version ? told : known
            if newest.value == mine { return try check(next == nil && edit == nil && !text, "what the server has is kept") }
            if isRefused { return try check(next == nil && edit == nil && text == typed, "a refused save") }
            let write = history[newest.version]!
            if let next {
                isRepeat = true
                try check(!away, "a repeat left behind the person's back")
                try check(next.version == newest.version, "a repeat for \(next.version)")
                try check(newest.value == number(base.value) || write.mine, "somebody's value is written over")
            } else {
                try check(kept && edit?.canRetry == true, "a choice is lost")
                if edit?.trouble == .conflict {
                    try check(!write.mine && write.written > base.version, "a conflict with nobody")
                }
            }
        case 404 where stays ?? (edit != nil):
            try check(next == nil && kept, "a refusal older than what is shown took the value")
        case 404: try check(next == nil && edit == nil && text == typed, "a save of a lost task")
        default:
            try check(next == nil, "sent again")
            if isRefused { return try check(edit == nil && text == typed, "a refused save") }
            // The server's copy on screen can have the value already.
            let shown = away ? nil : store.server(web).map { number($0.value(of: field)) }
            try check(kept || shown == mine, "a choice is lost")
        }
    }

    func finish() async throws {
        access = .open
        now += 1
        if away { await enter() }
        try await quiet()
        for _ in 0..<200 {
            guard let request = requests.first else { break }
            now += 1
            if request.answer == nil { serve(request) }
            try await deliver(request)
        }
        try check(requests.isEmpty && edit?.isSaving != true, "it never ends")
    }
}
