import AVFoundation
import CoreGraphics
import Foundation
import ImageIO
import Synchronization
import UniformTypeIdentifiers

/// A picked file as its source handed it over: a copy in the upload's own folder.
public struct UploadOriginal: Sendable {
    let file: URL
    let name: String
    let contentType: UTType?

    public init(file: URL, name: String, contentType: UTType? = nil) {
        self.file = file
        self.name = name
        self.contentType = contentType
    }
}

/// Where a picked file's bytes come from. It is asked once, and again only if it failed.
public struct UploadSource: Sendable {
    /// Known before the bytes are there.
    let name: String?
    /// Puts the file into the folder. Any error but an `UploadFailure` means it was not handed over.
    let load: @Sendable (_ folder: URL) async throws -> UploadOriginal

    public init(name: String? = nil, load: @escaping @Sendable (_ folder: URL) async throws -> UploadOriginal) {
        self.name = name
        self.load = load
    }

    /// A file of the system's file picker. It may lie in iCloud: the coordinated read fetches it first.
    public static func file(_ url: URL) -> UploadSource {
        UploadSource(name: url.lastPathComponent) { folder in try await CoordinatedCopy().run(url, into: folder) }
    }

    /// A photo just taken; [jpeg] encodes it, off the main thread.
    public static func photo(name: String, jpeg: @escaping @Sendable () -> Data?) -> UploadSource {
        UploadSource(name: name) { folder in
            guard let data = jpeg() else { throw UploadFailure(.unreadable) }
            let file = folder.appending(path: "content.jpg")
            try UploadFiles.writing { try data.write(to: file) }
            return UploadOriginal(file: file, name: name, contentType: .jpeg)
        }
    }
}

/// A file that the system gives only for the length of a call (`Transferable`): copied at once, and
/// moved to its upload afterwards. The failure is kept, since the system may replace an error thrown
/// inside the call. The copy goes with the value: the system drops it when the load was cancelled.
public struct HandedOverFile: Sendable {
    private final class Folder: Sendable {
        let url: URL
        init(_ url: URL) { self.url = url }
        deinit { remove() }
        func remove() { UploadFiles.remove(url) }
    }

    private let folder: Folder
    private let copy: Result<UploadOriginal, UploadFailure>

    public init(_ file: URL, root: URL = UploadFiles.defaultRoot) {
        let folder = root.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        self.folder = Folder(folder)
        let name = file.lastPathComponent
        copy = Result {
            try UploadFiles.makeFolder(folder)
            let ending = UploadRules.fileExtension(UploadRules.uploadName(name))
            let target = folder.appending(path: ending.isEmpty ? "content" : "content.\(ending)")
            try UploadFiles.copy(file, to: target)
            return UploadOriginal(file: target, name: name)
        }.mapError { $0 as? UploadFailure ?? UploadFailure(.unreadable) }
    }

    /// Once: nothing is left of it here, whatever comes of the move.
    public func moved(into target: URL, contentType: UTType? = nil) throws -> UploadOriginal {
        defer { folder.remove() }
        let original = try copy.get()
        let file = target.appending(path: original.file.lastPathComponent)
        try UploadFiles.writing { try FileManager.default.moveItem(at: original.file, to: file) }
        return UploadOriginal(file: file, name: original.name, contentType: contentType)
    }
}

/// The copy to upload: what the server is told is measured on it, whatever the picker had said.
struct PreparedUpload: Sendable {
    let file: URL
    let name: String
    let mime: String
    let size: Int
    let preview: UploadPreview?
}

/// A small picture of the local copy; the server signs no link for a file that is in no message.
public struct UploadPreview: Equatable, @unchecked Sendable {
    /// Immutable.
    public let image: CGImage

    public static func == (left: UploadPreview, right: UploadPreview) -> Bool { left.image === right.image }
}

/// The files being uploaded, on the device: each in a folder of its own under a random name.
public enum UploadFiles {
    /// In the temporary directory: never in a backup, and the system may empty it.
    public static var defaultRoot: URL {
        FileManager.default.temporaryDirectory.appending(path: "uploads", directoryHint: .isDirectory)
    }

    /// Deletes [folder]; it may be gone already.
    static func remove(_ folder: URL) { try? FileManager.default.removeItem(at: folder) }

