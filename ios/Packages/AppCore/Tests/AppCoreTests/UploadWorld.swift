import CoreGraphics
import Foundation
import ImageIO
import Synchronization
import UniformTypeIdentifiers

@testable import AppCore

/// The storage of the upload tests (UL-614): records every PUT and answers as told.
actor FakeUploadNetwork: UploadNetwork {
    struct Put: Sendable {
        let url: String
        let method: String?
        let headers: [String: String]
        let body: Data
        let file: URL
    }

    typealias Answer = @Sendable (_ put: Int, _ sent: @Sendable (Int64) -> Void) async throws -> Int

    private(set) var puts: [Put] = []
    private var answer: Answer = { _, _ in 200 }

    /// [answer] gets the number of the PUT, from 1.
    func answer(_ answer: @escaping Answer) { self.answer = answer }

    func put(_ file: URL, with request: URLRequest, sent: @escaping @Sendable (Int64) -> Void) async throws -> Int {
        puts.append(
            Put(
                url: request.url?.absoluteString ?? "", method: request.httpMethod,
                headers: request.allHTTPHeaderFields ?? [:], body: try Data(contentsOf: file), file: file))
        return try await answer(puts.count, sent)
    }
}

enum UploadAnswers {
    static func file(_ id: String, name: String = "a.txt", mime: String = "text/plain", size: Int = 5, status: String = "READY") -> String {
        #"{"id":"\#(id)","name":"\#(name)","mime":"\#(mime)","size":\#(size),"status":"\#(status)","channelId":"\#(World.general)","taskId":null,"uploaderId":"\#(World.ada)","createdAt":"2026-12-10T10:00:00.000Z"}"#
    }

    static func issued(_ id: String, name: String, mime: String, size: Int) -> String {
        #"{"file":\#(file(id, name: name, mime: mime, size: size, status: "PENDING")),"uploadUrl":"https://storage.test/put/\#(id.suffix(1))?sig=secret","uploadHeaders":{"Content-Type":"\#(mime)"},"expiresAt":"2026-12-10T10:05:00.000Z"}"#
    }

    static func error(_ status: Int, _ code: String, _ more: String = "") -> (Int, String) {
        (status, #"{"statusCode":\#(status),"message":"No","code":"\#(code)"\#(more)}"#)
    }
}

extension UploadSource {
    /// Its bytes are its own name unless given.
    static func bytes(_ name: String, _ data: Data? = nil) -> UploadSource {
        UploadSource(name: name) { folder in
            let file = folder.appending(path: "content.\(UploadRules.fileExtension(name))")
            try (data ?? Data(name.utf8)).write(to: file)
            return UploadOriginal(file: file, name: name)
        }
    }
}

/// A plain picture in the given format.
func picture(_ type: UTType, width: Int = 40, height: Int = 20, orientation: Int = 1) -> Data {
    let context = CGContext(
        data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
        space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
    context.setFillColor(red: 1, green: 0, blue: 0, alpha: 1)
    context.fill(CGRect(x: 0, y: 0, width: width, height: height))
    let data = NSMutableData()
    let output = CGImageDestinationCreateWithData(data, type.identifier as CFString, 1, nil)!
    CGImageDestinationAddImage(
        output, context.makeImage()!, [kCGImagePropertyOrientation: orientation] as CFDictionary)
    CGImageDestinationFinalize(output)
    return data as Data
}

/// Every file under [root].
func storedFiles(_ root: URL) -> [String] {
    (FileManager.default.enumerator(at: root, includingPropertiesForKeys: [.isRegularFileKey])?.allObjects as? [URL] ?? [])
        .filter { (try? $0.resourceValues(forKeys: [.isRegularFileKey]))?.isRegularFile == true }
        .map(\.lastPathComponent)
}
