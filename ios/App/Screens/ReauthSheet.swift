import AppCore
import SwiftUI

extension View {
    /// "Confirm it's you" (UL-589) over the screen whose request was refused. Any screen with a
    /// `Reauthentication` of its own puts this on it.
    func reauthenticationSheet(_ reauthentication: Reauthentication) -> some View {
        sheet(
            isPresented: Binding(
                get: { reauthentication.state != nil },
                set: { if !$0 { reauthentication.cancel() } })
        ) {
            ReauthSheet(reauthentication: reauthentication)
        }
    }
}

/// The password, or a code from a letter for an account without one. What is typed lives here only, and
/// goes with the sheet.
private struct ReauthSheet: View {
    let reauthentication: Reauthentication
    @State private var password = ""
    @State private var code = ""

    var body: some View {
        NavigationStack {
            Form {
                // Nil while the sheet slides away.
                if let state = reauthentication.state {
                    switch state.method {
                    case .password?: passwordSection
                    case .emailCode?: letterSection(state)
                    case nil: unknownMethod(state)
                    }
                }
            }
            .navigationTitle("Confirm it’s you")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { reauthentication.cancel() }
                }
            }
        }
        .coveredInAppSwitcher()
        .onChange(of: reauthentication.state?.failure) { _, failure in
            if let failure { AccessibilityNotification.Announcement(Self.message(failure)).post() }
        }
    }

    private var passwordSection: some View {
        Section {
            SecureField("Password", text: $password)
                .textContentType(.password)
                .onSubmit(confirm)
            failure
            confirmButton
        } footer: {
            Text("Enter your password to continue. You won’t be asked again for 10 minutes.")
        }
    }

    @ViewBuilder private func letterSection(_ state: Reauthentication.State) -> some View {
        Section {
            switch state.letter {
            case nil: Text("Your account has no password, so we’ll email you a 6-digit code to confirm it’s you.")
            case .sent?: Text("We emailed you a 6-digit code. It works once, for 10 minutes.")
            case .maybeSent?:
                Text("A letter with a 6-digit code may be on its way. If it has arrived, enter the newest code.")
            }
            if state.letter != nil {
                SixDigitField(code: $code)
                    .onSubmit(confirm)
            }
            failure
            if state.letter != nil { confirmButton }
            EverySecond {
                let wait = reauthentication.resendIn
                let minutes = (wait + 59) / 60
                Button {
                    Task { await reauthentication.sendCode() }
                } label: {
                    if wait > 60 {
                        Text("Send a new code (in \(minutes) min)")
                    } else if wait > 0 {
                        Text("Send a new code (in \(wait) s)")
                    } else {
                        Text(state.letter == nil ? "Email me a code" : "Send a new code")
                    }
                }
                .disabled(reauthentication.state?.busy != false || wait > 0)
            }
        } footer: {
            if state.letter != nil { Text("Didn’t get it? Check spam, or send a new code in a minute.") }
        }
    }

    @ViewBuilder private func unknownMethod(_ state: Reauthentication.State) -> some View {
        Section {
            if state.loading {
                ProgressView()
                    .frame(maxWidth: .infinity)
                    .accessibilityLabel("Waiting for the server")
            } else {
                failure
                Button("Retry") { Task { await reauthentication.reload() } }
            }
        }
    }

    @ViewBuilder private var failure: some View {
        let failure = reauthentication.state?.failure
        if failure != nil || reauthentication.retryIn > 0 {
            WaitText(
                wait: { reauthentication.retryIn },
                problem: failure == .tooManyAttempts ? nil : failure.map(Self.message))
        }
    }

    private var confirmButton: some View {
        EverySecond {
            Button(action: confirm) { WorkLabel("Confirm", busy: reauthentication.state?.busy == true) }
                .disabled(!canConfirm)
        }
    }

    private var canConfirm: Bool {
        guard let state = reauthentication.state, !state.busy, reauthentication.retryIn == 0 else { return false }
        return state.method == .password ? !password.isEmpty : state.letter != nil && code.count == 6
    }

    private func confirm() {
        guard canConfirm else { return }
        let byPassword = reauthentication.state?.method == .password
        Task {
            if byPassword {
                await reauthentication.confirm(password: password)
            } else {
                await reauthentication.confirm(code: code)
            }
        }
    }

    private static func message(_ failure: Reauthentication.Failure) -> String {
        switch failure {
        case .wrong: String(localized: "Incorrect password or code.")
        case .otherMethod: String(localized: "Your account confirms it’s you another way: it is shown here now.")
        case .tooManyAttempts: String(localized: "Too many attempts. Try again a little later.")
        case .tooManyLetters: String(localized: "A new code can’t be sent yet. The wait is on the button.")
        case .mailUnavailable:
            String(localized: "Confirmation codes by email are unavailable right now. Try again later.")
        case .offline: String(localized: "No connection. Check the network and try again.")
        case .general: String(localized: "The server cannot do this right now. Try again later.")
        }
    }
}

