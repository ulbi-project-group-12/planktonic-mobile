import APIClient
import CoreGraphics
import Foundation
import ImageIO
import Testing

@testable import AppCore

private let fileOne = "00000000-0000-4000-8000-000000000101"
private let fileTwo = "00000000-0000-4000-8000-000000000102"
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

    func setData(_ data: Data) {
        self.data = data
    }

    func download(for request: URLRequest) async throws -> (URL, AttachmentNetworkResponse) {
        downloadRequests.append(Sent(url: request.url?.absoluteString ?? "", authorization: request.value(forHTTPHeaderField: "Authorization")))
        let target = FileManager.default.temporaryDirectory.appendingPathComponent("spy-download-\(UUID().uuidString)")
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
        store.viewer = AttachmentLightboxSelection(messageID: "message", images: [attachment], initialFileID: fileOne)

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

        store.viewer = AttachmentLightboxSelection(messageID: "message", images: [attachment], initialFileID: fileOne)
        store.closeViewerUnlessVisible(in: [live], canSend: true)
        #expect(store.viewer != nil)

        store.closeViewerUnlessVisible(in: [deleted], canSend: true)
        #expect(store.viewer == nil)

        store.viewer = AttachmentLightboxSelection(messageID: "message", images: [attachment], initialFileID: fileOne)
        store.closeViewerUnlessVisible(in: [live], canSend: false)
        #expect(store.viewer == nil)
    }


    @Test func aViewerReplacementDoesNotCloseTheLightbox() async throws {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let store = store(signServer { now.value.addingTimeInterval(600) }, root: testRoot(), now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: 1,
            status: .ready, width: 1, height: 1)

        store.viewer = AttachmentLightboxSelection(messageID: "message", images: [attachment], initialFileID: fileOne)
        store.closeViewerUnlessVisible(in: [], canSend: true)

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
        let epoch = store.imageCacheEpoch

        store.clearImagesForMemoryWarning()

        #expect(store.imageCacheEpoch > epoch)
        #expect(store.cachedImageBytesForTests <= store.memoryWarningFeedByteLimit)
        #expect(store.images[.init(fileID: ids[0], use: .feed)]?.image != nil)
        #expect(store.images[.init(fileID: ids[1], use: .feed)] == nil)
    }

    @Test func memoryPressureEvictsFullScreenImagesAndLetsTheViewerReload() async {
        let now = DateBox(Date(timeIntervalSince1970: 1_800_000_000))
        let transport = signServer { now.value.addingTimeInterval(600) }
        let store = store(transport, root: testRoot(), network: SpyNetwork(data: pngData()), now: now)
        let attachment = FeedAttachment(
            fileId: fileOne, name: "pixel.png", mime: "image/png", size: pngData().count,
            status: .ready, width: 1, height: 1)
        #expect(await store.loadImage(for: attachment, use: .fullScreen) != nil)
        let epoch = store.imageCacheEpoch

        store.clearImagesForMemoryWarning()

        #expect(store.images[.init(fileID: fileOne, use: .fullScreen)] == nil)
        #expect(store.imageCacheEpoch > epoch)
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
        store.viewer = AttachmentLightboxSelection(messageID: "message", images: [attachment], initialFileID: fileOne)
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
