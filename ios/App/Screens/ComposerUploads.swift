import AVFoundation
import AppCore
import CoreTransferable
import PhotosUI
import SwiftUI
import UIKit

/// The attach button and its menu (UL-614): the photo library, the camera, the file picker. The
/// library's picker runs outside the app and needs no permission.
struct AttachButton: View {
    let uploads: AttachmentUploads
    let navigation: AppNavigation
    let enabled: Bool
    @State private var pickingMedia = false
    @State private var pickedMedia: [PhotosPickerItem] = []
    @State private var pickingFiles = false
    @State private var takingPhoto = false
    @State private var cameraRefused = false
    /// What the system pickers cover is not being read, as under `coversFeed`.
    @State private var cover = UUID()

    var body: some View {
        // Not a Group: it would give the pickers to each branch, and a full list swaps them.
        ZStack {
            if uploads.free > 0 {
                Menu {
                    Button("Photos and videos", systemImage: "photo.on.rectangle") { pickingMedia = true }
                    if UIImagePickerController.isSourceTypeAvailable(.camera) {
                        Button("Take a photo", systemImage: "camera", action: openCamera)
                    }
                    Button("Files", systemImage: "folder") { pickingFiles = true }
                } label: {
                    icon
                }
            } else {
                Button { uploads.noteFull() } label: { icon }
            }
        }
        // Only the button: a camera that is open goes on.
        .disabled(!enabled)
        .accessibilityLabel("Attach a file")
        .photosPicker(
            isPresented: $pickingMedia, selection: $pickedMedia, maxSelectionCount: max(1, uploads.free),
            selectionBehavior: .ordered, matching: .any(of: [.images, .videos]),
            // JPEG for HEIC and H.264 for HEVC: the server takes neither HEIC nor MOV.
            preferredItemEncoding: .compatible)
        .onChange(of: pickedMedia) { _, items in
            guard !items.isEmpty else { return }
            navigation.attach(items.map(Self.source), to: uploads)
            pickedMedia = []
        }
        .fileImporter(isPresented: $pickingFiles, allowedContentTypes: [.data], allowsMultipleSelection: true) { result in
            if case .success(let files) = result { navigation.attach(files.map(UploadSource.file), to: uploads) }
        }
        .fullScreenCover(isPresented: $takingPhoto) {
            CameraPicker { photo in
                takingPhoto = false
                if let photo { navigation.attach([Self.source(photo)], to: uploads) }
            }
            .ignoresSafeArea()
            .coversFeed(navigation)
        }
        .alert("The app has no access to the camera.", isPresented: $cameraRefused) {
            Button("Open Settings") {
                if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Allow the camera in Settings to take photos.")
        }
        .onChange(of: pickingMedia || pickingFiles) { _, shown in navigation.cover(cover, shown: shown) }
        .onDisappear { navigation.cover(cover, shown: false) }
    }

    private var icon: some View {
        Image(systemName: "paperclip")
            .font(.title3)
            .frame(width: 36, height: 36)
            .contentShape(.rect)
    }

    /// Asked for before the camera opens, or a refusal would leave a black screen.
    private func openCamera() {
        Task {
            if await AVCaptureDevice.requestAccess(for: .video) { takingPhoto = true } else { cameraRefused = true }
        }
    }

    /// Asked for again on Retry: a photo that is only in iCloud may come later.
    private static func source(_ item: PhotosPickerItem) -> UploadSource {
        UploadSource { folder in
            guard let media = try await item.loadTransferable(type: PickedMedia.self) else {
                throw UploadFailure(.type)
            }
            return try media.file.moved(into: folder, contentType: item.supportedContentTypes.first)
        }
    }

    private static func source(_ photo: UIImage) -> UploadSource {
        let time = Date.now.formatted(
            Date.VerbatimFormatStyle(
                format: "\(year: .defaultDigits)\(month: .twoDigits)\(day: .twoDigits)-\(hour: .twoDigits(clock: .twentyFourHour, hourCycle: .zeroBased))\(minute: .twoDigits)\(second: .twoDigits)",
                locale: Locale(identifier: "en_US_POSIX"), timeZone: .current, calendar: Calendar(identifier: .gregorian)))
        return .photo(name: "photo-\(time).jpg") { photo.jpegData(compressionQuality: 0.9) }
    }
}

/// A photo or a video of the library. The still picture comes first: a Live Photo is one too.
private struct PickedMedia: Transferable {
    let file: HandedOverFile

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { PickedMedia(file: HandedOverFile($0.file)) }
        FileRepresentation(importedContentType: .movie) { PickedMedia(file: HandedOverFile($0.file)) }
    }
}

