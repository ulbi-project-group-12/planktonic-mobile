import APIClient
import Foundation
import Observation

/// The address of an invitation to a private channel, as the web's `routes.channelInvite`. The server
/// tells nobody about an invitation: whoever invites sends this link.
public enum ChannelInviteLink {
    /// What JavaScript's `encodeURIComponent` leaves as it is.
    private static let plain = CharacterSet(
        charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()")

    /// [site] is the app's own address: the api and the web app share it.
    public static func url(site: URL, slug: String, channelID: String, inviteID: String) -> URL? {
        guard var parts = URLComponents(url: site, resolvingAgainstBaseURL: false) else { return nil }
        let segments = ["channel-invite", slug, channelID, inviteID]
            .compactMap { $0.addingPercentEncoding(withAllowedCharacters: plain) }
        parts.percentEncodedPath = "/" + segments.joined(separator: "/")
        return parts.url
    }
}

/// "About channel" of a project's channel (UL-620): who is in it and, in a private one, the invitations of
/// its admins, removing a member and leaving.
///
/// The server's flags decide what is offered, never a role. A refusal takes away at once what it was about,
/// and only an answer asked for later brings it back. An answer asked for before a change or a refusal is
/// dropped and asked for again.
///
/// It belongs to the sign-in and the workspace it was opened in; after that nothing is sent or shown. Only a
/// leave that is out goes on, as for a group.
@MainActor
@Observable
public final class ChannelAbout: Identifiable {
    public struct Member: Identifiable, Equatable, Sendable {
        public let id: String
        public let name: String
        public let isAdmin: Bool
        public fileprivate(set) var canRemove: Bool
    }

    public struct Candidate: Identifiable, Equatable, Sendable {
        public let id: String
        public let name: String
    }

    public struct Invitation: Identifiable, Equatable, Sendable {
        public let id: String
        public let recipientID: String
        public let recipientName: String
        public let expiresAt: Date
    }

    public enum Action: Equatable, Sendable { case invite, revoke, remove }

    /// What is out: [id] is the person's for an invitation or a removal, else the invitation's.
    public struct Work: Equatable, Sendable {
        public let action: Action
        public let id: String
    }

    public enum Reason: Equatable, Sendable {
        case failed, offline, rateLimited
        /// The reader is no admin of the channel, or it is archived.
        case notAllowed
        case alreadyMember
        /// The person chosen is no member of the project any more.
        case recipientGone
        /// No answer, and the lists do not tell either: it may have been done.
        case unclear
    }

    public struct Failure: Equatable, Sendable {
        public let action: Action
        public let reason: Reason
    }

    public let channelID: String
    public let isPrivate: Bool
    /// Nil until they are read, and while the channel is refused.
    public private(set) var members: [Member]?
    /// Whom the reader may invite. Nil without the right.
    public private(set) var candidates: [Candidate]?
    /// Nil without the right to see them, and until they are read.
    public private(set) var invitations: [Invitation]?
    /// The last read failed. What was read before stays on screen.
    public private(set) var loadFailed = false
    public private(set) var invitationsFailed = false
    /// The server refused the channel: nothing of it shows until a later read succeeds.
    public private(set) var isRefused = false
    /// One change at a time.
    public private(set) var working: Work?
    public private(set) var failure: Failure?
    /// The invitation just made, for its link.
    public private(set) var created: Invitation?
    /// An invitation could not be revoked, since this person has accepted it.
    public private(set) var joinedMeanwhile: String?
    /// Nil for a public channel, which nobody leaves: the server would answer "not found", and that means
    /// "you are out" and deletes what is unsent.
    public let exit: ChannelLeave?

    private let directory: ChannelDirectory
    private let ticket: ChannelDirectory.RequestTicket
    private let site: URL
    /// A change whose answer was lost; the next answers of the lists that know of it end this.
    private var doubt: Doubt?
    private struct Doubt {
        let work: Work
        let invitation: Invitation?
        /// `changes` when the answer was lost.
        let since: Int
    }
    /// An invitation that was gone when it was to be revoked: the next members say whether its person is in.
    private var gone: (invitation: Invitation, since: Int)?
    /// Counts the changes made here and the refusals: an answer asked for before one is out of date.
    private var changes = 0
    private var reading: Task<Void, Never>?
    /// Asked for while a read was out.
    private var readAgain = false
    /// `changes` as the newest answer of each list was asked for: tells whether a list knows of a change.
    private var membersAsOf = -1
    private var invitationsAsOf = -1

    /// Nil unless [channelID] is a listed channel of a project. [site]: see `ChannelInviteLink`.
    public init?(directory: ChannelDirectory, channelID: String, site: URL) {
        guard let ticket = directory.requestTicket(), let channel = directory.projectChannel(channelID)
        else { return nil }
        (self.directory, self.ticket, self.channelID, self.site) = (directory, ticket, channelID, site)
        isPrivate = channel.access == .private
        exit = isPrivate ? ChannelLeave(directory: directory, ticket: ticket, channelID: channelID) : nil
    }

