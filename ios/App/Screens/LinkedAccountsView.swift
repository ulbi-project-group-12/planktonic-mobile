import AppCore
import AuthenticationServices
import Foundation
import SwiftUI

/// The external accounts the user can sign in with (UL-720). Today the contract knows GitHub:
/// one row shows whether it is linked, and linking runs the same native PKCE flow as sign-in.
struct LinkedAccountsView: View {
    let accounts: LinkedAccounts
    @Environment(\.webAuthenticationSession) private var webAuthenticationSession
    @State private var confirmingUnlink = false
    @State private var confirmingReplace = false
    @State private var openingGitHub = false
    @State private var screenVisible = false

    var body: some View {
        content
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .navigationTitle("Linked accounts")
            .navigationBarTitleDisplayMode(.inline)
            .task { await accounts.load() }
            .onAppear {
                screenVisible = true
                // An action that failed after the user left is not this visit's news.
                accounts.dismissActionFailure()
            }
            .onDisappear {
                screenVisible = false
                accounts.dismissActionFailure()
            }
            .onChange(of: accounts.actionFailure) { _, failure in
                guard failure != nil else { return }
                AccessibilityNotification.Announcement(String(localized: "The action failed")).post()
            }
            .confirmationDialog(
                "Unlink the GitHub account?", isPresented: $confirmingUnlink, titleVisibility: .visible
            ) {
                Button("Unlink", role: .destructive) {
                    Task { await accounts.unlinkGitHub() }
                }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("You can link it again at any time. As long as email sign-in works on this server, you can also sign in with a link sent to your address — even without a password.")
            }
            .confirmationDialog(
                "Link another GitHub account?", isPresented: $confirmingReplace, titleVisibility: .visible
            ) {
                Button("Link another account") { openGitHub() }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("The current GitHub account will be replaced when the new one is linked.")
            }
    }

    @ViewBuilder private var content: some View {
        if let linkedAccounts = accounts.accounts {
            list(linkedAccounts)
        } else if accounts.loadFailure != nil {
            VStack(spacing: 12) {
                Text("Couldn’t load linked accounts")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                LinkedAccountFailureText(failure: accounts.loadFailure)
                Button("Retry") { Task { await accounts.load() } }
                    .disabled(accounts.loading)
            }
            .padding()
        } else {
            ProgressView()
                .accessibilityLabel("Loading linked accounts")
        }
    }

