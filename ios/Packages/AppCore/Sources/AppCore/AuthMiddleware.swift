import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime

/// Refreshes the pair after a 401, one refresh at a time (UL-499). Requests that fail together
/// wait for the refresh already in flight instead of starting their own: the server rotates the
/// refresh token, so a second refresh with the same token would revoke the session.
actor TokenRefresher {
    typealias Refresh = @Sendable (_ refreshToken: String) async throws -> SessionTokens

    private let tokens: any TokenStore
    private let refresh: Refresh
    private let onSessionEnded: @Sendable () async -> Void
    private var inFlight: (signIn: Int, task: Task<SessionTokens?, Never>)?

    init(
        tokens: any TokenStore, refresh: @escaping Refresh,
        onSessionEnded: @escaping @Sendable () async -> Void
    ) {
        self.tokens = tokens
        self.refresh = refresh
        self.onSessionEnded = onSessionEnded
    }

    /// The access token to retry a request with, after it got a 401 signed by [used]; nil when there
    /// is none (signed out, signed in again, the refresh failed).
    func accessToken(after used: StoredSession) async -> String? {
        // Another sign-in may be another account: a request of the old one must never be repeated
        // with the new token, or it would act on an account that did not ask for it.
        guard let current = tokens.session, current.signIn == used.signIn else { return nil }
        // A refresh finished while this request was out: retry with its token.
        if current.tokens.accessToken != used.tokens.accessToken { return current.tokens.accessToken }
        let task: Task<SessionTokens?, Never>
        // A refresh still out for an earlier sign-in says nothing about this one.
        if let inFlight, inFlight.signIn == current.signIn {
            task = inFlight.task
        } else {
            let refreshToken = current.tokens.refreshToken
            task = Task { await self.perform(refreshToken) }
            inFlight = (current.signIn, task)
        }
        let result = await task.value
        if inFlight?.task == task { inFlight = nil }
        return result?.accessToken
    }

    private func perform(_ refreshToken: String) async -> SessionTokens? {
        do {
            let fresh = try await refresh(refreshToken)
            // Signed out (or signed in again) while the refresh was out: never bring that pair back.
            // Stored before anyone retries: the old refresh token is dead from now on.
            return tokens.rotate(from: refreshToken, to: fresh) ? fresh : nil
        } catch {
            // A rejected refresh token ends the session; offline or a server error keeps it, and
            // the request fails as it is. Only its own session: a newer sign-in stays.
            if let status = error.apiError?.status, status == 401 || status == 400,
                tokens.rotate(from: refreshToken, to: nil)
            {
                await onSessionEnded()
            }
            return nil
        }
    }
}

/// Signs requests with the access token and, on a 401, refreshes once and repeats the request
/// with the new token (UL-499). Routes that sign in or refresh never carry a token.
struct AuthMiddleware: ClientMiddleware {
    /// Routes without a session, or that must not trigger a refresh.
    static let publicOperations: Set<String> = [
        Operations.AuthLogin.id,
        Operations.AuthRegister.id,
        Operations.AuthRefresh.id,
        Operations.AuthLogout.id,
        Operations.AuthTwoFactorLogin.id,
        Operations.AuthRequestEmailLink.id,
        Operations.AuthVerifyEmailLink.id,
        Operations.AuthStartGithubNative.id,
        Operations.AuthCompleteGithubNative.id,
        Operations.ConfigMobile.id,
    ]
    /// The request body is kept to send it twice; app requests are small JSON documents.
    static let maxRequestBodyBytes = 10 * 1024 * 1024

    let tokens: any TokenStore
    let refresher: TokenRefresher

    func intercept(
        _ request: HTTPRequest,
        body: HTTPBody?,
        baseURL: URL,
        operationID: String,
        next: @Sendable (HTTPRequest, HTTPBody?, URL) async throws -> (HTTPResponse, HTTPBody?)
    ) async throws -> (HTTPResponse, HTTPBody?) {
        guard !Self.publicOperations.contains(operationID), let session = tokens.session
        else { return try await next(request, body, baseURL) }

        var data: Data?
        if let body {
            data = try await Data(collecting: body, upTo: Self.maxRequestBodyBytes)
        }
        var signed = request
        signed.headerFields[.authorization] = "Bearer \(session.tokens.accessToken)"
        let (response, responseBody) = try await next(signed, data.map { HTTPBody($0) }, baseURL)
        guard response.status.code == 401,
            let fresh = await refresher.accessToken(after: session)
        else { return (response, responseBody) }

        signed.headerFields[.authorization] = "Bearer \(fresh)"
        return try await next(signed, data.map { HTTPBody($0) }, baseURL)
    }
}
