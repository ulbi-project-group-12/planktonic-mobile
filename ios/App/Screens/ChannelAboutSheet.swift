import AppCore
import SwiftUI

/// "About channel" of a project's channel (UL-620): its members, and in a private one the invitations of its
/// admins and leaving.
struct ChannelAboutSheet: View {
    let model: ChannelAbout
    let directory: ChannelDirectory
    let navigation: AppNavigation
    @Environment(\.dismiss) private var dismiss
    @State private var choosing = false
    /// The rows a question is about.
    @State private var removing: ChannelAbout.Member?
    @State private var revoking: ChannelAbout.Invitation?

    var body: some View {
        NavigationStack {
            List {
                if model.isUnavailable {
                    Section {
                        Text("This channel is not available to you.").foregroundStyle(.secondary)
                        Button("Try again") { Task { await model.retry() } }
                    }
                } else {
                    kind
                    outcome
                    invite
                    invitations
                    Section("Members") { members }
                }
                // Not gone with the feed alone: a leave that is out says here how it ended.
                if !model.isRefused, let exit = model.exit {
                    LeaveSection(place: .channel, model: exit, navigation: navigation) { await model.load() }
                }
            }
            .navigationTitle("About channel")
            .navigationBarTitleDisplayMode(.inline)
            .navigationDestination(isPresented: $choosing) {
                InviteePicker(model: model) { person in
                    choosing = false
                    Task { await model.invite(person) }
                }
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
        .task(id: model.changesElsewhere) { await model.load() }
        .announcing(
            whyGone: !model.isUnavailable && model.members == nil && model.loadFailed
                ? String(localized: "Couldn\u{2019}t load channel members") : nil)
        .announcing(
            whyGone: model.candidates != nil && model.invitations == nil && model.invitationsFailed
                ? String(localized: "Could not load invitations") : nil)
        .onChange(of: model.isOver, initial: true) { _, over in
            if over { dismiss() }
        }
        // Nobody can be chosen any more: the right went, or the channel.
        .onChange(of: model.mayNotInvite) { _, none in
            if none { choosing = false }
        }
        // These name people.
        .onChange(of: model.isUnavailable) { _, unavailable in
            if unavailable { (choosing, removing, revoking) = (false, nil, nil) }
        }
        .onChange(of: model.needsRead) { _, needsRead in
            if needsRead { Task { await model.load() } }
        }
        // Only what is new: when one line goes, the others are not read again.
        .onChange(of: said) { old, new in
            let news = new.filter { !old.contains($0) }
            if !news.isEmpty { AccessibilityNotification.Announcement(news.joined(separator: " ")).post() }
        }
        .confirmationDialog(
            removing.map { String(localized: "Remove \($0.name) from the channel?") } ?? "",
            isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }),
            titleVisibility: .visible, presenting: removing
        ) { member in
            Button("Remove from channel", role: .destructive) { Task { await model.remove(member.id) } }
        } message: { _ in
            Text(
                "They will lose access to this private channel and its history. To come back, they will need a new invitation."
            )
        }
        .confirmationDialog(
            revoking.map { String(localized: "Revoke the invitation for \($0.recipientName)? The link will stop working.") }
                ?? "",
            isPresented: Binding(get: { revoking != nil }, set: { if !$0 { revoking = nil } }),
            titleVisibility: .visible, presenting: revoking
        ) { invitation in
            Button("Revoke", role: .destructive) { Task { await model.revoke(invitation.id) } }
        }
    }

