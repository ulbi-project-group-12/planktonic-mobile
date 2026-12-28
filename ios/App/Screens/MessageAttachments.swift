import AppCore
import SwiftUI
#if os(iOS)
import QuickLook
import UIKit
#endif

/// The files of one message (UL-616): raster images inline in boxes reserved before their bytes,
/// every other type as a download card. The shapes and labels follow the web feed.
struct MessageAttachments: View {
    let attachments: [FeedAttachment]
    let store: AttachmentStore?
    let window: UUID
    let menuContent: AnyView
    let onOpenImage: (FeedAttachment) -> Void
    let onDownload: (FeedAttachment) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            ForEach(attachments) { attachment in
                if attachment.isInlineImage {
                    FeedImage(
                        attachment: attachment, store: store, window: window, menuContent: menuContent
                    ) {
                        onOpenImage(attachment)
                    }
                } else {
                    FileCard(
                        attachment: attachment, state: store?.downloadStates[attachment.fileId],
                        menuContent: menuContent
                    ) {
                        onDownload(attachment)
                    }
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel("Files")
    }
}

/// Width and aspect ratio of the reserved feed box, as on the web: the calculated width caps the
/// box, while a narrower feed keeps the original aspect ratio.
private func imageBox(_ attachment: FeedAttachment) -> (maxWidth: CGFloat, aspect: CGFloat) {
    let size = FeedAttachment.imageBoxSize(width: attachment.width, height: attachment.height)
    return (CGFloat(size.width), CGFloat(size.width / size.height))
}

/// One child in exactly the box the web reserves: the calculated width unless the column is
/// narrower, with the original aspect ratio deciding the height before any image bytes arrive.
private struct ReservedImageBox: Layout {
    let maxWidth: CGFloat
    let aspect: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = min(maxWidth, proposal.width ?? maxWidth)
        guard width > 0, aspect > 0 else { return .zero }
        return CGSize(width: width, height: width / aspect)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard let child = subviews.first else { return }
        child.place(
            at: bounds.origin, anchor: .topLeading,
            proposal: ProposedViewSize(width: bounds.width, height: bounds.height))
    }
}

private struct FeedImage: View {
    let attachment: FeedAttachment
    let store: AttachmentStore?
    let window: UUID
    let menuContent: AnyView
    let open: () -> Void
    @Environment(\.displayScale) private var displayScale
    /// A retry runs in the view's own task, so it ends with the row.
    @State private var retries = 0

    private var key: AttachmentImageKey { AttachmentImageKey(fileID: attachment.fileId, use: .feed) }
    private var state: AttachmentImageState? { store?.images[key] }
    private var imageFailed: Bool {
        if case .failed? = state { return true }
        return false
    }

