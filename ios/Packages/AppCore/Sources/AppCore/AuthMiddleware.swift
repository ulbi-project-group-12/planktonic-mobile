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
    private var inFlight: Task<SessionTokens?, Never>?

    init(
        tokens: any TokenStore, refresh: @escaping Refresh,
        onSessionEnded: @escaping @Sendable () async -> Void
    ) {
        self.tokens = tokens
        self.refresh = refresh
        self.onSessionEnded = onSessionEnded
    }

    /// The access token to retry a request with, after it got a 401 with [usedAccessToken]; nil when
    /// there is none (signed out, the refresh failed).
    func accessToken(after usedAccessToken: String) async -> String? {
        guard let current = tokens.tokens else { return nil }
        // A refresh finished while this request was out: retry with its token.
        if current.accessToken != usedAccessToken { return current.accessToken }
        let task: Task<SessionTokens?, Never>
        if let inFlight {
            task = inFlight
        } else {
            let refreshToken = current.refreshToken
            task = Task { await self.perform(refreshToken) }
            inFlight = task
        }
        let result = await task.value
        if inFlight == task { inFlight = nil }
        return result?.accessToken
    }

    private func perform(_ refreshToken: String) async -> SessionTokens? {
        do {
            let fresh = try await refresh(refreshToken)
            // Signed out (or signed in again) while the refresh was out: never bring that pair back.
            guard tokens.tokens?.refreshToken == refreshToken else { return nil }
            // Stored before anyone retries: the old refresh token is dead from now on.
            tokens.save(fresh)
            return fresh
        } catch {
            // A rejected refresh token ends the session; offline or a server error keeps it, and
            // the request fails as it is.
            if let status = error.apiError?.status, status == 401 || status == 400 {
                tokens.save(nil)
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
        guard !Self.publicOperations.contains(operationID), let accessToken = tokens.tokens?.accessToken
        else { return try await next(request, body, baseURL) }

        var data: Data?
        if let body {
            data = try await Data(collecting: body, upTo: Self.maxRequestBodyBytes)
        }
        var signed = request
        signed.headerFields[.authorization] = "Bearer \(accessToken)"
        let (response, responseBody) = try await next(signed, data.map { HTTPBody($0) }, baseURL)
        guard response.status.code == 401,
            let fresh = await refresher.accessToken(after: accessToken)
        else { return (response, responseBody) }

        signed.headerFields[.authorization] = "Bearer \(fresh)"
        return try await next(signed, data.map { HTTPBody($0) }, baseURL)
    }
}
