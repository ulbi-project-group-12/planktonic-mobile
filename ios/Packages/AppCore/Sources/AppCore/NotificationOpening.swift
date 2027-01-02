import APIClient
import Foundation
import Observation

/// Opens what a notification is about (UL-670), from one window's list. The server is asked for that one message or task first:
/// what it refuses is said, and nothing else opens in its place. Only then the workspace changes, if it is another one, and
/// from there to the open screen nothing is awaited, so no switch is left without its message.
///
/// The newest wish of the reader wins: an answer that comes after another tap, after the list was closed or after they went
/// elsewhere opens and says nothing. What a refusal tells of the place counts all the same.
@MainActor
@Observable
public final class NotificationOpening {
    public enum Reason: Equatable, Sendable {
        /// The reader can no longer see it, or it is not there.
        case gone
        /// The message was deleted.
        case deleted
        case workspaceGone
        case offline, rateLimited, failed

        /// Another try can help.
        public var mayRetry: Bool { [.offline, .rateLimited, .failed].contains(self) }
    }

    public struct Failure: Equatable, Sendable {
        public let row: NotificationRow
        public let reason: Reason
    }

    /// The row is of another workspace, and opening that deletes what is unsent in this one.
    public struct Switch: Equatable, Sendable {
        public let row: NotificationRow
        public let workspaceName: String
        public let losing: Set<UnsentItem>
    }

    /// For the whole lookup.
    static let limit: Duration = .seconds(30)

    /// The row that is being opened.
    public private(set) var openingID: String?
    public private(set) var failure: Failure?
    public private(set) var confirming: Switch?
    /// Grows with each row that was opened.
    private(set) var opened = 0
    private var number = 0

    private let center: NotificationCenterStore
    private let directory: ChannelDirectory
    private let workspaces: WorkspaceStore
    private let navigation: AppNavigation
    private let userID: @MainActor () -> String?
    private let clock: any PauseClock

    public init(
        center: NotificationCenterStore, directory: ChannelDirectory, workspaces: WorkspaceStore, navigation: AppNavigation,
        userID: @escaping @MainActor () -> String?, clock: any PauseClock = SystemPauseClock()
    ) {
        (self.center, self.directory, self.workspaces) = (center, directory, workspaces)
        (self.navigation, self.userID, self.clock) = (navigation, userID, clock)
    }

    /// A tap. It marks the row as read, whatever becomes of the opening and also when the row leads nowhere (UL-1004). A second
    /// tap of the row that is being opened changes nothing.
    public func open(_ row: NotificationRow) {
        guard openingID != row.id else { return }
        center.markRead(row.id)
        open(row, agreed: [])
    }

    /// The reader agreed to lose what `confirming` names. All of it is asked again: the question may have stood for long.
    public func confirm() { if let confirming { open(confirming.row, agreed: confirming.losing) } }

    /// "Try again" of `failure`.
    public func retry() { if let failure { open(failure.row, agreed: []) } }

    /// What is said was read, or the list goes: nothing opens any more.
    public func cancel() {
        number += 1
        (openingID, failure, confirming) = (nil, nil, nil)
    }

    private func open(_ row: NotificationRow, agreed: Set<UnsentItem>) {
        // First: of two taps the last one counts, also when it leads nowhere.
        cancel()
        guard let target = row.target, center.isLive, !navigation.isGone else { return }
        let (mine, place, askedAt) = (number, navigation.place, SavedOrder.next())
        // In any window, and before this one's shell has followed it.
        let choice = workspaces.beginChoice()
        openingID = row.id
        center.beginLookup(askedAt)
        let lookup = Task { await look(up: target, of: row) }
        Task {
            let found = (try? await clock.result(of: lookup, within: Self.limit)) ?? .failure(.failed)
            defer { center.endLookup(askedAt) }
            guard number == mine else { return }
            openingID = nil
            guard center.isLive, navigation.place == place, workspaces.choices == choice, !navigation.isGone else { return }
            switch found {
            case .failure(let reason): failure = Failure(row: row, reason: reason)
            // Lost while the answer was on its way.
            case .success where center.isLost(row, since: askedAt): failure = Failure(row: row, reason: .gone)
            case .success(let seq): show(target, at: seq, of: row, agreed: agreed)
            }
        }
    }

