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
    /// Nil until they are read, also after a refusal of the workspace, and while the channel is closed.
    public var participants: [Participant]? { isUnavailable || !directory.maySpeak(askedAt: peopleReadAt) ? nil : people }
    private var people: [Participant]?
    /// When they were asked for.
    private var peopleReadAt = 0
    /// The workspace is open again after a refusal, and who is in the group has not been read since.
    public var needsRead: Bool { !directory.isRefused && !directory.maySpeak(askedAt: peopleReadAt) }
    /// The server refused this screen's own read.
    private var isRefused = false
    /// The channel is closed to the reader: nobody in it is named.
    public var isUnavailable: Bool { isRefused || directory.isClosed(channelID) }
    public private(set) var loadFailed = false
    public let exit: ChannelLeave
    /// The screen has read here.
    private var wasOpened = false
    @ObservationIgnored private var unconfirmed = UnconfirmedRows()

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
        directory.tellOfConnects(self)
    }

    /// An answer asked for before the workspace was refused says nothing. Open again, it is asked for once more, here or by
    /// the screen.
    public func load() async {
        wasOpened = true
        while await !read(), needsRead {}
    }

    /// The people of before may have left since, or the reader (`UnconfirmedRows`). A closed channel opens by the reads of
    /// its feed or of the lists.
    func connected() {
        guard wasOpened, directory.isCurrent(ticket), !isUnavailable, !exit.left else { return }
        _ = unconfirmed.connected(hasRows: people != nil, on: directory.pauses) { [weak self] in self?.takeOut() }
        Task { await load() }
    }

    private func takeOut() {
        unconfirmed.settle()
        people = nil
    }

    /// False when the answer was dropped for that.
    private func read() async -> Bool {
        loadFailed = false
        let askedAt = SavedOrder.next()
        do {
            let channel = try await ticket.client.channelGetById(
                path: .init(slug: ticket.slug, channelId: channelID)
            ).ok.body.json
            guard directory.isSameSignIn(ticket) else { return true }
            guard directory.maySpeak(askedAt: askedAt) else { return false }
            // Of before a connect: another read is out.
            guard unconfirmed.isConfirmed(by: askedAt) else { return true }
            unconfirmed.settle()
            loadFailed = false
            (isRefused, peopleReadAt) = (false, askedAt)
            people = (channel.groupParticipants ?? [])
                .map { Participant(id: $0.userId, name: $0.name, active: $0.active) }
        } catch {
            guard directory.isSameSignIn(ticket) else { return true }
            guard directory.maySpeak(askedAt: askedAt) else { return false }
            guard MessageFeed.closesChannel(error) else {
                guard unconfirmed.isConfirmed(by: askedAt) else { return true }
                loadFailed = true
                if unconfirmed.failed(isConnected: !directory.isOffline) { takeOut() }
                return true
            }
            directory.noteRefused(channelID, askedAt: askedAt)
            // A leave that is out decides first, else the next read of the channel's feed or of the lists.
            loadFailed = directory.isLeaving(channelID) || directory.isClosed(channelID)
            isRefused = !loadFailed
        }
        return true
    }

    /// "Try again" while the channel is closed.
    public func retry() async {
        if directory.isCurrent(ticket) { await directory.reopen(channelID) }
        await load()
    }
}

extension GroupAbout: ReadsOnConnect {}
