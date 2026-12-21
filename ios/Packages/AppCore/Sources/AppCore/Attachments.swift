import APIClient
import CoreGraphics
import Foundation
import ImageIO
import Observation

/// The state of an attached file (`FileStatus` in packages/contracts/src/file.ts). Values this
/// build does not know stay explicit, so a newer server state is never mistaken for READY.
public enum FeedAttachmentStatus: Equatable, Sendable {
    case pending
    case ready
    case rejected
    case unknown(String)

    public init(rawValue: String) {
        switch rawValue {
        case "PENDING": self = .pending
        case "READY": self = .ready
        case "REJECTED": self = .rejected
        default: self = .unknown(rawValue)
        }
    }

    public var rawValue: String {
        switch self {
        case .pending: return "PENDING"
        case .ready: return "READY"
        case .rejected: return "REJECTED"
        case .unknown(let value): return value
        }
    }
}

/// One file sent with a message, as the feed shows it (UL-616).
public struct FeedAttachment: Equatable, Identifiable, Sendable {
    public let fileId: String
    public let name: String
    public let mime: String
    public let size: Int
    public let status: FeedAttachmentStatus
    public let width: Int?
    public let height: Int?

    public var id: String { fileId }

    public init(
        fileId: String, name: String, mime: String, size: Int, status: FeedAttachmentStatus,
        width: Int? = nil, height: Int? = nil
    ) {
        self.fileId = fileId
        self.name = name
        self.mime = mime
        self.size = size
        self.status = status
        self.width = width
        self.height = height
    }

    /// Raster images may show inline; SVG is deliberately not one of them (it can carry scripts).
    public var isInlineImage: Bool {
        ["image/png", "image/jpeg", "image/gif", "image/webp"].contains(mime)
    }

    public var displayName: String { AttachmentStore.displayFileName(name) }

    /// The copy of this attachment after its worker settlement, or nil when it no longer applies.
    public func applying(_ settlement: AttachmentSettlement) -> FeedAttachment? {
        guard status == .pending else { return nil }
        switch settlement {
        case .ready(let width, let height):
            return FeedAttachment(
                fileId: fileId, name: name, mime: mime, size: size, status: .ready,
                width: width, height: height)
        case .rejected:
            return FeedAttachment(
                fileId: fileId, name: name, mime: mime, size: size, status: .rejected,
                width: width, height: height)
        }
    }

    /// The box reserved before the first byte arrives, following the web feed: scaled down to fit,
    /// never up, 4:3 while the original size is unknown. Values are points as doubles so AppCore
    /// stays independent of SwiftUI.
    public static func imageBoxSize(
        width: Int?, height: Int?, maxWidth: Double = 360, maxHeight: Double = 320
    ) -> (width: Double, height: Double) {
        let known = (width ?? 0) > 0 && (height ?? 0) > 0
        let sourceWidth = Double(known ? width! : 240)
        let sourceHeight = Double(known ? height! : 180)
        let scale = min(1, maxWidth / sourceWidth, maxHeight / sourceHeight)
        let shortestSide = 44.0
        return (
            min(maxWidth, max(shortestSide, (sourceWidth * scale).rounded())),
            min(maxHeight, max(shortestSide, (sourceHeight * scale).rounded()))
        )
    }
}

/// How the preview worker settled an image, announced by `file:ready`.
public enum AttachmentSettlement: Equatable, Sendable {
    case ready(width: Int, height: Int)
    case rejected
}

/// The signed links of one file. They live in memory only and are never written or logged.
public struct SignedAttachmentLinks: Equatable, Sendable {
    public let url: URL
    public let thumbURL: URL?
    public let previewURL: URL?
    public let expiresAt: Date

    public init(url: URL, thumbURL: URL?, previewURL: URL?, expiresAt: Date) {
        self.url = url
        self.thumbURL = thumbURL
        self.previewURL = previewURL
        self.expiresAt = expiresAt
    }
}

public struct AttachmentLightboxSelection: Identifiable, Sendable {
    public let id: UUID
    public let messageID: String
    public let images: [FeedAttachment]
    public let initialFileID: String

    public init(id: UUID = UUID(), messageID: String, images: [FeedAttachment], initialFileID: String) {
        self.id = id
        self.messageID = messageID
        self.images = images
        self.initialFileID = initialFileID
    }
}

