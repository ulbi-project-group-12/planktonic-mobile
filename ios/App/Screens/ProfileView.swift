import AppCore
import SwiftUI

/// The Profile section (UL-535): who is signed in, the email confirmation, sign-out and the
/// settings.
struct ProfileView: View {
    let configuration: AppConfiguration
    let session: SessionStore
    let user: CurrentUser?
    @State private var showsSettings = false
    @State private var signingOut = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 24) {
                    if let user {
                        VStack(spacing: 4) {
                            Text(verbatim: user.name).font(.title2.bold())
                            Text(verbatim: user.email).foregroundStyle(.secondary)
                        }
                        if !user.emailVerified {
                            ConfirmEmailCard(session: session, email: user.email)
                        }
                    }
                    Button(role: .destructive) {
                        Task {
                            signingOut = true
                            await session.signOut()
                            signingOut = false
                        }
                    } label: {
                        Text("Sign out").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .disabled(signingOut)
                    if configuration.environment != .prod {
                        EnvironmentBadge(environment: configuration.environment)
                    }
                }
                .padding()
                .frame(maxWidth: 420)
                .frame(maxWidth: .infinity)
            }
            .navigationTitle("Profile")
            .refreshable { await session.refreshProfile() }
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        showsSettings = true
                    } label: {
                        Label("Settings", systemImage: "gearshape")
                    }
                }
            }
            .sheet(isPresented: $showsSettings) {
                SettingsView(configuration: configuration)
            }
        }
    }
}

/// The address is not confirmed yet: paste the link (or its token) from the letter, or ask again.
private struct ConfirmEmailCard: View {
    let session: SessionStore
    let email: String
    @State private var link = ""
    @State private var busy = false
    @State private var failure: AuthFailure?
    @State private var sent = false

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Confirm your email").font(.headline)
            Text("We sent a link to \(email). Open it, or paste it here.")
                .font(.callout)
            TextField("Link from the letter", text: $link)
                .textFieldStyle(.roundedBorder)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            FailureText(failure: failure)
            if sent {
                Text("A new letter is on its way.").font(.callout).foregroundStyle(.tint)
            }
            Button {
                run { await session.confirmEmail(link) }
            } label: {
                Text("Confirm").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(busy || link.trimmingCharacters(in: .whitespaces).isEmpty)
            Button("Send the letter again") {
                run {
                    let result = await session.resendConfirmation()
                    sent = result == nil
                    return result
                }
            }
            .disabled(busy)
        }
        .padding()
        .background(.fill.tertiary, in: RoundedRectangle(cornerRadius: 12))
    }

    private func run(_ action: @escaping @MainActor () async -> AuthFailure?) {
        Task {
            busy = true
            sent = false
            failure = await action()
            busy = false
        }
    }
}

/// Tells a dev or staging build apart from the store app at a glance.
struct EnvironmentBadge: View {
    let environment: AppEnvironment

    var body: some View {
        Text(environment.title)
            .font(.caption.weight(.semibold))
            .padding(.horizontal, 10)
            .padding(.vertical, 4)
            .background(.tint.opacity(0.15), in: Capsule())
            .foregroundStyle(.tint)
    }
}

extension AppEnvironment {
    var title: LocalizedStringKey {
        switch self {
        case .dev: "Development"
        case .staging: "Staging"
        case .prod: "Production"
        }
    }
}

#Preview {
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a", refreshToken: "r"))
    let configuration = AppConfiguration.preview
    ProfileView(
        configuration: configuration,
        session: SessionStore(
            client: APIFactory.authenticatedClient(
                configuration: configuration, tokens: tokens, onSessionEnded: {}, onUpdateRequired: { _ in }),
            tokens: tokens),
        user: CurrentUser(id: "1", email: "ada@example.com", name: "Ada", emailVerified: false))
}
