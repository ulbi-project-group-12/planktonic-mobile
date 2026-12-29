import AppCore
import SwiftUI

/// Picks the first screen: the update screen wins over everything once the api says this version is
/// too old.
struct RootView: View {
    let model: AppModel
    @Environment(\.scenePhase) private var scenePhase
    /// Of the shell on screen, or of the next one.
    @State private var navigation = AppNavigation()

    var body: some View {
        // A real container, not a Group: the change must be seen by a view that outlives the shell.
        ZStack { screen }
            .onChange(of: showsShell) { _, shows in
                guard !shows else { return }
                navigation.shellIsGone()
                navigation = AppNavigation()
            }
    }

    private enum Screen {
        case update(UpdateRequirement), reset(PasswordReset), shell(CurrentUser?), auth
    }

    /// The one decision about what is on screen.
    private func screen(_ gate: UpdateGate, _ session: SessionStore) -> Screen {
        if case .updateRequired(let requirement) = gate.state { return .update(requirement) }
        if let reset = session.passwordReset { return .reset(reset) }
        if case .signedIn(let user) = session.state { return .shell(user) }
        return .auth
    }

    private var showsShell: Bool {
        guard case .ready(_, let gate, let session, _, _, _) = model, case .shell = screen(gate, session)
        else { return false }
        return true
    }

    @ViewBuilder private var screen: some View {
        switch model {
        case .misconfigured(let failure):
            ConfigurationErrorView(failure: failure)
        case .ready(let configuration, let gate, let session, let workspaces, let directory, let realtime):
            switch screen(gate, session) {
            case .update(let requirement):
                UpdateRequiredView(requirement: requirement)
                    // Whoever lost their password must not have to update first, whether the link came
                    // before or after the requirement. iOS never opens an app's own link in that app, so
                    // it goes to the browser; only an active app may open one.
                    .onChange(of: scenePhase == .active ? session.resetLinkForBrowser : nil, initial: true) { _, link in
                        guard link != nil else { return }
                        Task { await session.leaveResetLinkToBrowser { await UIApplication.shared.open($0) } }
                    }
            case .reset(let reset):
                // In place of the other screens, not a sheet: an open sheet would hold another one back.
                PasswordResetView(session: session, reset: reset)
                    .id(ObjectIdentifier(reset))
                    // The reset can end this app's own session while its result is on screen.
                    .onChange(of: session.state == .signedOut) { _, signedOut in
                        if signedOut { forgetAccount(workspaces, directory, realtime) }
                    }
            case .shell(let user):
                MainShell(
                    configuration: configuration, session: session, workspaces: workspaces,
                    directory: directory, user: user, navigation: navigation)
                    .environment(realtime)
            case .auth:
                AuthFlowView(configuration: configuration, session: session)
                    .onAppear { forgetAccount(workspaces, directory, realtime) }
            }
        }
    }

    /// Signed out (UL-503): the next user starts from their own list, not this one's current
    /// workspace. A pending invitation stays for after the sign-in.
    private func forgetAccount(_ workspaces: WorkspaceStore, _ directory: ChannelDirectory, _ realtime: RealtimeStore) {
        workspaces.reset()
        directory.reset()
        Task { await realtime.reset() }
        // The shell that owned the badge observer is gone; the icon is cleared here.
        Task { await AppBadgeUpdater.shared.set(0) }
    }
}
