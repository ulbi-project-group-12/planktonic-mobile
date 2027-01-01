import APIClient
import Foundation
import Observation

/// The PUT of a file straight to the storage.
public protocol UploadNetwork: Sendable {
    /// The status of the answer. [sent] hears how many bytes have left, on any thread.
    func put(_ file: URL, with request: URLRequest, sent: @escaping @Sendable (Int64) -> Void) async throws -> Int
}

/// URLSession against the storage host, like `URLSessionAttachmentNetwork`: ephemeral, without a cache,
/// cookies or credentials, and none of the api client's headers. The link is signed for the exact type
/// and length: an upload from a file has a known length and is never chunked.
///
/// Not a background session: the link lives 300 seconds, and nothing could ask for `complete` while the
/// app is suspended.
public struct URLSessionUploadNetwork: UploadNetwork {
    public static let shared = URLSessionUploadNetwork()
    private let session: URLSession

    public init() {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.urlCache = nil
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        session = URLSession(configuration: configuration)
    }

    public func put(
        _ file: URL, with request: URLRequest, sent: @escaping @Sendable (Int64) -> Void
    ) async throws -> Int {
        let (_, response) = try await session.upload(for: request, fromFile: file, delegate: Delegate(sent: sent))
        return (response as? HTTPURLResponse)?.statusCode ?? -1
    }

    private final class Delegate: NSObject, URLSessionTaskDelegate, Sendable {
        let sent: @Sendable (Int64) -> Void

        init(sent: @escaping @Sendable (Int64) -> Void) { self.sent = sent }

        func urlSession(
            _ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64, totalBytesSent: Int64,
            totalBytesExpectedToSend: Int64
        ) {
            sent(totalBytesSent)
        }

        /// The link is for this host only.
        func urlSession(
            _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
            newRequest request: URLRequest
        ) async -> URLRequest? {
            nil
        }
    }
}

/// What the uploads of every channel share.
public struct UploadSupport: Sendable {
    let root: URL
    let network: any UploadNetwork

    public init(root: URL = UploadFiles.defaultRoot, network: any UploadNetwork = URLSessionUploadNetwork.shared) {
        self.root = root
        self.network = network
    }
}

public enum UploadState: Equatable, Sendable {
    /// Copied from where it was picked, and converted when needed.
    case preparing
    /// The percent stops short of 100: the server still checks the file once it is there.
    case uploading(percent: Int)
    /// The server has it: it can go out with a message.
    case ready(FeedAttachment)
    case failed(UploadFailure)

    public var failure: UploadFailure? { if case .failed(let failure) = self { failure } else { nil } }
    public var isReady: Bool { if case .ready = self { true } else { false } }
}

/// One file attached in a channel's composer.
public struct UploadItem: Equatable, Identifiable, Sendable {
    public let id: UUID
    /// Empty until its source has said it.
    public fileprivate(set) var name = ""
    /// Nil until it has been copied.
    public fileprivate(set) var size: Int?
    public fileprivate(set) var preview: UploadPreview?
    public fileprivate(set) var state = UploadState.preparing

    /// As the feed shows a file's name; nil while it is not known.
    public var displayName: String? { name.isEmpty ? nil : AttachmentStore.displayFileName(name) }
}

/// [count] picked files did not fit into the message, or none could be added to a full one (0);
/// [token] tells two equal answers apart.
public struct SkippedUploads: Equatable, Sendable {
    public let token: Int
    public let count: Int
}

/// The files attached in one channel's composer (UL-614). Like the draft they belong to the feed and
/// live in memory: uploads go on while another channel is open, and end with the feed (`channel:removed`,
/// another workspace) and with the sign-in. Each goes the web's way (file-uploads.ts): `upload-url`, the
/// PUT to the storage, `complete`. Once the storage has the bytes, a retry asks only `complete` again,
/// unless the server has no use for that file any more.
@MainActor
@Observable
public final class AttachmentUploads {
    @MainActor
    private final class Entry {
        let id = UUID()
        let source: UploadSource
        let folder: URL
        var task: Task<Void, Never>?
        var prepared: PreparedUpload?
        /// The server's file whose bytes the storage took: only `complete` is left.
        var storedID: String?
        /// Counts the PUTs: what an earlier one still reports is not this one's progress.
        var puts = 0
        /// The channel's returns when it was last asked for.
        var returnsAtStart = 0
        /// Times the channel was refused to it: each closes the channel, whose return tries the file again.
        var refusals = 0

