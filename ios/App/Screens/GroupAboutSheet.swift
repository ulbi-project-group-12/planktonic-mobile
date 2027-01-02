import AppCore
import SwiftUI

/// "About channel" of a group conversation (UL-624): who else is in it, and leaving it.
struct GroupAboutSheet: View {
    let model: GroupAbout
    let directory: ChannelDirectory
    let navigation: AppNavigation
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if model.isUnavailable {
                    Section {
                        Text("This channel is not available to you.").foregroundStyle(.secondary)
                        Button("Try again") { Task { await model.retry() } }
                    }
                } else {
                    Section("Participants") {
                        participants
                    }
                }
                LeaveSection(place: .group, model: model.exit, navigation: navigation)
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
        .announcing(
            whyGone: !model.isUnavailable && model.participants == nil && model.loadFailed
                ? String(localized: "Could not load the participants.") : nil)
        .onChange(of: model.needsRead) { _, needsRead in
            if needsRead { Task { await model.load() } }
        }
        .onChange(of: model.exit.left || model.exit.isGone, initial: true) { _, over in
            if over { dismiss() }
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
                    if person.active, directory.isOnline(person.id) { OnlineDot() }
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
}

/// The way to "About channel" from the feed of a group or of a project's channel.
struct AboutChannelButton: ViewModifier {
    let directory: ChannelDirectory
    let channelID: String
    let onAbout: (String) -> Void

    func body(content: Content) -> some View {
        content.toolbar {
            if !directory.isClosed(channelID),
                directory.conversation(for: channelID)?.isGroup == true || directory.projectChannel(channelID) != nil
            {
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
