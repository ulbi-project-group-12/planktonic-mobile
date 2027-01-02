import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Synchronization

@testable import AppCore

/// What the stored-outbox tests run in (UL-809): a server that outlives the app, a device whose files
/// and Keychain do too, and runs of the app that can end between any two steps.
enum World {
    static let ada = "00000000-0000-4000-8000-000000000001"
    static let grace = "00000000-0000-4000-8000-000000000002"
    static let general = "0190f5c4-0000-7000-8000-0000000000c1"
    static let random = "0190f5c4-0000-7000-8000-0000000000c2"
    static let side = "0190f5c4-0000-7000-8000-0000000000c3"
    /// In "team", listed once the test has made it (UL-945).
    static let group = "0190f5c4-0000-7000-8000-0000000000e1"
    /// In "team", Ada's with Grace, listed once the test has made it (UL-945).
    static let direct = "0190f5c4-0000-7000-8000-0000000000d1"
    static let channels = [general: "team", random: "team", side: "side"]
    /// The messages whose threads the replies are in.
    static let root = "0190f5c4-0000-7000-9000-00000000aaaa"
    static let otherRoot = "0190f5c4-0000-7000-9000-00000000bbbb"
    static let roots = [root, otherRoot]
}

/// One run of the app. Once it is over, nothing of it reaches the files or the server.
final class Life: Sendable {
    private let state = Mutex<(stepsLeft: Int?, steps: Int)>((nil, 0))

    /// [stepsLeft]: the run ends just before the step after these. nil: it goes on.
    init(stepsLeft: Int? = nil) { state.withLock { $0.stepsLeft = stepsLeft } }

    var over: Bool { state.withLock { $0.stepsLeft == 0 } }
    var steps: Int { state.withLock { $0.steps } }
    func end(after steps: Int = 0) { state.withLock { $0.stepsLeft = steps } }

    /// False: the run ended before this step.
    func step() -> Bool {
        state.withLock { state in
            guard state.stepsLeft != 0 else { return false }
            state.stepsLeft = state.stepsLeft.map { $0 - 1 }
            state.steps += 1
            return true
        }
    }
}

/// The real files, with the failures of a device.
final class DeviceStorage: OutboxStorage {
    struct Broken: Error {}
    struct Faults: Sendable {
        var save = false
        /// The write reports a failure after the record is there.
        var saveLate = false
        var delete = false
        /// The rest cannot be removed at the end of a session.
        var wipe = false
        /// The marks of messages never to send.
        var revoke = false
        var hideMarks = false
        /// The notes of channels that may be left (UL-945).
        var notes = false
        /// No record can be read for now.
        var hide = false
        /// The lost texts (UL-1105).
        var lost = false
        var hideLost = false
        /// The next readings that fail, if not all do.
        var hiddenLostReads = 0
    }

    let files: OutboxFiles
    let life: Life
    let faults = Mutex(Faults())
    /// Every access fails now and then, at [level] percent; those of the marks only if [marks].
    struct Chaos: Sendable {
        var random: SeededRandom
        let level: Int
        let marks: Bool
    }
    let chaos: Mutex<Chaos?>
    private func fails(marks: Bool = false) -> Bool {
        chaos.withLock { chaos in
            guard let level = chaos?.level, !marks || chaos?.marks == true else { return false }
            return Int.random(in: 0..<100, using: &chaos!.random) < level
        }
    }

    init(_ directory: URL, life: Life, chaos: Chaos? = nil) {
        self.chaos = Mutex(chaos)
        files = OutboxFiles(directory: directory)
        self.life = life
    }

    func scan() -> (records: [StoredMessage], complete: Bool) {
        faults.withLock { $0.hide } || fails() ? ([], false) : files.scan()
    }
    func save(_ message: StoredMessage) throws {
        let faults = faults.withLock { $0 }
        guard life.step() else { throw Broken() }
        guard !faults.save, !fails() else {
            // As `OutboxFiles.save` on a full disk: a file can still go.
            if message.isUnsent != true, !faults.delete { files.dropProof(message.clientMsgId) }
            throw Broken()
        }
        try files.save(message)
        if faults.saveLate { throw Broken() }
    }
    func delete(_ clientMsgId: String) throws {
        guard life.step(), !faults.withLock({ $0.delete }), !fails() else { throw Broken() }
        try files.delete(clientMsgId)
    }
    func tidy() throws {
        guard life.step(), !faults.withLock({ $0.wipe }), !fails() else { throw Broken() }
        try files.tidy()
    }
    func loadRevoked() throws -> RevokedMessages? {
        guard !faults.withLock({ $0.hideMarks }), !fails(marks: true) else { throw Broken() }
        return try files.loadRevoked()
    }
    func loadLimit() -> SendLimit? { files.loadLimit() }
    func saveLimit(_ limit: SendLimit) throws {
        guard life.step(), !faults.withLock({ $0.save }) else { throw Broken() }
        try files.saveLimit(limit)
    }
    func loadLeaveNotes() throws -> StoredLeaveNotes? {
        guard !fails() else { throw Broken() }
        return try files.loadLeaveNotes()
    }
    func saveLeaveNotes(_ notes: StoredLeaveNotes?) throws {
        guard life.step(), !faults.withLock({ $0.notes }), !fails() else { throw Broken() }
        try files.saveLeaveNotes(notes)
    }
    func loadLost(of accountID: String) throws -> StoredLostTexts? {
        let fails = faults.withLock { faults in
            if faults.hideLost { return true }
            guard faults.hiddenLostReads > 0 else { return false }
            faults.hiddenLostReads -= 1
            return true
        }
        guard !fails else { throw Broken() }
        return try files.loadLost(of: accountID)
    }
    func saveLost(_ lost: StoredLostTexts) throws {
        guard life.step(), !faults.withLock({ $0.lost }), !fails() else { throw Broken() }
        try files.saveLost(lost)
    }
    func scanLost() -> (lost: [StoredLostTexts], complete: Bool) {
        faults.withLock { $0.hideLost } ? ([], false) : files.scanLost()
    }
    func saveRevoked(_ revoked: RevokedMessages) throws {
        guard life.step(), !faults.withLock({ $0.revoke }), !fails(marks: true) else { throw Broken() }
        try files.saveRevoked(revoked)
    }
}

