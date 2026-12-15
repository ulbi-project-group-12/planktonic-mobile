import AppCore
import SwiftUI
import UserNotifications

/// Picks the first screen: the update screen wins over everything once the api says this version is
/// too old.
struct RootView: View {
    let model: AppModel

    var body: some View {
        switch model {
        case .misconfigured(let failure):
            ConfigurationErrorView(failure: failure)
        case .ready(let configuration, let gate, let session, let workspaces, let directory, let realtime):
            if case .updateRequired(let requirement) = gate.state {
                UpdateRequiredView(requirement: requirement)
            } else if case .signedIn(let user) = session.state {
                MainShell(
                    configuration: configuration, session: session, workspaces: workspaces,
                    directory: directory, user: user)
                    .environment(realtime)
            } else {
                AuthFlowView(configuration: configuration, session: session)
                    // Signed out (UL-503): the next user starts from their own list, not this
                    // one's current workspace. A pending invitation stays for after the sign-in.
                    .onAppear {
                        workspaces.reset()
                        directory.reset()
                        Task { await realtime.reset() }
                        // The shell that owned the badge observer is gone; the icon is cleared here.
                        Task { try? await UNUserNotificationCenter.current().setBadgeCount(0) }
                    }
            }
        }
    }
}
