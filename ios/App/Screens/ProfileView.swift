import AppCore
import SwiftUI

/// The Profile section (UL-535): who is signed in, the email confirmation, sign-out and the
/// settings.
struct ProfileView: View {
    let configuration: AppConfiguration
    let session: SessionStore
    let user: CurrentUser?
    let window: UUID
    @Environment(\.scenePhase) private var scenePhase
    @State private var showsSettings = false
    @State private var showsEditor = false
    @State private var signingOut = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 24) {
                    if let user {
                        VStack(spacing: 4) {
                            Text(verbatim: user.name).font(.title2.bold())
                            Text(verbatim: user.email).foregroundStyle(.secondary)
                            Text(verbatim: user.tz).font(.callout).foregroundStyle(.secondary)
                            profileLanguageName(user.locale ?? ProfileLanguage.current.rawValue)
                                .font(.callout)
                                .foregroundStyle(.secondary)
                        }
                        if !user.emailVerified {
                            ConfirmEmailCard(session: session, email: user.email)
                        }
                    }
                    if let quietTime = session.quietTime {
                        NavigationLink {
                            NotificationSettingsView(quietTime: quietTime, user: user, window: window)
                        } label: {
                            Label {
                                Text(verbatim: notificationRowTitle(quietTime, user: user))
                            } icon: {
                                Image(systemName: "bell")
                            }
                            .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .accessibilityHint("Shows do-not-disturb and working-hours settings")
                    }
                    if let devices = session.deviceSessions {
                        NavigationLink {
                            DevicesView(devices: devices)
                        } label: {
                            Label("Devices", systemImage: "iphone")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .accessibilityHint("Shows where your account is signed in")
                    }
                    if let twoFactor = session.twoFactorSettings {
                        NavigationLink {
                            SecurityView(settings: twoFactor)
                                .id(ObjectIdentifier(twoFactor))
                        } label: {
                            Label("Security", systemImage: "lock.shield")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .accessibilityHint("Shows two-factor authentication")
                    }
                    if let linkedAccounts = session.linkedAccounts {
                        NavigationLink {
                            LinkedAccountsView(accounts: linkedAccounts)
                        } label: {
                            Label("Linked accounts", systemImage: "link")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .accessibilityHint("Shows external accounts you can sign in with")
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
            .task(id: session.quietTime?.accountID) {
                await session.quietTime?.load()
            }
            .onChange(of: scenePhase) { _, phase in
                if phase == .active { Task { await session.quietTime?.load() } }
            }
            .refreshable {
                await session.refreshProfile()
                await session.quietTime?.load()
            }
            .toolbar {
                if user != nil {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("Edit") { showsEditor = true }
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        showsSettings = true
                    } label: {
                        Label("Settings", systemImage: "gearshape")
                    }
                }
            }
            .sheet(isPresented: $showsEditor) {
                if let user { EditProfileView(session: session, user: user) }
            }
            .sheet(isPresented: $showsSettings) {
                SettingsView(configuration: configuration)
            }
        }
    }
}

/// The profile row is plain "Notifications" before the first successful read; after one an active
/// period carries its end in the profile zone.
@MainActor private func notificationRowTitle(_ quietTime: QuietTimeStore, user: CurrentUser?) -> String {
    guard let until = quietTime.activeUntil else { return String(localized: "Notifications") }
    let zone = QuietTimeZone.zone(user?.tz ?? TimeZone.current.identifier)
    let end = QuietTimeEndFormat.text(for: until, now: Date.now, zone: zone)
    return String(localized: "Do not disturb until \(end)")
}

/// A language by its code, one this version does not offer included.
private func profileLanguageName(_ code: String) -> Text {
    switch ProfileLanguage(rawValue: code) {
    case .en: Text("English")
    case .ru: Text("Russian")
    case nil: Text(verbatim: Locale.current.localizedString(forLanguageCode: code) ?? code)
    }
}

/// Name, time zone and language editing (UL-712). The zone comes from the device's IANA catalog;
/// client validation mirrors packages/contracts/src/user.ts so a wrong name never reaches the api.
private struct EditProfileView: View {
    let session: SessionStore
    let user: CurrentUser
    @Environment(\.dismiss) private var dismiss
    @State private var name: String
    @State private var timeZone: String
    @State private var language: String
    @State private var busy = false
    @State private var failure: AuthFailure?

    init(session: SessionStore, user: CurrentUser) {
        self.session = session
        self.user = user
        _name = State(initialValue: user.name)
        _timeZone = State(initialValue: user.tz)
        _language = State(initialValue: user.locale ?? ProfileLanguage.current.rawValue)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("Name", text: $name)
                        .textContentType(.name)
                        .autocorrectionDisabled()
                        .disabled(busy)
                    if let nameProblem {
                        Text(nameProblem).font(.callout).foregroundStyle(.red)
                    }
                } footer: {
                    Text("2–15 characters, as on the web.")
                }
                Section {
                    Picker("Time zone", selection: $timeZone) {
                        ForEach(Self.timeZones, id: \.self) { zone in
                            Text(verbatim: zone).tag(zone)
                        }
                    }
                    .pickerStyle(.navigationLink)
                    .disabled(busy)
                } footer: {
                    Text("Used for dates, reminders and meeting times.")
                }
                Section {
                    Picker("Language", selection: $language) {
                        Text("English").tag("en")
                        Text("Russian").tag("ru")
                        // Saved by a newer app or the web: shown and kept until the user picks another.
                        if let saved = user.locale, ProfileLanguage(rawValue: saved) == nil {
                            profileLanguageName(saved).tag(saved)
                        }
                    }
                    .pickerStyle(.inline)
                    .labelsHidden()
                    .disabled(busy)
                } header: {
                    Text("Language")
                } footer: {
                    Text("Letters, pushes and the interface use this language. The interface fully applies the next time the app opens.")
                }
                if failure != nil {
                    Section { FailureText(failure: failure) }
                }
            }
            .navigationTitle("Edit profile")
            .navigationBarTitleDisplayMode(.inline)
            .interactiveDismissDisabled(busy)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                        .disabled(busy)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { save() }
                        .disabled(busy || nameProblem != nil || !changed)
                }
            }
        }
    }

    // The web and api accept UTC plus shaped IANA names (`Europe/Berlin`), not the legacy
    // one-word links (`EST`) that Apple's catalog also carries.
    nonisolated private static let timeZones = (TimeZone.knownTimeZoneIdentifiers.filter(isAcceptedZone) + ["UTC"]).sorted()

    nonisolated private static func isAcceptedZone(_ zone: String) -> Bool {
        let parts = zone.split(separator: "/", omittingEmptySubsequences: false)
        guard (2...3).contains(parts.count) else { return false }
        return parts.allSatisfy { part in
            part.first?.isUppercase == true && part.allSatisfy { $0.isLetter || $0.isNumber || $0 == "_" || $0 == "+" || $0 == "-" }
        }
    }

    private var trimmedName: String {
        name.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private var nameProblem: LocalizedStringKey? {
        if trimmedName.unicodeScalars.count < 2 { return "Use at least 2 characters." }
        if trimmedName.unicodeScalars.count > 15 { return "Use at most 15 characters." }
        if trimmedName.contains("\0") { return "The name cannot contain a null character." }
        return nil
    }

    private var changed: Bool {
        trimmedName != user.name || timeZone != user.tz || language != (user.locale ?? ProfileLanguage.current.rawValue)
    }

    private func save() {
        Task {
            busy = true
            failure = await session.updateProfile(name: trimmedName, tz: timeZone, locale: language)
            busy = false
            if failure == nil { dismiss() }
        }
    }
}

/// The address is not confirmed yet: paste the link (or its token) from the letter, or ask again.
private struct ConfirmEmailCard: View {
    @Bindable var session: SessionStore
    let email: String
    @State private var busy = false
    @State private var failure: AuthFailure?
    @State private var sent = false

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Confirm your email").font(.headline)
            Text("We sent a link to \(email). Open it, or paste it here.")
                .font(.callout)
            TextField("Link from the letter", text: $session.confirmationLink)
                .textFieldStyle(.roundedBorder)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            FailureText(failure: failure)
            if sent {
                Text("A new letter is on its way.").font(.callout).foregroundStyle(.tint)
            }
            Button {
                run { await session.confirmEmail(session.confirmationLink) }
            } label: {
                Text("Confirm").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(busy || session.confirmationLink.trimmingCharacters(in: .whitespaces).isEmpty)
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
        user: CurrentUser(id: "1", email: "ada@example.com", name: "Ada", emailVerified: false),
        window: UUID())
}
