import AppCore
import SwiftUI

/// The current workspace, or what to do without one (UL-503).
struct WorkspaceSummary: View {
    let workspaces: WorkspaceStore
    let onCreate: () -> Void

    var body: some View {
        VStack(spacing: 12) {
            if let current = workspaces.current {
                Text(verbatim: current.name).font(.title.bold())
                Text(verbatim: current.slug).font(.callout.monospaced()).foregroundStyle(.secondary)
                Text("Channels are coming soon.").foregroundStyle(.secondary)
            } else if workspaces.loaded {
                Text("You are not in any workspace yet.").font(.headline)
                Text("Create one, or open an invitation link from a colleague.")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                Button(action: onCreate) {
                    Text("Create a workspace").frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
            } else if workspaces.loadFailure != nil {
                WorkspaceFailureText(failure: workspaces.loadFailure)
                Button("Try again") { Task { await workspaces.load() } }
            } else {
                ProgressView()
            }
        }
        .frame(maxWidth: .infinity)
        .padding()
        .background(.fill.tertiary, in: RoundedRectangle(cornerRadius: 12))
    }
}

/// Switches the current workspace; the choice survives a relaunch.
struct WorkspaceSwitcher: View {
    let workspaces: WorkspaceStore
    let onCreate: () -> Void

    var body: some View {
        Menu {
            ForEach(workspaces.workspaces) { workspace in
                Button {
                    Task { await workspaces.select(workspace.slug) }
                } label: {
                    if workspace.slug == workspaces.currentSlug {
                        Label(workspace.name, systemImage: "checkmark")
                    } else {
                        Text(verbatim: workspace.name)
                    }
                }
            }
            Divider()
            Button(action: onCreate) {
                Label("Create a workspace", systemImage: "plus")
            }
        } label: {
            Label("Workspaces", systemImage: "square.stack")
        }
    }
}

/// A new workspace: the name, and an address (slug) proposed from it until edited.
struct CreateWorkspaceSheet: View {
    let workspaces: WorkspaceStore
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var slug = ""
    @State private var slugEdited = false
    @State private var busy = false
    @State private var failure: WorkspaceFailure?

    private var trimmedName: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("Workspace name", text: $name)
                        .onChange(of: name) {
                            if !slugEdited { slug = WorkspaceSlugRule.suggest(from: name) }
                        }
                    TextField("Address", text: $slug)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .onChange(of: slug) {
                            if slug != WorkspaceSlugRule.suggest(from: name) { slugEdited = true }
                            failure = nil
                        }
                } footer: {
                    Text("Lowercase Latin letters, digits and hyphens, up to 40 characters.")
                }
                if failure != nil {
                    WorkspaceFailureText(failure: failure)
                }
            }
            .navigationTitle("New workspace")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }.disabled(busy)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Create") {
                        busy = true
                        Task {
                            failure = await workspaces.create(name: trimmedName, slug: slug)
                            busy = false
                            if failure == nil { dismiss() }
                        }
                    }
                    .disabled(
                        busy || trimmedName.isEmpty || trimmedName.utf16.count > WorkspaceSlugRule.nameMaxLength
                            || !WorkspaceSlugRule.isValid(slug))
                }
            }
            .interactiveDismissDisabled(busy)
        }
    }
}

/// An invitation link: what it joins, then join or not now.
struct InviteSheet: View {
    let workspaces: WorkspaceStore
    let invite: PendingInvite
    @Environment(\.dismiss) private var dismiss
    @State private var preview: InvitePreview?
    @State private var failure: WorkspaceFailure?
    @State private var busy = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 16) {
                if let preview {
                    Text("Join \(preview.workspaceName)?").font(.title2.bold())
                        .multilineTextAlignment(.center)
                    // A role this version does not know is not described as another one.
                    if preview.role == "ADMIN" || preview.role == "MEMBER" {
                        Text(preview.role == "ADMIN" ? "You will be an admin." : "You will be a member.")
                            .foregroundStyle(.secondary)
                    }
                    WorkspaceFailureText(failure: failure)
                    Button {
                        busy = true
                        Task {
                            failure = await workspaces.accept(invite)
                            busy = false
                            if failure == nil { dismiss() }
                        }
                    } label: {
                        Text("Join").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(busy)
                } else if failure != nil {
                    WorkspaceFailureText(failure: failure)
                } else {
                    ProgressView()
                }
            }
            .padding()
            .frame(maxWidth: 420)
            .navigationTitle("Invitation")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Not now") {
                        workspaces.pendingInvite = nil
                        dismiss()
                    }
                    .disabled(busy)
                }
            }
            .interactiveDismissDisabled(busy)
            .task {
                switch await workspaces.preview(invite) {
                case .success(let answer): preview = answer
                case .failure(let error): failure = error
                }
            }
        }
        .presentationDetents([.medium])
    }
}

extension View {
    /// VoiceOver hears once why rows are gone. Nil: they are there, or on their way. [isShown] counts at that moment: what
    /// comes into view later is there to be read.
    func announcing(whyGone words: String?, isShown: Bool = true) -> some View {
        onChange(of: words) { _, words in
            if let words, isShown { AccessibilityNotification.Announcement(words).post() }
        }
    }

    /// The same of the chats and projects. A refused workspace has its own words (`WorkspaceRefusedView`).
    func announcing(hiddenListsOf directory: ChannelDirectory, isShown: Bool = true) -> some View {
        announcing(
            whyGone: directory.listsAreHidden && !directory.isRefused
                ? directory.loadFailure.map { String(localized: WorkspaceFailureText.message(of: $0)) } : nil,
            isShown: isShown)
    }
}

/// In place of chats or projects that no lists have confirmed since a connect (`ChannelDirectory.listsAreHidden`).
struct HiddenLists: View {
    let directory: ChannelDirectory

    var body: some View {
        if let failure = directory.loadFailure {
            VStack(spacing: 12) {
                WorkspaceFailureText(failure: failure)
                Button("Try again") { Task { await directory.reload() } }
            }
        } else {
            ProgressView().frame(maxWidth: .infinity)
        }
    }
}

/// A workspace failure in the user's language; nothing when there is none.
struct WorkspaceFailureText: View {
    let failure: WorkspaceFailure?

    var body: some View {
        if let failure {
            Text(Self.message(of: failure))
                .font(.callout)
                .foregroundStyle(.red)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    static func message(of failure: WorkspaceFailure) -> LocalizedStringResource {
        switch failure {
        case .slugTaken: return "This address is taken. Choose another one."
        case .invalid(let code):
            return code == "workspace.slug_reserved"
                ? "This address is reserved. Choose another one." : "Check the fields and try again."
        case .workspaceNotFound: return "This workspace is not available to you."
        case .inviteNotFound: return "This invitation does not exist."
        case .inviteGone(let code):
            switch code {
            case "invite.expired": return "This invitation has expired. Ask for a new one."
            case "invite.consumed": return "This invitation has already been used."
            default: return "This invitation has been revoked."
            }
        case .inviteForbidden: return "You cannot accept this invitation."
        case .offline: return "No connection. Check the network and try again."
        case .unavailable: return "The server cannot do this right now. Try again later."
        }
    }
}
