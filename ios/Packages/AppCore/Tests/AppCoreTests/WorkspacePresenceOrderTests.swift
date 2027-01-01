import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

/// Holds every presence read until the test answers it; lists are empty.
private actor Snapshots: ClientTransport {
    private(set) var asked = 0
    private var waiting: [Int: CheckedContinuation<(Int, String), Never>] = [:]

    func answer(_ index: Int, _ status: Int, _ ids: Set<String> = []) {
        let list = ids.sorted().map { "\"\($0)\"" }.joined(separator: ",")
        waiting.removeValue(forKey: index)?.resume(returning: (status, #"{"onlineUserIds":[\#(list)]}"#))
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        var (status, text) = (200, "[]")
        if request.path?.hasSuffix("/presence") == true {
            let index = asked
            asked += 1
            (status, text) = await withCheckedContinuation { waiting[index] = $0 }
        }
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(asOfApi(status, text).utf8)))
    }
}

/// What must be known, worked out anew at every step from everything that was ever said and when it was asked for
/// or heard.
private struct Reference {
    struct Evidence {
        let id: String
        let isOnline: Bool
        let at: Int
        let isEvent: Bool
    }
    struct Read {
        let index: Int
        let askedAt: Int
        let isSecond: Bool
        /// A catch-up completed since it began.
        var sawRecovery = false
    }

    private(set) var time = 0
    var isLive = false
    private(set) var read: Read?
    private(set) var asked = 0
    private var evidence: [Evidence] = []
    private var snapshot: (ids: Set<String>, askedAt: Int)?
    private var admittedAt = 0
    private var refusedAt: Int?
    private var hasRetried = false

    mutating func tick() -> Int {
        time += 1
        return time
    }

    private func newest(_ id: String, after: Int) -> Evidence? {
        evidence.filter { $0.id == id && $0.at > after }.max { $0.at < $1.at }
    }

    func shown(of people: [String]) -> Set<String> {
        guard let snapshot else { return [] }
        return Set(people.filter { newest($0, after: snapshot.askedAt)?.isOnline ?? snapshot.ids.contains($0) })
    }

    mutating func ask(second: Bool = false, recovered: Bool = false) {
        read = Read(index: asked, askedAt: tick(), isSecond: second, sawRecovery: recovered)
        asked += 1
    }

    mutating func disconnect() { (isLive, snapshot, read, hasRetried) = (false, nil, nil, false) }

    mutating func recover() {
        if read != nil {
            read?.sawRecovery = true
        } else if snapshot == nil, refusedAt == nil, !hasRetried {
            hasRetried = true
            ask()
        }
    }

    mutating func hear(_ id: String, _ isOnline: Bool) {
        evidence.append(Evidence(id: id, isOnline: isOnline, at: tick(), isEvent: true))
    }

    mutating func listsRefused(_ askedAt: Int) {
        guard askedAt > admittedAt else { return }
        snapshot = nil
        if let read, read.askedAt < askedAt { self.read = nil }
        refusedAt = askedAt
    }

    mutating func listsLoaded(_ askedAt: Int, gone: [String]) {
        admittedAt = max(admittedAt, askedAt)
        evidence += gone.map { Evidence(id: $0, isOnline: false, at: askedAt, isEvent: false) }
        guard let refusedAt, refusedAt < askedAt else { return }
        self.refusedAt = nil
        if isLive, read == nil { ask() }
    }

    mutating func answered(_ status: Int, _ ids: Set<String>, people: [String]) {
        guard let read else { return }
        self.read = nil
        guard status == 200 else {
            snapshot = nil
            if status == 404 {
                refusedAt = read.askedAt
                if admittedAt > read.askedAt { ask() }
            } else if read.sawRecovery {
                recover()
            }
            return
        }
        admittedAt = max(admittedAt, read.askedAt)
        if !read.isSecond, people.contains(where: { newest($0, after: read.askedAt)?.isEvent == true }) {
            return ask(second: true, recovered: read.sawRecovery)
        }
        (snapshot, refusedAt) = ((ids, read.askedAt), nil)
    }
}

@MainActor
struct WorkspacePresenceOrderTests {
    /// Snapshots, lists and refusals answered in any order, events between them, and the connection coming and going.
    @Test(arguments: 0..<60) func whatWasAskedForLaterWins(seed: UInt64) async throws {
        var random = SeededRandom(mixing: seed)
        let people = ["a", "b", "c"].map { "00000000-0000-4000-8000-00000000000\($0)" }
        let server = Snapshots()
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(server, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let presence = try #require(directory.presence)
        var reference = Reference()
        /// The lists that are out: when each was asked for, there and here.
        var lists: [(app: Int, reference: Int)] = []

        for step in 0..<80 {
            switch Int.random(in: 0..<13, using: &random) {
            case 0 where reference.isLive:
                presence.disconnected()
                reference.disconnect()
            case 0...2 where !reference.isLive:
                presence.load()
                reference.isLive = true
                reference.ask()
            case 1...3:
                lists.append((SavedOrder.next(), reference.tick()))
            case 4...6 where !lists.isEmpty:
                let list = lists.remove(at: Int.random(in: 0..<lists.count, using: &random))
                if Int.random(in: 0..<4, using: &random) == 0 {
                    presence.listsRefused(askedAt: list.app)
                    reference.listsRefused(list.reference)
                } else {
                    let gone = people.filter { _ in Int.random(in: 0..<3, using: &random) == 0 }
                    presence.listsLoaded(gone: gone, askedAt: list.app, isLive: reference.isLive)
                    reference.listsLoaded(list.reference, gone: gone)
                }
            case 7...8:
                let (id, isOnline) = (people.randomElement(using: &random)!, Bool.random(using: &random))
                presence.apply(userID: id, isOnline: isOnline)
                reference.hear(id, isOnline)
            case 9 where reference.isLive:
                presence.retry()
                reference.recover()
            default:
                guard let read = reference.read else { continue }
                let status = [200, 200, 200, 404, 503].randomElement(using: &random)!
                let ids = Set(people.filter { _ in Bool.random(using: &random) })
                await server.answer(read.index, status, ids)
                reference.answered(status, ids, people: people)
            }
            let (asked, isOut) = (reference.asked, reference.read != nil)
            guard await eventually({
                let reads = await presence.isReading
                return await server.asked >= asked && reads == isOut
            }) else {
                Issue.record("seed \(seed), step \(step): the app and the reference read differently")
                return
            }
            #expect(await server.asked == asked, "seed \(seed), step \(step)")
            #expect(
                Set(people.filter(presence.isOnline)) == reference.shown(of: people), "seed \(seed), step \(step)")
        }
    }
}
