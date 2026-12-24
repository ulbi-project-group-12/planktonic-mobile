import AppCore
import SwiftUI

/// "New message" (UL-624): the workspace's people, ticked one or several. One opens the direct
/// message with them, two or more make a new group conversation.
struct NewMessageSheet: View {
    let model: NewConversation
    let navigation: AppNavigation
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        @Bindable var model = model
        NavigationStack {
            content
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .navigationTitle("New message")
                .navigationBarTitleDisplayMode(.inline)
                .searchable(
                    text: $model.query, placement: .navigationBarDrawer(displayMode: .always),
                    prompt: Text("Search people")
                )
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Close") { dismiss() }
                            .disabled(!model.canClose)
                    }
                }
                .safeAreaInset(edge: .bottom) { footer }
        }
        .interactiveDismissDisabled(!model.canClose)
        .task { await model.load() }
        // However the sheet goes, its late answer opens nothing.
        .onDisappear { model.close() }
        .onChange(of: model.notices, initial: true) { before, notices in
            // Only what is new, or everything as the sheet opens.
            let added = before == notices ? notices : notices.filter { !before.contains($0) }
            guard !added.isEmpty else { return }
            let words = added.map { String(localized: text($0)) }.joined(separator: " ")
            AccessibilityNotification.Announcement(words).post()
        }
    }

    @ViewBuilder private var content: some View {
        if let people = model.people {
            if people.isEmpty {
                Text("There is no one else in this workspace yet.")
                    .foregroundStyle(.secondary)
                    .padding()
            } else if model.shown.isEmpty {
                Text("No one found.").foregroundStyle(.secondary)
            } else {
                List(model.shown) { person in
                    row(person)
                }
            }
        } else if model.loadFailure != nil {
            VStack(spacing: 12) {
                Text("Could not load workspace members.")
                    .foregroundStyle(.secondary)
                Button("Try again") { Task { await model.load() } }
            }
            .padding()
        } else {
            ProgressView()
        }
    }

    private func row(_ person: NewConversation.Person) -> some View {
        let picked = model.picked.contains(person.id)
        return Button {
            model.toggle(person.id)
        } label: {
            HStack {
                Text(verbatim: person.name).foregroundStyle(.primary)
                Spacer(minLength: 8)
                Image(systemName: picked ? "checkmark.circle.fill" : "circle")
                    .foregroundStyle(picked ? AnyShapeStyle(.tint) : AnyShapeStyle(.secondary))
                    .accessibilityHidden(true)
            }
            .contentShape(.rect)
        }
        .disabled(model.submitting)
        .accessibilityAddTraits(picked ? .isSelected : [])
    }

    private var footer: some View {
        VStack(spacing: 8) {
            // In place of the hint, so the list keeps its room.
            ForEach(model.notices, id: \.self) { failure in
                Text(text(failure))
                    .foregroundStyle(.red)
            }
            if model.notices.isEmpty {
                Text("Choose two to \(NewConversation.maxOthers) people from this workspace.")
                    .foregroundStyle(.secondary)
            }
            Button {
                // Not the view's task: a request that is out ends also when the sheet closes.
                Task {
                    _ = await model.submit(opening: navigation) { dismiss() }
                }
            } label: {
                Group {
                    if model.isCreating {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text("Creating\u{2026}")
                        }
                    } else if model.submitting {
                        ProgressView()
                    } else {
                        Text(model.isGroup ? "Create group" : "newMessage.send")
                    }
                }
                .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(!model.canSubmit)
            .accessibilityLabel(
                Text(model.isCreating ? "Creating\u{2026}" : model.isGroup ? "Create group" : "newMessage.send"))
        }
        .font(.callout)
        .multilineTextAlignment(.center)
        // Pinned over the list: at the largest sizes it would leave no row in sight.
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .padding()
        .background(.bar)
    }

    private func text(_ failure: NewConversation.Failure) -> LocalizedStringResource {
        switch failure {
        case .forbidden: "You cannot write to this person."
        case .groupRefused: "Could not create the group conversation."
        case .mayHaveBeenCreated: "The conversation may have been created. Check the list before trying again."
        case .offline: "No connection. Check the network and try again."
        case .unavailable: "The server cannot do this right now. Try again later."
        }
    }
}
