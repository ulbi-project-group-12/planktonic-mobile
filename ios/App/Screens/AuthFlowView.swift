import AuthenticationServices
import AppCore
import SwiftUI

/// Signed out (UL-499): the sign-in form, registration, or sign-in by a letter (UL-501). One
/// request at a time; the last failure is explained under the form. An account with two-factor
/// authentication continues to the code step (UL-500), which hands back to the password when its
/// ticket is spent. A sign-in link that opens the app signs in from whichever screen is shown.
struct AuthFlowView: View {
    let configuration: AppConfiguration
    let session: SessionStore
    /// Kept per scene: the user leaves for the mail app and iOS may end the process meanwhile.
    @SceneStorage("auth.screen") private var screen: AuthScreen = .signIn
    @SceneStorage("auth.email") private var email = ""
    /// The address of the last sign-in letter; empty before one is sent.
    @SceneStorage("auth.emailLinkSentTo") private var emailLinkSentTo = ""
    @State private var showsSettings = false
    /// Shown on the sign-in form: a spent 2FA ticket, or a link that did not sign in.
    @State private var signInFailure: AuthFailure?
    @State private var openingLink = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 24) {
                    BrandHeader(markSize: 64)
                    if let twoFactorTicket = session.twoFactorTicket, let recovery = session.twoFactorRecovery {
                        TwoFactorForm(
                            session: session, ticket: twoFactorTicket, accessRecovery: recovery,
                            onRestart: { expired in
                                guard session.leaveTwoFactor(ticket: twoFactorTicket) else { return }
                                signInFailure = expired ? .twoFactorExpired : nil
                                screen = .signIn
                            },
                            // The recovery has left the code step already.
                            onRecoveryExpired: {
                                signInFailure = .twoFactorExpired
                                screen = .signIn
                            })
                    } else {
                        switch screen {
                        case .register:
                            RegisterForm(session: session) { screen = .signIn }
                        case .emailLink:
                            EmailLinkForm(
                                session: session, email: $email, sentTo: $emailLinkSentTo,
                                onTwoFactor: { session.waitForTwoFactor(ticket: $0) },
                                onBack: { screen = .signIn })
                        case .forgotPassword:
                            ForgotPasswordForm(session: session, email: $email, back: "Back to sign-in") {
                                screen = .signIn
                            }
                        case .signIn:
                            SignInForm(
                                session: session, email: $email, failure: $signInFailure,
                                onTwoFactor: { session.waitForTwoFactor(ticket: $0) },
                                onForgotPassword: {
                                    signInFailure = nil
                                    screen = .forgotPassword
                                },
                                onEmailLink: {
                                    signInFailure = nil
                                    screen = .emailLink
                                },
                                onRegister: {
                                    signInFailure = nil
                                    screen = .register
                                })
                        }
                    }
                    if configuration.environment != .prod {
                        EnvironmentBadge(environment: configuration.environment)
                    }
                }
                // Over the forms, not instead of them: what was typed and a lockout survive a link
                // that does not sign in.
                .disabled(openingLink)
                .overlay {
                    if openingLink {
                        ProgressView("Signing in…")
                            .padding()
                            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 12))
                    }
                }
                .padding()
                .frame(maxWidth: 420)
                .frame(maxWidth: .infinity)
            }
            // Not `.task(id:)`: taking the token changes the id, which would cancel the sign-in.
            .onChange(of: session.incomingLinkToken, initial: true) {
                guard let token = session.takeIncomingLinkToken() else { return }
                openingLink = true
                Task {
                    let result = await session.signInWithEmailLink(token: token)
                    openingLink = false
                    switch result {
                    case nil:
                        break
                    case .twoFactorRequired(let ticket)?:
                        session.waitForTwoFactor(ticket: ticket)
                    case let failure?:
                        // A spent link tapped again during the code step must not drop a ticket
                        // that still works.
                        guard session.twoFactorTicket == nil else { return }
                        screen = .signIn
                        signInFailure = failure
                    }
                }
            }
            // Signed in: the next sign-out starts from the sign-in form, not a stale letter.
            .onDisappear {
                screen = .signIn
                emailLinkSentTo = ""
            }
            .scrollDismissesKeyboard(.interactively)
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
                SettingsView(configuration: configuration, signedIn: false)
            }
        }
    }
}