    static func makeFolder(_ folder: URL) throws {
        try writing { try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true) }
    }

    /// Tells a full device from a file that cannot be read.
    static func writing<T>(_ write: () throws -> T) throws -> T {
        do { return try write() } catch { throw UploadFailure(.noSpace) }
    }

    /// Copies [source] to [target]. A size told beforehand is only a claim: the copy stops right after
    /// the limit.
    public static func copy(_ source: URL, to target: URL) throws {
        let input: FileHandle
        do { input = try FileHandle(forReadingFrom: source) } catch { throw UploadFailure(.unreadable) }
        defer { try? input.close() }
        try copy(to: target) { try input.read(upToCount: $0) }
    }

    /// [read] gives up to so many bytes, none at the end.
    static func copy(to target: URL, read: (Int) throws -> Data?) throws {
        do {
            try writing { try Data().write(to: target) }
            let output = try writing { try FileHandle(forWritingTo: target) }
            defer { try? output.close() }
            var total = 0
            while true {
                let more = try autoreleasepool {
                    let block: Data?
                    do { block = try read(64 * 1024) } catch { throw UploadFailure(.unreadable) }
                    guard let block, !block.isEmpty else { return false }
                    total += block.count
                    guard total <= UploadRules.maxBytes else { throw UploadFailure(.tooLarge) }
                    try writing { try output.write(contentsOf: block) }
                    return true
                }
                if !more { return }
            }
        } catch {
            // Its part of the copy is of no use, and there may be no room left.
            remove(target)
            throw error
        }
    }

    static func size(of file: URL) -> Int? {
        ((try? FileManager.default.attributesOfItem(atPath: file.path(percentEncoded: false)))?[.size] as? NSNumber)?
            .intValue
    }

    /// Copies [source] into [folder] and converts what the server does not take. Throws an
    /// `UploadFailure` when the file cannot be sent, and leaves nothing in [folder] then: a retry
    /// starts anew, and what is left of a failed one would be in its way. [named] hears its name first.
    static func prepare(
        _ source: UploadSource, in folder: URL, named: @MainActor @Sendable (String) -> Void
    ) async throws -> PreparedUpload {
        do {
            return try await prepareAnew(source, in: folder, named: named)
        } catch {
            remove(folder)
            throw error
        }
    }

    private static func prepareAnew(
        _ source: UploadSource, in folder: URL, named: @MainActor @Sendable (String) -> Void
    ) async throws -> PreparedUpload {
        if let name = source.name { await named(UploadRules.uploadName(name)) }
        try makeFolder(folder)
        let original: UploadOriginal
        do {
            original = try await source.load(folder)
        } catch let failure as UploadFailure {
            throw failure
        } catch {
            throw UploadFailure(.notLoaded)
        }
        try Task.checkCancellation()
        let name = UploadRules.uploadName(original.name)
        await named(name)
        switch UploadRules.kind(name: name, contentType: original.contentType) {
        case .refused:
            throw UploadFailure(.type)
        case .allowed(let mime):
            return try await checked(original.file, name: name, mime: mime)
        case .heif:
            let jpeg = folder.appending(path: "converted.jpg")
            try await ImageWork.shared.convert(original.file, toJPEG: jpeg)
            remove(original.file)
            return try await checked(
                jpeg, name: UploadRules.converted(name, from: ["heic", "heif", "hif"], to: "jpg"), mime: "image/jpeg")
        case .quickTime:
            let video = folder.appending(path: "converted.mp4")
            try await rewrap(original.file, toMP4: video)
            remove(original.file)
            return try await checked(
                video, name: UploadRules.converted(name, from: ["mov", "qt"], to: "mp4"), mime: "video/mp4")
        }
    }

    private static func checked(_ file: URL, name: String, mime: String) async throws -> PreparedUpload {
        guard let size = size(of: file) else { throw UploadFailure(.unreadable) }
        guard size > 0 else { throw UploadFailure(.empty) }
        guard size <= UploadRules.maxBytes else { throw UploadFailure(.tooLarge) }
        let preview = mime.hasPrefix("image/") ? await ImageWork.shared.preview(of: file) : nil
        try Task.checkCancellation()
        return PreparedUpload(file: file, name: name, mime: mime, size: size, preview: preview)
    }

    /// The same video and sound in the other container, nothing encoded again.
    static func rewrap(_ movie: URL, toMP4 target: URL) async throws {
        guard let export = AVAssetExportSession(asset: AVURLAsset(url: movie), presetName: AVAssetExportPresetPassthrough)
        else { throw UploadFailure(.type) }
        do {
            try await export.export(to: target, as: .mp4)
        } catch {
            try Task.checkCancellation()
            throw UploadFailure((error as? AVError)?.code == .diskFull ? .noSpace : .type)
        }
    }
}