public enum SignedFileLink: Equatable, Sendable {
    case signed(SignedAttachmentLinks)
    case unavailable
}

/// Only what the storage download needs of its answer; the response object itself never leaves
/// the network implementation.
public struct AttachmentNetworkResponse: Equatable, Sendable {
    public let statusCode: Int

    public init(statusCode: Int) {
        self.statusCode = statusCode
    }
}

/// A plain storage client: no API middleware, and in particular no access token. Requests passed
/// here carry only what `AttachmentStore` put on them, which is nothing but the presigned URL.
public protocol AttachmentNetwork: Sendable {
    func data(for request: URLRequest) async throws -> (Data, AttachmentNetworkResponse)
    func download(for request: URLRequest) async throws -> (URL, AttachmentNetworkResponse)
}

/// URLSession against the storage host. Ephemeral, without a cache, cookies or credentials: a
/// signed URL must not pick up state belonging to the app or another account.
public struct URLSessionAttachmentNetwork: AttachmentNetwork {
    private let session: URLSession

    public init() {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.urlCache = nil
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        session = URLSession(configuration: configuration)
    }

    public func data(for request: URLRequest) async throws -> (Data, AttachmentNetworkResponse) {
        let (data, response) = try await session.data(for: request)
        return (data, AttachmentNetworkResponse(statusCode: (response as? HTTPURLResponse)?.statusCode ?? -1))
    }

    public func download(for request: URLRequest) async throws -> (URL, AttachmentNetworkResponse) {
        let (url, response) = try await session.download(for: request)
        return (url, AttachmentNetworkResponse(statusCode: (response as? HTTPURLResponse)?.statusCode ?? -1))
    }
}

public enum AttachmentFailure: Error, Equatable, Sendable {
    case invalidResponse
    case unavailable
    case downloadFailed
    case imageFailed
}

public enum AttachmentImageUse: Equatable, Hashable, Sendable {
    case feed
    case fullScreen

    var maxPixelSize: Int {
        switch self {
        case .feed: return 640
        case .fullScreen: return 1280
        }
    }
}

public struct AttachmentImageKey: Equatable, Hashable, Sendable {
    public let fileID: String
    public let use: AttachmentImageUse

    public init(fileID: String, use: AttachmentImageUse) {
        self.fileID = fileID
        self.use = use
    }
}

public enum AttachmentImageState {
    case loading
    case loaded(CGImage)
    case failed

    public var image: CGImage? {
        if case .loaded(let image) = self { return image }
        return nil
    }
}

public enum AttachmentDownloadState: Equatable, Sendable {
    case downloading
    case ready(URL)
    case failed
}

private struct SendableImage: @unchecked Sendable {
    let image: CGImage?
}

/// Attachments of one sign-in (UL-616): batched signing of short-lived links, in-memory images
/// downsampled through ImageIO, and downloaded files in a cache directory that is wiped before
/// another account can use the device. The store itself belongs to one `Client`, so it can never
/// send an API request under a later sign-in.
@MainActor
@Observable
public final class AttachmentStore {
    public private(set) var images: [AttachmentImageKey: AttachmentImageState] = [:]
    public private(set) var downloadStates: [String: AttachmentDownloadState] = [:]
    public var viewer: AttachmentLightboxSelection?
    var cachedLinkCountForTests: Int { linkCache.count }

    public let accountID: String
    private let client: Client
    private let network: any AttachmentNetwork
    private let cacheRoot: URL
    private let clock: any PauseClock
    private let batchWindow: Duration
    /// Tests shorten the web's retry pauses; production uses the defaults.
    var unavailableRetryPauseForTests: Duration = .seconds(5)
    var signRetryPauseForTests: Duration = .seconds(1)
    private var generation = 0
    private var active = true

    private struct CachedLink {
        let link: SignedFileLink
        let refreshAfter: ContinuousClock.Instant
        let usableUntil: ContinuousClock.Instant?
    }

    private enum LinkState {
        case queued
        case signing
    }