enum AuthScreen: String {
    case signIn, register, emailLink, forgotPassword
}

private struct SignInForm: View {
    let session: SessionStore
    @Binding var email: String
    @Binding var failure: AuthFailure?
    let onTwoFactor: (String) -> Void
    let onForgotPassword: () -> Void
    let onEmailLink: () -> Void
    let onRegister: () -> Void
    @State private var password = ""
    @State private var busy = false
    @Environment(\.webAuthenticationSession) private var webAuthenticationSession

    var body: some View {
        VStack(spacing: 12) {
            Text("Sign in").font(.title2.bold())
            TextField("Email", text: $email)
                .textContentType(.username)
                .keyboardType(.emailAddress)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            SecureField("Password", text: $password)
                .textContentType(.password)
            FailureText(failure: failure)
            Button {
                Task {
                    busy = true
                    let result = await session.signIn(email: email, password: password)
                    busy = false
                    if case .twoFactorRequired(let ticket) = result {
                        failure = nil
                        onTwoFactor(ticket)
                    } else {
                        failure = result
                    }
                }
            } label: {
                Text("Sign in").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(busy || email.trimmingCharacters(in: .whitespaces).isEmpty || password.isEmpty)
            Button("Forgot password?", action: onForgotPassword)
                .disabled(busy)
            Button(action: signInWithGitHub) {
                Label("Continue with GitHub", systemImage: "chevron.left.forwardslash.chevron.right")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.bordered)
            .disabled(busy)
            Button("Sign in with a link from email", action: onEmailLink)
                .disabled(busy)
            Button("No account yet? Register", action: onRegister)
                .disabled(busy)
        }
        .textFieldStyle(.roundedBorder)
    }

    /// GitHub in the system's authentication sheet (UL-502): the api starts the PKCE flow, the
    /// sheet waits for GitHub's redirect, the api spends the code.
    private func signInWithGitHub() {
        guard !busy else { return }
        busy = true
        failure = nil
        Task {
            defer { busy = false }
            let authorization: GitHubAuthorization
            switch await session.startGitHubSignIn() {
            case .failure(let reason):
                failure = reason
                return
            case .success(let started):
                authorization = started
            }
            let outcome = await GitHubBrowser.authenticate(authorization, session: webAuthenticationSession)
            let redirect: URL
            switch outcome {
            case .redirect(let url):
                redirect = url
            case .cancelled:
                // The sheet was closed: say so, the way the web does.
                failure = .githubDeclined
                return
            case .unavailable:
                // The sheet could not start or wait for this redirect: a setup problem, not GitHub's.
                failure = .githubUnavailable
                return
            }
            let result = await session.completeGitHubSignIn(authorization, callback: redirect)
            if case .twoFactorRequired(let ticket) = result {
                onTwoFactor(ticket)
            } else {
                failure = result
            }
        }
    }
}

/// Sign-in by a letter (UL-501): the api mails a link and a 6-digit code. The link opens the app
/// (a Universal Link, handled by `AuthFlowView`); the code is typed here, against the address the
/// letter went to.
private struct EmailLinkForm: View {
    let session: SessionStore
    @Binding var email: String
    /// The address of the last letter; empty before one is sent. Kept across process death.
    @Binding var sentTo: String
    let onTwoFactor: (String) -> Void
    let onBack: () -> Void
    @State private var code = ""
    @State private var busy = false
    @State private var failure: AuthFailure?

