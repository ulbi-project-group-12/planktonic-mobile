import APIClient
import Foundation
import Observation
import OpenAPIRuntime

public struct ChannelSummary: Equatable, Identifiable, Sendable {
    public enum Access: Equatable, Sendable {
        case `public`, `private`
    }

    public let id: String
    public let name: String
    public let access: Access
    /// Unread messages, once the server counts them; nil until then (UL-504: no unread state yet).
    public let unreadCount: Int?

    public init(id: String, name: String, access: Access, unreadCount: Int? = nil) {
        self.id = id
        self.name = name
        self.access = access
        self.unreadCount = unreadCount
    }
}

/// A project and the channels of it the user can see.
public struct ProjectChannels: Equatable, Identifiable, Sendable {
    public let id: String
    public let key: String
    public let name: String
    public let channels: [ChannelSummary]

    public init(id: String, key: String, name: String, channels: [ChannelSummary]) {
        self.id = id
        self.key = key
        self.name = name
        self.channels = channels
    }
}

/// A direct message or a group conversation.
public struct Conversation: Equatable, Identifiable, Sendable {
    /// The channel id.
    public let id: String
    /// The other people, by name: one for a direct message.
    public let people: [String]
    public let isGroup: Bool
    /// False when nobody else in it can still post (deactivated or gone from the workspace).
    public let active: Bool
    public let unreadCount: Int?

    public init(id: String, people: [String], isGroup: Bool, active: Bool, unreadCount: Int? = nil) {
        self.id = id
        self.people = people
        self.isGroup = isGroup
        self.active = active
        self.unreadCount = unreadCount
    }

    /// The people by name; empty when everyone else has left a group.
    public var title: String { people.joined(separator: ", ") }
}

/// The channels and conversations of the current workspace (UL-504): channels by project, then
/// direct messages and groups. Loaded per workspace, again on return to the foreground and on
/// pull-to-refresh; realtime updates arrive with UL-506.
@MainActor
@Observable
public final class ChannelDirectory {
    public private(set) var projects: [ProjectChannels] = []
    public private(set) var conversations: [Conversation] = []
    /// The workspace the lists belong to; nil before the first load.
    public private(set) var workspaceSlug: String?
    /// The workspace whose lists have loaded at least once: until then an empty list means
    /// "loading", not "no channels".
    public private(set) var loadedSlug: String?
    public private(set) var loadFailure: WorkspaceFailure?

    private let client: Client
    /// Open feeds by channel id: the outbox and the draft outlive the screen (UL-505). Not
    /// observed: a view asks for its feed while it draws.
    @ObservationIgnored private var conversationNames: [String: [String: String]] = [:]
    @ObservationIgnored private var feeds: [String: MessageFeed] = [:]
    /// An answer for an older load (another workspace, or a sign-out since) is dropped.
    private var generation = 0

    public init(client: Client) {
        self.client = client
    }

    public var isEmpty: Bool {
        projects.allSatisfy(\.channels.isEmpty) && conversations.isEmpty
    }

    /// The name to show for a channel or conversation id, if it is listed.
    public func title(for id: String) -> String? {
        for project in projects {
            if let channel = project.channels.first(where: { $0.id == id }) { return channel.name }
        }
        return conversations.first { $0.id == id }?.title
    }