    private typealias LinkContinuation = CheckedContinuation<SignedFileLink, any Error>
    private var linkCache: [String: CachedLink] = [:]
    private var linkContinuations: [String: [LinkContinuation]] = [:]
    private var linkStates: [String: LinkState] = [:]
    private var queuedLinkIDs: [String] = []
    private var linkFlushTask: Task<Void, Never>?
    private var failedLinkIDs: Set<String> = []
    private var imageTasks: [AttachmentImageKey: Task<CGImage?, Never>] = [:]
    private var imageAttachments: [AttachmentImageKey: FeedAttachment] = [:]
    private var downloadTasks: [String: Task<URL, any Error>] = [:]

    /// The shared cache root of the app. `nil` in the initializer uses an unshared temporary root
    /// instead; production passes this root together with `clearAtStart`, so files left by an
    /// aborted sign-out are removed before use.
    public static var defaultCacheRoot: URL {
        let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base.appendingPathComponent("MessageAttachments", isDirectory: true)
    }

    public init(
        client: Client, accountID: String, cacheRoot: URL? = nil,
        network: any AttachmentNetwork = URLSessionAttachmentNetwork(),
        clock: any PauseClock = SystemPauseClock(),
        batchWindow: Duration = .milliseconds(10), clearAtStart: Bool = false
    ) {
        self.client = client
        self.accountID = accountID
        self.cacheRoot = cacheRoot
            ?? FileManager.default.temporaryDirectory.appendingPathComponent(
                "attachments-\(UUID().uuidString)", isDirectory: true)
        self.network = network
        self.clock = clock
        self.batchWindow = batchWindow
        if clearAtStart { try? FileManager.default.removeItem(at: self.cacheRoot) }
    }

    /// One signed answer, fresh or newly batched. Ids asked for in the same small window go into
    /// one `POST /files/sign`, split at the API's 100-id limit.
    public func signedLink(for fileID: String) async throws -> SignedFileLink {
        try ensureActive()
        if let cached = linkCache[fileID], cached.refreshAfter > clock.now {
            return cached.link
        }
        do {
            return try await withCheckedThrowingContinuation { continuation in
                queueSigning(for: fileID)
                linkContinuations[fileID, default: []].append(continuation)
            }
        } catch {
            if !(error is CancellationError), active, let cached = linkCache[fileID],
                case .signed = cached.link, let usableUntil = cached.usableUntil, usableUntil > clock.now
            {
                return cached.link
            }
            throw error
        }
    }

    public func reconnect() {
        guard active else { return }
        for fileID in failedLinkIDs { queueSigning(for: fileID) }
        for (key, state) in images {
            guard case .failed = state, let attachment = imageAttachments[key] else { continue }
            Task { await self.loadImage(for: attachment, use: key.use) }
        }
    }

    private func queueSigning(for fileID: String) {
        if linkStates[fileID] == nil {
            linkStates[fileID] = .queued
            queuedLinkIDs.append(fileID)
        }
        scheduleLinkFlush()
    }

    private func scheduleLinkFlush() {
        guard linkFlushTask == nil else { return }
        let window = batchWindow
        linkFlushTask = Task { [weak self] in
            try? await Task.sleep(for: window)
            guard !Task.isCancelled else { return }
            await self?.flushLinks()
        }
    }

    private func flushLinks() async {
        linkFlushTask = nil
        let ids = queuedLinkIDs
        queuedLinkIDs = []
        let generation = generation
        guard !ids.isEmpty else { return }
        for start in stride(from: 0, to: ids.count, by: 100) {
            let chunk = Array(ids[start..<min(start + 100, ids.count)])
            for id in chunk { linkStates[id] = .signing }
            var signError: (any Error)?
            for attempt in 0..<Self.signAttempts {
                do {
                    let answer = try await client.filesSign(body: .json(.init(ids: chunk))).ok.body.json
                    // A sign answer that lands after sign-out must not refill the memory the wipe
                    // just cleared; its waiters were cancelled there already.
                    guard generation == self.generation else { return }
                    complete(chunk, response: answer)
                    signError = nil
                    break
                } catch {
                    signError = error
                    guard attempt + 1 < Self.signAttempts,
                        let pause = retryPause(after: attempt, error: error)
                    else { break }
                    await clock.pause(until: clock.now + pause)
                    if Task.isCancelled { break }
                }
            }
            if let signError {
                guard generation == self.generation else { return }
                fail(chunk, with: signError)
            }
        }
    }

    private static let signAttempts = 3
    private static let longestSignRetryWait: Duration = .seconds(60)

