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
                .onReceive(NotificationCenter.default.publisher(for: UIApplication.didReceiveMemoryWarningNotification)) { _ in
                    if case .ready(_, _, let session, _, _, _) = model {
                        session.attachments?.clearImagesForMemoryWarning()
                    }
                }
                // Universal Links (UL-501): the sign-in letter's `https://<host>/login/link#<token>`.
                // The api and the web app share the host, so the link's host is the api's.
                .onOpenURL { url in
                    guard case .ready(let configuration, _, let session, let workspaces, _, _) = model,
                        let host = configuration.apiBaseURL.host()
                    else { return }
                    if session.open(url, host: host) { return }
                    // An invitation (UL-503): answered on the home screen, after a sign-in if
                    // needed. The token is a secret: it stays in memory only.
                    let destination = AppDestination(url: url, host: host)
                    if case .invite(let token) = destination {
                        workspaces.pendingInvite = PendingInvite(token: token)
                        return
                    }
                    // To a private channel (UL-620).
                    switch destination {
                    case .channelInvite, .damagedChannelInvite: return workspaces.open(channelInvite: destination)
                    default: break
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
        .commands {
            NavigationCommands()
            FormattingCommands()
        }
        .onChange(of: scenePhase, initial: true) { _, phase in
            // Live updates (UL-506) follow the app as a whole, not one window: the app's phase is
            // background only when every scene is. In the background iOS would freeze the socket,
            // so it closes; back in the foreground it opens again (a no-op while it runs) and the
            // catch-up after its CONNECT fetches what was missed.
            if case .ready(_, _, let session, _, _, let realtime) = model {
                switch phase {
                case .background:
                    session.outbox?.saveDrafts()
                    Task { await realtime.stop() }
                case .active:
                    if case .signedIn = session.state { Task { await realtime.start() } }
                default:
                    break
                }
            }
            // At launch and on every return to the foreground: the minimum can rise meanwhile.
            guard phase == .active, case .ready(_, let gate, let session, _, let directory, _) = model else { return }
            directory.noteAppReturned()
            Task { await gate.check() }
            // Back in the foreground: the profile may have changed meanwhile (email confirmed on the web).
            Task { await session.refreshProfile() }
        }
    }
}
