import AppCore
import Foundation

/// What the app runs with: the configuration of this build, the minimum-version gate, the session
/// (UL-499) and the workspaces (UL-503), or why the build cannot run (a staging or prod build made without APP_DOMAIN).
@MainActor
enum AppModel {
    case ready(AppConfiguration, UpdateGate, SessionStore, WorkspaceStore, ChannelDirectory, RealtimeStore)
    case misconfigured(AppConfiguration.Failure)

    static func launch(bundle: Bundle = .main, processInfo: ProcessInfo = .processInfo) -> AppModel {
        let configuration: AppConfiguration
        do {
            configuration = try AppConfiguration(
                info: bundle.infoDictionary ?? [:], processEnvironment: processInfo.environment)
        } catch {
            return .misconfigured(error)
        }
        // The client reports a 426 to the gate, and the gate asks the client for the rule: the
        // reference breaks that cycle.
        let reference = GateReference()
        let client = APIFactory.client(configuration: configuration) { requirement in
            await reference.require(requirement)
        }
        let gate = UpdateGate(appVersion: configuration.appVersion) {
            try await APIFactory.iosRule(from: client)
        }
        reference.gate = gate
        // The session's pair lives in the Keychain under the bundle id, so the dev, staging and
        // store builds installed side by side never share it.
        let tokens = KeychainTokenStore(service: bundle.bundleIdentifier ?? "app")
        let sessionReference = SessionReference()
        let authenticated = APIFactory.authenticatedClient(
            configuration: configuration,
            tokens: tokens,
            onSessionEnded: { await sessionReference.ended() },
            onUpdateRequired: { requirement in await reference.require(requirement) }
        )
        let session = SessionStore(
            client: authenticated, tokens: tokens, outboxStorage: OutboxFiles(), draftStorage: DraftFiles())
        sessionReference.session = session
        // The current workspace is kept per build, like the session (UL-503).
        let workspaces = WorkspaceStore(client: authenticated)
        session.onSignIn = { [weak workspaces] in workspaces?.claimChannelInvite() }
        let directory = ChannelDirectory(client: authenticated, outbox: { session.outbox })
        session.onProfile = { [weak directory] in directory?.askAboutLostChannels() }
        // Live updates (UL-506): the socket takes the access token of the moment; a refused one
        // is renewed by an authenticated request, whose 401 refreshes through the middleware.
        let realtime = RealtimeStore(
            apiBaseURL: configuration.apiBaseURL, directory: directory,
            account: SessionAccount(session: session, directory: directory),
            currentUserID: { session.user?.id },
            messageDeleted: { session.attachments?.messageDeleted($1, in: $0) },
            token: { tokens.tokens?.accessToken },
            refreshToken: { _ = try? await authenticated.current.authMe() })
        return .ready(configuration, gate, session, workspaces, directory, realtime)
    }
}

/// What the live updates ask of the session.
@MainActor
private final class SessionAccount: RealtimeAccount {
    private let session: SessionStore
    private weak var directory: ChannelDirectory?

    init(session: SessionStore, directory: ChannelDirectory) {
        self.session = session
        self.directory = directory
    }

    func loadUser() async { await session.refreshProfile() }
    func retryAttachments() async { session.attachments?.reconnect() }
    func checkViewer() async -> Bool {
        await session.attachments?.checkViewer { [weak directory] in directory?.noteRefused($0, askedAt: $1) } ?? true
    }
}

/// The client tells the session it ended (a rejected refresh token); the session owns the client.
@MainActor
private final class SessionReference {
    weak var session: SessionStore?

    func ended() {
        session?.sessionEnded()
    }
}

@MainActor
private final class GateReference {
    weak var gate: UpdateGate?

    func require(_ requirement: UpdateRequirement) {
        gate?.require(requirement)
    }
}