/// The same for the drafts (UL-611).
final class DeviceDrafts: DraftStorage {
    struct Faults: Sendable {
        var save = false
        /// The write reports a failure after the record is there.
        var saveLate = false
        var delete = false
        var saveMarks = false
        var readMarks = false
        /// No record can be read for now.
        var hide = false
    }

    let files: DraftFiles
    let life: Life
    let faults = Mutex(Faults())
    /// The texts written, in order.
    let written = Mutex<[String]>([])

    init(_ directory: URL, life: Life) { (files, self.life) = (DraftFiles(directory: directory), life) }

    private func check(_ fault: KeyPath<Faults, Bool>, steps: Bool = true) throws {
        guard !steps || life.step(), !faults.withLock({ $0[keyPath: fault] }) else { throw DeviceStorage.Broken() }
    }

    func scan() -> (records: [StoredDraft], complete: Bool) {
        faults.withLock { $0.hide } ? ([], false) : files.scan()
    }
    func save(_ draft: StoredDraft) throws {
        try check(\.save)
        try files.save(draft)
        written.withLock { $0.append(draft.text) }
        try check(\.saveLate, steps: false)
    }
    func delete(_ draft: StoredDraft) throws {
        try check(\.delete)
        try files.delete(draft)
    }
    func deleteAll(of accountID: String, in channelID: String?) throws {
        try check(\.delete)
        try files.deleteAll(of: accountID, in: channelID)
    }
    func hasMore(than known: Set<DraftPlace>, of accountID: String, in channelID: String) throws -> Bool {
        try files.hasMore(than: known, of: accountID, in: channelID)
    }
    func loadMarks() throws -> DraftMarks? {
        try check(\.readMarks, steps: false)
        return try files.loadMarks()
    }
    func saveMarks(_ marks: DraftMarks?) throws {
        try check(\.saveMarks)
        try files.saveMarks(marks)
    }
}

/// The Keychain: what a run writes is there for the next one, unless the run was over by then.
final class DeviceTokens: TokenStore {
    private let inner: InMemoryTokenStore
    private let keychain: Keychain
    private let life: Life
    let isUnreadable: Bool

    final class Keychain: Sendable {
        /// The pair and the key of its sign-in, written together.
        let item = Mutex<(pair: SessionTokens?, key: String)>(
            (SessionTokens(accessToken: "a1", refreshToken: "a-r"), "first"))
        /// The next runs cannot read it.
        let locked = Mutex(false)
    }

    init(_ keychain: Keychain, life: Life) {
        let item = keychain.item.withLock { $0 }
        isUnreadable = keychain.locked.withLock { $0 }
        inner = InMemoryTokenStore(isUnreadable ? nil : item.pair, key: isUnreadable ? "" : item.key)
        (self.keychain, self.life) = (keychain, life)
    }

    var session: StoredSession? { inner.session }
    func isOver(_ key: String) -> Bool {
        inner.session?.key != key && keychain.item.withLock { $0.pair == nil || $0.key != key }
    }
    func save(_ tokens: SessionTokens?) {
        inner.save(tokens)
        if life.step() { keychain.item.withLock { $0 = (tokens, inner.session?.key ?? "") } }
    }
    func rotate(from refreshToken: String, to tokens: SessionTokens?) -> Bool {
        guard inner.rotate(from: refreshToken, to: tokens) else { return false }
        if life.step() { keychain.item.withLock { $0.pair = tokens } }
        return true
    }
}

