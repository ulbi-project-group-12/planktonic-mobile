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

    public typealias Unsent = ChannelLeave.Unsent

    public let channelID: String
    /// Nil until they are read, and while the channel is closed.
    public var participants: [Participant]? { isUnavailable ? nil : people }
    private var people: [Participant]?
    /// The server refused this screen's own read.
    private var isRefused = false
    /// The channel is closed to the reader: nobody in it is named.
    public var isUnavailable: Bool { isRefused || directory.isClosed(channelID) }
    public private(set) var loadFailed = false
    public let exit: ChannelLeave

    private let directory: ChannelDirectory
    private let ticket: ChannelDirectory.RequestTicket

    /// Nil unless [channelID] is a listed group.
    public init?(directory: ChannelDirectory, channelID: String) {
        guard let ticket = directory.requestTicket(), directory.conversation(for: channelID)?.isGroup == true
        else { return nil }
        self.directory = directory
        self.ticket = ticket
        self.channelID = channelID
        exit = ChannelLeave(directory: directory, ticket: ticket, channelID: channelID)
    }

    public func load() async {
        loadFailed = false
        let feed = directory.keptFeed(channelID)
        let access = feed?.accessMoment
        do {
            let channel = try await ticket.client.channelGetById(
                path: .init(slug: ticket.slug, channelId: channelID)
            ).ok.body.json
            guard directory.isSameSignIn(ticket) else { return }
            isRefused = false
            people = (channel.groupParticipants ?? [])
                .map { Participant(id: $0.userId, name: $0.name, active: $0.active) }
        } catch {
            guard directory.isSameSignIn(ticket) else { return }
            guard MessageFeed.closesChannel(error) else { return loadFailed = true }
            // Only that feed: one made since has answers of its own. It knows whether this one is an old answer.
            if directory.isCurrent(ticket), let feed, let access, !feed.noteRefused(askedAt: access) {
                return loadFailed = true
            }
            isRefused = true
        }
    }

    /// "Try again" while the channel is closed.
    public func retry() async {
        if directory.isCurrent(ticket) { await directory.reopen(channelID) }
        await load()
    }
}
