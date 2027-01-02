import APIClient
import CoreGraphics
import Foundation
import ImageIO
import Observation
import OSLog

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
    case ready(width: Int?, height: Int?)
    case rejected
}

/// Settlements by file id, so an answer read before one cannot bring PENDING back. The oldest are
/// forgotten past the limit.
struct AttachmentSettlementMemory {
    private var settlements: [String: AttachmentSettlement] = [:]
    private var order: [String] = []
    private let limit: Int

    init(limit: Int) { self.limit = limit }

    subscript(fileID: String) -> AttachmentSettlement? { settlements[fileID] }

    mutating func remember(_ settlement: AttachmentSettlement, for fileID: String) {
        if settlements.updateValue(settlement, forKey: fileID) == nil { order.append(fileID) }
        if order.count > limit { settlements[order.removeFirst()] = nil }
    }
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
    /// The viewer belongs to the sign-in, which several windows share: only this channel shows it.
    public let channelID: String
    public let messageID: String
    public let seq: Int64
    public let images: [FeedAttachment]
    public let initialFileID: String

    public init(
        id: UUID = UUID(), channelID: String, messageID: String, seq: Int64, images: [FeedAttachment],
        initialFileID: String
    ) {
        self.id = id
        self.channelID = channelID
        self.messageID = messageID
        self.seq = seq
        self.images = images
        self.initialFileID = initialFileID
    }