    private var kind: some View {
        Section {
            Label {
                VStack(alignment: .leading) {
                    if let name = directory.title(for: model.channelID) { Text(verbatim: name) }
                    Text(model.isPrivate ? "Private channel" : "Public channel")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            } icon: {
                Image(systemName: model.isPrivate ? "lock" : "number")
            }
            .accessibilityElement(children: .combine)
        }
    }

    /// What became of the last change, and who had accepted before a revoke.
    @ViewBuilder private var outcome: some View {
        if !said.isEmpty {
            Section {
                if let result {
                    Text(verbatim: result)
                        .foregroundStyle(model.failure == nil ? AnyShapeStyle(.primary) : AnyShapeStyle(.red))
                }
                if let created = model.created, let link = model.link(of: created.id) {
                    InviteLinkActions(link: link)
                }
                ForEach(model.joinedMeanwhile) { Text(verbatim: joined($0)) }
            }
        }
    }

    @ViewBuilder private var invite: some View {
        if let candidates = model.candidates {
            Section {
                if candidates.isEmpty {
                    Text("Everyone in the project is already in this channel.").foregroundStyle(.secondary)
                } else {
                    Button {
                        choosing = true
                    } label: {
                        Label("Invite someone", systemImage: "person.badge.plus")
                    }
                    .disabled(model.working != nil)
                }
                if model.working?.action == .invite { ProgressView() }
            }
        }
    }

    @ViewBuilder private var invitations: some View {
        if model.candidates != nil {
            Section("Pending invitations") {
                ForEach(model.invitations ?? []) { invitation in
                    row(invitation)
                }
                if model.invitationsFailed {
                    Text("Could not load invitations").foregroundStyle(.secondary)
                    Button("Try again") { Task { await model.load() } }
                } else if model.invitations == nil {
                    ProgressView()
                } else if model.invitations?.isEmpty == true {
                    Text("No pending invitations.").foregroundStyle(.secondary)
                }
            }
        }
    }

    private func row(_ invitation: ChannelAbout.Invitation) -> some View {
        HStack {
            VStack(alignment: .leading) {
                Text(verbatim: invitation.recipientName)
                Text("Expires \(invitation.expiresAt.formatted(date: .abbreviated, time: .shortened))")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            .accessibilityElement(children: .combine)
            Spacer(minLength: 8)
            if model.working?.id == invitation.id {
                ProgressView()
            } else {
                Menu {
                    if let link = model.link(of: invitation.id) { InviteLinkActions(link: link) }
                    Button("Revoke", systemImage: "xmark.circle", role: .destructive) { revoking = invitation }
                        .disabled(model.working != nil)
                } label: {
                    Label("Actions for the invitation of \(invitation.recipientName)", systemImage: "ellipsis.circle")
                        .labelStyle(.iconOnly)
                }
            }
        }
    }

    @ViewBuilder private var members: some View {
        if let members = model.members {
            ForEach(members) { member in
                HStack {
                    VStack(alignment: .leading) {
                        HStack {
                            Text(verbatim: member.name)
                            if directory.isOnline(member.id) { OnlineDot() }
                        }
                        if member.isAdmin {
                            Text("Channel admin").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .accessibilityElement(children: .combine)
                    Spacer(minLength: 8)
                    if model.working?.id == member.id {
                        ProgressView()
                    } else if member.canRemove {
                        Button(role: .destructive) {
                            removing = member
                        } label: {
                            Label("Remove \(member.name) from the channel", systemImage: "person.badge.minus")
                                .labelStyle(.iconOnly)
                        }
                        .buttonStyle(.borderless)
                        .disabled(model.working != nil)
                    }
                }
            }
        }
        if model.loadFailed {
            Text("Couldn\u{2019}t load channel members").foregroundStyle(.secondary)
            Button("Try again") { Task { await model.load() } }
        } else if model.members == nil {
            ProgressView()
        }
    }

    /// The lines of `outcome`.
    private var said: [String] { [result].compactMap { $0 } + model.joinedMeanwhile.map(joined) }

    private var result: String? {
        if let failure = model.failure { return text(of: failure) }
        guard model.created != nil else { return nil }
        return String(localized: "Invitation created. The recipient can join by accepting it.")
    }

    private func joined(_ invitation: ChannelAbout.Invitation) -> String {
        String(localized: "\(invitation.recipientName) has already accepted the invitation and is in the channel.")
    }

    private func text(of failure: ChannelAbout.Failure) -> String {
        let failed =
            switch failure.action {
            case .invite: String(localized: "Couldn\u{2019}t create the invitation")
            case .revoke: String(localized: "Could not revoke the invitation")
            case .remove: String(localized: "Couldn\u{2019}t remove the member")
            }
        let reason =
            switch failure.reason {
            case .failed: String(localized: "Try again.")
            case .offline: String(localized: "No connection. Check the network and try again.")
            case .rateLimited: String(localized: "You are going too fast. Try again in a few seconds.")
            case .notAllowed: String(localized: "Only an admin can do this, and only while the channel is not archived.")
            case .alreadyMember: String(localized: "This person is already in the channel.")
            case .recipientGone: String(localized: "This person is no longer in the project.")
            case .unclear:
                String(localized: "The server\u{2019}s answer was lost, so the change may have been made. Read the lists again before another try.")
            case .hidden:
                String(localized: "The server\u{2019}s answer was lost, so the change may have been made. You can\u{2019}t see the invitations of this channel any more.")
            }
        // What is not known to have failed is not called a failure.
        return [.unclear, .hidden].contains(failure.reason) ? reason : "\(failed). \(reason)"
    }
}

/// Share and copy of an invitation's link: the server tells nobody about an invitation.
private struct InviteLinkActions: View {
    let link: URL

    var body: some View {
        ShareLink(item: link) { Label("Share invitation link", systemImage: "square.and.arrow.up") }
        Button {
            UIPasteboard.general.url = link
            AccessibilityNotification.Announcement(String(localized: "Link copied.")).post()
        } label: {
            Label("Copy link", systemImage: "doc.on.doc")
        }
    }
}

/// Whom to invite: the project's members who are not in the channel yet.
private struct InviteePicker: View {
    let model: ChannelAbout
    let onPick: (String) -> Void
    @State private var query = ""

    private var shown: [ChannelAbout.Candidate] {
        let needle = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let all = model.candidates ?? []
        return needle.isEmpty ? all : all.filter { $0.name.localizedStandardContains(needle) }
    }

    var body: some View {
        List(shown) { person in
            Button {
                onPick(person.id)
            } label: {
                HStack {
                    Text(verbatim: person.name).foregroundStyle(.primary)
                    Spacer(minLength: 8)
                    if model.isInvited(person.id) {
                        Text("Invited").font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
            .disabled(model.working != nil)
        }
        .overlay {
            if model.members == nil {
                if model.loadFailed {
                    VStack(spacing: 12) {
                        Text("Couldn\u{2019}t load channel members").foregroundStyle(.secondary)
                        Button("Try again") { Task { await model.load() } }
                    }
                } else {
                    ProgressView()
                }
            } else if shown.isEmpty, !query.isEmpty {
                ContentUnavailableView.search(text: query)
            }
        }
        .navigationTitle("Choose a project member")
        .navigationBarTitleDisplayMode(.inline)
        .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always), prompt: "Search people")
    }
}

/// An opened invitation to a private channel. The api has no preview of it, so the sheet names no channel.
struct ChannelInviteSheet: View {
    @State private var model: ChannelInvitation
    let navigation: AppNavigation

    init(model: ChannelInvitation, navigation: AppNavigation) {
        _model = State(initialValue: model)
        self.navigation = navigation
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 16) {
                    Image(systemName: "lock").font(.largeTitle).foregroundStyle(.secondary).accessibilityHidden(true)
                    Text("Private channel invitation").font(.title2.bold()).multilineTextAlignment(.center)
                    if model.isIn {
                        Text("You are in the channel now.").multilineTextAlignment(.center)
                    }
                    if !model.isOver, let workspace = model.switchesTo {
                        Group {
                            if let name = workspace.name {
                                Text("The app will switch to the workspace \(name).")
                            } else {
                                Text("The app will switch to another workspace.")
                            }
                        }
                        .multilineTextAlignment(.center)
                    }
                    if !model.isOver, let warning {
                        Label { Text(verbatim: warning) } icon: { Image(systemName: "exclamationmark.triangle") }
                            .font(.callout).foregroundStyle(.red)
                    }
                    if let failure {
                        Text(verbatim: failure).font(.callout).foregroundStyle(.red).multilineTextAlignment(.center)
                    }
                    Button {
                        // Not the view's task: closing the sheet does not take the answer back.
                        Task { await model.accept(opening: navigation) }
                    } label: {
                        Group {
                            if model.accepting {
                                ProgressView()
                            } else if model.isIn {
                                Text("Open channel")
                            } else {
                                Text("Accept invitation")
                            }
                        }
                        .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(model.accepting || model.isOver)
                }
                .padding()
                .frame(maxWidth: 420)
                .frame(maxWidth: .infinity)
            }
            .navigationTitle("Invitation")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.isOver ? "Close" : "Not now") { model.close() }
                }
            }
        }
        .presentationDetents([.medium, .large])
        .onAppear { model.look() }
        // A press that found more to lose has asked for nothing: that must not pass unheard.
        .onChange(of: model.stops) { _, _ in
            if let warning { AccessibilityNotification.Announcement(warning).post() }
        }
        .onChange(of: failure) { _, failure in
            if let failure { AccessibilityNotification.Announcement(failure).post() }
        }
    }