    var body: some View {
        let box = imageBox(attachment)
        ReservedImageBox(maxWidth: box.maxWidth, aspect: box.aspect) {
            if attachment.status == .rejected {
                unavailableImage
            } else if imageFailed {
                if store != nil {
                    Button {
                        retries += 1
                    } label: {
                        unavailableImage
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(String(localized: "Retry loading image \(attachment.displayName)"))
                } else {
                    unavailableImage
                }
            } else {
                Button(action: open) {
                    ZStack {
                        Rectangle().fill(.fill.tertiary)
                        if let image = state?.image {
                            Image(image, scale: 1, orientation: .up, label: Text(verbatim: attachment.displayName))
                                .resizable()
                                .scaledToFill()
                        } else {
                            VStack(spacing: 5) {
                                ProgressView().controlSize(.small)
                                if attachment.status == .pending {
                                    Text("Preparing preview…")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                    .clipped()
                }
                .buttonStyle(.plain)
                .disabled(attachment.status != .ready)
                .accessibilityLabel(
                    attachment.status == .pending
                        ? String(localized: "Preparing image \(attachment.displayName)")
                        : String(localized: "Open image \(attachment.displayName)")
                )
            }
        }
        .clipShape(.rect(cornerRadius: 8))
        .overlay {
            RoundedRectangle(cornerRadius: 8).stroke(.separator, lineWidth: 0.5)
        }
        .contextMenu { menuContent }
        // The store keeps the image while the row is on screen. Off screen it may go; the task runs
        // again when the row comes back.
        .onAppear { store?.imageAppeared(attachment, use: .feed, window: window) }
        .onDisappear { store?.imageDisappeared(attachment, use: .feed, window: window) }
        .task(id: "\(attachment.fileId)-\(attachment.status.rawValue)-\(retries)-\(displayScale)") {
            guard attachment.status == .ready, let store else { return }
            await store.loadImage(for: attachment, use: .feed, displayScale: displayScale)
        }
    }

    private var unavailableImage: some View {
        VStack(spacing: 5) {
            Image(systemName: "photo.badge.exclamationmark")
                .foregroundStyle(.secondary)
            Text(String(localized: "Image \(attachment.displayName) is unavailable"))
                .font(.caption)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 6)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(.fill.tertiary)
        .accessibilityElement(children: .combine)
        .accessibilityLabel(String(localized: "Image \(attachment.displayName) is unavailable"))
    }
}

private struct FileCard: View {
    let attachment: FeedAttachment
    let state: AttachmentDownloadState?
    let menuContent: AnyView
    let download: () -> Void

    private var sizeText: String {
        ByteCountFormatter.string(fromByteCount: Int64(attachment.size), countStyle: .file)
    }

    private var downloading: Bool { state == .downloading }

    var body: some View {
        Button(action: download) {
            HStack(spacing: 9) {
                Image(systemName: systemImage)
                    .font(.title3)
                    .foregroundStyle(.secondary)
                    .frame(width: 24)
                Text(verbatim: attachment.displayName)
                    .font(.callout)
                    .foregroundStyle(.primary)
                    .lineLimit(1)
                    .truncationMode(.middle)
                    .frame(maxWidth: .infinity, alignment: .leading)
                Text(verbatim: sizeText)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                if downloading {
                    ProgressView().controlSize(.mini)
                } else {
                    Image(systemName: "arrow.down.circle")
                        .foregroundStyle(.secondary)
                }
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 8)
        }
        .buttonStyle(.plain)
        .background(.fill.tertiary, in: .rect(cornerRadius: 8))
        .overlay {
            RoundedRectangle(cornerRadius: 8).stroke(.separator, lineWidth: 0.5)
        }
        .frame(maxWidth: 384, alignment: .leading)
        .contextMenu { menuContent }
        .disabled(downloading)
        .accessibilityLabel(String(localized: "Download \(attachment.displayName)"))
        .accessibilityValue(sizeText)
    }

    private var systemImage: String {
        if attachment.mime.hasPrefix("image/") { return "photo" }
        if attachment.mime.hasPrefix("video/") { return "play.rectangle" }
        if attachment.mime.hasPrefix("audio/") { return "waveform" }
        if attachment.mime == "application/zip" { return "archivebox" }
        if attachment.mime.hasPrefix("text/") || attachment.mime == "application/pdf"
            || attachment.mime.contains("officedocument")
        {
            return "doc.text"
        }
        return "doc"
    }
}

/// An image of a message full screen (UL-616): horizontal paging between the message's images,
/// pinch and double-tap zoom, VoiceOver zoom actions, and the original as an attachment download.
struct AttachmentLightbox: View {
    let selection: AttachmentLightboxSelection
    let store: AttachmentStore?
    let window: UUID
    @Environment(\.dismiss) private var dismiss
    @State private var currentFileID: String
    @State private var downloadPresentation: DownloadPresentation?
    @State private var downloadFailed = false
    /// The pages the store keeps for this viewer: the current one and its neighbours.
    @State private var keptPages: [FeedAttachment] = []

    init(selection: AttachmentLightboxSelection, store: AttachmentStore?, window: UUID) {
        self.window = window
        self.selection = selection
        self.store = store
        _currentFileID = State(initialValue: selection.initialFileID)
    }

    private var current: FeedAttachment? {
        selection.images.first { $0.fileId == currentFileID } ?? selection.images.first
    }

    private func keepPages(_ pages: [FeedAttachment]) {
        for page in pages { store?.imageAppeared(page, use: .fullScreen, window: window) }
        for page in keptPages { store?.imageDisappeared(page, use: .fullScreen, window: window) }
        keptPages = pages
    }

    var body: some View {
        let nearby = Set(selection.pages(around: currentFileID).map(\.fileId))
        ZStack {
            Color.black.ignoresSafeArea()
            TabView(selection: $currentFileID) {
                ForEach(selection.images) { attachment in
                    LightboxPage(
                        attachment: attachment, store: store, nearby: nearby.contains(attachment.fileId))
                        .tag(attachment.fileId)
                }
            }
            .tabViewStyle(.page(indexDisplayMode: selection.images.count > 1 ? .automatic : .never))
            VStack {
                HStack {
                    Button("Close") { dismiss() }
                        .buttonStyle(.bordered)
                        .tint(.white)
                        .accessibilityHint("Closes the image")
                    Spacer()
                }
                .padding()
                Spacer()
                if let current {
                    HStack {
                        Text(verbatim: current.displayName)
                            .font(.callout)
                            .foregroundStyle(.white)
                            .lineLimit(1)
                            .truncationMode(.middle)
                        Spacer(minLength: 10)
                        Button {
                            downloadOriginal(current)
                        } label: {
                            if store?.downloadStates[current.fileId] == .downloading {
                                ProgressView().controlSize(.small)
                            } else {
                                Text("Download original")
                            }
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(store?.downloadStates[current.fileId] == .downloading)
                    }
                    .padding(.horizontal)
                    .padding(.vertical, 10)
                    .background(.black.opacity(0.55), in: .rect(cornerRadius: 12))
                    .padding()
                }
            }
        }
        .accessibilityElement(children: .contain)
        .onAppear { keepPages(selection.pages(around: currentFileID)) }
        .onChange(of: currentFileID) { _, fileID in keepPages(selection.pages(around: fileID)) }
        .onDisappear { keepPages([]) }
        .sheet(item: $downloadPresentation) { presentation in
            presentation.view
        }
        .alert("Couldn't download the file. Try again.", isPresented: $downloadFailed) {
            Button("OK", role: .cancel) {}
        }
    }

    private func downloadOriginal(_ attachment: FeedAttachment) {
        guard let store else { return }
        Task {
            do {
                let url = try await store.download(attachment, asAttachment: true)
                guard isOpen(in: store) else { return }
                guard FileManager.default.fileExists(atPath: url.path) else {
                    downloadFailed = true
                    return
                }
                downloadPresentation = DownloadPresentation(url: url, title: attachment.displayName, kind: .share)
            } catch {
                if isOpen(in: store), !(error is CancellationError) { downloadFailed = true }
            }
        }
    }

    /// Not once this viewer was closed, or its channel, whatever has been opened since.
    private func isOpen(in store: AttachmentStore) -> Bool {
        store.viewer(in: selection.channelID)?.id == selection.id
    }
}

private struct LightboxPage: View {
    let attachment: FeedAttachment
    let store: AttachmentStore?
    /// The current page or next to it. The pager may keep other pages alive, so not `onAppear`:
    /// their images can be evicted, and load again once the reader comes near.
    let nearby: Bool
    /// A retry runs in the page's own task, so it ends when the reader goes on.
    @State private var retries = 0

    private var key: AttachmentImageKey { AttachmentImageKey(fileID: attachment.fileId, use: .fullScreen) }
    private var state: AttachmentImageState? { store?.images[key] }
    private var failed: Bool {
        if case .failed? = state { return true }
        return false
    }

    var body: some View {
        ZStack {
            if let image = state?.image {
                ZoomableImage(image: image, name: attachment.displayName)
            } else if failed {
                VStack(spacing: 14) {
                    Text("The image could not be loaded. You can still download the original.")
                        .font(.callout)
                        .foregroundStyle(.white)
                        .multilineTextAlignment(.center)
                    if store != nil {
                        Button("Try again") { retries += 1 }
                        .buttonStyle(.bordered)
                    }
                }
                .padding(28)
            } else {
                ProgressView()
                    .controlSize(.large)
                    .tint(.white)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .task(id: "\(attachment.fileId)-\(nearby)-\(retries)") {
            guard nearby, let store else { return }
            await store.loadImage(for: attachment, use: .fullScreen)
        }
    }
}

private struct ZoomableImage: View {
    let image: CGImage
    let name: String
    @State private var scale: CGFloat = 1
    @State private var offset: CGSize = .zero
    @GestureState private var pinch: CGFloat = 1
    @GestureState private var drag: CGSize = .zero

    private var imageSize: CGSize { CGSize(width: image.width, height: image.height) }
    private var shownScale: CGFloat { min(max(scale * pinch, 1), 5) }

    private func clamped(_ proposed: CGSize, in container: CGSize) -> CGSize {
        AttachmentZoomGeometry.clampedPanOffset(
            proposed: proposed, imageSize: imageSize, containerSize: container, scale: shownScale)
    }

    private func endZoom(in container: CGSize) {
        if scale == 1 {
            offset = .zero
        } else {
            offset = clamped(offset, in: container)
        }
    }

    private func pan(in container: CGSize) -> some Gesture {
        DragGesture()
            .updating($drag) { value, state, _ in
                state = value.translation
            }
            .onEnded { value in
                offset = clamped(
                    CGSize(width: offset.width + value.translation.width, height: offset.height + value.translation.height),
                    in: container)
            }
    }

    private var magnification: some Gesture {
        MagnifyGesture()
            .updating($pinch) { value, state, _ in
                state = value.magnification
            }
            .onEnded { value in
                scale = min(max(scale * value.magnification, 1), 5)
            }
    }

    var body: some View {
        GeometryReader { geometry in
            let container = geometry.size
            let dragged = CGSize(width: offset.width + drag.width, height: offset.height + drag.height)
            Image(image, scale: 1, orientation: .up, label: Text(verbatim: name))
                .resizable()
                .scaledToFit()
                .scaleEffect(shownScale)
                .offset(shownScale > 1 ? clamped(dragged, in: container) : .zero)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .contentShape(Rectangle())
                // While zoomed, one gesture does both: a pan that wins alone would refuse the next
                // pinch. It comes before the pager's swipe, which works only at scale 1. The settled
                // scale decides, so the gestures never change in the middle of a pinch.
                .gesture(magnification, isEnabled: scale == 1)
                .highPriorityGesture(pan(in: container).simultaneously(with: magnification), isEnabled: scale > 1)
                .onTapGesture(count: 2) {
                    withAnimation {
                        scale = scale > 1 ? 1 : 2
                        endZoom(in: container)
                    }
                }
                .accessibilityZoomAction { action in
                    switch action.direction {
                    case .zoomIn: scale = min(scale + 0.5, 5)
                    case .zoomOut: scale = max(scale - 0.5, 1)
                    }
                    endZoom(in: container)
                }
                .onChange(of: scale) { _, _ in endZoom(in: container) }
                .animation(.easeOut(duration: 0.12), value: scale)
        }
    }
}

/// A downloaded file, either in Quick Look or in the share sheet when Quick Look cannot show it.
struct DownloadPresentation: Identifiable {
    enum Kind {
        case quickLook
        case share
    }

    let url: URL
    let title: String
    let kind: Kind
    var id: String { url.path + kind.rawValue }

    @MainActor init(url: URL, title: String, kind preferred: Kind? = nil) {
        self.url = url
        self.title = title
        #if os(iOS)
            kind = preferred
                ?? (QLPreviewController.canPreview(QuickLookView.Item(url: url, title: title)) ? .quickLook : .share)
        #else
            kind = .share
        #endif
    }

    @MainActor @ViewBuilder var view: some View {
        switch kind {
        case .quickLook:
            #if os(iOS)
                DownloadQuickLook(url: url, title: title)
            #else
                EmptyView()
            #endif
        case .share:
            #if os(iOS)
                DownloadShareSheet(items: [url])
            #else
                EmptyView()
            #endif
        }
    }
}

extension DownloadPresentation.Kind {
    var rawValue: String {
        switch self {
        case .quickLook: return "quickLook"
        case .share: return "share"
        }
    }
}

#if os(iOS)
private struct DownloadQuickLook: View {
    let url: URL
    let title: String
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            QuickLookView(url: url, title: title)
                .navigationTitle(Text(verbatim: title))
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Close") { dismiss() }
                    }
                }
        }
    }
}

private struct QuickLookView: UIViewControllerRepresentable {
    let url: URL
    let title: String

    func makeUIViewController(context: Context) -> QLPreviewController {
        let controller = QLPreviewController()
        controller.dataSource = context.coordinator
        return controller
    }

    func updateUIViewController(_ controller: QLPreviewController, context: Context) {
        context.coordinator.item = Item(url: url, title: title)
        controller.reloadData()
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(item: Item(url: url, title: title))
    }

    final class Item: NSObject, QLPreviewItem {
        let url: URL
        let title: String

        init(url: URL, title: String) {
            self.url = url
            self.title = title
        }

        var previewItemURL: URL? { url }
        var previewItemTitle: String? { title }
    }

    final class Coordinator: NSObject, QLPreviewControllerDataSource {
        var item: Item

        init(item: Item) {
            self.item = item
        }

        func numberOfPreviewItems(in controller: QLPreviewController) -> Int { 1 }

        func previewController(_ controller: QLPreviewController, previewItemAt index: Int) -> any QLPreviewItem {
            item
        }
    }
}

private struct DownloadShareSheet: UIViewControllerRepresentable {
    let items: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}
#endif
