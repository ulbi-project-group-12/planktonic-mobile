import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let linkedAccountsPath = "/api/auth/linked-accounts"
private let unlinkGithubPath = "/api/auth/linked-accounts/github"
private let startLinkPath = "/api/auth/github/native/link/start"
private let completeLinkPath = "/api/auth/github/native/link/complete"
private let ownerAccountID = "00000000-0000-4000-8000-0000000000b1"
private let linkState = "link-fixture-state"

private struct ServerLinkedAccount: Sendable, Equatable {
    let login: String
    let email: String?
    let linkedAt: String

    static let octocat = ServerLinkedAccount(
        login: "octocat", email: "octocat@example.com", linkedAt: "2026-12-01T10:00:00.000Z")
}

private func linkedAccountJSON(_ account: ServerLinkedAccount) -> String {
    let email = account.email.map { #""\#($0)""# } ?? "null"
    return #"{"email":\#(email),"linkedAt":"\#(account.linkedAt)","login":"\#(account.login)","provider":"github"}"#
}

private func errorJSON(_ status: Int, code: String? = nil, retryAfterSeconds: Int? = nil) -> String {
    let codeJSON = code.map { #""\#($0)""# } ?? "null"
    let retryJSON = retryAfterSeconds.map(String.init) ?? "null"
    return #"{"statusCode":\#(status),"code":\#(codeJSON),"error":"Error","message":"Error","retryAfterSeconds":\#(retryJSON)}"#
}

/// A stateful server for the linked-accounts routes. Answers can be configured per write, and a
/// read can be held explicitly so a stale-answer test does not depend on a clock.
private actor LinkedAccountsBackend {
    private var account: ServerLinkedAccount?
    private var completeAnswer: (Int, String)?
    private var unlinkAnswer: (Int, String)?
    private var failReads = false
    private var authorizeUrl = "https://github.com/login/oauth/authorize"
    private var holdNextList = false
    private var holdNextStart = false
    private var holdNextComplete = false
    private var heldList: CheckedContinuation<Void, Never>?
    private var heldStart: CheckedContinuation<Void, Never>?
    private var heldComplete: CheckedContinuation<Void, Never>?

    init(account: ServerLinkedAccount?) { self.account = account }

    var isHoldingList: Bool { heldList != nil }
    var isHoldingStart: Bool { heldStart != nil }
    var isHoldingComplete: Bool { heldComplete != nil }

    func holdList() { holdNextList = true }
    func holdStart() { holdNextStart = true }
    func holdComplete() { holdNextComplete = true }
    func setFailingReads() { failReads = true }
    func setCompleteAnswer(status: Int, body: String) { completeAnswer = (status, body) }
    func setUnlinkAnswer(status: Int, body: String) { unlinkAnswer = (status, body) }

    func setAuthorizeUrl(_ url: String) { authorizeUrl = url }

    func releaseList() {
        heldList?.resume()
        heldList = nil
    }

    func releaseStart() {
        heldStart?.resume()
        heldStart = nil
    }

    func releaseComplete() {
        heldComplete?.resume()
        heldComplete = nil
    }

    /// The account changed elsewhere while this device still showed the old state.
    func linkBehindScenes(_ account: ServerLinkedAccount = .octocat) { self.account = account }
    func unlinkBehindScenes() { account = nil }

    func list() async -> (Int, String) {
        if holdNextList {
            holdNextList = false
            await withCheckedContinuation { heldList = $0 }
        }
        if failReads { return (503, errorJSON(503)) }
        guard let account else { return (200, "[]") }
        return (200, "[" + linkedAccountJSON(account) + "]")
    }

    func start() async -> (Int, String) {
        if holdNextStart {
            holdNextStart = false
            await withCheckedContinuation { heldStart = $0 }
        }
        return (
            200,
            #"{"authorizeUrl":"\#(authorizeUrl)","redirectUri":"app.example:/oauth/github","state":"\#(linkState)"}"#
        )
    }

    func complete() async -> (Int, String) {
        if holdNextComplete {
            holdNextComplete = false
            await withCheckedContinuation { heldComplete = $0 }
        }
        if let completeAnswer { return completeAnswer }
        account = .octocat
        return (200, linkedAccountJSON(.octocat))
    }

    func unlink() -> (Int, String) {
        if let unlinkAnswer { return unlinkAnswer }
        guard account != nil else {
            return (404, errorJSON(404, code: "auth.account_not_linked"))
        }
        account = nil
        return (200, "{}")
    }
}

/// Records the method and path of every request, then routes it to the stateful server.
private actor LinkedAccountsTransport: ClientTransport {
    struct Sent: Sendable {
        let method: String
        let path: String
        let body: String
    }

    private(set) var sent: [Sent] = []
    private let backend: LinkedAccountsBackend

    init(_ backend: LinkedAccountsBackend) { self.backend = backend }

    func count(_ method: String, _ path: String) -> Int {
        sent.filter { $0.method == method && $0.path == path }.count
    }

    func lastBody(_ method: String, _ path: String) -> String? {
        sent.last { $0.method == method && $0.path == path }?.body
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        var text = ""
        if let body { text = String(decoding: try await Data(collecting: body, upTo: 1 << 20), as: UTF8.self) }
        text = text.filter { !$0.isWhitespace }
        let method = request.method.rawValue
        let path = String((request.path ?? "").prefix { $0 != "?" })
        sent.append(Sent(method: method, path: path, body: text))

        let (status, answer): (Int, String)
        if method == "GET", path == linkedAccountsPath {
            (status, answer) = await backend.list()
        } else if method == "POST", path == startLinkPath {
            (status, answer) = await backend.start()
        } else if method == "POST", path == completeLinkPath {
            (status, answer) = await backend.complete()
        } else if method == "DELETE", path == unlinkGithubPath {
            (status, answer) = await backend.unlink()
        } else {
            (status, answer) = (404, errorJSON(404))
        }
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(answer.utf8)))
    }
}

