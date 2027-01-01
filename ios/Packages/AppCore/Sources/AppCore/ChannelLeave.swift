import APIClient
import Foundation
import Observation

/// Leaving a group conversation (UL-624) or a private channel (UL-620), from its "About channel".
///
/// It goes to the workspace of [ticket], whatever is shown later, and only under that sign-in.
@MainActor
@Observable
public final class ChannelLeave {
    /// What the reader has not sent in the channel. Leaving deletes it, so the question says so (UL-939).
    public struct Unsent: Equatable, Sendable {
        let ids: Set<String>
        /// The draft and each file of the composer, each thread's draft, each open edit: one key for each.
        /// More text in one of them changes nothing here.
        let items: Set<String>
        /// A stored draft of the channel could not be read: nobody knows what it says.
        public let unread: Bool

        public var draft: Bool { !items.isEmpty }

        public var messages: Int { ids.count }
        public var isEmpty: Bool { ids.isEmpty && items.isEmpty && !unread }

        /// Whether [told] named all of it.
        func isCovered(by told: Unsent) -> Bool {
            ids.isSubset(of: told.ids) && items.isSubset(of: told.items) && (!unread || told.unread)
        }
    }

    public let channelID: String
    public private(set) var leaving = false
    public private(set) var leaveFailed = false
    /// Nothing was asked for: this came to be unsent after the question had opened without it.
    public private(set) var unsentSince: Unsent?
    /// The reader is out: the screen closes.
    public private(set) var left = false

    private let directory: ChannelDirectory
    private let ticket: ChannelDirectory.RequestTicket

    init(directory: ChannelDirectory, ticket: ChannelDirectory.RequestTicket, channelID: String) {
        (self.directory, self.ticket, self.channelID) = (directory, ticket, channelID)
    }

    /// The channel went without this screen asking for it (`channel:removed`, another device). A list
    /// that lacks it is no such word: it may be back in the next one.
    public var isGone: Bool { !leaving && directory.isRemoved(channelID) }

    /// As of now: read when the question is asked.
    public func unsent() -> Unsent { directory.unsent(in: channelID) }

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
    /// was written after the removal stays, in the open channel (UL-988, as on Android), also after a workspace switch
    /// (UL-1084).
    func leave(closing navigation: AppNavigation) async {
        guard !leaving, !left else { return }
        // Nothing is asked for: Retry asks the question anew, with what is unsent.
        guard directory.knowsUnsent || !directory.isSameSignIn(ticket) else { return leaveFailed = true }
        leaving = true
        defer { leaving = false }
        leaveFailed = false
        unsentSince = nil
        let began = SavedOrder.next()
        let queue = directory.leaveBegan(channelID, ticket, at: began)
        let hold = directory.holdRefusals(of: channelID, ticket)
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
        queue?.leaveEnded(
            channelID, at: began, isLeft: post.accepted && inGroup != true, readableAt: inGroup == true ? readAt : nil)
        let refusedAt = directory.endHold(hold, of: channelID)
        guard directory.isSameSignIn(ticket) else { return }
        // From the last answer to the deletion nothing is awaited.
        let isOut = inGroup == false && directory.membership(of: channelID) == asked
            // "Not found" is no word about the group when the whole workspace is refused.
            && (post.accepted || !directory.isInRefusedWorkspace(channelID))
        guard isOut || (inGroup != true && isPlainLeave) else {
            if let refusedAt { directory.noteRefused(channelID, askedAt: refusedAt) }
            leaveFailed = true
            directory.lostChannels.askLater(about: channelID.lowercased())
            return
        }
        left = true
        if !post.accepted, directory.hasOnlyNewer(channelID), !unsent().isEmpty {
            queue?.foundRemoval(channelID)
            directory.lostChannels.noteKnown(channelID.lowercased())
            // After a workspace switch nothing else has closed the channel.
            if let refusedAt { directory.noteRefused(channelID, askedAt: refusedAt) }
            return await directory.reload()
        }
        // The question named what was there at the press. Without a 204 the channel was lost, whoever did it.
        directory.leftChannel(channelID, pressedAt: post.accepted ? began : nil)
        if navigation.channelID?.caseInsensitiveCompare(channelID) == .orderedSame {
            navigation.channelID = nil
        }
        await directory.reload()
    }

    /// Kept by the directory until the end of the leave.
    private func keepRefusal(askedAt moment: Int) {
        if directory.isSameSignIn(ticket) { directory.noteRefused(channelID, askedAt: moment) }
    }

    /// Sends the leave; `inGroup` is nil without a clear answer, `accepted` says that it was a 204.
    private func isInGroupAfterLeave() async -> (accepted: Bool, inGroup: Bool?) {
        let askedAt = SavedOrder.next()
        do {
            _ = try await ticket.client.channelLeave(path: .init(slug: ticket.slug, channelId: channelID)).noContent
            return (true, false)
        } catch {
            if MessageFeed.saysChannelNotFound(error) {
                keepRefusal(askedAt: askedAt)
                return (false, false)
            }
            // 408 is a proxy giving up on the answer, not a refusal.
            guard let status = error.apiError?.status, (400..<500).contains(status), ![404, 408].contains(status)
            else { return (false, nil) }
            return (false, true)
        }
    }

    /// What the server says of the group itself; nil without a clear answer.
    private func isInGroup() async -> Bool? {
        let askedAt = SavedOrder.next()
        do {
            _ = try await ticket.client.channelGetById(path: .init(slug: ticket.slug, channelId: channelID)).ok
            // One that another request heard since is not taken back.
            if directory.isSameSignIn(ticket) { directory.dropHeldRefusal(of: channelID, before: askedAt) }
            return true
        } catch {
            guard MessageFeed.saysChannelNotFound(error) else { return nil }
            keepRefusal(askedAt: askedAt)
            return false
        }
    }
}