    /// The page of [fileID] and its neighbours: what the viewer shows or can show with one swipe.
    public func pages(around fileID: String) -> [FeedAttachment] {
        guard let index = images.firstIndex(where: { $0.fileId == fileID }) else { return Array(images.prefix(1)) }
        return Array(images[max(0, index - 1)...min(images.count - 1, index + 1)])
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
        case .feed: return 320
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

/// Exactly-one completion shared by a waiting row and its cancellation handler.
private final class ImageWaiterToken: @unchecked Sendable {
    private let lock = NSLock()
    private var finished = false

    func finishOnce() -> Bool {
        lock.withLock {
            if finished { return false }
            finished = true
            return true
        }
    }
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
    public var viewer: AttachmentLightboxSelection? {
        didSet {
            // The closing cover still shows its image; it goes when the last cover disappears.
            if viewer == nil { evictUnusedFullScreenImages() }
        }
    }
    /// Of the viewer that `openImage` opened: it goes with the access to its channel.
    private var viewerBound: ChannelBound<UUID>?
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
    private var imageWaiters: [AttachmentImageKey: Set<UUID>] = [:]
    private var imageAttachments: [AttachmentImageKey: FeedAttachment] = [:]
    private var decodeFailedKeys: Set<AttachmentImageKey> = []
    private var imageLoadGenerations: [AttachmentImageKey: Int] = [:]
    private var imageAccesses: [AttachmentImageKey: Int] = [:]
    private var imageByteCounts: [AttachmentImageKey: Int] = [:]
    /// The longest side each decoded image was asked for, in pixels.
    private var imagePixelTargets: [AttachmentImageKey: Int] = [:]
    /// What one window shows: its images, with how many views show each, and its open channel.
    private struct Window {
        var images: [AttachmentImageKey: Int] = [:]
        var channel: String?
    }

    /// Nothing asks again for an image that leaves the cache under its view, so images on screen are
    /// never evicted, even when they alone exceed the limit. Kept by window: one that closes may not
    /// tell its views that they disappear.
    private var windows: [UUID: Window] = [:]
    private var nextImageAccess = 0
    private var feedImageBytes = 0
    private var fullScreenImageBytes = 0
    /// Tests lower these; production keeps enough for several screens, not the whole history.
    var feedImageByteLimit = 64 * 1024 * 1024
    var fullScreenImageByteLimit = 32 * 1024 * 1024
    var memoryWarningFeedByteLimit = 8 * 1024 * 1024
    var cachedImageBytesForTests: Int { feedImageBytes + fullScreenImageBytes }
    var imageWaiterCountForTests: Int { imageWaiters.values.reduce(0) { $0 + $1.count } }
    /// A decode can be held open in tests; production uses ImageIO directly.
    var decodeImageForTests: (@Sendable (Data, Int) async -> CGImage?)?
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
        if clearAtStart { Self.removeFiles(at: self.cacheRoot) }
    }

    /// Removes every download under [root]; false when some may be left. Whoever calls does not have
    /// to act on it: each sign-in, sign-out and signed-out start tries again.
    @discardableResult
    static func removeFiles(at root: URL) -> Bool {
        guard FileManager.default.fileExists(atPath: root.path) else { return true }
        do {
            try FileManager.default.removeItem(at: root)
            return true
        } catch {
            // The code only: the description holds file names.
            let error = error as NSError
            Logger(subsystem: Bundle.main.bundleIdentifier ?? "app", category: "attachments")
                .error("downloads not removed: \(error.domain, privacy: .public) \(error.code, privacy: .public)")
            return false
        }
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
            guard case .failed = state, !decodeFailedKeys.contains(key), let attachment = imageAttachments[key]
            else { continue }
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
                guard generation == self.generation else { return }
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
    private static let longestSignRetryWait: Duration = .seconds(30)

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
                guard let url = Self.imageRemoteURL(signed.url) else {
                    byID[signed.id] = .unavailable
                    continue
                }
                byID[signed.id] = .signed(
                    SignedAttachmentLinks(
                        url: url, thumbURL: signed.thumbUrl.flatMap(Self.imageRemoteURL),
                        previewURL: signed.previewUrl.flatMap(Self.imageRemoteURL), expiresAt: response.expiresAt))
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

    /// Opens one ready image full screen, paging through the ready images of its message.
    public func openImage(_ attachment: FeedAttachment, of message: FeedMessage, in feed: MessageFeed) {
        let images = message.attachments.filter { $0.isInlineImage && $0.status == .ready }
        // Not while the lists miss the channel: the viewer was closed with its access.
        guard feed.canSend, let seq = message.seq, images.contains(where: { $0.fileId == attachment.fileId }) else { return }
        let selection = AttachmentLightboxSelection(
            channelID: feed.channelID, messageID: message.id, seq: seq, images: images, initialFileID: attachment.fileId)
        guard let bound = ChannelBound(selection.id, over: feed) else { return }
        (viewerBound, viewer) = (bound, selection)
    }

    /// The open viewer, for the feed of [channelID] only.
    public func viewer(in channelID: String) -> AttachmentLightboxSelection? {
        guard let viewer = openViewer(in: channelID) else { return nil }
        guard let viewerBound else { return viewer }
        return viewerBound.shown == viewer.id ? viewer : nil
    }

    /// Also one that is not shown any more.
    private func openViewer(in channelID: String) -> AttachmentLightboxSelection? {
        viewer.flatMap { $0.channelID.caseInsensitiveCompare(channelID) == .orderedSame ? $0 : nil }
    }

    /// Closes the viewer of [channelID]; one that another window opened over its channel stays.
    public func closeViewer(in channelID: String) {
        if openViewer(in: channelID) != nil { viewer = nil }
    }

    /// A live deletion closes the viewer of that message, in every window. The feed may not have the
    /// message any more (the newest page replaced it after a long disconnect), so it cannot tell.
    public func messageDeleted(_ messageID: String, in channelID: String) {
        if viewer(in: channelID)?.messageID.caseInsensitiveCompare(messageID) == .orderedSame { viewer = nil }
    }

    /// Applies terminal feed facts to an open viewer. An empty replacement after a reconnect is
    /// only a gap being filled, not proof that the message disappeared, so the viewer stays open.
    public func closeViewerUnlessVisible(in channelID: String, messages: [FeedMessage], canSend: Bool) {
        guard let selection = openViewer(in: channelID) else { return }
        guard canSend else {
            viewer = nil
            return
        }
        guard let message = messages.first(where: { $0.id == selection.messageID }) else { return }
        if message.deletedAt != nil { viewer = nil }
    }

    /// [window] shows this channel until it shows another one or `channelLeft`. A feed that only
    /// disappears (a rotation rebuilds it, a cover may hide it) has not left.
    public func channelOpened(_ channelID: String, window: UUID) {
        guard active else { return }
        windows[window, default: Window()].channel = channelID.lowercased()
        closeViewerWithoutFeed()
    }

    /// The window went elsewhere. The viewer closes when the last window leaves its channel, so it
    /// does not open again on return.
    public func channelLeft(_ channelID: String, window: UUID) {
        guard windows[window]?.channel == channelID.lowercased() else { return }
        windows[window]?.channel = nil
        closeViewerWithoutFeed()
    }

    /// The window is gone: releases whatever its views still hold.
    public func windowClosed(_ window: UUID) {
        guard windows.removeValue(forKey: window) != nil else { return }
        closeViewerWithoutFeed()
        evictUnusedFullScreenImages()
        enforceImageCacheLimits()
    }

    private func closeViewerWithoutFeed() {
        guard let channel = viewer?.channelID.lowercased(),
            !windows.values.contains(where: { $0.channel == channel })
        else { return }
        viewer = nil
    }

    private func isOnScreen(_ key: AttachmentImageKey) -> Bool {
        windows.values.contains { $0.images[key] != nil }
    }

    /// A view of this image is on screen (or next to it) in [window] until `imageDisappeared`.
    public func imageAppeared(_ attachment: FeedAttachment, use: AttachmentImageUse, window: UUID) {
        guard active else { return }
        let key = AttachmentImageKey(fileID: attachment.fileId, use: use)
        windows[window, default: Window()].images[key, default: 0] += 1
    }

    /// The image may be evicted again; its view loads it anew when it comes back.
    public func imageDisappeared(_ attachment: FeedAttachment, use: AttachmentImageUse, window: UUID) {
        let key = AttachmentImageKey(fileID: attachment.fileId, use: use)
        guard let views = windows[window]?.images[key] else { return }
        windows[window]?.images[key] = views > 1 ? views - 1 : nil
        if use == .fullScreen { evictUnusedFullScreenImages() }
        enforceImageCacheLimits()
    }

    /// After a reconnect: asks whether the message of the open viewer was deleted meanwhile. A history
    /// window is not read again then, and the message may have left the feed. Its tombstone or lost
    /// access closes the viewer; an answer without the message proves nothing. False: ask again later. [onRefused] hears
    /// that the server refused the channel, and when that was asked for.
    public func checkViewer(onRefused: (_ channelID: String, _ askedAt: Int) -> Void = { _, _ in }) async -> Bool {
        guard active, let selection = viewer else { return true }
        let askedAt = SavedOrder.next()
        do {
            let page = try await client.messagesList(
                path: .init(channelId: selection.channelID),
                query: .init(aroundSeq: String(selection.seq), limit: "1")
            ).ok.body.json
            let deleted = page.messages.contains {
                $0.id.caseInsensitiveCompare(selection.messageID) == .orderedSame && $0.deletedAt != nil
            }
            if deleted, viewer?.id == selection.id { viewer = nil }
            return true
        } catch {
            if active, MessageFeed.closesChannel(error) { onRefused(selection.channelID, askedAt) }
            guard let api = error.apiError else { return false }
            // The lists may have failed to say it. A channel the reader may not see answers 404 with
            // this code; any other 404 is not about the channel.
            if api.status == 403 || (api.status == 404 && api.code == "channel.not_found"),
                viewer?.id == selection.id
            {
                viewer = nil
            }
            return (400..<500).contains(api.status) && api.status != 429
        }
    }

    /// Loads and caches an image, downsampled with ImageIO before it reaches memory as a bitmap.
    /// A storage refusal retries once with a newly signed link: most often the cached link expired
    /// while its row stayed on screen.
    @discardableResult
    public func loadImage(
        for attachment: FeedAttachment, use: AttachmentImageUse, displayScale: CGFloat = 3
    ) async -> CGImage? {
        guard active else { return nil }
        let key = AttachmentImageKey(fileID: attachment.fileId, use: use)
        let target = Self.pixelTarget(for: attachment, use: use, displayScale: displayScale)
        imageAttachments[key] = attachment
        if let image = images[key]?.image, !isTooSmall(key, for: target) {
            touchImage(key)
            return image
        }
        if let task = imageTasks[key] {
            let image = await awaitImage(task, for: key, loadGeneration: imageLoadGenerations[key] ?? 0)
            // The load under way may have been for a window with fewer pixels.
            guard image != nil, isTooSmall(key, for: target), !Task.isCancelled else { return image }
            return await loadImage(for: attachment, use: use, displayScale: displayScale)
        }
        // A smaller image stays on screen until the larger one is there.
        if images[key]?.image == nil { images[key] = .loading }
        let generation = generation
        let loadGeneration = imageLoadGenerations[key] ?? 0
        let task = Task<CGImage?, Never> { [weak self] in
            guard let self else { return nil }
            return await self.fetchImage(
                for: attachment, use: use, key: key, generation: generation, loadGeneration: loadGeneration,
                displayScale: displayScale)
        }
        imageTasks[key] = task
        return await awaitImage(task, for: key, loadGeneration: loadGeneration)
    }

    /// A row that leaves the screen cancels only its own wait. The shared fetch is cancelled once
    /// its last waiter is gone; a duplicate visible row keeps it alive.
    private func awaitImage(
        _ task: Task<CGImage?, Never>, for key: AttachmentImageKey, loadGeneration: Int
    ) async -> CGImage? {
        let waiter = UUID()
        let token = ImageWaiterToken()
        imageWaiters[key, default: []].insert(waiter)
        return await withTaskCancellationHandler {
            let image = await task.value
            if token.finishOnce() { finishImageWaiter(waiter, for: key, loadGeneration: loadGeneration) }
            return image
        } onCancel: {
            if token.finishOnce() {
                Task { await self.cancelImageWaiter(waiter, for: key, loadGeneration: loadGeneration) }
            }
        }
    }

    private func removeImageWaiter(_ waiter: UUID, for key: AttachmentImageKey) {
        imageWaiters[key]?.remove(waiter)
        if imageWaiters[key]?.isEmpty == true { imageWaiters[key] = nil }
    }

    private func finishImageWaiter(_ waiter: UUID, for key: AttachmentImageKey, loadGeneration: Int) {
        removeImageWaiter(waiter, for: key)
        // The new generation keeps the other waiters of this fetch away from a retry the first starts.
        guard (imageLoadGenerations[key] ?? 0) == loadGeneration else { return }
        imageTasks[key] = nil
        imageLoadGenerations[key, default: 0] += 1
    }

    private func cancelImageWaiter(_ waiter: UUID, for key: AttachmentImageKey, loadGeneration: Int) {
        removeImageWaiter(waiter, for: key)
        guard imageWaiters[key] == nil, let task = imageTasks[key],
            (imageLoadGenerations[key] ?? 0) == loadGeneration
        else { return }
        task.cancel()
        imageTasks[key] = nil
        imageLoadGenerations[key, default: 0] += 1
        // Nobody waits any more: no spinner, and no failure for a reconnect to retry.
        if images[key]?.image == nil { images[key] = nil }
    }

    private func imageWriteIsValid(key: AttachmentImageKey, generation: Int, loadGeneration: Int) -> Bool {
        generation == self.generation && (imageLoadGenerations[key] ?? 0) == loadGeneration
    }

    private func fetchImage(
        for attachment: FeedAttachment, use: AttachmentImageUse, key: AttachmentImageKey,
        generation: Int, loadGeneration: Int, displayScale: CGFloat
    ) async -> CGImage? {
        // The web asks again twice, five seconds apart: the object can still be settling when
        // `file:ready` arrives. Only then is the image unavailable.
        for attempt in 0...2 {
            do {
                guard imageWriteIsValid(key: key, generation: generation, loadGeneration: loadGeneration) else { return nil }
                let signed = try await signedLink(for: attachment.fileId)
                guard imageWriteIsValid(key: key, generation: generation, loadGeneration: loadGeneration) else { return nil }
                guard case .signed(let links) = signed else {
                    // The web shows the unavailable placeholder at once while its two quiet retries
                    // continue; a later success replaces it without moving the reserved box.
                    markImageFailed(key)
                    if attempt < 2 {
                        invalidateLink(for: attachment.fileId)
                        try await Task.sleep(for: unavailableRetryPauseForTests)
                        guard imageWriteIsValid(key: key, generation: generation, loadGeneration: loadGeneration) else { return nil }
                        continue
                    }
                    return nil
                }
                let remote = Self.remoteImageURL(for: links, attachment: attachment, use: use, displayScale: displayScale)
                var request = URLRequest(url: remote)
                request.cachePolicy = .reloadIgnoringLocalCacheData
                let (data, response) = try await network.data(for: request)
                guard imageWriteIsValid(key: key, generation: generation, loadGeneration: loadGeneration) else { return nil }
                if (200..<300).contains(response.statusCode) {
                    let maxPixelSize = Self.pixelTarget(for: attachment, use: use, displayScale: displayScale)
                    let decoded: CGImage?
                    if let decodeImageForTests {
                        decoded = await decodeImageForTests(data, maxPixelSize)
                    } else {
                        decoded = await Task.detached(priority: .utility) {
                            SendableImage(image: Self.downsample(data: data, maxPixelSize: maxPixelSize))
                        }.value.image
                    }
                    guard imageWriteIsValid(key: key, generation: generation, loadGeneration: loadGeneration) else { return nil }
                    if let image = decoded {
                        decodeFailedKeys.remove(key)
                        storeLoadedImage(image, for: key, pixelTarget: maxPixelSize)
                        return image
                    }
                    decodeFailedKeys.insert(key)
                }
                if attempt == 0, [401, 403, 404].contains(response.statusCode) {
                    invalidateLink(for: attachment.fileId)
                    continue
                }
            } catch {
                if !imageWriteIsValid(key: key, generation: generation, loadGeneration: loadGeneration)
                    || error is CancellationError
                { return nil }
            }
            break
        }
        guard imageWriteIsValid(key: key, generation: generation, loadGeneration: loadGeneration) else { return nil }
        markImageFailed(key)
        return nil
    }

    /// The web's srcset choice in miniature: the 320px thumb covers only small boxes; a feed box
    /// needing more device pixels asks for the 1280px preview and then downsamples it exactly.
    private nonisolated static func feedImagePixelTarget(
        for attachment: FeedAttachment, displayScale: CGFloat
    ) -> Int {
        let box = FeedAttachment.imageBoxSize(width: attachment.width, height: attachment.height)
        let scale = displayScale.isFinite && displayScale > 0 ? displayScale : 2
        let target = Int((max(box.width, box.height) * scale).rounded(.up))
        return min(AttachmentImageUse.fullScreen.maxPixelSize, max(1, target))
    }

    private nonisolated static func pixelTarget(
        for attachment: FeedAttachment, use: AttachmentImageUse, displayScale: CGFloat
    ) -> Int {
        use == .feed ? feedImagePixelTarget(for: attachment, displayScale: displayScale) : use.maxPixelSize
    }

    /// Windows on two displays share one image: it only ever grows, and not for a small difference.
    /// By the size asked for, since a small original never reaches it.
    private func isTooSmall(_ key: AttachmentImageKey, for target: Int) -> Bool {
        guard let loaded = imagePixelTargets[key] else { return false }
        return target * 4 > loaded * 5
    }

    private nonisolated static func remoteImageURL(
        for links: SignedAttachmentLinks, attachment: FeedAttachment, use: AttachmentImageUse,
        displayScale: CGFloat
    ) -> URL {
        switch use {
        case .feed:
            if feedImagePixelTarget(for: attachment, displayScale: displayScale) > AttachmentImageUse.feed.maxPixelSize {
                return links.previewURL ?? links.thumbURL ?? links.url
            }
            return links.thumbURL ?? links.previewURL ?? links.url
        case .fullScreen:
            return links.previewURL ?? links.url
        }
    }

    private func imageBytes(for use: AttachmentImageUse) -> Int {
        use == .feed ? feedImageBytes : fullScreenImageBytes
    }

    private func subtractImageBytes(_ bytes: Int, use: AttachmentImageUse) {
        if use == .feed {
            feedImageBytes -= bytes
        } else {
            fullScreenImageBytes -= bytes
        }
    }

    private func touchImage(_ key: AttachmentImageKey) {
        nextImageAccess += 1
        imageAccesses[key] = nextImageAccess
    }

    private func storeLoadedImage(_ image: CGImage, for key: AttachmentImageKey, pixelTarget: Int) {
        removeImageBytes(for: key)
        imagePixelTargets[key] = pixelTarget
        images[key] = .loaded(image)
        let bytes = image.bytesPerRow * image.height
        imageByteCounts[key] = bytes
        touchImage(key)
        if key.use == .feed {
            feedImageBytes += bytes
        } else {
            fullScreenImageBytes += bytes
        }
        enforceImageCacheLimits()
    }

    private func markImageFailed(_ key: AttachmentImageKey) {
        // Only the larger copy failed.
        guard images[key]?.image == nil else { return }
        removeImageBytes(for: key)
        images[key] = .failed
    }

    private func removeImageBytes(for key: AttachmentImageKey) {
        guard let bytes = imageByteCounts.removeValue(forKey: key) else { return }
        subtractImageBytes(bytes, use: key.use)
    }

    private func enforceImageCacheLimits() {
        trimImageCache(use: .feed, to: feedImageByteLimit)
        trimImageCache(use: .fullScreen, to: fullScreenImageByteLimit)
    }

    /// Evicts least-recently-used decoded images that no view shows. Images on screen may keep the
    /// cache over its limit; evicting and loading them again would never end.
    private func trimImageCache(use: AttachmentImageUse, to limit: Int) {
        while imageBytes(for: use) > limit {
            let candidates = imageByteCounts.filter { $0.key.use == use && !isOnScreen($0.key) }
            guard let oldest = candidates.min(by: {
                (imageAccesses[$0.key] ?? 0) < (imageAccesses[$1.key] ?? 0)
            })?.key else { break }
            evictImage(oldest)
        }
    }

    private func evictImage(_ key: AttachmentImageKey) {
        // A load whose waiter has not returned yet would otherwise stay here for good, and the next
        // one would wait for it instead of fetching.
        imageTasks.removeValue(forKey: key)?.cancel()
        imageWaiters[key] = nil
        images[key] = nil
        imageAttachments[key] = nil
        decodeFailedKeys.remove(key)
        removeImageBytes(for: key)
        imagePixelTargets[key] = nil
        imageAccesses[key] = nil
        imageLoadGenerations[key, default: 0] += 1
    }

    /// Full-screen bitmaps have no use once the viewer is closed and off screen. Cancelling their loads is safe:
    /// the bumped per-key generation prevents a late answer from filling the cache again.
    private func evictUnusedFullScreenImages() {
        guard viewer == nil,
            !windows.values.contains(where: { $0.images.keys.contains { $0.use == .fullScreen } })
        else { return }
        for key in Array(images.keys) where key.use == .fullScreen {
            evictImage(key)
        }
    }

    /// Memory pressure drops every image off screen but a small reserve of recent feed ones. Images
    /// on screen stay: they would be fetched and decoded again at once, which costs more memory than
    /// it frees and could bring the next warning.
    public func clearImagesForMemoryWarning() {
        trimImageCache(use: .fullScreen, to: 0)
        trimImageCache(use: .feed, to: memoryWarningFeedByteLimit)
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
    /// as a path component. [feed]: of the channel with the file, told when the server refuses it; without one the channel of the
    /// open viewer.
    @discardableResult
    public func download(_ attachment: FeedAttachment, asAttachment: Bool = false, in feed: MessageFeed? = nil) async throws -> URL {
        try ensureActive()
        if case .ready(let url) = downloadStates[attachment.fileId] {
            if FileManager.default.fileExists(atPath: url.path) { return url }
            // Caches may be purged under storage pressure; the memory state alone is not a file.
            downloadStates[attachment.fileId] = nil
        }
        if let task = downloadTasks[attachment.fileId] { return try await task.value }
        downloadStates[attachment.fileId] = .downloading
        let (generation, feed) = (generation, feed ?? viewerBound?.source)
        let task = Task<URL, any Error> { [weak self, weak feed] in
            guard let self else { throw CancellationError() }
            do {
                return try await self.performDownload(attachment, asAttachment: asAttachment, generation: generation)
            } catch {
                feed?.noteDownloadRefused(error)
                throw error
            }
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
            // Ours from here on, however this ends; after the move below nothing is left to remove.
            defer { try? FileManager.default.removeItem(at: temporary) }
            guard generation == self.generation else { throw CancellationError() }
            guard (200..<300).contains(response.statusCode) else { throw AttachmentFailure.downloadFailed }
            let attributes = try FileManager.default.attributesOfItem(atPath: temporary.path)
            if (attributes[.size] as? NSNumber)?.intValue != attachment.size {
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
    nonisolated static func remoteURL(_ string: String, allowHTTP: Bool = true) -> URL? {
        guard let url = URL(string: string), let scheme = url.scheme?.lowercased(),
            scheme == "https" || (allowHTTP && scheme == "http")
        else { return nil }
        return url
    }

    /// Images are restricted to https in release builds; Debug keeps http for a local fixture.
    private nonisolated static func imageRemoteURL(_ string: String) -> URL? {
        #if DEBUG
        return remoteURL(string, allowHTTP: true)
        #else
        return remoteURL(string, allowHTTP: false)
        #endif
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
        imageWaiters = [:]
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
        decodeFailedKeys = []
        imageLoadGenerations = [:]
        imageAccesses = [:]
        imageByteCounts = [:]
        imagePixelTargets = [:]
        windows = [:]
        feedImageBytes = 0
        fullScreenImageBytes = 0
        downloadStates = [:]
        viewer = nil
        Self.removeFiles(at: cacheRoot)
    }
}