        init(source: UploadSource, root: URL) {
            self.source = source
            folder = root.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        }
    }

    /// In the order picked.
    public private(set) var items: [UploadItem] = []
    /// When the last of them was picked, of `SavedOrder`.
    @ObservationIgnored private(set) var attachedAt = 0
    /// Picked files that were left out, until the list is changed again.
    public private(set) var skipped: SkippedUploads?

    /// The server gave a link for the channel, which it does only for its readers. The path of that request
    /// does not name the channel. `complete` proves nothing: a file that is done is answered to anybody who
    /// uploaded it, also once they are out.
    @ObservationIgnored var onAccess: (@MainActor () -> Void)?
    /// The server refused the channel to a request that was asked for at the given moment.
    @ObservationIgnored var onRefused: (@MainActor (Int) -> Void)?
    private static let refusalsLimit = 3

    private let client: Client
    private let channelID: String
    private let support: UploadSupport
    private let clock: any PauseClock
    @ObservationIgnored private var entries: [UUID: Entry] = [:]
    @ObservationIgnored private var retired = false
    @ObservationIgnored private var skips = 0
    /// How often the channel was closed and came back.
    @ObservationIgnored private var returns = 0
    /// So that the last of ten large files does not outlive its link while it waits for the network.
    @ObservationIgnored private var uploading = 0
    @ObservationIgnored private var queue: [CheckedContinuation<Void, Never>] = []
    @ObservationIgnored private var removeHeldUntil: ContinuousClock.Instant?

    private static let parallelUploads = 3
    /// The bar's end while `complete` is out.
    private nonisolated static let storedPercent = 95
    private static let completingPauses: [Duration] = [.seconds(1), .seconds(2), .seconds(4)]
    /// After a removal the next chip slides under the finger: a double tap must not take it along.
    static let removePause: Duration = .milliseconds(400)

    init(client: Client, channelID: String, support: UploadSupport, clock: any PauseClock) {
        self.client = client
        self.channelID = channelID
        self.support = support
        self.clock = clock
    }

    // MARK: the list

    /// How many more files the message takes.
    public var free: Int { max(0, UploadRules.maxFiles - items.count) }

    /// The files for a message, in the order picked; nil while one of them is uploading or has failed.
    public var ready: [FeedAttachment]? {
        var files: [FeedAttachment] = []
        for item in items {
            guard case .ready(let file) = item.state else { return nil }
            files.append(file)
        }
        return files
    }

    /// Starts uploading [sources]. Those past the limit of a message are left out, and `skipped` says so.
    /// False: the channel or the sign-in was over by the time they were picked, and none was taken.
    @discardableResult
    public func attach(_ sources: [UploadSource]) -> Bool {
        guard !sources.isEmpty else { return true }
        guard !retired else { return false }
        let added = sources.prefix(free).map { Entry(source: $0, root: support.root) }
        for entry in added {
            entries[entry.id] = entry
            items.append(UploadItem(id: entry.id))
            start(entry)
        }
        attachedAt = SavedOrder.next()
        skipped = nil
        if added.count < sources.count { noteSkipped(sources.count - added.count) }
        return true
    }

    /// "Attach" was pressed while the message holds all it can.
    public func noteFull() { noteSkipped(0) }

    private func noteSkipped(_ count: Int) {
        skips += 1
        skipped = SkippedUploads(token: skips, count: count)
    }

    /// Tries a failed file again, where that can help and the server's wait is over.
    public func retry(_ id: UUID) {
        guard let entry = entries[id], let failure = items.first(where: { $0.id == id })?.state.failure,
            failure.reason.canRetry, secondsLeft(until: failure.retryAt) == 0
        else { return }
        removeHeldUntil = clock.now + Self.removePause
        startAgain(entry)
    }

