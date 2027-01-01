import AVFoundation
import Foundation
import ImageIO
import Testing
import UniformTypeIdentifiers

@testable import AppCore

/// UL-614: what is checked and converted on the device before any request.
struct UploadRulesTests {
    @Test(arguments: [
        ("a.PNG", "image/png"), ("a.jpg", "image/jpeg"), ("a.webp", "image/webp"), ("a.pdf", "application/pdf"),
        ("a.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
        ("a.mp4", "video/mp4"), ("a.mp3", "audio/mpeg"), ("a.md", "text/markdown"), ("a.csv", "text/csv"),
    ]) func theExtensionNamesTheType(name: String, mime: String) {
        #expect(UploadRules.kind(name: name, contentType: nil) == .allowed(mime: mime))
    }

    @Test func otherTypesAreConvertedOrRefused() {
        #expect(UploadRules.kind(name: "a.HEIC", contentType: nil) == .heif)
        #expect(UploadRules.kind(name: "a.heif", contentType: nil) == .heif)
        #expect(UploadRules.kind(name: "a.mov", contentType: nil) == .quickTime)
        // Without an extension the picker's type decides.
        #expect(UploadRules.kind(name: "photo", contentType: .jpeg) == .allowed(mime: "image/jpeg"))
        #expect(UploadRules.kind(name: "photo", contentType: .heic) == .heif)
        for name in ["a.svg", "a.m4a", "a.exe", "a.unknown", "a"] {
            #expect(UploadRules.kind(name: name, contentType: nil) == .refused, "\(name)")
        }
    }

    @Test func aNameIsMadeToFitTheServersRule() {
        #expect(UploadRules.uploadName(" a/b\\c\u{1}.txt ") == "a_b_c_.txt")
        #expect(UploadRules.uploadName(" \n") == "file")
        // Decomposed, as macOS writes it; one letter for the server.
        #expect(UploadRules.uploadName("и\u{306}.txt").utf16.count == 5)
        let long = UploadRules.uploadName(String(repeating: "я", count: 249) + "👍👍👍.docx")
        // Half an emoji would not be a name.
        #expect(long.utf16.count == 254)
        #expect(long.hasSuffix("я.docx"))
        #expect(UploadRules.uploadName(String(repeating: "a", count: 300)).utf16.count == 255)
        #expect(UploadRules.converted("IMG_1.HEIC", from: ["heic"], to: "jpg") == "IMG_1.jpg")
        #expect(UploadRules.converted("photo", from: ["heic"], to: "jpg") == "photo.jpg")
    }

    @Test func aFailureSaysWhetherRetryHelps() {
        let now = ContinuousClock.now
        func reason(_ error: any Error) -> UploadFailure.Reason { UploadFailure(error, now: now).reason }
        #expect(reason(APIError(status: 413, code: "file.too_large")) == .tooLarge)
        #expect(reason(APIError(status: 415, code: "file.type_not_allowed")) == .type)
        #expect(reason(APIError(status: 415, code: "file.type_mismatch")) == .typeMismatch)
        #expect(reason(APIError(status: 403, code: "file.upload_forbidden")) == .forbidden)
        #expect(reason(APIError(status: 404, code: "channel.not_found")) == .forbidden)
        for refused in [UploadFailure.Reason.tooLarge, .type, .typeMismatch, .forbidden, .empty, .unreadable] {
            #expect(!refused.canRetry)
        }
        #expect(reason(URLError(.timedOut)) == .network)
        #expect(reason(StorageRefusal(status: 403)) == .expired)
        #expect(reason(StorageRefusal(status: 500)) == .failed)
        #expect(reason(APIError(status: 404, code: "file.not_found")) == .failed)
        // A code of a newer server.
        #expect(reason(APIError(status: 409, code: "file.something_new")) == .failed)
        for retried in [UploadFailure.Reason.network, .expired, .failed, .completing, .rateLimited, .noSpace, .notLoaded] {
            #expect(retried.canRetry)
        }
        let limited = UploadFailure(APIError(status: 429, retryAfterSeconds: 90), now: now)
        #expect(limited == UploadFailure(.rateLimited, retryAt: now + .seconds(90)))
    }

    // MARK: copies and conversions

    private func inFolder(_ test: (URL) async throws -> Void) async throws {
        let folder = FileManager.default.temporaryDirectory.appending(path: "upload-rules-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        try await test(folder)
    }

    @Test func aCopyStopsRightAfterTheLimit() async throws {
        try await inFolder { folder in
            let target = folder.appending(path: "copy")
            var read = 0
            #expect(throws: UploadFailure(.tooLarge)) {
                try UploadFiles.copy(to: target) { count in
                    // An end after all, so that a broken copy fails rather than fills the disk.
                    guard read < 2 * UploadRules.maxBytes else { return nil }
                    read += count
                    return Data(count: count)
                }
            }
            #expect(read <= UploadRules.maxBytes + 64 * 1024)
            #expect(storedFiles(folder).isEmpty)
        }
    }

    @Test func aFullDeviceIsNotAnUnreadableFile() async throws {
        try await inFolder { folder in
            // A folder that is not there stands for a write that fails.
            #expect(throws: UploadFailure(.noSpace)) {
                try UploadFiles.copy(to: folder.appending(path: "no/copy")) { _ in nil }
            }
            #expect(throws: UploadFailure(.unreadable)) {
                try UploadFiles.copy(folder.appending(path: "missing"), to: folder.appending(path: "copy"))
            }
            #expect(throws: UploadFailure(.unreadable)) {
                try UploadFiles.copy(to: folder.appending(path: "copy")) { _ in throw URLError(.cannotOpenFile) }
            }
        }
    }

    @Test func aPickedFileIsCopied() async throws {
        try await inFolder { folder in
            let picked = folder.appending(path: "отчёт.txt")
            try Data("report".utf8).write(to: picked)
            let target = folder.appending(path: "mine")
            let file = try await UploadFiles.prepare(.file(picked), in: target) { _ in }
            #expect(file.name == "отчёт.txt")
            #expect(file.mime == "text/plain")
            #expect(try Data(contentsOf: file.file) == Data("report".utf8))
            // A type the server refuses is not even copied.
            let refused = folder.appending(path: "a.svg")
            try Data("<svg/>".utf8).write(to: refused)
            let other = folder.appending(path: "other")
            await #expect(throws: UploadFailure(.type)) {
                try await UploadFiles.prepare(.file(refused), in: other) { _ in }
            }
            #expect(storedFiles(other).isEmpty)
        }
    }

    /// The photo library gives its file only for the length of a call.
    @Test func aFileHandedOverIsKeptAndThenMoved() async throws {
        try await inFolder { folder in
            let (root, mine) = (folder.appending(path: "root"), folder.appending(path: "mine"))
            let given = folder.appending(path: "IMG_1.jpeg")
            try Data("jpeg".utf8).write(to: given)
            let kept = HandedOverFile(given, root: root)
            try FileManager.default.removeItem(at: given)
            #expect(storedFiles(root).count == 1)
            try FileManager.default.createDirectory(at: mine, withIntermediateDirectories: true)
            let original = try kept.moved(into: mine)
            #expect(original.name == "IMG_1.jpeg")
            #expect(try Data(contentsOf: original.file) == Data("jpeg".utf8))
            #expect(storedFiles(root).isEmpty)

            // The upload was removed meanwhile, and its folder with it.
            let late = HandedOverFile(original.file, root: root)
            #expect(throws: UploadFailure(.noSpace)) { try late.moved(into: folder.appending(path: "gone")) }
            #expect(storedFiles(root).isEmpty)
            #expect(throws: UploadFailure(.unreadable)) { try HandedOverFile(given, root: root).moved(into: mine) }
        }
    }

    /// Removed or signed out while the library was handing it over: the system drops the value.
    @Test func aFileHandedOverToNobodyIsDeleted() async throws {
        try await inFolder { folder in
            let root = folder.appending(path: "root")
            let given = folder.appending(path: "IMG_1.jpeg")
            try Data("jpeg".utf8).write(to: given)
            var kept: HandedOverFile? = HandedOverFile(given, root: root)
            #expect(kept != nil)
            #expect(storedFiles(root).count == 1)
            kept = nil
            #expect(try FileManager.default.contentsOfDirectory(atPath: root.path(percentEncoded: false)).isEmpty)
        }
    }

    @Test func aHugePhotoIsDecodedAtAReducedSize() {
        #expect(ImageWork.longestSide(width: 4032, height: 3024) == 4032)
        #expect(ImageWork.longestSide(width: 8064, height: 6048) == 8064)
        let side = Double(ImageWork.longestSide(width: 20_000, height: 10_000))
        #expect(side < 20_000)
        #expect(side * side / 2 <= ImageWork.maxPixels)
    }

    @Test func aPhotoTurnedByTheCameraIsUprightAsJPEG() async throws {
        try await inFolder { folder in
            let turned = UploadSource.bytes("IMG_1.HEIC", picture(.heic, orientation: 6))
            let file = try await UploadFiles.prepare(turned, in: folder) { _ in }
            #expect([file.name, file.mime] == ["IMG_1.jpg", "image/jpeg"])
            let data = try Data(contentsOf: file.file)
            #expect(data.prefix(2) == Data([0xFF, 0xD8]))
            #expect(data.count == file.size)
            let source = try #require(CGImageSourceCreateWithData(data as CFData, nil))
            let image = try #require(CGImageSourceCreateImageAtIndex(source, 0, nil))
            #expect("\(image.width)x\(image.height)" == "20x40")
            #expect(file.preview != nil)
            #expect(storedFiles(folder) == ["converted.jpg"])
        }
    }

    /// The same frames in an MP4: the server knows the type by its first bytes.
    @Test func aMovieIsPutIntoAnMP4() async throws {
        try await inFolder { folder in
            let movie = folder.appending(path: "clip.mov")
            try await Self.record(movie)
            #expect(Data(try Data(contentsOf: movie)[8..<12]) == Data("qt  ".utf8))
            let mine = folder.appending(path: "mine")
            let file = try await UploadFiles.prepare(.file(movie), in: mine) { _ in }
            #expect([file.name, file.mime] == ["clip.mp4", "video/mp4"])
            let data = try Data(contentsOf: file.file)
            #expect(data[4..<8] == Data("ftyp".utf8))
            #expect(data[8..<12] != Data("qt  ".utf8))
            #expect(storedFiles(mine) == ["converted.mp4"])
        }
    }

    @Test func aMovieThatCannotBeReadIsRefused() async throws {
        try await inFolder { folder in
            await #expect(throws: UploadFailure(.type)) {
                try await UploadFiles.prepare(.bytes("a.mov"), in: folder) { _ in }
            }
        }
    }

    private static func record(_ url: URL) async throws {
        let writer = try AVAssetWriter(outputURL: url, fileType: .mov)
        let input = AVAssetWriterInput(
            mediaType: .video,
            outputSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 64, AVVideoHeightKey: 64])
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: nil)
        writer.add(input)
        #expect(writer.startWriting())
        writer.startSession(atSourceTime: .zero)
        var buffer: CVPixelBuffer?
        CVPixelBufferCreate(nil, 64, 64, kCVPixelFormatType_32BGRA, nil, &buffer)
        for frame in 0..<3 {
            for _ in 0..<2_000 where !input.isReadyForMoreMediaData { try await Task.sleep(for: .milliseconds(5)) }
            #expect(adaptor.append(try #require(buffer), withPresentationTime: CMTime(value: CMTimeValue(frame), timescale: 10)))
        }
        input.markAsFinished()
        await writer.finishWriting()
        #expect(writer.status == .completed)
    }
}
