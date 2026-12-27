import AppCore
import SwiftUI

/// "Leave" of an "About channel" screen: a group's (UL-624) or a private channel's (UL-620).
struct LeaveSection: View {
    enum Place { case group, channel }

    let place: Place
    let model: ChannelLeave
    let navigation: AppNavigation
    /// The reader has not left after all.
    var onFailed: () async -> Void = {}
    @State private var confirming = false
    /// As the question opened.
    @State private var unsent: ChannelLeave.Unsent?

    var body: some View {
        Section {
            if let failure {
                Text(verbatim: failure)
                    .foregroundStyle(.red)
                // What was written since the first question has had no word about it.
                Button("Retry") {
                    if model.unsent().isEmpty { leave(told: model.unsent()) } else { ask() }
                }
            }
            Button(role: .destructive) {
                ask()
            } label: {
                if model.leaving {
                    Text("Leaving\u{2026}")
                } else {
                    switch place {
                    case .group: Text("Leave group")
                    case .channel: Text("Leave channel")
                    }
                }
            }
            .disabled(model.leaving)
            .confirmationDialog(title, isPresented: $confirming, titleVisibility: .visible) {
                Button("Leave", role: .destructive) {
                    if let unsent { leave(told: unsent) }
                }
            } message: {
                // One text: the dialog shows and reads only one.
                Text(verbatim: question)
            }
        }
        .onChange(of: failure) { _, failure in
            if let failure { AccessibilityNotification.Announcement(failure).post() }
        }
    }

    private var title: LocalizedStringKey {
        switch place {
        case .group: "Are you sure you want to leave this group conversation?"
        case .channel: "Are you sure you want to leave this channel?"
        }
    }

    private func ask() {
        unsent = model.unsent()
        confirming = true
    }

    private var question: String {
        let access =
            switch place {
            case .group:
                String(
                    localized:
                        "You\u{2019}ll lose access to the conversation and its message history. Only a new group conversation can bring you back."
                )
            case .channel:
                String(localized: "You\u{2019}ll lose access to the channel and its message history.")
            }
        guard let unsent, !unsent.isEmpty else { return access }
        return "\(lost(unsent)) \(access)"
    }

    /// Said here and not in a second dialog: one opened by the button that closes the first may not show.
    private var failure: String? {
        guard model.leaveFailed else { return nil }
        let failed =
            switch place {
            case .group: String(localized: "Couldn\u{2019}t leave the group conversation. Try again.")
            case .channel: String(localized: "Couldn\u{2019}t leave the channel. Try again.")
            }
        return model.unsentSince.map { "\(failed) \(lost($0))" } ?? failed
    }

    private func lost(_ unsent: ChannelLeave.Unsent) -> String {
        let unread = String(localized: "A saved draft here could not be read. It will be deleted too.")
        guard unsent.draft || unsent.messages > 0 else { return unread }
        return unsent.unread ? "\(named(unsent)) \(unread)" : named(unsent)
    }

    private func named(_ unsent: ChannelLeave.Unsent) -> String {
        switch (place, unsent.messages, unsent.draft) {
        case (.group, 0, _): String(localized: "Your unsent draft in this group will be deleted.")
        case (.group, let count, true):
            String(localized: "Your draft and \(count) unsent messages in this group will be deleted.")
        case (.group, let count, false):
            String(localized: "\(count) unsent messages in this group will be deleted.")
        case (.channel, 0, _): String(localized: "Your unsent draft in this channel will be deleted.")
        case (.channel, let count, true):
            String(localized: "Your draft and \(count) unsent messages in this channel will be deleted.")
        case (.channel, let count, false):
            String(localized: "\(count) unsent messages in this channel will be deleted.")
        }
    }

    private func leave(told: ChannelLeave.Unsent) {
        // Not the view's task: a request that is out ends also when the sheet closes.
        Task {
            await model.leave(closing: navigation, told: told)
            if !model.left { await onFailed() }
        }
    }
}