/// One picture at a time: a decoded photo takes up to 200 MB.
actor ImageWork {
    static let shared = ImageWork()

    /// 200 MB at 4 bytes each. A larger photo is decoded at a reduced size.
    static let maxPixels = 50_000_000.0
    private static let previewPixels = 160

    /// The longest side to decode a photo at.
    static func longestSide(width: Int, height: Int) -> Int {
        let scale = min(1, (maxPixels / (Double(width) * Double(height))).squareRoot())
        return max(1, Int((Double(max(width, height)) * scale).rounded(.down)))
    }

    /// Upright, without the camera's metadata (the place among them), as the picture is drawn anew.
    func convert(_ photo: URL, toJPEG target: URL) throws {
        try Task.checkCancellation()
        let data = NSMutableData()
        try autoreleasepool {
            guard let source = CGImageSourceCreateWithURL(photo as CFURL, nil),
                let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
                let width = properties[kCGImagePropertyPixelWidth] as? Int, width > 0,
                let height = properties[kCGImagePropertyPixelHeight] as? Int, height > 0,
                let image = Self.image(source, longestSide: Self.longestSide(width: width, height: height)),
                let output = CGImageDestinationCreateWithData(data, UTType.jpeg.identifier as CFString, 1, nil)
            else { throw UploadFailure(.type) }
            CGImageDestinationAddImage(
                output, image, [kCGImageDestinationLossyCompressionQuality: 0.9] as CFDictionary)
            guard CGImageDestinationFinalize(output) else { throw UploadFailure(.type) }
        }
        try UploadFiles.writing { try (data as Data).write(to: target) }
    }

    func preview(of file: URL) -> UploadPreview? {
        guard !Task.isCancelled else { return nil }
        return autoreleasepool {
            CGImageSourceCreateWithURL(file as CFURL, [kCGImageSourceShouldCache: false] as CFDictionary)
                .flatMap { Self.image($0, longestSide: Self.previewPixels) }.map(UploadPreview.init)
        }
    }

    private static func image(_ source: CGImageSource, longestSide: Int) -> CGImage? {
        CGImageSourceCreateThumbnailAtIndex(
            source, 0,
            [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceShouldCacheImmediately: true,
                kCGImageSourceThumbnailMaxPixelSize: longestSide,
            ] as CFDictionary)
    }
}

/// Reads a file of another app or of iCloud. The read may wait long for a download, so it has a thread
/// of its own and ends with the task.
private final class CoordinatedCopy: @unchecked Sendable {
    /// `cancel` may be called from any thread.
    private let coordinator = NSFileCoordinator()

    func run(_ url: URL, into folder: URL) async throws -> UploadOriginal {
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                DispatchQueue.global(qos: .userInitiated).async {
                    continuation.resume(with: Result { try self.copy(url, into: folder) })
                }
            }
        } onCancel: {
            coordinator.cancel()
        }
    }

    private func copy(_ url: URL, into folder: URL) throws -> UploadOriginal {
        // Only around the copy; false for a file that needs no permission.
        let opened = url.startAccessingSecurityScopedResource()
        defer { if opened { url.stopAccessingSecurityScopedResource() } }
        let name = url.lastPathComponent
        let contentType = (try? url.resourceValues(forKeys: [.contentTypeKey]))?.contentType
        // Not fetched from iCloud for nothing.
        guard UploadRules.kind(name: name, contentType: contentType) != .refused else { throw UploadFailure(.type) }
        // The conversions go by the extension too.
        let ending = UploadRules.fileExtension(UploadRules.uploadName(name))
        let target = folder.appending(path: ending.isEmpty ? "content" : "content.\(ending)")
        var problem: NSError?
        var copied: Result<Void, any Error>?
        coordinator.coordinate(readingItemAt: url, options: .withoutChanges, error: &problem) { file in
            copied = Result { try UploadFiles.copy(file, to: target) }
        }
        // No copy was tried: the provider could not fetch the file, offline for example.
        guard let copied else { throw UploadFailure(.notLoaded) }
        try copied.get()
        return UploadOriginal(file: target, name: name, contentType: contentType)
    }
}