/// The system camera, for one photo; nil when it was closed without one.
private struct CameraPicker: UIViewControllerRepresentable {
    let onDone: (UIImage?) -> Void

    func makeUIViewController(context: Context) -> UIImagePickerController {
        let picker = UIImagePickerController()
        picker.sourceType = .camera
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ picker: UIImagePickerController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(onDone: onDone) }

    final class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        let onDone: (UIImage?) -> Void

        init(onDone: @escaping (UIImage?) -> Void) { self.onDone = onDone }

        func imagePickerController(
            _ picker: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]
        ) {
            onDone(info[.originalImage] as? UIImage)
        }

        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { onDone(nil) }
    }
}

/// The attached files above the message field, and above them why Send waits: a failed file may be out
/// of sight in the strip, so the line names it. All chips have one size in every state and the lines keep
/// their height, so nothing moves under a finger. Retry stands at a chip's start and Remove at its end:
/// a second tap on Retry finds nothing to remove (the web's UL-863).
struct UploadStrip: View {
    let uploads: AttachmentUploads
    /// Speaks while the channel is on screen.
    let announce: (String) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if let skipped = uploads.skipped {
                Text(UploadTexts.skipped(skipped))
                    .font(.caption)
                    .foregroundStyle(.red)
            }
            if !uploads.items.isEmpty {
                ScrollViewReader { proxy in
                    VStack(alignment: .leading, spacing: 6) {
                        SendWaitsLine(uploads: uploads) { id in withAnimation { proxy.scrollTo(id, anchor: .leading) } }
                        ScrollView(.horizontal) {
                            HStack(spacing: 8) {
                                ForEach(uploads.items) { item in
                                    UploadChip(item: item, uploads: uploads).id(item.id)
                                }
                            }
                        }
                        .scrollIndicators(.hidden)
                        .accessibilityElement(children: .contain)
                        .accessibilityLabel("Attached files")
                    }
                }
            }
        }
        .onChange(of: failures) { old, new in
            // Only a new failure: a removed or retried one is the user's own doing.
            if new.contains(where: { !old.contains($0) }) {
                announce(UploadTexts.failedNames(uploads) + ". " + UploadTexts.reasons(uploads))
            }
        }
        .onChange(of: waiting) { _, waiting in
            if !waiting, uploads.ready?.isEmpty == false { announce(String(localized: "Uploaded")) }
        }
        .task(id: longestWait) {
            guard let longestWait else { return }
            try? await Task.sleep(for: .seconds(uploads.secondsLeft(until: longestWait)))
            guard !Task.isCancelled else { return }
            announce(String(localized: UploadTexts.failure(.init(.rateLimited), secondsLeft: 0)))
        }
    }

    private struct Failed: Equatable {
        let id: UUID
        let failure: UploadFailure
    }

    private var failures: [Failed] {
        uploads.items.compactMap { item in item.state.failure.map { Failed(id: item.id, failure: $0) } }
    }

    private var longestWait: ContinuousClock.Instant? { failures.compactMap(\.failure.retryAt).max() }

    private var waiting: Bool { uploads.items.contains { !$0.state.isReady && $0.state.failure == nil } }
}

/// Ticks every second until a wait is over; without a wait it draws once.
private struct WaitSchedule: TimelineSchedule {
    let seconds: Int

    func entries(from start: Date, mode: TimelineScheduleMode) -> LazyMapSequence<ClosedRange<Int>, Date> {
        (0...seconds).lazy.map { start.addingTimeInterval(Double($0)) }
    }
}

private struct UploadChip: View {
    let item: UploadItem
    let uploads: AttachmentUploads
    @ScaledMetric(relativeTo: .callout) private var width = 250

    var body: some View {
        TimelineView(WaitSchedule(seconds: uploads.secondsLeft(until: item.state.failure?.retryAt))) { _ in
            chip(secondsLeft: uploads.secondsLeft(until: item.state.failure?.retryAt))
        }
    }

