import Foundation
import OpenAPIRuntime
import UniformTypeIdentifiers

/// What a picked file must be before anything is asked of the server, which stays the judge (UL-614).
public enum UploadRules {
    /// `FILE_MAX_SIZE_BYTES` in packages/contracts/src/file.ts: 25 MiB.
    public static let maxBytes = 25 * 1024 * 1024
    /// `MESSAGE_ATTACHMENTS_MAX` in packages/contracts/src/message.ts.
    public static let maxFiles = 10

    /// What becomes of a file of some type.
    enum Kind: Equatable {
        /// Goes out as it is, under this type.
        case allowed(mime: String)
        /// A photo the server does not take as it is: it goes out as JPEG.
        case heif
        /// A video that only needs another container: it goes out as MP4.
        case quickTime
        case refused
    }

    /// `ALLOWED_FILE_TYPES` in packages/contracts/src/file.ts, by the extensions they usually have.
    private static let types = [
        "png": "image/png",
        "jpg": "image/jpeg",
        "jpeg": "image/jpeg",
        "gif": "image/gif",
        "webp": "image/webp",
        "pdf": "application/pdf",
        "zip": "application/zip",
        "docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "mp4": "video/mp4",
        "mp3": "audio/mpeg",
        "txt": "text/plain",
        "md": "text/markdown",
        "markdown": "text/markdown",
        "csv": "text/csv",
    ]
    private static let allowed = Set(types.values)
    private static let aliases = [
        "image/jpg": "image/jpeg",
        "audio/mp3": "audio/mpeg",
        "text/x-markdown": "text/markdown",
        "text/comma-separated-values": "text/csv",
    ]

    /// By the extension, from which the system takes the type as well; else by [contentType].
    static func kind(name: String, contentType: UTType?) -> Kind {
        let ending = fileExtension(name).lowercased()
        if let mime = types[ending] { return .allowed(mime: mime) }
        for type in [ending.isEmpty ? nil : UTType(filenameExtension: ending), contentType].compactMap({ $0 }) {
            if type.conforms(to: .heic) || type.conforms(to: .heif) { return .heif }
            if type.conforms(to: .quickTimeMovie) { return .quickTime }
            if let mime = type.preferredMIMEType?.lowercased() {
                let known = aliases[mime] ?? mime
                if allowed.contains(known) { return .allowed(mime: known) }
            }
        }
        return .refused
    }

    private static let nameMaxLength = 255

    /// A name the server takes (`FileName` in file.ts), cut before its extension when it is too long.
    /// The length counts as there: UTF-16 units.
    static func uploadName(_ name: String?, fallback: String = "file") -> String {
        let blank = CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "\u{FEFF}"))
        var scalars = String.UnicodeScalarView()
        let picked = (name ?? "").trimmingCharacters(in: blank).precomposedStringWithCanonicalMapping
        for scalar in picked.unicodeScalars {
            let refused = scalar == "/" || scalar == "\\" || scalar.value < 0x20 || scalar.value == 0x7F
            scalars.append(refused ? "_" : scalar)
        }
        let clean = String(scalars)
        guard !clean.isEmpty else { return fallback }
        guard clean.utf16.count > nameMaxLength else { return clean }
        let ending = fileExtension(clean)
        let suffix = (1...10).contains(ending.utf16.count) ? ".\(ending)" : ""
        var stem = clean.dropLast(suffix.count)
        while stem.utf16.count + suffix.utf16.count > nameMaxLength { stem.removeLast() }
        return stem + suffix
    }

    /// [name] once the file has been converted: another extension in place of [old] ones.
    static func converted(_ name: String, from old: Set<String>, to new: String) -> String {
        let ending = fileExtension(name)
        let stem = old.contains(ending.lowercased()) ? String(name.dropLast(ending.count + 1)) : name
        return uploadName("\(stem).\(new)")
    }

    static func fileExtension(_ name: String) -> String {
        name.lastIndex(of: ".").map { String(name[name.index(after: $0)...]) } ?? ""
    }
}

/// Why a file was not uploaded (the web's `UPLOAD_FAILURES` in upload-errors.ts).
public struct UploadFailure: Error, Equatable, Sendable {
    public enum Reason: Equatable, Sendable {
        case tooLarge
        case type
        /// The content is of another type than declared.
        case typeMismatch
        case empty
        /// The copy on the device cannot be read.
        case unreadable
        /// The photo library or the file's provider (iCloud) did not hand it over.
        case notLoaded
        /// The copy could not be written: the device is full.
        case noSpace
        /// The channel does not take files from this user.
        case forbidden
        case rateLimited
        /// The storage refused the link, a fresh one too.
        case expired
        case network
        case notUploaded
        case sizeMismatch
        case rejected
        /// The server is still checking it.
        case completing
        /// Everything else, a code of a newer server too.
        case failed

        /// Whether trying again can help.
        public var canRetry: Bool {
            switch self {
            case .tooLarge, .type, .typeMismatch, .empty, .unreadable, .forbidden: false
            case .notLoaded, .noSpace, .rateLimited, .expired, .network, .notUploaded, .sizeMismatch, .rejected,
                .completing, .failed: true
            }
        }
    }

    public let reason: Reason
    /// A retry waits until then: the server's time after a 429.
    public let retryAt: ContinuousClock.Instant?

    public init(_ reason: Reason, retryAt: ContinuousClock.Instant? = nil) {
        self.reason = reason
        self.retryAt = retryAt
    }

    /// The longest window of the api's limits; a longer wait is a mistake.
    private static let longestWait = 24.0 * 60 * 60

    /// What to tell about [error], met at [now].
    init(_ error: any Error, now: ContinuousClock.Instant) {
        if let failure = error as? UploadFailure {
            self = failure
        } else if let refusal = error as? StorageRefusal {
            self.init(refusal.status == 403 ? .expired : .failed)
        } else if let api = error.apiError {
            switch (api.status, api.code) {
            case (429, _):
                self.init(.rateLimited, retryAt: now + .seconds(min(api.retryAfter ?? 1, Self.longestWait)))
            // The file, not the channel: a new upload helps.
            case (_, "file.not_found"): self.init(.failed)
            case (403, _), (404, _): self.init(.forbidden)
            case (413, _): self.init(.tooLarge)
            case (_, "file.type_mismatch"): self.init(.typeMismatch)
            case (415, _): self.init(.type)
            case (_, "file.not_uploaded"): self.init(.notUploaded)
            case (_, "file.size_mismatch"): self.init(.sizeMismatch)
            case (_, "file.rejected"): self.init(.rejected)
            case (_, "file.completing"): self.init(.completing)
            default: self.init(.failed)
            }
        } else {
            self.init(error.isOffline ? .network : .failed)
        }
    }
}

/// The storage's answer to the PUT. Its body is XML and is never read.
struct StorageRefusal: Error, Equatable {
    let status: Int
}
