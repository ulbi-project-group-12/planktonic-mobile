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
        // Also when the workspace is back after a refusal: the people have gone with it, and the ticks stay.
        .task(id: model.isRefused) { if !model.isRefused { await model.load() } }
        .announcing(
            whyGone: !model.isRefused && model.people == nil && model.loadFailure != nil
                ? String(localized: "Could not load workspace members.") : nil)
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
        if model.isRefused {
            WorkspaceRefusedView { Task { await model.reopen() } }
        } else if let people = model.people {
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
            // In place of the hint, so the list keeps its room. All of it is above the button, which stays
            // where it is.
            ForEach(model.notices, id: \.self) { notice($0) }
            if model.earlierGroupID != nil {
                Button("Open conversation") {
                    Task { await model.openEarlier(in: navigation) { dismiss() } }
                }
                .buttonStyle(.bordered)
                .disabled(model.submitting)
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

    @ViewBuilder private func notice(_ failure: NewConversation.Failure) -> some View {
        switch failure {
        case .mayHaveBeenCreated, .earlierMayExist:
            // As tall as the taller of the two: a tap on a person switches them.
            ZStack {
                ForEach([NewConversation.Failure.mayHaveBeenCreated, .earlierMayExist], id: \.self) { one in
                    Text(text(one))
                        .foregroundStyle(.red)
                        .opacity(one == failure ? 1 : 0)
                        .accessibilityHidden(one != failure)
                }
            }
        default:
            Text(text(failure)).foregroundStyle(.red)
        }
    }

    private func text(_ failure: NewConversation.Failure) -> LocalizedStringResource {
        switch failure {
        case .forbidden: "You cannot write to this person."
        case .groupRefused: "Could not create the group conversation."
        case .mayHaveBeenCreated:
            "The conversation may already be created. “Create group” repeats the same request, so it should open that one, not make another."
        case .earlierMayExist:
            "A conversation with the people you chose before may already be created. If it is, this one may not be created, and you will see that here."
        case .earlierExists:
            if let names = model.earlierNames {
                "A conversation with your earlier choice already exists: \(names). A new one will be a separate conversation."
            } else {
                "A conversation with your earlier choice already exists. A new one will be a separate conversation."
            }
        case .earlierLeft:
            "The conversation was already created, and you are no longer in it. If you create it now, it will be a new conversation."
        case .createdElsewhere:
            "This conversation has just been created in another window. A new one will be a separate conversation."
        case .offline: "No connection. Check the network and try again."
        case .unavailable: "The server cannot do this right now. Try again later."
        }
    }
}
