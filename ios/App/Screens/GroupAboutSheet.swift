import AppCore
import SwiftUI

/// "About channel" of a group conversation (UL-624): who else is in it, and leaving it.
struct GroupAboutSheet: View {
    let model: GroupAbout
    let navigation: AppNavigation
    @Environment(\.dismiss) private var dismiss
    @State private var confirming = false
    /// As the question opened.
    @State private var unsent: GroupAbout.Unsent?

    var body: some View {
        NavigationStack {
            List {
                Section("Participants") {
                    participants
                }
                Section {
                    if let failure {
                        Text(verbatim: failure)
                            .foregroundStyle(.red)
                        // What was written since the first question has had no word about it.
                        Button("Retry") {
                            if model.unsent().isEmpty { leave(told: model.unsent()) } else { ask() }
                        }
                    }
                    Button(model.leaving ? "Leaving\u{2026}" : "Leave group", role: .destructive) {
                        ask()
                    }
                    .disabled(model.leaving)
                    .confirmationDialog(
                        "Are you sure you want to leave this group conversation?", isPresented: $confirming,
                        titleVisibility: .visible
                    ) {
                        Button("Leave", role: .destructive) {
                            if let unsent { leave(told: unsent) }
                        }
                    } message: {
                        // One text: the dialog shows and reads only one.
                        Text(verbatim: question)
                    }
                }
            }
            .navigationTitle("About channel")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
        .task { await model.load() }
        .onChange(of: model.left || model.isGone, initial: true) { _, over in
            if over { dismiss() }
        }
        .onChange(of: failure) { _, failure in
            if let failure { AccessibilityNotification.Announcement(failure).post() }
        }
    }

    @ViewBuilder private var participants: some View {
        if let participants = model.participants {
            if participants.isEmpty {
                Text("Only you are left").foregroundStyle(.secondary)
            }
            ForEach(participants) { person in
                HStack {
                    Text(verbatim: person.name)
                    Spacer(minLength: 8)
                    if !person.active {
                        Text("Deactivated").font(.caption)
                    }
                }
                .foregroundStyle(person.active ? .primary : .secondary)
                .accessibilityElement(children: .combine)
            }
        } else if model.loadFailed {
            Text("Could not load the participants.").foregroundStyle(.secondary)
            Button("Try again") { Task { await model.load() } }
        } else {
            ProgressView()
        }
    }

    private func ask() {
        unsent = model.unsent()
        confirming = true
    }

    private var question: String {
        let access = String(
            localized:
                "You\u{2019}ll lose access to the conversation and its message history. Only a new group conversation can bring you back."
        )
        guard let unsent, !unsent.isEmpty else { return access }
        return "\(lost(unsent)) \(access)"
    }

    /// Said here and not in a second dialog: one opened by the button that closes the first may not show.
    private var failure: String? {
        guard model.leaveFailed else { return nil }
        let failed = String(localized: "Couldn\u{2019}t leave the group conversation. Try again.")
        return model.unsentSince.map { "\(failed) \(lost($0))" } ?? failed
    }

    private func lost(_ unsent: GroupAbout.Unsent) -> String {
        if unsent.messages == 0 {
            String(localized: "Your unsent draft in this group will be deleted.")
        } else if unsent.draft {
            String(localized: "Your draft and \(unsent.messages) unsent messages in this group will be deleted.")
        } else {
            String(localized: "\(unsent.messages) unsent messages in this group will be deleted.")
        }
    }

    private func leave(told: GroupAbout.Unsent) {
        // Not the view's task: a request that is out ends also when the sheet closes.
        Task { await model.leave(closing: navigation, told: told) }
    }
}

/// The way to "About channel" from a group's feed.
struct GroupAboutButton: ViewModifier {
    let directory: ChannelDirectory
    let channelID: String
    let onAbout: (String) -> Void

    func body(content: Content) -> some View {
        content.toolbar {
            if directory.conversation(for: channelID)?.isGroup == true {
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        onAbout(channelID)
                    } label: {
                        Label("About channel", systemImage: "info.circle")
                    }
                }
            }
        }
    }
}
