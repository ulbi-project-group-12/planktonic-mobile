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
        /// The same, and the reader may not see the invitations any more. Should the right come back, they tell.
        case hidden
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
    /// The last read failed. What was read before stays on screen, if it is confirmed and the socket is connected.
    public private(set) var loadFailed = false
    public private(set) var invitationsFailed = false
    /// The server refused the channel: nothing of it shows until a later read succeeds.
    public private(set) var isRefused = false
    /// The same, or its feed was refused.
    public var isUnavailable: Bool { isRefused || directory.isClosed(channelID) || (members != nil && needsRead) }
    /// The workspace is open again after a refusal, and who is in the channel has not been read since.
    public var needsRead: Bool { !directory.isRefused && !directory.maySpeak(askedAt: membersReadAt) }
    /// One change at a time.
    public private(set) var working: Work?
    public private(set) var failure: Failure?
    /// The invitation just made, for its link.
    public private(set) var created: Invitation?
    /// Invitations that could not be revoked, since these people had accepted them. Each stays while its person is
    /// in the channel, until the next change.
    public private(set) var joinedMeanwhile: [Invitation] = []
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
        /// `changes` when the answer was lost.
        let since: Int
    }
    /// Invitations that were gone when they were to be revoked, or whose revoking had no answer: the next
    /// members say once whose people are in. Another change does not end the wait.
    private var unsettled: [(invitation: Invitation, since: Int)] = []
    /// Counts the changes made here and the refusals: an answer asked for before one is out of date.
    private var changes = 0
    private var reading: Task<Void, Never>?
    /// Of `reading`. One that a connect has replaced ends with the one in its place.
    private var turn = 0
    /// The screen has read here.
    private var wasOpened = false
    @ObservationIgnored private var unconfirmedMembers = UnconfirmedRows()
    @ObservationIgnored private var unconfirmedInvitations = UnconfirmedRows()
    /// Asked for while a read was out.
    private var readAgain = false
    /// `changes` as the newest answer of each list was asked for: tells whether a list knows of a change.
    private var membersAsOf = -1
    /// When `members` were asked for.
    private var membersReadAt = 0
    private var invitationsAsOf = -1

    /// Who is in the channel is known, and the reader may invite nobody.
    public var mayNotInvite: Bool { members != nil && candidates == nil }

    /// Nil unless [channelID] is a listed channel of a project. [site]: see `ChannelInviteLink`.
    public init?(directory: ChannelDirectory, channelID: String, site: URL) {
        guard let ticket = directory.requestTicket(), let channel = directory.projectChannel(channelID)
        else { return nil }
        (self.directory, self.ticket, self.channelID, self.site) = (directory, ticket, channelID, site)
        isPrivate = channel.access == .private
        exit = isPrivate ? ChannelLeave(directory: directory, ticket: ticket, channelID: channelID) : nil
        directory.tellOfConnects(self)
    }

    /// The reader is out of the channel, by this screen or otherwise: it closes.
    public var isOver: Bool { exit?.left == true || (exit?.leaving != true && directory.isRemoved(channelID)) }

    /// The screen reads again when this changes: something about the channel did.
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
        wasOpened = true
        if let reading {
            readAgain = true
            return await reading.value
        }
        await start().value
    }

    private func start() -> Task<Void, Never> {
        turn = SavedOrder.next()
        let task = Task { [turn] in await readAll(turn) }
        reading = task
        return task
    }

    /// The people of before may have lost the channel since, and the reader the sight of them (`UnconfirmedRows`). A change
    /// that is out goes on, and the link that was made stays.
    func connected() {
        guard wasOpened else { return }
        _ = unconfirmedMembers.connected(hasRows: members != nil, on: directory.pauses) { [weak self] in self?.takeOut() }
        _ = unconfirmedInvitations.connected(hasRows: invitations != nil, on: directory.pauses) { [weak self] in
            self?.invitations = nil
        }
        reading?.cancel()
        _ = start()
    }

    /// No read has confirmed them. One that is out brings them back.
    private func takeOut() {
        unconfirmedMembers.settle()
        guard members != nil else { return }
        (members, candidates, invitations, invitationsFailed) = (nil, nil, nil, false)
        // While a leave is out nothing is read.
        if reading == nil { loadFailed = true }
    }

    /// "Try again" while the channel is closed.
    public func retry() async {
        if directory.isCurrent(ticket) { await directory.reopen(channelID) }
        await load()
    }

    private func readAll(_ turn: Int) async {
        var refusedOnce = false
        repeat {
            readAgain = false
            let refused = await read()
            // The rights went between the two answers: who is what now is asked for once more.
            if refused, !refusedOnce {
                refusedOnce = true
                readAgain = true
            }
        } while readAgain && isLive && turn == self.turn
        guard turn == self.turn else { return await reading?.value ?? () }
        reading = nil
        settle()
    }

    /// True when the invitations were refused after the members had said that they are the reader's to see.
    private func read() async -> Bool {
        guard isLive else { return false }
        let path = (slug: ticket.slug, channel: channelID)
        var asked = changes
        // After a refusal the members wait for the invitations: those can be refused with the channel again.
        var waiting: (() -> Void)?
        var askedAt = SavedOrder.next()
        do {
            let roster = try await ticket.client.channelListMembers(
                path: .init(slug: path.slug, channelId: path.channel)
            ).ok.body.json
            guard isUpToDate(asked), maySpeak(askedAt) else { return false }
            let show = { [self, asked, askedAt] in
                // The invitations have no moment of their own: those of before a refusal go, and wait for their read.
                if !directory.maySpeak(askedAt: membersReadAt) { (invitations, created) = (nil, nil) }
                membersReadAt = askedAt
                (loadFailed, isRefused) = (false, false)
                membersAsOf = asked
                unconfirmedMembers.settle()
                members = roster.members.map {
                    Member(id: $0.userId, name: $0.name, isAdmin: $0.role == "ADMIN", canRemove: $0.canRemove)
                }
                candidates = roster.canInvite
                    ? roster.inviteCandidates.map { Candidate(id: $0.userId, name: $0.name) } : nil
            }
            if isRefused, roster.canInvite { waiting = show } else { show() }
        } catch {
            if MessageFeed.closesChannel(error) { tellFeed(askedAt: askedAt) }
            guard isUpToDate(asked), maySpeak(askedAt) else { return false }
            if [403, 404].contains(error.apiError?.status) { refuse() } else {
                loadFailed = true
                if unconfirmedMembers.failed(isConnected: !directory.isOffline) { takeOut() }
            }
            return false
        }
        guard candidates != nil || waiting != nil else {
            (invitations, created, invitationsFailed) = (nil, nil, false)
            return false
        }
        (asked, askedAt) = (changes, SavedOrder.next())
        do {
            let list = try await ticket.client.channelListInvites(
                path: .init(slug: path.slug, channelId: path.channel)
            ).ok.body.json
            guard isUpToDate(asked), maySpeak(askedAt) else { return false }
            waiting?()
            invitationsFailed = false
            invitationsAsOf = asked
            unconfirmedInvitations.settle()
            invitations = list.map {
                Invitation(
                    id: $0.id, recipientID: $0.recipientId, recipientName: $0.recipientName, expiresAt: $0.expiresAt)
            }
            // Accepted, or revoked elsewhere: its link is no use.
            if let made = created, !list.contains(where: { $0.id == made.id }) { created = nil }
        } catch {
            if MessageFeed.saysChannelNotFound(error) { tellFeed(askedAt: askedAt) }
            guard isUpToDate(asked), maySpeak(askedAt) else { return false }
            if error.apiError?.status != 404 { waiting?() }
            switch error.apiError?.status {
            case 403:
                dropRights()
                return true
            case 404: refuse()
            default:
                invitationsFailed = true
                if unconfirmedInvitations.failed(isConnected: !directory.isOffline) { invitations = nil }
            }
        }
        return false
    }

    /// False drops the answer. What was changed meanwhile is asked for again by whoever changed it.
    private func isUpToDate(_ asked: Int) -> Bool { isLive && asked == changes }

    /// False drops an answer of before the workspace was refused. Open again, it is asked for once more, here or by the screen.
    /// The same of before a connect: another read is out.
    private func maySpeak(_ askedAt: Int) -> Bool {
        guard unconfirmedMembers.isConfirmed(by: askedAt) else { return false }
        if directory.maySpeak(askedAt: askedAt) { return true }
        if !directory.isRefused { readAgain = true }
        return false
    }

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

    /// The server refused the channel to a request that was asked for at [askedAt]. A leave that is out ends with an answer of
    /// its own.
    private func tellFeed(askedAt: Int) {
        if directory.isSameSignIn(ticket) { directory.noteRefused(channelID, askedAt: askedAt) }
    }

    /// The channel is not the reader's. What is unsent there stays until the server has said so of the
    /// channel itself: the lists are read, and `LostChannels` asks about one that is gone from them.
    private func refuse() {
        // The leave of another window decides first.
        guard !directory.isLeaving(channelID) else { return loadFailed = true }
        let isNews = !isRefused
        dropRights()
        (members, isRefused, loadFailed) = (nil, true, false)
        // What was said of the changes before is over with it, and is not said later either.
        (failure, doubt, joinedMeanwhile, unsettled) = (nil, nil, [], [])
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
            guard isUpToDate(asked), candidates != nil || members == nil else { return }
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
        (failure, created, joinedMeanwhile, doubt) = (nil, nil, [], nil)
        let askedAt = SavedOrder.next()
        do {
            try await request()
            guard isLive else { return }
            done(work)
            await readAfterChange()
        } catch {
            if MessageFeed.saysChannelNotFound(error) { tellFeed(askedAt: askedAt) }
            guard isLive else { return }
            await failed(error, work, of: invitation)
        }
    }

    /// [invitation] went without the server's "revoked": the person may have accepted it before that.
    private func waitForPerson(of invitation: Invitation?) {
        guard let invitation else { return }
        unsettled.removeAll { $0.invitation.id == invitation.id }
        unsettled.append((invitation, changes))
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
            changes += 1
            waitForPerson(of: invitation)
            await load()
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
            doubt = Doubt(work: work, since: changes)
            waitForPerson(of: invitation)
            fail(.unclear)
            await load()
        }
    }

    /// What the lists say of the changes before them.
    private func settle() {
        guard isLive, members != nil else { return }
        joinedMeanwhile.removeAll { !isMember($0.recipientID) }
        let known = unsettled.filter { membersAsOf >= $0.since }.map(\.invitation)
        let joined = known.filter { isMember($0.recipientID) }
        if let doubt, membersAsOf >= doubt.since { settle(doubt, joined: joined) }
        // Who is not in had not accepted, unless it is still unknown whether the revoking came through.
        let open = doubt?.work.action == .revoke ? doubt?.work.id : nil
        unsettled.removeAll { waiting in
            known.contains { $0.id == waiting.invitation.id }
                && (waiting.invitation.id != open || joined.contains { $0.id == open })
        }
        joinedMeanwhile += joined
    }

    private func isMember(_ id: String) -> Bool { members?.contains { $0.id == id } == true }

    /// Whether a change without an answer was made, by lists that were asked for after it. The members alone tell
    /// it of an invitation only when its person is in.
    private func settle(_ doubt: Doubt, joined: [Invitation]) {
        let work = doubt.work
        let list = invitationsAsOf >= doubt.since ? invitations : nil
        var reason: Reason?
        switch work.action {
        case .invite:
            if let made = list?.first(where: { $0.recipientID == work.id }) {
                created = made
            } else if isMember(work.id) {
                reason = .alreadyMember
            } else if list == nil {
                return keep(work)
            } else {
                reason = .failed
            }
        case .revoke:
            if joined.contains(where: { $0.id == work.id }) {
                break
            } else if let list {
                if list.contains(where: { $0.id == work.id }) { reason = .failed }
            } else {
                return keep(work)
            }
        case .remove:
            if isMember(work.id) { reason = .failed }
        }
        self.doubt = nil
        failure = reason.map { Failure(action: work.action, reason: $0) }
    }

    /// It stays unknown: the lists that would tell were not read, or are not the reader's to read.
    private func keep(_ work: Work) {
        failure = Failure(action: work.action, reason: candidates == nil ? .hidden : .unclear)
    }
}

extension ChannelAbout: ReadsOnConnect {}
