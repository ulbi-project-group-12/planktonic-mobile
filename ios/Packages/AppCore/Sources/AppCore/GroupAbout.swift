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

    /// The number of the last removal that a failed leave has answered for.
    private var settledRemovals = 0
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
    /// that lacks the group is no such word: it may be back in the next one. Nor is a removal from
    /// before a leave that failed: the reader is to see that it did.
    public var isGone: Bool { !leaving && directory.isRemoved(channelID, after: settledRemovals) }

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

    /// One POST, never repeated here. Leaving deletes the draft and the unsent messages, so it needs
    /// the server's word about this group; a list that lacks it is not enough.
    ///
    /// | The POST says | The group was removed meanwhile | Is the reader in it? |
    /// |---|---|---|
    /// | 204, `channel.not_found` | no | no |
    /// | another refusal | no | yes |
    /// | any of these | yes: the reader can be back since | ask for the group |
    /// | nothing clear (another 404, 408, 5xx, network) | either | ask for the group |
    ///
    /// | In the group? | Then |
    /// |---|---|
    /// | yes | failed, everything stays |
    /// | no | the group goes from the device, left |
    /// | unclear, but removed here and not listed since | left: the removal has deleted everything |
    /// | unclear otherwise | failed, everything stays for another try |
    public func leave(closing navigation: AppNavigation) async {
        guard !leaving, !left else { return }
        leaving = true
        defer { leaving = false }
        leaveFailed = false
        let removal = directory.lastRemoval(of: channelID)
        var inGroup = await isInGroupAfterLeave()
        if inGroup == nil || directory.lastRemoval(of: channelID) != removal { inGroup = await isInGroup() }
        guard directory.isSameSignIn(ticket) else { return }
        // While the group counts as removed nothing can be written in it.
        guard inGroup == false || (inGroup == nil && directory.isRemoved(channelID)) else {
            settledRemovals = directory.removalCount
            leaveFailed = true
            return
        }
        left = true
        if navigation.channelID?.caseInsensitiveCompare(channelID) == .orderedSame {
            navigation.channelID = nil
        }
        await directory.leftConversation(channelID)
    }

    /// Sends the leave; nil without a clear answer.
    private func isInGroupAfterLeave() async -> Bool? {
        do {
            _ = try await ticket.client.channelLeave(path: .init(slug: ticket.slug, channelId: channelID)).noContent
            return false
        } catch {
            if Self.isChannelNotFound(error) { return false }
            // 408 is a proxy giving up on the answer, not a refusal.
            guard let status = error.apiError?.status, (400..<500).contains(status), ![404, 408].contains(status)
            else { return nil }
            return true
        }
    }

    /// What the server says of the group itself; nil without a clear answer. An answer that a removal
    /// overtook may be older than it, or than the reader's return: it is asked for once more.
    private func isInGroup() async -> Bool? {
        for _ in 0..<2 {
            let removal = directory.lastRemoval(of: channelID)
            let inGroup: Bool?
            do {
                _ = try await ticket.client.channelGetById(path: .init(slug: ticket.slug, channelId: channelID)).ok
                inGroup = true
            } catch {
                inGroup = Self.isChannelNotFound(error) ? false : nil
            }
            if directory.lastRemoval(of: channelID) == removal { return inGroup }
        }
        return nil
    }

    private static func isChannelNotFound(_ error: any Error) -> Bool {
        let api = error.apiError
        return api?.status == 404 && api?.code == "channel.not_found"
    }
}