/// Six digits of an authenticator or a letter.
struct SixDigitField: View {
    @Binding var code: String

    var body: some View {
        TextField(text: $code, prompt: Text(verbatim: "123456")) { Text("Code") }
            .textContentType(.oneTimeCode)
            .keyboardType(.numberPad)
            .onChange(of: code) { _, typed in
                let digits = String(typed.filter { $0.isASCII && $0.isNumber }.prefix(6))
                if digits != typed { code = digits }
            }
    }
}

/// Draws its content again every second: for a wait that runs down.
struct EverySecond<Content: View>: View {
    @ViewBuilder let content: () -> Content

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { _ in content() }
    }
}

/// The time left of the server's limit, every second; once it is over, [problem], or that the way is free.
struct WaitText: View {
    let wait: () -> Int
    let problem: String?

    var body: some View {
        EverySecond {
            let left = wait()
            if left > 0 {
                FailureText(failure: .rateLimited(retryAfterSeconds: left))
            } else if let problem {
                ProblemText(text: problem)
            } else {
                Text("You can try again now.").font(.callout).foregroundStyle(.secondary)
            }
        }
    }
}

/// What went wrong, in the user's language.
struct ProblemText: View {
    let text: String

    var body: some View {
        Text(verbatim: text)
            .font(.callout)
            .foregroundStyle(.red)
            .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// A button's words, which keep their size while its request is out.
struct WorkLabel: View {
    let title: LocalizedStringKey
    let busy: Bool

    init(_ title: LocalizedStringKey, busy: Bool) {
        (self.title, self.busy) = (title, busy)
    }

    var body: some View {
        Text(title)
            .opacity(busy ? 0 : 1)
            .overlay { if busy { ProgressView().controlSize(.small).accessibilityHidden(true) } }
            .frame(maxWidth: .infinity)
            .accessibilityValue(busy ? Text("Waiting for the server") : Text(verbatim: ""))
    }
}

extension View {
    /// Nothing of this view is in the picture that the app switcher keeps: it is covered as soon as the app
    /// is not in front.
    func coveredInAppSwitcher() -> some View { modifier(AppSwitcherCover()) }

    /// Gives way to a note while the screen is recorded, mirrored or shared. A screenshot cannot be stopped.
    func hiddenWhileCaptured() -> some View { modifier(CaptureCover()) }
}

private struct AppSwitcherCover: ViewModifier {
    @Environment(\.scenePhase) private var scenePhase

    func body(content: Content) -> some View {
        content.overlay {
            if scenePhase != .active {
                ZStack {
                    Color(.systemBackground)
                    Image(systemName: "lock.fill").font(.largeTitle).foregroundStyle(.secondary)
                }
                .ignoresSafeArea()
                .accessibilityHidden(true)
                // At once: the picture is taken right after.
                .transaction { $0.animation = nil }
            }
        }
    }
}

private struct CaptureCover: ViewModifier {
    @Environment(\.isSceneCaptured) private var isCaptured

    func body(content: Content) -> some View {
        if isCaptured {
            Label("Hidden while the screen is being recorded or shared.", systemImage: "eye.slash")
                .foregroundStyle(.secondary)
        } else {
            content
        }
    }
}
