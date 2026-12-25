import Foundation
import HTTPTypes
import OpenAPIRuntime

/// How often the server has let the user into each channel: it answered a request about it (its
/// details, messages, read mark, pins) or listed it. A leave tells by it that they may be back
/// (UL-624), so what was sent before the channel's last leave is not counted.
@MainActor
final class ChannelSightings {
    private var counts: [String: Int] = [:]
    /// Grows with each leave, of any channel.
    private(set) var leaves = 0
    /// `leaves` as the channel's last one began.
    private var lastLeaves: [String: Int] = [:]

    nonisolated init() {}

    func count(in channelID: String) -> Int { counts[channelID.lowercased()] ?? 0 }

    func leaveBegins(in channelID: String) {
        leaves += 1
        lastLeaves[channelID.lowercased()] = leaves
    }

    /// [sentAt]: `leaves` as the request went out.
    func note(_ channelID: String, sentAt: Int) {
        let id = channelID.lowercased()
        guard sentAt >= lastLeaves[id] ?? 0 else { return }
        counts[id, default: 0] += 1
    }
}

/// The question of a leave itself: its answer is read there, and is no sign. In a type of its own: in
/// one of the main actor Xcode 26 does not compile the macro.
enum LeaveQuestion {
    @TaskLocal static var isAsked = false
}

/// Notes every success under `/channels/:id/` and of `/workspaces/:slug/channels/:id`, before whoever
/// asked goes on. A leave itself is `…/channels/:id/leave` and is not noted.
struct ChannelSightingsMiddleware: ClientMiddleware {
    let sightings: ChannelSightings

    func intercept(
        _ request: HTTPRequest,
        body: HTTPBody?,
        baseURL: URL,
        operationID: String,
        next: @Sendable (HTTPRequest, HTTPBody?, URL) async throws -> (HTTPResponse, HTTPBody?)
    ) async throws -> (HTTPResponse, HTTPBody?) {
        guard !LeaveQuestion.isAsked, let id = Self.channelID(in: request.path) else {
            return try await next(request, body, baseURL)
        }
        let sentAt = await sightings.leaves
        let answer = try await next(request, body, baseURL)
        if (200..<300).contains(answer.0.status.code) { await sightings.note(id, sentAt: sentAt) }
        return answer
    }

    static func channelID(in path: String?) -> String? {
        var parts = (path ?? "").prefix { $0 != "?" }.split(separator: "/")
        if parts.first == "api" { parts.removeFirst() }
        if parts.count == 4, parts[0] == "workspaces", parts[2] == "channels" { return String(parts[3]) }
        return parts.count > 2 && parts[0] == "channels" ? String(parts[1]) : nil
    }
}
