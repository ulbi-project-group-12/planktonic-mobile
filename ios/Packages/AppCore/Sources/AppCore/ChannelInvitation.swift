import APIClient
import Foundation
import Observation

/// Something in a channel's composer that another workspace deletes. More text in the same edit is the same item.
public enum UnsentItem: Hashable, Sendable {
    case file(channel: String, id: String)
    case edit(channel: String, token: Int)
}

/// The sheet of an opened invitation to a private channel (UL-620): accept it, then open the channel.
///
/// The workspace changes only once the reader is in the channel: a link that is no good leaves them where
/// they are. The server takes an invitation once, and deletes it then. So "not found" may mean that an
/// earlier answer was lost or that the link was opened twice: the channel itself says whether the reader is in.
/// Only a private one can: everybody in the project reads a public one.
///
/// Another workspace drops what is unsent in the open one. So the sheet names that (`losing`) before the press,
/// and nothing is accepted or opened while there is more of it than the sheet has named. A removal that is
/// known by then also comes before the switch, since nothing brings those back.
@MainActor
@Observable
public final class ChannelInvitation {
    public enum Failure: Equatable, Sendable {
        case expired
        /// Revoked, used, or for another account; or no workspace of the reader's.
        case unavailable
        case offline, rateLimited, failed
        /// No answer, also not from the channel: the reader may be in.
        case unclear
        /// The reader was let in, and now it is not known whether they still are.
        case notOpened
    }

    /// Another workspace than the current one. [name] is nil when the list does not have it: what a link calls
    /// it is anybody's text.
    public struct Switch: Equatable, Sendable {
        public let name: String?
    }

    public private(set) var accepting = false
    public private(set) var failure: Failure?

    /// What the switch would delete, as the sheet names it: read by `look` and at each press.
    public private(set) var losing: Set<UnsentItem> = []
    /// The last press only found more to lose. The sheet says so, since its words may be the same as before.
    public private(set) var asksAgain = false
    /// How many presses did.
    public private(set) var stops = 0
    /// The reader is in the channel, and it is not open: something came to be unsent during the request.
    public private(set) var isIn = false
    /// `ChannelDirectory.removalCount` before the invitation was accepted.
    private var removals = 0

    private let invite: PendingChannelInvite
    private let workspaces: WorkspaceStore
    private let directory: ChannelDirectory

    public init(invite: PendingChannelInvite, workspaces: WorkspaceStore, directory: ChannelDirectory) {
        (self.invite, self.workspaces, self.directory) = (invite, workspaces, directory)
        if invite.isDamaged { failure = .unavailable }
    }

    /// Another try can change nothing.
    public var isOver: Bool { failure == .expired || failure == .unavailable }

    /// Nil when it is the current one.
    public var switchesTo: Switch? {
        guard let current = workspaces.currentSlug, current != invite.workspaceSlug else { return nil }
        return Switch(name: workspaces.workspaces.first { $0.slug == invite.workspaceSlug }?.name)
    }

    /// The sheet opened: what would be lost now.
    public func look() { losing = directory.lostBySwitching(to: invite.workspaceSlug) }

    /// False when there is more to lose than the sheet has named; now it names all of it.
    private func hasNamedLosses() -> Bool {
        let named = losing
        look()
        guard !losing.isSubset(of: named) else { return true }
        asksAgain = true
        stops += 1
        return false
    }

    /// The sheet can be closed at any time: an answer after that opens nothing.
    public func close() { workspaces.closeChannelInvite(invite.id) }

    private var isShown: Bool { workspaces.channelInvite?.id == invite.id }

