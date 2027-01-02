import AppCore
import SwiftUI
import UniformTypeIdentifiers

/// Turning two-factor authentication on (UL-716): what it is, the key for the authenticator, its first code.
/// The recovery codes come after it (`RecoveryCodesView`).
struct TwoFactorSetupView: View {
    let settings: TwoFactorSettings
    let step: TwoFactorSettings.Step
    @AccessibilityFocusState private var titleFocused: Bool

    private var busy: Bool { settings.state.work != nil }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text("Step \(step.rawValue) of 4").font(.callout).foregroundStyle(.tint)
                    Text(title)
                        .font(.title2.bold())
                        .accessibilityAddTraits(.isHeader)
                        .accessibilityFocused($titleFocused)
                }
                switch step {
                case .intro: intro
                case .connect: if let key = settings.state.key { ConnectSections(key: key, onDone: settings.connected) }
                case .verify: VerifySection(settings: settings)
                }
            }
            .navigationTitle("Two-factor authentication")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(step == .intro ? "Cancel" : "Back", action: settings.back)
                        .disabled(settings.state.work == .confirm)
                }
            }
        }
        // The button that had VoiceOver's focus went with its step.
        .onChange(of: step) { titleFocused = true }
        .reauthenticationSheet(settings.reauthentication)
    }

    private var title: LocalizedStringKey {
        switch step {
        case .intro: "Protect your account"
        case .connect: "Connect the authenticator"
        case .verify: "Check the connection"
        }
    }

    @ViewBuilder private var intro: some View {
        Section {
            Text("After you turn this on, password sign-in will also ask for a temporary code from an app on your device. Your other devices will be signed out.")
        }
        Section {
            Text(verbatim: "Apple Passwords, Google Authenticator, Microsoft Authenticator, 1Password, Bitwarden")
        } header: {
            Text("Use an app for one-time codes")
        } footer: {
            Text("If you already use one of these apps, you do not need to install another one.")
        }
        Section {
            TwoFactorFailureRow(failure: settings.state.failure, wait: { settings.setupRetryIn })
            EverySecond {
                Button {
                    Task { await settings.start() }
                } label: {
                    WorkLabel("I have an app", busy: busy)
                }
                .disabled(busy || settings.setupRetryIn > 0)
            }
        }
    }
}

/// The key: for an authenticator here, to type, or as a QR code for another device.
private struct ConnectSections: View {
    let key: SetupKey
    let onDone: () -> Void
    @Environment(\.openURL) private var openURL
    /// An iPad is seldom where the authenticator is.
    @State private var showsQR = UIDevice.current.userInterfaceIdiom == .pad
    @State private var opened = false

    var body: some View {
        Section {
            Text("Add this account in your authenticator app.")
            if let url = key.authenticatorURL {
                Button("Open in app") {
                    opened = true
                    openURL(url)
                }
            }
            // It cannot be known whether the right app took it.
            if opened {
                Text("If nothing opened, copy the key and add the account manually.").font(.callout)
            }
        }
        Section("Key to enter manually") {
            Text(verbatim: key.grouped)
                .font(.body.monospaced())
                .speechSpellsOutCharacters()
                .fixedSize(horizontal: false, vertical: true)
                .hiddenWhileCaptured()
            CopySecretButton(title: "Copy key", text: { key.secret })
        }
        Section {
            Button(showsQR ? "Hide QR" : "Show QR for another device") { showsQR.toggle() }
            if showsQR {
                Text("In the app, choose Add account and scan this QR code.").font(.callout)
                QRCodeView(key: key)
                    .frame(maxWidth: .infinity)
                    .hiddenWhileCaptured()
            }
        } footer: {
            Text("The QR code and this key are the secret itself. Do not share, upload or open them anywhere else.")
        }
        Section {
            Button(action: onDone) { Text("Continue").frame(maxWidth: .infinity) }
        }
    }
}

private struct QRCodeView: View {
    let key: SetupKey
    /// Here only, and gone with the step.
    @State private var code: QRCode?

    var body: some View {
        Group {
            if let code {
                Image(code.image, scale: 1, label: Text("QR code for an authenticator app"))
                    .interpolation(.none)
                    .resizable()
                    .scaledToFit()
            } else {
                Color.white
            }
        }
        .frame(width: 240, height: 240)
        .task { code = key.qrCode() }
    }
}

private struct VerifySection: View {
    let settings: TwoFactorSettings
    /// Here only, and gone with the step.
    @State private var code = ""

    private var busy: Bool { settings.state.work != nil }

    var body: some View {
        Section {
            Text("The app now shows a new 6-digit code every 30 seconds. Enter the current code to finish.")
            SixDigitField(code: $code)
                .onSubmit(confirm)
            TwoFactorFailureRow(failure: settings.state.failure, wait: { settings.setupRetryIn })
            if settings.state.failure == .unconfirmed {
                Button("Check the status") { Task { await settings.load() } }
                    .disabled(busy || settings.state.loading)
            }
            EverySecond {
                Button(action: confirm) { WorkLabel("Confirm", busy: busy) }
                    .disabled(!canConfirm)
            }
        }
    }

    private var canConfirm: Bool { !busy && settings.setupRetryIn == 0 && code.count == 6 }

    private func confirm() {
        guard canConfirm else { return }
        Task { await settings.confirm(code: code) }
    }
}

/// The only way a secret gets to the pasteboard: for two minutes, and not to the person's other devices.
struct CopySecretButton: View {
    let title: LocalizedStringKey
    let text: () -> String
    @State private var copied = false

    var body: some View {
        Button(title) {
            UIPasteboard.general.setItems(
                [[UTType.utf8PlainText.identifier: text()]],
                options: [.localOnly: true, .expirationDate: Date.now.addingTimeInterval(120)])
            copied = true
            AccessibilityNotification.Announcement(String(localized: "Copied for 2 minutes")).post()
        }
        if copied { Text("Copied for 2 minutes").font(.callout).foregroundStyle(.secondary) }
    }
}
