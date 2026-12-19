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
    /// Unread messages mentioning the reader, once the server counts them.
    public let mentionCount: Int?

    public init(id: String, name: String, access: Access, unreadCount: Int? = nil, mentionCount: Int? = nil) {
        self.id = id
        self.name = name
        self.access = access
        self.unreadCount = unreadCount
        self.mentionCount = mentionCount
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
    public let mentionCount: Int?

    public init(id: String, people: [String], isGroup: Bool, active: Bool, unreadCount: Int? = nil, mentionCount: Int? = nil) {
        self.id = id
        self.people = people
        self.isGroup = isGroup
        self.active = active
        self.unreadCount = unreadCount
        self.mentionCount = mentionCount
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
    /// Project channels the search filter offers, including archived ones, by project id.
    /// Archived channels stay out of `projects` but remain searchable while the user may read them.
    public private(set) var filterChannels: [String: [ChannelSummary]] = [:]
    public private(set) var conversations: [Conversation] = []
    /// The workspace the lists belong to; nil before the first load.
    public private(set) var workspaceSlug: String?
    /// The workspace whose lists have loaded at least once: until then an empty list means
    /// "loading", not "no channels".
    public private(set) var loadedSlug: String?
    public private(set) var loadFailure: WorkspaceFailure?
    /// The current workspace's message search (UL-678); made with the workspace and kept across
    /// reloads, so leaving the Search tab or switching the layout does not lose it.
    public private(set) var search: MessageSearch?
    /// The current workspace's "Saved" list, once the screen has asked for it. Kept so live
    /// events reach it and so its write path shares the channels' queues.
    public private(set) var savedMessagesList: SavedMessagesList?

    private let client: Client
    /// Open feeds by channel id: the outbox and the draft outlive the screen (UL-505). Not
    /// observed: a view asks for its feed while it draws.
    @ObservationIgnored private var conversationNames: [String: [String: String]] = [:]
    /// A conversation's active participants in list order, for the composer suggestions. Names
    /// above keep everyone, so history written by a since-deactivated member still resolves.
    @ObservationIgnored private var conversationMembers: [String: [MentionCandidate]] = [:]
    @ObservationIgnored private var feeds: [String: MessageFeed] = [:]
    /// Saved-mark stores by channel id, lowercased. They outlive individual feeds: the Saved
    /// screen and every incarnation of a channel's feed share one per-message write queue.
    @ObservationIgnored private var savedStores: [String: ChannelSavedMessages] = [:]
    /// Unread state by channel id, lowercased, from the loaded lists and the live events.
    @ObservationIgnored private var unreadStates: [String: ChannelUnread] = [:]
    /// Live foreign/own positions by channel id. They make repeated events idempotent and keep
    /// every counter away from seq-distance arithmetic.
    @ObservationIgnored private var livePositions: [String: LiveUnreadPositions] = [:]
    /// Archived project channels by lowercased id. They stay out of the sidebar, but an open one
    /// keeps reading its history and must not offer actions that change it.
    private var archivedChannels: Set<String> = []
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
            retireSavedState()
            retireFeeds()
            conversationNames = [:]
            conversationMembers = [:]
            unreadStates = [:]
            livePositions = [:]
            archivedChannels = []
            filterChannels = [:]
            search?.retire()
            search = MessageSearch(client: client, workspaceSlug: slug)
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
            let channels = try await withThrowingTaskGroup(
                of: (index: Int, summaries: [(ChannelSummary, ChannelUnread)], archived: [String], filter: [ChannelSummary], states: [(String, ChannelUnread)]).self
            ) { group in
                for (index, project) in listed.enumerated() {
                    group.addTask {
                        do {
                            let answer = try await client.channelList(path: .init(slug: slug, key: project.key))
                                .ok.body.json
                            let archived = answer.compactMap { $0.archivedAt == nil ? nil : $0.id.lowercased() }
                            return (
                                index: index, summaries: answer.compactMap(Self.summaryWithUnread), archived: archived,
                                filter: answer.compactMap(Self.channelSummary), states: answer.compactMap(Self.unreadState))
                        } catch let error where error.apiError?.status == 404 {
                            // Deleted, or the membership ended, since the project list: skip it.
                            return (index: index, summaries: [], archived: [], filter: [], states: [])
                        }
                    }
                }
                var byIndex: [Int: (summaries: [(ChannelSummary, ChannelUnread)], archived: [String], filter: [ChannelSummary], states: [(String, ChannelUnread)])] = [:]
                for try await result in group {
                    byIndex[result.index] = (result.summaries, result.archived, result.filter, result.states)
                }
                return byIndex
            }
            let loadedProjects = listed.enumerated().map { index, project in
                ProjectChannels(
                    id: project.id, key: project.key, name: project.name,
                    channels: (channels[index]?.summaries ?? []).map(\.0))
            }
            var unread: [String: ChannelUnread] = [:]
            var archived: Set<String> = []
            var channelsForFilter: [String: [ChannelSummary]] = [:]
            for (index, project) in listed.enumerated() {
                channelsForFilter[project.id] = channels[index]?.filter ?? []
            }
            for entries in channels.values {
                for (channelID, state) in entries.states { unread[channelID.lowercased()] = state }
                archived.formUnion(entries.archived)
            }
            let (dms, groupList) = try await (directMessages, groups)
            let loadedConversations =
                dms.map {
                    Conversation(
                        id: $0.channelId, people: [$0.peer.name], isGroup: false, active: $0.peer.active,
                        unreadCount: $0.unreadCount, mentionCount: $0.mentionCount)
                }
                + groupList.map { group in
                    Conversation(
                        id: group.channelId, people: group.participants.map(\.name), isGroup: true,
                        active: group.participants.contains(where: \.active), unreadCount: group.unreadCount, mentionCount: group.mentionCount)
                }
            for dm in dms { unread[dm.channelId.lowercased()] = Self.unread(dm.lastReadSeq, dm.unreadCount, dm.mentionCount) }
            for group in groupList {
                unread[group.channelId.lowercased()] = Self.unread(group.lastReadSeq, group.unreadCount, group.mentionCount)
            }
            // The members list serves project channels only: a conversation's feed takes its
            // people's names from here.
            var names: [String: [String: String]] = [:]
            var members: [String: [MentionCandidate]] = [:]
            for dm in dms {
                names[dm.channelId.lowercased()] = [dm.peer.userId: dm.peer.name]
                members[dm.channelId.lowercased()] = dm.peer.active
                    ? [MentionCandidate(userId: dm.peer.userId, name: dm.peer.name)] : []
            }
            for group in groupList {
                names[group.channelId.lowercased()] = Dictionary(
                    group.participants.map { ($0.userId, $0.name) }, uniquingKeysWith: { first, _ in first })
                members[group.channelId.lowercased()] = group.participants.filter(\.active).map {
                    MentionCandidate(userId: $0.userId, name: $0.name)
                }
            }
            guard started == generation else { return }
            conversationNames = names
            conversationMembers = members
            archivedChannels = archived
            // An open conversation feed keeps its draft; only who it can name changes.
            for (id, feed) in feeds {
                if let roster = members[id] { feed.updateConversationRoster(roster, names: names[id] ?? [:]) }
            }
            // A list answer can have been read before a live event or a mark that already changed
            // the local state. Keep the further pointer and the larger end of the two snapshots.
            var merged: [String: ChannelUnread] = [:]
            for (id, state) in unread { merged[id] = mergedUnread(loaded: state, current: unreadStates[id], channelID: id) }
            unreadStates = merged
            // A channel that was listed and no longer is was lost while its event was missed.
            let listedBefore = filterChannels.values.joined().map(\.id) + conversations.map(\.id)
            let listedNow = Set(channelsForFilter.values.joined().map(\.id) + loadedConversations.map(\.id))
            filterChannels = channelsForFilter
            projects = loadedProjects
            conversations = loadedConversations
            let lost = listedBefore.filter { !listedNow.contains($0) }
            search?.forget(channels: lost)
            savedMessagesList?.forget(channels: lost)
            search?.keepFilters(within: filterChannels)
            // The rows came with the server's counts of list-read time; a mark or a live message
            // since has already moved them, so the rows take the merged counts, not the raw ones.
            for (id, state) in merged { updateListUnread(channelID: id, count: state.unreadCount, mentions: state.mentionCount) }
            propagateReadStates()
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
        let id = channelID.lowercased()
        if let feed = feeds[id] { return feed }
        let feed = MessageFeed(
            client: client, workspaceSlug: workspaceSlug, channelID: id, authorID: authorID,
            conversationNames: conversationNames[id], conversationMembers: conversationMembers[id],
            conversationIsGroup: conversations.first { $0.id.lowercased() == id }?.isGroup ?? false,
            unread: unreadStates[id],
            saved: savedStore(for: id),
            onRead: { [weak self] state in
                self?.applyRead(
                    channelID: channelID, lastReadSeq: state.lastReadSeq, unreadCount: state.unreadCount,
                    mentionCount: state.mentionCount)
            })
        feeds[id] = feed
        return feed
    }

    /// The open feeds, for a catch-up after a reconnect (UL-506).
    public var openFeeds: [MessageFeed] { Array(feeds.values) }

    /// The feed of [channelID] if it is open.
    public func openFeed(_ channelID: String) -> MessageFeed? { feeds[channelID.lowercased()] }

    /// The channel's saved-mark store, made once for the workspace and shared by the feed and
    /// the "Saved" screen. Its own queue therefore survives the feed being closed or recreated.
    private func savedStore(for channelID: String) -> ChannelSavedMessages {
        let id = channelID.lowercased()
        if let store = savedStores[id] { return store }
        let store = ChannelSavedMessages(
            client: client, channelID: id,
            onWriteSettled: { [weak self] _ in self?.savedMessagesList?.savedWriteSettled() })
        savedStores[id] = store
        return store
    }

    /// A "Saved" list of the current workspace (UL-605). A removal there goes through the same
    /// per-message queue as the channel's feed, whether that feed is open or not.
    public func savedMessages() -> SavedMessagesList? {
        guard let workspaceSlug else { return nil }
        if let savedMessagesList { return savedMessagesList }
        let client = client
        let list = SavedMessagesList(
            client: client, workspaceSlug: workspaceSlug,
            channelSaves: { [weak self] channelID in
                guard let self else { return ChannelSavedMessages(client: client, channelID: channelID) }
                return savedStore(for: channelID)
            })
        savedMessagesList = list
        return list
    }

    /// The unread state of a listed channel; nil until the lists have brought it.
    public func unread(for channelID: String) -> ChannelUnread? {
        unreadStates[channelID.lowercased()]
    }

    /// Whether the latest channel list marks the channel archived. Conversations cannot be archived.
    public func isArchived(_ channelID: String) -> Bool {
        archivedChannels.contains(channelID.lowercased())
    }

    /// Every unread badge of the workspace together, for the app icon badge.
    public var totalUnreadCount: Int {
        projects.reduce(0) { total, project in
            total + project.channels.reduce(0) { $0 + ($1.unreadCount ?? 0) }
        } + conversations.reduce(0) { $0 + ($1.unreadCount ?? 0) }
    }

    /// What the live positions could prove about the sender's own message.
    public enum OwnMessageEffect: Equatable, Sendable {
        case moved
        case blocked
        case uncertain
        case absent
    }

    /// The channel was read up to [lastReadSeq]: this device's mark, or `read:updated` from
    /// another one. Monotonic. The server's counts are exact for their snapshot and win when the
    /// pointer is newer; without one (an older api) subtract only foreign positions this device
    /// knows were read, never `seq − lastReadSeq`.
    public func applyRead(
        channelID: String, lastReadSeq: Int64, unreadCount serverUnread: Int? = nil,
        mentionCount serverMentions: Int? = nil
    ) {
        let id = channelID.lowercased()
        guard let state = unreadStates[id], lastReadSeq > state.lastReadSeq else { return }
        var positions = livePositions[id] ?? LiveUnreadPositions()
        let foreignAbove = positions.foreignAbove(lastReadSeq).count
        let mentionsAbove = positions.mentionsAbove(lastReadSeq).count
        let knownReadForeign = positions.foreignReadBetween(from: state.lastReadSeq, through: lastReadSeq)
        let knownReadMentions = positions.mentionsReadBetween(from: state.lastReadSeq, through: lastReadSeq)
        let unread = serverUnread.map { max($0, foreignAbove) } ?? max(0, state.unreadCount - knownReadForeign)
        let mentions = min(
            serverMentions.map { max($0, mentionsAbove) } ?? max(0, state.mentionCount - knownReadMentions),
            unread)
        let next = ChannelUnread(lastReadSeq: lastReadSeq, unreadCount: unread, mentionCount: mentions)
        unreadStates[id] = next
        positions.pruneThrough(lastReadSeq)
        livePositions[id] = positions
        updateListUnread(channelID: id, count: unread, mentions: mentions)
        feeds[id]?.updateReadState(next)
    }

    /// A message arrived while its channel may be closed. A foreign message adds exactly one,
    /// once. An own message moves the pointer only when known consecutive own positions prove its
    /// interval foreign-free; otherwise the server state must answer (`uncertain`).
    @discardableResult
    public func applyMessage(channelID: String, seq: Int64, own: Bool) -> OwnMessageEffect? {
        let id = channelID.lowercased()
        if own {
            var positions = livePositions[id] ?? LiveUnreadPositions()
            positions.noteOwn(seq)
            livePositions[id] = positions
            guard let state = unreadStates[id] else { return .absent }
            guard seq > state.lastReadSeq else { return .blocked }
            if positions.foreignBetween(from: state.lastReadSeq, to: seq) {
                return state.lastReadSeq == 0 ? .uncertain : .blocked
            }
            let target = positions.provenOwnThrough(from: state.lastReadSeq)
            guard target >= seq else { return .uncertain }
            let next = ChannelUnread(
                lastReadSeq: target, unreadCount: state.unreadCount, mentionCount: state.mentionCount)
            unreadStates[id] = next
            positions.pruneThrough(target)
            livePositions[id] = positions
            updateListUnread(channelID: id, count: next.unreadCount, mentions: next.mentionCount)
            feeds[id]?.updateReadState(next)
            return .moved
        }
        var positions = livePositions[id] ?? LiveUnreadPositions()
        let first = positions.noteForeign(seq)
        livePositions[id] = positions
        guard first, let state = unreadStates[id], seq > state.lastReadSeq else { return nil }
        let unread = state.unreadCount + 1
        let next = ChannelUnread(lastReadSeq: state.lastReadSeq, unreadCount: unread, mentionCount: state.mentionCount)
        unreadStates[id] = next
        updateListUnread(channelID: id, count: unread, mentions: state.mentionCount)
        feeds[id]?.updateReadState(next)
        return nil
    }

    /// A mention arrived (`mention:new`). It is always a foreign unread message too; whichever of
    /// the paired events arrives first owns the single unread increment.
    public func applyMention(channelID: String, seq: Int64) {
        let id = channelID.lowercased()
        var positions = livePositions[id] ?? LiveUnreadPositions()
        let firstForeign = positions.noteForeign(seq)
        let firstMention = positions.noteMention(seq)
        livePositions[id] = positions
        guard let state = unreadStates[id], seq > state.lastReadSeq else { return }
        let unread = state.unreadCount + (firstForeign ? 1 : 0)
        let mentions = min(state.mentionCount + (firstMention ? 1 : 0), unread)
        let next = ChannelUnread(lastReadSeq: state.lastReadSeq, unreadCount: unread, mentionCount: mentions)
        unreadStates[id] = next
        updateListUnread(channelID: id, count: unread, mentions: mentions)
        feeds[id]?.updateReadState(next)
    }

    /// An edit or delete may remove this mention server-side. Forget the optimistic position so
    /// the reloaded server count is not held up by it; the foreign unread position stays because
    /// a tombstone is still an unread message.
    public func forgetMention(channelID: String, seq: Int64) {
        livePositions[channelID.lowercased()]?.forgetMention(seq)
    }

    /// A list answer merged with the state already here. No endpoint arithmetic: whichever pointer
    /// is newer wins; at the same pointer the larger aggregate is conservative because a live
    /// event may postdate the server's snapshot, while positions are only a floor.
    private func mergedUnread(loaded: ChannelUnread, current: ChannelUnread?, channelID: String) -> ChannelUnread {
        var positions = livePositions[channelID] ?? LiveUnreadPositions()
        // A message that arrived before the first list answer may not be in its count.
        let current = current ?? ChannelUnread(lastReadSeq: -1, unreadCount: 0)
        if current.lastReadSeq > loaded.lastReadSeq { return current }
        if loaded.lastReadSeq > current.lastReadSeq {
            positions.pruneThrough(loaded.lastReadSeq)
            livePositions[channelID] = positions
            let unread = max(loaded.unreadCount, positions.foreignAbove(loaded.lastReadSeq).count)
            let mentions = min(max(loaded.mentionCount, positions.mentionsAbove(loaded.lastReadSeq).count), unread)
            return ChannelUnread(lastReadSeq: loaded.lastReadSeq, unreadCount: unread, mentionCount: mentions)
        }
        let unread = max(loaded.unreadCount, current.unreadCount)
        // Mentions can genuinely drop at the same pointer when an edit or delete removes them.
        // With no optimistic mention position left, the server's reloaded count wins; otherwise a
        // mention that may postdate the snapshot is kept by the conservative maximum.
        let liveMentions = positions.mentionsAbove(loaded.lastReadSeq)
        let mentions = liveMentions.isEmpty
            ? min(loaded.mentionCount, unread)
            : min(max(loaded.mentionCount, current.mentionCount), unread)
        return ChannelUnread(lastReadSeq: loaded.lastReadSeq, unreadCount: unread, mentionCount: mentions)
    }

    private func updateListUnread(channelID id: String, count: Int, mentions: Int) {
        for projectIndex in projects.indices {
            var channels = projects[projectIndex].channels
            var changed = false
            for index in channels.indices where channels[index].id.lowercased() == id {
                let channel = channels[index]
                channels[index] = ChannelSummary(
                    id: channel.id, name: channel.name, access: channel.access, unreadCount: count, mentionCount: mentions)
                changed = true
            }
            if changed {
                let project = projects[projectIndex]
                projects[projectIndex] = ProjectChannels(
                    id: project.id, key: project.key, name: project.name, channels: channels)
            }
        }
        for index in conversations.indices where conversations[index].id.lowercased() == id {
            let conversation = conversations[index]
            conversations[index] = Conversation(
                id: conversation.id, people: conversation.people, isGroup: conversation.isGroup,
                active: conversation.active, unreadCount: count, mentionCount: mentions)
        }
    }

    private func propagateReadStates() {
        for (id, state) in unreadStates { feeds[id]?.updateReadState(state) }
    }

    /// Channels the user can no longer read (`channel:removed`): their feeds go. The saved-mark
    /// stores stay with the directory: writes the user already chose keep their order across a
    /// recreated feed, and the workspace's retirement still stops them on sign-out.
    public func forget(channels: [String]) {
        let lost = Set(channels.map { $0.lowercased() })
        filterChannels = filterChannels.mapValues { $0.filter { !lost.contains($0.id.lowercased()) } }
        search?.forget(channels: channels)
        search?.keepFilters(within: filterChannels)
        for channelID in channels {
            let id = channelID.lowercased()
            feeds[id]?.retire()
            feeds[id] = nil
            unreadStates[id] = nil
            livePositions[id] = nil
            archivedChannels.remove(id)
        }
    }

    /// Signed out, or no workspace: nothing to list.
    public func reset() {
        generation += 1
        retireSavedState()
        retireFeeds()
        conversationNames = [:]
        conversationMembers = [:]
        unreadStates = [:]
        livePositions = [:]
        archivedChannels = []
        filterChannels = [:]
        search?.retire()
        search = nil
        projects = []
        conversations = []
        workspaceSlug = nil
        loadedSlug = nil
        loadFailure = nil
    }

    /// A view can still hold a dropped feed, and its marks can be under way.
    private func retireFeeds() {
        for feed in feeds.values { feed.retire() }
        feeds = [:]
    }

    /// Saved-mark state about to be dropped stops its queued writes: after a sign-out or a
    /// workspace switch the shared client would sign them as whoever signs in next (UL-605).
    private func retireSavedState() {
        for store in savedStores.values { store.retire() }
        savedStores = [:]
        savedMessagesList?.retire()
        savedMessagesList = nil
    }

        private nonisolated static func isCancellation(_ error: any Error) -> Bool {
        if error is CancellationError { return true }
        if let error = error as? ClientError { return isCancellation(error.underlyingError) }
        return (error as? URLError)?.code == .cancelled
    }

    /// A project channel, whether open or archived; conversation types (listed apart) are left out,
    /// and so is a type this version does not know: it cannot say who sees such a channel.
    private nonisolated static func channelSummary(
        _ channel: Operations.ChannelList.Output.Ok.Body.JsonPayloadPayload
    ) -> ChannelSummary? {
        switch channel._type {
        case "PUBLIC":
            return ChannelSummary(id: channel.id, name: channel.name, access: .public, unreadCount: channel.unreadCount, mentionCount: channel.mentionCount)
        case "PRIVATE":
            return ChannelSummary(id: channel.id, name: channel.name, access: .private, unreadCount: channel.unreadCount, mentionCount: channel.mentionCount)
        default: return nil
        }
    }

    /// Open project channels; archived ones and conversation types (listed apart) are left out.
    private nonisolated static func summaryWithUnread(
        _ channel: Operations.ChannelList.Output.Ok.Body.JsonPayloadPayload
    ) -> (ChannelSummary, ChannelUnread)? {
        guard channel.archivedAt == nil, let summary = channelSummary(channel) else { return nil }
        return (summary, unread(channel.lastReadSeq, channel.unreadCount, channel.mentionCount))
    }

    /// The unread state of any project channel, including an archived one. Archived channels stay
    /// out of the sidebar, but their old unread rows still need the in-channel bar and pointer.
    private nonisolated static func unreadState(
        _ channel: Operations.ChannelList.Output.Ok.Body.JsonPayloadPayload
    ) -> (String, ChannelUnread)? {
        guard channelSummary(channel) != nil else { return nil }
        return (channel.id, unread(channel.lastReadSeq, channel.unreadCount, channel.mentionCount))
    }

    private nonisolated static func unread(_ lastReadSeq: String, _ unreadCount: Int, _ mentionCount: Int) -> ChannelUnread {
        ChannelUnread(lastReadSeq: Int64(lastReadSeq) ?? 0, unreadCount: unreadCount, mentionCount: mentionCount)
    }


}
