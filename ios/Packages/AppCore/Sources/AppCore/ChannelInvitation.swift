import APIClient
import Foundation
import Observation

/// The sheet of an opened invitation to a private channel (UL-620): accept it, then open the channel.
///
/// The workspace changes only once the reader is in the channel: a link that is no good leaves them where
/// they are. The server takes an invitation once, and deletes it then. So "not found" may mean that an
/// earlier answer was lost or that the link was opened twice: the channel itself says whether the reader is in.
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
    }

    public private(set) var accepting = false
    public private(set) var failure: Failure?

    private let invite: PendingChannelInvite
    private let workspaces: WorkspaceStore
    private let directory: ChannelDirectory

    public init(invite: PendingChannelInvite, workspaces: WorkspaceStore, directory: ChannelDirectory) {
        (self.invite, self.workspaces, self.directory) = (invite, workspaces, directory)
    }

    /// Another try can change nothing.
    public var isOver: Bool { failure == .expired || failure == .unavailable }

    /// The sheet can be closed at any time: an answer after that opens nothing.
    public func close() { workspaces.closeChannelInvite(invite.id) }

    private var isShown: Bool { workspaces.channelInvite?.id == invite.id }

    public func accept(opening navigation: AppNavigation) async {
        guard !accepting, !isOver, isShown, let signIn = workspaces.sessionClient.signIn else { return }
        accepting = true
        defer { accepting = false }
        failure = nil
        let client = workspaces.sessionClient.current
        let isSameSignIn = { [workspaces] in workspaces.sessionClient.signIn == signIn }
        let slug = invite.workspaceSlug
        if !isListed {
            let answered = await workspaces.load()
            guard isSameSignIn(), isShown else { return }
            guard isListed else {
                failure = answered ? .unavailable : workspaces.loadFailure == .offline ? .offline : .failed
                return
            }
        }
        let removals = directory.removalCount
        let refusal = await enter(client)
        guard isSameSignIn() else { return }
        if let refusal { return failure = refusal }
        guard isShown else {
            // Closed meanwhile: the channel belongs in the list all the same.
            if directory.workspaceSlug == slug { await directory.reload() }
            return
        }
        await workspaces.select(slug)
        guard isSameSignIn(), isShown, workspaces.currentSlug == slug else { return }
        navigation.shows(workspace: slug)
        await directory.load(workspace: slug)
        guard isSameSignIn(), isShown, workspaces.currentSlug == slug else { return }
        let channelID = invite.channelID.lowercased()
        // Removed again before it could open.
        if directory.isRemoved(channelID, after: removals) { return failure = .unavailable }
        close()
        navigation.open(channel: channelID)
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
                switch await isInChannel(client) {
                case true?: return nil
                case false?: return .unavailable
                case nil: return .failed
                }
            // 408 is a proxy giving up on the answer, not a refusal.
            case let status? where (400..<500).contains(status) && status != 408: return .failed
            default:
                if error.neverLeft { return .offline }
                switch await isInChannel(client) {
                case true?: return nil
                case false?: return .failed
                case nil: return .unclear
                }
            }
        }
    }

    /// Nil without a clear answer.
    private func isInChannel(_ client: Client) async -> Bool? {
        do {
            _ = try await client.channelGetById(
                path: .init(slug: invite.workspaceSlug, channelId: invite.channelID)
            ).ok
            return true
        } catch {
            return error.apiError?.code == "channel.not_found" ? false : nil
        }
    }
}
