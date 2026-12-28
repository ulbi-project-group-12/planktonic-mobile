import AppCore
import SwiftUI

/// What became of the pins and unpins made in this window (UL-1050), each told once. The panel says it while it is
/// open, else the feed; what fails while the feed is covered or left waits until it is visible again.
struct PinNotices: ViewModifier {
    let pins: ChannelPins
    let window: UUID
    /// False while something covers this screen and would swallow the alert.
    let shows: Bool
    @State private var told: [ChannelPins.Notice] = []

    func body(content: Content) -> some View {
        content
            .alert(lines.first ?? "", isPresented: presented) {
                Button("OK", role: .cancel) {}
            } message: {
                if lines.count > 1 { Text(lines.dropFirst().joined(separator: "\n")) }
            }
            .onChange(of: shows, initial: true) { _, _ in take() }
            .onChange(of: pins.notices[window]) { _, _ in take() }
            // What came while the alert was up gets one of its own.
            .onChange(of: told.isEmpty) { _, _ in take() }
    }

    private func take() {
        if shows, told.isEmpty, pins.notices[window] != nil { told = pins.takeNotices(in: window) }
    }

    private var presented: Binding<Bool> {
        Binding(get: { shows && !told.isEmpty }, set: { if !$0 { told = [] } })
    }

    /// One for each kind.
    private var lines: [String] {
        var kinds: [ChannelPins.Notice] = []
        for notice in told where !kinds.contains(notice) { kinds.append(notice) }
        return kinds.map { kind in line(kind, count: told.count { $0 == kind }) }
    }

    private func line(_ notice: ChannelPins.Notice, count: Int) -> String {
        switch notice {
        case .pinFailed where count > 1: String(localized: "Couldn't pin \(count) messages.")
        case .pinFailed: String(localized: "Couldn't pin the message.")
        case .unpinFailed where count > 1: String(localized: "Couldn't unpin \(count) messages.")
        case .unpinFailed: String(localized: "Couldn't unpin the message.")
        case .forbidden: String(localized: "You cannot pin or unpin messages in this channel.")
        case .messageNotFound: String(localized: "Message not found.")
        case .unclear: String(localized: "No answer from the server. Check the pinned messages.")
        }
    }
}
