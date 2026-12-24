import AppCore
import SwiftUI

/// "Forgot password?" (UL-812): asks for the letter with the reset link. The answer is the same for
/// every address, so the screen never says whether it has an account or that a letter was sent.
struct ForgotPasswordForm: View {
    let session: SessionStore
    @Binding var email: String
    let back: LocalizedStringKey
    let onBack: () -> Void
    /// The address asked for and the minutes its link works; nil before the answer.
    @State private var requested: (email: String, minutes: Int)?
    @State private var busy = false
    @State private var failure: AuthFailure?
    @AccessibilityFocusState private var titleFocused: Bool

    var body: some View {
        VStack(spacing: 12) {
            // One title for both states, so that VoiceOver has where to go when they change.
            Text(requested == nil ? "Forgot your password?" : "Check your email")
                .font(.title2.bold())
                .multilineTextAlignment(.center)
                .accessibilityAddTraits(.isHeader)
                .accessibilityFocused($titleFocused)
            if let requested {
                ResetNote(
                    "We’ve received your request. If \(requested.email) belongs to an account, an email with a password reset link will arrive there soon. The link works once, for \(requested.minutes) min.")
                ResetNote(
                    "No email after a few minutes? Check the spam folder and the address, then request the link again.")
            } else {
                ResetNote("Enter the email of your account and we’ll send a link to choose a new password.")
                TextField("Email", text: $email)
                    .textContentType(.username)
                    .keyboardType(.emailAddress)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .onSubmit(send)
                    .onChange(of: email) { failure = nil }
                    // The answer is about the address that was sent.
                    .disabled(busy)
                if case .invalid? = failure {
                    FieldError("Enter a valid email.")
                } else {
                    FailureText(failure: failure)
                }
                Button(action: send) {
                    Text("Send reset link").frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .disabled(busy || email.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            Button(back, action: onBack)
                .disabled(busy)
        }
        .textFieldStyle(.roundedBorder)
    }

    private func send() {
        let address = email.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !busy, !address.isEmpty else { return }
        busy = true
        failure = nil
        Task {
            let result = await session.requestPasswordReset(email: address)
            busy = false
            switch result {
            case .success(let minutes):
                requested = (address, minutes)
                titleFocused = true
            case .failure(let reason):
                failure = reason
            }
        }
    }
}

/// The screen of a reset link (UL-812): the new password, then its result, or a link that does not
/// work. It opens signed in too, and says what that means: the link does not tell whose account it is.
struct PasswordResetView: View {
    let session: SessionStore
    let reset: PasswordReset
    @SceneStorage("auth.email") private var email = ""
    @AccessibilityFocusState private var titleFocused: Bool

    private var signedIn: Bool { session.state != .signedOut }

    var body: some View {
        ScrollView {
            VStack(spacing: 24) {
                BrandHeader(markSize: 64)
                if reset.step == .request {
                    ForgotPasswordForm(
                        session: session, email: $email, back: signedIn ? "Close" : "Back to sign-in",
                        onBack: session.closePasswordReset)
                } else {
                    VStack(spacing: 12) {
                        // One title for every step, so that VoiceOver has where to go when they change.
                        Text(title)
                            .font(.title2.bold())
                            .multilineTextAlignment(.center)
                            .accessibilityAddTraits(.isHeader)
                            .accessibilityFocused($titleFocused)
                        content
                    }
                }
            }
            .padding()
            .frame(maxWidth: 420)
            .frame(maxWidth: .infinity)
        }
        .scrollDismissesKeyboard(.interactively)
        // Also when it opens: a newer link replaces the whole view.
        .onAppear { titleFocused = true }
        .onChange(of: title) { titleFocused = true }
    }

    private var title: LocalizedStringKey {
        switch reset.step {
        case .form, .request: "Choose a new password"
        case .invalidLink: "This reset link doesn’t work"
        case .done: "Password changed"
        }
    }

    @ViewBuilder private var content: some View {
        switch reset.step {
        case .form:
            NewPasswordForm(reset: reset, signedIn: signedIn, onCancel: session.closePasswordReset)
        case .invalidLink:
            ResetNote("The link is invalid, used or expired. Request a new one.")
            Button(action: reset.requestNewLink) {
                Text("Request a new link").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            Button(signedIn ? "Close" : "Back to sign-in", action: session.closePasswordReset)
        case .request:
            EmptyView()
        case .done(let account):
            if signedIn {
                ResetNote("The account of this link was signed out on all its devices. Sign in to it with the new password.")
                if let account {
                    ResetNote("You’re still signed in here as \(account): that is another account.")
                }
            } else {
                ResetNote(
                    "Your password was reset and you were signed out on all your devices. Sign in with the new password.")
            }
            Button(action: session.closePasswordReset) {
                Text(signedIn ? "Done" : "Sign in").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
        }
    }
}

/// The passwords live in this view only, so they go with it as soon as the step changes.
private struct NewPasswordForm: View {
    let reset: PasswordReset
    let signedIn: Bool
    let onCancel: () -> Void
    @State private var password = ""
    @State private var confirmation = ""

    private var problem: NewPassword.Problem? { NewPassword.problem(password, confirmation: confirmation) }

    var body: some View {
        VStack(spacing: 12) {
            ResetNote("After the reset, you’ll be signed out on all your devices.")
            if signedIn {
                ResetNote(
                    "You’re signed in here. If this link is for the same account, you’ll be signed out here too, and messages not sent yet will be deleted.")
            }
            SecureField("New password", text: $password)
                .textContentType(.newPassword)
                .onChange(of: password) { reset.passwordEdited() }
                .disabled(reset.busy)
            if problem == .tooLong {
                FieldError("Use at most \(NewPassword.maxLength) characters.")
            } else {
                Text("At least \(NewPassword.minLength) characters.")
                    .font(.footnote)
                    .foregroundStyle(problem == .tooShort && !password.isEmpty ? Color.red : Color.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            SecureField("Repeat the new password", text: $confirmation)
                .textContentType(.newPassword)
                .onSubmit(submit)
                .onChange(of: confirmation) { reset.passwordEdited() }
                .disabled(reset.busy)
            if problem == .mismatch, !confirmation.isEmpty {
                FieldError("The passwords do not match.")
            }
            FailureText(failure: reset.failure)
            Button(action: submit) {
                Text("Reset password").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(reset.busy || problem != nil)
            Button(signedIn ? "Cancel" : "Back to sign-in", action: onCancel)
                .disabled(reset.busy)
        }
        .textFieldStyle(.roundedBorder)
    }

    private func submit() {
        Task { await reset.submit(password: password, confirmation: confirmation) }
    }
}

/// A paragraph of explanation on the signed-out screens.
struct ResetNote: View {
    let text: LocalizedStringKey

    init(_ text: LocalizedStringKey) { self.text = text }

    var body: some View {
        Text(text)
            .font(.callout)
            .foregroundStyle(.secondary)
            .frame(maxWidth: .infinity, alignment: .leading)
    }
}

private struct FieldError: View {
    let text: LocalizedStringKey

    init(_ text: LocalizedStringKey) { self.text = text }

    var body: some View {
        Text(text)
            .font(.footnote)
            .foregroundStyle(.red)
            .frame(maxWidth: .infinity, alignment: .leading)
    }
}