    /// What goes with the switch: the reader can close the sheet and send it first.
    private var warning: String? {
        var (file, edit) = (false, false)
        for item in model.losing {
            switch item {
            case .file: file = true
            case .edit: edit = true
            }
        }
        guard file || edit else { return nil }
        return [
            file ? String(localized: "Your attached files that are not sent will be lost.") : nil,
            edit ? String(localized: "Your unsaved edit of a message will be lost.") : nil,
            model.asksAgain
                ? String(localized: "More that is not sent was found, so nothing was opened. Press again to go on.") : nil,
            String(localized: "To keep it, choose \u{201C}Not now\u{201D} and send or save it first."),
        ].compactMap { $0 }.joined(separator: " ")
    }

    private var failure: String? {
        switch model.failure {
        case nil: nil
        case .expired: String(localized: "This invitation has expired. Ask for a new one.")
        case .unavailable:
            String(localized: "This invitation is unavailable. It may have been revoked, or it is for another account.")
        case .offline: String(localized: "No connection. Check the network and try again.")
        case .rateLimited: String(localized: "You are going too fast. Try again in a few seconds.")
        case .failed: String(localized: "Couldn\u{2019}t accept the invitation. Try again.")
        case .unclear:
            String(localized: "The server\u{2019}s answer was lost: you may already be in the channel. Try again.")
        case .notOpened: String(localized: "Couldn\u{2019}t open the channel. Try again.")
        }
    }
}
