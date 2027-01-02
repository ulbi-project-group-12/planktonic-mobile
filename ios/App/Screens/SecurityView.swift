import AppCore
import SwiftUI

/// The account's security, as on the web: two-factor authentication (UL-716), its status, and in one sheet
/// the setup, the recovery codes, and the questions before turning it off and before new codes.
struct SecurityView: View {
    let settings: TwoFactorSettings
    @Environment(\.scenePhase) private var scenePhase
    @State private var visit = TwoFactorVisit()

    private var state: TwoFactorSettings.State { settings.state }

    var body: some View {
        List {
            statusSection
            if let missing = state.missing {
                Section {
                    Text(
                        missing == .turnedOn
                            ? "Two-factor authentication is on, but this app has no recovery codes to show you. If you haven’t saved any, create new ones."
                            : "The server’s answer didn’t arrive. New recovery codes may have been created, and the old ones may no longer work. Create new ones again and save them.")
                }
            }
            // Of a sheet that is closed by now.
            if !state.showsSheet, let failure = state.failure {
                Section { ProblemText(text: TwoFactorFailureText.message(failure)) }
            }
            actions
            if let failure = state.loadFailure {
                Section {
                    Text("Couldn’t load security settings.").font(.callout.weight(.semibold))
                    ProblemText(text: TwoFactorFailureText.message(failure))
                    Button("Retry") { Task { await settings.load() } }
                        .disabled(state.loading || state.work != nil)
                }
            }
        }
        .listStyle(.insetGrouped)
        .navigationTitle("Security")
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await settings.load() }
        // Again when the app is back in front, from the authenticator for instance.
        .task(id: scenePhase) {
            guard !Task.isCancelled else { return }
            visit.begin(settings)
            if scenePhase == .active { await settings.load() }
        }
        .onDisappear { visit.end() }
        .onChange(of: state.turnedOff) { _, off in
            if off { announce(String(localized: "Two-factor authentication is disabled.")) }
        }
        .onChange(of: state.failure) { _, failure in
            if let failure { announce(TwoFactorFailureText.message(failure)) }
        }
        .sheet(
            isPresented: Binding(
                get: { state.showsSheet },
                // A swipe; the codes go only by their own buttons.
                set: { shown in
                    guard !shown else { return }
                    settings.closeSetup()
                    settings.dismissQuestion()
                })
        ) {
            SecuritySheet(settings: settings)
                .interactiveDismissDisabled(!state.sheetCanBeSwiped)
                .coveredInAppSwitcher()
        }
    }

    @ViewBuilder private var statusSection: some View {
        Section("Two-factor authentication") {
            if let status = state.status {
                VStack(alignment: .leading, spacing: 4) {
                    Text(status.enabled ? "Enabled" : "Disabled").font(.headline)
                    Text(
                        status.enabled
                            ? "Password sign-in also asks for an authenticator or recovery code."
                            : "After you enable it, password sign-in will also ask for a code from an authenticator app."
                    )
                    .foregroundStyle(.secondary)
                    if status.enabled, let left = status.codesLeft {
                        Text("Recovery codes left: \(left)")
                    }
                }
                .font(.callout)
                .accessibilityElement(children: .combine)
            } else if state.loadFailure == nil {
                ProgressView()
                    .frame(maxWidth: .infinity)
                    .accessibilityLabel("Loading security settings")
            }
        }
    }

    @ViewBuilder private var actions: some View {
        if let status = state.status {
            Section {
                if status.enabled {
                    Button("New recovery codes") { settings.ask(.newCodes) }
                    Button("Disable two-factor authentication", role: .destructive) { settings.ask(.turnOff) }
                } else {
                    Button("Enable two-factor authentication") { settings.openSetup() }
                }
            }
            .disabled(state.work != nil)
        }
    }

    private func announce(_ text: String) {
        AccessibilityNotification.Announcement(text).post()
    }
}

/// What the one sheet shows now. Empty only while it slides away.
private struct SecuritySheet: View {
    let settings: TwoFactorSettings