/// The server's messages in all channels. A token `a…` is Ada's, `b…` is Grace's.
actor OutboxServer {
    struct Row: Sendable, Equatable {
        let seq: Int
        let channel: String
        let author: String
        let key: String
        let body: String
        var files: [String] = []
        var createdAt = "2026-12-10T10:00:00.000Z"
    }

    enum Fault: Sendable, CaseIterable { case unavailable, offline, cancelled, answerLost, cancelledAfter, limited, refused, invalid, unknownCode }

    private(set) var rows: [Row] = []
    /// Every message request that arrived.
    private(set) var posts: [(author: String, channel: String, key: String, body: String)] = []
    /// A reply in a thread (UL-1045). `seq` is its number there.
    struct Reply: Sendable, Equatable {
        let seq: Int
        let channel: String
        let root: String
        let author: String
        let key: String
        let body: String
    }
    private(set) var replies: [Reply] = []
    /// Every reply request that arrived.
    private(set) var replyPosts: [(author: String, channel: String, root: String, key: String, body: String)] = []
    /// Taken by the reply requests only, before anything else.
    private var replyFaults: [Fault] = []
    /// The same with this very answer.
    private var replyAnswers: [(Int, String)] = []
    /// Pages of threads asked for.
    private(set) var threadReads = 0
    /// `attachmentIds` of every message request (UL-614), nil when it named none.
    private(set) var postedFiles: [[String]?] = []
    /// Ids given out by `upload-url`, in order.
    private(set) var issuedFiles: [String] = []
    /// Files that no message may carry any more.
    private var sweptFiles: Set<String> = []
    private(set) var mostAtOnce = 0
    private var atOnce = 0
    /// The most message requests of one channel out at once.
    private(set) var mostAtOnceInAChannel = 0
    private var atOnceIn: [String: Int] = [:]
    /// Channels the user cannot read, lists do not name and nobody can write to.
    private(set) var closed: Set<String> = []
    private var sealed: Set<String> = []
    private var faults: [Fault] = []
    /// Taken before `faults` by the requests of that channel only.
    private var channelFaults: [String: [Fault]] = [:]
    private var profileFails = false
    /// Message pages asked for with `afterSeq`, and whether they fail.
    private(set) var searches = 0
    private var searchFails = false
    /// nil: in every channel.
    private var searchFailsOnly: String?
    /// No page of this channel arrives.
    private var unreachable: String?
    private var logoutHeld = false
    /// The access token the next sign-in gives instead of `a1` or `b1`.
    private var accessToken: String?
    private var held: [Flag] = []
    private var holding = false
    /// nil: `hold` holds every channel.
    private var holdOnly: String?
    /// Requests `hold` lets through before it holds.
    private var holdSkips = 0
    /// The next 429 travels until `release`, like a held answer.
    private var holdingLimit = false
    /// What a 429 says about the wait: in the body, and in `Retry-After`.
    private(set) var limitWait: (body: String, header: String?) = (#","retryAfterMs":5000"#, "5")
    /// `Retry-After` of the other errors, by status.
    private(set) var retryAfter: [Int: String] = [:]
    /// Messages accepted before the send limit answers 429; a pause of the sender renews it.
    private var allowance = Int.max

    /// How the next leaves go (UL-945).
    enum Leave: Sendable, CaseIterable { case accepted, notFound, answerLost, neverArrived, refused }
    private var leave = Leave.accepted
    private(set) var leaves = 0
    private var hasGroup = false
    private var archived: Set<String> = []
    private var listFails = false
    private var hasDirect = false
    private var conversationsFail = false
    private var detailFails = false
    /// What a question about a lost channel gets instead of its true answer.
    private var reading: (Int, String)?
    /// The questions whether a channel is lost, in order.
    private(set) var reads: [String] = []
    /// The send requests of the device, by message.
    struct Sends {
        /// That left it, also those that have not come here yet.
        var left: [String: Int] = [:]
        /// Without an answer on the device.
        var open: [String: Int] = [:]
    }
    let sends = Mutex(Sends())
    private var gates: [(part: String, arrived: Flag, release: Flag)] = []

    func makeGroup() { hasGroup = true }
    func makeDirect() { hasDirect = true }
    /// Not in the list any more, though still open to the reader.
    func unlistDirect() { hasDirect = false }
    /// The same for a channel of a project.
    private var unlisted: Set<String> = []
    func list(_ channel: String, _ isListed: Bool) { if isListed { unlisted.remove(channel) } else { unlisted.insert(channel) } }
    func failConversations(_ fails: Bool) { conversationsFail = fails }
    func leave(_ how: Leave) { leave = how }
    func archive(_ channel: String) { archived.insert(channel) }
    func failLists(_ fails: Bool) { listFails = fails }
    func failDetail(_ fails: Bool) { detailFails = fails }
    func answerReads(_ answer: (Int, String)?) { reading = answer }
    /// The next request whose path contains [part], or is it when that ends with "$", is answered from the state of
    /// now, and the answer travels until it is released.
    func gate(_ part: String) -> (arrived: Flag, release: Flag) {
        let gate = (arrived: Flag(), release: Flag())
        gates.append((part, gate.arrived, gate.release))
        return gate
    }

    var isHolding: Bool { !held.isEmpty }
    func fail(_ faults: Fault...) { self.faults += faults }
    func fail(_ faults: [Fault]) { self.faults += faults }
    func fail(_ faults: [Fault], in channel: String) { channelFaults[channel, default: []] += faults }
    func failReplies(_ faults: [Fault]) { replyFaults += faults }
    func answerReply(_ status: Int, _ code: String) {
        replyAnswers.append((status, #"{"statusCode":\#(status),"code":"\#(code)","message":"no"}"#))
    }
    func heal() { faults = []; channelFaults = [:]; allowance = .max; replyFaults = []; replyAnswers = [] }
    /// [body]: the fields after `message`, e.g. `,"retryAfterMs":60000`.
    func limit(body: String, header: String?) { limitWait = (body, header) }
    func retryAfter(_ header: String, on status: Int) { retryAfter[status] = header }
    func failProfile(_ fails: Bool) { profileFails = fails }
    func failSearch(_ fails: Bool, only channel: String? = nil) { (searchFails, searchFailsOnly) = (fails, channel) }
    func cutOff(_ channel: String) { unreachable = channel }
    /// Until `release`.
    func holdLogout() { logoutHeld = true }
    func give(accessToken: String) { self.accessToken = accessToken }
    func allow(_ count: Int) { allowance = count }
    func close(_ channel: String) { closed.insert(channel.lowercased()) }
    func open(_ channel: String) { closed.remove(channel.lowercased()) }
    /// The app may write an id either way.
    private func isClosed(_ channel: String) -> Bool {
        closed.contains(channel.lowercased()) || refusedWorkspaces.contains(Self.home(of: channel))
    }
    /// Workspaces the reader is out of (UL-1099): they are not found, and neither is any channel of them.
    private var refusedWorkspaces: Set<String> = []
    func refuse(_ workspace: String) { refusedWorkspaces.insert(workspace) }
    func admit(_ workspace: String) { refusedWorkspaces.remove(workspace) }
    func isRefused(_ workspace: String) -> Bool { refusedWorkspaces.contains(workspace) }
    static func home(of channel: String) -> String { World.channels[channel.lowercased()] ?? "team" }
    /// Message and reply requests that came for a refused workspace.
    var strayPosts: Int { strays.count }
    /// Their keys.
    private(set) var strays: [String] = []
    /// Every request, in order.
    private(set) var lines: [String] = []
    /// The answers about a whole workspace: the number of the request, the workspace, the list, and whether it was refused.
    private var words: [(line: Int, workspace: String, list: String, isRefusal: Bool)] = []
    /// The number of the first request after [line] that says so: a refusal, or the last of three lists that came.
    func word(on workspace: String, isRefusal: Bool, after line: Int) -> Int? {
        let said = words.filter { $0.workspace == workspace && $0.line > line && $0.isRefusal == isRefusal }
        if isRefusal { return said.first?.line }
        let lists = ["projects", "direct-messages", "group-conversations"].map { list in said.first { $0.list == list }?.line }
        return lists.contains(nil) ? nil : lists.compactMap { $0 }.min()
    }
    /// The next answers to the requests whose line contains the part, before anything else; `always` stay.
    private var stubs: [(part: String, answer: (Int, String), always: Bool)] = []
    func stub(_ part: String, _ status: Int, _ body: String, always: Bool = false) { stubs.append((part, (status, body), always)) }
    static let cancelled = -1
    static let offline = -2
    func unstub() { stubs = [] }
    /// One message is found and none is saved, in every workspace that lets the reader in.
    func answerSearches() { searchesAnswered = true }
    private var searchesAnswered = false
    /// Still in the lists, though its messages are refused.
    func refuseMessages(_ refuse: Bool, of channel: String) { if refuse { sealed.insert(channel) } else { sealed.remove(channel) } }
    /// Message requests from now on are handled, and their answers travel until `release`.
    func hold(only channel: String? = nil, after skips: Int = 0) { (holding, holdOnly, holdSkips) = (true, channel, skips) }
    func holdLimit() { holdingLimit = true }
    func release() async {
        (holding, holdOnly, holdingLimit) = (false, nil, false)
        for flag in held { await flag.raise() }
        held = []
    }
    func post(
        _ body: String, in channel: String = World.general, by author: String = World.grace, key: String? = nil,
        files: [String] = [], createdAt: String = "2026-12-10T10:00:00.000Z"
    ) {
        let seq = rows.count { $0.channel == channel } + 1
        rows.append(
            Row(seq: seq, channel: channel, author: author, key: key ?? ClientMessageID.make(), body: body, files: files,
                createdAt: createdAt))
    }
    func sweepFiles() { sweptFiles = Set(issuedFiles) }
    func rows(in channel: String) -> [Row] { rows.filter { $0.channel == channel } }
    func bodies(in channel: String = World.general) -> [String] { rows(in: channel).map(\.body) }

    static func wire(_ row: Row) -> String {
        let body = String(decoding: try! JSONEncoder().encode(row.body), as: UTF8.self)
        let id = row.channel.suffix(2) + String(format: "%010d", row.seq)
        let files = row.files.map {
            #"{"fileId":"\#($0)","name":"stored.txt","mime":"text/plain","size":5,"status":"READY","width":null,"height":null}"#
        }.joined(separator: ",")
        return #"{"attachments":[\#(files)],"id":"0190f5c4-0000-7000-9000-\#(id)","seq":"\#(row.seq)","channelId":"\#(row.channel)","authorId":"\#(row.author)","clientMsgId":"\#(row.key)","body":\#(body),"createdAt":"\#(row.createdAt)","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}"#
    }

    private var limited: (Int, String) { (429, #"{"statusCode":429,"message":"Too many"\#(limitWait.body)}"#) }

    func event(_ row: Row) -> SocketEvent { SocketEvent(payload: #"["message:new",{"message":\#(Self.wire(row))}]"#)! }

    /// Until `release`.
    private func wait() async {
        let flag = Flag()
        held.append(flag)
        await flag.untilRaised()
    }

    private static let missing = (404, #"{"statusCode":404,"code":"channel.not_found","message":"Not found"}"#)
    private static let unavailable = (503, #"{"statusCode":503,"message":"Unavailable"}"#)

    private var asked = 0

    func send(_ method: String, _ path: String, _ token: String?, _ body: Data) async throws -> (Int, String) {
        asked += 1
        stopAtCap(asked, limit: 20_000)
        guard let index = gates.firstIndex(where: { path.contains($0.part) || path + "$" == $0.part }) else {
            return try await answer(method, path, token, body)
        }
        let gate = gates.remove(at: index)
        let answer: Result<(Int, String), any Error>
        do { answer = .success(try await self.answer(method, path, token, body)) } catch { answer = .failure(error) }
        await gate.arrived.raise()
        await gate.release.untilRaised()
        return try answer.get()
    }

    private func leaveGroup(_ channel: String) throws -> (Int, String) {
        leaves += 1
        switch leave {
        case .refused: return (403, #"{"statusCode":403,"code":"access.forbidden","message":"No"}"#)
        case .neverArrived: throw URLError(.timedOut)
        case .notFound:
            close(channel)
            return Self.missing
        case .accepted, .answerLost:
            close(channel)
            if leave == .answerLost { throw URLError(.timedOut) }
            return (204, "")
        }
    }

    private func answer(_ method: String, _ path: String, _ token: String?, _ body: Data) async throws -> (Int, String) {
        let line = "\(method) \(path)"
        lines.append(line)
        if let index = stubs.firstIndex(where: { line.contains($0.part) || line + "$" == $0.part }) {
            let answer = stubs[index].always ? stubs[index].answer : stubs.remove(at: index).answer
            // The screen that waited has gone.
            if answer.0 == Self.cancelled { throw URLError(.cancelled) }
            if answer.0 == Self.offline { throw URLError(.notConnectedToInternet) }
            return answer
        }
        let author = token?.hasPrefix("Bearer b") == true ? World.grace : World.ada
        let parts = path.split(separator: "?")[0].split(separator: "/").map(String.init)
        if parts.count == 4, method == "GET", !refusedWorkspaces.contains(parts[2]) {
            words.append((lines.count, parts[2], parts[3], false))
        }
        switch parts.dropFirst().first {
        case "workspaces" where parts.count > 2 && refusedWorkspaces.contains(parts[2]):
            words.append((lines.count, parts[2], parts.last!, true))
            return (404, #"{"statusCode":404,"code":"workspace.not_found","message":"Not found"}"#)
        case "workspaces" where parts.count == 3 && method == "GET":
            return (200, #"{"id":"0190f5c4-0000-7000-8000-0000000000f1","name":"\#(parts[2])","slug":"\#(parts[2])","role":"MEMBER","canCreateProject":false}"#)
        case "auth" where path.hasSuffix("/login"):
            let letter = String(decoding: body, as: UTF8.self).contains("grace") ? "b" : "a"
            return (200, #"{"accessToken":"\#(accessToken ?? letter + "1")","refreshToken":"\#(letter)\#(UUID().uuidString)"}"#)
        case "auth" where path.hasSuffix("/logout") && logoutHeld:
            logoutHeld = false
            await wait()
            return (200, "{}")
        case "auth" where path.hasSuffix("/me"):
            if profileFails { return Self.unavailable }
            return (200, meBody.replacingOccurrences(of: World.ada, with: author))
        case "invites": return (200, #"{"workspaceSlug":"team","outcome":"joined"}"#)
        case "files" where parts.last == "upload-url":
            struct Request: Decodable { let channelId: String; let name: String; let mime: String; let size: Int }
            let request = try JSONDecoder().decode(Request.self, from: body)
            if isClosed(request.channelId) { return Self.missing }
            let id = "0190f5c4-0000-7000-8000-" + String(format: "%012d", issuedFiles.count + 1)
            issuedFiles.append(id)
            return (201, UploadAnswers.issued(id, name: request.name, mime: request.mime, size: request.size))
        case "files" where parts.last == "complete":
            return (200, UploadAnswers.file(parts[2]))
        case "channels" where parts.last == "messages":
            let channel = parts[2]
            if method == "POST" { return try await create(channel, author, body) }
            if path.hasSuffix("?limit=1") { reads.append(channel) }
            if unreachable == channel { throw URLError(.notConnectedToInternet) }
            if path.hasSuffix("?limit=1"), let reading { return reading }
            if isClosed(channel) || sealed.contains(channel) { return Self.missing }
            if path.contains("afterSeq=") {
                searches += 1
                if searchFails, searchFailsOnly ?? channel == channel { return Self.unavailable }
            }
            if searchFails, path.hasSuffix("?limit=1") { return Self.unavailable }
            return (200, page(channel, path))
        case "channels" where parts.count == 6 && parts[5] == "replies":
            if method == "POST" { return try await reply(parts[2], parts[4], author, body) }
            threadReads += 1
            if isClosed(parts[2]) { return Self.missing }
            return (200, threadPage(parts[2], parts[4], path))
        // The pins, the saved ones, the people: every other read inside a closed channel is refused as well.
        case "channels" where method == "GET" && parts.count > 3 && isClosed(parts[2]): return Self.missing
        case "workspaces" where method == "GET" && parts.count > 5 && parts[3] == "channels" && isClosed(parts[4]):
            return Self.missing
        case "workspaces" where parts.last == "leave": return try leaveGroup(parts[4])
        case "workspaces" where parts.count == 5 && parts[3] == "channels":
            if detailFails { return Self.unavailable }
            if isClosed(parts[4]) { return Self.missing }
            return (200, #"{"id":"\#(parts[4])","name":"","description":"","type":"GROUP","archivedAt":null,"canManageChannel":false,"groupParticipants":[]}"#)
        case "workspaces" where searchesAnswered && parts.last == "saved-messages":
            return (200, #"{"items":[],"nextCursor":null}"#)
        case "workspaces" where searchesAnswered && parts.count == 5 && parts[3] == "search":
            return (200, #"{"items":[{"id":"0190f5c4-0000-7000-9000-c10000000001","seq":"1","channel":{"id":"\#(World.general)","name":"general","type":"PUBLIC","projectKey":"BE"},"author":{"id":"\#(World.grace)","name":"Grace"},"createdAt":"2026-12-10T10:00:00.000Z","editedAt":null,"text":"secret","fragments":[]}],"nextCursor":null,"approximate":false}"#)
        case "workspaces" where parts.count == 4 && parts.last == "members":
            return (200, #"[{"userId":"\#(World.grace)","name":"Grace","role":"MEMBER"}]"#)
        case "workspaces" where parts.last == "direct-messages" && method == "POST":
            return (200, #"{"channelId":"\#(World.direct)"}"#)
        case "workspaces" where parts.last == "direct-messages" || parts.last == "group-conversations" && conversationsFail:
            if conversationsFail { return Self.unavailable }
            guard parts[2] == "team", hasDirect, !isClosed(World.direct) else { return (200, "[]") }
            return (200, #"[{"channelId":"\#(World.direct)","peer":{"userId":"\#(World.grace)","name":"Grace","active":true},"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
        case "workspaces" where parts.last == "group-conversations" && parts[2] == "team" && hasGroup && !isClosed(World.group):
            return (200, #"[{"channelId":"\#(World.group)","participants":[{"userId":"\#(World.grace)","name":"Grace","active":true}],"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#)
        case "workspaces" where parts.last == "projects" && listFails: return Self.unavailable
        case "workspaces" where parts.last == "projects":
            return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
        case "workspaces" where path.hasSuffix("/projects/BE/channels"):
            let listed = World.channels.filter { $0.value == parts[2] && !isClosed($0.key) && !unlisted.contains($0.key) }.keys.sorted()
            let channels = listed.map {
                #"{"id":"\#($0)","name":"general","description":"","type":"PUBLIC","archivedAt":\#(archived.contains($0) ? #""2026-12-10T10:00:00.000Z""# : "null"),"lastReadSeq":"0","unreadCount":0,"mentionCount":0}"#
            }
            return (200, "[\(channels.joined(separator: ","))]")
        case "workspaces" where parts.last != "members": return (200, "[]")
        default: return parts.last == "members" ? (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#) : (200, "{}")
        }
    }

    /// Fifty a page, as the app asks; `aroundSeq` gives that one row, a window inside the history.
    private func page(_ channel: String, _ path: String) -> String {
        let all = rows(in: channel)
        func number(_ name: String) -> Int? {
            path.components(separatedBy: name + "=").dropFirst().first.flatMap { Int($0.prefix { $0.isNumber }) }
        }
        var (shown, more, after) = (Array(all.suffix(50)), all.count > 50, "")
        if let around = number("aroundSeq") {
            (shown, more) = (all.filter { $0.seq == around }, around > 1)
            after = #","hasMoreAfter":\#(around < all.count)"#
        } else if let from = number("afterSeq") {
            let found = all.filter { $0.seq > from }
            (shown, more) = (Array(found.prefix(50)), found.count > 50)
        }
        return #"{"messages":[\#(shown.map(Self.wire).joined(separator: ","))],"hasMore":\#(more)\#(after)}"#
    }

    static func wire(_ reply: Reply) -> String {
        let body = String(decoding: try! JSONEncoder().encode(reply.body), as: UTF8.self)
        let id = reply.root.suffix(4) + String(format: "%08d", reply.seq)
        return #"{"id":"0190f5c4-0000-7000-a000-\#(id)","parentId":"\#(reply.root)","threadSeq":\#(reply.seq),"channelId":"\#(reply.channel)","authorId":"\#(reply.author)","clientMsgId":"\#(reply.key)","body":\#(body),"createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false,"tasks":[]}"#
    }

    func event(_ reply: Reply) -> SocketEvent {
        let thread = #"{"replyCount":\#(reply.seq),"lastReplyAt":"2026-12-10T11:00:00.000Z","recentReplierIds":["\#(reply.author)"]}"#
        return SocketEvent(payload: #"["thread:reply:new",{"reply":\#(Self.wire(reply)),"thread":\#(thread)}]"#)!
    }

    /// Every message and reply request that arrived.
    var allPosts: [(author: String, channel: String, root: String?, key: String, body: String)] {
        posts.map { ($0.author, $0.channel, nil, $0.key, $0.body) }
            + replyPosts.map { ($0.author, $0.channel, $0.root, $0.key, $0.body) }
    }
    /// The keys of all it has, in the order they came.
    var storedKeys: [String] { rows.map(\.key) + replies.map(\.key) }

    func replies(to root: String) -> [Reply] { replies.filter { $0.root == root } }

    /// Any id is a root here.
    private func threadPage(_ channel: String, _ root: String, _ path: String) -> String {
        func number(_ name: String) -> Int? {
            path.components(separatedBy: name + "=").dropFirst().first.flatMap { Int($0.prefix { $0.isNumber }) }
        }
        let all = replies.filter { $0.channel == channel && $0.root == root }
        let rest = all.filter { $0.seq > number("afterThreadSeq") ?? 0 }
        let page = rest.prefix(number("limit") ?? 50)
        let head = #"{"id":"\#(root)","seq":"1","channelId":"\#(channel)","authorId":"\#(World.grace)","clientMsgId":"\#(root)","body":"root","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}"#
        return #"{"root":\#(head),"replies":[\#(page.map(Self.wire).joined(separator: ","))],"hasMore":\#(rest.count > page.count)}"#
    }

    /// As the api: a key the author has used is answered with what is stored under it, before anything else.
    private func reply(_ channel: String, _ root: String, _ author: String, _ body: Data) async throws -> (Int, String) {
        struct Request: Decodable { let clientMsgId: String; let body: String }
        let request = try JSONDecoder().decode(Request.self, from: body)
        replyPosts.append((author, channel, root, request.clientMsgId, request.body))
        if refusedWorkspaces.contains(Self.home(of: channel)) { strays.append(request.clientMsgId) }
        if !replyAnswers.isEmpty { return replyAnswers.removeFirst() }
        let fault = replyFaults.isEmpty ? nil : replyFaults.removeFirst()
        switch fault {
        case .unavailable?: return Self.unavailable
        case .offline?: throw URLError(.notConnectedToInternet)
        case .cancelled?: throw CancellationError()
        case .refused?, .invalid?, .unknownCode?:
            return (403, #"{"statusCode":403,"code":"message.send_forbidden","message":"no"}"#)
        case .limited?: return limited
        case .answerLost?, .cancelledAfter?, nil: break
        }
        if isClosed(channel) || sealed.contains(channel) { return Self.missing }
        if rows.contains(where: { $0.key == request.clientMsgId && $0.author == author }) {
            return (409, #"{"statusCode":409,"code":"message.client_msg_id_reused","message":"no"}"#)
        }
        let known = replies.first { $0.key == request.clientMsgId && $0.author == author }
        let stored = known ?? Reply(
            seq: replies(to: root).count + 1, channel: channel, root: root, author: author, key: request.clientMsgId,
            body: request.body)
        if known == nil { replies.append(stored) }
        if holding, holdOnly == nil || holdOnly == channel {
            if holdSkips > 0 { holdSkips -= 1 } else { await wait() }
        }
        if fault == .answerLost { return Self.unavailable }
        if fault == .cancelledAfter { throw CancellationError() }
        return (201, Self.wire(stored))
    }

    private func create(_ channel: String, _ author: String, _ body: Data) async throws -> (Int, String) {
        struct Request: Decodable { let clientMsgId: String; let body: String; let attachmentIds: [String]? }
        let request = try JSONDecoder().decode(Request.self, from: body)
        posts.append((author, channel, request.clientMsgId, request.body))
        if refusedWorkspaces.contains(Self.home(of: channel)) { strays.append(request.clientMsgId) }
        postedFiles.append(request.attachmentIds)
        atOnce += 1
        mostAtOnce = max(mostAtOnce, atOnce)
        atOnceIn[channel, default: 0] += 1
        mostAtOnceInAChannel = max(mostAtOnceInAChannel, atOnceIn[channel]!)
        defer {
            atOnce -= 1
            atOnceIn[channel]! -= 1
        }
        // Long enough for another request to overlap, if there is one.
        try? await Task.sleep(for: .microseconds(200))
        let fault: Fault? =
            if channelFaults[channel]?.isEmpty == false { channelFaults[channel]!.removeFirst() } else if faults.isEmpty {
                nil
            } else { faults.removeFirst() }
        switch fault {
        case .unavailable?: return Self.unavailable
        case .offline?: throw URLError(.notConnectedToInternet)
        case .cancelled?: throw CancellationError()
        case .refused?: return (400, #"{"statusCode":400,"message":"Bad request"}"#)
        case .invalid?:
            return (400, #"{"statusCode":400,"code":"validation.failed","message":"Validation failed","issues":[{"path":"body","code":"validation.too_long"}]}"#)
        case .unknownCode?: return (400, #"{"statusCode":400,"code":"message.something_new","message":"x"}"#)
        case .limited?:
            if holdingLimit {
                holdingLimit = false
                await wait()
            }
            return limited
        case .answerLost?, .cancelledAfter?, nil: break
        }
        if isClosed(channel) || sealed.contains(channel) { return Self.missing }
        let known = rows.first { $0.key == request.clientMsgId && $0.author == author }
        if known == nil {
            guard allowance > 0 else { return limited }
            if !sweptFiles.isDisjoint(with: request.attachmentIds ?? []) {
                return (400, #"{"statusCode":400,"message":"Bad request","code":"message.attachment_invalid"}"#)
            }
            allowance -= allowance == .max ? 0 : 1
            post(request.body, in: channel, by: author, key: request.clientMsgId, files: request.attachmentIds ?? [])
        }
        let row = known ?? rows[rows.count - 1]
        if holding, holdOnly == nil || holdOnly == channel {
            if holdSkips > 0 { holdSkips -= 1 } else { await wait() }
        }
        if fault == .answerLost { return Self.unavailable }
        if fault == .cancelledAfter { throw CancellationError() }
        return row.channel == channel ? (201, Self.wire(row)) : (409, #"{"statusCode":409,"message":"Conflict"}"#)
    }
}

private struct LifeTransport: ClientTransport {
    let server: OutboxServer
    let life: Life

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        // As the real one: nothing leaves for a task that is cancelled.
        try Task.checkCancellation()
        var data = Data()
        if let body { data = try await Data(collecting: body, upTo: 1 << 20) }
        // Two steps of their own: the request leaves, the answer comes. The rest only reads.
        let counted = [Operations.MessagesCreate.id, Operations.ThreadsCreate.id].contains(operationID)
        struct Sent: Decodable { let clientMsgId: String }
        let key = counted ? try JSONDecoder().decode(Sent.self, from: data).clientMsgId : ""
        // Counted with its step, so that once a run is over the count has all it sent and nothing else.
        let leaves = counted ? server.sends.withLock { sends in
            guard life.step() else { return false }
            sends.left[key, default: 0] += 1
            sends.open[key, default: 0] += 1
            return true
        } : !life.over
        guard leaves else { throw URLError(.networkConnectionLost) }
        defer { if counted { server.sends.withLock { $0.open[key]! -= 1 } } }
        let (status, answer) = try await server.send(
            request.method.rawValue, request.path ?? "", request.headerFields[.authorization], data)
        guard counted ? life.step() : !life.over else { throw URLError(.networkConnectionLost) }
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        if status == 429 { response.headerFields[.retryAfter] = await server.limitWait.header }
        if let header = await server.retryAfter[status] { response.headerFields[.retryAfter] = header }
        return (response, HTTPBody(Data(answer.utf8)))
    }
}

/// The device: its files, its Keychain, and the app running on it, wired as in AppModel.
@MainActor
final class Device {
    @MainActor
    final class Run {
        let life: Life
        let storage: DeviceStorage
        let drafts: DeviceDrafts
        let tokens: DeviceTokens
        let session: SessionStore
        let directory: ChannelDirectory
        let realtime: RealtimeStore
        let api: SessionClient
        var client: Client { api.current }

        fileprivate init(_ device: Device, stepsLeft: Int?) {
            life = Life(stepsLeft: stepsLeft)
            storage = DeviceStorage(device.directory, life: life, chaos: device.chaos)
            storage.faults.withLock { $0 = device.startFaults }
            drafts = DeviceDrafts(device.draftsDirectory, life: life)
            drafts.faults.withLock { $0 = device.startDraftFaults }
            tokens = DeviceTokens(device.keychain, life: life)
            let api: SessionClient = AppCoreTests.client(LifeTransport(server: device.server, life: life), tokens)
            self.api = api
            let session = SessionStore(client: api, tokens: tokens, outboxStorage: storage, draftStorage: drafts, uploadsRoot: device.uploadsRoot, defaults: InMemoryDefaults(), clock: device.clock)
            self.session = session
            directory = ChannelDirectory(
                client: api, outbox: { session.outbox },
                uploads: UploadSupport(root: device.uploadsRoot, network: device.uploadNetwork), clock: device.clock)
            session.onProfile = { [weak directory] in directory?.askAboutLostChannels() }
            realtime = RealtimeStore(
                apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
                account: ProfileReload(session: session), currentUserID: { session.user?.id },
                token: { nil }, refreshToken: {})
        }

        func feed(_ channel: String = World.general) -> MessageFeed {
            directory.feed(for: channel, authorID: session.user?.id ?? "")!
        }
        /// The unsent replies to [root], opened or not.
        func replies(_ channel: String = World.general, to root: String = World.root) -> [FeedMessage] {
            session.outbox?.threadComposers[channel]?[root]?.unsent ?? []
        }
        /// The unsent messages and replies of the channel; nil is the channel itself.
        func everything(_ channel: String) -> [(root: String?, message: FeedMessage)] {
            unsent(channel).map { (nil, $0) }
                + World.roots.flatMap { root in replies(channel, to: root).map { (root, $0) } }
        }
        /// Not the replies that wait for the lists of their workspace.
        func isSending(in channel: String) -> Bool {
            let threads = (session.outbox?.threadComposers[channel] ?? [:]).values
            return (unsent(channel) + threads.filter { !$0.isWaiting }.flatMap(\.unsent)).contains { $0.delivery == .sending }
        }
        /// The composer of the thread. Without a screen: that one's read would confirm what the server has.
        func thread(_ channel: String = World.general, _ root: String = World.root) -> ThreadComposer {
            let feed = feed(channel)
            session.outbox?.openComposer(of: root, in: feed)
            return feed.threadComposers[root]!
        }
        func reply(
            _ text: String, in channel: String = World.general, to root: String = World.root, anyway: Bool = false
        ) -> MessageFeed.SendOutcome {
            let thread = thread(channel, root)
            thread.draft = text
            return directory.sendReply(of: thread, in: feed(channel), evenIfNotStored: anyway ? thread.reviewedDraft : nil)
        }
        func unsent(_ channel: String = World.general) -> [FeedMessage] { session.outbox?.messages(in: channel) ?? [] }
        /// As RootView does once the sign-in screen shows.
        func signedOut() { directory.reset() }
        func signOut() async {
            await endSession(forced: false)
            signedOut()
        }
        /// The session is over, and its screens are still there. Forced: the server refused the refresh
        /// token, so the pair goes first and the stores hear of it later.
        func endSession(forced: Bool) async {
            guard forced else { return await session.signOut() }
            _ = tokens.rotate(from: tokens.tokens?.refreshToken ?? "", to: nil)
            session.sessionEnded()
        }
        func forceOut() async {
            await endSession(forced: true)
            signedOut()
        }
        func signIn(_ name: String) async { _ = await session.signIn(email: "\(name)@example.com", password: "pw") }
    }

    let server = OutboxServer()
    let clock = ManualClock()
    let keychain = DeviceTokens.Keychain()
    /// With a space, as "Application Support" on a device.
    nonisolated let directory = FileManager.default.temporaryDirectory.appending(path: "outbox \(UUID().uuidString)")
    nonisolated let draftsDirectory = FileManager.default.temporaryDirectory.appending(path: "drafts \(UUID().uuidString)")
    nonisolated let uploadsRoot = FileManager.default.temporaryDirectory.appending(path: "uploads \(UUID().uuidString)")
    let uploadNetwork = FakeUploadNetwork()
    /// Of the storage of the next runs, from its first access.
    var chaos: DeviceStorage.Chaos?
    /// Of the storage of the next run, from its first access.
    var startFaults = DeviceStorage.Faults()
    var startDraftFaults = DeviceDrafts.Faults()
    private(set) var app: Run!

    init() { app = Run(self, stepsLeft: nil) }

    deinit {
        try? FileManager.default.removeItem(at: directory)
        try? FileManager.default.removeItem(at: draftsDirectory)
        try? FileManager.default.removeItem(at: uploadsRoot)
    }

    /// Ada signed in, the workspace open.
    static func started(workspace: String = "team") async -> Device {
        let device = Device()
        await device.open(workspace)
        return device
    }

    /// As a start does once online.
    func open(_ workspace: String = "team") async {
        await app.session.refreshProfile()
        await app.directory.load(workspace: workspace)
    }

    /// The process dies, and the app starts again over the same files and Keychain. No time passes for the stored
    /// waits, however slow the machine is. Without [keepsWaits] they are left as they are on the device, for a test
    /// about the time while the app is closed.
    func restart(
        workspace: String = "team", stepsLeft: Int? = nil, online: Bool = true, keepsWaits: Bool = true
    ) async {
        app.life.end()
        if keepsWaits { keepStoredWaits() }
        app = Run(self, stepsLeft: stepsLeft)
        if online { await open(workspace) }
    }

    /// They are in the phone's time, which `clock` does not move. As if written an hour later: a start waits no
    /// longer than was left at `savedAt`. Half a second is gone, so that a wait is never a little longer than the
    /// server said: the two times of a record are taken one after the other.
    private func keepStoredWaits() {
        func later(_ date: Date) -> Date { date.addingTimeInterval(3_600) }
        let files = OutboxFiles(directory: directory)
        for var record in files.scan().records where record.savedAt != nil {
            record.retryAt = record.retryAt.map(later)
            record.serverUntil = record.serverUntil.map(later)
            record.savedAt = record.savedAt.map { later($0.addingTimeInterval(0.5)) }
            try? files.save(record)
        }
        guard let limit = files.loadLimit(), let savedAt = limit.savedAt else { return }
        try? files.saveLimit(
            SendLimit(
                signIn: limit.signIn, until: later(limit.until), channels: limit.channels?.mapValues(later),
                savedAt: later(savedAt.addingTimeInterval(0.5))))
    }

    var files: [StoredMessage] {
        OutboxFiles(directory: directory).load().sorted { $0.createdAt < $1.createdAt }
    }

    /// What is told of lost channels (UL-1105).
    var told: [String] { app.session.outbox?.lost.shown.map(\.text) ?? [] }
    /// As if the device had lost a channel before UL-1105.
    func forgetTold() { try? app.storage.files.saveLost(StoredLostTexts(accountId: World.ada, texts: [])) }

    /// The texts on the device, whoever wrote them.
    var drafts: [String] { DraftFiles(directory: draftsDirectory).scan().records.map(\.text).filter { !$0.isEmpty }.sorted() }

    /// Until nothing is on its way, except answers the server holds. Pauses pass at once.
    func settle() async {
        for _ in 0..<20_000 {
            let waits = World.channels.keys.contains { app.isSending(in: $0) }
            if !waits || app.life.over { return }
            if await server.isHolding { return }
            if clock.waiting > 0 {
                await server.allow(5)
                clock.advance(by: .seconds(5))
            }
            try? await Task.sleep(for: .microseconds(200))
        }
    }
}

extension MessageFeed.SendOutcome {
    var id: String? { if case .queued(let id) = self { id } else { nil } }
}