    private func chip(secondsLeft: Int) -> some View {
        let failure = item.state.failure
        let canRetry = failure?.reason.canRetry == true && secondsLeft == 0
        let name = UploadTexts.name(of: item)
        let status = status(secondsLeft: secondsLeft)
        return HStack(spacing: 4) {
            Group {
                if failure?.reason.canRetry == true {
                    Button { uploads.retry(item.id) } label: {
                        Image(systemName: "arrow.clockwise").frame(width: 44, height: 44).contentShape(.rect)
                    }
                    .disabled(!canRetry)
                } else {
                    picture
                }
            }
            .frame(width: 44, height: 44)
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: name)
                    .font(.callout)
                    .truncationMode(.middle)
                Text(verbatim: status)
                    .font(.caption)
                    .foregroundStyle(failure == nil ? AnyShapeStyle(.secondary) : AnyShapeStyle(.red))
                // Its place is kept in every state.
                ProgressView(value: Double(percent ?? 0), total: 100)
                    .opacity(percent == nil ? 0 : 1)
            }
            .lineLimit(1)
            .frame(maxWidth: .infinity, alignment: .leading)
            Button { uploads.remove(item.id) } label: {
                Image(systemName: "xmark").font(.footnote.bold()).frame(width: 44, height: 44).contentShape(.rect)
            }
            .foregroundStyle(.secondary)
        }
        .buttonStyle(.borderless)
        .frame(width: min(width, 340))
        .padding(.vertical, 4)
        .background(.fill.tertiary, in: .rect(cornerRadius: 10))
        .overlay {
            RoundedRectangle(cornerRadius: 10)
                .stroke(failure == nil ? AnyShapeStyle(.separator) : AnyShapeStyle(.red), lineWidth: 0.5)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: name))
        .accessibilityValue(Text(verbatim: status))
        .accessibilityActions {
            if canRetry { Button("Retry uploading \(name)") { uploads.retry(item.id) } }
            Button("Remove \(name)") { uploads.remove(item.id, spoken: true) }
        }
    }

    @ViewBuilder private var picture: some View {
        if let preview = item.preview {
            Image(decorative: preview.image, scale: 1)
                .resizable()
                .scaledToFill()
                .frame(width: 36, height: 36)
                .clipShape(.rect(cornerRadius: 6))
        } else {
            Image(systemName: "doc").foregroundStyle(.secondary)
        }
    }

    private var percent: Int? { if case .uploading(let percent) = item.state { percent } else { nil } }

    private func status(secondsLeft: Int) -> String {
        switch item.state {
        case .preparing: String(localized: "Preparing…")
        case .uploading(let percent): String(localized: "Uploading \(percent)%")
        case .ready:
            [item.size.map(UploadTexts.size), String(localized: "Uploaded")].compactMap { $0 }.joined(separator: " · ")
        case .failed(let failure): String(localized: UploadTexts.failure(failure, secondsLeft: secondsLeft))
        }
    }
}

/// Always there while files are attached, and always as high, so the feed does not jump with every change.
private struct SendWaitsLine: View {
    let uploads: AttachmentUploads
    let onShow: (UUID) -> Void
    @Environment(\.dynamicTypeSize) private var typeSize

    /// Large text gets more room for the reason.
    private var reasonLines: Int { typeSize.isAccessibilitySize ? 3 : 1 }

