import AppCore
import SwiftUI

/// What became of a pin or an unpin (UL-1050). The panel says it while it is open, else the feed.
struct PinNotices: ViewModifier {
    let pins: ChannelPins
    /// False while something covers this screen and would swallow the alert.
    let shows: Bool

    func body(content: Content) -> some View {
        content.alert(title, isPresented: presented) {
            Button("OK", role: .cancel) {}
        }
    }

    private var presented: Binding<Bool> {
        Binding(get: { shows && pins.notice != nil }, set: { if !$0 { pins.notice = nil } })
    }

    private var title: LocalizedStringKey {
        switch pins.notice {
        case .unpinFailed: "Couldn't unpin the message."
        case .forbidden: "You cannot pin or unpin messages in this channel."
        case .messageNotFound: "Message not found."
        case .unclear: "No answer from the server. Check the pinned messages."
        case .pinFailed, nil: "Couldn't pin the message."
        }
    }
}
