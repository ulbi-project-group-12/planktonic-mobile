import APIClient
import Foundation
import Observation
import OpenAPIRuntime
import Synchronization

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
    /// The reader is a member of the project (the web's "member projects").
    public let canCreateChannel: Bool
    /// False when the server had no list of its channels: `channels` is empty then, and says nothing.
    public let channelsAreRead: Bool

    public init(
        id: String, key: String, name: String, channels: [ChannelSummary], canCreateChannel: Bool = false,
        channelsAreRead: Bool = true
    ) {
        self.canCreateChannel = canCreateChannel
        self.channelsAreRead = channelsAreRead
        self.id = id
        self.key = key
        self.name = name
        self.channels = channels
    }

    func with(channels: [ChannelSummary]? = nil, canCreateChannel: Bool? = nil) -> ProjectChannels {
        ProjectChannels(
            id: id, key: key, name: name, channels: channels ?? self.channels,
            canCreateChannel: canCreateChannel ?? self.canCreateChannel, channelsAreRead: channelsAreRead)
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
    /// As the last lists have them. None of a refused workspace (`isRefused`): whoever shows something goes by these three,
    /// not by what is kept for the return.
    public var projects: [ProjectChannels] { isRefused ? [] : listedProjects }
    private(set) var listedProjects: [ProjectChannels] = []
    /// What a refused creation of a channel (UL-618) says of its project, by key, until a list asked for since.
    private var refusedCreations: [String: CreationRefusal] = [:]
    enum CreationRefusal { case forbidden, gone }
    /// The new channels of this sign-in, by project. They outlive the sheet, which goes with its workspace.
    let channelCreations = ChannelCreations()
    /// Project channels the search filter offers, including archived ones, by project id.
    /// Archived channels stay out of `projects` but remain searchable while the user may read them.
    public var filterChannels: [String: [ChannelSummary]] { isRefused ? [:] : listedChannels }
    private(set) var listedChannels: [String: [ChannelSummary]] = [:]
    public var conversations: [Conversation] { isRefused ? [] : listedConversations }
    private var listedConversations: [Conversation] = []
    /// The workspace of each channel (lowercased id) that was listed or opened in this sign-in.
    @ObservationIgnored private var homes: [String: String] = [:]
    /// When a channel of an unknown workspace was last asked for that could be read, so it is not of the refused one.
    @ObservationIgnored private var apart: [String: Int] = [:]
    /// The refusal under way is of the workspace: the feeds need not ask for the lists.
    @ObservationIgnored private var isClosingAll = false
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
    /// The current workspace's tasks (UL-634), kept as long as `search`.
    public private(set) var tasks: TaskStore?
    /// Who of the current workspace is online (UL-597), kept as long as `search`.
    private(set) var presence: WorkspacePresence?
    /// The socket is up and its events reach `presence`.
    @ObservationIgnored private var followsPresence = false
    /// What is not saved of each workspace's tasks, by slug, which never changes (UL-636). It outlives the
    /// workspace's store, for the sign-in only.
    private var unsavedTasks: [String: UnsavedTasks] = [:]

    /// The notification centre (UL-670) is of the sign-in, not of a workspace.
    private var keptNotifications: NotificationCenterStore?
    /// The same as `disconnected`, but it ends with the connect itself.
    @ObservationIgnored private(set) var isOffline = false

    /// Told of the channels (lowercased ids) as they are forgotten: `RealtimeStore` has events waiting for them.
    @ObservationIgnored var forgotten: @MainActor (Set<String>) -> Void = { _ in }

    /// What tells the server that the user types in a channel, over the connection of now; nil: there is none.
    /// `RealtimeStore` sets it. Taken at the key press.
    @ObservationIgnored var typingSender: @MainActor (_ channelID: String) -> SendTyping? = { _ in nil }

    private let sessionClient: SessionClient
    /// Of the sign-in at the moment of the call.
    private var client: Client { sessionClient.current }
    /// The unsent messages of the current sign-in; nil when nobody is signed in. Not given at all
    /// (tests, previews), every feed keeps its own in memory.
    @ObservationIgnored private var outbox: (@MainActor () -> Outbox?)?
    /// Open feeds by channel id: the rows and the draft outlive the screen (UL-505). Not
    /// observed: a view asks for its feed while it draws.
    @ObservationIgnored private var conversationNames: [String: [String: String]] = [:]
    /// A conversation's active participants in list order, for the composer suggestions. Names
    /// above keep everyone, so history written by a since-deactivated member still resolves.
    @ObservationIgnored private var conversationMembers: [String: [MentionCandidate]] = [:]
    /// The other person of each direct message, by channel id, while active in the workspace.
    private var directPeers: [String: String] = [:]
    @ObservationIgnored private var feeds: [String: MessageFeed] = [:]
    /// The direct messages and groups that something else than a list has told of: see `expect`.
    @ObservationIgnored private var expected: [String: SavedMessage.ChannelKind] = [:]
    /// The thread open in each window (UL-599). An entry goes with its channel.
    private var shownThreads: [UUID: ThreadTarget] = [:]
    /// The socket is down: also for a feed made meanwhile.
    @ObservationIgnored private var disconnected = false
    /// Channels the lists named once and no longer do, or that were removed (lowercased ids). Nothing
    /// is sent there until a list names them again.
    @ObservationIgnored private var unavailable: Set<String> = []
    /// Of those, the ones removed for certain (`forget`): a list that only lacks a channel may name it
    /// again.
    private var removed: Set<String> = []
    /// When each channel was last removed for certain. It counts until a list or a read that was asked for later has
    /// the channel (`ChannelSightings.lastRead`). Unlike `removed` it outlives a workspace switch, which opens the
    /// composer again before any list has come: see `hasOnlyNewer`. Of its sign-in only: the next one can find
    /// messages that this one could not read.
    @ObservationIgnored private var removedAt: [String: (signIn: Int?, moment: Int)] = [:]
    /// The channels the server refused, listed or not, with a feed or without, for whoever shows something of them. One
    /// with a feed is here until that is let in (`MessageFeed.accessRefused`), another until a list asked for since names
    /// it, or its next feed is let in.
    private var refused: [String: Refusal] = [:]
    private struct Refusal {
        /// The order in which it was heard: a list asked for before that says nothing.
        let heard: Int
        /// A list asked for since names the channel. The row, the title, the search and "Saved" follow this: the lists
        /// know who is in a channel.
        var isNamed = false
    }
    /// The leaves that are out, by channel, and the newest refusal heard meanwhile: when it was asked for and heard.
    @ObservationIgnored private var leavesOut: [String: Set<Int>] = [:]
    @ObservationIgnored private var heldRefusals: [String: (asked: Int, heard: Int)] = [:]
    /// When the newest lists were asked for, by each channel that they name.
    @ObservationIgnored private var namedAt: [String: Int] = [:]
    /// Removed while there was no outbox to take their messages and drafts from.
    @ObservationIgnored private var lostBeforeProfile: Set<String> = []
    /// The number of each channel's last removal, kept when the channel comes back and over a
    /// workspace switch: a request that was out tells by it that one came meanwhile.
    private var lastRemovals: [String: Int] = [:]
    /// How often a list named a channel that was not listed here.
    @ObservationIgnored private var listings: [String: Int] = [:]
    /// See `changeCount`.
    private var changeCounts: [String: Int] = [:]
    /// The screens with a list of their own, as long as they are open.
    @ObservationIgnored private var screens: [Screen] = []
    private struct Screen { weak var reader: (any ReadsOnConnect)? }

    func tellOfConnects(_ reader: any ReadsOnConnect) {
        screens.removeAll { $0.reader == nil }
        screens.append(Screen(reader: reader))
    }
    /// The number of the last removal of any channel.
    @ObservationIgnored private(set) var removalCount = 0
    /// The new group being created in each workspace, by slug, and the sign-in it is of (UL-1060). It outlives
    /// the sheet, which goes with its workspace.
    @ObservationIgnored private var groupAttempts: [String: (signIn: Int, attempt: CreateAttempt<Set<String>>)] = [:]
    /// Which request last named each channel (lowercased ids), kept once it is no longer listed: the
    /// "Saved" list may still show its rows, and that request's answer says when it was lost.
    @ObservationIgnored private var listSources: [String: ListSource] = [:]
    private enum ListSource { case project(String), directMessages, groups }
    /// Saved-mark stores by channel id, lowercased. They outlive individual feeds: the Saved
    /// screen and every incarnation of a channel's feed share one per-message write queue.
    @ObservationIgnored private var savedStores: [String: ChannelSavedMessages] = [:]
    /// Of the sign-in, like the server's limit.
    @ObservationIgnored private var savedPause = ListsPause()
    /// Unread counters by channel id, lowercased: the server's answers and the live events.
    @ObservationIgnored private var ledgers: [String: UnreadLedger] = [:]
    /// Counts handled messages, so a list answer knows which came after its request.
    @ObservationIgnored private var eventClock = 0
    /// Answers of the lists' requests so far; tests wait on it.
    @ObservationIgnored private(set) var listAnswers = 0
    @ObservationIgnored private var loadsInFlight = 0
    private let leftBehind = RestOfLists.LeftBehind()
    /// The one reload somebody asked for (an uncertain count or own message), not started yet.
    /// `askedAt` is the load generation then: an answer to a later request settles it as well.
    /// `afterFailure`: the last load failed, so nothing may hurry this one.
    @ObservationIgnored private var wantedReload: (askedAt: Int, due: ContinuousClock.Instant, afterFailure: Bool)?
    /// The newest load whose answer was applied.
    private var answeredGeneration = 0

    /// The number of the last request for the lists.
    var listsAsked: Int { generation }
    /// Lists asked for after that number have come.
    func listsAnswered(after asked: Int) -> Bool { answeredGeneration > asked }
    @ObservationIgnored private var reloadTimer: Task<Void, Never>?
    /// The pause before the next settling reload, and when the last one was asked for.
    @ObservationIgnored private var settlePause = ChannelDirectory.firstSettlePause
    @ObservationIgnored private var settleAskedAt: ContinuousClock.Instant?
    private static let firstSettlePause: Duration = .seconds(2)
    private static let longestSettlePause: Duration = .seconds(60)
    /// Asked for again within this time, the pause doubles.
    private static let settleBackoffWindow: Duration = .seconds(120)
    private let clock: any PauseClock
    var pauses: any PauseClock { clock }
    /// For the files attached in the composers (UL-614).
    private let uploads: UploadSupport
    /// Archived project channels by lowercased id. They stay out of the sidebar, but an open one
    /// keeps reading its history and must not offer actions that change it.
    private var archivedChannels: Set<String> = []
    /// An answer for an older load (another workspace, or a sign-out since) is dropped.
    private var generation = 0
    /// Bumped when the workspace or the session ends: a load from before says nothing about now.
    @ObservationIgnored private var scope = 0
    @ObservationIgnored private(set) lazy var lostChannels = LostChannels(directory: self, clock: clock)

    public init(
        client: SessionClient, outbox: (@MainActor () -> Outbox?)? = nil, uploads: UploadSupport = UploadSupport(),
        clock: any PauseClock = SystemPauseClock()
    ) {
        sessionClient = client
        self.uploads = uploads
        self.clock = clock
        guard let outbox else { return }
        // Whoever makes the outbox asks for the lost channels at once (`SessionStore.onProfile`), so it has this before
        // its first answer comes.
        self.outbox = { [weak self] in
            let found = outbox()
            if let self, let found, found.onRefused == nil {
                let signIn = sessionClient.signIn
                found.onRefused = { [weak self] channelID, moment in
                    guard let self, sessionClient.signIn == signIn else { return }
                    noteRefused(channelID, askedAt: moment)
                }
                found.isHeld = { [weak self] channelID in
                    guard let self, sessionClient.signIn == signIn else { return false }
                    return isInRefusedWorkspace(channelID)
                }
                found.workspaceOf = { [weak self] channelID in
                    guard let self, sessionClient.signIn == signIn else { return nil }
                    return homes[channelID.lowercased()]
                }
            }
            return found
        }
    }

    /// The server refused the workspace on screen, and no lists asked for since have come: nothing of it shows, neither
    /// names nor messages. What was read is kept, and so is what is not sent.
    public var isRefused: Bool { workspaceSlug.map(isRefused) ?? false }

    private func isRefused(_ slug: String) -> Bool { unsavedTasks[slug]?.workspace.hidesLists == true }

    /// What was asked for before this moment is not shown any more, though the workspace may be open again.
    var lastRefusalAt: Int { workspaceSlug.flatMap { unsavedTasks[$0]?.workspace.refusedAt } ?? 0 }

    /// An answer asked for before the last refusal was heard changes nothing: it shows, takes away and fails nothing. Whoever
    /// drops it asks once more.
    func maySpeak(askedAt: Int) -> Bool { askedAt >= lastRefusalAt }

    private var refusalWatch: RefusalWatch {
        RefusalWatch(isRefused: { [weak self] in self?.isRefused == true }, maySpeak: { [weak self] in self?.maySpeak(askedAt: $0) == true })
    }

    /// The keys of the projects by the last lists: for asking again, not for showing.
    public var projectKeys: [String] { listedProjects.map(\.key) }

    /// Nothing written in the channel leaves while its workspace is refused, whichever workspace is on screen. One whose
    /// workspace nobody knows (a record of an older version) may be of the refused one, until the server lets the reader
    /// read it: `LostChannels` asks.
    func isInRefusedWorkspace(_ channelID: String) -> Bool {
        let id = channelID.lowercased()
        return home(of: id).map(isRefused) ?? (isRefused && apart[id] ?? 0 < lastRefusalAt)
    }

    func isRefused(_ ticket: RequestTicket) -> Bool { isRefused(ticket.slug) }

    private func home(of id: String) -> String? { homes[id] ?? outbox?()?.storedWorkspaces[id] }

    public var isEmpty: Bool {
        chatProjects.allSatisfy(\.channels.isEmpty) && conversations.isEmpty
    }

    /// The name to show for a channel or conversation id, if it is listed. An archived channel is
    /// named too (`isArchived` marks it). A closed channel has no name until a list
    /// asked for since names it (`hidesName`).
    public func title(for id: String) -> String? {
        guard !hidesName(id) else { return nil }
        let id = id.lowercased()
        for channels in filterChannels.values {
            if let channel = channels.first(where: { $0.id.lowercased() == id }) { return channel.name }
        }
        return conversations.first { $0.id.lowercased() == id }?.title
    }

    /// Goes to the workspace at once, for whoever opens something in it with nothing awaited in between. The shell loads the
    /// lists once it has followed.
    func enter(workspace slug: String) {
        guard workspaceSlug != slug else { return }
        // A load of the workspace that is left changes nothing any more.
        generation += 1
        begin(slug)
    }

    private func begin(_ slug: String) {
        guard workspaceSlug != slug else { return }
        // Never show one workspace's channels under another's name.
        scope += 1
        listedProjects = []
        listedConversations = []
        retireSavedState()
        retireFeeds()
        conversationNames = [:]
        conversationMembers = [:]
        directPeers = [:]
        listSources = [:]
        ledgers = [:]
        dropWantedReload()
        forgetDoubt()
        archivedChannels = []
        listedChannels = [:]
        search?.retire()
        search = MessageSearch(client: client, workspaceSlug: slug, seen: noteSeen)
        workspaceSlug = slug
        tasks?.retire()
        tasks = requestTicket().flatMap { ticket in
            unsavedTasks(for: slug).map { TaskStore(directory: self, ticket: ticket, unsaved: $0) }
        }
        presence = requestTicket().map { WorkspacePresence(directory: self, ticket: $0) }
        search?.onRefused = workspaceRefused()
        search?.watch = refusalWatch
        search?.clock = clock
        search?.isConnected = isConnected
        if followsPresence { presence?.load() }
        loadedSlug = nil
        loadFailure = nil
    }

    /// True when the lists are at least as new as this request. A load that a newer one replaced
    /// says false while that one is still under way, and for good once its workspace or session has
    /// ended: what another one's lists answered is not its success.
    @discardableResult
    public func load(workspace slug: String) async -> Bool {
        generation += 1
        loadsInFlight += 1
        defer {
            loadsInFlight -= 1
            startWantedReload()
        }
        let started = generation
        // Also after a failure: the channels have their own answers.
        defer { if started == generation { lostChannels.ask() } }
        let askedAt = SavedOrder.next()
        let requestedAt = eventClock
        begin(slug)
        let startedScope = scope
        do {
            let client = self.client
            let sightings = sessionClient.sightings
            // Each keeps its failure until all have answered: a refusal is of the whole workspace, and the
            // first failure would cancel the list that brings it.
            // With the moment each came: what it says was read before that. The channels of a project are asked for
            // after the projects, so they also bring the moment of asking.
            // One that brings no answer at all is not waited for that long: see `RestOfLists`.
            let rest = RestOfLists(clock: clock, leftBehind: leftBehind)
            let ticket = requestTicket()
            defer { rest.ended() }
            async let projectList = outcome(of: started, askedAt, rest, ticket) {
                let list = try await client.projectList(path: .init(slug: slug)).ok.body.json
                try rest.checkInTime()
                return (list, await self.noteAnswer())
            }
            async let directMessages = outcome(of: started, askedAt, rest, ticket) {
                let list = try await client.channelListDirectMessages(path: .init(slug: slug)).ok.body.json
                try rest.checkInTime()
                await sightings.note(list.map(\.channelId))
                await sightings.noteRead(list.map(\.channelId), askedAt: askedAt)
                return (list, await self.noteAnswer())
            }
            async let groups = outcome(of: started, askedAt, rest, ticket) {
                let list = try await client.channelListGroupConversations(path: .init(slug: slug)).ok.body.json
                try rest.checkInTime()
                await sightings.note(list.map(\.channelId))
                await sightings.noteRead(list.map(\.channelId), askedAt: askedAt)
                return (list, await self.noteAnswer())
            }

            let projectsOutcome = await projectList
            let channelsOutcome = await outcome(of: started, askedAt, rest, ticket, tellsItself: true) { try await withThrowingTaskGroup(
                of: ProjectList.self
            ) { group in
                for (index, project) in try projectsOutcome.get().0.enumerated() {
                    group.addTask {
                        let askedAt = await SavedOrder.next()
                        do {
                            let answer = try await client.channelList(path: .init(slug: slug, key: project.key))
                                .ok.body.json
                            try rest.checkInTime()
                            await sightings.note(answer.map(\.id))
                            await sightings.noteRead(answer.map(\.id), askedAt: askedAt)
                            let answeredAt = await self.noteAnswer()
                            let archived = answer.compactMap { $0.archivedAt == nil ? nil : $0.id.lowercased() }
                            return (
                                index: index, summaries: answer.compactMap(Self.summaryWithUnread), archived: archived,
                                filter: answer.compactMap(Self.channelSummary), states: answer.compactMap(Self.unreadState),
                                askedAt: askedAt, answeredAt: answeredAt, isRead: true)
                        } catch let error where error.apiError?.status == 404 && !Self.namesWorkspace(error) {
                            // Deleted, or the membership ended, since the project list: skip it. Told at once, as these
                            // lists may not be used: newer ones have come, or another one has failed.
                            await self.projectNotFound(project.key, askedAt, ticket)
                            return Self.skipped(index, askedAt, rest.isGivenUp ? askedAt : await self.noteAnswer())
                        } catch let error where Self.isRefusal(error) {
                            // Here, as only the first failure of several lists leaves the group.
                            await self.listRefused(of: rest.isGivenUp ? nil : started, askedAt, ticket)
                            throw error
                        } catch where rest.isGivenUp {
                            // Thrown, it would cancel the other projects' lists, and a refusal among them is all that
                            // is still waited for. A refusal itself may: one is enough.
                            return Self.skipped(index, askedAt, askedAt)
                        }
                    }
                }
                var byIndex: [Int: (summaries: [(ChannelSummary, ChannelUnread)], archived: [String], filter: [ChannelSummary], states: [(String, ChannelUnread)], askedAt: Int, answeredAt: Int, isRead: Bool)] = [:]
                for try await result in group {
                    byIndex[result.index] = (result.summaries, result.archived, result.filter, result.states, result.askedAt, result.answeredAt, result.isRead)
                }
                return byIndex
            } }
            let (directOutcome, groupsOutcome) = await (directMessages, groups)
            let failures = [projectsOutcome.failure, channelsOutcome.failure, directOutcome.failure, groupsOutcome.failure]
                .compactMap(\.self)
            let gone = ((try? directOutcome.get())?.0 ?? []).filter { !$0.peer.active }.map(\.peer.userId)
                + ((try? groupsOutcome.get())?.0 ?? []).flatMap { $0.participants.filter { !$0.active }.map(\.userId) }
            // Of a list that was given up the failure is another one's.
            if let failure = failures.first(where: { !Self.isCancellation($0) }) ?? failures.first {
                // True whatever the others said. What was asked for or heard later wins, so an older load does no harm.
                presence?.peopleGone(gone, askedAt: askedAt)
                throw failure
            }
            let (listed, projectsAnsweredAt) = try projectsOutcome.get()
            let channels = try channelsOutcome.get()
            let loadedProjects = listed.enumerated().map { index, project in
                ProjectChannels(
                    id: project.id, key: project.key, name: project.name,
                    channels: (channels[index]?.summaries ?? []).map(\.0), canCreateChannel: project.canCreateChannel,
                    channelsAreRead: channels[index]?.isRead ?? false)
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
            let ((dms, directAnsweredAt), (groupList, groupsAnsweredAt)) = try (directOutcome.get(), groupsOutcome.get())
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
            guard started == generation else {
                return startedScope == scope && answeredGeneration >= started
            }
            conversationNames = names
            conversationMembers = members
            directPeers = Dictionary(
                dms.filter(\.peer.active).map { ($0.channelId.lowercased(), $0.peer.userId) },
                uniquingKeysWith: { first, _ in first })
            archivedChannels = archived
            // An open conversation feed keeps its draft; only who it can name changes.
            for (id, feed) in feeds {
                if let roster = members[id] { feed.updateConversationRoster(roster, names: names[id] ?? [:]) }
            }
            // A list answer can have been read before a live event or a mark that already changed
            // the local state: the ledger decides what it still says.
            for id in ledgers.keys where unread[id] == nil { ledgers[id]?.unlist() }
            if let wanted = wantedReload, wanted.askedAt < started { wantedReload = nil }
            var uncertain = false
            for (id, state) in unread {
                let change = ledgers[id, default: UnreadLedger()].loaded(state, requestedAt: requestedAt)
                uncertain = uncertain || change == .uncertain || ledgers[id]?.mayBeTooLow == true
            }
            answeredGeneration = started
            if uncertain { settleCounts() }
            // A channel that was listed and no longer is was lost while its event was missed.
            let listedBefore = listedChannels.values.joined().map(\.id) + listedConversations.map(\.id)
            let listedNow = Set(channelsForFilter.values.joined().map(\.id) + loadedConversations.map(\.id))
            // First: what these lists bring shows only if they let the reader in.
            let wasRefused = isRefused(slug)
            let isLetIn = unsavedTasks(for: slug)?.workspace.listed(askedAt: askedAt) ?? true
            listedChannels = channelsForFilter
            listedProjects = loadedProjects
            // This load is the newest, so it was asked for after every refusal: see `creationRefused`.
            refusedCreations = [:]
            listedConversations = loadedConversations
            let lost = listedBefore.filter { !listedNow.contains($0) }
            search?.forget(channels: lost)
            for (projectID, named) in channelsForFilter {
                for channel in named { listSources[channel.id.lowercased()] = .project(projectID) }
            }
            for conversation in loadedConversations {
                listSources[conversation.id.lowercased()] = conversation.isGroup ? .groups : .directMessages
            }
            let projectAnsweredAt = Dictionary(
                listed.enumerated().map { ($1.id, channels[$0]?.answeredAt ?? projectsAnsweredAt) },
                uniquingKeysWith: { first, _ in first })
            let listedIDs = Set(listedNow.map { $0.lowercased() })
            for id in listedIDs { homes[id] = slug }
            outbox?()?.noteReadable(listedIDs, askedAt: askedAt)
            lostChannels.noteMissing(lost.map { $0.lowercased() })
            // Those the reader is in. Only their tasks can be read, while a workspace admin sees the others here too. In
            // this list `canCreateChannel` says just that, a row in `project_members`; the web reads it so. Channels
            // that are not read were refused with a 404: after any other failure, or late, no lists come at all.
            let joined = loadedProjects.filter { $0.canCreateChannel && $0.channelsAreRead }.map(\.key)
            let answeredAt = channels.values.map(\.answeredAt).reduce(
                max(projectsAnsweredAt, directAnsweredAt, groupsAnsweredAt), max)
            tasks?.listed(
                projects: Set(listed.map(\.key)), joined: Set(joined), channels: listedIDs, lost: Set(lost.map { $0.lowercased() }),
                askedAt: askedAt, answeredAt: answeredAt)
            if isLetIn {
                notifications?.listed(
                    slug, projects: Set(listed.map(\.key)), joined: Set(joined), channels: listedIDs, answeredAt: answeredAt)
            }
            savedMessagesList?.forget(
                channels: listSources.filter { !listedIDs.contains($0.key) }.mapValues { source in
                    switch source {
                    // A project that is gone itself: the project list said so.
                    case .project(let id): projectAnsweredAt[id] ?? projectsAnsweredAt
                    case .directMessages: directAnsweredAt
                    case .groups: groupsAnsweredAt
                    }
                })
            for id in listedIDs.subtracting(listedBefore.map { $0.lowercased() }).union(unavailable.intersection(listedIDs)) {
                listings[id, default: 0] += 1
            }
            // An archived channel is still listed and stays as it is.
            // A missing channel may be back in the next answer, so its feed only waits, with the
            // draft and the unsent messages. `channel:removed` ends it, or the server's word about the
            // channel (`LostChannels`).
            for id in lost.map({ $0.lowercased() }) {
                unavailable.insert(id)
                feeds[id]?.suspend()
            }
            for id in unavailable.intersection(listedNow.map { $0.lowercased() }) {
                makeAvailable(id)
            }
            // Kept for a refusal still on its way: one asked for before these lists hides no name.
            namedAt = Dictionary(uniqueKeysWithValues: listedIDs.map { ($0, askedAt) })
            for list in channels.values {
                for channel in list.filter { namedAt[channel.id.lowercased()] = list.askedAt }
            }
            for (id, refusal) in refused where listedIDs.contains(id) {
                if refusal.heard > namedAt[id] ?? 0 {
                    // The refusal came while these lists were on their way.
                    if isLetIn { settleCounts() }
                } else if let feed = feeds[id] {
                    refused[id]?.isNamed = true
                    feed.noteListed()
                } else {
                    refused[id] = nil
                }
            }
            // Lists of before a refusal can lack what the next ones have.
            if isLetIn { search?.keepFilters(within: listedChannels) }
            // The rows came with the server's counts of list-read time; a mark or a live message
            // since has already moved them, so the rows take the merged counts, not the raw ones.
            for id in unread.keys {
                feeds[id]?.noteServerCounts()
                publishUnread(id)
            }
            for feed in feeds.values { feed.noteListsLoaded() }
            presence?.listsLoaded(gone: gone, askedAt: askedAt, isLive: followsPresence)
            loadedSlug = slug
            loadFailure = nil
            if unconfirmed.isConfirmed(by: askedAt) {
                unconfirmed.settle()
                listsAreHidden = false
            }
            tellLists(lost: Set(lost.map { $0.lowercased() }))
            // Not let in: a refusal came while they were on their way, and has had them asked for once more.
            // What was held is not only of this workspace's refusal: these lists may tell where an old message belongs.
            if isLetIn { outbox?()?.sendHeld() }
            if isLetIn, wasRefused {
                for feed in feeds.values { feed.noteWorkspaceBack() }
                search?.workspaceIsBack()
                savedMessagesList?.workspaceIsBack()
            }
            return true
        } catch {
            guard started == generation else {
                return startedScope == scope && answeredGeneration >= started
            }
            oweReload(slug)
            // Cancelled (a workspace switch, a refresh gesture let go): not a failure to show.
            guard !Task.isCancelled, !Self.isCancellation(error) else { return false }
            loadFailure = WorkspaceFailure(error)
            // Without a connection they stay, unlike other lists: what the phone knows of the chats has to do then.
            if unconfirmed.isInDoubt, unconfirmed.isConfirmed(by: askedAt) { hideLists() }
            return false
        }
    }

    /// The channels of one project, in one load.
    private typealias ProjectList = (
        index: Int, summaries: [(ChannelSummary, ChannelUnread)], archived: [String], filter: [ChannelSummary],
        states: [(String, ChannelUnread)], askedAt: Int, answeredAt: Int, isRead: Bool
    )

    /// The server had no list, or none that is still used.
    private nonisolated static func skipped(_ index: Int, _ askedAt: Int, _ answeredAt: Int) -> ProjectList {
        (index, [], [], [], [], askedAt, answeredAt, false)
    }

    /// What became of a request of the list load number [load]. A refusal is told at once, unless the request [tellsItself].
    private func outcome<Answer: Sendable>(
        of load: Int, _ askedAt: Int, _ rest: RestOfLists, _ ticket: RequestTicket?, tellsItself: Bool = false,
        _ request: @escaping @Sendable () async throws -> Answer
    ) async -> Result<Answer, any Error> {
        let result = await rest.result(of: request) { [weak self] error in
            if !tellsItself, Self.isRefusal(error) { await self?.listRefused(of: nil, askedAt, ticket) }
        }
        if let error = result.failure {
            if Self.isRefusal(error) {
                if !tellsItself { listRefused(of: load, askedAt, ticket) }
            } else if !Self.isCancellation(error) {
                rest.oneFailed()
            }
        }
        return result
    }

    /// The workspace was refused to a list of the load number [load]; nil: that load no longer waited for it. It counts
    /// also when newer loads have begun or come.
    private func listRefused(of load: Int?, _ askedAt: Int, _ ticket: RequestTicket?) {
        if let ticket { workspaceRefused(to: ticket, askedAt: askedAt, by: load == generation ? .lists : .other) }
    }

    /// The channels of the project were not found, to whichever load. Lists that are used say the rest.
    private func projectNotFound(_ projectKey: String, _ askedAt: Int, _ ticket: RequestTicket?) {
        guard let ticket, isSameSignIn(ticket) else { return }
        projectLost(projectKey, ticket, askedAt: askedAt)
        unsavedTasks[ticket.slug]?.store?.doubt(projectKey, askedAt: askedAt)
    }

    private func noteAnswer() -> Int {
        listAnswers += 1
        return SavedOrder.next()
    }

    /// The feed of [channelID] in the current workspace, made once and kept while the workspace is.
    public func feed(for channelID: String, authorID: String) -> MessageFeed? {
        guard let workspaceSlug else { return nil }
        let id = channelID.lowercased()
        if let feed = feeds[id] { return feed }
        let unsent = outbox?()
        // Signed out: what is written now would belong to nobody.
        if outbox != nil, unsent == nil { return nil }
        let feed = MessageFeed(
            client: client, workspaceSlug: workspaceSlug, channelID: id, authorID: authorID,
            conversationNames: conversationNames[id] ?? (expected[id] == nil ? nil : [:]), conversationMembers: conversationMembers[id],
            conversationIsGroup: listedConversations.first { $0.id.lowercased() == id }?.isGroup ?? (expected[id] == .group),
            unread: ledgers[id]?.state, provenEnd: ledgers[id]?.provenEnd ?? 0,
            saved: savedStore(for: id), outbox: unsent, uploads: uploads,
            tasks: tasks?.unsaved.ledger, clock: clock,
            eventClock: { [weak self] in self?.eventClock ?? 0 },
            onRead: { [weak self] state, requestedAt in
                self?.applyRead(
                    channelID: channelID, lastReadSeq: state.lastReadSeq, unreadCount: state.unreadCount,
                    mentionCount: state.mentionCount, requestedAt: requestedAt)
            },
            onDoubt: { [weak self] newest in self?.noteDoubt(id, newest: newest) },
            onChanged: { [weak self] message in self?.savedMessagesList?.applyMessage(message) })
        feed.pins.isConnected = isConnected
        feed.isRemoved = { [weak self] in self?.removed.contains(id) ?? false }
        feed.onRefused = { [weak self] refusal in
            guard let self else { return }
            refused[id] = refusal.map { Refusal(heard: $0.heard) }
            guard let refusal else { return }
            notifications?.lost([.channel(id)], askedAt: refusal.asked)
            // A list that was asked for later has named the channel: one more tells what holds now.
            if namedAt[id] ?? 0 > refusal.asked, !isClosingAll { settleCounts() }
        }
        let signIn = sessionClient.signIn
        feed.onRefusedLate = { [weak self] moment in
            // Another person may be signed in by now, or the same one again.
            guard let self, sessionClient.signIn == signIn else { return }
            noteRefused(id, askedAt: moment)
        }
        feed.changes.onWorkspaceRefused = workspaceRefused()
        feed.isArchived = { [weak self] in self?.isArchived(id) ?? false }
        feed.allowsReactions = { [weak self] in self?.allowsReactions(id) ?? false }
        feed.uploads.onAccess = { [noteSeen] in noteSeen([id]) }
        // The upload can outlive its feed.
        feed.uploads.onRefused = { [weak feed, late = feed.onRefusedLate] moment in
            if let feed { feed.noteRefused(askedAt: moment) } else { late(moment) }
        }
        if let ledger = ledgers[id] { tellFacts(of: ledger, to: feed) }
        // A view that still shows a removed channel asks for a feed again.
        if unavailable.contains(id) { feed.suspend() }
        if disconnected { feed.noteDisconnected() }
        homes[id] = home(of: id) ?? workspaceSlug
        // Of a refused workspace: its own page opens it, and the next lists have that asked for.
        if isRefused, refused[id] == nil { refused[id] = Refusal(heard: SavedOrder.next()) }
        if refused[id] != nil { feed.startClosed() }
        feeds[id] = feed
        return feed
    }

    /// The open feeds, for a catch-up after a reconnect (UL-506). Ones whose channel is not listed
    /// are left out: the server refuses them, and they catch up when it returns.
    public var openFeeds: [MessageFeed] { feeds.values.filter(\.canSend) }

    /// The app as a whole came back to the front, not one of its windows.
    public func noteAppReturned() {
        for feed in feeds.values { feed.noteAppReturned() }
    }

    /// The thread [window] shows, as long as its channel is there. It becomes nil by itself when the
    /// channel is removed: the window closes the thread then.
    public func shownThread(in window: UUID) -> ThreadTarget? { shownThreads[window] }

    /// [window] opened [thread], or closed the one it had (nil). False: there is no such channel here.
    @discardableResult
    public func showThread(_ thread: ThreadTarget?, in window: UUID) -> Bool {
        let id = thread?.channelID.lowercased()
        for (channelID, feed) in feeds { feed.showThread(channelID == id ? thread?.rootID : nil, in: window) }
        let found = id.map { feeds[$0] != nil } ?? true
        shownThreads[window] = found ? thread : nil
        return found
    }

    /// The window is gone, and its screens may not have said so.
    public func windowClosed(_ window: UUID) {
        shownThreads[window] = nil
        for feed in feeds.values { feed.windowClosed(window) }
        tasks?.windowClosed(window)
        notifications?.disappear(in: window)
    }

    /// The socket went down. Every feed learns it, also one whose channel is not listed now: it may be
    /// listed again before the socket is back.
    func noteDisconnected() {
        disconnected = true
        isOffline = true
        eventsStopped()
        notifications?.disconnected()
        lostChannels.noteDisconnected()
        for feed in feeds.values { feed.noteDisconnected() }
    }

    func noteReconnected() {
        disconnected = false
        lostChannels.noteConnected()
        for feed in feeds.values { feed.noteReconnected() }
    }

    /// The socket is up. What the feeds do waits for the catch-up (`noteReconnected`). The lists wait for nothing: their old
    /// rows have two seconds from now (`UnconfirmedRows`).
    func noteConnected() {
        isOffline = false
        notifications?.connected()
        connectLists()
        savedMessagesList?.connected()
        tasks?.connected()
        search?.connected()
        for screen in screens { screen.reader?.connected() }
        for feed in feeds.values { feed.pins.connected(reads: feed.canSend) }
    }

    private var isConnected: @MainActor () -> Bool { { [weak self] in self?.isOffline == false } }

    /// Connected, and `presence:changed` is handled from here on.
    func followPresence() {
        followsPresence = true
        presence?.load()
    }

    /// The lists and the open feeds are complete. The first catch-up of a connection ends before
    /// `followPresence`; after that one, this is a retry that is through.
    func catchUpCompleted() {
        if followsPresence { presence?.retry() }
        notifications?.recovered()
    }

    /// The events stopped: nobody is known to be online, or to type.
    func eventsStopped() {
        followsPresence = false
        presence?.disconnected()
        for feed in feeds.values { feed.typing.clear() }
    }

    /// The server says that the reader is not in the workspace. A 403 of the account says nothing of it.
    nonisolated static func isRefusal(_ error: any Error) -> Bool {
        [403, 404].contains(error.apiError?.status) && !error.isOfAccount
    }

    /// The refusal of a request about a part of the workspace is of the whole.
    nonisolated static func namesWorkspace(_ error: any Error) -> Bool {
        error.apiError?.code == "workspace.not_found"
    }

    /// Known to be online now. False says nothing: the person is offline, or it is not known.
    public func isOnline(_ userID: String) -> Bool { presence?.isOnline(userID) == true }

    /// The same of the other person in a direct message. A group has no such mark, as on the web, and
    /// nothing is said of somebody who left the workspace.
    public func isPeerOnline(in channelID: String) -> Bool {
        !hidesName(channelID) && directPeers[channelID.lowercased()].map(isOnline) == true
    }

    /// The channel is closed to the reader (`MessageFeed.isClosed`): nothing from inside it is shown.
    public func isClosed(_ channelID: String) -> Bool {
        let id = channelID.lowercased()
        if removed.contains(id) || refused[id] != nil { return true }
        // A feed that is open has read its channel since.
        return isRefused && feeds[id] == nil
    }

    /// The channel is closed, and no list asked for since the refusal names it: its row, its name and what the
    /// lists, the search and "Saved" have of it are hidden. They come back before the feed does, which waits for a
    /// read of its own.
    public func hidesName(_ channelID: String) -> Bool {
        let id = channelID.lowercased()
        return isRefused || removed.contains(id) || refused[id]?.isNamed == false || isInGoneProject(id)
    }

    /// A creation found the project of the channel gone, and no list was read since.
    private func isInGoneProject(_ id: String) -> Bool {
        refusedCreations.contains { key, refusal in
            refusal == .gone && listedProjects.contains { project in
                project.key == key && listedChannels[project.id]?.contains { $0.id.lowercased() == id } == true
            }
        }
    }

    /// The entries of "Saved" that may show. nil: nothing is loaded.
    public func shown(_ list: SavedMessagesList) -> [SavedMessage]? {
        list.items?.filter { !hidesName($0.channelID) }
    }

    public enum SavedNote: Equatable, Sendable {
        case nothingSaved
        /// What is loaded is all in channels whose name is hidden.
        case allHidden
    }

    /// What "Saved" says in place of entries. nil: there are some, nothing is loaded yet, or a page or a retry that
    /// can bring some is offered (with hidden ones the reader is told all the same).
    public func savedNote(_ list: SavedMessagesList) -> SavedNote? {
        guard let items = list.items, shown(list)?.isEmpty == true else { return nil }
        if !items.isEmpty || !list.refused.isEmpty { return .allHidden }
        return list.hasMore || list.loadFailure != nil ? nil : .nothingSaved
    }

    /// `filterChannels` without the ones whose name is hidden.
    public var searchableChannels: [String: [ChannelSummary]] {
        filterChannels.mapValues { $0.filter { !hidesName($0.id) } }
    }

    /// What a search can be narrowed to. Nil while the workspace is refused or the lists are hidden: that takes no filter away,
    /// and the end of it is a change also when nothing is on offer then.
    public var searchOffer: [String: [ChannelSummary]]? { isRefused || listsAreHidden ? nil : searchableChannels }

    /// "Try again" of a screen about a closed channel: only a read of its feed opens it, or of the lists without one.
    func reopen(_ channelID: String) async {
        guard isClosed(channelID) else { return }
        if let feed = keptFeed(channelID) { await feed.retryOpen() } else { await reload() }
    }

    /// "Try again" on the closed screen of [feed], or of a thread in it. The lists come first: a channel that the
    /// reader was removed from is open again once they name it.
    public func retryClosed(_ feed: MessageFeed) async {
        feed.renewTries()
        await reload()
        if feed.isClosed { await feed.retryOpen() }
    }

    /// The feed of [channelID] if it is open and its channel available.
    public func openFeed(_ channelID: String) -> MessageFeed? {
        feeds[channelID.lowercased()].flatMap { $0.canSend ? $0 : nil }
    }

    /// The feed of [channelID] even while the lists miss its channel: an edit or a deletion that
    /// still comes must reach the rows it keeps.
    public func keptFeed(_ channelID: String) -> MessageFeed? { feeds[channelID.lowercased()] }

    /// The server refused the channel to a request of this sign-in that was asked for at [moment], from a screen, from the
    /// outbox or from a feed that is over: the feed there is now closes, until its own read. Without a feed the lists are
    /// read once, and until they or a new feed's page have come nothing of the channel shows. A leave that is out decides
    /// first: once it has succeeded the channel goes as one that was left.
    public func noteRefused(_ channelID: String, askedAt moment: Int) {
        let id = channelID.lowercased()
        notifications?.lost([.channel(id)], askedAt: moment)
        guard leavesOut[id] == nil else {
            return heldRefusals[id] = (max(heldRefusals[id]?.asked ?? 0, moment), SavedOrder.next())
        }
        if let feed = feeds[id] { return feed.noteRefused(askedAt: moment) }
        savedStores[id]?.noteChannelRefused(askedAt: moment)
        refused[id] = Refusal(heard: SavedOrder.next())
        // Another workspace's channel, or lists that are on their way: those ask again when they name it.
        if listedIDs.contains(id) { settleCounts() }
    }

    /// A leave of the channel goes out: what is refused until `endHold` waits for its end.
    func holdRefusals(of channelID: String, _ ticket: RequestTicket) -> Int {
        let number = SavedOrder.next()
        if isSameSignIn(ticket) { leavesOut[channelID.lowercased(), default: []].insert(number) }
        return number
    }

    /// A leave of the channel is out, of any window.
    func isLeaving(_ channelID: String) -> Bool { leavesOut[channelID.lowercased()] != nil }

    /// The last leave that was out tells when the refusal heard meanwhile was asked for; nil: there is none to tell.
    func endHold(_ number: Int, of channelID: String) -> Int? {
        let id = channelID.lowercased()
        // Of a sign-in that is over.
        guard leavesOut[id]?.remove(number) != nil else { return nil }
        // Another one that is still out can hear that the reader is in the channel.
        guard leavesOut[id]?.isEmpty == true else { return nil }
        leavesOut[id] = nil
        return heldRefusals.removeValue(forKey: id)?.asked
    }

    /// The reader is in the channel, says an answer asked for at [moment]. A refusal heard since is not taken back.
    func dropHeldRefusal(of channelID: String, before moment: Int) {
        let id = channelID.lowercased()
        if let held = heldRefusals[id], held.heard < moment { heldRefusals[id] = nil }
    }

    /// The channel's saved-mark store, made once for the workspace and shared by the feed and
    /// the "Saved" screen. Its own queue therefore survives the feed being closed or recreated.
    private func savedStore(for channelID: String) -> ChannelSavedMessages {
        let id = channelID.lowercased()
        if let store = savedStores[id] { return store }
        let signIn = sessionClient.signIn
        let store = ChannelSavedMessages(
            client: client, channelID: id, clock: clock, pause: savedPause,
            onWriteSettled: { [weak self] _ in self?.savedMessagesList?.savedWriteSettled() },
            onAccess: { [weak self] isOpen in self?.savedMessagesList?.noteAccess(id, isOpen: isOpen) },
            onRefused: { [weak self] moment in
                guard let self, sessionClient.signIn == signIn else { return }
                noteRefused(id, askedAt: moment)
            })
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
            client: client, workspaceSlug: workspaceSlug, clock: clock, pause: savedPause,
            channelSaves: { [weak self] channelID in
                guard let self else { return ChannelSavedMessages(client: client, channelID: channelID) }
                return savedStore(for: channelID)
            }, allSaves: { [weak self] in self.map { Array($0.savedStores.values) } ?? [] }, seen: noteSeen)
        (list.onRefused, list.watch, list.isConnected) = (workspaceRefused(), refusalWatch, isConnected)
        savedMessagesList = list
        return list
    }

    /// For a read of the current workspace that is not a list: refused, it says the same to the tasks. It is given
    /// when it was asked for.
    private func workspaceRefused() -> @MainActor (Int) -> Void {
        let ticket = requestTicket()
        return { [weak self] askedAt in
            if let ticket { self?.workspaceRefused(to: ticket, askedAt: askedAt) }
        }
    }

    /// Who heard of a refused workspace.
    enum RefusalSource {
        /// The newest load of the lists: it has failed with this, and is repeated as any other that failed.
        case lists
        /// "My work", which has closed itself.
        case myWork
        case other
    }

    /// The server refused the workspace of [ticket] to a request that was asked for at [askedAt], whatever that was for. All
    /// of it closes at once: the lists, every channel with what stands over it, the tasks, who is online. Nothing is
    /// deleted, and what is not sent waits (`Outbox.isHeld`). It counts however old its question is; the lists that are read
    /// next say what is so.
    func workspaceRefused(to ticket: RequestTicket, askedAt: Int, by source: RefusalSource = .other) {
        if isSameSignIn(ticket) { workspaceRefused(ticket.slug, askedAt: askedAt, by: source) }
    }

    /// Whichever visit asked: the moments tell what came later. Of a workspace that is not on screen only that is kept, for
    /// what waits to be sent there, through any number of switches.
    private func workspaceRefused(_ slug: String, askedAt: Int, by source: RefusalSource = .other) {
        guard let word = unsavedTasks(for: slug)?.workspace.refuse(askedAt: askedAt) else { return }
        notifications?.lost([.workspace(slug)], askedAt: askedAt)
        guard slug == workspaceSlug else { return }
        search?.workspaceWasRefused()
        savedMessagesList?.workspaceWasRefused()
        isClosingAll = true
        for feed in feeds.values { feed.noteWorkspaceRefused(askedAt: askedAt) }
        isClosingAll = false
        presence?.listsRefused(askedAt: askedAt)
        tasks?.workspaceRefused(word, askedAt: askedAt, byMyWork: source == .myWork)
        // Only the lists tell whether the reader is out. If they let the reader in and this goes on being refused, the two
        // take turns, each time later, once a minute in the end.
        if source != .lists { settleCounts() }
    }

    /// The unread state of a listed channel; nil until the lists have brought it.
    public func unread(for channelID: String) -> ChannelUnread? {
        ledgers[channelID.lowercased()]?.state
    }

    /// Whether the latest channel list marks the channel archived. Conversations cannot be archived.
    public func isArchived(_ channelID: String) -> Bool {
        archivedChannels.contains(channelID.lowercased())
    }

    /// The server takes reactions from whoever may write: not in an archive, and not in a direct message
    /// whose other person has left.
    private func allowsReactions(_ id: String) -> Bool {
        !isArchived(id) && !listedConversations.contains { $0.id.lowercased() == id && !$0.isGroup && !$0.active }
    }

    /// Whether the server would pass on that the user types in [feed].
    func takesTyping(_ feed: MessageFeed) -> Bool {
        composerBlock(for: feed) == nil && allowsReactions(feed.channelID)
    }

    /// Why nothing can be written in a channel now.
    public enum ComposerBlock: Equatable, Sendable {
        /// No list names the channel, or it is closed to the user (`MessageFeed.isClosed`).
        case unavailable
        case archived
    }

    /// Why the composer of [feed] is closed; nil while it is open. It follows the lists.
    public func composerBlock(for feed: MessageFeed) -> ComposerBlock? {
        if !feed.canSend || feed.isClosed { return .unavailable }
        return isArchived(feed.channelID) ? .archived : nil
    }

    /// Sends the draft of [feed] with its attached files, unless its composer is closed. The draft
    /// goes once the message is queued. [evenIfNotStored] is the draft the
    /// user agreed to send although it cannot be saved; a changed one is not sent that way.
    public func sendDraft(
        of feed: MessageFeed, evenIfNotStored reviewed: MessageFeed.ReviewedDraft? = nil
    ) -> MessageFeed.SendOutcome {
        guard composerBlock(for: feed) == nil, feed.changes.edit == nil else { return .refused }
        return noting(feed.sendDraft(evenIfNotStored: reviewed == feed.reviewedDraft), in: feed)
    }

    /// Sends the draft of a thread in [feed], unless its composer is closed. [evenIfNotStored]: as in `sendDraft`.
    public func sendReply(
        of thread: ThreadComposer, in feed: MessageFeed, evenIfNotStored reviewed: MessageFeed.ReviewedDraft? = nil
    ) -> MessageFeed.SendOutcome {
        guard composerBlock(for: feed) == nil else { return .refused }
        return noting(thread.send(evenIfNotStored: reviewed == thread.reviewedDraft), in: feed)
    }

    /// After a sent message the next letter is another one's first.
    private func noting(_ outcome: MessageFeed.SendOutcome, in feed: MessageFeed) -> MessageFeed.SendOutcome {
        if case .queued = outcome { feed.typing.sent() }
        return outcome
    }

    /// Retry of a failed message of [feed], or of a [thread] in it. Not in a closed composer: the channel may
    /// have been archived since it failed. Deleting the row stays possible.
    public func retry(_ clientMsgId: String, of feed: MessageFeed, thread: ThreadComposer? = nil) {
        guard composerBlock(for: feed) == nil else { return }
        if let thread { thread.retry(clientMsgId) } else { feed.retry(clientMsgId) }
    }

    /// Deletes a stored message of [feed], or of a [thread] in it: the question may have been open while the
    /// composer closed.
    public func delete(_ message: FeedMessage, of feed: MessageFeed, thread: ThreadComposer? = nil) async -> Bool {
        guard composerBlock(for: feed) == nil else { return false }
        return await (thread?.changes ?? feed.changes).delete(message)
    }

    /// Saves the open edit of [feed], or of a [thread] in it, unless its composer is closed: the text then
    /// waits, as the draft does.
    public func saveEdit(
        of feed: MessageFeed, thread: ThreadComposer? = nil, token: Int, over reviewed: Int? = nil
    ) async -> MessageChanges.SaveOutcome {
        guard composerBlock(for: feed) == nil else { return .refused }
        return await (thread?.changes ?? feed.changes).save(token: token, over: reviewed)
    }

    /// Every unread badge of the workspace together, for the app icon badge.
    public var totalUnreadCount: Int {
        chatProjects.reduce(0) { total, project in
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
    /// another one. Monotonic: an older pointer changes nothing. [requestedAt]: the event clock when
    /// this device's mark was sent.
    public func applyRead(
        channelID: String, lastReadSeq: Int64, unreadCount serverUnread: Int? = nil,
        mentionCount serverMentions: Int? = nil, requestedAt: Int? = nil
    ) {
        let id = channelID.lowercased()
        let change = ledgers[id]?.read(
            through: lastReadSeq, unreadCount: serverUnread, mentionCount: serverMentions,
            requestedAt: requestedAt) ?? .none
        guard change != .none else { return }
        feeds[id]?.noteServerCounts()
        publishUnread(id)
        if change == .uncertain { settleCounts() }
    }

    /// A message arrived while its channel may be closed. A foreign one adds at most one, once. An
    /// own message never counts. When the rows before it are not all known, only the server can say
    /// whether its transaction moved the pointer: the lists are loaded again, without waiting here.
    @discardableResult
    public func applyMessage(channelID: String, seq: Int64, own: Bool) -> OwnMessageEffect? {
        let id = channelID.lowercased()
        guard own else {
            applyForeign(id, seq: seq, mentionsReader: false)
            return nil
        }
        eventClock += 1
        let effect = ledgers[id, default: UnreadLedger()].ownMessage(seq, at: eventClock)
        if effect == .moved { publishUnread(id) }
        if effect == .uncertain {
            requestReload()
        } else if ledgers[id]?.mayBeTooLow == true {
            settleCounts()
        }
        return effect
    }

    /// A mention arrived (`mention:new`). It is always a foreign unread message too; whichever of
    /// the paired events arrives first owns the single unread increment.
    public func applyMention(channelID: String, seq: Int64) {
        applyForeign(channelID.lowercased(), seq: seq, mentionsReader: true)
    }

    private func applyForeign(_ id: String, seq: Int64, mentionsReader: Bool) {
        eventClock += 1
        let change = ledgers[id, default: UnreadLedger()]
            .message(seq, mentionsReader: mentionsReader, at: eventClock)
        if change != .none { publishUnread(id) }
        // A hole below makes the change uncertain by itself.
        if change == .uncertain { settleCounts() }
    }

    /// The counters of one channel, to its row and its open feed.
    private func publishUnread(_ id: String) {
        guard let ledger = ledgers[id], let state = ledger.state else { return }
        updateListUnread(channelID: id, count: state.unreadCount, mentions: state.mentionCount)
        guard let feed = feeds[id] else { return }
        feed.noteProvenEnd(ledger.provenEnd)
        feed.updateReadState(state)
        tellFacts(of: ledger, to: feed)
    }

    private func tellFacts(of ledger: UnreadLedger, to feed: MessageFeed) {
        feed.noteFacts(
            provenEnd: ledger.provenEnd, provenUnread: ledger.provenUnread, doubtful: ledger.mayBeTooLow)
    }

    /// For tests: the live records kept for the channel.
    func recordCount(of channelID: String) -> Int { ledgers[channelID.lowercased()]?.recordCount ?? 0 }

    /// The feed found a message at [newest] that no event and no count told of, or the server refused
    /// the channel (nil): the lists are asked.
    private func noteDoubt(_ id: String, newest: Int64?) {
        guard let newest else { return isClosingAll ? () : settleCounts() }
        eventClock += 1
        ledgers[id]?.heard(of: newest, at: eventClock)
        publishUnread(id)
        if ledgers[id]?.mayBeTooLow == true { settleCounts() }
    }

    /// A count may be wrong: one reload settles it, after a pause that collects what else comes.
    /// The pause doubles while the traffic keeps raising doubts, so a busy channel cannot turn this
    /// into a request loop.
    private func settleCounts() {
        if wantedReload == nil { growSettlePause() }
        requestReload(after: settlePause)
    }

    private func growSettlePause() {
        let now = clock.now
        let again = settleAskedAt.map { now - $0 < Self.settleBackoffWindow } == true
        settlePause = again ? min(settlePause * 2, Self.longestSettlePause) : Self.firstSettlePause
        settleAskedAt = now
    }

    /// The newest load failed, and what it was to bring is still missing: the events of an offline
    /// stretch, a doubtful count, a new conversation. It is asked for again until an answer comes,
    /// each time later. Lists that never loaded have their own retry on the screen.
    private func oweReload(_ slug: String) {
        // A refused one is asked again too: nothing else would tell that the reader is back.
        guard loadedSlug == slug || isRefused(slug) else { return }
        growSettlePause()
        wantedReload = (generation, clock.now + settlePause, true)
    }

    /// The reader's projects changed (`project:added`, `project:removed`). Events are not held up by the
    /// read, and several make one.
    func noteProjectsChanged() { requestReload() }

    /// For tests.
    var wantsReload: Bool { wantedReload != nil }
    var isReadingLists: Bool { loadsInFlight > 0 }

    /// Asks for one list reload and returns at once. It belongs to this workspace and session, and
    /// never overtakes a load in flight: that answer is for somebody who is waiting.
    private func requestReload(after pause: Duration = .zero) {
        guard workspaceSlug != nil else { return }
        let due = clock.now + pause
        if let wanted = wantedReload {
            wantedReload = (generation, wanted.afterFailure ? wanted.due : min(wanted.due, due), wanted.afterFailure)
        } else {
            wantedReload = (generation, due, false)
        }
        startWantedReload()
    }

    /// Runs again at the end of every load.
    private func startWantedReload() {
        reloadTimer?.cancel()
        reloadTimer = nil
        guard let due = wantedReload?.due, loadsInFlight == 0 else { return }
        reloadTimer = Task { [weak self, clock] in
            await clock.pause(until: due)
            guard let self, !Task.isCancelled else { return }
            self.reloadTimer = nil
            guard self.loadsInFlight == 0, let slug = self.workspaceSlug else { return }
            self.wantedReload = nil
            await self.load(workspace: slug)
        }
    }

    private func dropWantedReload() {
        reloadTimer?.cancel()
        reloadTimer = nil
        wantedReload = nil
        settleAskedAt = nil
    }

    private func updateListUnread(channelID id: String, count: Int, mentions: Int) {
        for projectIndex in listedProjects.indices {
            var channels = listedProjects[projectIndex].channels
            var changed = false
            for index in channels.indices where channels[index].id.lowercased() == id {
                let channel = channels[index]
                channels[index] = ChannelSummary(
                    id: channel.id, name: channel.name, access: channel.access, unreadCount: count, mentionCount: mentions)
                changed = true
            }
            if changed {
                listedProjects[projectIndex] = listedProjects[projectIndex].with(channels: channels)
            }
        }
        for index in listedConversations.indices where listedConversations[index].id.lowercased() == id {
            let conversation = listedConversations[index]
            listedConversations[index] = Conversation(
                id: conversation.id, people: conversation.people, isGroup: conversation.isGroup,
                active: conversation.active, unreadCount: count, mentionCount: mentions)
        }
    }

    /// Nothing says the channel was lost: not by the lists, not by a removal, and its feed, if there is
    /// one, was not refused since.
    func reaches(_ channelID: String) -> Bool {
        let id = channelID.lowercased()
        return !unavailable.contains(id) && !hidesName(id)
    }

    /// Channels the user can no longer read (`channel:removed`): their feeds go, with the draft and
    /// the unsent messages, and a feed made later sends nothing until a list names the channel. The saved-mark
    /// stores stay with the directory: writes the user already chose keep their order across a
    /// recreated feed, and the workspace's retirement still stops them on sign-out.
    public func forget(channels: [String]) { forget(channels: channels, leftAt: nil) }

    /// [leftAt]: as in `LostTexts.add`.
    private func forget(channels: [String], leftAt: Int?) {
        let lost = Set(channels.map { $0.lowercased() })
        forgotten(lost)
        tasks?.channelsLost(lost)
        notifications?.lost(lost.map { .channel($0) })
        // Before the profile nobody has what is unsent: `askAboutLostChannels` does it then.
        if let outbox = outbox?() { outbox.forget(channels: lost, leftAt: leftAt) } else { lostBeforeProfile.formUnion(lost) }
        listedChannels = listedChannels.mapValues { $0.filter { !lost.contains($0.id.lowercased()) } }
        search?.forget(channels: channels)
        search?.keepFilters(within: listedChannels)
        shownThreads = shownThreads.filter { !lost.contains($0.value.channelID.lowercased()) }
        for channelID in channels {
            let id = channelID.lowercased()
            unavailable.insert(id)
            let feed = feeds.removeValue(forKey: id)
            savedStores[id]?.noteRemoved()
            heldRefusals[id] = nil
            // Suspended first: a channel the reader lost gets no last read mark.
            feed?.suspend()
            feed?.retire()
            ledgers[id] = nil
            archivedChannels.remove(id)
            removalCount += 1
            removed.insert(id)
            lastRemovals[id] = removalCount
            removedAt[id] = (sessionClient.signIn, SavedOrder.next())
        }
    }

    /// The channel was removed, and no list or read asked for since has had it: all that is written there is newer than
    /// the loss. The server may say "not found" once more, to a check or to a leave, but that takes none of it (UL-1084).
    func hasOnlyNewer(_ channelID: String) -> Bool {
        guard let removal = removedAt[channelID.lowercased()], removal.signIn == sessionClient.signIn else { return false }
        return removal.moment > sightings.lastRead(of: channelID)
    }

    /// What went with lost channels and is still to be told (UL-1105), of every workspace of the sign-in. Nil when nobody is
    /// signed in.
    public var lostTexts: LostTexts? { outbox?()?.lost }

    /// The screen of a closed channel tells its own.
    public func lostTexts(in channelID: String) -> [LostText] {
        let id = channelID.lowercased()
        return lostTexts?.shown.filter { $0.channelId == id } ?? []
    }

    /// The list tells the rest: all but those of [channelID], the one on screen beside it, if that screen tells them.
    public func lostTexts(beside channelID: String?) -> [LostText] {
        let id = channelID.flatMap { isClosed($0) && !isRefused ? $0.lowercased() : nil }
        return lostTexts?.shown.filter { $0.channelId != id } ?? []
    }

    /// The channels to ask the server about, see `LostChannels`. A channel being left has its own question.
    var possiblyLost: Set<String> {
        guard let outbox = outbox?() else { return [] }
        var ids = outbox.notes.channels
        // Until the lists of a workspace are there, nothing is missing from them.
        if let workspaceSlug, loadedSlug == workspaceSlug {
            // Once removed, a thread's draft or edit is no more a reason to ask than the channel's own.
            ids.formUnion(
                outbox.channels.subtracting(listedIDs).filter {
                    !removed.contains($0) || !outbox.messages(in: $0).isEmpty
                        || !outbox.threadWork(in: $0).unsent.isEmpty
                })
            ids.formUnion(unavailable.subtracting(removed).filter { feeds[$0] != nil })
        } else {
            ids.formUnion(outbox.overdueChannels)
            if isRefused { ids.formUnion(channelsOfNoWorkspace) }
        }
        return ids.filter { !outbox.notes.isLeaving($0) && home(of: $0).map(isRefused) != true }
    }

    /// With something unsent, from an older version of the app.
    private var channelsOfNoWorkspace: Set<String> { (outbox?()?.channels ?? []).filter { home(of: $0) == nil } }

    /// "Not found" would say nothing of the channel itself then, and it deletes what is unsent there.
    private func mayBeOfRefusedWorkspace(_ id: String) -> Bool {
        // Nobody knows its workspace: it may be any of those, also one that is not on screen.
        home(of: id).map(isRefused) ?? unsavedTasks.values.contains { $0.workspace.hidesLists }
    }

    /// Whether the server lets the reader into the workspace [slug], any of theirs. Nil without a clear answer.
    private func isAdmitted(to slug: String) async -> Bool? {
        let (askedAt, signIn) = (SavedOrder.next(), sessionClient.signIn)
        do {
            _ = try await sessionClient.current.workspaceGetBySlug(path: .init(slug: slug)).ok
            return true
        } catch {
            guard Self.isRefusal(error), sessionClient.signIn == signIn else { return nil }
            workspaceRefused(slug, askedAt: askedAt)
            return false
        }
    }

    /// The outbox may send what waited for a list of this run. Only a start leaves such replies: after a sign-in all
    /// of them wait for the reader.
    private func tellLists(lost: Set<String> = []) {
        guard let outbox = outbox?(), loadedSlug != nil, loadedSlug == workspaceSlug else { return }
        // Not what `noteOpened` added: no list has named that yet.
        let named = listedIDs.intersection(namedAt.keys).subtracting(removed)
        outbox.noteLists(named, archived: archivedChannels, lost: lost)
    }

    private var listedIDs: Set<String> {
        Set((listedChannels.values.joined().map(\.id) + listedConversations.map(\.id)).map { $0.lowercased() })
    }

    var questionsHeldUntil: ContinuousClock.Instant? { outbox?()?.questionsHeldUntil }

    func retryNotes() { outbox?()?.retryNotes() }

    /// The profile has been answered: there is a connection, and what is unsent is known.
    public func askAboutLostChannels() {
        if !lostBeforeProfile.isEmpty, let outbox = outbox?() {
            outbox.forget(channels: lostBeforeProfile)
            lostBeforeProfile = []
        }
        // The lists may have come before the profile.
        tellLists()
        lostChannels.askNow()
    }

    /// The answer counts only for the membership it was asked about, as in a leave.
    func askWhetherLost(_ id: String) async -> LostChannels.Answer {
        guard let queue = outbox?(), possiblyLost.contains(id) else { return .settled }
        let (asked, note, askedAt) = (membership(of: id), queue.notes.number(of: id), SavedOrder.next())
        let notices = sightings.notices(in: id)
        // A channel of a workspace that the reader is out of is not found either, and nothing unsent goes for that. The
        // access comes and goes: only a read between two answers that let the reader in counts.
        let slug = home(of: id)
        let wasAdmitted = if let slug { await isAdmitted(to: slug) == true } else { true }
        guard queue === outbox?() else { return .none }
        let reading = await queue.read(id)
        guard queue === outbox?() else { return .none }
        if reading == .lost, let slug {
            let isAdmitted = wasAdmitted ? await isAdmitted(to: slug) == true : false
            guard queue === outbox?() else { return .none }
            guard isAdmitted else {
                noteRefused(id, askedAt: askedAt)
                return .unclear
            }
        }
        // An answer from before the note there is now says nothing about it.
        let isSameNote = queue.notes.number(of: id) == note && !queue.notes.isLeaving(id)
        switch reading {
        case .offline: return .none
        case .unclear: return .unclear
        case .limited: return .limited
        case .readable:
            queue.noteReadable([id], askedAt: askedAt)
            apart[id] = askedAt
            queue.sendHeld()
            return isSameNote ? .readable : .unclear
        case .lost:
            let isSameMembership = membership(of: id) == asked && sightings.notices(in: id) == notices
            guard isSameMembership, isSameNote, !mayBeOfRefusedWorkspace(id) else {
                noteRefused(id, askedAt: askedAt)
                return .unclear
            }
            let isListed = listedIDs.contains(id)
            savedMessagesList?.forget(channels: [id])
            defer { if isListed { requestReload() } }
            guard !hasOnlyNewer(id) else {
                queue.foundRemoval(id)
                noteRefused(id, askedAt: askedAt)
                return .known
            }
            forget(channels: [id])
            // Lists that were on their way may still name it.
            refused[id] = Refusal(heard: SavedOrder.next())
            return .settled
        }
    }

    /// False until the profile has loaded: what is unsent here is not known yet, so the question could not name
    /// it, and a leave could be neither noted nor cleaned up after.
    var knowsUnsent: Bool { outbox == nil || outbox?() != nil }

    /// A leave of the group is about to be asked for: noted on the device first. Nil when the sign-in of
    /// [ticket] is over, whose leave goes nowhere.
    func leaveBegan(_ channelID: String, _ ticket: RequestTicket, at moment: Int) -> Outbox? {
        guard isSameSignIn(ticket), let queue = outbox?() else { return nil }
        queue.leaveBegan(channelID, at: moment)
        return queue
    }

    /// What a screen's requests belong to (UL-624): the sign-in and the workspace's lists of the
    /// moment it opened. Its client can send under no later sign-in.
    struct RequestTicket {
        let signIn: Int
        let scope: Int
        let slug: String
        let client: Client
    }

    /// Nil when nobody is signed in or no workspace is listed.
    func requestTicket() -> RequestTicket? {
        guard let workspaceSlug, let signIn = sessionClient.signIn else { return nil }
        return RequestTicket(signIn: signIn, scope: scope, slug: workspaceSlug, client: client)
    }

    /// Nil when nobody is signed in.
    func unsavedTasks(for slug: String) -> UnsavedTasks? {
        guard let signIn = sessionClient.signIn else { return nil }
        for (slug, kept) in unsavedTasks where kept.signIn != signIn {
            kept.clear()
            unsavedTasks[slug] = nil
        }
        if let kept = unsavedTasks[slug] { return kept }
        let kept = UnsavedTasks(signIn: signIn)
        unsavedTasks[slug] = kept
        return kept
    }

    /// `project:removed` of a workspace that is not on screen: something may wait to be sent there.
    func projectRemoved(_ projectKey: String, elsewhere slug: String) {
        unsavedTasks[slug]?.shut(projectKey, reason: .projectGone)
        notifications?.lost([.project(projectKey, slug: slug)])
    }

    // MARK: the notification centre (UL-670)

    /// It, if this sign-in has opened it.
    private var notifications: NotificationCenterStore? {
        keptNotifications.flatMap { $0.signIn == sessionClient.signIn ? $0 : nil }
    }

    /// Made once for the sign-in; nil when nobody is signed in.
    public func notificationCenter() -> NotificationCenterStore? {
        if let notifications { return notifications }
        keptNotifications?.retire()
        keptNotifications = sessionClient.signIn.map { signIn in
            NotificationCenterStore(
                signIn: signIn, client: client, clock: clock, projectOf: { [weak self] in self?.projectKey(of: $0) },
                isShut: { [weak self] in self?.isShut($0) == true })
        }
        sessionClient.refusedPlaces.listen { [weak self] signIn, lost in
            if let center = self?.notifications, center.signIn == signIn { center.lost(lost) }
        }
        if isOffline { notifications?.disconnected() }
        if let workspaceSlug, loadedSlug == workspaceSlug, !isRefused {
            notifications?.listed(
                workspaceSlug, projects: Set(listedProjects.map(\.key)),
                joined: Set(listedProjects.filter { $0.canCreateChannel && $0.channelsAreRead }.map(\.key)),
                channels: listedIDs, answeredAt: SavedOrder.next())
        }
        return notifications
    }

    /// For the bell, from the sign-in on.
    public func followNotifications() { notificationCenter()?.openCount() }

    /// What the bell shows; nil until the server has said it.
    public var unreadNotifications: Int? { notifications?.unreadCount }

    /// `notification:new` and `notification:read`. What cannot be read still tells that something has changed.
    func notificationHeard(_ event: SocketEvent) {
        guard let notifications else { return }
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .custom { try ServerDateTranscoder().decode($0.singleValueContainer().decode(String.self)) }
        if event.name == "notification:new" {
            let new = try? event.argument(NotificationNewEvent.self, decoder: decoder)
            return notifications.heardNew(new.map { NotificationRow($0.notification) })
        }
        let read = try? event.argument(NotificationReadEvent.self, decoder: decoder)
        if let id = read?.id { return notifications.heardRead(id) }
        if read?.all == true, let upTo = read?.upTo { return notifications.heardReadAll(upTo: upTo) }
        notifications.heardUnknownRead()
    }

    /// Closed on screen. Of another workspace only the moments count: nothing would open it here before a visit.
    private func isShut(_ place: NotificationPlace) -> Bool {
        guard let slug = place.slug, slug == workspaceSlug else { return false }
        if isRefused { return true }
        switch place {
        case .channel(let id, _, _): return isClosed(id)
        case .task(let project, _), .standup(let project, _): return tasks?.unsaved.closed[project] != nil
        case .repository: return false
        }
    }

    /// [askedAt]: of the question that was refused, or the moment of an event.
    func projectLost(_ projectKey: String, _ ticket: RequestTicket, askedAt: Int = SavedOrder.next()) {
        if isSameSignIn(ticket) { notifications?.lost([.project(projectKey, slug: ticket.slug)], askedAt: askedAt) }
    }

    func noteMayBeBack() { notifications?.mayBeBack() }
    func noteRepositoriesChanged() { notifications?.repositoriesChanged() }

    /// For a request about another workspace than the one on screen.
    func ticket(for slug: String) -> RequestTicket? {
        sessionClient.signIn.map { RequestTicket(signIn: $0, scope: scope, slug: slug, client: client) }
    }

    /// The server refused a task or its project to a request of [ticket], in whichever workspace.
    func taskRefused(_ route: TaskRoute, _ failure: TaskFailure, askedAt: Int, _ ticket: RequestTicket) {
        guard isSameSignIn(ticket), failure.isLoss else { return }
        let store = ticket.slug == workspaceSlug ? tasks : nil
        guard failure != .taskGone else { return store?.takeAway(route, .taskGone, askedAt: askedAt) ?? () }
        projectLost(route.projectKey, ticket, askedAt: askedAt)
        if let store {
            store.projectRefused(route.projectKey, failure, askedAt: askedAt)
        } else {
            unsavedTasks[ticket.slug]?.shut(route.projectKey, reason: failure, askedAt: askedAt)
        }
    }

    /// A channel is about to open that no list may have named yet. Without its people the feed of a conversation would be
    /// taken for one of a project channel; the lists bring them.
    func expect(_ channelID: String, _ kind: SavedMessage.ChannelKind) {
        let id = channelID.lowercased()
        if kind.isConversation { expected[id] = kind }
        if loadedSlug == workspaceSlug, !listedIDs.contains(id) || unavailable.contains(id) { requestReload() }
    }

    /// False after a sign-out, a session end or another sign-in: a late answer changes nothing.
    func isSameSignIn(_ ticket: RequestTicket) -> Bool { sessionClient.signIn == ticket.signIn }

    /// The same sign-in, and its workspace's lists were not replaced since.
    func isCurrent(_ ticket: RequestTicket) -> Bool { isSameSignIn(ticket) && scope == ticket.scope }

    /// The failed load to tell about: the lists on screen are not this workspace's answer, or
    /// there is nothing on screen, or nothing is shown (`listsAreHidden`). A row added here (`noteOpened`) is no answer.
    public var visibleLoadFailure: WorkspaceFailure? {
        loadedSlug != workspaceSlug || isEmpty || listsAreHidden ? loadFailure : nil
    }

    /// `channel:removed` came for the channel, or the reader left it. A channel that a list only lacks
    /// is not removed: its unsent messages wait for it.
    func isRemoved(_ channelID: String) -> Bool { removed.contains(channelID.lowercased()) }

    /// The same, after the removal numbered [count]: an older one says nothing about a new answer.
    func isRemoved(_ channelID: String, after count: Int) -> Bool {
        isRemoved(channelID) && lastRemoval(of: channelID) > count
    }

    /// Grows with each removal of the channel; 0 before the first.
    func lastRemoval(of channelID: String) -> Int { lastRemovals[channelID.lowercased()] ?? 0 }

    private func makeAvailable(_ id: String) {
        removed.remove(id)
        if unavailable.remove(id) != nil { feeds[id]?.resume() }
    }

    /// The new group of [ticket]'s workspace, by the lowercased ids of its people.
    func groupAttempt(for ticket: RequestTicket) -> CreateAttempt<Set<String>> {
        for (slug, kept) in groupAttempts where kept.signIn != ticket.signIn {
            kept.attempt.clear()
            groupAttempts[slug] = nil
        }
        let attempt = groupAttempts[ticket.slug]?.attempt ?? CreateAttempt()
        groupAttempts[ticket.slug] = (ticket.signIn, attempt)
        return attempt
    }

    /// The lists of the workspace on screen have loaded.
    func hasLists(_ ticket: RequestTicket) -> Bool { isCurrent(ticket) && loadedSlug == ticket.slug }

    public func conversation(for channelID: String) -> Conversation? {
        conversations.first { $0.id.lowercased() == channelID.lowercased() }
    }

    /// A conversation the server just opened (UL-624). It can be written in, whatever a list lacked
    /// before. When the reload after it did not bring it, it is added with its people: without them
    /// the feed would take it for a project channel.
    func noteOpened(_ opened: Conversation, members: [MentionCandidate]) {
        let id = opened.id.lowercased()
        makeAvailable(id)
        removedAt[id] = nil
        homes[id] = workspaceSlug
        guard !listedConversations.contains(where: { $0.id.lowercased() == id }) else { return }
        let names = Dictionary(members.map { ($0.userId, $0.name) }, uniquingKeysWith: { first, _ in first })
        listedConversations.append(opened)
        conversationNames[id] = names
        conversationMembers[id] = members
        if !opened.isGroup { directPeers[id] = members.first?.userId }
        listSources[id] = opened.isGroup ? .groups : .directMessages
    }

    /// The projects as the chats show them: `projects` without what a refused creation has denied since. Only the
    /// chats: the refusal is no list of projects, so tasks go by `projects`.
    public var chatProjects: [ProjectChannels] {
        guard !refusedCreations.isEmpty else { return projects }
        return projects.compactMap { project in
            switch refusedCreations[project.key] {
            case nil: project
            case .forbidden: project.with(canCreateChannel: false)
            case .gone: nil
            }
        }
    }

    /// No lists have confirmed the chats and projects since a connect (`UnconfirmedRows`). They are kept: an open conversation
    /// keeps its name, and nothing is sent or dropped by it. But none is offered until lists asked for since have come, and
    /// nothing says that there are none.
    public private(set) var listsAreHidden = false
    @ObservationIgnored private var unconfirmed = UnconfirmedRows()
    /// The load that the last connect began. Its catch-up waits for it instead of beginning another one.
    @ObservationIgnored private var connectLoad: (slug: String, task: Task<Bool, Never>)?

    private func connectLists() {
        guard let slug = workspaceSlug else { return }
        // A conversation can be here without any lists (`noteOpened`).
        _ = unconfirmed.connected(hasRows: (loadedSlug == slug || !isEmpty) && !listsAreHidden, on: clock) { [weak self] in
            self?.hideLists()
        }
        connectLoad?.task.cancel()
        connectLoad = (slug, Task { [weak self] in
            guard !Task.isCancelled, let self, workspaceSlug == slug else { return false }
            return await load(workspace: slug)
        })
    }

    /// The lists for the first catch-up of a connection. False: see `load`.
    func loadForCatchUp() async -> Bool {
        guard let slug = workspaceSlug else { return true }
        guard let begun = connectLoad, begun.slug == slug else { return await load(workspace: slug) }
        connectLoad = nil
        return await begun.task.value
    }

    private func hideLists() {
        unconfirmed.settle()
        listsAreHidden = true
    }

    /// Of another workspace, or of none.
    private func forgetDoubt() {
        unconfirmed.settle()
        listsAreHidden = false
        connectLoad?.task.cancel()
        connectLoad = nil
    }

    /// What the lists of chats and projects show.
    public var shownProjects: [ProjectChannels] { listsAreHidden ? [] : chatProjects }
    public var shownConversations: [Conversation] { listsAreHidden ? [] : conversations }

    /// The server refused to make a channel in a project of the workspace on screen: what it said counts until lists
    /// asked for from now on. The load starts here and at once, which drops every answer asked for earlier.
    /// [askedAt]: when the channel was asked for.
    func creationRefused(_ projectKey: String, _ refusal: CreationRefusal, askedAt: Int) async {
        refusedCreations[projectKey] = refusal
        tasks?.projectRefused(projectKey, refusal == .gone ? .projectGone : .forbidden, askedAt: askedAt, listsFollow: true)
        await reload()
    }

    /// The project of a channel, by the last lists, also of a refused workspace: for deciding, not for showing.
    func projectKey(of channelID: String) -> String? {
        let id = channelID.lowercased()
        return listedProjects.first { listedChannels[$0.id]?.contains { $0.id.lowercased() == id } == true }?.key
    }

    /// The channels of a project that may be named, archived ones too.
    func knownChannels(of projectKey: String) -> [ChannelSummary] {
        chatProjects.first { $0.key == projectKey }.flatMap { filterChannels[$0.id] } ?? []
    }

    /// An open channel of a project is in the list, and its name may show.
    func lists(_ channelID: String) -> Bool {
        let id = channelID.lowercased()
        return !hidesName(id) && projects.contains { $0.channels.contains { $0.id.lowercased() == id } }
    }

    /// A channel the server just made (UL-618), in the workspace on screen: it is listed at once. The caller reloads
    /// the lists with nothing awaited in between, so that no answer from before takes it away again.
    ///
    /// False when it is lost already: removed after the removal numbered [removals], in a list and then in none, or
    /// its project is gone. Among loaded lists, a project whose channels are not read had them refused with a 404.
    func noteCreated(_ channel: ChannelSummary, in projectKey: String, after removals: Int) -> Bool {
        let id = channel.id.lowercased()
        guard isRemoved(id) ? lastRemoval(of: id) <= removals : !unavailable.contains(id) else { return false }
        // Their first answer will have it.
        guard loadedSlug == workspaceSlug else { return true }
        guard refusedCreations[projectKey] != .gone, let index = listedProjects.firstIndex(where: { $0.key == projectKey && $0.channelsAreRead })
        else { return false }
        makeAvailable(id)
        homes[id] = workspaceSlug
        guard !listedIDs.contains(id) else { return true }
        let project = listedProjects[index]
        listedProjects[index] = project.with(channels: project.channels + [channel])
        listedChannels[project.id, default: []].append(channel)
        listSources[id] = .project(project.id)
        return true
    }

    /// What tells one membership of a channel from the next on this device: a removal, a list that has
    /// the channel again, what the reader wrote, sent, retried or attached, and an answer or an event from
    /// inside that shows them in. The server's events for a return itself (after a rejoin of the workspace, or
    /// into a project) are not here: see `ChannelSightings.notices`.
    struct Membership: Equatable {
        fileprivate let removal: Int
        fileprivate let listings: Int
        fileprivate let unsent: Set<String>
        fileprivate let draft: String
        fileprivate let files: [UUID]
        /// Presses of Send and Retry, not the state of a message: that one also changes by itself.
        fileprivate let writings: Int
        fileprivate let editToken: Int?
        fileprivate let editText: String?
        fileprivate let threads: ThreadWork
        /// As in `ChannelSightings`.
        fileprivate let sightings: Int

        /// Nothing happened since [earlier], or a removal and no return. The removal took away all that
        /// was written, so what is here now is newer: after a workspace switch a feed takes text before a
        /// list has the channel again.
        func isOnlyRemoved(since earlier: Membership) -> Bool {
            self == earlier
                || (removal > earlier.removal && listings == earlier.listings && writings == earlier.writings
                    && sightings == earlier.sightings && draft.isEmpty && files.isEmpty && editToken == nil
                    && threads.typed.isEmpty)
        }
    }

    var sightings: ChannelSightings { sessionClient.sightings }

    /// The server showed something of these channels to the reader: see `ChannelSightings`.
    var noteSeen: @MainActor ([String]) -> Void {
        let sightings = sessionClient.sightings
        return { sightings.note($0) }
    }

    func membership(of channelID: String) -> Membership {
        let id = channelID.lowercased()
        let feed = feeds[id]
        let queue = outbox?() ?? feed?.unsent
        let unsent = queue?.messages(in: id) ?? []
        let edit = feed?.changes.edit
        return Membership(
            removal: lastRemoval(of: id), listings: listings[id] ?? 0, unsent: Set(unsent.map(\.clientMsgId)),
            draft: queue?.drafts.body(at: DraftPlace(channelID: id)) ?? "",
            files: feed?.uploads.items.map(\.id) ?? [],
            writings: queue?.writings[id] ?? 0, editToken: edit?.token, editText: edit?.text,
            threads: queue?.threadWork(in: id) ?? .init(),
            sightings: sessionClient.sightings.count(in: id))
    }

    /// What a leave would delete from this device. A message being sent counts as unsent.
    func unsent(in channelID: String) -> ChannelLeave.Unsent {
        let id = channelID.lowercased()
        let feed = feeds[id]
        let queue = outbox?() ?? feed?.unsent
        // First: it reads the drafts once more.
        let unread = queue?.drafts.hasUnread(in: id) ?? false
        let threads = queue?.threadWork(in: id) ?? .init()
        var items = threads.items
        if queue?.drafts.body(at: DraftPlace(channelID: id)) != nil { items.insert("draft") }
        if let feed {
            items.formUnion(feed.uploads.items.map { "file \($0.id)" })
            if let edit = feed.changes.edit { items.insert("edit \(edit.token)") }
        }
        return ChannelLeave.Unsent(
            ids: threads.unsent.union((queue?.messages(in: id) ?? []).map(\.clientMsgId)), items: items,
            unread: unread)
    }

    /// What opening the workspace [slug] would delete from this device (UL-620): see `MessageFeed.retire`. The
    /// queued messages, the drafts and what is written in threads outlive a switch, so they are not among it.
    func lostBySwitching(to slug: String) -> Set<UnsentItem> {
        guard slug != workspaceSlug else { return [] }
        var items: Set<UnsentItem> = []
        for (id, feed) in feeds {
            items.formUnion(feed.uploads.items.map { .file(channel: id, id: "\($0.id)") })
            if let edit = feed.changes.edit { items.insert(.edit(channel: id, token: edit.token)) }
        }
        return items
    }

    /// The reader left the channel (UL-624, UL-620): what `channel:removed` removes, and the row at once.
    /// The caller has just compared the `Membership`, with nothing awaited since, and reloads the lists. [pressedAt]: when a
    /// leave that a 204 confirmed was asked for.
    func leftChannel(_ channelID: String, pressedAt: Int? = nil) {
        savedMessagesList?.forget(channels: [channelID])
        forget(channels: [channelID], leftAt: pressedAt)
        let id = channelID.lowercased()
        listedConversations.removeAll { $0.id.lowercased() == id }
        listedProjects = listedProjects.map { project in
            guard project.channels.contains(where: { $0.id.lowercased() == id }) else { return project }
            return project.with(channels: project.channels.filter { $0.id.lowercased() != id })
        }
    }

    /// A listed channel of a project, an archived one too.
    public func projectChannel(_ channelID: String) -> ChannelSummary? {
        let id = channelID.lowercased()
        return filterChannels.values.joined().first { $0.id.lowercased() == id }
    }

    /// Grows when something about the channel may have changed for its members (`channel:changed`,
    /// `channel:updated`): "About channel" reads again. Of a connect it hears itself (`ReadsOnConnect`).
    func changeCount(of channelID: String) -> Int { changeCounts[channelID.lowercased()] ?? 0 }

    func noteChanged(_ channelID: String) { changeCounts[channelID.lowercased(), default: 0] += 1 }

    /// Also drops the answer of a list asked for before a leave.
    public func reload() async {
        if let workspaceSlug { await load(workspace: workspaceSlug) }
    }

    /// Signed out.
    public func reset() {
        leaveWorkspace()
        (leavesOut, heldRefusals) = ([:], [:])
        savedPause = ListsPause()
        lostBeforeProfile = []
        for kept in unsavedTasks.values { kept.clear() }
        unsavedTasks = [:]
        for kept in groupAttempts.values { kept.attempt.clear() }
        groupAttempts = [:]
        channelCreations.clear()
        (homes, apart) = ([:], [:])
        keptNotifications?.retire()
        keptNotifications = nil
    }

    /// No workspace: nothing to list. The sign-in goes on, and with it what is not saved of the tasks: the
    /// workspace can come back.
    public func leaveWorkspace() {
        generation += 1
        scope += 1
        lostChannels.reset()
        retireSavedState()
        retireFeeds()
        conversationNames = [:]
        conversationMembers = [:]
        directPeers = [:]
        listSources = [:]
        ledgers = [:]
        dropWantedReload()
        forgetDoubt()
        archivedChannels = []
        listedChannels = [:]
        search?.retire()
        search = nil
        tasks?.retire()
        tasks = nil
        presence = nil
        listedProjects = []
        listedConversations = []
        workspaceSlug = nil
        loadedSlug = nil
        loadFailure = nil
    }

    /// A view can still hold a dropped feed, and its marks can be under way.
    private func retireFeeds() {
        for feed in feeds.values { feed.retire() }
        (feeds, expected) = ([:], [:])
        shownThreads = [:]
        unavailable = []
        removed = []
        (refused, namedAt) = ([:], [:])
    }

    /// Saved-mark state about to be dropped stops its queued writes: they belong to the session and
    /// workspace that ended (UL-605).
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

/// The requests of one load of the lists. Once one of them has failed the load has too, and the others are only
/// waited for because a refusal among them counts. A dead network brings none for a minute, so the load stops waiting
/// a few seconds later. A refusal itself starts no such time.
///
/// What is still out then goes on until its own end, for a refusal only: a server that is slow to say it would
/// otherwise never be heard, as every load would be cut short the same way.
final class RestOfLists: Sendable {
    static let limit: Duration = .seconds(5)

    /// The loads that left requests behind, all together. Beyond the most, a further load cancels its own: those that
    /// went out before it are heard first, and each has an end.
    final class LeftBehind: Sendable {
        static let most = 4
        private let count = Mutex(0)

        fileprivate func take() -> Bool {
            count.withLock {
                guard $0 < Self.most else { return false }
                $0 += 1
                return true
            }
        }
        fileprivate func free() { count.withLock { $0 -= 1 } }
    }

    private struct Request {
        let letGo: @Sendable () -> Void
        let cancel: @Sendable () -> Void
    }

    private struct State {
        var out: [Int: Request] = [:]
        var requests = 0
        var isGivenUp = false
        /// Counted in `leftBehind`.
        var isLeftBehind = false
        var timer: Task<Void, Never>?
    }

    private let clock: any PauseClock
    private let leftBehind: LeftBehind
    private let state = Mutex(State())

    init(clock: any PauseClock, leftBehind: LeftBehind) { (self.clock, self.leftBehind) = (clock, leftBehind) }

    /// Not on the main actor: a load takes no more turns there than its requests need. [late] hears of a failure that
    /// came after the load stopped waiting.
    func result<Answer: Sendable>(
        of request: @escaping @Sendable () async throws -> Answer, late: @escaping @Sendable (any Error) async -> Void
    ) async -> Result<Answer, any Error> {
        let (answers, answer) = AsyncStream<Result<Answer, any Error>>.makeStream()
        let task: Task<Void, Never>? = state.withLock { state in
            guard !state.isGivenUp else { return nil }
            state.requests += 1
            let number = state.requests
            let task = Task {
                let result: Result<Answer, any Error>
                do { result = .success(try await request()) } catch { result = .failure(error) }
                if finished(number) {
                    answer.yield(result)
                } else if let error = result.failure {
                    await late(error)
                }
            }
            state.out[number] = Request(
                letGo: { answer.yield(.failure(CancellationError())) }, cancel: { task.cancel() })
            return task
        }
        guard let task else { return .failure(CancellationError()) }
        return await withTaskCancellationHandler {
            for await first in answers { return first }
            return .failure(CancellationError())
        } onCancel: {
            task.cancel()
        }
    }

    var isGivenUp: Bool { state.withLock { $0.isGivenUp } }

    /// Nothing of a late list is used.
    func checkInTime() throws {
        if isGivenUp { throw CancellationError() }
    }

    /// Whether the load still waited for it.
    private func finished(_ number: Int) -> Bool {
        let (isInTime, isLast) = state.withLock {
            $0.out[number] = nil
            let isLast = $0.isLeftBehind && $0.out.isEmpty
            if isLast { $0.isLeftBehind = false }
            return (!$0.isGivenUp, isLast)
        }
        if isLast { leftBehind.free() }
        return isInTime
    }

    func oneFailed() {
        let end = clock.now + Self.limit
        state.withLock { state in
            guard state.timer == nil else { return }
            state.timer = Task { [clock] in
                await clock.pause(until: end)
                if !Task.isCancelled { giveUp() }
            }
        }
    }

    private func giveUp() {
        let (requests, goOn) = state.withLock {
            $0.isGivenUp = true
            $0.isLeftBehind = !$0.out.isEmpty && leftBehind.take()
            return (Array($0.out.values), $0.isLeftBehind)
        }
        for request in requests {
            request.letGo()
            if !goOn { request.cancel() }
        }
    }

    func ended() { state.withLock { $0.timer }?.cancel() }
}

private extension Result {
    var failure: Failure? {
        if case .failure(let failure) = self { failure } else { nil }
    }
}