    private func retryPause(after failedAttempt: Int, error: any Error) -> Duration? {
        let backoff = signRetryPauseForTests * (1 << failedAttempt)
        guard let asked = error.apiError?.retryAfter else { return backoff }
        let wait = Duration.milliseconds((min(asked, 1e9) * 1000).rounded(.up))
        return wait <= Self.longestSignRetryWait ? max(wait, backoff) : nil
    }

    private func complete(
        _ ids: [String],
        response: Operations.FilesSign.Output.Ok.Body.JsonPayload
    ) {
        var byID: [String: SignedFileLink] = [:]
        for file in response.files {
            switch file {
            case .case1(let signed):
                guard let url = Self.remoteURL(signed.url) else {
                    byID[signed.id] = .unavailable
                    continue
                }
                byID[signed.id] = .signed(
                    SignedAttachmentLinks(
                        url: url, thumbURL: signed.thumbUrl.flatMap(Self.remoteURL),
                        previewURL: signed.previewUrl.flatMap(Self.remoteURL), expiresAt: response.expiresAt))
            case .case2(let unavailable):
                byID[unavailable.id] = .unavailable
            case .unknown:
                // A variant added after this build carries no trustworthy id here; the missing
                // requested id below becomes unavailable rather than guessing.
                continue
            }
        }
        let answeredAt = clock.now
        for id in ids {
            let link = byID[id] ?? .unavailable
            cache(link, for: id, answeredAt: answeredAt)
            failedLinkIDs.remove(id)
            linkStates[id] = nil
            let continuations = linkContinuations.removeValue(forKey: id) ?? []
            for continuation in continuations { continuation.resume(returning: link) }
        }
    }

    private func cache(_ link: SignedFileLink, for id: String, answeredAt: ContinuousClock.Instant) {
        let refreshAfter: ContinuousClock.Instant
        let usableUntil: ContinuousClock.Instant?
        switch link {
        case .signed:
            refreshAfter = answeredAt + .seconds(480)
            usableUntil = answeredAt + .seconds(600)
        case .unavailable:
            refreshAfter = answeredAt + .seconds(5)
            usableUntil = nil
        }
        linkCache[id] = CachedLink(link: link, refreshAfter: refreshAfter, usableUntil: usableUntil)
    }

    private func fail(_ ids: [String], with error: any Error) {
        for id in ids {
            failedLinkIDs.insert(id)
            linkStates[id] = nil
            let continuations = linkContinuations.removeValue(forKey: id) ?? []
            for continuation in continuations { continuation.resume(throwing: error) }
        }
    }

    private func invalidateLink(for fileID: String) {
        linkCache[fileID] = nil
    }

    public func closeViewerUnlessVisible(in messages: [FeedMessage], canSend: Bool) {
        guard let selection = viewer else { return }
        guard canSend,
            let message = messages.first(where: { $0.id == selection.messageID }),
            message.deletedAt == nil
        else {
            viewer = nil
            return
        }
    }

    /// Loads and caches an image, downsampled with ImageIO before it reaches memory as a bitmap.
    /// A storage refusal retries once with a newly signed link: most often the cached link expired
    /// while its row stayed on screen.
    @discardableResult
    public func loadImage(for attachment: FeedAttachment, use: AttachmentImageUse) async -> CGImage? {
        let key = AttachmentImageKey(fileID: attachment.fileId, use: use)
        imageAttachments[key] = attachment
        if let image = images[key]?.image { return image }
        if let task = imageTasks[key] { return await task.value }
        images[key] = .loading
        let generation = generation
        let task = Task<CGImage?, Never> { [weak self] in
            guard let self else { return nil }
            return await self.fetchImage(for: attachment, use: use, key: key, generation: generation)
        }
        imageTasks[key] = task
        let image = await task.value
        imageTasks[key] = nil
        return image
    }

