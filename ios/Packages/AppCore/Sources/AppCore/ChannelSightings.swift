import Foundation
import HTTPTypes
import OpenAPIRuntime

/// How often the server has let the user into each channel. A leave tells by it that they may be back
/// (UL-624). Every such answer is noted the moment it arrives, whoever asked, whenever they did, and
/// whatever becomes of it later:
/// - a success inside the channel, a leave's own question too: `ChannelSightingsMiddleware`;
/// - a list that has it, also when the rest of the load fails: `ChannelDirectory.load`, unless the load no longer
///   waited for it (`RestOfLists`);
/// - a conversation opened or made with it: `NewConversation`;
/// - a found or a saved message of it: `MessageSearch`, `SavedMessagesList`;
/// - an upload link for it: `AttachmentUploads`;
/// - an invitation to a workspace accepted, for every channel, as the answer names none: `WorkspaceStore`;
/// - a live event from inside it: `RealtimeStore`.
///
/// `notices` are apart: events that go to readers, but only say that something around the channel changed.
/// The app's own leave can cause one, so a leave does not count them. `LostChannels` does: at worst it
/// asks once more.
@MainActor
final class ChannelSightings {
    private var counts: [String: Int] = [:]
    private var everywhere = 0
    private var changes: [String: Int] = [:]
    private var projectsJoined = 0
    /// Of `SavedOrder`: when the newest list or read that had each channel was asked for.
    private var reads: [String: Int] = [:]

    nonisolated init() {}

    func count(in channelID: String) -> Int { (counts[channelID.lowercased()] ?? 0) + everywhere }

    func note(_ channelIDs: [String]) {
        for id in channelIDs { counts[id.lowercased(), default: 0] += 1 }
    }

    /// Lists, and every successful GET inside a channel, asked for at [moment]. Not a write or an event: only a read tells
    /// that a removal heard before it is over (UL-1084).
    func noteRead(_ channelIDs: [String], askedAt moment: Int) {
        for id in channelIDs.map({ $0.lowercased() }) { reads[id] = max(reads[id] ?? 0, moment) }
    }

    /// The server let a request inside the channel in; [moment]: it was a read, asked for then. One turn of the main actor
    /// for both, as whoever asked waits for it.
    func noteAnswer(in channelID: String, askedAt moment: Int?) {
        note([channelID])
        if let moment { noteRead([channelID], askedAt: moment) }
    }

    /// 0: there is none.
    func lastRead(of channelID: String) -> Int { reads[channelID.lowercased()] ?? 0 }

    func noteEverywhere() { everywhere += 1 }

    func notices(in channelID: String) -> Int { (changes[channelID.lowercased()] ?? 0) + projectsJoined }

    func noteChange(_ channelID: String) { changes[channelID.lowercased(), default: 0] += 1 }

    /// The reader came into a project, whose channels the event does not name.
    func noteProjectJoined() { projectsJoined += 1 }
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
        guard let id = Self.channelID(in: request.path) else { return try await next(request, body, baseURL) }
        // Before it goes out: the server may answer from any moment after this one. Only a read needs it.
        let askedAt = request.method == .get ? SavedOrder.next() : nil
        let answer = try await next(request, body, baseURL)
        if (200..<300).contains(answer.0.status.code) { await sightings.noteAnswer(in: id, askedAt: askedAt) }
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