    var body: some View {
        if let codes = settings.state.codes {
            // Of these codes only: a tick never counts for other ones.
            RecoveryCodesView(codes: codes, onClose: settings.closeCodes)
                .id(ObjectIdentifier(codes))
        } else if let step = settings.state.step {
            TwoFactorSetupView(settings: settings, step: step)
        } else if let question = settings.state.question {
            TwoFactorQuestionView(settings: settings, question: question)
                .id(question)
        } else {
            Color(.systemBackground).ignoresSafeArea()
        }
    }
}

/// Password and code, before turning it off and before new codes. Both live here only, and go with the sheet.
private struct TwoFactorQuestionView: View {
    let settings: TwoFactorSettings
    let question: TwoFactorSettings.Question
    @State private var password = ""
    @State private var typed = ""

    private var busy: Bool { settings.state.work != nil }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text(
                        question == .turnOff
                            ? "Confirm with your password and a current authentication code. Password sign-in will no longer ask for the second factor."
                            : "Confirm with your password and a current authentication code. All old recovery codes will stop working.")
                }
                Section {
                    SecureField("Password", text: $password)
                        .textContentType(.password)
                    TextField(text: $typed, prompt: Text(verbatim: "123456")) { Text("Code") }
                        .textContentType(.oneTimeCode)
                        .keyboardType(.asciiCapable)
                        .textInputAutocapitalization(.characters)
                        .autocorrectionDisabled()
                        .onSubmit(send)
                    TwoFactorFailureRow(failure: settings.state.failure, wait: { settings.manageRetryIn })
                } footer: {
                    Text("Use the authenticator code or one recovery code")
                }
                Section {
                    EverySecond {
                        Button(role: question == .turnOff ? .destructive : nil, action: send) {
                            WorkLabel(question == .turnOff ? "Disable" : "Generate", busy: busy)
                        }
                        .disabled(!canSend)
                    }
                }
            }
            .navigationTitle(question == .turnOff ? "Disable two-factor authentication?" : "Generate new recovery codes?")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel", action: settings.dismissQuestion).disabled(busy)
                }
            }
        }
    }

    private var canSend: Bool {
        !busy && settings.manageRetryIn == 0 && !password.isEmpty && TwoFactorCode.normalized(typed) != nil
    }

    private func send() {
        guard canSend, let code = TwoFactorCode.normalized(typed) else { return }
        Task { await settings.answer(question, password: password, code: code) }
    }
}

/// What went wrong, or how long the server's limit still lasts. No row of the form without either.
struct TwoFactorFailureRow: View {
    let failure: TwoFactorSettings.Failure?
    let wait: () -> Int

    var body: some View {
        if failure != nil || wait() > 0 {
            WaitText(wait: wait, problem: failure == .rateLimited ? nil : failure.map(TwoFactorFailureText.message))
        }
    }
}

enum TwoFactorFailureText {
    static func message(_ failure: TwoFactorSettings.Failure) -> String {
        switch failure {
        case .wrongCode: String(localized: "The authentication code is wrong or was already used.")
        case .wrongPassword: String(localized: "Wrong password.")
        case .passwordRequired:
            String(localized: "Set a password before enabling two-factor authentication: “Forgot password?” on the sign-in screen emails you a link.")
        case .setupExpired:
            String(localized: "This two-factor setup has expired. Start it again and add the new key to the app.")
        case .locked:
            String(localized: "Two-factor authentication is required for administrators and can’t be turned off.")
        case .notConfirmed: String(localized: "The server still asks to confirm it’s you. Try again.")
        case .rateLimited: String(localized: "Too many attempts. Try again a little later.")
        case .offline: String(localized: "No connection. Check the network and try again.")
        case .unconfirmed:
            String(localized: "The server’s answer didn’t arrive, so it’s not clear whether this worked. Check your connection and try again.")
        case .general: String(localized: "The server cannot do this right now. Try again later.")
        }
    }
}