@MainActor private func linkedAccountsStore(
    _ backend: LinkedAccountsBackend
) -> (store: LinkedAccounts, transport: LinkedAccountsTransport) {
    let transport = LinkedAccountsTransport(backend)
    let api: Client = client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
    return (LinkedAccounts(client: api, accountID: ownerAccountID), transport)
}

private func linkCallback(
    _ flow: GitHubAuthorization, code: String? = "github-code", state: String? = nil
) -> URL {
    var components = URLComponents(string: flow.redirectURI)!
    var items: [URLQueryItem] = []
    if let code { items.append(URLQueryItem(name: "code", value: code)) }
    items.append(URLQueryItem(name: "state", value: state ?? flow.state))
    components.queryItems = items
    return components.url!
}

@MainActor
struct LinkedAccountsTests {
    @Test func loadShowsTheLinkedGitHubAccount() async throws {
        let backend = LinkedAccountsBackend(account: .octocat)
        let (store, transport) = linkedAccountsStore(backend)

        await store.load()

        #expect(store.loadFailure == nil)
        let github = try #require(store.accounts?.first)
        #expect(github.provider == .github)
        #expect(github.login == "octocat")
        #expect(github.email == "octocat@example.com")
        #expect(github.linkedAt > Date(timeIntervalSince1970: 0))
        #expect(await transport.count("GET", linkedAccountsPath) == 1)
    }

    @Test func aFailedReloadKeepsTheLinkedAccountOnScreen() async throws {
        let backend = LinkedAccountsBackend(account: .octocat)
        let (store, _) = linkedAccountsStore(backend)
        await store.load()
        #expect(store.accounts?.count == 1)

        await backend.setFailingReads()
        await backend.unlinkBehindScenes()
        await store.load()

        #expect(store.loadFailure == .general)
        #expect(store.accounts?.count == 1)
        #expect(store.accounts?.first?.login == "octocat")
    }

    @Test func linkCompletionSendsTheVerifierOnceAndReloadsTheList() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()

