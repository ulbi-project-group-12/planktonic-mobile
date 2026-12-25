import Foundation
import HTTPTypes
import OpenAPIRuntime

/// How often the server has let the user into each channel. A leave tells by it that they may be back
/// (UL-624). Every such answer is noted the moment it arrives, whoever asked, whenever they did, and
/// whatever becomes of it later:
/// - a success inside the channel, a leave's own question too: `ChannelSightingsMiddleware`;
/// - a list that has it, also when the rest of the load fails: `ChannelDirectory.load`;
/// - a conversation opened or made with it: `NewConversation`;
/// - a found or a saved message of it: `MessageSearch`, `SavedMessagesList`;
/// - a live event of it: `RealtimeStore`.
@MainActor
final class ChannelSightings {
    private var counts: [String: Int] = [:]

    nonisolated init() {}

    func count(in channelID: String) -> Int { counts[channelID.lowercased()] ?? 0 }

    func note(_ channelIDs: [String]) {
        for id in channelIDs { counts[id.lowercased(), default: 0] += 1 }
    }
}

/// Notes every success of `/channels/:id/…` and `/workspaces/:slug/channels/:id…` but the leave itself,
/// before whoever asked goes on.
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
            await sightings.note([id])
        }
        return answer
    }

    static func channelID(in path: String?) -> String? {
        var parts = (path ?? "").prefix { $0 != "?" }.split(separator: "/")
        if parts.first == "api" { parts.removeFirst() }
        if parts.first == "workspaces" { parts = Array(parts.dropFirst(2)) }
        guard parts.count > 1, parts[0] == "channels", parts.last != "leave" else { return nil }
        return String(parts[1])
    }
}
