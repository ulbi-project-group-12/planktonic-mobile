import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Synchronization
import Testing

@testable import AppCore

private let workspacesBody = #"[{"id":"0190f5c4-0000-7000-8000-000000000001","name":"Team","slug":"team"}]"#
private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let first = SessionTokens(accessToken: "a1", refreshToken: "r1")
private let second = SessionTokens(accessToken: "b1", refreshToken: "s1")

/// Runs an armed change when the pair is next read off the main thread. The stores take their client
/// on the main actor and the middleware reads the token off it, so the change lands exactly between
/// the call and the reading of the token.
private final class SwitchingTokenStore: TokenStore {
    private let inner: InMemoryTokenStore
    private let change = Mutex<(@Sendable (InMemoryTokenStore) -> Void)?>(nil)

    init(_ tokens: SessionTokens?) { inner = InMemoryTokenStore(tokens) }

    func beforeTokenIsRead(_ action: @escaping @Sendable (InMemoryTokenStore) -> Void) {
        change.withLock { $0 = action }
    }

    /// Whether the armed change has run.
    var changed: Bool { change.withLock { $0 == nil } }

    var session: StoredSession? {
        if !Thread.isMainThread {
            // Inside the lock: a parallel request must not read the old pair meanwhile.
            change.withLock { armed in
                armed?(inner)
                armed = nil
            }
        }
        return inner.session
    }

    func save(_ tokens: SessionTokens?) { inner.save(tokens) }
    func rotate(from refreshToken: String, to tokens: SessionTokens?) -> Bool {
        inner.rotate(from: refreshToken, to: tokens)
    }
}

/// The stores made as the app makes them (AppModel): one client of the factory for all of them.
@MainActor
private struct App {
    let transport = ScriptedTransport { path, _, _ in
        switch path {
        case "/api/auth/me", "/api/users/me": (200, meBody)
        case "/api/workspaces": (200, workspacesBody)
        default: (404, #"{"statusCode":404,"message":"Not found"}"#)
        }
    }
    let tokens: SwitchingTokenStore
    let session: SessionStore
    let workspaces: WorkspaceStore
    let directory: ChannelDirectory

    init(_ pair: SessionTokens? = first) {
        tokens = SwitchingTokenStore(pair)
        let authenticated = APIFactory.authenticatedClient(
            configuration: configuration, transport: transport, tokens: tokens,
            onSessionEnded: {}, onUpdateRequired: { _ in })
        session = SessionStore(client: authenticated, tokens: tokens)
        workspaces = WorkspaceStore(
            client: authenticated, defaults: UserDefaults(suiteName: "sign-in-tests-\(UUID().uuidString)")!)
        directory = ChannelDirectory(client: authenticated)
    }
}

@MainActor
struct RequestSignInTests {
    enum Action: CaseIterable {
        case unlinkGitHub, endOtherDevices, saveProfile, createWorkspace, loadDirectory, sendMessage, markRead
    }

    /// Another account, the same account again, and nobody.
    @Test(arguments: Action.allCases, [second, first, nil])
    func aRequestIsNotSentOnceItsSignInChanged(_ action: Action, next: SessionTokens?) async throws {
        let app = App()
        await app.session.refreshProfile()
        await app.directory.load(workspace: "team")
        let linked = try #require(app.session.linkedAccounts)
        let devices = try #require(app.session.deviceSessions)
        let feed = try #require(app.directory.feed(for: channel, authorID: "ada"))
        let before = await app.transport.sent.count
        app.tokens.beforeTokenIsRead { $0.save(next) }

        switch action {
        case .unlinkGitHub:
            _ = await linked.unlinkGitHub()
            #expect(linked.actionFailure == nil)
        case .endOtherDevices:
            _ = await devices.endOtherSessions()
            #expect(devices.endFailure == nil)
        case .saveProfile:
            _ = await app.session.updateProfile(name: "Eve")
        case .createWorkspace:
            _ = await app.workspaces.create(name: "Mine", slug: "mine")
            #expect(app.workspaces.workspaces.isEmpty)
        case .loadDirectory:
            await app.directory.load(workspace: "team")
        case .sendMessage:
            let key = try #require(feed.enqueue("for my team"))
            await feed.deliver(key)
            // Kept as unsent, with its text.
            #expect(feed.outbox.map(\.body) == ["for my team"])
            #expect(feed.outbox.map(\.delivery) == [.failed])
        case .markRead:
            await #expect(throws: (any Error).self) { try await feed.postReadMark(5) }
        }

        #expect(app.tokens.changed)
        #expect(await app.transport.sent.count == before)
    }

