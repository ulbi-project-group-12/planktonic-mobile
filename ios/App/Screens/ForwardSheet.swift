import AppCore
import SwiftUI

/// "Forward message" (UL-607): one channel or conversation and an optional note.
struct ForwardSheet: View {
    let model: ForwardMessage
    let navigation: AppNavigation
    @Environment(\.dismiss) private var dismiss
    @State private var copyUnavailable = false

    var body: some View {
        @Bindable var model = model
        NavigationStack {
            content
                .navigationTitle("Forward message")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(model.copy == nil ? "Cancel" : "Close") { dismiss() }
                            .disabled(model.sending)
                    }
                    if model.copy == nil {
                        ToolbarItem(placement: .confirmationAction) {
                            // In the bar, so that the keyboard never hides it.
                            if model.sending {
                                ProgressView().accessibilityLabel("Sending")
                            } else {
                                Button("Forward") { Task { await model.submit() } }
                                    .disabled(!model.canSubmit)
                                    .keyboardShortcut(.return, modifiers: .command)
                            }
                        }
                    }
                }
        }
        // The note must not be lost with a request out: it gives up after 30 seconds by itself.
        .interactiveDismissDisabled(model.sending)
        .onDisappear { model.close() }
        .onChange(of: model.failure) { _, failure in
            if let failure { announce(String(localized: text(of: failure))) }
        }
        .onChange(of: model.hidden) { _, hidden in
            if let hidden { announce(String(localized: text(of: hidden))) }
        }
        .announcing(
            whyGone: model.targetsFailure.map { String(localized: WorkspaceFailureText.message(of: $0)) })
        .onChange(of: model.copy != nil) { _, done in
            if done { announce(String(localized: "Message forwarded")) }
        }
    }

    @ViewBuilder private var content: some View {
        if model.copy != nil {
            VStack(spacing: 16) {
                Label("Message forwarded", systemImage: "checkmark.circle")
                    .font(.headline)
                if copyUnavailable {
                    Text("This channel is not available to you.")
                        .foregroundStyle(.secondary)
                }
                Button("Open") { copyUnavailable = !model.openCopy(navigation) }
                    .buttonStyle(.borderedProminent)
            }
            .padding()
        } else {
            form
        }
    }

    private var form: some View {
        @Bindable var model = model
        return List {
            Section {
                if let hidden = model.hidden {
                    Text(text(of: hidden)).foregroundStyle(.secondary)
                } else if let preview = model.preview {
                    Text(
                        verbatim: MessageMarkdown.plainPreview(
                            preview, names: model.names,
                            unknownUserLabel: String(
                                localized: "unknown user", comment: "A mention of a user the client does not know")))
                        .lineLimit(4)
                        .foregroundStyle(.secondary)
                }
                if let failure = model.failure {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Couldn't forward the message").font(.callout.bold())
                        Text(text(of: failure)).font(.callout)
                    }
                    .foregroundStyle(.red)
                    .accessibilityElement(children: .combine)
                }
            }
            Section("Note") {
                TextField("Add a note (optional)", text: $model.note, axis: .vertical)
                    .lineLimit(1...5)
                    .disabled(model.sending)
                    .accessibilityLabel("Note")
                let length = model.note.utf16.count
                if length > ForwardMessage.maxNoteLength - 200 {
                    Text(verbatim: "\(length)/\(ForwardMessage.maxNoteLength)")
                        .font(.caption2)
                        .foregroundStyle(model.noteTooLong ? .red : .secondary)
                }
                if model.noteTooLong {
                    Text("Shorten the note to \(ForwardMessage.maxNoteLength) characters")
                        .font(.caption)
                        .foregroundStyle(.red)
                }
            }
            targets
        }
        .searchable(
            text: $model.query, placement: .navigationBarDrawer(displayMode: .always),
            prompt: Text("Choose a channel or conversation"))
    }

    @ViewBuilder private var targets: some View {
        let shown = model.targets
        if model.hidesPublic {
            Section {
                Text("Public channels are not offered: a message from a private channel or a conversation stays out of them.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
        if shown.isEmpty {
            Section {
                if model.isRefused {
                    Text("Workspace not found").foregroundStyle(.secondary)
                } else if let failure = model.targetsFailure {
                    WorkspaceFailureText(failure: failure)
                    Button("Try again") { Task { await model.reloadTargets() } }
                } else if model.loadingTargets {
                    Text("Loading channels\u{2026}").foregroundStyle(.secondary)
                } else {
                    Text("No channels or conversations found.").foregroundStyle(.secondary)
                }
            }
        }
        ForEach(model.projects(of: shown)) { project in
            Section {
                ForEach(project.targets) { row($0) }
            } header: {
                Text(verbatim: project.sharesName ? "\(project.name) (\(project.id))" : project.name)
            }
        }
        section("Direct messages", shown.filter { $0.kind == .direct })
        section("Groups", shown.filter { $0.kind == .group })
    }

    @ViewBuilder private func section(_ title: LocalizedStringKey, _ rows: [ForwardTarget]) -> some View {
        if !rows.isEmpty {
            Section(title) { ForEach(rows) { row($0) } }
        }
    }

    private func row(_ target: ForwardTarget) -> some View {
        let picked = model.target?.id == target.id
        return Button {
            model.pick(target.id)
        } label: {
            HStack(spacing: 8) {
                Image(systemName: icon(target.kind))
                    .foregroundStyle(.secondary)
                    .accessibilityLabel(kindName(target.kind))
                if target.label.isEmpty {
                    Text("Group conversation").foregroundStyle(.primary)
                } else {
                    Text(verbatim: target.label).foregroundStyle(.primary)
                }
                Spacer(minLength: 8)
                if picked {
                    Image(systemName: "checkmark")
                        .foregroundStyle(.tint)
                        .accessibilityHidden(true)
                }
            }
            .contentShape(.rect)
        }
        .disabled(model.sending)
        .accessibilityAddTraits(picked ? .isSelected : [])
    }

    private func icon(_ kind: ForwardTarget.Kind) -> String {
        switch kind {
        case .publicChannel: "number"
        case .privateChannel: "lock"
        case .direct: "person"
        case .group: "person.2"
        }
    }

    private func kindName(_ kind: ForwardTarget.Kind) -> LocalizedStringKey {
        switch kind {
        case .publicChannel: "Public channel"
        case .privateChannel: "Private channel"
        case .direct: "Direct message"
        case .group: "Group conversation"
        }
    }

    private func announce(_ text: String) {
        AccessibilityNotification.Announcement(text).post()
    }

    private func text(of hidden: ForwardMessage.Hidden) -> LocalizedStringResource {
        switch hidden {
        case .channelUnavailable: "This channel is not available to you."
        case .messageUnavailable: "This message is not available."
        case .unconfirmed: "The message is hidden until the channel can be checked."
        }
    }

    private func text(of failure: ForwardMessage.Failure) -> LocalizedStringResource {
        switch failure {
        case .offline: "No connection. Check the network and try again."
        case .unclear:
            "No clear answer: the message may have been forwarded. Trying again with the same target and note makes no second copy. Sending elsewhere does not take it back."
        case .unclearTargetGone:
            "No clear answer: the message may have been forwarded. The chosen channel is not available to you any more, so it cannot be sent there again. Sending elsewhere does not take it back."
        case .unclearTargetArchived:
            "No clear answer: the message may have been forwarded. The chosen channel is archived now, so it cannot be sent there again. Sending elsewhere does not take it back."
        case .unclearTargetClosed:
            "No clear answer: the message may have been forwarded. The chosen channel or conversation cannot take this message now, so it cannot be sent there again. Sending elsewhere does not take it back."
        case .unclearSourceGone:
            "No clear answer: the message may have been forwarded. It cannot be sent again."
        case .sendForbidden: "You cannot send messages to this channel."
        case .forwardForbidden:
            "A message from a private channel or a conversation cannot be forwarded to a public channel."
        case .targetGone: "The chosen channel is not available to you."
        case .rateLimited: "You are going too fast. Try again in a few seconds."
        case .failed: "The server cannot do this right now. Try again later."
        }
    }
}