    var body: some View {
        VStack(spacing: 12) {
            Text("Sign in by email").font(.title2.bold())
            if sentTo.isEmpty {
                Text("We will send a link and a code to sign in without a password.")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                TextField("Email", text: $email)
                    .textContentType(.username)
                    .keyboardType(.emailAddress)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .onSubmit(send)
                FailureText(failure: failure)
                Button(action: send) {
                    Text("Send the letter").frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .disabled(busy || email.trimmingCharacters(in: .whitespaces).isEmpty)
            } else {
                Text("We sent a letter to \(sentTo). Open its link on this device, or enter the code from it.")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                TextField(text: $code, prompt: Text(verbatim: "123456")) {
                    Text("Code from the letter")
                }
                .textContentType(.oneTimeCode)
                .keyboardType(.numberPad)
                .onChange(of: code) { failure = nil }
                FailureText(failure: failure)
                Button(action: signIn) {
                    Text("Sign in").frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .disabled(busy || EmailLink.code(code) == nil)
                Button("Send the letter again", action: send)
                    .disabled(busy)
                Button("Use another email") {
                    sentTo = ""
                    code = ""
                    failure = nil
                }
                .disabled(busy)
            }
            Button("Back to sign-in") {
                sentTo = ""
                onBack()
            }
            .disabled(busy)
        }
        .textFieldStyle(.roundedBorder)
    }

    private func send() {
        let address = sentTo.isEmpty ? email.trimmingCharacters(in: .whitespacesAndNewlines) : sentTo
        guard !busy, !address.isEmpty else { return }
        busy = true
        Task {
            failure = await session.requestEmailLink(email: address)
            busy = false
            if failure == nil {
                sentTo = address
                code = ""
            }
        }
    }

    private func signIn() {
        guard !busy, EmailLink.code(code) != nil else { return }
        busy = true
        Task {
            let result = await session.signInWithEmailCode(email: sentTo, code: code)
            busy = false
            if case .twoFactorRequired(let ticket) = result {
                sentTo = ""
                onTwoFactor(ticket)
            } else {
                failure = result
            }
        }
    }
}

/// The second factor (UL-500): one field for the 6-digit authenticator code or a recovery code,
/// with the keyboard to match. Too many attempts lock the form for the server's Retry-After
/// (at most a minute, as on the web); a spent ticket sends the user back to the password. Without
/// either code, `TwoFactorRecoveryView` takes the place of the field (UL-722).
private struct TwoFactorForm: View {
    let session: SessionStore
    let ticket: String
    let accessRecovery: TwoFactorRecovery
    /// Back to the password; `true` when the ticket was spent or expired.
    let onRestart: (Bool) -> Void
    let onRecoveryExpired: () -> Void
    @State private var code = ""
    @State private var recovery = false
    @State private var busy = false
    @State private var failure: AuthFailure?
    @State private var retryAt: Date?
    @FocusState private var focused: Bool

    var body: some View {
        VStack {
            if accessRecovery.isOpen {
                TwoFactorRecoveryView(recovery: accessRecovery, onExpired: onRecoveryExpired)
            } else {
                codeEntry
            }
        }
        // Outside the code entry: its lockout runs on while the recovery is open.
        .task(id: retryAt) {
            guard let retryAt else { return }
            try? await Task.sleep(for: .seconds(max(0, retryAt.timeIntervalSinceNow)))
            if !Task.isCancelled {
                self.retryAt = nil
                failure = nil
            }
        }
    }

    private var codeEntry: some View {
        VStack(spacing: 12) {
            Text("Two-factor authentication").font(.title2.bold())
            Text(recovery ? "Enter one of your recovery codes." : "Enter the 6-digit code from your authenticator app.")
                .font(.callout)
                .foregroundStyle(.secondary)
                .frame(maxWidth: .infinity, alignment: .leading)
            TextField(text: $code, prompt: Text(verbatim: recovery ? "XXXX-XXXX" : "123456")) {
                Text("Code")
            }
            .textContentType(.oneTimeCode)
            .keyboardType(recovery ? .asciiCapable : .numberPad)
            .textInputAutocapitalization(recovery ? .characters : .never)
            .autocorrectionDisabled()
            .focused($focused)
            .onSubmit(submit)
            .onChange(of: code) { if retryAt == nil { failure = nil } }
            if let retryAt {
                TimelineView(.periodic(from: .now, by: 1)) { context in
                    let seconds = max(1, Int(retryAt.timeIntervalSince(context.date).rounded(.up)))
                    Text("Too many attempts. Try again in \(seconds) s.")
                        .font(.callout)
                        .foregroundStyle(.orange)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
            } else {
                FailureText(failure: failure)
            }
            Button(action: submit) {
                Text("Confirm").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(busy || retryAt != nil || TwoFactorCode.normalized(code) == nil)
            Button(recovery ? "Use the authenticator code" : "Use a recovery code") {
                recovery.toggle()
                code = ""
                failure = nil
                // The keyboard type changes only when the field takes focus again.
                focused = false
                Task {
                    // Let the field resign first, or the old keyboard stays up.
                    try? await Task.sleep(for: .milliseconds(50))
                    focused = true
                }
            }
            .disabled(busy)
            Button("No access to the app or recovery codes?") { accessRecovery.open() }
                .disabled(busy)
            Button("Back to sign-in") { onRestart(false) }
                .disabled(busy)
        }
        .textFieldStyle(.roundedBorder)
        .onAppear { focused = true }
    }

    private func submit() {
        guard !busy, retryAt == nil, TwoFactorCode.normalized(code) != nil else { return }
        // Set before the Task: a second tap must not spend the single-use ticket twice.
        busy = true
        Task {
            let result = await session.completeTwoFactor(ticket: ticket, code: code)
            busy = false
            switch result {
            case .twoFactorExpired:
                onRestart(true)
            case .rateLimited(let seconds):
                failure = nil
                retryAt = Date.now.addingTimeInterval(TimeInterval(min(60, seconds ?? 60)))
            default:
                failure = result
            }
        }
    }
}

private struct RegisterForm: View {
    let session: SessionStore
    let onSignIn: () -> Void
    @State private var name = ""
    @State private var email = ""
    @State private var password = ""
    @State private var confirmPassword = ""
    @State private var busy = false
    @State private var failure: AuthFailure?

    private var tooShort: Bool { !password.isEmpty && password.unicodeScalars.count < NewPassword.minLength }
    private var mismatch: Bool { !confirmPassword.isEmpty && confirmPassword != password }

    var body: some View {
        VStack(spacing: 12) {
            Text("Create an account").font(.title2.bold())
            TextField("Name", text: $name)
                .textContentType(.name)
            TextField("Email", text: $email)
                .textContentType(.username)
                .keyboardType(.emailAddress)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            SecureField("Password", text: $password)
                .textContentType(.newPassword)
            Text("At least \(NewPassword.minLength) characters.")
                .font(.footnote)
                .foregroundStyle(tooShort ? Color.red : Color.secondary)
                .frame(maxWidth: .infinity, alignment: .leading)
            SecureField("Repeat the password", text: $confirmPassword)
                .textContentType(.newPassword)
            if mismatch {
                Text("The passwords do not match.")
                    .font(.footnote)
                    .foregroundStyle(.red)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            FailureText(failure: failure)
            Button {
                Task {
                    busy = true
                    failure = await session.register(
                        name: name, email: email, password: password, confirmPassword: confirmPassword,
                        language: Self.letterLanguage)
                    busy = false
                }
            } label: {
                Text("Register").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(
                busy || name.trimmingCharacters(in: .whitespaces).isEmpty
                    || email.trimmingCharacters(in: .whitespaces).isEmpty || password.isEmpty || tooShort
                    || confirmPassword != password)
            Button("Already registered? Sign in", action: onSignIn)
                .disabled(busy)
        }
        .textFieldStyle(.roundedBorder)
    }

    /// The confirmation letter's language: the app's own (ru or en).
    private static var letterLanguage: String {
        Bundle.main.preferredLocalizations.first == "ru" ? "ru" : "en"
    }
}

/// The last failure in the user's language; nothing before the first attempt.
struct FailureText: View {
    let failure: AuthFailure?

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
        case .invalidCredentials:
            return "Wrong email or password."
        case .twoFactorRequired:
            return "Enter the code from your authenticator app."
        case .twoFactorInvalid:
            return "Wrong code. Check it and try again."
        case .twoFactorExpired:
            return "This sign-in attempt has expired. Sign in again."
        case .recoveryUnavailable:
            return "Account recovery is not available for this account. Contact support."
        case .recoveryMailUnavailable:
            return "Recovery by email isn’t available on this server right now. If a letter arrives, it is valid."
        case .recoveryUnconfirmed:
            return "Couldn’t get the server’s answer. The letter may already be on its way: check your email before you try again."
        case .recoveryFailed:
            return "Couldn’t request recovery. Try again a little later."
        case .emailLinkInvalid:
            return "This link or code is invalid or has expired. Request a new letter."
        case .rateLimited(let seconds):
            // Letter requests can be limited for up to a day: long waits read in minutes or hours.
            guard let seconds else { return "Too many attempts. Try again later." }
            if seconds < 120 { return "Too many attempts. Try again in \(seconds) s." }
            if seconds < 2 * 3600 { return "Too many attempts. Try again in \((seconds + 59) / 60) min." }
            return "Too many attempts. Try again in \((seconds + 3599) / 3600) h."
        case .emailTaken:
            return "This email is already registered."
        case .invalid(let code):
            return Self.invalidFieldMessage(code)
        case .linkUsed:
            return "This link has already been used: your email is confirmed."
        case .linkExpired:
            return "This link is invalid or has expired. Send a new letter."
        case .passwordResetUnavailable:
            return "Password reset isn’t available right now. Try another way to sign in or contact support."
        case .offline:
            return "No connection. Check the network and try again."
        case .unavailable:
            return "The server cannot do this right now. Try again later."
        case .githubStateInvalid:
            return "The sign-in was interrupted or has expired. Start it again."
        case .githubRefused(let code):
            return Self.githubRefusalMessage(code)
        case .githubUpstream:
            return "GitHub didn’t answer or refused the sign-in. Try again in a moment."
        case .githubUnavailable:
            return "Signing in with GitHub isn’t available on this server right now."
        case .githubDeclined:
            return "GitHub sign-in was cancelled."
        case .accountDeactivated:
            return "This account is blocked. Contact support."
        }
    }

    /// The web's wording for the same codes (apps/web/messages/*/auth.json, github.landing.errors).
    private static func githubRefusalMessage(_ code: String) -> LocalizedStringKey {
        switch code {
        case "auth.github_no_verified_email":
            return "Your GitHub account’s primary email isn’t verified. Verify it in the GitHub settings, then try again."
        case "auth.github_no_deliverable_email":
            return "GitHub didn’t provide a verified email address that can receive mail. Make one of your verified addresses visible or add one in the GitHub settings, then try again."
        case "auth.github_email_unverified":
            return "An account with this email already exists, but the address isn’t confirmed. Sign in with an email link — that confirms it — and use GitHub afterwards."
        case "auth.github_unlinked":
            return "This GitHub account was unlinked. Link it again explicitly in the settings if you want to use it."
        case "auth.github_account_taken":
            return "This GitHub account is already linked to another user."
        case "auth.github_email_ambiguous":
            return "The email addresses of this GitHub account belong to more than one account here, so we can’t tell which one to sign in to. Sign in another way and link GitHub in the settings."
        default:
            return "GitHub didn’t answer or refused the sign-in. Try again in a moment."
        }
    }

    private static func invalidFieldMessage(_ code: String?) -> LocalizedStringKey {
        switch code ?? "" {
        case "auth.password_too_short": return "The password is too short."
        case "auth.password_compromised": return "This password appeared in a data breach. Choose another one."
        case "auth.passwords_mismatch": return "The passwords do not match."
        case "auth.email_verification_invalid": return "This link is invalid or has expired. Send a new letter."
        case "validation.too_small": return "Use at least 2 characters."
        case "validation.too_big": return "Use at most 15 characters."
        case "validation.null_character": return "The name cannot contain a null character."
        case "user.time_zone_invalid": return "Choose a valid IANA time zone."
        default: return "Check the fields and try again."
        }
    }
}