    /// A store of one sign-in stays with it, even for a call made after the next one began.
    @Test func aStoreOfAnEarlierSignInSendsNothingLater() async throws {
        let app = App()
        await app.session.refreshProfile()
        let linked = try #require(app.session.linkedAccounts)
        let before = await app.transport.sent.count
        app.tokens.save(second)

        _ = await linked.unlinkGitHub()
        #expect(await app.transport.sent.count == before)

        // The stores that outlive a sign-in go on under the new one.
        await app.workspaces.load()
        #expect(app.workspaces.loaded)
        #expect(await app.transport.sent.last?.authorization == "Bearer b1")
    }

    @Test func aRefreshWithinTheSignInKeepsTheRequest() async {
        let app = App()
        app.tokens.beforeTokenIsRead { _ = $0.rotate(from: "r1", to: SessionTokens(accessToken: "a2", refreshToken: "r2")) }

        await app.workspaces.load()

        #expect(app.tokens.changed)
        #expect(app.workspaces.loaded)
        #expect(await app.transport.sent.map(\.authorization) == ["Bearer a2"])
    }

    /// An address can be confirmed while signed out: that request belongs to nobody.
    @Test func aRequestStartedSignedOutNeverCarriesALaterToken() async {
        let app = App(nil)
        app.tokens.beforeTokenIsRead { $0.save(second) }
        _ = await app.session.confirmEmail("token")
        #expect(await app.transport.sent.first?.authorization == nil)
        #expect(await app.transport.sent.first?.path == "/api/auth/verify-email")
    }

    /// The sign-in is compared after the body was read, however long that took.
    @Test func aSignInThatChangesWhileTheBodyIsReadStopsTheRequest() async throws {
        let tokens = InMemoryTokenStore(first)
        let middleware = AuthMiddleware(
            tokens: tokens,
            refresher: TokenRefresher(tokens: tokens, refresh: { _ in second }, onSessionEnded: {}),
            signIn: tokens.session?.signIn)
        let body = HTTPBody(
            AsyncStream<ArraySlice<UInt8>>(unfolding: {
                guard tokens.tokens == first else { return nil }
                tokens.save(second)
                return ArraySlice("{}".utf8)
            }), length: .unknown)

        await #expect(throws: CancellationError.self) {
            _ = try await middleware.intercept(
                HTTPRequest(method: .post, scheme: nil, authority: nil, path: "/api/workspaces"), body: body,
                baseURL: configuration.apiBaseURL, operationID: Operations.WorkspaceCreate.id
            ) { _, _, _ in
                Issue.record("The request was sent")
                return (HTTPResponse(status: .ok), nil)
            }
        }
    }

    /// The answer came, but after the sign-out: the workspace is not the next user's.
    @Test(arguments: [true, false])
    func aWorkspaceOfTheEarlierSignInDoesNotBecomeCurrent(created: Bool) async {
        let asked = Flag()
        let answered = Flag()
        let transport = ScriptedTransport { _, _, _ in
            await asked.raise()
            await answered.untilRaised()
            return created
                ? (201, #"{"id":"0190f5c4-0000-7000-8000-000000000003","name":"Mine","slug":"mine"}"#)
                : (200, #"{"workspaceSlug":"mine","outcome":"joined"}"#)
        }
        let defaults = UserDefaults(suiteName: "sign-in-tests-\(UUID().uuidString)")!
        let store = WorkspaceStore(client: client(transport, InMemoryTokenStore(first)), defaults: defaults)
        let write = Task {
            created
                ? await store.create(name: "Mine", slug: "mine")
                : await store.accept(PendingInvite(token: "invite"))
        }
        await asked.untilRaised()
        store.reset()
        await answered.raise()

        #expect(await write.value == nil)
        #expect(store.workspaces.isEmpty)
        #expect(store.currentSlug == nil)
        #expect(defaults.string(forKey: "workspace.current") == nil)
        #expect(await transport.sent.count == 1)
    }
}
