import APIClient
import CoreGraphics
import Foundation
import ImageIO
import Testing

@testable import AppCore

private let fileOne = "00000000-0000-4000-8000-000000000101"
private let fileTwo = "00000000-0000-4000-8000-000000000102"
private let feedChannel = "0190f5c4-0000-7000-8000-0000000000c1"
private let windowOne = UUID()
private let windowTwo = UUID()
private let account = "00000000-0000-4000-8000-000000000001"

private final class DateBox: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: Date

    init(_ date: Date) { stored = date }

    var value: Date { lock.withLock { stored } }

    func set(_ date: Date) {
        lock.withLock { stored = date }
    }
}

private final class CounterBox: @unchecked Sendable {
    private let lock = NSLock()
    private var value = 0

    func next() -> Int {
        lock.withLock {
            value += 1
            return value
        }
    }
}

private func iso(_ date: Date) -> String {
    date.formatted(Date.ISO8601FormatStyle(includingFractionalSeconds: true))
}

private func signedFilesResponse(ids: [String], expiresAt: Date, salt: Int) -> String {
    let files = ids.map { id in
        #"{"id":"\#(id)","status":"signed","url":"https://storage.test/files/\#(id)?sig=\#(salt)","thumbUrl":"https://storage.test/files/\#(id)/thumb?sig=\#(salt)","previewUrl":"https://storage.test/files/\#(id)/preview?sig=\#(salt)"}"#
    }.joined(separator: ",")
    return #"{"expiresAt":"\#(iso(expiresAt))","files":[\#(files)]}"#
}

private func ids(in body: String) -> [String] {
    guard let data = body.data(using: .utf8),
        let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
    else { return [] }
    return object["ids"] as? [String] ?? []
}