    /// The reader is out of the channel, by this screen or otherwise: it closes.
    public var isOver: Bool { exit?.left == true || (exit?.leaving != true && directory.isRemoved(channelID)) }

    /// The screen reads again when this changes: something about the channel did, or events were missed.
    public var changesElsewhere: Int { directory.changeCount(of: channelID) }

    public func link(of invitationID: String) -> URL? {
        ChannelInviteLink.url(site: site, slug: ticket.slug, channelID: channelID, inviteID: invitationID)
    }

    /// Whether somebody has an invitation that waits.
    public func isInvited(_ personID: String) -> Bool { invitations?.contains { $0.recipientID == personID } == true }

    /// While a leave is out nothing is read: an answer from inside the channel would count as a return.
    private var isLive: Bool {
        directory.isCurrent(ticket) && !directory.isRemoved(channelID) && exit?.left != true && exit?.leaving != true
    }

    // MARK: Reading

    /// One read at a time; asked for during one, there is one more after it.
    public func load() async {
        if let reading {
            readAgain = true
            return await reading.value
        }
        let task = Task { await readAll() }
        reading = task
        await task.value
    }

    private func readAll() async {
        defer { reading = nil }
        var refusedOnce = false
        repeat {
            readAgain = false
            let refused = await read()
            // The rights went between the two answers: who is what now is asked for once more.
            if refused, !refusedOnce {
                refusedOnce = true
                readAgain = true
            }
        } while readAgain && isLive
        settleDoubt()
        if let gone, isLive, !isRefused, membersAsOf >= gone.since {
            self.gone = nil
            noteJoined(gone.invitation)
        }
    }

    /// True when the invitations were refused after the members had said that they are the reader's to see.
    private func read() async -> Bool {
        guard isLive else { return false }
        let path = (slug: ticket.slug, channel: channelID)
        var asked = changes
        // After a refusal the members wait for the invitations: those can be refused with the channel again.
        var waiting: (() -> Void)?
        do {
            let roster = try await ticket.client.channelListMembers(
                path: .init(slug: path.slug, channelId: path.channel)
            ).ok.body.json
            guard isUpToDate(asked) else { return false }
            let show = { [self, asked] in
                (loadFailed, isRefused) = (false, false)
                membersAsOf = asked
                members = roster.members.map {
                    Member(id: $0.userId, name: $0.name, isAdmin: $0.role == "ADMIN", canRemove: $0.canRemove)
                }
                candidates = roster.canInvite
                    ? roster.inviteCandidates.map { Candidate(id: $0.userId, name: $0.name) } : nil
            }
            if isRefused, roster.canInvite { waiting = show } else { show() }
        } catch {
            guard isUpToDate(asked) else { return false }
            if [403, 404].contains(error.apiError?.status) { refuse() } else { loadFailed = true }
            return false
        }
        guard candidates != nil || waiting != nil else {
            (invitations, created, invitationsFailed) = (nil, nil, false)
            return false
        }
        asked = changes
        do {
            let list = try await ticket.client.channelListInvites(
                path: .init(slug: path.slug, channelId: path.channel)
            ).ok.body.json
            guard isUpToDate(asked) else { return false }
            waiting?()
            invitationsFailed = false
            invitationsAsOf = asked
            invitations = list.map {
                Invitation(
                    id: $0.id, recipientID: $0.recipientId, recipientName: $0.recipientName, expiresAt: $0.expiresAt)
            }
            // Accepted, or revoked elsewhere: its link is no use.
            if let made = created, !list.contains(where: { $0.id == made.id }) { created = nil }
        } catch {
            guard isUpToDate(asked) else { return false }
            if error.apiError?.status != 404 { waiting?() }
            switch error.apiError?.status {
            case 403:
                dropRights()
                return true
            case 404: refuse()
            default: invitationsFailed = true
            }
        }
        return false
    }

    /// False drops the answer. What was changed meanwhile is asked for again by whoever changed it.
    private func isUpToDate(_ asked: Int) -> Bool { isLive && asked == changes }

    /// The reader is no admin now.
    private func dropRights() {
        changes += 1
        (candidates, invitations, created, invitationsFailed) = (nil, nil, nil, false)
        members = members?.map { member in
            var member = member
            member.canRemove = false
            return member
        }
    }

    /// The channel is not the reader's. What is unsent there stays until the server has said so of the
    /// channel itself: the lists are read, and `LostChannels` asks about one that is gone from them.
    private func refuse() {
        let isNews = !isRefused
        dropRights()
        (members, isRefused, loadFailed, joinedMeanwhile) = (nil, true, false, nil)
        // Once, or the lists and this screen would ask for each other without end.
        if isNews { Task { [directory] in await directory.reload() } }
    }

