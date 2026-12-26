import Foundation
import Network
import Synchronization
import Testing

@testable import AppCore

/// The api's two upload routes. Without a script every request succeeds; ids go up from 1.
private final class UploadAPI: Sendable {
    typealias Step = @Sendable (_ count: Int, _ id: String) async -> (Int, String)?

    private struct Script {
        var create: Step = { _, _ in nil }
        var complete: Step = { _, _ in nil }
        var created: [(name: String, mime: String, size: Int, channel: String?)] = []
        var completed: [String] = []
    }

    private let script = Mutex(Script())

    static func id(_ number: Int) -> String { "0190f5c4-0000-7000-8000-" + String(format: "%012d", number) }

    /// nil: as usual.
    func onCreate(_ step: @escaping Step) { script.withLock { $0.create = step } }
    func onComplete(_ step: @escaping Step) { script.withLock { $0.complete = step } }
    var created: [(name: String, mime: String, size: Int, channel: String?)] { script.withLock { $0.created } }
    var completed: [String] { script.withLock { $0.completed } }

    func answer(_ path: String, _ body: String) async -> (Int, String) {
        struct Request: Decodable { let channelId: String?; let name: String; let mime: String; let size: Int }
        if path == "/api/files/upload-url", let request = try? JSONDecoder().decode(Request.self, from: Data(body.utf8)) {
            let (step, count) = script.withLock { script in
                script.created.append((request.name, request.mime, request.size, request.channelId))
                return (script.create, script.created.count)
            }
            let id = Self.id(count)
            return await step(count, id)
                ?? (201, UploadAnswers.issued(id, name: request.name, mime: request.mime, size: request.size))
        }
        guard path.hasSuffix("/complete") else { return (404, "{}") }
        let id = path.split(separator: "/").dropLast().last.map(String.init) ?? ""
        let (step, count) = script.withLock { script in
            script.completed.append(id)
            return (script.complete, script.completed.count)
        }
        return await step(count, id) ?? (200, UploadAnswers.file(id))
    }
}

/// UL-614: `upload-url`, the PUT to the storage, `complete`, and every way back from a failure.
@MainActor
struct AttachmentUploadsTests {
    @MainActor
    private final class World {
        let api = UploadAPI()
        let network = FakeUploadNetwork()
        let clock = ManualClock()
        let transport: ScriptedTransport
        nonisolated let root = FileManager.default.temporaryDirectory.appending(path: "uploads-\(UUID().uuidString)")
        let uploads: AttachmentUploads

        init() {
            transport = ScriptedTransport { [api] path, _, body in await api.answer(path, body) }
            uploads = AttachmentUploads(
                client: client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
                channelID: World.channel, support: UploadSupport(root: root, network: network), clock: clock)
        }

        deinit { try? FileManager.default.removeItem(at: root) }

        nonisolated static let channel = "0190f5c4-0000-7000-8000-0000000000c1"

        var only: UploadItem { uploads.items[0] }
        var reasons: [UploadFailure.Reason?] { uploads.items.map { $0.state.failure?.reason } }

        /// Until every file is uploaded or has failed; pauses do not pass by themselves.
        func settled() async -> Bool {
            await until { self.uploads.items.allSatisfy { $0.state.isReady || $0.state.failure != nil } }
        }

        func attach(_ sources: UploadSource...) async {
            uploads.attach(sources)
            #expect(await settled())
        }

        func retry() async {
            uploads.retry(only.id)
            #expect(await settled())
        }
    }