private func signServer(expiry: @escaping @Sendable () -> Date) -> ScriptedTransport {
    let counter = CounterBox()
    return ScriptedTransport { path, _, body in
        guard path == "/api/files/sign" else { return (404, #"{"statusCode":404,"message":"Not found"}"#) }
        return (200, signedFilesResponse(ids: ids(in: body), expiresAt: expiry(), salt: counter.next()))
    }
}

private func testRoot() -> URL {
    FileManager.default.temporaryDirectory.appendingPathComponent("attachments-test-\(UUID().uuidString)", isDirectory: true)
}

@MainActor
private func store(
    _ transport: ScriptedTransport, root: URL, network: any AttachmentNetwork = SpyNetwork(), now: DateBox,
    clock: any PauseClock = SystemPauseClock(), batchWindow: Duration = .milliseconds(30)
) -> AttachmentStore {
    AttachmentStore(
        client: client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
        accountID: account, cacheRoot: root, network: network, clock: clock, batchWindow: batchWindow)
}

private actor SpyNetwork: AttachmentNetwork {
    struct Sent: Sendable {
        let url: String
        let authorization: String?
    }

    private(set) var dataRequests: [Sent] = []
    private(set) var downloadRequests: [Sent] = []
    /// The temporary file handed over last.
    private(set) var downloaded: URL?
    private var held: Flag?
    var data: Data
    var downloadData: Data

    init(data: Data = Data(), downloadData: Data = Data("downloaded bytes".utf8)) {
        self.data = data
        self.downloadData = downloadData
    }

    func data(for request: URLRequest) async throws -> (Data, AttachmentNetworkResponse) {
        dataRequests.append(Sent(url: request.url?.absoluteString ?? "", authorization: request.value(forHTTPHeaderField: "Authorization")))
        return (data, AttachmentNetworkResponse(statusCode: 200))
    }

    func hold(until flag: Flag) { held = flag }

    func setData(_ data: Data) {
        self.data = data
    }

    func download(for request: URLRequest) async throws -> (URL, AttachmentNetworkResponse) {
        downloadRequests.append(Sent(url: request.url?.absoluteString ?? "", authorization: request.value(forHTTPHeaderField: "Authorization")))
        if let held { await held.untilRaised() }
        let target = FileManager.default.temporaryDirectory.appendingPathComponent("spy-download-\(UUID().uuidString)")
        downloaded = target
        try downloadData.write(to: target)
        return (target, AttachmentNetworkResponse(statusCode: 200))
    }
}


private actor StatusNetwork: AttachmentNetwork {
    private var statuses: [Int]
    private(set) var requests = 0
    let data: Data

    init(statuses: [Int], data: Data) {
        self.statuses = statuses
        self.data = data
    }

    func data(for request: URLRequest) async throws -> (Data, AttachmentNetworkResponse) {
        requests += 1
        let status = statuses.isEmpty ? 200 : statuses.removeFirst()
        return (data, AttachmentNetworkResponse(statusCode: status))
    }

    func download(for request: URLRequest) async throws -> (URL, AttachmentNetworkResponse) {
        throw AttachmentFailure.downloadFailed
    }
}


private actor BlockingImageNetwork: AttachmentNetwork {
    private(set) var starts = 0
    private(set) var cancellations = 0
    private var released = false
    let data: Data

    init(data: Data) { self.data = data }

    func data(for request: URLRequest) async throws -> (Data, AttachmentNetworkResponse) {
        starts += 1
        while !released {
            if Task.isCancelled {
                cancellations += 1
                throw CancellationError()
            }
            try? await Task.sleep(for: .milliseconds(1))
        }
        return (data, AttachmentNetworkResponse(statusCode: 200))
    }

    func download(for request: URLRequest) async throws -> (URL, AttachmentNetworkResponse) {
        throw AttachmentFailure.downloadFailed
    }

    func release() {
        released = true
    }
}

/// Ignores cancellation and answers in the order asked, one call at a time.
private actor StubbornImageNetwork: AttachmentNetwork {
    private var held: [CheckedContinuation<Void, Never>] = []
    private var isOpen = false
    var waiting: Int { held.count }
    let data: Data

    init(data: Data) { self.data = data }

    func data(for request: URLRequest) async throws -> (Data, AttachmentNetworkResponse) {
        if !isOpen { await withCheckedContinuation { held.append($0) } }
        return (data, AttachmentNetworkResponse(statusCode: 200))
    }

    func download(for request: URLRequest) async throws -> (URL, AttachmentNetworkResponse) {
        throw AttachmentFailure.downloadFailed
    }

    /// Answers everything from now on.
    func open() {
        isOpen = true
        while !held.isEmpty { answerFirst() }
    }

    func answerFirst() {
        if !held.isEmpty { held.removeFirst().resume() }
    }
}

private actor BlockingDownloadNetwork: AttachmentNetwork {
    private(set) var started = false
    private var released = false
    let data: Data

    init(data: Data = Data("downloaded bytes".utf8)) {
        self.data = data
    }

    func data(for request: URLRequest) async throws -> (Data, AttachmentNetworkResponse) {
        throw AttachmentFailure.downloadFailed
    }

    func download(for request: URLRequest) async throws -> (URL, AttachmentNetworkResponse) {
        started = true
        while !released {
            if Task.isCancelled { throw CancellationError() }
            try? await Task.sleep(for: .milliseconds(2))
        }
        let target = FileManager.default.temporaryDirectory.appendingPathComponent("blocked-download-\(UUID().uuidString)")
        try data.write(to: target)
        return (target, AttachmentNetworkResponse(statusCode: 200))
    }

    func release() {
        released = true
    }
}


@MainActor
private func cachedLinkCount(_ store: AttachmentStore) -> Int {
    store.cachedLinkCountForTests
}

private actor DecodeGate {
    private(set) var started = false

    func waitForCancellation() async {
        started = true
        while !Task.isCancelled {
            try? await Task.sleep(for: .milliseconds(1))
        }
    }
}

private actor SizeLog {
    private(set) var sizes: [Int] = []
    func add(_ size: Int) { sizes.append(size) }
}

private final class TestCGImage: @unchecked Sendable {
    let image: CGImage?
    init(_ image: CGImage?) { self.image = image }
}

private func decodedPNG() -> CGImage? {
    guard let source = CGImageSourceCreateWithData(pngData() as CFData, nil) else { return nil }
    return CGImageSourceCreateImageAtIndex(source, 0, nil)
}

/// A small valid PNG, large enough only to prove that the bytes decode.
private func pngData() -> Data {
    Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==")!
}

private func pixel(_ n: Int) -> FeedAttachment {
    FeedAttachment(
        fileId: String(format: "00000000-0000-4000-8000-%012d", n), name: "pixel.png", mime: "image/png",
        size: pngData().count, status: .ready, width: 1, height: 1)
}

private func viewerOfPixelOne() -> AttachmentLightboxSelection {
    AttachmentLightboxSelection(
        channelID: feedChannel, messageID: "message", seq: 11, images: [pixel(1)], initialFileID: pixel(1).fileId)
}

@MainActor
private func hasFailed(_ store: AttachmentStore, _ key: AttachmentImageKey) -> Bool {
    if case .failed? = store.images[key] { true } else { false }
}

@MainActor
private func imageStore(_ network: any AttachmentNetwork) -> AttachmentStore {
    let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
    return store(
        signServer { now.value.addingTimeInterval(600) }, root: testRoot(), network: network, now: now,
        batchWindow: .milliseconds(1))
}

@MainActor
struct AttachmentStoreTests {
    @Test func idsAskedTogetherAreSignedInOneBatch() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let root = testRoot()
        let store = store(transport, root: root, now: now)

        async let first = store.signedLink(for: fileOne)
        async let second = store.signedLink(for: fileTwo)
        let links = try await (first: first, second: second)

        guard case .signed(let one) = links.first, case .signed(let two) = links.second else {
            Issue.record("both files should be signed")
            return
        }
        #expect(one.thumbURL?.absoluteString.contains("/thumb") == true)
        #expect(two.previewURL?.absoluteString.contains("/preview") == true)
        let sent = await transport.sent.filter { $0.path == "/api/files/sign" }
        #expect(sent.count == 1)
        #expect(sent.first?.authorization == "Bearer a1")
        #expect(ids(in: sent.first?.body ?? "").count == 2)
    }

    @Test func moreThanOneHundredIdsAreSignedInChunks() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let root = testRoot()
        let store = store(transport, root: root, now: now, batchWindow: .milliseconds(60))
        let fileIDs = (1...101).map { String(format: "0190f5c4-0000-7000-8000-%012x", $0) }

        let links = try await withThrowingTaskGroup(of: SignedFileLink.self, returning: [SignedFileLink].self) { group in
            for id in fileIDs {
                group.addTask { try await store.signedLink(for: id) }
            }
            var result: [SignedFileLink] = []
            for try await link in group { result.append(link) }
            return result
        }

        #expect(links.count == 101)
        let sizes = await transport.sent.filter { $0.path == "/api/files/sign" }.map { ids(in: $0.body).count }.sorted()
        #expect(sizes == [1, 100])
    }

    @Test func aFreshLinkUsesMonotonicTimeAndNearExpiryIsSignedAgain() async throws {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let now = DateBox(start)
        let transport = signServer { now.value.addingTimeInterval(600) }
        let root = testRoot()
        let clock = ManualClock()
        let store = store(transport, root: root, now: now, clock: clock)
        let first = try await store.signedLink(for: fileOne)
        let second = try await store.signedLink(for: fileOne)
        #expect(first == second)
        #expect(await transport.count("/api/files/sign") == 1)

        now.set(start.addingTimeInterval(-86_400))
        clock.advance(by: .seconds(481))
        let third = try await store.signedLink(for: fileOne)
        #expect(third != first)
        #expect(await transport.count("/api/files/sign") == 2)
    }

    @Test func imageBytesAreFetchedWithoutTheAppAuthorizationHeader() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let network = SpyNetwork(data: pngData())
        let root = testRoot()
        let store = store(transport, root: root, network: network, now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: pngData().count,
            status: .ready, width: 1, height: 1)

        let image = await store.loadImage(for: attachment, use: .feed)

        #expect(image != nil)
        let sent = await network.dataRequests
        #expect(sent.count == 1)
        #expect(sent.first?.authorization == nil)
        #expect(sent.first?.url.contains("sig=") == true)
    }

    @Test func aDownloadKeepsASafeFileNameAndSignOutCleanupRemovesIt() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let downloadURL = "https://storage.test/download?sig=1"
        let transport = ScriptedTransport { path, _, _ in
            switch path {
            case "/api/files/sign":
                return (200, signedFilesResponse(ids: [fileOne, fileTwo], expiresAt: now.value.addingTimeInterval(600), salt: 1))
            case "/api/files/\(fileOne)/download":
                return (200, #"{"url":"\#(downloadURL)","expiresAt":"\#(iso(now.value.addingTimeInterval(120)))"}"#)
            default:
                return (404, #"{"statusCode":404,"message":"Not found"}"#)
            }
        }
        let root = testRoot()
        let network = SpyNetwork(data: pngData())
        let store = store(transport, root: root, network: network, now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "../evil\\report.pdf", mime: "application/pdf", size: 16,
            status: .ready)
        let image = await store.loadImage(
            for: FeedAttachment(
                fileId: fileTwo, name: "pixel.png", mime: "image/png", size: pngData().count,
                status: .ready, width: 1, height: 1), use: .feed)
        #expect(image != nil)
        #expect(!store.images.isEmpty)

        let downloaded = try await store.download(attachment)

        #expect(FileManager.default.fileExists(atPath: downloaded.path))
        #expect(!downloaded.lastPathComponent.contains("/"))
        #expect(!downloaded.lastPathComponent.contains("\\"))
        #expect(downloaded.lastPathComponent.contains("report.pdf"))
        let requests = await network.downloadRequests
        #expect(requests.count == 1)
        #expect(requests.first?.authorization == nil)

        store.retire()
        #expect(store.images.isEmpty)
        #expect(!FileManager.default.fileExists(atPath: downloaded.path))
        #expect(!FileManager.default.fileExists(atPath: root.path))
    }

    @Test func fileNamesAreSanitised() {
        let hostile = AttachmentStore.sanitizedFileName("../very\\bad\u{0}\u{1F}/name.txt")
        #expect(!hostile.contains("/"))
        #expect(!hostile.contains("\\"))
        #expect(!hostile.contains("\u{0}"))
        #expect(!hostile.isEmpty)
        #expect(AttachmentStore.sanitizedFileName(" \t \n") == "attachment")
        #expect(AttachmentStore.sanitizedFileName("..") == "attachment")
        #expect(AttachmentStore.sanitizedFileName(String(repeating: "é", count: 130)).utf8.count <= 255)
    }


    @Test func aFailedSignStopsAfterBoundedRetries() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = ScriptedTransport { path, _, _ in
            guard path == "/api/files/sign" else { return (404, #"{"statusCode":404,"message":"Not found"}"#) }
            return (503, #"{"statusCode":503,"message":"try later"}"#)
        }
        let store = store(transport, root: testRoot(), now: now)
        store.signRetryPauseForTests = .milliseconds(1)

        await #expect(throws: (any Error).self) { try await store.signedLink(for: fileOne) }
        #expect(await transport.count("/api/files/sign") == 3)
    }

    @Test func aFailedRefreshKeepsTheOldLinkUntilItExpires() async throws {
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let now = DateBox(start)
        let calls = CounterBox()
        let transport = ScriptedTransport { path, _, body in
            guard path == "/api/files/sign" else { return (404, #"{"statusCode":404,"message":"Not found"}"#) }
            if calls.next() == 1 {
                return (200, signedFilesResponse(ids: ids(in: body), expiresAt: start.addingTimeInterval(600), salt: 1))
            }
            return (503, #"{"statusCode":503,"message":"try later"}"#)
        }
        let clock = ManualClock()
        let store = store(transport, root: testRoot(), now: now, clock: clock)
        store.signRetryPauseForTests = .milliseconds(1)
        guard case .signed(let first) = try await store.signedLink(for: fileOne) else {
            Issue.record("the first sign should succeed")
            return
        }

        clock.advance(by: .seconds(481))
        let refresh = Task { try await store.signedLink(for: fileOne) }
        #expect(await eventually { await transport.count("/api/files/sign") == 2 })
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .milliseconds(1))
        #expect(await eventually { await transport.count("/api/files/sign") == 3 })
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .milliseconds(2))
        guard case .signed(let again) = try await refresh.value else {
            Issue.record("the old link should remain usable while the refresh fails")
            return
        }

        #expect(again == first)
    }

    @Test func signOutCancelsADownloadAndLeavesNoFileBehind() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = ScriptedTransport { path, _, _ in
            guard path == "/api/files/\(fileOne)/download" else {
                return (404, #"{"statusCode":404,"message":"Not found"}"#)
            }
            return (200, #"{"url":"https://storage.test/download?sig=1","expiresAt":"\#(iso(now.value.addingTimeInterval(120)))"}"#)
        }
        let root = testRoot()
        let network = BlockingDownloadNetwork()
        let store = store(transport, root: root, network: network, now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "report.pdf", mime: "application/pdf", size: 16,
            status: .ready)

        let download = Task { try await store.download(attachment) }
        #expect(await eventually { await network.started })
        store.retire()
        await #expect(throws: CancellationError.self) { try await download.value }
        #expect(store.downloadStates.isEmpty)
        #expect(!FileManager.default.fileExists(atPath: root.path))
    }


    @Test func aRateLimitedSignWaitsForRetryAfter() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = ScriptedTransport { path, _, _ in
            guard path == "/api/files/sign" else { return (404, #"{"statusCode":404,"message":"Not found"}"#) }
            return (429, #"{"statusCode":429,"code":"request.rate_limited","message":"try later","retryAfterMs":5000}"#)
        }
        let clock = ManualClock()
        let store = store(transport, root: testRoot(), now: now, clock: clock)
        store.signRetryPauseForTests = .milliseconds(1)

        let signing = Task { try await store.signedLink(for: fileOne) }
        #expect(await eventually { await transport.count("/api/files/sign") == 1 })
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .seconds(4.999))
        try await Task.sleep(for: .milliseconds(20))
        #expect(await transport.count("/api/files/sign") == 1)
        clock.advance(by: .milliseconds(2))
        #expect(await eventually { await transport.count("/api/files/sign") == 2 })
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .seconds(5))
        #expect(await eventually { await transport.count("/api/files/sign") == 3 })
        await #expect(throws: (any Error).self) { try await signing.value }
    }

    @Test func reconnectSignsFailedLinksAgain() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let calls = CounterBox()
        let transport = ScriptedTransport { path, _, body in
            guard path == "/api/files/sign" else { return (404, #"{"statusCode":404,"message":"Not found"}"#) }
            if calls.next() <= 3 { return (503, #"{"statusCode":503,"message":"try later"}"#) }
            return (200, signedFilesResponse(ids: ids(in: body), expiresAt: now.value.addingTimeInterval(600), salt: 9))
        }
        let store = store(transport, root: testRoot(), now: now)
        store.signRetryPauseForTests = .milliseconds(1)

        await #expect(throws: (any Error).self) { try await store.signedLink(for: fileOne) }
        #expect(await transport.count("/api/files/sign") == 3)
        store.reconnect()
        #expect(await eventually { await transport.count("/api/files/sign") == 4 })
        guard case .signed = try await store.signedLink(for: fileOne) else {
            Issue.record("the reconnect refresh should sign the file")
            return
        }
    }

    @Test func aDecodedImageStaysCachedWhenItsLinkIsSignedAgain() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let network = SpyNetwork(data: pngData())
        let clock = ManualClock()
        let store = store(transport, root: testRoot(), network: network, now: now, clock: clock)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: pngData().count,
            status: .ready, width: 1, height: 1)

        #expect(await store.loadImage(for: attachment, use: .feed) != nil)
        clock.advance(by: .seconds(481))
        #expect(await store.loadImage(for: attachment, use: .feed) != nil)
        #expect(await transport.count("/api/files/sign") == 1)
        #expect(await network.dataRequests.count == 1)
    }

    @Test func signOutClearsCachedSignedLinks() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let store = store(transport, root: testRoot(), now: now)
        _ = try await store.signedLink(for: fileOne)
        #expect(cachedLinkCount(store) == 1)

        store.retire()

        #expect(cachedLinkCount(store) == 0)
    }


    @Test func signOutClosesTheAttachmentViewer() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let store = store(signServer { now.value.addingTimeInterval(600) }, root: testRoot(), now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: 1,
            status: .ready, width: 1, height: 1)
        store.viewer = AttachmentLightboxSelection(channelID: feedChannel, messageID: "message", seq: 11, images: [attachment], initialFileID: fileOne)

        store.retire()

        #expect(store.viewer == nil)
    }


    @Test func theAttachmentViewerClosesWhenItsMessageEndsOrAccessIsLost() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let store = store(signServer { now.value.addingTimeInterval(600) }, root: testRoot(), now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: 1,
            status: .ready, width: 1, height: 1)
        let live = FeedMessage(
            id: "message", clientMsgId: "key", seq: 1, authorId: account, body: "", createdAt: now.value)
        let deleted = FeedMessage(
            id: "message", clientMsgId: "key", seq: 1, authorId: account, body: "", createdAt: now.value,
            deletedAt: now.value)

        store.viewer = AttachmentLightboxSelection(channelID: feedChannel, messageID: "message", seq: 11, images: [attachment], initialFileID: fileOne)
        store.closeViewerUnlessVisible(in: feedChannel, messages: [live], canSend: true)
        #expect(store.viewer != nil)

        store.closeViewerUnlessVisible(in: feedChannel, messages: [deleted], canSend: true)
        #expect(store.viewer == nil)

        store.viewer = AttachmentLightboxSelection(channelID: feedChannel, messageID: "message", seq: 11, images: [attachment], initialFileID: fileOne)
        store.closeViewerUnlessVisible(in: feedChannel, messages: [live], canSend: false)
        #expect(store.viewer == nil)
    }


    @Test func aViewerReplacementDoesNotCloseTheLightbox() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let store = store(signServer { now.value.addingTimeInterval(600) }, root: testRoot(), now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: 1,
            status: .ready, width: 1, height: 1)

        store.viewer = AttachmentLightboxSelection(channelID: feedChannel, messageID: "message", seq: 11, images: [attachment], initialFileID: fileOne)
        store.closeViewerUnlessVisible(in: feedChannel, messages: [], canSend: true)

        #expect(store.viewer != nil)
    }

    @Test func signingDoesNotRetryAfterSignOut() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = ScriptedTransport { path, _, _ in
            guard path == "/api/files/sign" else { return (404, #"{"statusCode":404,"message":"Not found"}"#) }
            return (503, #"{"statusCode":503,"message":"try later"}"#)
        }
        let clock = ManualClock()
        let store = store(transport, root: testRoot(), now: now, clock: clock)
        store.signRetryPauseForTests = .milliseconds(1)

        let signing = Task { try await store.signedLink(for: fileOne) }
        #expect(await eventually { await transport.count("/api/files/sign") == 1 })
        #expect(await eventually { clock.waiting == 1 })
        store.retire()
        clock.advance(by: .milliseconds(2))
        try? await Task.sleep(for: .milliseconds(20))

        #expect(await transport.count("/api/files/sign") == 1)
        _ = try? await signing.value
    }

    @Test func feedImagesAreEvictedLeastRecentlyUsedAtTheByteCap() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let store = store(transport, root: testRoot(), network: SpyNetwork(data: pngData()), now: now)
        let ids = (0..<4).map { _ in UUID().uuidString.lowercased() }
        func attachment(_ id: String) -> FeedAttachment {
            FeedAttachment(fileId: id, name: "pixel.png", mime: "image/png", size: pngData().count,
                status: .ready, width: 1, height: 1)
        }

        guard let first = await store.loadImage(for: attachment(ids[0]), use: .feed) else {
            Issue.record("the first image should decode")
            return
        }
        store.feedImageByteLimit = first.bytesPerRow * first.height * 3
        #expect(await store.loadImage(for: attachment(ids[1]), use: .feed) != nil)
        #expect(await store.loadImage(for: attachment(ids[2]), use: .feed) != nil)
        // Touching the first row again makes it newer than the others, as a visible row would.
        #expect(await store.loadImage(for: attachment(ids[0]), use: .feed) != nil)
        #expect(await store.loadImage(for: attachment(ids[3]), use: .feed) != nil)

        #expect(store.images[.init(fileID: ids[0], use: .feed)]?.image != nil)
        #expect(store.images[.init(fileID: ids[1], use: .feed)] == nil)
        #expect(store.images[.init(fileID: ids[2], use: .feed)]?.image != nil)
        #expect(store.images[.init(fileID: ids[3], use: .feed)]?.image != nil)
        #expect(store.cachedImageBytesForTests <= store.feedImageByteLimit)
    }

    @Test func memoryPressureKeepsOnlyTheMostRecentSmallFeedReserve() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let store = store(transport, root: testRoot(), network: SpyNetwork(data: pngData()), now: now)
        let ids = (0..<2).map { _ in UUID().uuidString.lowercased() }
        func attachment(_ id: String) -> FeedAttachment {
            FeedAttachment(fileId: id, name: "pixel.png", mime: "image/png", size: pngData().count,
                status: .ready, width: 1, height: 1)
        }

        guard let first = await store.loadImage(for: attachment(ids[0]), use: .feed) else {
            Issue.record("the first image should decode")
            return
        }
        store.memoryWarningFeedByteLimit = first.bytesPerRow * first.height
        #expect(await store.loadImage(for: attachment(ids[1]), use: .feed) != nil)
        #expect(await store.loadImage(for: attachment(ids[0]), use: .feed) != nil)

        store.clearImagesForMemoryWarning()

        #expect(store.cachedImageBytesForTests <= store.memoryWarningFeedByteLimit)
        #expect(store.images[.init(fileID: ids[0], use: .feed)]?.image != nil)
        #expect(store.images[.init(fileID: ids[1], use: .feed)] == nil)
    }

    /// An image evicted under its view would stay a spinner: nothing asks for it again.
    @Test func imagesOnScreenStayWhenTheyExceedTheCap() async {
        let network = SpyNetwork(data: pngData())
        let store = imageStore(network)
        store.feedImageByteLimit = 0
        let shown = (1...3).map(pixel)
        for image in shown {
            store.imageAppeared(image, use: .feed, window: windowOne)
            await store.loadImage(for: image, use: .feed)
        }
        #expect(shown.allSatisfy { store.images[.init(fileID: $0.fileId, use: .feed)]?.image != nil })

        // The first row leaves: its image goes, and its next appearance loads it again.
        store.imageDisappeared(shown[0], use: .feed, window: windowOne)
        #expect(store.images[.init(fileID: shown[0].fileId, use: .feed)] == nil)
        #expect(store.images[.init(fileID: shown[1].fileId, use: .feed)]?.image != nil)
        store.imageAppeared(shown[0], use: .feed, window: windowOne)
        await store.loadImage(for: shown[0], use: .feed)
        #expect(store.images[.init(fileID: shown[0].fileId, use: .feed)]?.image != nil)
        #expect(await network.dataRequests.count == 4)
    }

    /// Two windows can show one channel.
    @Test func anImageShownTwiceStaysUntilItsLastViewLeaves() async {
        let store = imageStore(SpyNetwork(data: pngData()))
        store.feedImageByteLimit = 0
        let image = pixel(1)
        store.imageAppeared(image, use: .feed, window: windowOne)
        store.imageAppeared(image, use: .feed, window: windowOne)
        await store.loadImage(for: image, use: .feed)

        store.imageDisappeared(image, use: .feed, window: windowOne)
        #expect(store.images[.init(fileID: image.fileId, use: .feed)]?.image != nil)
        store.imageDisappeared(image, use: .feed, window: windowOne)
        #expect(store.images[.init(fileID: image.fileId, use: .feed)] == nil)
    }

    @Test func memoryPressureKeepsWhatIsOnScreen() async {
        let network = SpyNetwork(data: pngData())
        let store = imageStore(network)
        store.memoryWarningFeedByteLimit = 0
        for use in [AttachmentImageUse.feed, .fullScreen] {
            store.imageAppeared(pixel(1), use: use, window: windowOne)
            for n in 1...2 { await store.loadImage(for: pixel(n), use: use) }
        }

        store.clearImagesForMemoryWarning()

        for use in [AttachmentImageUse.feed, .fullScreen] {
            #expect(store.images[.init(fileID: pixel(1).fileId, use: use)]?.image != nil)
            #expect(store.images[.init(fileID: pixel(2).fileId, use: use)] == nil)
        }
        #expect(await network.dataRequests.count == 4)
    }

    /// Pages as the viewer does: the window moves, then the pages in it load.
    @Test func pagingTheViewerForthAndBackAlwaysShowsThePageAndItsNeighbours() async {
        let store = imageStore(SpyNetwork(data: pngData()))
        store.fullScreenImageByteLimit = 0
        let images = (1...6).map(pixel)
        let selection = AttachmentLightboxSelection(
            channelID: feedChannel, messageID: "message", seq: 11, images: images, initialFileID: images[0].fileId)
        store.viewer = selection
        var kept: [FeedAttachment] = []
        for index in Array(0...5) + [4, 3, 2, 1, 0] {
            let pages = selection.pages(around: images[index].fileId)
            for page in pages { store.imageAppeared(page, use: .fullScreen, window: windowOne) }
            for page in kept { store.imageDisappeared(page, use: .fullScreen, window: windowOne) }
            kept = pages
            for page in pages { await store.loadImage(for: page, use: .fullScreen) }
            let near = images.indices.filter { abs($0 - index) <= 1 }
            let shown = images.indices.filter {
                store.images[.init(fileID: images[$0].fileId, use: .fullScreen)]?.image != nil
            }
            #expect(shown == near)
        }
    }

    /// Evicted before its waiter returned, a finished load must not answer for the next one.
    @Test func anImageEvictedAsItsLoadEndsIsFetchedAgain() async {
        let network = SpyNetwork(data: pngData())
        let store = imageStore(network)
        store.feedImageByteLimit = 0
        await store.loadImage(for: pixel(1), use: .feed)
        #expect(store.images[.init(fileID: pixel(1).fileId, use: .feed)] == nil)

        store.imageAppeared(pixel(1), use: .feed, window: windowOne)
        await store.loadImage(for: pixel(1), use: .feed)

        #expect(store.images[.init(fileID: pixel(1).fileId, use: .feed)]?.image != nil)
        #expect(await network.dataRequests.count == 2)
    }

    /// The cover slides away after the viewer closed, with its picture.
    @Test func aClosedViewerKeepsItsImagesUntilItsCoverIsGone() async {
        let store = imageStore(SpyNetwork(data: pngData()))
        let key = AttachmentImageKey(fileID: pixel(1).fileId, use: .fullScreen)
        func open() async {
            store.viewer = viewerOfPixelOne()
            store.imageAppeared(pixel(1), use: .fullScreen, window: windowOne)
            await store.loadImage(for: pixel(1), use: .fullScreen)
            await store.loadImage(for: pixel(2), use: .fullScreen)
        }
        await open()

        store.viewer = nil
        #expect(store.images[key]?.image != nil)
        store.imageDisappeared(pixel(1), use: .fullScreen, window: windowOne)
        #expect(store.images.isEmpty)

        await open()
        store.retire()
        #expect(store.images.isEmpty)
    }

    @Test func theViewerClosesWhenTheLastWindowLeavesItsChannel() {
        let other = "0190f5c4-0000-7000-8000-0000000000c2"
        let store = imageStore(SpyNetwork(data: pngData()))
        store.viewer = viewerOfPixelOne()
        store.channelOpened(feedChannel, window: windowOne)
        store.channelOpened(feedChannel.uppercased(), window: windowTwo)

        store.channelLeft(feedChannel, window: windowOne)
        #expect(store.viewer != nil)
        // A rotation rebuilds the feed: it opens again without having left.
        store.channelOpened(feedChannel, window: windowTwo)
        #expect(store.viewer != nil)
        store.channelLeft(feedChannel, window: windowTwo)
        #expect(store.viewer == nil)

        // Another channel in the same window: its feed may appear before this one disappears.
        store.channelOpened(feedChannel, window: windowOne)
        store.viewer = viewerOfPixelOne()
        store.channelOpened(other, window: windowOne)
        #expect(store.viewer == nil)
        store.viewer = AttachmentLightboxSelection(
            channelID: other, messageID: "message", seq: 11, images: [pixel(1)], initialFileID: pixel(1).fileId)
        store.channelLeft(feedChannel, window: windowOne)
        #expect(store.viewer != nil)
    }

    /// The message of an open viewer, deleted while the socket was down.
    @Test func aCheckAfterAReconnectClosesTheViewerOfADeletedMessage() async {
        func row(id: String, deleted: Bool) -> String {
            let deletedAt = deleted ? #""2026-12-10T10:05:00.000Z""# : "null"
            return #"{"id":"\#(id)","seq":"11","channelId":"\#(feedChannel)","authorId":"\#(account)","clientMsgId":"\#(id)","body":"","createdAt":"2026-12-10T10:00:00.000Z","version":2,"editedAt":null,"deletedAt":\#(deletedAt),"deletedByModerator":false}"#
        }
        let mine = "0190f5c4-0000-7000-9000-000000000011"
        let next = "0190f5c4-0000-7000-9000-000000000012"
        func page(_ rows: String) -> (Int, String) { (200, #"{"messages":[\#(rows)],"hasMore":false}"#) }
        // The answer, whether the check is over, whether the viewer stays.
        let cases: [((Int, String), Bool, Bool)] = [
            (page(row(id: mine, deleted: true)), true, false),
            (page(row(id: mine, deleted: false)), true, true),
            (page(""), true, true),
            (page(row(id: next, deleted: true)), true, true),
            ((503, #"{"statusCode":503,"message":"try later"}"#), false, true),
            ((403, #"{"statusCode":403,"message":"no"}"#), true, false),
            ((404, #"{"statusCode":404,"code":"channel.not_found","message":"no"}"#), true, false),
            // Not about the channel: a proxy, or a route missing during a deploy.
            ((404, #"{"statusCode":404,"message":"Not found"}"#), true, true),
        ]
        for (answer, answered, stays) in cases {
            let transport = ScriptedTransport { path, _, _ in
                path.contains("aroundSeq=11") ? answer : (404, #"{"statusCode":404,"message":"Not found"}"#)
            }
            let store = store(transport, root: testRoot(), now: DateBox(.now))
            store.viewer = AttachmentLightboxSelection(
                channelID: feedChannel, messageID: mine, seq: 11, images: [pixel(1)], initialFileID: pixel(1).fileId)
            #expect(await store.checkViewer() == answered)
            #expect((store.viewer != nil) == stays)
        }
    }

    @Test func aLateRefusalLeavesANewerViewerOpen() async {
        for answer in [(403, #"{"statusCode":403,"message":"no"}"#),
            (404, #"{"statusCode":404,"code":"channel.not_found","message":"no"}"#)]
        {
            let asked = Flag()
            let release = Flag()
            let transport = ScriptedTransport { _, _, _ in
                await asked.raise()
                await release.untilRaised()
                return answer
            }
            let store = store(transport, root: testRoot(), now: DateBox(.now))
            store.viewer = viewerOfPixelOne()
            let check = Task { await store.checkViewer() }
            #expect(await eventually { await asked.raised == 1 })
            store.viewer = viewerOfPixelOne()
            await release.raise()
            #expect(await check.value)
            #expect(store.viewer != nil)
        }
    }

    @Test func aRetiredStoreLoadsNoImage() async {
        let network = SpyNetwork(data: pngData())
        let store = imageStore(network)
        store.retire()

        #expect(await store.loadImage(for: pixel(1), use: .feed) == nil)

        #expect(store.images.isEmpty)
        #expect(await network.dataRequests.isEmpty)
    }

    /// The row left while its link was being signed, or during the quiet retries after "unavailable".
    @Test func anUnavailableLinkForARowThatLeftIsNoFailure() async {
        for leavesWhileSigning in [true, false] {
            let asked = Flag()
            let release = Flag()
            let transport = ScriptedTransport { _, _, _ in
                await asked.raise()
                if leavesWhileSigning { await release.untilRaised() }
                return (200, #"{"expiresAt":"2027-12-10T10:00:00.000Z","files":[{"id":"\#(pixel(1).fileId)","status":"unavailable"}]}"#)
            }
            let store = store(transport, root: testRoot(), now: DateBox(.now), batchWindow: .milliseconds(1))
            let key = AttachmentImageKey(fileID: pixel(1).fileId, use: .feed)
            let row = Task { await store.loadImage(for: pixel(1), use: .feed) }
            #expect(await eventually { await asked.raised == 1 })
            if !leavesWhileSigning { #expect(await eventually { await MainActor.run { hasFailed(store, key) } }) }

            row.cancel()
            #expect(await eventually { await MainActor.run { store.images[key] == nil } })
            await release.raise()
            _ = await row.value
            await quiet(rounds: 5)

            #expect(store.images[key] == nil)
            store.reconnect()
            await quiet(rounds: 5)
            #expect(await asked.raised == 1)
        }
    }

    /// Two windows, one on a display with more pixels, share the image of one file.
    @Test func aDisplayWithMorePixelsLoadsALargerImageWithoutABlank() async {
        let network = StubbornImageNetwork(data: pngData())
        let store = imageStore(network)
        let decoded = TestCGImage(decodedPNG())
        let asked = SizeLog()
        store.decodeImageForTests = { _, size in
            await asked.add(size)
            return decoded.image
        }
        let image = FeedAttachment(
            fileId: fileOne, name: "a.png", mime: "image/png", size: 1, status: .ready, width: 200, height: 100)
        let key = AttachmentImageKey(fileID: fileOne, use: .feed)
        func load(_ scale: CGFloat) -> Task<CGImage?, Never> {
            Task { await store.loadImage(for: image, use: .feed, displayScale: scale) }
        }
        let small = load(1)
        #expect(await eventually { await network.waiting == 1 })
        // Joins the smaller load, then asks for its own size.
        let large = load(2)
        #expect(await eventually { await MainActor.run { store.imageWaiterCountForTests == 2 } })
        await network.answerFirst()
        _ = await small.value
        #expect(await eventually { await network.waiting == 1 })
        #expect(store.images[key]?.image != nil)
        await network.open()
        #expect(await large.value != nil)

        // Neither window asks again, nor does one with hardly more pixels.
        for scale in [1, 2, 2.4] { _ = await load(scale).value }
        #expect(await asked.sizes == [200, 400])
        #expect(store.cachedImageBytesForTests == decoded.image.map { $0.bytesPerRow * $0.height })
    }

    @Test func aFailedLargerImageKeepsTheSmallerOne() async {
        let network = StatusNetwork(statuses: [200, 500], data: pngData())
        let store = imageStore(network)
        let image = FeedAttachment(
            fileId: fileOne, name: "a.png", mime: "image/png", size: 1, status: .ready, width: 200, height: 100)
        await store.loadImage(for: image, use: .feed, displayScale: 1)
        await store.loadImage(for: image, use: .feed, displayScale: 2)

        #expect(await network.requests == 2)
        #expect(store.images[.init(fileID: fileOne, use: .feed)]?.image != nil)
    }

    /// Two rows waited for a fetch that failed. The one told first retries at once; the other, told
    /// after that, must leave the retry alone.
    @Test func aLateWaiterOfAFailedFetchLeavesTheRetryAlone() async {
        let network = StubbornImageNetwork(data: Data("not an image".utf8))
        let store = imageStore(network)
        var ended = 0
        func waitAndRetryFirst() async {
            await store.loadImage(for: pixel(1), use: .feed)
            ended += 1
            if ended == 1 { await store.loadImage(for: pixel(1), use: .feed) }
        }
        let rows = [Task { await waitAndRetryFirst() }, Task { await waitAndRetryFirst() }]
        #expect(await eventually { await MainActor.run { store.imageWaiterCountForTests == 2 } })
        #expect(await eventually { await network.waiting == 1 })
        await network.answerFirst()
        #expect(await eventually { await MainActor.run { ended == 2 } })
        #expect(await eventually { await network.waiting == 1 })

        // A third row joins the retry instead of fetching beside it.
        let third = Task { await store.loadImage(for: pixel(1), use: .feed) }
        #expect(await eventually { await MainActor.run { store.imageWaiterCountForTests == 2 } })
        await quiet(rounds: 5)
        #expect(await network.waiting == 1)

        while await network.waiting > 0 { await network.answerFirst() }
        for row in rows { await row.value }
        _ = await third.value
    }

    /// The storage client hands over a file in the system's temporary folder.
    @Test func aDownloadThatFailsLaterLeavesNoTemporaryFile() async throws {
        func file(size: Int) -> FeedAttachment {
            FeedAttachment(fileId: fileOne, name: "report.pdf", mime: "application/pdf", size: size, status: .ready)
        }
        let transport = ScriptedTransport { _, _, _ in
            (200, #"{"url":"https://storage.test/download?sig=1","expiresAt":"2027-12-10T10:00:00.000Z"}"#)
        }
        // The cache folder cannot be made: a file stands in its place.
        let blocked = testRoot()
        try Data().write(to: blocked)
        defer { try? FileManager.default.removeItem(at: blocked) }
        for (root, attachment) in [(blocked, file(size: 16)), (testRoot(), file(size: 1))] {
            let network = SpyNetwork()
            let store = store(transport, root: root, network: network, now: DateBox(.now))
            await #expect(throws: (any Error).self) { try await store.download(attachment) }
            let temporary = try #require(await network.downloaded)
            #expect(!FileManager.default.fileExists(atPath: temporary.path))
        }

        // Signed out while the file was on its way.
        let network = SpyNetwork()
        let release = Flag()
        await network.hold(until: release)
        let store = store(transport, root: testRoot(), network: network, now: DateBox(.now))
        let download = Task { try await store.download(file(size: 16)) }
        #expect(await eventually { await network.downloadRequests.count == 1 })
        store.retire()
        await release.raise()
        await #expect(throws: (any Error).self) { try await download.value }
        let temporary = try #require(await network.downloaded)
        #expect(!FileManager.default.fileExists(atPath: temporary.path))
    }

    /// Never a silent success: the caller hears of it, and the next try finishes the job.
    @Test func aFailedRemovalOfDownloadsIsReportedAndCanBeRepeated() throws {
        let files = FileManager.default
        let root = testRoot()
        let folder = root.appendingPathComponent("file", isDirectory: true)
        try files.createDirectory(at: folder, withIntermediateDirectories: true)
        try Data("secret".utf8).write(to: folder.appendingPathComponent("a.pdf"))
        try files.setAttributes([.posixPermissions: 0o500], ofItemAtPath: folder.path)

        #expect(!AttachmentStore.removeFiles(at: root))
        try files.setAttributes([.posixPermissions: 0o700], ofItemAtPath: folder.path)
        #expect(AttachmentStore.removeFiles(at: root))
        #expect(!files.fileExists(atPath: root.path))
        #expect(AttachmentStore.removeFiles(at: root))
    }

    /// Its views may never hear that they disappeared.
    @Test func aClosedWindowReleasesWhatItShowed() async {
        let store = imageStore(SpyNetwork(data: pngData()))
        store.feedImageByteLimit = 0
        for (n, window) in [(1, windowOne), (2, windowTwo)] {
            store.imageAppeared(pixel(n), use: .feed, window: window)
            await store.loadImage(for: pixel(n), use: .feed)
        }
        store.viewer = viewerOfPixelOne()
        store.channelOpened(feedChannel, window: windowOne)
        store.imageAppeared(pixel(1), use: .fullScreen, window: windowOne)
        await store.loadImage(for: pixel(1), use: .fullScreen)

        store.windowClosed(windowOne)

        #expect(store.viewer == nil)
        #expect(Set(store.images.keys) == [.init(fileID: pixel(2).fileId, use: .feed)])
        // A late word from its views changes nothing.
        store.imageDisappeared(pixel(1), use: .feed, window: windowOne)
        store.channelLeft(feedChannel, window: windowOne)
        #expect(store.images[.init(fileID: pixel(2).fileId, use: .feed)]?.image != nil)
    }

    @Test func theViewerShowsOnlyOverItsOwnChannel() {
        let other = "0190f5c4-0000-7000-8000-0000000000c2"
        let store = imageStore(SpyNetwork(data: pngData()))
        store.viewer = AttachmentLightboxSelection(
            channelID: feedChannel, messageID: "message", seq: 11, images: [pixel(1)], initialFileID: pixel(1).fileId)

        #expect(store.viewer(in: feedChannel.uppercased()) != nil)
        #expect(store.viewer(in: other) == nil)
        // The other window's feed neither closes it nor ends it by losing access there.
        store.closeViewer(in: other)
        store.closeViewerUnlessVisible(in: other, messages: [], canSend: false)
        #expect(store.viewer != nil)

        store.closeViewer(in: feedChannel)
        #expect(store.viewer == nil)
    }

    @Test func insecureImageLinksAreRefusedWhenHTTPIsNotAllowed() {
        #expect(AttachmentStore.remoteURL("http://storage.test/image.png", allowHTTP: false) == nil)
        #expect(AttachmentStore.remoteURL("https://storage.test/image.png", allowHTTP: false) != nil)
        #expect(AttachmentStore.remoteURL("http://storage.test/image.png", allowHTTP: true) != nil)
        #expect(AttachmentStore.remoteURL("file:///tmp/image.png", allowHTTP: true) == nil)
    }

    @Test func everyStorageRefusalStatusSignsTheImageAgainOnce() async {
        for status in [401, 403, 404] {
            let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
            let transport = signServer { now.value.addingTimeInterval(600) }
            let network = StatusNetwork(statuses: [status, 200], data: pngData())
            let store = store(transport, root: testRoot(), network: network, now: now)
            let attachment = FeedAttachment(
                fileId: fileOne, name: "pixel.png", mime: "image/png", size: pngData().count,
                status: .ready, width: 1, height: 1)

            #expect(await store.loadImage(for: attachment, use: .feed) != nil)
            #expect(await network.requests == 2)
            #expect(await transport.count("/api/files/sign") == 2)
        }
    }

    @Test func aDownloadWithTheWrongSizeFails() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = ScriptedTransport { path, _, _ in
            guard path.hasPrefix("/api/files/\(fileOne)/download") else {
                return (404, #"{"statusCode":404,"message":"Not found"}"#)
            }
            return (200, #"{"url":"https://storage.test/download?sig=1","expiresAt":"\#(iso(now.value.addingTimeInterval(120)))"}"#)
        }
        let network = SpyNetwork()
        let store = store(transport, root: testRoot(), network: network, now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "report.pdf", mime: "application/pdf", size: 1, status: .ready)

        await #expect(throws: AttachmentFailure.invalidResponse) {
            try await store.download(attachment)
        }
        #expect(store.downloadStates[fileOne] == .failed)
    }

    @Test func anImageAnswerAfterSignOutIsNotStoredAfterDecoding() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let store = store(transport, root: testRoot(), network: SpyNetwork(data: pngData()), now: now)
        let gate = DecodeGate()
        let decoded = TestCGImage(decodedPNG())
        store.decodeImageForTests = { _, _ in
            await gate.waitForCancellation()
            return decoded.image
        }
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: pngData().count,
            status: .ready, width: 1, height: 1)

        let loading = Task { await store.loadImage(for: attachment, use: .feed) }
        #expect(await eventually { await gate.started })
        store.retire()
        _ = await loading.value

        #expect(store.images.isEmpty)
    }

    @Test func anUnavailableImageLinkIsAskedForAgainTwiceBeforeItFails() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let calls = CounterBox()
        let transport = ScriptedTransport { path, _, _ in
            guard path == "/api/files/sign" else { return (404, #"{"statusCode":404,"message":"Not found"}"#) }
            let call = calls.next()
            let file = call < 3
                ? #"{"id":"\#(fileOne)","status":"unavailable"}"#
                : #"{"id":"\#(fileOne)","status":"signed","url":"https://storage.test/files/\#(fileOne)?sig=\#(call)","thumbUrl":"https://storage.test/files/\#(fileOne)/thumb?sig=\#(call)","previewUrl":null}"#
            return (200, #"{"expiresAt":"\#(iso(now.value.addingTimeInterval(600)))","files":[\#(file)]}"#)
        }
        let root = testRoot()
        let store = store(transport, root: root, network: SpyNetwork(data: pngData()), now: now)
        store.unavailableRetryPauseForTests = .milliseconds(5)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: pngData().count,
            status: .ready, width: 1, height: 1)

        let image = await store.loadImage(for: attachment, use: .feed)

        #expect(image != nil)
        #expect(await transport.count("/api/files/sign") == 3)
    }

    @Test func aFailedSignIsRetriedOnceLikeOnTheWeb() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let calls = CounterBox()
        let transport = ScriptedTransport { path, _, body in
            guard path == "/api/files/sign" else { return (404, #"{"statusCode":404,"message":"Not found"}"#) }
            if calls.next() == 1 { return (503, #"{"statusCode":503,"message":"try later"}"#) }
            return (200, signedFilesResponse(ids: ids(in: body), expiresAt: now.value.addingTimeInterval(600), salt: 9))
        }
        let store = store(transport, root: testRoot(), now: now)
        store.signRetryPauseForTests = .milliseconds(5)

        let link = try await store.signedLink(for: fileOne)

        guard case .signed = link else {
            Issue.record("the retried sign should succeed")
            return
        }
        #expect(await transport.count("/api/files/sign") == 2)
    }


    @Test func fullScreenImagesLeaveTheCacheWhenTheViewerCloses() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let store = store(transport, root: testRoot(), network: SpyNetwork(data: pngData()), now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: pngData().count,
            status: .ready, width: 1, height: 1)

        #expect(await store.loadImage(for: attachment, use: .feed) != nil)
        #expect(await store.loadImage(for: attachment, use: .fullScreen) != nil)
        store.viewer = AttachmentLightboxSelection(channelID: feedChannel, messageID: "message", seq: 11, images: [attachment], initialFileID: fileOne)
        store.viewer = nil

        #expect(store.images[.init(fileID: fileOne, use: .feed)]?.image != nil)
        #expect(store.images[.init(fileID: fileOne, use: .fullScreen)] == nil)
    }

    @Test func anUndecodableImageFailsOnceAndIsNotFetchedAgainOnReconnect() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let network = SpyNetwork(data: Data("not an image".utf8))
        let store = store(transport, root: testRoot(), network: network, now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "broken.png", mime: "image/png", size: 12,
            status: .ready, width: 1, height: 1)

        #expect(await store.loadImage(for: attachment, use: .feed) == nil)
        if case .failed? = store.images[.init(fileID: fileOne, use: .feed)] {} else {
            Issue.record("an undecodable image should be marked failed")
        }
        #expect(await network.dataRequests.count == 1)

        store.reconnect()
        await quiet(rounds: 3)

        #expect(await network.dataRequests.count == 1)
    }

    @Test func cancellingTheLastImageWaiterCancelsItsFetch() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let network = BlockingImageNetwork(data: pngData())
        let store = store(transport, root: testRoot(), network: network, now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: pngData().count,
            status: .ready, width: 1, height: 1)
        let key = AttachmentImageKey(fileID: fileOne, use: .feed)

        let first = Task { await store.loadImage(for: attachment, use: .feed) }
        #expect(await eventually { await network.starts == 1 })
        first.cancel()
        #expect(await eventually { await MainActor.run { store.images[key] == nil } })
        #expect(await eventually { await network.cancellations == 1 })

        let second = Task { await store.loadImage(for: attachment, use: .feed) }
        #expect(await eventually { await network.starts == 2 })
        await network.release()
        #expect(await second.value != nil)
        _ = await first.value
    }

    @Test func aFetchGoesOnWhileAnotherRowWaitsForIt() async {
        let network = BlockingImageNetwork(data: pngData())
        let store = imageStore(network)
        let first = Task { await store.loadImage(for: pixel(1), use: .feed) }
        #expect(await eventually { await network.starts == 1 })
        let second = Task { await store.loadImage(for: pixel(1), use: .feed) }
        #expect(await eventually { await MainActor.run { store.imageWaiterCountForTests == 2 } })

        first.cancel()
        #expect(await eventually { await MainActor.run { store.imageWaiterCountForTests == 1 } })
        await network.release()

        #expect(await second.value != nil)
        #expect(await network.cancellations == 0)
        #expect(await network.starts == 1)
        _ = await first.value
    }

    /// The answer of a cancelled load arrives while a newer load of the same image is on its way.
    @Test func aCancelledLoadCannotWriteOverANewerOne() async {
        let network = StubbornImageNetwork(data: pngData())
        let store = imageStore(network)
        let key = AttachmentImageKey(fileID: pixel(1).fileId, use: .feed)
        let first = Task { await store.loadImage(for: pixel(1), use: .feed) }
        #expect(await eventually { await network.waiting == 1 })
        first.cancel()
        #expect(await eventually { await MainActor.run { store.images[key] == nil } })
        let second = Task { await store.loadImage(for: pixel(1), use: .feed) }
        #expect(await eventually { await network.waiting == 2 })

        await network.answerFirst()
        #expect(await first.value == nil)
        if case .loading? = store.images[key] {} else {
            Issue.record("the newer load should still be on its way")
        }

        await network.answerFirst()
        #expect(await second.value != nil)
        #expect(store.images[key]?.image != nil)
    }

    @Test func tappingAFailedImageStartsANewLoad() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let network = SpyNetwork(data: Data("not an image".utf8))
        let store = store(transport, root: testRoot(), network: network, now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "broken.png", mime: "image/png", size: 12,
            status: .ready, width: 1, height: 1)

        #expect(await store.loadImage(for: attachment, use: .feed) == nil)
        await network.setData(pngData())

        #expect(await store.loadImage(for: attachment, use: .feed) != nil)
        #expect(await network.dataRequests.count == 2)
    }

    @Test func aWideFeedImageUsesThePreviewAndDownsamplesForItsBox() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let network = SpyNetwork(data: pngData())
        let store = store(transport, root: testRoot(), network: network, now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "wide.png", mime: "image/png", size: pngData().count,
            status: .ready, width: 1000, height: 500)

        #expect(await store.loadImage(for: attachment, use: .feed) != nil)

        #expect(await network.dataRequests.first?.url.contains("/preview") == true)
    }

    @Test func theFeedImagePixelTargetFollowsTheDisplayScale() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let network = SpyNetwork(data: pngData())
        let store = store(transport, root: testRoot(), network: network, now: now)
        func attachment(_ fileID: String) -> FeedAttachment {
            FeedAttachment(fileId: fileID, name: "small.png", mime: "image/png", size: pngData().count,
                status: .ready, width: 200, height: 100)
        }

        #expect(await store.loadImage(for: attachment(fileOne), use: .feed, displayScale: 1) != nil)
        #expect(await store.loadImage(for: attachment(fileTwo), use: .feed, displayScale: 2) != nil)

        let urls = await network.dataRequests.map(\.url)
        #expect(urls.first?.contains("/thumb") == true)
        #expect(urls.last?.contains("/preview") == true)
    }

    @Test func aRetryAfterLongerThanThirtySecondsFailsForTapRetry() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = ScriptedTransport { path, _, _ in
            guard path == "/api/files/sign" else { return (404, #"{"statusCode":404,"message":"Not found"}"#) }
            return (429, #"{"statusCode":429,"code":"request.rate_limited","message":"try later","retryAfterSeconds":31}"#)
        }
        let store = store(transport, root: testRoot(), now: now)
        store.signRetryPauseForTests = .milliseconds(1)

        await #expect(throws: (any Error).self) { try await store.signedLink(for: fileOne) }
        #expect(await transport.count("/api/files/sign") == 1)
    }

    @Test func anOriginalDownloadIsAskedForAsAnAttachment() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = ScriptedTransport { path, _, _ in
            guard path.hasPrefix("/api/files/\(fileOne)/download") else {
                return (404, #"{"statusCode":404,"message":"Not found"}"#)
            }
            return (200, #"{"url":"https://storage.test/download?sig=1","expiresAt":"\#(iso(now.value.addingTimeInterval(120)))"}"#)
        }
        let store = store(transport, root: testRoot(), network: SpyNetwork(), now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "image.png", mime: "image/png", size: 16, status: .ready)

        _ = try await store.download(attachment, asAttachment: true)

        let sent = await transport.sent.first { $0.path.hasPrefix("/api/files/\(fileOne)/download") }
        #expect(sent?.path.contains("as=attachment") == true)
    }

    @Test func aStorageRefusalSignsTheImageAgainOnce() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let network = StatusNetwork(statuses: [403, 200], data: pngData())
        let store = store(transport, root: testRoot(), network: network, now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: pngData().count,
            status: .ready, width: 1, height: 1)

        let image = await store.loadImage(for: attachment, use: .feed)

        #expect(image != nil)
        #expect(await network.requests == 2)
        #expect(await transport.count("/api/files/sign") == 2)
    }


    @Test func extremeImageProportionsStayInsideTheFeedBox() {
        #expect(FeedAttachment.imageBoxSize(width: 1, height: 100_000) == (44, 320))
        #expect(FeedAttachment.imageBoxSize(width: 100_000, height: 1) == (360, 44))
    }

    @Test func longFileNamesKeepTheirExtensionAndBidiMarksAreStripped() {
        let long = String(repeating: "a", count: 260) + ".pdf"
        let saved = AttachmentStore.sanitizedFileName(long)
        #expect(saved.utf8.count <= 255)
        #expect(saved.hasSuffix(".pdf"))
        #expect(AttachmentStore.sanitizedFileName("rep\u{202E}ort.pdf") == "report.pdf")
        #expect(AttachmentStore.displayFileName("rep\u{202E}ort\u{7}.pdf") == "report.pdf")
    }

    @Test func imageBoxesAreReservedAtTheWebsSizeWithoutUpscaling() {
        #expect(FeedAttachment.imageBoxSize(width: 800, height: 600) == (360, 270))
        #expect(FeedAttachment.imageBoxSize(width: 200, height: 800) == (80, 320))
        #expect(FeedAttachment.imageBoxSize(width: 100, height: 50) == (100, 50))
        #expect(FeedAttachment.imageBoxSize(width: nil, height: nil) == (240, 180))
    }

    @Test func aReadyDownloadWhoseCacheFileDisappearedIsDownloadedAgain() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = ScriptedTransport { path, _, _ in
            guard path.hasPrefix("/api/files/\(fileOne)/download") else {
                return (404, #"{"statusCode":404,"message":"Not found"}"#)
            }
            return (200, #"{"url":"https://storage.test/download?sig=1","expiresAt":"\#(iso(now.value.addingTimeInterval(120)))"}"#)
        }
        let network = SpyNetwork()
        let store = store(transport, root: testRoot(), network: network, now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "report.pdf", mime: "application/pdf", size: 16, status: .ready)

        let first = try await store.download(attachment)
        try FileManager.default.removeItem(at: first)
        let second = try await store.download(attachment)

        #expect(FileManager.default.fileExists(atPath: second.path))
        #expect(await network.downloadRequests.count == 2)
    }

    @Test func aDownloadLinkOutsideHttpIsRefused() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = ScriptedTransport { path, _, _ in
            guard path.hasPrefix("/api/files/\(fileOne)/download") else {
                return (404, #"{"statusCode":404,"message":"Not found"}"#)
            }
            return (200, #"{"url":"file:///etc/passwd","expiresAt":"\#(iso(now.value.addingTimeInterval(120)))"}"#)
        }
        let network = SpyNetwork()
        let store = store(transport, root: testRoot(), network: network, now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "report.pdf", mime: "application/pdf", size: 16, status: .ready)

        await #expect(throws: AttachmentFailure.invalidResponse) {
            try await store.download(attachment)
        }
        #expect(await network.downloadRequests.isEmpty)
    }

}
