import Foundation
import HTTPTypes
import OpenAPIRuntime

/// How often the server has let the user into each channel: it answered a request inside it (its
/// messages, read mark, pins) or listed it. A leave tells by it that they may be back (UL-624).
@MainActor
final class ChannelSightings {
    private var counts: [String: Int] = [:]

    nonisolated init() {}

    func count(in channelID: String) -> Int { counts[channelID.lowercased()] ?? 0 }

    func note(_ channelID: String) { counts[channelID.lowercased(), default: 0] += 1 }
}

/// Notes every success under `/channels/:id/`, before whoever asked goes on. The requests of a leave
/// are under `/workspaces/` and are not noted.
struct ChannelSightingsMiddleware: ClientMiddleware {
    let sightings: ChannelSightings

    func intercept(
        _ request: HTTPRequest,
        body: HTTPBody?,
        baseURL: URL,
        operationID: String,
        next: @Sendable (HTTPRequest, HTTPBody?, URL) async throws -> (HTTPResponse, HTTPBody?)
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let answer = try await next(request, body, baseURL)
        if (200..<300).contains(answer.0.status.code), let id = Self.channelID(in: request.path) {
            await sightings.note(id)
        }
        return answer
    }

    static func channelID(in path: String?) -> String? {
        var parts = (path ?? "").prefix { $0 != "?" }.split(separator: "/")
        if parts.first == "api" { parts.removeFirst() }
        return parts.count > 2 && parts[0] == "channels" ? String(parts[1]) : nil
    }
}
