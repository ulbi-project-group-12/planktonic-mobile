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

    /// One POST, never repeated here. Leaving deletes the draft and the unsent messages, so it needs
    /// the server's word about this group; a list that lacks it is not enough. That word counts only for
    /// the `ChannelDirectory.Membership` it was asked about: the reader can be back since, and have written.
    ///
    /// | The POST says | Membership changed since | Is the reader in the group? |
    /// |---|---|---|
    /// | 204, `channel.not_found` | no | no |
    /// | another refusal | no | yes |
    /// | any of these | yes | ask for the group |
    /// | nothing clear (another 404, 408, 5xx, network) | either | ask for the group |
    ///
    /// | In the group? | Then |
    /// |---|---|
    /// | yes | failed, everything stays |
    /// | no, and the membership is still the same | the group goes from the device, left |
    /// | no at some point, removed here since and not listed again | left, nothing more is deleted |
    /// | otherwise | failed, for another try |
    public func leave(closing navigation: AppNavigation) async {
        guard !leaving, !left else { return }
        leaving = true
        defer { leaving = false }
        leaveFailed = false
        var asked = directory.membership(of: channelID)
        var inGroup = await isInGroupAfterLeave()
        var wasOut = inGroup == false
        // Once for an answer that is not clear, and once more for one that a change overtook.
        var checks = 0
        while checks < 2, directory.membership(of: channelID) != asked || (checks == 0 && inGroup == nil) {
            checks += 1
            asked = directory.membership(of: channelID)
            inGroup = await isInGroup()
            wasOut = wasOut || inGroup == false
        }
        guard directory.isSameSignIn(ticket) else { return }
        // From the last answer to the deletion nothing is awaited.
        if inGroup == false, directory.leftConversation(channelID, asked: asked) {
            left = true
        } else if inGroup != true, wasOut, directory.isRemoved(channelID) {
            directory.dropRow(channelID)
            left = true
        }
        guard left else {
            leaveFailed = true
            return
        }
        if navigation.channelID?.caseInsensitiveCompare(channelID) == .orderedSame {
            navigation.channelID = nil
        }
        await directory.reload()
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

    /// What the server says of the group itself; nil without a clear answer.
    private func isInGroup() async -> Bool? {
        do {
            _ = try await ticket.client.channelGetById(path: .init(slug: ticket.slug, channelId: channelID)).ok
            return true
        } catch {
            return Self.isChannelNotFound(error) ? false : nil
        }
    }

    private static func isChannelNotFound(_ error: any Error) -> Bool {
        let api = error.apiError
        return api?.status == 404 && api?.code == "channel.not_found"
    }
}
