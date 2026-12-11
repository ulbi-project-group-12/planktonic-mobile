import AppCore
import SwiftUI

/// Entry point (UL-498): reads the build's environment, checks the minimum app version, applies the
/// theme the user picked, then signs in (UL-499).
@main
struct MobileApp: App {
    @State private var model = AppModel.launch()
    @AppStorage(Appearance.storageKey) private var appearance: Appearance = .system
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            RootView(model: model)
                .preferredColorScheme(appearance.colorScheme)
                // Universal Links (UL-501): the sign-in letter's `https://<host>/login/link#<token>`.
                // The api and the web app share the host, so the link's host is the api's.
                .onOpenURL { url in
                    guard case .ready(let configuration, _, let session, let workspaces, _) = model,
                        let host = configuration.apiBaseURL.host()
                    else { return }
                    if session.open(url, host: host) { return }
                    // An invitation (UL-503): answered on the home screen, after a sign-in if
                    // needed. The token is a secret: it stays in memory only.
                    if case .invite(let token) = AppDestination(url: url, host: host) {
                        workspaces.pendingInvite = PendingInvite(token: token)
                        return
                    }
                    // The association file (UL-494) also sends confirmation and invite links here.
                    // Confirm the address in place; anything else the app has no screen for yet
                    // (or a sign-in link while signed in) opens in the browser.
                    if url.path() == "/verify-email", url.fragment()?.isEmpty == false {
                        Task {
                            if await session.confirmEmail(url.absoluteString) != nil {
                                _ = await UIApplication.shared.open(url)
                            }
                        }
                    } else {
                        UIApplication.shared.open(url)
                    }
                }
        }
        .commands { NavigationCommands() }
        .onChange(of: scenePhase, initial: true) { _, phase in
            // At launch and on every return to the foreground: the minimum can rise meanwhile.
            guard phase == .active, case .ready(_, let gate, let session, _, _) = model else { return }
            Task { await gate.check() }
            // Back in the foreground: the profile may have changed meanwhile (email confirmed on the web).
            Task { await session.refreshProfile() }
        }
    }
}