    private func fetchImage(
        for attachment: FeedAttachment, use: AttachmentImageUse, key: AttachmentImageKey, generation: Int
    ) async -> CGImage? {
        // The web asks again twice, five seconds apart: the object can still be settling when
        // `file:ready` arrives. Only then is the image unavailable.
        for attempt in 0...2 {
            do {
                guard generation == self.generation else { return nil }
                let signed = try await signedLink(for: attachment.fileId)
                guard case .signed(let links) = signed else {
                    // The web shows the unavailable placeholder at once while its two quiet retries
                    // continue; a later success replaces it without moving the reserved box.
                    images[key] = .failed
                    if attempt < 2 {
                        invalidateLink(for: attachment.fileId)
                        try await Task.sleep(for: unavailableRetryPauseForTests)
                        guard generation == self.generation else { return nil }
                        continue
                    }
                    return nil
                }
                let remote = use == .feed ? links.thumbURL ?? links.url : links.previewURL ?? links.url
                var request = URLRequest(url: remote)
                request.cachePolicy = .reloadIgnoringLocalCacheData
                let (data, response) = try await network.data(for: request)
                guard generation == self.generation else { return nil }
                if (200..<300).contains(response.statusCode) {
                    let maxPixelSize = use.maxPixelSize
                    let decoded = await Task.detached(priority: .utility) {
                        SendableImage(image: Self.downsample(data: data, maxPixelSize: maxPixelSize))
                    }.value
                    guard generation == self.generation else { return nil }
                    if let image = decoded.image {
                        images[key] = .loaded(image)
                        return image
                    }
                }
                if attempt == 0, [401, 403, 404].contains(response.statusCode) {
                    invalidateLink(for: attachment.fileId)
                    continue
                }
            } catch {
                if generation != self.generation || error is CancellationError { return nil }
            }
            break
        }
        images[key] = .failed
        return nil
    }

    private nonisolated static func downsample(data: Data, maxPixelSize: Int) -> CGImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        let options: [String: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways as String: true,
            kCGImageSourceCreateThumbnailWithTransform as String: true,
            kCGImageSourceThumbnailMaxPixelSize as String: maxPixelSize,
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }

    /// Downloads the original through `GET /files/:fileId/download`, then follows the fresh
    /// presigned URL with the plain storage client. The file name is sanitised before it is used
    /// as a path component.
    @discardableResult
    public func download(_ attachment: FeedAttachment, asAttachment: Bool = false) async throws -> URL {
        try ensureActive()
        if case .ready(let url) = downloadStates[attachment.fileId] {
            if FileManager.default.fileExists(atPath: url.path) { return url }
            // Caches may be purged under storage pressure; the memory state alone is not a file.
            downloadStates[attachment.fileId] = nil
        }
        if let task = downloadTasks[attachment.fileId] { return try await task.value }
        downloadStates[attachment.fileId] = .downloading
        let generation = generation
        let task = Task<URL, any Error> { [weak self] in
            guard let self else { throw CancellationError() }
            return try await self.performDownload(attachment, asAttachment: asAttachment, generation: generation)
        }
        downloadTasks[attachment.fileId] = task
        do {
            let url = try await task.value
            downloadTasks[attachment.fileId] = nil
            return url
        } catch {
            downloadTasks[attachment.fileId] = nil
            throw error
        }
    }

    private func performDownload(_ attachment: FeedAttachment, asAttachment: Bool, generation: Int) async throws -> URL {
        do {
            let disposition: Operations.FilesDownload.Input.Query.AsPayload? = asAttachment
                ? .init(value1: .attachment) : nil
            let answer = try await client.filesDownload(
                path: .init(fileId: attachment.fileId),
                query: .init(_as: disposition)
            ).ok.body.json
            guard generation == self.generation else { throw CancellationError() }
            guard let remote = Self.remoteURL(answer.url) else { throw AttachmentFailure.invalidResponse }
            var request = URLRequest(url: remote)
            request.cachePolicy = .reloadIgnoringLocalCacheData
            let (temporary, response) = try await network.download(for: request)
            guard generation == self.generation else {
                try? FileManager.default.removeItem(at: temporary)
                throw CancellationError()
            }
            guard (200..<300).contains(response.statusCode) else {
                try? FileManager.default.removeItem(at: temporary)
                throw AttachmentFailure.downloadFailed
            }
            let attributes = try FileManager.default.attributesOfItem(atPath: temporary.path)
            if (attributes[.size] as? NSNumber)?.intValue != attachment.size {
                try? FileManager.default.removeItem(at: temporary)
                throw AttachmentFailure.invalidResponse
            }
            let folder = cacheRoot.appendingPathComponent(Self.safePathComponent(attachment.fileId), isDirectory: true)
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            let destination = folder.appendingPathComponent(Self.sanitizedFileName(attachment.name))
            try? FileManager.default.removeItem(at: destination)
            try FileManager.default.moveItem(at: temporary, to: destination)
            downloadStates[attachment.fileId] = .ready(destination)
            return destination
        } catch {
            if !(error is CancellationError), generation == self.generation {
                downloadStates[attachment.fileId] = .failed
            }
            throw error
        }
    }

