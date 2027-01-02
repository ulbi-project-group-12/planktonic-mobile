import AppCore
import SwiftUI

/// The recovery codes, once (UL-716): the server keeps only their hashes. The sheet closes after "I saved the
/// codes" is on, or after a warning; a swipe never closes it.
struct RecoveryCodesView: View {
    let codes: RecoveryCodes
    let onClose: () -> Void
    @State private var saved = false
    @State private var closing = false
    @AccessibilityFocusState private var titleFocused: Bool

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if codes.turnedOn {
                        Text("Step \(4) of 4").font(.callout).foregroundStyle(.tint)
                    }
                    Text("Save recovery codes")
                        .font(.title2.bold())
                        .accessibilityAddTraits(.isHeader)
                        .accessibilityFocused($titleFocused)
                    if codes.turnedOn {
                        Text("Two-factor authentication is on. Your other devices were signed out.")
                    }
                    Text("If the device with the app is unavailable, one of these codes will let you sign in. Each code works once. They are shown only now.")
                }
                Section {
                    VStack(alignment: .leading, spacing: 12) {
                        ForEach(Array(codes.codes.enumerated()), id: \.offset) { index, code in
                            // One stop of VoiceOver each, character by character.
                            Text(verbatim: code)
                                .font(.body.monospaced())
                                .accessibilityLabel("Code \(index + 1): \(RecoveryCodes.spelled(code))")
                        }
                    }
                    .accessibilityElement(children: .contain)
                    .hiddenWhileCaptured()
                }
                Section {
                    CopySecretButton(title: "Copy codes", text: { codes.text })
                    // The name of what is shared, and not the codes, is its preview.
                    ShareLink(item: codes.text, preview: SharePreview(Text("Recovery codes"))) { Text("Share") }
                }
                Section {
                    Toggle("I saved the codes", isOn: $saved)
                    Button(action: onClose) { Text("Done").frame(maxWidth: .infinity) }
                        .disabled(!saved)
                }
            }
            .navigationTitle("Two-factor authentication")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { if saved { onClose() } else { closing = true } }
                }
            }
            .confirmationDialog("Save the codes first", isPresented: $closing, titleVisibility: .visible) {
                Button("Close without saving", role: .destructive, action: onClose)
                Button("Back to the codes", role: .cancel) {}
            } message: {
                Text("These codes will not be shown again. Close without saving only if you understand that you will need to generate new ones.")
            }
        }
        .onAppear { titleFocused = true }
    }
}