    public func accept(opening navigation: AppNavigation) async {
        guard !accepting, !isOver, isShown, let signIn = workspaces.sessionClient.signIn else { return }
        accepting = true
        defer { accepting = false }
        (failure, asksAgain) = (nil, false)
        let client = workspaces.sessionClient.current
        let isSameSignIn = { [workspaces] in workspaces.sessionClient.signIn == signIn }
        let slug = invite.workspaceSlug
        let channelID = invite.channelID.lowercased()
        if !isListed {
            let missing = await workspaces.find(slug)
            guard isSameSignIn(), isShown else { return }
            if let missing {
                failure = missing == .workspaceNotFound ? .unavailable : missing == .offline ? .offline : .failed
                return
            }
        }
        // Let in at an earlier press: that may be over by now.
        var mustAsk = isIn
        if !isIn {
            guard hasNamedLosses() else { return }
            removals = directory.removalCount
            let refusal = await enter(client)
            guard isSameSignIn() else { return }
            if let refusal { return failure = refusal }
            isIn = true
        }
        guard isShown else {
            // Closed meanwhile: the channel belongs in the list all the same.
            if directory.workspaceSlug == slug { await directory.reload() }
            return
        }
        while mustAsk || directory.lastRemoval(of: channelID) > removals {
            mustAsk = false
            let asked = directory.removalCount
            let place = await place(client)
            guard isSameSignIn(), isShown else { return }
            guard place == .inside else {
                if place != .unclear { isIn = false }
                return failure = place == .unclear ? .notOpened : .unavailable
            }
            removals = asked
        }
        // Written in another window during the requests. From here to the switch nothing is awaited.
        guard hasNamedLosses() else { return }
        guard isListed else { return failure = .notOpened }
        await workspaces.select(slug)
        guard isSameSignIn(), isShown, workspaces.currentSlug == slug else { return }
        navigation.shows(workspace: slug)
        await directory.load(workspace: slug)
        guard isSameSignIn(), isShown, workspaces.currentSlug == slug else { return }
        // Removed again before it could open.
        if directory.isRemoved(channelID, after: removals) {
            isIn = false
            return failure = .unavailable
        }
        close()
        navigation.open(channel: channelID)
        // The workspace that kept the first list from counting is left.
        if !workspaces.loaded { await workspaces.load() }
    }

    private var isListed: Bool { workspaces.workspaces.contains { $0.slug == invite.workspaceSlug } }

    /// Nil when the reader is in the channel.
    private func enter(_ client: Client) async -> Failure? {
        do {
            _ = try await client.channelAcceptInvite(
                path: .init(slug: invite.workspaceSlug, channelId: invite.channelID, inviteId: invite.inviteID)
            ).ok
            return nil
        } catch {
            switch error.apiError?.status {
            case 410: return .expired
            // The link does not even name an invitation.
            case 400: return .unavailable
            case 429: return .rateLimited
            case 404:
                switch await place(client) {
                case .inside: return nil
                case .outside, .notPrivate: return .unavailable
                case .unclear: return .failed
                }
            // 408 is a proxy giving up on the answer, not a refusal.
            case let status? where (400..<500).contains(status) && status != 408: return .failed
            default:
                if error.neverLeft { return .offline }
                switch await place(client) {
                case .inside: return nil
                case .outside: return .failed
                case .notPrivate: return .unavailable
                case .unclear: return .unclear
                }
            }
        }
    }

    /// Where the reader is, as the server says of the channel itself.
    private enum Place {
        case inside, outside, unclear
        /// No channel that anybody is invited to: reading it says nothing.
        case notPrivate
    }

    private func place(_ client: Client) async -> Place {
        let (askedAt, signIn) = (SavedOrder.next(), workspaces.sessionClient.signIn)
        do {
            let channel = try await client.channelGetById(
                path: .init(slug: invite.workspaceSlug, channelId: invite.channelID)
            ).ok.body.json
            return channel._type == "PRIVATE" ? .inside : .notPrivate
        } catch {
            guard error.apiError?.code == "channel.not_found" else { return .unclear }
            if workspaces.sessionClient.signIn == signIn { directory.noteRefused(invite.channelID, askedAt: askedAt) }
            return .outside
        }
    }
}
