import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

let accountPassword = "correct horse"
let appCode = "123456"
let letterCode = "654321"

/// An error answer of the server.
struct Refusal: Error {
    let status: Int
    var code: String?
    var retryAfter: Int?

    init(_ status: Int, _ code: String? = nil, retryAfter: Int? = nil) {
        (self.status, self.code, self.retryAfter) = (status, code, retryAfter)
    }

    static let reauthentication = Refusal(403, "auth.reauth_required")
}

/// Waits for [condition], and fails instead of hanging when it never comes.
@MainActor
func untilTrue(_ location: SourceLocation = #_sourceLocation, _ condition: @MainActor () async -> Bool) async {
    for _ in 0..<2_000 {
        if await condition() { return }
        try? await Task.sleep(for: .milliseconds(2))
    }
    Issue.record("never came", sourceLocation: location)
}

extension Task where Failure == Never {
    /// Its value, or a failed test instead of one that never ends.
    func end(_ location: SourceLocation = #_sourceLocation) async -> Success {
        let limit = Task<Void, Never> {
            guard (try? await Task<Never, Never>.sleep(for: .seconds(10))) != nil else { return }
            Issue.record("never ended", sourceLocation: location)
            cancel()
        }
        defer { limit.cancel() }
        return await value
    }
}

/// The account of [name] as the server has it, with the rules of two-factor.service.ts and reauth.service.ts.
/// `before` runs before a request has its effect, `after` between the effect and the answer; both get the
/// request's name.
actor SecurityServer: ClientTransport {
    typealias Hook = @Sendable (_ request: String) async throws -> Void

    let name: String
    private(set) var enabled = false
    private(set) var codes: [String] = []
    private(set) var pending: String?
    private var hasPassword = true
    private var isAdmin = false
    /// The re-authentication window is open.
    private var recent = false
    private var letters = 0
    private(set) var requests: [String] = []
    private var before: Hook = { _ in }
    private var after: Hook = { _ in }
    private var made = 0

    init(_ name: String = "ada") { self.name = name }

    func sent(_ request: String) -> Int { requests.count { $0 == request } }
    var changes: Int { requests.count { ["setup", "confirm", "disable", "codes"].contains($0) } }

    func set(enabled: Bool? = nil, recent: Bool? = nil, hasPassword: Bool? = nil, isAdmin: Bool? = nil) {
        if let enabled {
            self.enabled = enabled
            codes = []
            pending = nil
        }
        self.recent = recent ?? self.recent
        self.hasPassword = hasPassword ?? self.hasPassword
        self.isAdmin = isAdmin ?? self.isAdmin
    }

    func hook(before: @escaping Hook = { _ in }, after: @escaping Hook = { _ in }) {
        self.before = before
        self.after = after
    }

    /// The answer of [request] is lost, after its effect or before it.
    func lose(_ request: String, done: Bool) {
        let lost: Hook = { if $0 == request { throw URLError(.timedOut) } }
        if done { hook(after: lost) } else { hook(before: lost) }
    }

    func turnOn() {
        enabled = true
        pending = nil
        newCodes()
    }

    private func newCodes() {
        made += 1
        codes = (0..<10).map { "\(name.uppercased())-\(made)X\($0)2" }
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        var sent: [String: Any] = [:]
        if let body {
            let data = try await Data(collecting: body, upTo: 1 << 20)
            sent = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
        }
        let proof = (password: sent["password"] as? String, code: sent["code"] as? String)
        do {
            let request = "\(request.method.rawValue) \(request.path ?? "")"
            let answer = try await answer(request, proof)
            return Self.response(200, answer)
        } catch let refusal as Refusal {
            var json: [String: Any] = ["statusCode": refusal.status, "message": "x"]
            json["code"] = refusal.code
            json["retryAfterSeconds"] = refusal.retryAfter
            return Self.response(refusal.status, json)
        }
    }

    private static func response(_ status: Int, _ json: [String: Any]) -> (HTTPResponse, HTTPBody?) {
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody((try? JSONSerialization.data(withJSONObject: json)) ?? Data()))
    }

    private func answer(_ route: String, _ proof: (password: String?, code: String?)) async throws -> [String: Any] {
        let names = [
            "GET /api/auth/two-factor": "status", "POST /api/auth/two-factor/setup": "setup",
            "POST /api/auth/two-factor/confirm": "confirm", "POST /api/auth/two-factor/disable": "disable",
            "POST /api/auth/two-factor/recovery-codes": "codes", "GET /api/auth/reauth": "method",
            "POST /api/auth/reauth": "proof", "POST /api/auth/reauth/code": "letter",
        ]
        guard let request = names[route] else { throw Refusal(404, "resource.not_found") }
        requests.append(request)
        try await before(request)
        let answer = try effect(request, proof)
        // As JSON text, so that nothing but a value crosses the wait.
        let data = try JSONSerialization.data(withJSONObject: answer)
        try await after(request)
        return try JSONSerialization.jsonObject(with: data) as? [String: Any] ?? [:]
    }

    private func effect(_ request: String, _ proof: (password: String?, code: String?)) throws -> [String: Any] {
        let inTenMinutes = "2026-12-30T10:10:00.000Z"
        let method = hasPassword ? "password" : "email_code"
        switch request {
        case "status": return ["enabled": enabled, "recoveryCodesRemaining": codes.count]
        case "setup":
            if !hasPassword { throw Refusal(409, "auth.two_factor_password_required") }
            if enabled { throw Refusal(409, "auth.two_factor_already_enabled") }
            if !recent { throw Refusal.reauthentication }
            made += 1
            let secret = "\(name.uppercased())SECRET\(made)"
            pending = secret
            return [
                "secret": secret, "otpauthUrl": "otpauth://totp/Chat:\(name)%40example.com?secret=\(secret)&issuer=Chat",
            ]
        case "confirm":
            if !recent { throw Refusal.reauthentication }
            if enabled { throw Refusal(409, "auth.two_factor_already_enabled") }
            if pending == nil { throw Refusal(409, "auth.two_factor_setup_not_started") }
            if proof.code != appCode { throw Refusal(403, "auth.two_factor_invalid") }
            turnOn()
            return ["recoveryCodes": codes]
        case "disable", "codes":
            if request == "disable", isAdmin { throw Refusal(409, "platform.two_factor_locked") }
            if !enabled { throw Refusal(409, "auth.two_factor_not_enabled") }
            if proof.password != accountPassword { throw Refusal(403, "auth.invalid_credentials") }
            if proof.code != appCode, !codes.contains(proof.code ?? "") { throw Refusal(403, "auth.two_factor_invalid") }
            if request == "codes" {
                newCodes()
                return ["recoveryCodes": codes]
            }
            (enabled, codes) = (false, [])
            return [:]
        case "method": return ["expiresAt": recent ? inTenMinutes as Any : NSNull(), "method": method]
        case "proof":
            guard let given = hasPassword ? proof.password : proof.code else {
                throw Refusal(409, "auth.reauth_method_unavailable")
            }
            guard given == (hasPassword ? accountPassword : letterCode), hasPassword || letters > 0 else {
                throw Refusal(403, "auth.reauth_invalid")
            }
            (recent, letters) = (true, 0)
            return ["expiresAt": inTenMinutes, "method": method]
        default:
            if hasPassword { throw Refusal(409, "auth.reauth_method_unavailable") }
            letters += 1
            return ["expiresAt": inTenMinutes, "resendAfterSeconds": 60]
        }
    }
}