    @Test func aFileGoesThroughTheThreeRequests() async throws {
        let world = World()
        let answered = Flag()
        await world.network.answer { _, sent in
            sent(9)
            await answered.untilRaised()
            return 200
        }
        world.uploads.attach([.bytes("notes.txt")])
        #expect(world.only.state == .preparing)
        #expect(world.uploads.ready == nil)
        // Never full while the server has not checked it.
        #expect(await until { world.only.state == .uploading(percent: 95) })
        #expect(world.only.name == "notes.txt")
        #expect(world.only.size == 9)
        await answered.raise()
        #expect(await world.settled())

        let created = try #require(world.api.created.first)
        #expect(world.api.created.count == 1)
        #expect([created.name, created.mime, created.channel] == ["notes.txt", "text/plain", World.channel])
        #expect(created.size == 9)
        let put = try #require(await world.network.puts.first)
        #expect(put.url == "https://storage.test/put/1?sig=secret")
        #expect(put.method == "PUT")
        // Exactly what the link is signed for, and nothing of the session.
        #expect(put.headers == ["Content-Type": "text/plain"])
        #expect(put.body == Data("notes.txt".utf8))
        #expect(world.api.completed == [UploadAPI.id(1)])
        #expect(world.uploads.ready?.map(\.fileId) == [UploadAPI.id(1)])
    }

    @Test func anImageTheServerStillPreparesCanBeSent() async {
        let world = World()
        world.api.onComplete { _, id in
            (200, UploadAnswers.file(id, name: "a.png", mime: "image/png", status: "PENDING"))
        }
        await world.attach(.bytes("a.png", picture(.png)))
        #expect(world.uploads.ready?.map(\.status) == [.pending])
        #expect(world.only.preview != nil)
        // A status of a newer server is the server's to judge.
        world.api.onComplete { _, id in (200, UploadAnswers.file(id, status: "SCANNING")) }
        await world.attach(.bytes("b.txt"))
        #expect(world.uploads.ready?.last?.status == .unknown("SCANNING"))
    }

    // MARK: retries

    @Test func aFailedPutIsRetriedWithANewLink() async {
        let world = World()
        let loads = Mutex(0)
        await world.network.answer { put, _ in
            if put == 1 { throw URLError(.networkConnectionLost) }
            return 200
        }
        await world.attach(
            UploadSource(name: "a.txt") { folder in
                loads.withLock { $0 += 1 }
                return try await UploadSource.bytes("a.txt").load(folder)
            })
        #expect(world.reasons == [.network])
        #expect(world.api.completed.isEmpty)
        await world.retry()
        #expect(world.only.state.isReady)
        #expect(await world.network.puts.map(\.url) == ["https://storage.test/put/1?sig=secret", "https://storage.test/put/2?sig=secret"])
        // The picker is asked once.
        #expect(loads.withLock { $0 } == 1)
    }