    /// Storage links are web addresses by contract. A `file:` or another scheme must never reach
    /// URLSession here, whatever the api answered.
    private nonisolated static func remoteURL(_ string: String) -> URL? {
        guard let url = URL(string: string), let scheme = url.scheme?.lowercased(),
            scheme == "http" || scheme == "https"
        else { return nil }
        return url
    }

    /// A file name that cannot leave its folder or become a path control. The server contract
    /// already refuses separators; this is the client-side defence for a hostile or broken peer.
    public nonisolated static func sanitizedFileName(_ name: String) -> String {
        var cleaned = visibleFileName(name).trimmingCharacters(in: .whitespacesAndNewlines)
        while cleaned.hasPrefix(".") { cleaned.removeFirst() }
        if cleaned.isEmpty { return "attachment" }
        // The contract counts characters; APFS counts the bytes of one path component.
        if cleaned.utf8.count > 255 { cleaned = cappedFileName(cleaned) }
        return cleaned.isEmpty ? "attachment" : cleaned
    }

    public nonisolated static func displayFileName(_ name: String) -> String {
        let cleaned = visibleFileName(name).trimmingCharacters(in: .whitespacesAndNewlines)
        return cleaned.isEmpty ? "attachment" : cleaned
    }

    private nonisolated static func visibleFileName(_ name: String) -> String {
        let scalars = name.unicodeScalars.compactMap { scalar -> Character? in
            guard scalar != "/", scalar != "\\", !CharacterSet.controlCharacters.contains(scalar),
                !isBidiControl(scalar)
            else { return nil }
            return Character(scalar)
        }
        return String(scalars)
    }

    private nonisolated static func isBidiControl(_ scalar: Unicode.Scalar) -> Bool {
        scalar.value == 0x061c || (0x202a...0x202e).contains(scalar.value)
            || (0x2066...0x2069).contains(scalar.value)
    }

    private nonisolated static func cappedFileName(_ name: String) -> String {
        if let dot = name.lastIndex(of: "."), name.index(after: dot) < name.endIndex {
            let suffix = name[dot...]
            if suffix.utf8.count < 255 {
                let stem = byteCapped(String(name[..<dot]), bytes: 255 - suffix.utf8.count)
                if !stem.isEmpty { return stem + suffix }
            }
        }
        return byteCapped(name, bytes: 255)
    }

    private nonisolated static func byteCapped(_ name: String, bytes limit: Int) -> String {
        var capped = ""
        var bytes = 0
        for character in name {
            let width = character.utf8.count
            if bytes + width > limit { break }
            capped.append(character)
            bytes += width
        }
        return capped
    }


    private nonisolated static func safePathComponent(_ value: String) -> String {
        let allowed = value.unicodeScalars.map { scalar -> Character in
            if CharacterSet.alphanumerics.contains(scalar) || scalar == "-" || scalar == "_" {
                return Character(scalar)
            }
            return "_"
        }
        let component = String(allowed)
        return component.isEmpty ? "file" : component
    }

    private func ensureActive() throws {
        guard active else { throw CancellationError() }
    }

    /// Ends this sign-in's attachment state. Signed links are memory-only; downloaded files and
    /// decoded images are removed with it, so nothing crosses into another account.
    public func retire() {
        active = false
        generation += 1
        linkFlushTask?.cancel()
        linkFlushTask = nil
        for task in imageTasks.values { task.cancel() }
        imageTasks = [:]
        imageAttachments = [:]
        for task in downloadTasks.values { task.cancel() }
        downloadTasks = [:]
        for continuations in linkContinuations.values {
            for continuation in continuations { continuation.resume(throwing: CancellationError()) }
        }
        linkContinuations = [:]
        linkStates = [:]
        queuedLinkIDs = []
        linkCache = [:]
        failedLinkIDs = []
        images = [:]
        downloadStates = [:]
        viewer = nil
        try? FileManager.default.removeItem(at: cacheRoot)
    }
}