    // MARK: Changing

    /// Asks once. The server gives the invitation that is there already, so another press makes no second one.
    public func invite(_ personID: String) async {
        guard let person = candidates?.first(where: { $0.id == personID }) else { return }
        let asked = changes
        await perform(Work(action: .invite, id: personID)) { [self] in
            let answer = try await ticket.client.channelCreateInvite(
                path: .init(slug: ticket.slug, channelId: channelID), body: .json(.init(recipientId: personID))
            ).created.body.json
            // The rights went meanwhile: the link is shown again only by lists that are read later.
            guard isUpToDate(asked) else { return }
            created = Invitation(
                id: answer.id, recipientID: personID, recipientName: person.name, expiresAt: answer.expiresAt)
        }
    }

    public func revoke(_ invitationID: String) async {
        guard let invitation = invitations?.first(where: { $0.id == invitationID }) else { return }
        await perform(Work(action: .revoke, id: invitationID), of: invitation) { [self] in
            _ = try await ticket.client.channelRevokeInvite(
                path: .init(slug: ticket.slug, channelId: channelID, inviteId: invitationID)
            ).noContent
        }
    }

    public func remove(_ personID: String) async {
        guard members?.contains(where: { $0.id == personID && $0.canRemove }) == true else { return }
        await perform(Work(action: .remove, id: personID)) { [self] in
            _ = try await ticket.client.channelRemoveMember(
                path: .init(slug: ticket.slug, channelId: channelID, userId: personID)
            ).noContent
        }
    }

    /// [invitation] is the one being revoked.
    private func perform(
        _ work: Work, of invitation: Invitation? = nil, _ request: () async throws -> Void
    ) async {
        guard isLive, working == nil else { return }
        working = work
        defer { working = nil }
        (failure, created, joinedMeanwhile, doubt, gone) = (nil, nil, nil, nil, nil)
        do {
            try await request()
            guard isLive else { return }
            done(work)
            await readAfterChange()
        } catch {
            guard isLive else { return }
            await failed(error, work, of: invitation)
        }
    }

    /// The invitation is gone without the server's "revoked": the person may have accepted it before that.
    private func noteJoined(_ invitation: Invitation?) {
        guard let invitation, members?.contains(where: { $0.id == invitation.recipientID }) == true else { return }
        joinedMeanwhile = invitation.recipientName
    }

    /// Takes the row away before the lists are read.
    private func done(_ work: Work) {
        switch work.action {
        case .invite: break
        case .revoke: invitations?.removeAll { $0.id == work.id }
        case .remove: members?.removeAll { $0.id == work.id }
        }
    }

    private func readAfterChange() async {
        changes += 1
        await load()
    }

    private func failed(_ error: any Error, _ work: Work, of invitation: Invitation?) async {
        func fail(_ reason: Reason) { failure = Failure(action: work.action, reason: reason) }
        let (status, code) = (error.apiError?.status, error.apiError?.code)
        switch (status, code) {
        case (404, "channel.not_found"): refuse()
        case (404, "invite.not_found") where work.action == .revoke,
            (404, "channel.member_not_found") where work.action == .remove:
            // Gone already, which is what was asked for.
            done(work)
            if let invitation { gone = (invitation, changes + 1) }
            await readAfterChange()
        case (404, "channel.invite_recipient_not_found"):
            fail(.recipientGone)
            await readAfterChange()
        case (409, "channel.invite_already_member"):
            fail(.alreadyMember)
            await readAfterChange()
        case (403, _):
            dropRights()
            fail(.notAllowed)
            await load()
        case (429, _): fail(.rateLimited)
        case (.some(400..<500), _) where status != 408:
            fail(.failed)
            await readAfterChange()
        default:
            if error.neverLeft { return fail(.offline) }
            changes += 1
            doubt = Doubt(work: work, invitation: invitation, since: changes)
            fail(.unclear)
            await load()
        }
    }

    /// The lists say whether a change without an answer was made, once they were asked for after it.
    private func settleDoubt() {
        guard let doubt, isLive, !isRefused else { return }
        let work = doubt.work
        guard (work.action == .remove ? membersAsOf : invitationsAsOf) >= doubt.since else { return }
        self.doubt = nil
        failure = nil
        func isMember(_ id: String) -> Bool { members?.contains { $0.id == id } == true }
        switch work.action {
        case .invite:
            created = invitations?.first { $0.recipientID == work.id }
            if created == nil {
                failure = Failure(action: .invite, reason: isMember(work.id) ? .alreadyMember : .failed)
            }
        case .revoke:
            if invitations?.contains(where: { $0.id == work.id }) == true {
                failure = Failure(action: .revoke, reason: .failed)
            } else {
                noteJoined(doubt.invitation)
            }
        case .remove:
            if isMember(work.id) { failure = Failure(action: .remove, reason: .failed) }
        }
    }
}