    @Test func aLostAnswerOfCompleteCostsNoSecondUpload() async {
        let world = World()
        world.api.onComplete { count, _ in count == 1 ? (503, #"{"statusCode":503,"message":"No"}"#) : nil }
        await world.attach(.bytes("a.txt"))
        #expect(world.reasons == [.failed])
        await world.retry()
        #expect(world.only.state.isReady)
        #expect(world.api.created.count == 1)
        #expect(await world.network.puts.count == 1)
        #expect(world.api.completed == [UploadAPI.id(1), UploadAPI.id(1)])
    }

    @Test(arguments: [(404, "file.not_found"), (409, "file.not_uploaded"), (409, "file.rejected")])
    func aFileTheServerHasNoUseForIsUploadedAnew(status: Int, code: String) async {
        let world = World()
        world.api.onComplete { _, id in id == UploadAPI.id(1) ? UploadAnswers.error(status, code) : nil }
        await world.attach(.bytes("a.txt"))
        #expect(world.only.state.failure?.reason.canRetry == true)
        await world.retry()
        #expect(world.only.state.isReady)
        #expect(world.api.created.count == 2)
        #expect(world.api.completed == [1, 1, 2].map(UploadAPI.id))
    }

    /// The server settles such a file as rejected, so Retry learns that first and then uploads anew.
    @Test func aFileOfAnotherSizeIsUploadedAnew() async {
        let world = World()
        world.api.onComplete { count, id in
            guard id == UploadAPI.id(1) else { return nil }
            return UploadAnswers.error(409, count == 1 ? "file.size_mismatch" : "file.rejected")
        }
        await world.attach(.bytes("a.txt"))
        #expect(world.reasons == [.sizeMismatch])
        await world.retry()
        #expect(world.only.state.isReady)
        #expect(world.api.completed == [1, 1, 2].map(UploadAPI.id))
    }

    /// The library's file is moved to the same place again, and the JPEG written there again.
    @Test func aPhotoCanBeRetriedOnceThereIsRoomForItsJPEG() async throws {
        let world = World()
        let given = world.root.appending(path: "given/IMG_1.heic")
        try FileManager.default.createDirectory(at: given.deletingLastPathComponent(), withIntermediateDirectories: true)
        try picture(.heic).write(to: given)
        let loads = Mutex(0)
        await world.attach(
            UploadSource { [root = world.root] folder in
                if loads.withLock({ $0 += 1; return $0 }) == 1 {
                    // A folder in its place stands for a JPEG that cannot be written.
                    try FileManager.default.createDirectory(
                        at: folder.appending(path: "converted.jpg"), withIntermediateDirectories: true)
                }
                return try HandedOverFile(given, root: root).moved(into: folder)
            })
        #expect(world.reasons == [.noSpace])
        #expect(storedFiles(world.root) == ["IMG_1.heic"])
        await world.retry()
        #expect(world.only.state.isReady)
        #expect(world.only.name == "IMG_1.jpg")
    }

    @Test func aRejectedAnswerIsAFailure() async {
        let world = World()
        world.api.onComplete { _, id in (200, UploadAnswers.file(id, status: "REJECTED")) }
        await world.attach(.bytes("a.txt"))
        #expect(world.reasons == [.rejected])
    }

    @Test func aLinkThatRanOutIsReplacedOnceByItself() async {
        let world = World()
        await world.network.answer { put, _ in put == 1 ? 403 : 200 }
        await world.attach(.bytes("a.txt"))
        #expect(world.only.state.isReady)
        #expect(world.api.created.count == 2)

        let refused = World()
        await refused.network.answer { _, _ in 403 }
        await refused.attach(.bytes("a.txt"))
        #expect(refused.reasons == [.expired])
        #expect(await refused.network.puts.count == 2)
    }

    @Test func aFileBeingCheckedIsAskedForAgainAfterAPause() async {
        let world = World()
        world.api.onComplete { count, _ in count < 3 ? UploadAnswers.error(409, "file.completing") : nil }
        world.uploads.attach([.bytes("a.txt")])
        for (asked, pause) in [(1, 1), (2, 2)] {
            #expect(await until { world.clock.waiting == 1 })
            #expect(world.api.completed.count == asked)
            world.clock.advance(by: .seconds(pause))
        }
        #expect(await world.settled())
        #expect(world.only.state.isReady)

        let busy = World()
        busy.api.onComplete { _, _ in UploadAnswers.error(409, "file.completing") }
        busy.uploads.attach([.bytes("a.txt")])
        for _ in 0..<3 {
            #expect(await until { busy.clock.waiting == 1 })
            busy.clock.advance(by: .seconds(4))
        }
        #expect(await busy.settled())
        #expect(busy.reasons == [.completing])
        #expect(busy.api.completed.count == 4)
    }

    @Test func aRateLimitHoldsRetryUntilTheWaitIsOver() async {
        let world = World()
        world.api.onCreate { count, _ in
            count == 1 ? UploadAnswers.error(429, "request.rate_limited", #","retryAfterMs":90000"#) : nil
        }
        await world.attach(.bytes("a.txt"))
        #expect(world.reasons == [.rateLimited])
        let until = world.only.state.failure?.retryAt
        #expect(world.uploads.secondsLeft(until: until) == 90)
        world.clock.advance(by: .milliseconds(89_500))
        #expect(world.uploads.secondsLeft(until: until) == 1)
        world.uploads.retry(world.only.id)
        #expect(world.reasons == [.rateLimited])
        world.clock.advance(by: .milliseconds(500))
        world.uploads.retry(world.only.id)
        // A second tap starts nothing.
        world.uploads.retry(world.only.id)
        #expect(await world.settled())
        #expect(world.only.state.isReady)
        #expect(world.api.created.count == 2)
    }

    // MARK: refused on the device

    @Test func whatCannotBeSentFailsBeforeAnyRequest() async {
        let world = World()
        await world.attach(
            .bytes("big.pdf", Data(count: UploadRules.maxBytes + 1)), .bytes("a.svg"), .bytes("empty.txt", Data()),
            // Not a picture, whatever its name says.
            .bytes("IMG_1.heic"))
        #expect(world.reasons == [.tooLarge, .type, .empty, .type])
        for item in world.uploads.items { world.uploads.retry(item.id) }
        #expect(world.reasons == [.tooLarge, .type, .empty, .type])
        #expect(await world.transport.sent.isEmpty)

        await world.attach(.bytes("limit.pdf", Data(count: UploadRules.maxBytes)))
        #expect(world.uploads.items.last?.state.isReady == true)
        #expect(world.api.created.map(\.size) == [UploadRules.maxBytes])
    }

    @Test func aPhotoGoesOutAsAJPEGOfTheDeclaredSize() async throws {
        let world = World()
        await world.attach(.bytes("IMG_1.heic", picture(.heic)))
        let created = try #require(world.api.created.first)
        let put = try #require(await world.network.puts.first)
        #expect([created.name, created.mime] == ["IMG_1.jpg", "image/jpeg"])
        #expect(created.size == put.body.count)
        #expect(put.headers == ["Content-Type": "image/jpeg"])
    }

    /// A photo still in iCloud while offline: the same one is asked for again.
    @Test func aPhotoThatWasNotHandedOverCanBeRetried() async {
        let world = World()
        let loads = Mutex(0)
        await world.attach(
            UploadSource { folder in
                if loads.withLock({ $0 += 1; return $0 }) == 1 { throw CocoaError(.fileReadUnknown) }
                return try await UploadSource.bytes("a.txt").load(folder)
            })
        #expect(world.reasons == [.notLoaded])
        #expect(world.only.displayName == nil)
        await world.retry()
        #expect(world.only.state.isReady)
        #expect(world.only.displayName == "a.txt")
    }

    @Test func aCopyTheSystemDeletedIsNotAnEndlessRetry() async throws {
        let world = World()
        await world.network.answer { _, _ in throw URLError(.timedOut) }
        await world.attach(.bytes("a.txt"))
        try FileManager.default.removeItem(at: #require(await world.network.puts.first).file)
        await world.retry()
        #expect(world.reasons == [.unreadable])
        #expect(world.api.created.count == 1)
    }

    // MARK: the list

    @Test func theEleventhFileIsNotAdded() async {
        let world = World()
        world.uploads.attach((0..<8).map { .bytes("\($0).txt") })
        #expect(world.uploads.skipped == nil)
        world.uploads.attach((0..<5).map { .bytes("n\($0).txt") })
        #expect(world.uploads.skipped?.count == 3)
        #expect(await world.settled())
        #expect(world.uploads.items.count == 10)
        #expect(world.uploads.items.last?.name == "n1.txt")
        world.uploads.noteFull()
        #expect(world.uploads.skipped?.count == 0)
        world.uploads.remove(world.only.id)
        #expect(world.uploads.skipped == nil)
        #expect(world.uploads.free == 1)
    }

    @Test func onlyThreeUploadAtOnceSoThatNoLinkRunsOutWaiting() async throws {
        let world = World()
        let held = Flag()
        await world.network.answer { _, _ in
            await held.untilRaised()
            return 200
        }
        world.uploads.attach((0..<5).map { .bytes("\($0).txt") })
        #expect(await until { await world.network.puts.count == 3 })
        // All are prepared, and two of them wait without a link.
        #expect(await until { world.uploads.items.allSatisfy { $0.size != nil } })
        await quiet()
        #expect(world.api.created.count == 3)
        // One that waits is removed: its place is not lost. Which ones wait depends on whose copy was
        // ready first.
        let asked = Set(world.api.created.map(\.name))
        let waiting = try #require(world.uploads.items.last { !asked.contains($0.name) })
        world.uploads.remove(waiting.id)
        await held.raise()
        #expect(await world.settled())
        #expect(world.uploads.ready?.count == 4)
        #expect(world.api.created.count == 4)
        world.uploads.attach((0..<3).map { .bytes("m\($0).txt") })
        #expect(await world.settled())
        #expect(world.uploads.ready?.count == 7)
    }

    @Test func removeEndsThePutAndDeletesTheCopy() async {
        let world = World()
        let held = Flag()
        let cancelled = Flag()
        await world.network.answer { _, _ in
            await withTaskCancellationHandler { await held.untilRaised() } onCancel: { Task { await cancelled.raise() } }
            // The answer comes all the same.
            return 200
        }
        world.uploads.attach([.bytes("a.txt")])
        #expect(await until { await world.network.puts.count == 1 })
        #expect(storedFiles(world.root) == ["content.txt"])
        world.uploads.remove(world.only.id)
        #expect(world.uploads.items.isEmpty)
        #expect(storedFiles(world.root).isEmpty)
        #expect(await until { await cancelled.raised == 1 })
        await held.raise()
        await quiet()
        #expect(world.api.completed.isEmpty)
        #expect(world.uploads.items.isEmpty)
    }

    @Test func aSecondTapTakesNoOtherFile() async {
        let world = World()
        await world.network.answer { put, _ in put == 1 ? 500 : 200 }
        await world.attach(.bytes("a.txt"))
        await world.attach(.bytes("b.txt"), .bytes("c.txt"), .bytes("d.txt"))
        var names: [String] { world.uploads.items.map(\.name) }

        world.uploads.retry(world.only.id)
        world.uploads.remove(world.only.id)
        #expect(names == ["a.txt", "b.txt", "c.txt", "d.txt"])
        world.clock.advance(by: .milliseconds(400))
        world.uploads.remove(world.only.id)
        // The next chip is under the finger now.
        world.clock.advance(by: .milliseconds(399))
        world.uploads.remove(world.only.id)
        #expect(names == ["b.txt", "c.txt", "d.txt"])
        // VoiceOver names the file it removes.
        world.uploads.remove(world.only.id, spoken: true)
        #expect(names == ["c.txt", "d.txt"])
        world.clock.advance(by: .milliseconds(1))
        world.uploads.remove(world.only.id)
        #expect(names == ["d.txt"])
    }

    /// The copy cannot always be stopped: what it writes after the end is deleted too.
    @Test func aCopyFinishedAfterTheEndIsDeleted() async {
        let world = World()
        let (started, held, written) = (Flag(), Flag(), Flag())
        world.uploads.attach([
            UploadSource(name: "a.txt") { folder in
                await started.raise()
                await held.untilRaised()
                try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                let original = try await UploadSource.bytes("a.txt").load(folder)
                await written.raise()
                return original
            }
        ])
        #expect(await until { await started.raised == 1 })
        world.uploads.retire()
        await held.raise()
        #expect(await until { await written.raised == 1 })
        #expect(await until { storedFiles(world.root).isEmpty })
        #expect(await world.transport.sent.isEmpty)
        world.uploads.attach([.bytes("b.txt")])
        #expect(world.uploads.items.isEmpty)
    }

    /// The picker was open while the channel was lost.
    @Test func filesForALostChannelAreNotDroppedInSilence() {
        let (world, navigation) = (World(), AppNavigation())
        navigation.attach([.bytes("a.txt")], to: world.uploads)
        #expect(world.uploads.items.count == 1)
        #expect(!navigation.filesNotAdded)
        world.uploads.retire()
        // Nothing was picked.
        navigation.attach([], to: world.uploads)
        #expect(!navigation.filesNotAdded)
        navigation.attach([.bytes("b.txt")], to: world.uploads)
        #expect(world.uploads.items.isEmpty)
        #expect(navigation.filesNotAdded)
    }

    // MARK: the real PUT

    /// Over HTTP on this machine: the length is known, and nothing but the signed type is added.
    @Test func theRequestOnTheWire() async throws {
        // The system drops the last report when the answer overtakes it, so the answer waits for it.
        let reported = Flag()
        let server = try LoopbackServer(status: "200 OK", after: reported)
        let file = FileManager.default.temporaryDirectory.appending(path: "put-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: file) }
        try Data(repeating: 7, count: 300_000).write(to: file)
        var request = URLRequest(url: try await server.url())
        request.httpMethod = "PUT"
        request.setValue("text/x-odd", forHTTPHeaderField: "Content-Type")
        let status = try await URLSessionUploadNetwork().put(file, with: request) { bytes in
            if bytes == 300_000 { Task { await reported.raise() } }
        }
        #expect(status == 200)
        #expect(await reported.raised == 1)
        let (head, length) = server.received
        #expect(head.hasPrefix("put /put?sig=secret http/1.1"))
        #expect(head.contains("\r\ncontent-type: text/x-odd\r\n"))
        #expect(head.contains("\r\ncontent-length: 300000\r\n"))
        for header in ["authorization", "cookie", "transfer-encoding", "x-client"] {
            #expect(!head.contains("\r\n\(header):"), "\(header)")
        }
        #expect(length == 300_000)
    }

    @Test func aRedirectIsNotFollowed() async throws {
        let server = try LoopbackServer(status: "307 Temporary Redirect", location: "/elsewhere")
        let file = FileManager.default.temporaryDirectory.appending(path: "put-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: file) }
        try Data("x".utf8).write(to: file)
        var request = URLRequest(url: try await server.url())
        request.httpMethod = "PUT"
        #expect(try await URLSessionUploadNetwork().put(file, with: request) { _ in } == 307)
        #expect(server.requests == 1)
    }
}

/// Answers every request on a free port of this machine once its whole body has come.
private final class LoopbackServer: Sendable {
    private struct Seen {
        var data = Data()
        var head = ""
        var length = 0
        var requests = 0
    }

    private let listener: NWListener
    private let seen = Mutex(Seen())
    private let ready = Flag()
    private let answering: Flag?

    /// With [after] the answer waits until that is raised.
    init(status: String, location: String? = nil, after answering: Flag? = nil) throws {
        self.answering = answering
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        listener = try NWListener(using: parameters)
        let answer = "HTTP/1.1 \(status)\r\n\(location.map { "Location: \($0)\r\n" } ?? "")Content-Length: 0\r\nConnection: close\r\n\r\n"
        listener.stateUpdateHandler = { [ready] state in
            if case .ready = state { Task { await ready.raise() } }
        }
        listener.newConnectionHandler = { [weak self] connection in
            connection.start(queue: .global())
            self?.receive(on: connection, answer: Data(answer.utf8))
        }
        listener.start(queue: .global())
    }

    deinit { listener.cancel() }

    var received: (head: String, length: Int) { seen.withLock { ($0.head, $0.length) } }
    var requests: Int { seen.withLock { $0.requests } }

    func url() async throws -> URL {
        await ready.untilRaised()
        return URL(string: "http://127.0.0.1:\(try #require(listener.port).rawValue)/put?sig=secret")!
    }

    private func receive(on connection: NWConnection, answer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 1 << 20) { [weak self] data, _, over, error in
            guard let self else { return connection.cancel() }
            let complete = seen.withLock { seen in
                seen.data.append(data ?? Data())
                guard let end = seen.data.range(of: Data("\r\n\r\n".utf8)) else { return false }
                // Header names have no case on the wire.
                let head = String(decoding: seen.data[..<end.upperBound], as: UTF8.self).lowercased()
                let declared = head.components(separatedBy: "content-length: ").dropFirst().first
                    .flatMap { Int($0.prefix { $0.isNumber }) } ?? 0
                let length = seen.data.count - end.upperBound
                guard length >= declared else { return false }
                (seen.head, seen.length, seen.requests, seen.data) = (head, length, seen.requests + 1, Data())
                return true
            }
            if complete {
                Task { [answering] in
                    await answering?.untilRaised()
                    connection.send(content: answer, completion: .contentProcessed { _ in connection.cancel() })
                }
            } else if !over, error == nil {
                receive(on: connection, answer: answer)
            }
        }
    }
}
