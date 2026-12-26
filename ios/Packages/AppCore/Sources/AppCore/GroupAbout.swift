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

    /// What the reader has not sent in the group. Leaving deletes it, so the question says so (UL-939).
    public struct Unsent: Equatable, Sendable {
        let ids: Set<String>
        /// The draft and each file of the composer, each thread's draft, each open edit: one key for each.
        /// More text in one of them changes nothing here.
        let items: Set<String>

        public var draft: Bool { !items.isEmpty }

        public var messages: Int { ids.count }
        public var isEmpty: Bool { ids.isEmpty && items.isEmpty }

        /// Whether [told] named all of it.
        func isCovered(by told: Unsent) -> Bool { ids.isSubset(of: told.ids) && items.isSubset(of: told.items) }
    }

    public let channelID: String
    /// Nil until they are read.
    public private(set) var participants: [Participant]?
    public private(set) var loadFailed = false
    public private(set) var leaving = false
    public private(set) var leaveFailed = false
    /// Nothing was asked for: this came to be unsent after the question had opened without it.
    public private(set) var unsentSince: Unsent?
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

    /// As of now: read when the question is asked.
    public func unsent() -> Unsent { directory.unsent(in: channelID) }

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

    /// The reader's "Leave" under a question that named [told]. With more unsent by now nothing is
    /// asked for: `leaveFailed` with `unsentSince`, and the next question names it.
    public func leave(closing navigation: AppNavigation, told: Unsent) async {
        guard !leaving, !left else { return }
        let now = unsent()
        guard now.isCovered(by: told) else {
            unsentSince = now
            leaveFailed = true
            return
        }
        await leave(closing: navigation)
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
    /// | unclear, but the POST said 204 and only removals came since: its own event | the same, left |
    /// | otherwise | failed, for another try |
    ///
    /// An answer that a change overtook decides nothing, except that a "yes" always keeps everything.
    /// Whatever shows the reader in the group is a change too: see `ChannelSightings`.
    ///
    /// The leave is noted on the device before the POST (UL-945). Unless it ends with the group gone, or with a
    /// "yes" to a question asked meanwhile, the server is asked again later: see `LostChannels`.
    ///
    /// A removal heard before the end has taken what was there. Without a 204 the leave only found it, so what
    /// was written after the removal stays, in the open channel (UL-988, as on Android).
    func leave(closing navigation: AppNavigation) async {
        guard !leaving, !left else { return }
        // Nothing is asked for: Retry asks the question anew, with what is unsent.
        guard directory.knowsUnsent || !directory.isSameSignIn(ticket) else { return leaveFailed = true }
        leaving = true
        defer { leaving = false }
        leaveFailed = false
        unsentSince = nil
        let queue = directory.leaveBegan(channelID, ticket)
        var asked = directory.membership(of: channelID)
        let post = await isInGroupAfterLeave()
        var inGroup = post.inGroup
        // A 204, and no sign of a return since.
        var isPlainLeave = post.accepted && directory.membership(of: channelID).isOnlyRemoved(since: asked)
        // Once for an answer that is not clear, and once more for one that a change overtook.
        var checks = 0
        var readAt: Int?
        while checks < 2, directory.membership(of: channelID) != asked || (checks == 0 && inGroup == nil) {
            checks += 1
            asked = directory.membership(of: channelID)
            readAt = SavedOrder.next()
            inGroup = await isInGroup()
            // Nothing goes, whatever came since. The answer is itself a change, also for a leave of another window.
            if inGroup == true { break }
            isPlainLeave = isPlainLeave && directory.membership(of: channelID).isOnlyRemoved(since: asked)
        }
        queue?.leaveEnded(channelID, readableAt: inGroup == true ? readAt : nil)
        guard directory.isSameSignIn(ticket) else { return }
        // From the last answer to the deletion nothing is awaited.
        let isOut = inGroup == false && directory.membership(of: channelID) == asked
        guard isOut || (inGroup != true && isPlainLeave) else {
            leaveFailed = true
            directory.lostChannels.askLater(about: channelID.lowercased())
            return
        }
        left = true
        if !post.accepted, directory.isRemoved(channelID), !unsent().isEmpty {
            queue?.leaveFoundRemoval(channelID)
            return await directory.reload()
        }
        directory.leftConversation(channelID)
        if navigation.channelID?.caseInsensitiveCompare(channelID) == .orderedSame {
            navigation.channelID = nil
        }
        await directory.reload()
    }

    /// Sends the leave; `inGroup` is nil without a clear answer, `accepted` says that it was a 204.
    private func isInGroupAfterLeave() async -> (accepted: Bool, inGroup: Bool?) {
        do {
            _ = try await ticket.client.channelLeave(path: .init(slug: ticket.slug, channelId: channelID)).noContent
            return (true, false)
        } catch {
            if Self.isChannelNotFound(error) { return (false, false) }
            // 408 is a proxy giving up on the answer, not a refusal.
            guard let status = error.apiError?.status, (400..<500).contains(status), ![404, 408].contains(status)
            else { return (false, nil) }
            return (false, true)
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