    /// The channel was closed for a moment: a file picked before or meanwhile was refused with it, and the
    /// reader could not try it again. Once for each return, unless the server refuses it again and again.
    func noteChannelBack() {
        returns += 1
        for item in items where item.state.failure?.reason == .forbidden {
            if let entry = entries[item.id], entry.refusals < Self.refusalsLimit { startAgain(entry) }
        }
    }

    /// A file that was given up after its refusals is tried again, in a closed channel once it is let in. The reader has
    /// no "Retry" for it.
    func renewTries(isOpen: Bool) {
        for item in items {
            guard let entry = entries[item.id], entry.refusals >= Self.refusalsLimit else { continue }
            entry.refusals = 0
            if isOpen, item.state.failure?.reason == .forbidden { startAgain(entry) }
        }
    }

    private func startAgain(_ entry: Entry) {
        update(entry) { $0.state = entry.prepared == nil ? .preparing : .uploading(percent: 0) }
        start(entry)
    }

    /// Takes a file out and ends its upload. A tap right after another removal or a Retry was meant for
    /// that one; an action chosen by name ([spoken], VoiceOver) never is.
    public func remove(_ id: UUID, spoken: Bool = false) {
        if !spoken {
            if let removeHeldUntil, clock.now < removeHeldUntil { return }
            removeHeldUntil = clock.now + Self.removePause
        }
        guard entries[id] != nil else { return }
        forget { $0.id == id }
        skipped = nil
    }

    /// The message with the files is in the outbox, which needs only the server's ids.
    func clear() {
        forget { _ in true }
        skipped = nil
    }

    /// The channel or the sign-in is over: nothing more is asked, shown or kept.
    func retire() {
        retired = true
        clear()
    }

    /// Whole seconds until [instant]; 0 when that is past or there is no wait.
    public func secondsLeft(until instant: ContinuousClock.Instant?) -> Int {
        guard let instant else { return 0 }
        let left = instant - clock.now
        guard left > .zero else { return 0 }
        return Int(left.components.seconds) + (left.components.attoseconds > 0 ? 1 : 0)
    }

    private func forget(where gone: (UploadItem) -> Bool) {
        for item in items where gone(item) {
            guard let entry = entries.removeValue(forKey: item.id) else { continue }
            entry.task?.cancel()
            UploadFiles.remove(entry.folder)
        }
        items.removeAll(where: gone)
    }

    private func isKnown(_ entry: Entry) -> Bool { entries[entry.id] === entry }

    /// Nothing for a file that is not in the list any more.
    private func update(_ entry: Entry, _ change: (inout UploadItem) -> Void) {
        guard isKnown(entry), let index = items.firstIndex(where: { $0.id == entry.id }) else { return }
        change(&items[index])
    }

    // MARK: one file

    private func start(_ entry: Entry) {
        entry.returnsAtStart = returns
        entry.task = Task { await run(entry) }
    }

    private func run(_ entry: Entry) async {
        let state: UploadState
        do {
            state = .ready(try await upload(entry))
        } catch {
            state = .failed(UploadFailure(error, now: clock.now))
        }
        // Deleted already, but a copy that was being written then may have come after.
        guard isKnown(entry) else { return UploadFiles.remove(entry.folder) }
        // Asked for before the channel came back, which could not know of it.
        if state.failure?.reason == .forbidden, entry.returnsAtStart != returns, entry.refusals < Self.refusalsLimit {
            return startAgain(entry)
        }
        update(entry) { $0.state = state }
    }

    private func upload(_ entry: Entry) async throws -> FeedAttachment {
        let file = try await prepared(entry)
        try await takeSlot()
        defer { releaseSlot() }
        if let id = entry.storedID {
            update(entry) { $0.state = .uploading(percent: Self.storedPercent) }
            do {
                return try await complete(id)
            } catch {
                guard Self.needsNewUpload(error) else { throw error }
                entry.storedID = nil
            }
        }
        let id = try await store(entry, file)
        entry.storedID = id
        update(entry) { $0.state = .uploading(percent: Self.storedPercent) }
        return try await complete(id)
    }

