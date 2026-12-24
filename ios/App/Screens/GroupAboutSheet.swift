import AppCore
import SwiftUI

/// "About channel" of a group conversation (UL-624): who else is in it, and leaving it.
struct GroupAboutSheet: View {
    let model: GroupAbout
    let navigation: AppNavigation
    @Environment(\.dismiss) private var dismiss
    @State private var confirming = false

    var body: some View {
        NavigationStack {
            List {
                Section("Participants") {
                    participants
                }
                Section {
                    if model.leaveFailed {
                        Text("Couldn\u{2019}t leave the group conversation. Try again.")
                            .foregroundStyle(.red)
                        Button("Retry") { leave() }
                    }
                    Button(model.leaving ? "Leaving\u{2026}" : "Leave group", role: .destructive) {
                        confirming = true
                    }
                    .disabled(model.leaving)
                    .confirmationDialog(
                        "Are you sure you want to leave this group conversation?", isPresented: $confirming,
                        titleVisibility: .visible
                    ) {
                        Button("Leave", role: .destructive) { leave() }
                    } message: {
                        Text(
                            "You\u{2019}ll lose access to the conversation and its message history. Only a new group conversation can bring you back."
                        )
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
        .onChange(of: model.leaveFailed) { _, failed in
            if failed {
                AccessibilityNotification.Announcement(
                    String(localized: "Couldn\u{2019}t leave the group conversation. Try again.")
                ).post()
            }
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

    private func leave() {
        // Not the view's task: a request that is out ends also when the sheet closes.
        Task { await model.leave(closing: navigation) }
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