        let flow = try #require(await store.startLink())
        #expect(flow.state == linkState)
        #expect(store.linking == false)
        #expect(store.actionFailure == nil)
        let startBody = try #require(await transport.lastBody("POST", startLinkPath))
        #expect(startBody.contains(#""codeChallengeMethod":"S256""#))
        #expect(startBody.contains(#""codeChallenge":"\#(PKCE.challenge(for: flow.verifier))""#))

        #expect(await store.completeLink(flow, callback: linkCallback(flow)))

        let completeBody = try #require(await transport.lastBody("POST", completeLinkPath))
        #expect(completeBody.contains(#""code":"github-code""#))
        #expect(completeBody.contains(#""codeVerifier":"\#(flow.verifier)""#))
        #expect(completeBody.contains(#""state":"\#(linkState)""#))
        #expect(await transport.count("POST", completeLinkPath) == 1)
        #expect(await transport.count("GET", linkedAccountsPath) == 2)
        #expect(store.accounts?.first?.login == "octocat")
        #expect(store.actionFailure == nil)
        #expect(store.linking == false)
    }

    @Test func aRedirectWithAnotherStateSendsNothingAndAsksToStartAgain() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()
        let flow = try #require(await store.startLink())

        #expect(await store.completeLink(flow, callback: linkCallback(flow, state: "another-state")) == false)

        #expect(store.actionFailure == .githubStateInvalid)
        #expect(store.pendingLink == nil)
        #expect(store.writeInFlight == false)
        #expect(await transport.count("POST", completeLinkPath) == 0)
        #expect(await transport.count("GET", linkedAccountsPath) == 1)
    }

    @Test func githubDecliningTheLinkIsACancellationWithoutAnError() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, transport) = linkedAccountsStore(backend)
        let flow = try #require(await store.startLink())
        var components = URLComponents(string: flow.redirectURI)!
        components.queryItems = [
            URLQueryItem(name: "error", value: "access_denied"),
            URLQueryItem(name: "state", value: flow.state),
        ]

        #expect(await store.completeLink(flow, callback: components.url!))

        #expect(store.actionFailure == nil)
        #expect(store.pendingLink == nil)
        #expect(store.writeInFlight == false)
        #expect(await transport.count("POST", completeLinkPath) == 0)
    }

    @Test func aRedirectWithoutAPendingFlowIsIgnored() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, transport) = linkedAccountsStore(backend)
        let flow = GitHubAuthorization(
            authorizeURL: URL(string: "https://github.com/login/oauth/authorize")!,
            redirectURI: "app.example:/oauth/github", state: linkState, verifier: "verifier")

        #expect(await store.completeLink(flow, callback: linkCallback(flow)))

        #expect(store.actionFailure == nil)
        #expect(await transport.count("POST", completeLinkPath) == 0)
    }

    @Test func completingTheSameFlowTwiceSendsOnce() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, transport) = linkedAccountsStore(backend)
        let flow = try #require(await store.startLink())
        let callback = linkCallback(flow)

        #expect(await store.completeLink(flow, callback: callback))
        #expect(await store.completeLink(flow, callback: callback))

        #expect(await transport.count("POST", completeLinkPath) == 1)
        #expect(store.actionFailure == nil)
    }

    @Test func onlyOneWriteRunsAndItsReloadKeepsTheLock() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        await backend.holdComplete()
        let (store, transport) = linkedAccountsStore(backend)
        let flow = try #require(await store.startLink())
        let completion = Task { await store.completeLink(flow, callback: linkCallback(flow)) }
        while await !backend.isHoldingComplete {
            try await Task.sleep(for: .milliseconds(1))
        }

        #expect(await store.unlinkGitHub() == false)
        #expect(await store.startLink() == nil)
        #expect(await transport.count("DELETE", unlinkGithubPath) == 0)
        #expect(await transport.count("POST", startLinkPath) == 1)

        await backend.holdList()
        await backend.releaseComplete()
        while await !backend.isHoldingList {
            try await Task.sleep(for: .milliseconds(1))
        }
        #expect(store.writeInFlight)
        #expect(await store.unlinkGitHub() == false)
        #expect(await store.startLink() == nil)
        #expect(await transport.count("DELETE", unlinkGithubPath) == 0)
        #expect(await transport.count("POST", startLinkPath) == 1)

        await backend.releaseList()
        #expect(await completion.value)

        #expect(await transport.count("POST", completeLinkPath) == 1)
        #expect(await transport.count("GET", linkedAccountsPath) == 1)
        #expect(store.accounts?.first?.login == "octocat")
        #expect(store.writeInFlight == false)
    }

    @Test(arguments: [
        (400, "auth.github_state_invalid", nil, LinkedAccountFailure.githubStateInvalid),
        (400, "request.invalid", nil, LinkedAccountFailure.general),
        (400, "app.client_invalid", nil, LinkedAccountFailure.general),
        (400, "app.version_invalid", nil, LinkedAccountFailure.general),
        (403, "auth.github_no_verified_email", nil, LinkedAccountFailure.githubNoVerifiedEmail),
        (409, "auth.github_account_taken", nil, LinkedAccountFailure.githubAccountTaken),
        (409, "auth.unknown_future_code", nil, LinkedAccountFailure.general),
        (429, "auth.too_many_github_requests", 30, LinkedAccountFailure.rateLimited(retryAfterSeconds: 30)),
        (502, "auth.github_upstream", nil, LinkedAccountFailure.githubUpstream),
        (503, "auth.github_unavailable", nil, LinkedAccountFailure.githubUnavailable),
        (502, nil, nil, LinkedAccountFailure.general),
        (503, nil, nil, LinkedAccountFailure.general),
    ])
    func completionFailuresAreMappedAndStillReload(
        status: Int, code: String?, retryAfterSeconds: Int?, expected: LinkedAccountFailure
    ) async throws {
        let backend = LinkedAccountsBackend(account: nil)
        await backend.setCompleteAnswer(status: status, body: errorJSON(status, code: code, retryAfterSeconds: retryAfterSeconds))
        let (store, transport) = linkedAccountsStore(backend)
        let flow = try #require(await store.startLink())

        #expect(await store.completeLink(flow, callback: linkCallback(flow)) == false)

        #expect(store.actionFailure == expected)
        #expect(store.linking == false)
        #expect(await transport.count("POST", completeLinkPath) == 1)
        // Even a failed write reloads: the answer can have been lost after the server did the work.
        #expect(await transport.count("GET", linkedAccountsPath) == 1)
    }

    @Test func offlineLinkStartIsMappedAsNetworkFailure() async throws {
        let api: Client = client(OfflineTransport(), InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
        let store = LinkedAccounts(client: api, accountID: ownerAccountID)

        #expect(await store.startLink() == nil)

        #expect(store.actionFailure == .offline)
    }

    @Test func unlinkSuccessReloadsTheList() async throws {
        let backend = LinkedAccountsBackend(account: .octocat)
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()

        #expect(await store.unlinkGitHub())

        #expect(store.actionFailure == nil)
        #expect(store.unlinking == false)
        #expect(store.accounts?.isEmpty == true)
        #expect(await transport.count("DELETE", unlinkGithubPath) == 1)
        #expect(await transport.count("GET", linkedAccountsPath) == 2)
    }

    @Test func unlink404IsAlreadyUnlinkedAndTreatedAsSuccess() async throws {
        let backend = LinkedAccountsBackend(account: .octocat)
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()
        await backend.unlinkBehindScenes()

        #expect(await store.unlinkGitHub())

        #expect(store.actionFailure == nil)
        #expect(store.accounts?.isEmpty == true)
        #expect(await transport.count("DELETE", unlinkGithubPath) == 1)
        #expect(await transport.count("GET", linkedAccountsPath) == 2)
    }

    @Test func unlinkLockoutIsMappedAndTheShownLinkSurvivesTheReload() async throws {
        let backend = LinkedAccountsBackend(account: .octocat)
        await backend.setUnlinkAnswer(
            status: 409, body: errorJSON(409, code: "auth.github_unlink_locked_out"))
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()

        #expect(await store.unlinkGitHub() == false)

        #expect(store.actionFailure == .githubUnlinkLockedOut)
        #expect(store.accounts?.first?.login == "octocat")
        #expect(await transport.count("DELETE", unlinkGithubPath) == 1)
        #expect(await transport.count("GET", linkedAccountsPath) == 2)
    }

    @Test func aStaleLoadAnswerNeverReplacesANewerOne() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        await backend.holdList()
        let (store, _) = linkedAccountsStore(backend)
        let stale = Task { await store.load() }
        while await !backend.isHoldingList {
            try await Task.sleep(for: .milliseconds(1))
        }

        await backend.linkBehindScenes()
        await store.load()
        #expect(store.accounts?.first?.login == "octocat")

        await backend.releaseList()
        _ = await stale.value

        #expect(store.accounts?.first?.login == "octocat")
    }

    @Test func aRetiredStoreSendsNothingAndShowsNothingFromTheOldAccount() async throws {
        let backend = LinkedAccountsBackend(account: .octocat)
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()
        #expect(store.accounts?.first?.login == "octocat")
        let flow = try #require(await store.startLink())

        store.retire()

        #expect(store.retired)
        #expect(store.accounts == nil)
        #expect(store.actionFailure == nil)
        #expect(await store.completeLink(flow, callback: linkCallback(flow)))
        #expect(await store.unlinkGitHub() == false)
        #expect(await store.startLink() == nil)
        await store.load()

        // The start before retirement is the only write this account ever sent.
        #expect(await transport.count("POST", startLinkPath) == 1)
        #expect(await transport.count("POST", completeLinkPath) == 0)
        #expect(await transport.count("DELETE", unlinkGithubPath) == 0)
        #expect(await transport.count("GET", linkedAccountsPath) == 1)
    }

    @Test func cancellingAPendingLinkShowsNothingAndItsRedirectSendsNothing() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, transport) = linkedAccountsStore(backend)
        let flow = try #require(await store.startLink())
        #expect(store.pendingLink == flow)
        #expect(store.writeInFlight)

        store.cancelLink(flow)

        #expect(store.actionFailure == nil)
        #expect(store.pendingLink == nil)
        #expect(store.writeInFlight == false)
        #expect(await store.completeLink(flow, callback: linkCallback(flow)))
        #expect(await transport.count("POST", completeLinkPath) == 0)
    }

    @Test func cancellingAnotherFlowChangesNothing() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, _) = linkedAccountsStore(backend)
        let flow = try #require(await store.startLink())
        let other = GitHubAuthorization(
            authorizeURL: flow.authorizeURL, redirectURI: flow.redirectURI,
            state: "another-state", verifier: "another-verifier")

        store.cancelLink(other, failure: .githubUnavailable)

        #expect(store.pendingLink == flow)
        #expect(store.actionFailure == nil)
        #expect(store.writeInFlight)
    }

    @Test func cancellingWithAFailureShowsItAndReleasesTheFlow() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, _) = linkedAccountsStore(backend)
        let flow = try #require(await store.startLink())

        store.cancelLink(flow, failure: .githubUnavailable)

        #expect(store.actionFailure == .githubUnavailable)
        #expect(store.pendingLink == nil)
        #expect(store.writeInFlight == false)
    }

    @Test func aPendingFlowLocksWritesUntilItIsCancelled() async throws {
        let backend = LinkedAccountsBackend(account: .octocat)
        let (store, transport) = linkedAccountsStore(backend)
        let first = try #require(await store.startLink())
        #expect(store.writeInFlight)

        #expect(await store.startLink() == nil)
        #expect(await store.startLinkWhenUnlinked() == nil)
        #expect(await store.unlinkGitHub() == false)
        #expect(await transport.count("POST", startLinkPath) == 1)
        #expect(await transport.count("GET", linkedAccountsPath) == 0)
        #expect(await transport.count("DELETE", unlinkGithubPath) == 0)

        store.cancelLink(first)
        #expect(store.writeInFlight == false)

        #expect(await store.unlinkGitHub())
        #expect(await transport.count("DELETE", unlinkGithubPath) == 1)
        #expect(store.writeInFlight == false)
        let second = try #require(await store.startLink())
        #expect(store.pendingLink == second)
        #expect(await transport.count("POST", startLinkPath) == 2)
    }

    @Test func anAuthorizeUrlOnAnotherHostIsRefused() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        await backend.setAuthorizeUrl("https://evil.example/login/oauth/authorize")
        let (store, transport) = linkedAccountsStore(backend)

        #expect(await store.startLink() == nil)

        #expect(store.actionFailure == .githubUnavailable)
        #expect(store.pendingLink == nil)
        #expect(store.writeInFlight == false)
        #expect(await transport.count("POST", startLinkPath) == 1)
    }

    @Test func unlink404WithoutTheNotLinkedCodeIsAFailure() async throws {
        let backend = LinkedAccountsBackend(account: .octocat)
        await backend.setUnlinkAnswer(status: 404, body: errorJSON(404))
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()

        #expect(await store.unlinkGitHub() == false)

        #expect(store.actionFailure == .general)
        #expect(store.accounts?.first?.login == "octocat")
        #expect(await transport.count("DELETE", unlinkGithubPath) == 1)
        #expect(await transport.count("GET", linkedAccountsPath) == 2)
    }

    @Test func linkFromTheNotLinkedRowReloadsAndStartsWhenStillUnlinked() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()

        let decision = try #require(await store.startLinkWhenUnlinked())

        guard case .open(let flow) = decision else {
            Issue.record("a still unlinked GitHub should open its authorization")
            return
        }
        #expect(store.pendingLink == flow)
        #expect(store.writeInFlight)
        #expect(await transport.count("GET", linkedAccountsPath) == 2)
        #expect(await transport.count("POST", startLinkPath) == 1)
    }

    @Test func linkFromTheNotLinkedRowAsksToReplaceWhenTheReloadFindsGitHub() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()
        await backend.linkBehindScenes()

        #expect(await store.startLinkWhenUnlinked() == .confirmReplacement)

        #expect(store.accounts?.first?.login == "octocat")
        #expect(store.actionFailure == nil)
        #expect(store.pendingLink == nil)
        #expect(store.writeInFlight == false)
        #expect(await transport.count("GET", linkedAccountsPath) == 2)
        #expect(await transport.count("POST", startLinkPath) == 0)
    }

    @Test func linkFromTheNotLinkedRowStopsWhenTheReloadFails() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()
        await backend.setFailingReads()

        #expect(await store.startLinkWhenUnlinked() == nil)

        #expect(store.loadFailure == .general)
        #expect(store.actionFailure == nil)
        #expect(store.accounts?.isEmpty == true)
        #expect(store.writeInFlight == false)
        #expect(await transport.count("GET", linkedAccountsPath) == 2)
        #expect(await transport.count("POST", startLinkPath) == 0)
    }

    @Test func linkFromTheNotLinkedRowStopsWhenANewerLoadReplacesItsReload() async throws {
        let backend = LinkedAccountsBackend(account: nil)
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()
        await backend.holdList()
        let starting = Task { await store.startLinkWhenUnlinked() }
        while await !backend.isHoldingList {
            try await Task.sleep(for: .milliseconds(1))
        }

        #expect(await store.load())
        await backend.releaseList()

        #expect(await starting.value == nil)
        #expect(store.writeInFlight == false)
        #expect(store.actionFailure == nil)
        #expect(await transport.count("POST", startLinkPath) == 0)
    }

    @Test func retireWhileAStartIsInFlightLeavesNothingAndSendsNothingMore() async throws {
        let backend = LinkedAccountsBackend(account: .octocat)
        await backend.holdStart()
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()
        #expect(store.accounts?.first?.login == "octocat")

        let starting = Task { await store.startLink() }
        while await !backend.isHoldingStart {
            try await Task.sleep(for: .milliseconds(1))
        }
        #expect(store.linking)
        store.retire()
        let startsAtRetire = await transport.count("POST", startLinkPath)
        let readsAtRetire = await transport.count("GET", linkedAccountsPath)

        await backend.releaseStart()
        #expect(await starting.value == nil)

        expectNothingVisibleAfterRetire(store)
        #expect(await transport.count("POST", startLinkPath) == startsAtRetire)
        #expect(await transport.count("GET", linkedAccountsPath) == readsAtRetire)
        await store.load()
        #expect(await store.startLink() == nil)
        #expect(await store.unlinkGitHub() == false)
        #expect(await transport.count("POST", startLinkPath) == startsAtRetire)
        #expect(await transport.count("GET", linkedAccountsPath) == readsAtRetire)
        #expect(await transport.count("DELETE", unlinkGithubPath) == 0)
    }

    @Test func retireWhileACompletionIsInFlightLeavesNothingAndSendsNothingMore() async throws {
        let backend = LinkedAccountsBackend(account: .octocat)
        await backend.holdComplete()
        await backend.setCompleteAnswer(status: 500, body: errorJSON(500))
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()
        let flow = try #require(await store.startLink())
        let completing = Task { await store.completeLink(flow, callback: linkCallback(flow)) }
        while await !backend.isHoldingComplete {
            try await Task.sleep(for: .milliseconds(1))
        }
        store.retire()
        let startsAtRetire = await transport.count("POST", startLinkPath)
        let completesAtRetire = await transport.count("POST", completeLinkPath)
        let readsAtRetire = await transport.count("GET", linkedAccountsPath)

        await backend.releaseComplete()
        #expect(await completing.value == false)

        expectNothingVisibleAfterRetire(store)
        #expect(await transport.count("POST", startLinkPath) == startsAtRetire)
        #expect(await transport.count("POST", completeLinkPath) == completesAtRetire)
        #expect(await transport.count("GET", linkedAccountsPath) == readsAtRetire)
        await store.load()
        #expect(await store.startLink() == nil)
        #expect(await store.unlinkGitHub() == false)
        #expect(await transport.count("POST", startLinkPath) == startsAtRetire)
        #expect(await transport.count("POST", completeLinkPath) == completesAtRetire)
        #expect(await transport.count("GET", linkedAccountsPath) == readsAtRetire)
        #expect(await transport.count("DELETE", unlinkGithubPath) == 0)
    }

    @Test func retireWhileALoadIsInFlightLeavesNothingAndSendsNothingMore() async throws {
        let backend = LinkedAccountsBackend(account: .octocat)
        let (store, transport) = linkedAccountsStore(backend)
        await store.load()
        #expect(store.accounts?.first?.login == "octocat")
        await backend.holdList()

        let reloading = Task { await store.load() }
        while await !backend.isHoldingList {
            try await Task.sleep(for: .milliseconds(1))
        }
        #expect(store.loading)
        store.retire()
        let readsAtRetire = await transport.count("GET", linkedAccountsPath)

        await backend.releaseList()
        #expect(await reloading.value == false)

        expectNothingVisibleAfterRetire(store)
        #expect(await transport.count("GET", linkedAccountsPath) == readsAtRetire)
        await store.load()
        #expect(await store.startLink() == nil)
        #expect(await store.unlinkGitHub() == false)
        #expect(await transport.count("GET", linkedAccountsPath) == readsAtRetire)
        #expect(await transport.count("POST", startLinkPath) == 0)
        #expect(await transport.count("DELETE", unlinkGithubPath) == 0)
    }

    private func expectNothingVisibleAfterRetire(_ store: LinkedAccounts) {
        #expect(store.retired)
        #expect(store.accounts == nil)
        #expect(store.loading == false)
        #expect(store.loadFailure == nil)
        #expect(store.actionFailure == nil)
        #expect(store.linking == false)
        #expect(store.unlinking == false)
        #expect(store.pendingLink == nil)
        #expect(store.writeInFlight == false)
    }

}