    private func prepared(_ entry: Entry) async throws -> PreparedUpload {
        if let prepared = entry.prepared { return prepared }
        try Task.checkCancellation()
        let file = try await UploadFiles.prepare(entry.source, in: entry.folder) { [weak self] name in
            self?.update(entry) { $0.name = name }
        }
        try Task.checkCancellation()
        entry.prepared = file
        update(entry) {
            ($0.name, $0.size, $0.preview, $0.state) = (file.name, file.size, file.preview, .uploading(percent: 0))
        }
        return file
    }

    /// The bytes into the storage; the id of the server's file. A link that ran out is replaced once.
    private func store(_ entry: Entry, _ file: PreparedUpload) async throws -> String {
        var renewed = false
        while true {
            try Task.checkCancellation()
            // The system may empty the directory at any time; the server is told this size.
            guard UploadFiles.size(of: file.file) == file.size else { throw UploadFailure(.unreadable) }
            entry.puts += 1
            let put = entry.puts
            update(entry) { $0.state = .uploading(percent: 0) }
            let askedAt = SavedOrder.next()
            let issued: Operations.FilesCreateUploadUrl.Output.Created.Body.JsonPayload
            do {
                issued = try await RefusedPlaces.$unnamed.withValue([.channel(channelID)]) {
                    try await client.filesCreateUploadUrl(
                        body: .json(.init(channelId: channelID, mime: file.mime, name: file.name, size: file.size))
                    ).created.body.json
                }
            } catch {
                if MessageFeed.saysChannelNotFound(error) {
                    entry.refusals += 1
                    onRefused?(askedAt)
                }
                throw error
            }
            entry.refusals = 0
            onAccess?()
            try Task.checkCancellation()
            guard let url = URL(string: issued.uploadUrl) else { throw UploadFailure(.failed) }
            var request = URLRequest(url: url)
            request.httpMethod = "PUT"
            request.setValue(issued.uploadHeaders.contentType, forHTTPHeaderField: "Content-Type")
            let status = try await support.network.put(file.file, with: request) { [weak self] sent in
                let percent = Int(sent * Int64(Self.storedPercent) / Int64(file.size))
                Task { @MainActor in self?.progress(entry, put: put, percent: percent) }
            }
            try Task.checkCancellation()
            if (200..<300).contains(status) { return issued.file.id }
            guard status == 403, !renewed else { throw StorageRefusal(status: status) }
            renewed = true
        }
    }

    private func progress(_ entry: Entry, put: Int, percent: Int) {
        guard entry.puts == put else { return }
        update(entry) { item in
            // A report may come late, after a later one.
            guard case .uploading(let shown) = item.state, percent > shown else { return }
            item.state = .uploading(percent: min(percent, Self.storedPercent))
        }
    }

    /// An image is still PENDING then, for its previews, and can be sent.
    private func complete(_ id: String) async throws -> FeedAttachment {
        var pauses = Self.completingPauses[...]
        while true {
            try Task.checkCancellation()
            do {
                let file = try await RefusedPlaces.$unnamed.withValue([.channel(channelID)]) {
                    try await client.filesComplete(path: .init(fileId: id)).ok.body.json
                }
                try Task.checkCancellation()
                let status = FeedAttachmentStatus(rawValue: file.status)
                guard status != .rejected else { throw APIError(status: 409, code: "file.rejected") }
                return FeedAttachment(
                    fileId: file.id, name: file.name, mime: file.mime, size: file.size, status: status)
            } catch {
                // Another call holds the file: an earlier one of ours, whose answer was lost.
                guard error.apiError?.code == "file.completing", let pause = pauses.popFirst() else { throw error }
                await clock.pause(until: clock.now + pause)
            }
        }
    }

    /// `complete` says that the file is gone, never arrived or was refused for good.
    private static func needsNewUpload(_ error: any Error) -> Bool {
        guard let api = error.apiError else { return false }
        return api.status == 404 || api.code == "file.not_uploaded" || api.code == "file.rejected"
    }

    private func takeSlot() async throws {
        if uploading < Self.parallelUploads {
            uploading += 1
        } else {
            // Whoever ends hands its slot over.
            await withCheckedContinuation { queue.append($0) }
        }
        if Task.isCancelled {
            releaseSlot()
            throw CancellationError()
        }
    }

    private func releaseSlot() {
        if queue.isEmpty { uploading -= 1 } else { queue.removeFirst().resume() }
    }
}
