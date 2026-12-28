import AppCore
import SwiftUI

/// What became of the pins and unpins made in this window (UL-1050), each told once. The panel says it while it is
/// open, else the feed; what fails while the feed is covered or left waits until it is visible again.
///
/// A notice is taken only by "OK". So if SwiftUI drops an alert, as it can right after another one, nothing is lost and
/// nothing is stuck: the next notice, or the next time the screen is visible, presents all that waits.
struct PinNotices: ViewModifier {
    let pins: ChannelPins
    let window: UUID
    /// False while something covers this screen and would swallow the alert.
    let shows: Bool
    @State private var isUp = false
    /// Of the alert that is up or was last; kept while it fades out.
    @State private var lines: [String] = []
    @State private var count = 0
    @State private var turn = 0

    private var waiting: [ChannelPins.Notice] { pins.notices[window] ?? [] }

    func body(content: Content) -> some View {
        content
            .alert(lines.first ?? "", isPresented: Binding(get: { isUp && shows }, set: { isUp = $0 })) {
                Button("OK", role: .cancel) { pins.takeNotices(in: window, first: count) }
            } message: {
                if lines.count > 1 { Text(lines.dropFirst().joined(separator: "\n")) }
            }
            .onChange(of: shows) { _, _ in turn += 1 }
            .onChange(of: waiting) { _, _ in turn += 1 }
            .task(id: turn) { await present() }
    }

    private func present() async {
        isUp = false
        guard shows, !waiting.isEmpty else { return }
        // The alert before this one has to be gone, or the new one may not come up.
        if count > 0 {
            do { try await Task.sleep(for: .milliseconds(600)) } catch { return }
        }
        guard shows, !waiting.isEmpty else { return }
        var kinds: [ChannelPins.Notice] = []
        for notice in waiting where !kinds.contains(notice) { kinds.append(notice) }
        lines = kinds.map { kind in line(kind, count: waiting.count { $0 == kind }) }
        count = waiting.count
        isUp = true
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
