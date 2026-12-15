import AppCore
import SwiftUI
import UIKit

/// Theme, language and what this build is.
struct SettingsView: View {
    let configuration: AppConfiguration
    @AppStorage(Appearance.storageKey) private var appearance: Appearance = .system
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    /// Signed-in users change the language in their profile; signed-out users (the sign-in
    /// screen's sheet) cannot reach it, so they keep iOS's per-app language setting.
    var signedIn = true

    var body: some View {
        NavigationStack {
            Form {
                Section("Appearance") {
                    Picker("Theme", selection: $appearance) {
                        ForEach(Appearance.allCases) { option in
                            Text(option.title).tag(option)
                        }
                    }
                    .pickerStyle(.inline)
                    .labelsHidden()
                }
                Section {
                    if signedIn {
                        Text("The app language follows your profile. Change it on the Profile screen.")
                    } else {
                        Button("Change language") {
                            if let url = URL(string: UIApplication.openSettingsURLString) {
                                openURL(url)
                            }
                        }
                    }
                } header: {
                    Text("Language")
                } footer: {
                    if !signedIn {
                        Text("The app follows the language of your device. You can pick another one for this app in Settings.")
                    }
                }
                Section("About") {
                    LabeledContent("Version", value: Self.versionText)
                    if configuration.environment != .prod {
                        LabeledContent("Environment") { Text(configuration.environment.title) }
                        LabeledContent("Server", value: configuration.apiBaseURL.absoluteString)
                    }
                }
            }
            .navigationTitle("Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
        }
    }

    private static var versionText: String {
        let info = Bundle.main.infoDictionary ?? [:]
        let version = info["CFBundleShortVersionString"] as? String ?? ""
        let build = info["CFBundleVersion"] as? String ?? ""
        return build.isEmpty ? version : "\(version) (\(build))"
    }
}

extension Appearance {
    var title: LocalizedStringKey {
        switch self {
        case .system: "System"
        case .light: "Light"
        case .dark: "Dark"
        }
    }
}

#Preview {
    SettingsView(
        configuration: AppConfiguration(
            environment: .staging,
            apiBaseURL: URL(string: "https://staging.example.com")!,
            appVersion: AppVersion(major: 0, minor: 1, patch: 0)))
}
