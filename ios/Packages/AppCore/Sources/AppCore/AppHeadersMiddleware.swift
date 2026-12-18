import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime

/// Adds the headers every native request carries (UL-493): `X-Client: ios` and `X-App-Version`.
/// The api answers a request without them as the web, and one with a malformed version with 400.
///
/// It also watches for `426` (`app.update_required`): any route can answer it once the minimum
/// version rises, so it is read here, in one place, and handed to `onUpdateRequired`. The response
/// still reaches the caller unchanged.
public struct AppHeadersMiddleware: ClientMiddleware {
    public static let clientHeader = HTTPField.Name("X-Client")!
    public static let versionHeader = HTTPField.Name("X-App-Version")!
    public static let clientValue = "ios"
    /// A 426 body is a few hundred bytes; anything bigger is not one.
    static let maxUpdateBodyBytes = 64 * 1024

    private let appVersion: AppVersion
    private let onUpdateRequired: @Sendable (UpdateRequirement) async -> Void

    public init(
        appVersion: AppVersion,
        onUpdateRequired: @escaping @Sendable (UpdateRequirement) async -> Void
    ) {
        self.appVersion = appVersion
        self.onUpdateRequired = onUpdateRequired
    }

    public func intercept(
        _ request: HTTPRequest,
        body: HTTPBody?,
        baseURL: URL,
        operationID: String,
        next: @Sendable (HTTPRequest, HTTPBody?, URL) async throws -> (HTTPResponse, HTTPBody?)
    ) async throws -> (HTTPResponse, HTTPBody?) {
        var request = request
        request.headerFields[Self.clientHeader] = Self.clientValue
        request.headerFields[Self.versionHeader] = appVersion.description
        let (response, responseBody) = try await next(request, body, baseURL)
        guard response.status.code == 426, let responseBody else { return (response, responseBody) }

        // A body too big to be a refusal is not one: the 426 still reaches the caller, never an
        // error. When its length is known up front it is passed on unread.
        if case .known(let length) = responseBody.length, length > Self.maxUpdateBodyBytes {
            return (response, responseBody)
        }
        var data = Data()
        for try await chunk in responseBody {
            data.append(contentsOf: chunk)
            // Only partly read, so it cannot be handed on whole: the caller gets the status alone.
            if data.count > Self.maxUpdateBodyBytes { return (response, nil) }
        }
        if let requirement = Self.requirement(from: data) {
            await onUpdateRequired(requirement)
        }
        return (response, HTTPBody(data))
    }

    /// The requirement in a 426 body, or nil when the body is not `app.update_required`.
    static func requirement(from data: Data) -> UpdateRequirement? {
        guard
            let body = try? JSONDecoder().decode(
                Components.Schemas.AppUpdateRequiredResponse.self, from: data),
            body.code == Components.Schemas.ErrorCode.app_updateRequired.rawValue
        else { return nil }
        return UpdateRequirement(minVersion: body.minVersion, storeURL: body.storeUrl)
    }
}
