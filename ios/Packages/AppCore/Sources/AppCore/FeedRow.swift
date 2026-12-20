import SwiftUI

/// One feed row: what stands above the message (the «New» divider) and the message itself. Only the
/// message is measured, or a half of the two together could pass for a half of the message (UL-805).
public struct FeedRow<Header: View, Message: View>: View {
    private let viewport: FeedViewport?
    private let onShown: (Bool) -> Void
    private let header: Header
    private let message: Message

    public init(
        viewport: FeedViewport?, onShown: @escaping (Bool) -> Void,
        @ViewBuilder header: () -> Header, @ViewBuilder message: () -> Message
    ) {
        self.viewport = viewport
        self.onShown = onShown
        self.header = header()
        self.message = message()
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            header
            message.modifier(ShownRow(viewport: viewport, onChange: onShown))
        }
    }
}

/// Reports when a row is really shown, and when it no longer is. A lazy stack also calls `onAppear`
/// for rows it only prepares outside the screen; those must not count as read (UL-769).
private struct ShownRow: ViewModifier {
    let viewport: FeedViewport?
    let onChange: (Bool) -> Void
    @State private var laidOut = false
    @State private var inViewport = false

    func body(content: Content) -> some View {
        content
            .onGeometryChange(for: Bool.self) { [viewport] row in
                let frame = row.frame(in: .global)
                return viewport?.shows(rowTop: frame.minY, rowBottom: frame.maxY) ?? false
            } action: { shown in
                inViewport = shown
                onChange(laidOut && shown)
            }
            .onAppear {
                laidOut = true
                onChange(inViewport)
            }
            .onDisappear {
                laidOut = false
                onChange(false)
            }
    }
}
