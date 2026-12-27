import Foundation
import HTTPTypes
import OpenAPIRuntime

/// Whether a request may still go out (UL-1047). It can wait long after the call, for a new token above
/// all, and what it was for can be over by then.
enum Departure {
    /// Asked right before each sending of the requests made inside `withValue`. Nil: they always go.
    @TaskLocal static var mayLeave: (@Sendable () async -> Bool)?
}

/// What the request was to send may not leave any more: nothing of this attempt went out.
struct NotSentError: Error {}

/// The last one before the transport, so also after a token refresh.
struct DepartureMiddleware: ClientMiddleware {
    func intercept(
        _ request: HTTPRequest,
        body: HTTPBody?,
        baseURL: URL,
        operationID: String,
        next: @Sendable (HTTPRequest, HTTPBody?, URL) async throws -> (HTTPResponse, HTTPBody?)
    ) async throws -> (HTTPResponse, HTTPBody?) {
        if let mayLeave = Departure.mayLeave, await !mayLeave() { throw NotSentError() }
        return try await next(request, body, baseURL)
    }
}
