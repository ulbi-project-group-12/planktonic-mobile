import Foundation
import HTTPTypes
import OpenAPIRuntime

/// An error answer of the api, read once for every route: the status and the fields of the error
/// body (packages/contracts/src/errors) that the app acts on.
public struct APIError: Error, Equatable, Sendable {
    /// 502 for a 403 or 404 without a `code`, see `init(status:body:retryAfterHeader:)`.
    public let status: Int
    /// The body's `code`, e.g. `auth.email_taken`.
    public let code: String?
    /// `code` of the first validation issue of a 400, e.g. `auth.password_too_short`.
    public let issueCode: String?
    /// The fields that the validation issues of a 400 name, e.g. `name`.
    let issuePaths: [String]
    /// Seconds to wait after a 429. The routes with their own limits send `retryAfterSeconds`, the
    /// general limit (`request.rate_limited`) sends `retryAfterMs`.
    public let retryAfterSeconds: Int?
    /// The wait as the server gave it, in seconds, unrounded and with no upper bound (UL-822): from
    /// the body, else the `Retry-After` header. nil without a positive one.
    public let retryAfter: Double?
    /// The second-factor ticket of `auth.two_factor_required`.
    public let twoFactorTicket: String?
    /// The whole body of a 409, which can carry the state it conflicts with (`task.version_conflict`).
    /// It has the user's texts: not for a log.
    let conflictBody: Data?

    public init(
        status: Int, code: String? = nil, issueCode: String? = nil, retryAfterSeconds: Int? = nil,
        twoFactorTicket: String? = nil, issuePaths: [String] = []
    ) {
        self.status = status
        self.code = code
        self.issueCode = issueCode
        self.issuePaths = issuePaths
        self.retryAfterSeconds = retryAfterSeconds
        retryAfter = retryAfterSeconds.map(Double.init)
        self.twoFactorTicket = twoFactorTicket
        conflictBody = nil
    }

    private init(status: Int, json: [String: Any], retryAfter: Double?, conflictBody: Data?) {
        self.status = status
        code = json["code"] as? String
        let issues = json["issues"] as? [[String: Any]] ?? []
        issueCode = issues.first?["code"] as? String
        issuePaths = issues.compactMap { $0["path"] as? String }
        retryAfterSeconds = retryAfter.flatMap(Self.believableSeconds)
        self.retryAfter = retryAfter
        twoFactorTicket = json["twoFactorTicket"] as? String
        self.conflictBody = conflictBody
    }

    /// Reads [body] leniently: any JSON object, any missing field. A body that is not JSON keeps
    /// only the status. [retryAfterHeader] is the `Retry-After` header, used when the body names no
    /// wait; only its seconds form is read, the one the api sends.
    ///
    /// Every error of our api has a code (UL-452). A 403 or 404 without one is from a proxy or a deploy, which knows nothing
    /// of the reader's access nor of what was made: it is a bad gateway, for every request alike.
    public init(status: Int, body: Data, retryAfterHeader: String? = nil) {
        let json = (try? JSONSerialization.jsonObject(with: body)) as? [String: Any] ?? [:]
        let header = retryAfterHeader.flatMap { Double($0.trimmingCharacters(in: .whitespaces)) }
        let wait = [Self.retryAfter(json), header].compactMap { $0 }.first { $0.isFinite && $0 > 0 }
        let isOfApi = (json["code"] as? String)?.isEmpty == false
        let status = [403, 404].contains(status) && !isOfApi ? 502 : status
        self.init(status: status, json: json, retryAfter: wait, conflictBody: status == 409 ? body : nil)
    }

    /// The longest window of the api's default limits. A server set to a longer one gets the text
    /// without a time.
    private static let maxRetryAfterSeconds = 24.0 * 60 * 60

    private static func retryAfter(_ json: [String: Any]) -> Double? {
        (json["retryAfterSeconds"] as? NSNumber)?.doubleValue
            ?? (json["retryAfterMs"] as? NSNumber).map({ $0.doubleValue / 1000 })
    }

    /// After a 429: the server's whole time, or a short pause when it named none.
    var limitedFor: Duration { retryAfter.map { .seconds(min(max($0, 0), 1e9)) } ?? .seconds(10) }

    /// Nil without a believable wait, as on Android.
    private static func believableSeconds(_ seconds: Double) -> Int? {
        let whole = seconds.rounded(.up)
        return (1...maxRetryAfterSeconds).contains(whole) ? Int(whole) : nil
    }
}

/// Turns every error answer (400–599) into an `APIError` thrown to the caller, before the generated
/// client decodes it. The generated schemas of error bodies are strict (a 401 of the login route
/// only describes a wrong password), so a valid answer they do not describe, such as
/// `auth.two_factor_required`, would otherwise fail as a decoding error. 426 passes through:
/// `AppHeadersMiddleware` reads it.
public struct APIErrorMiddleware: ClientMiddleware {
    /// Room for the 409 of a task with a full checklist: 100 items of 300 characters.
    static let maxBodyBytes = 512 * 1024

    public init() {}

    public func intercept(
        _ request: HTTPRequest,
        body: HTTPBody?,
        baseURL: URL,
        operationID: String,
        next: @Sendable (HTTPRequest, HTTPBody?, URL) async throws -> (HTTPResponse, HTTPBody?)
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let (response, responseBody) = try await next(request, body, baseURL)
        let status = response.status.code
        guard status >= 400, status != 426 else { return (response, responseBody) }
        var data = Data()
        if let responseBody {
            data = (try? await Data(collecting: responseBody, upTo: Self.maxBodyBytes)) ?? Data()
        }
        throw APIError(status: status, body: data, retryAfterHeader: response.headerFields[.retryAfter])
    }
}

extension Error {
    /// The api's error answer behind this error: thrown by `APIErrorMiddleware` and wrapped by the
    /// generated client in a `ClientError`.
    public var apiError: APIError? {
        if let error = self as? APIError { return error }
        return (self as? ClientError)?.underlyingError as? APIError
    }

    /// Whether the request never got an answer: no network, a timeout, the host unreachable.
    public var isOffline: Bool {
        let underlying = (self as? ClientError)?.underlyingError ?? self
        return underlying is URLError
    }

    /// Whether the request was held back because it may not leave any more (`Departure`).
    var isHeldBack: Bool { ((self as? ClientError)?.underlyingError ?? self) is NotSentError }

    /// Whether the server may have done what the request asked for: there was no clear answer.
    var mayHaveWorked: Bool {
        if neverLeft { return false }
        return apiError.map { !(400..<500).contains($0.status) || $0.status == 408 } ?? true
    }

    /// Whether the request cannot have reached the server: it was held back, or there was no connection to
    /// send it on.
    var neverLeft: Bool {
        if isHeldBack { return true }
        let underlying = (self as? ClientError)?.underlyingError ?? self
        switch (underlying as? URLError)?.code {
        case .notConnectedToInternet?, .cannotFindHost?, .dnsLookupFailed?, .cannotConnectToHost?: return true
        default: return false
        }
    }
}