    public func load(workspace slug: String) async {
        generation += 1
        let started = generation
        if workspaceSlug != slug {
            // Never show one workspace's channels under another's name.
            projects = []
            conversations = []
            feeds = [:]
        conversationNames = [:]
            workspaceSlug = slug
            loadedSlug = nil
            loadFailure = nil
        }
        do {
            let client = self.client
            async let projectList = client.projectList(path: .init(slug: slug)).ok.body.json
            async let directMessages = client.channelListDirectMessages(path: .init(slug: slug)).ok.body.json
            async let groups = client.channelListGroupConversations(path: .init(slug: slug)).ok.body.json

            let listed = try await projectList
            let channels = try await withThrowingTaskGroup(of: (Int, [ChannelSummary]).self) { group in
                for (index, project) in listed.enumerated() {
                    group.addTask {
                        do {
                            let answer = try await client.channelList(path: .init(slug: slug, key: project.key))
                                .ok.body.json
                            return (index, answer.compactMap(Self.summary))
                        } catch let error where error.apiError?.status == 404 {
                            // Deleted, or the membership ended, since the project list: skip it.
                            return (index, [])
                        }
                    }
                }
                var byIndex: [Int: [ChannelSummary]] = [:]
                for try await (index, summaries) in group { byIndex[index] = summaries }
                return byIndex
            }
            let loadedProjects = listed.enumerated().map { index, project in
                ProjectChannels(id: project.id, key: project.key, name: project.name, channels: channels[index] ?? [])
            }
            let (dms, groupList) = try await (directMessages, groups)
            let loadedConversations =
                dms.map {
                    Conversation(id: $0.channelId, people: [$0.peer.name], isGroup: false, active: $0.peer.active)
                }
                + groupList.map { group in
                    Conversation(
                        id: group.channelId, people: group.participants.map(\.name), isGroup: true,
                        active: group.participants.contains(where: \.active))
                }
            // The members list serves project channels only: a conversation's feed takes its
            // people's names from here.
            var names: [String: [String: String]] = [:]
            for dm in dms { names[dm.channelId] = [dm.peer.userId: dm.peer.name] }
            for group in groupList {
                names[group.channelId] = Dictionary(
                    group.participants.map { ($0.userId, $0.name) }, uniquingKeysWith: { first, _ in first })
            }
            guard started == generation else { return }
            conversationNames = names
            projects = loadedProjects
            conversations = loadedConversations
            loadedSlug = slug
            loadFailure = nil
        } catch {
            // Cancelled (a workspace switch, a refresh gesture let go): not a failure to show.
            guard started == generation, !Task.isCancelled, !Self.isCancellation(error) else { return }
            loadFailure = WorkspaceFailure(error)
        }
    }

    /// The feed of [channelID] in the current workspace, made once and kept while the workspace is.
    public func feed(for channelID: String, authorID: String) -> MessageFeed? {
        guard let workspaceSlug else { return nil }
        if let feed = feeds[channelID] { return feed }
        let feed = MessageFeed(
            client: client, workspaceSlug: workspaceSlug, channelID: channelID, authorID: authorID,
            conversationNames: conversationNames[channelID])
        feeds[channelID] = feed
        return feed
    }

    /// The open feeds, for a catch-up after a reconnect (UL-506).
    public var openFeeds: [MessageFeed] { Array(feeds.values) }

    /// The feed of [channelID] if it is open.
    public func openFeed(_ channelID: String) -> MessageFeed? { feeds[channelID] }

    /// Channels the user can no longer read (`channel:removed`): their feeds go.
    public func forget(channels: [String]) {
        for id in channels { feeds[id] = nil }
    }

    /// Signed out, or no workspace: nothing to list.
    public func reset() {
        generation += 1
        feeds = [:]
        conversationNames = [:]
        projects = []
        conversations = []
        workspaceSlug = nil
        loadedSlug = nil
        loadFailure = nil
    }

    private nonisolated static func isCancellation(_ error: any Error) -> Bool {
        if error is CancellationError { return true }
        if let error = error as? ClientError { return isCancellation(error.underlyingError) }
        return (error as? URLError)?.code == .cancelled
    }

    /// Open project channels; archived ones and conversation types (listed apart) are left out.
    private nonisolated static func summary(
        _ channel: Operations.ChannelList.Output.Ok.Body.JsonPayloadPayload
    ) -> ChannelSummary? {
        guard channel.archivedAt == nil else { return nil }
        switch channel._type {
        case ._public: return ChannelSummary(id: channel.id, name: channel.name, access: .public)
        case ._private: return ChannelSummary(id: channel.id, name: channel.name, access: .private)
        case .dm, .group: return nil
        }
    }
}
