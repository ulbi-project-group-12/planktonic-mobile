import APIClient
import Foundation
import Observation

/// "About channel" of a group conversation (UL-624): who else is in it, and leaving it.
///
/// Its requests go to the workspace the group was listed in when the screen opened, whatever is
/// shown later, and only under the sign-in of that moment.
@MainActor
@Observable
public final class GroupAbout: Identifiable {
    public struct Participant: Identifiable, Equatable, Sendable {
        public let id: String
        public let name: String
        /// False when gone from the workspace or deactivated.
        public let active: Bool
    }

    public let channelID: String
    /// Nil until they are read.
    public private(set) var participants: [Participant]?
    public private(set) var loadFailed = false
    public private(set) var leaving = false
    public private(set) var leaveFailed = false
    /// The reader is out: the screen closes.
    public private(set) var left = false

    private let directory: ChannelDirectory
    private let ticket: ChannelDirectory.RequestTicket

    /// Nil unless [channelID] is a listed group.
    public init?(directory: ChannelDirectory, channelID: String) {
        guard let ticket = directory.requestTicket(), directory.conversation(for: channelID)?.isGroup == true
        else { return nil }
        self.directory = directory
        self.ticket = ticket
        self.channelID = channelID
    }

    /// The group went without this screen asking for it (`channel:removed`, another device). A list
    /// that lacks the group is no such word: it may be back in the next one.
    public var isGone: Bool { !leaving && directory.isRemoved(channelID) }

    public func load() async {
        loadFailed = false
        do {
            let channel = try await ticket.client.channelGetById(
                path: .init(slug: ticket.slug, channelId: channelID)
            ).ok.body.json
            guard directory.isSameSignIn(ticket) else { return }
            participants = (channel.groupParticipants ?? [])
                .map { Participant(id: $0.userId, name: $0.name, active: $0.active) }
        } catch {
            guard directory.isSameSignIn(ticket) else { return }
            loadFailed = true
        }
    }

    /// One POST. The route is not idempotent: `channel.not_found` means the reader is out already,
    /// and without a clear answer the server is asked for the group itself. Any other 404 (a proxy's,
    /// say) is no clear answer.
    ///
    /// Leaving deletes the draft and the unsent messages, so it needs the server's word about this
    /// group: a list that lacks it is not enough.
    public func leave(closing navigation: AppNavigation) async {
        guard !leaving, !left else { return }
        leaving = true
        defer { leaving = false }
        leaveFailed = false
        var out: Bool
        let removals = directory.removalCount
        do {
            _ = try await ticket.client.channelLeave(path: .init(slug: ticket.slug, channelId: channelID)).noContent
            out = true
        } catch {
            let api = error.apiError
            switch api?.status {
            case 404? where api?.code == "channel.not_found" && directory.removalCount == removals: out = true
            // 408 is a proxy giving up on the answer, not a refusal.
            case let status? where ![404, 408].contains(status) && (400..<500).contains(status): out = false
            default: out = await isRefusedTheGroup()
            }
        }
        guard directory.isSameSignIn(ticket) else { return }
        // `channel:removed` can come before an answer that is lost.
        out = out || directory.isRemoved(channelID)
        guard out else {
            leaveFailed = true
            return
        }
        left = true
        if navigation.channelID?.caseInsensitiveCompare(channelID) == .orderedSame {
            navigation.channelID = nil
        }
        await directory.leftConversation(channelID)
    }

    /// The server says that the reader has no such channel. False without a clear answer: a Retry
    /// then asks again. No clear answer either when a removal came meanwhile: the reader can be back
    /// since, with new messages, and the answer be about the time between.
    private func isRefusedTheGroup() async -> Bool {
        let removals = directory.removalCount
        do {
            _ = try await ticket.client.channelGetById(path: .init(slug: ticket.slug, channelId: channelID)).ok
            return false
        } catch {
            let api = error.apiError
            return api?.status == 404 && api?.code == "channel.not_found" && directory.removalCount == removals
        }
    }
}