    var body: some View {
        if let failed = uploads.items.first(where: { $0.state.failure != nil }) {
            let seconds = uploads.items.map { uploads.secondsLeft(until: $0.state.failure?.retryAt) }.max() ?? 0
            Button { onShow(failed.id) } label: {
                TimelineView(WaitSchedule(seconds: seconds)) { _ in
                    VStack(alignment: .leading, spacing: 0) {
                        Text(verbatim: UploadTexts.failedNames(uploads)).lineLimit(1, reservesSpace: true)
                        Text(verbatim: UploadTexts.reasons(uploads))
                            .lineLimit(reasonLines, reservesSpace: true)
                            .minimumScaleFactor(0.75)
                    }
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .contentShape(.rect)
            }
            .buttonStyle(.plain)
            .font(.caption)
            .foregroundStyle(.red)
            .accessibilityHint("Shows the file")
        } else {
            let text = UploadTexts.sendWaits(uploads)
            Text(verbatim: text ?? " ")
                .font(.caption)
                .foregroundStyle(.secondary)
                .lineLimit(1 + reasonLines, reservesSpace: true)
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityHidden(text == nil)
        }
    }
}

/// The files of a message that is not on the server yet, by name only: no link can be signed for them.
struct UnsentFiles: View {
    let files: [FeedAttachment]

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            ForEach(files) { file in
                HStack(spacing: 9) {
                    Image(systemName: "doc").foregroundStyle(.secondary)
                    Text(verbatim: file.displayName)
                        .font(.callout)
                        .lineLimit(1)
                        .truncationMode(.middle)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    Text(verbatim: UploadTexts.size(file.size))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 8)
                .background(.fill.tertiary, in: .rect(cornerRadius: 8))
                .frame(maxWidth: 384, alignment: .leading)
            }
        }
    }
}

/// The web's texts (`apps/web/messages`), with those only a phone needs.
@MainActor
enum UploadTexts {
    static func size(_ bytes: Int) -> String { ByteCountFormatter.string(fromByteCount: Int64(bytes), countStyle: .file) }

    static func name(of item: UploadItem) -> String {
        item.displayName ?? String(localized: "File", comment: "An attached file whose name is not known yet")
    }

    static func skipped(_ skipped: SkippedUploads) -> LocalizedStringResource {
        skipped.count > 0
            ? "A message holds up to \(UploadRules.maxFiles) files. Not added: \(skipped.count)."
            : "A message holds up to \(UploadRules.maxFiles) files."
    }

    /// Why Send waits, for the button itself; nil when it does not.
    static func sendWaits(_ uploads: AttachmentUploads) -> String? {
        let failed = uploads.items.count { $0.state.failure != nil }
        if failed > 0 { return String(localized: "To send, retry or remove the files that did not upload: \(failed)") }
        return uploads.ready == nil ? String(localized: "The message can be sent once the files are uploaded") : nil
    }

    static func failedNames(_ uploads: AttachmentUploads) -> String {
        let failed = uploads.items.filter { $0.state.failure != nil }
        let names = failed.map(name).joined(separator: ", ")
        return String(localized: "Send waits. Not uploaded (\(failed.count) of \(uploads.items.count)): \(names)")
    }

    /// Each reason once, the longest wait first: the end of the line may be cut.
    static func reasons(_ uploads: AttachmentUploads) -> String {
        var told: [UploadFailure.Reason] = []
        return uploads.items.compactMap(\.state.failure)
            .map { ($0, uploads.secondsLeft(until: $0.retryAt)) }
            .sorted { $0.1 > $1.1 }
            .filter { failure, _ in
                guard !told.contains(failure.reason) else { return false }
                told.append(failure.reason)
                return true
            }
            .map { String(localized: failure($0, secondsLeft: $1)) }
            .joined(separator: " ")
    }

    /// The wait stands first in the text of a rate limit, since the end may be cut.
    static func failure(_ failure: UploadFailure, secondsLeft: Int) -> LocalizedStringResource {
        switch failure.reason {
        case .rateLimited:
            if secondsLeft <= 0 { "Too many uploads. You can retry now." }
            else if secondsLeft > 60 { "Retry in \((secondsLeft + 59) / 60) min: too many uploads." }
            else { "Retry in \(secondsLeft) s: too many uploads." }
        case .tooLarge: "The file is larger than 25 MB."
        case .type: "Files of this type cannot be uploaded."
        case .typeMismatch: "The file content does not match its type."
        case .empty: "The file is empty."
        case .unreadable: "The file could not be read. Remove it and pick it again."
        case .notLoaded: "Couldn't get the file. Check the network and retry."
        case .noSpace: "Not enough space on the device. Free some space and retry."
        case .forbidden: "You cannot upload files here."
        case .expired: "The upload link has expired. Retry to get a new one."
        case .network: "No connection. Check the network and retry."
        case .notUploaded: "The file has not finished uploading. Try again."
        case .sizeMismatch: "The uploaded file does not match the one you picked. Try again."
        case .rejected: "The file was rejected."
        case .completing: "The file is still being checked. Try again in a moment."
        case .failed: "The upload failed. Retry."
        }
    }
}