    private func list(_ linkedAccounts: [LinkedAccount]) -> some View {
        let github = linkedAccounts.first { $0.provider == .github }
        return List {
            if accounts.actionFailure != nil {
                Section {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("The action failed").font(.callout.weight(.semibold))
                        LinkedAccountFailureText(failure: accounts.actionFailure)
                    }
                }
            }
            Section {
                row(github)
            } footer: {
                Text("External accounts you can sign in with")
            }
            if accounts.loadFailure != nil {
                Section {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Couldn’t load linked accounts").font(.callout.weight(.semibold))
                        LinkedAccountFailureText(failure: accounts.loadFailure)
                        Button("Retry") { Task { await accounts.load() } }
                            .disabled(accounts.loading)
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
        .refreshable { await accounts.load() }
    }

    private func row(_ account: LinkedAccount?) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .center, spacing: 12) {
                Image(systemName: "chevron.left.forwardslash.chevron.right")
                    .font(.title3)
                    .foregroundStyle(.secondary)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 3) {
                    Text("GitHub")
                        .font(.body.weight(.semibold))
                    if let account {
                        Text(verbatim: "@\(account.login)")
                            .font(.callout)
                            .foregroundStyle(.secondary)
                        if let email = account.email, !email.isEmpty {
                            Text(verbatim: email)
                                .font(.callout)
                                .foregroundStyle(.secondary)
                        }
                        Text("linked \(Self.mediumDate(account.linkedAt))")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        Text("Not linked")
                            .font(.callout)
                            .foregroundStyle(.secondary)
                    }
                }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(rowAccessibility(account))
            }
            actions(account)
                .frame(maxWidth: .infinity, alignment: .trailing)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.vertical, 2)
    }

    @ViewBuilder private func actions(_ account: LinkedAccount?) -> some View {
        let busy = accounts.writeInFlight || openingGitHub
        VStack(alignment: .trailing, spacing: 6) {
            if accounts.linking || accounts.pendingLink != nil || openingGitHub {
                ProgressView()
                    .controlSize(.small)
                    .accessibilityLabel("Linking GitHub account")
                if let pending = accounts.pendingLink {
                    // The way out that does not depend on the sheet: a window closed with GitHub
                    // open may never report back, and the flow would lock every other window.
                    Button("Cancel") { accounts.cancelLink(pending) }
                        .buttonStyle(.bordered)
                        .controlSize(.small)
                }
            } else if account == nil {
                Button("Link account") { openGitHubWhenUnlinked() }
                    .buttonStyle(.bordered)
                    .controlSize(.small)
                    .disabled(busy)
                    .accessibilityHint("Opens GitHub to link the account")
            } else {
                Button("Link another account") { confirmingReplace = true }
                    .buttonStyle(.bordered)
                    .controlSize(.small)
                    .disabled(busy)
                    .accessibilityHint("Opens GitHub to replace the linked account")
            }
            if let account {
                if accounts.unlinking {
                    ProgressView()
                        .controlSize(.small)
                        .accessibilityLabel("Unlinking GitHub account")
                } else {
                    Button("Unlink", role: .destructive) { confirmingUnlink = true }
                        .buttonStyle(.bordered)
                        .controlSize(.small)
                        .disabled(busy)
                        .accessibilityLabel(String(localized: "Unlink GitHub account @\(account.login)"))
                        .accessibilityHint("Asks before unlinking this account")
                }
            }
        }
    }

    private func openGitHubWhenUnlinked() {
        guard !openingGitHub, !accounts.writeInFlight else { return }
        openingGitHub = true
        Task {
            defer { openingGitHub = false }
            guard let decision = await accounts.startLinkWhenUnlinked() else {
                // A failed start is announced with `actionFailure`; a failed reload is not.
                if screenVisible, accounts.actionFailure == nil, accounts.loadFailure != nil {
                    AccessibilityNotification.Announcement(String(localized: "Couldn’t load linked accounts")).post()
                }
                return
            }
            switch decision {
            case .confirmReplacement:
                // Never ask on a screen the user has already left.
                if screenVisible { confirmingReplace = true }
            case .open(let authorization):
                await authenticateGitHub(authorization)
            }
        }
    }

    private func openGitHub() {
        guard !openingGitHub, !accounts.writeInFlight else { return }
        openingGitHub = true
        Task {
            defer { openingGitHub = false }
            guard let authorization = await accounts.startLink() else { return }
            await authenticateGitHub(authorization)
        }
    }

    private func authenticateGitHub(_ authorization: GitHubAuthorization) async {
        // The start can outlive the screen. The authentication sheet is outside the navigation
        // hierarchy, so presenting it does not turn this flag off; a real disappear does.
        guard screenVisible else {
            accounts.cancelLink(authorization)
            return
        }
        let outcome = await GitHubBrowser.authenticate(authorization, session: webAuthenticationSession)
        switch outcome {
        case .redirect(let redirect):
            await accounts.completeLink(authorization, callback: redirect)
        case .cancelled:
            accounts.cancelLink(authorization)
        case .unavailable:
            accounts.cancelLink(authorization, failure: .githubUnavailable)
        }
    }

    private func rowAccessibility(_ account: LinkedAccount?) -> String {
        var parts = ["GitHub"]
        guard let account else {
            parts.append(String(localized: "Not linked"))
            return parts.joined(separator: ", ")
        }
        parts.append("@\(account.login)")
        if let email = account.email, !email.isEmpty { parts.append(email) }
        parts.append(String(localized: "linked \(Self.mediumDate(account.linkedAt))"))
        return parts.joined(separator: ", ")
    }

    /// The web's medium date: month, day and year in the interface's language.
    nonisolated private static func mediumDate(_ date: Date) -> String {
        date.formatted(.dateTime.day().month().year())
    }
}

/// A linked-accounts failure in the user's language; nothing when there is none.
struct LinkedAccountFailureText: View {
    let failure: LinkedAccountFailure?

    var body: some View {
        if let message {
            Text(message)
                .font(.callout)
                .foregroundStyle(.red)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private var message: LocalizedStringKey? {
        guard let failure else { return nil }
        switch failure {
        case .githubStateInvalid:
            return "The linking was interrupted or has expired. Start it again."
        case .githubNoVerifiedEmail:
            return "Your GitHub account’s primary email isn’t verified. Verify it in the GitHub settings, then try again."
        case .githubAccountTaken:
            return "This GitHub account is already linked to another user."
        case .githubUnlinkLockedOut:
            return "You can’t unlink GitHub yet: it’s your only way to sign in, because the account has no password and email sign-in isn’t available on this server. Set a password first."
        case .rateLimited(_):
            return "Too many attempts. Try again a little later."
        case .githubUpstream:
            return "GitHub didn’t answer or refused the request. Try again in a moment."
        case .githubUnavailable:
            return "Signing in with GitHub isn’t available on this server right now."
        case .offline:
            return "Check your internet connection and try again."
        case .general:
            return "The request failed. Try again a little later."
        }
    }
}