    private enum Found {
        /// The number of a message in its channel.
        case success(Int64?)
        case failure(Reason)
    }

    private func look(up target: NotificationTarget, of row: NotificationRow) async -> Found {
        guard let ticket = directory.ticket(for: target.slug) else { return .failure(.failed) }
        var askedAt = SavedOrder.next()
        if !workspaces.workspaces.contains(where: { $0.slug == target.slug }) {
            let missing = await workspaces.find(target.slug)
            guard directory.isSameSignIn(ticket) else { return .failure(.failed) }
            switch missing {
            case nil: break
            case .workspaceNotFound:
                directory.workspaceRefused(to: ticket, askedAt: askedAt)
                return .failure(.workspaceGone)
            case .offline: return .failure(.offline)
            default: return .failure(.failed)
            }
        }
        askedAt = SavedOrder.next()
        do {
            switch target {
            case .message(_, let channelID, let messageID, let isThread, _):
                let page = try await ticket.client.messagesList(
                    path: .init(channelId: channelID), query: .init(aroundMessageId: messageID)
                ).ok.body.json
                guard directory.isSameSignIn(ticket) else { return .failure(.failed) }
                guard let message = page.messages.first(where: { $0.id.lowercased() == messageID }), let seq = Int64(message.seq)
                else {
                    center.lost([target.subject])
                    return .failure(.gone)
                }
                // A deleted message that began a thread keeps it.
                guard message.deletedAt == nil || isThread else {
                    center.reread()
                    return .failure(.deleted)
                }
                return .success(seq)
            case .task(let slug, let route):
                _ = try await ticket.client.taskGetByKey(
                    path: .init(slug: slug, key: route.projectKey, taskKey: route.taskKey)
                ).ok
                return .success(nil)
            }
        } catch {
            guard directory.isSameSignIn(ticket) else { return .failure(.failed) }
            return .failure(refused(error, target, row, askedAt: askedAt, ticket))
        }
    }

    /// Tells whoever shows something of the place what a refusal says of it.
    private func refused(
        _ error: any Error, _ target: NotificationTarget, _ row: NotificationRow, askedAt: Int,
        _ ticket: ChannelDirectory.RequestTicket
    ) -> Reason {
        guard ChannelDirectory.isRefusal(error) else {
            return error.apiError?.status == 429 ? .rateLimited : error.isOffline ? .offline : .failed
        }
        if ChannelDirectory.namesWorkspace(error) {
            directory.workspaceRefused(to: ticket, askedAt: askedAt)
            return .workspaceGone
        }
        switch target {
        case .message(_, let channelID, _, _, _):
            if MessageFeed.closesChannel(error) { directory.noteRefused(channelID, askedAt: askedAt) }
        case .task(_, let route): directory.taskRefused(route, TaskFailure(error), askedAt: askedAt, ticket)
        }
        // The refusal may not have said what of it is lost.
        if !center.isLost(row, since: askedAt) { center.lost([target.subject]) }
        return .gone
    }

    /// Nothing is awaited in here.
    private func show(_ target: NotificationTarget, at seq: Int64?, of row: NotificationRow, agreed: Set<UnsentItem>) {
        let slug = target.slug
        guard let workspace = workspaces.workspaces.first(where: { $0.slug == slug }), let userID = userID() else {
            return failure = Failure(row: row, reason: .failed)
        }
        let losing = directory.lostBySwitching(to: slug)
        guard losing.isSubset(of: agreed) else {
            return confirming = Switch(row: row, workspaceName: workspace.name, losing: losing)
        }
        workspaces.enter(slug)
        navigation.shows(workspace: slug)
        directory.enter(workspace: slug)
        switch target {
        case .message(_, let channelID, let messageID, let isThread, let kind):
            directory.expect(channelID, kind)
            if isThread {
                // The shell opens a thread only of a channel that has its feed.
                guard directory.feed(for: channelID, authorID: userID) != nil else {
                    return failure = Failure(row: row, reason: .failed)
                }
                navigation.open(channel: channelID)
                navigation.open(thread: messageID, in: channelID)
            } else if let seq {
                navigation.open(channel: channelID, message: messageID, seq: seq)
            }
        case .task(_, let route): navigation.open(task: route)
        }
        opened += 1
    }
}
