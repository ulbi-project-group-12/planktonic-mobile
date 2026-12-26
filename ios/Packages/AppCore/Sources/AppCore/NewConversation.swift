import APIClient
import Foundation
import Observation

/// The "New message" sheet of one workspace (UL-624): one person picked opens the direct message,
/// several create a group conversation.
///
/// It belongs to the sign-in and the workspace it was opened in. After the sheet closed, another
/// workspace was chosen or the sign-in ended, a late answer opens nothing.
@MainActor
@Observable
public final class NewConversation: Identifiable {
    /// `GROUP_CONVERSATION_MAX_OTHER_PARTICIPANTS` in packages/contracts.
    public static let maxOthers = 49

    public struct Person: Identifiable, Equatable, Sendable {
        public let id: String
        public let name: String
    }

    public enum Failure: Equatable, Sendable {
        /// This person cannot be written to (400, 403, 404).
        case forbidden
        /// The server refused the group: somebody picked may be gone.
        case groupRefused
        /// No clear answer to a group's POST: it may exist, and asking again would make a second one.
        case mayHaveBeenCreated
        case offline
        case unavailable
    }

    /// The other people of the workspace by name; nil until they are read.
    public private(set) var people: [Person]?
    public private(set) var loadFailure: WorkspaceFailure?
    /// The ids of the people ticked, shown by the search or not.
    public private(set) var picked: Set<String> = []
    public var query = ""
    public private(set) var submitting = false
    public private(set) var failure: Failure?

    private let directory: ChannelDirectory
    private let ticket: ChannelDirectory.RequestTicket
    /// The workspace chosen on screen: it changes before the lists do.
    private let currentSlug: () -> String?
    private let currentUserID: () -> String?
    private let loadUser: () async -> Void
    private let clock: any PauseClock
    /// A group's POST is out: its answer is the only word on whether the group exists.
    public private(set) var creatingGroup = false
    private var loading = false
    private var closed = false

    /// Nil unless [directory] lists the workspace chosen on screen.
    public init?(
        directory: ChannelDirectory, currentSlug: @escaping () -> String?,
        currentUserID: @escaping () -> String?, loadUser: @escaping () async -> Void = {},
        clock: any PauseClock = SystemPauseClock()
    ) {
        self.clock = clock
        guard let ticket = directory.requestTicket(), ticket.slug == currentSlug() else { return nil }
        self.directory = directory
        self.ticket = ticket
        self.currentSlug = currentSlug
        self.currentUserID = currentUserID
        self.loadUser = loadUser
        directory.settleGroupDoubt(ticket)
    }

    /// The people the search leaves on screen.
    public var shown: [Person] {
        let needle = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !needle.isEmpty else { return people ?? [] }
        return (people ?? []).filter { $0.name.localizedStandardContains(needle) }
    }

    /// One person is a direct message, never a group.
    public var isGroup: Bool { picked.count > 1 }

    /// The reader cannot close the sheet while a group is being created (as on the web): reopened,
    /// it would let a second group be made, which nobody can delete. The screens can still take it
    /// away: another workspace, the end of the sign-in.
    public var canClose: Bool { !creatingGroup }

    /// The longest the sheet is held by a group's POST.
    private static let groupDeadline: Duration = .seconds(30)

    /// No second group while one is being created, also by an earlier sheet of this workspace.
    public var canSubmit: Bool { !submitting && !isCreating && (1...Self.maxOthers).contains(picked.count) }

    /// What the button waits for: a group being created, here or by an earlier sheet that went with
    /// a workspace switch.
    public var isCreating: Bool { creatingGroup || (isGroup && directory.isCreatingGroup(ticket)) }

    /// What the sheet says: that a group of exactly the people ticked may exist, from this sheet or an
    /// earlier one of this workspace, and its own other failure. The first warns and forbids nothing: the
    /// request may never have arrived, and only the reader can tell, from the list. Another press then
    /// makes a group on purpose.
    public var notices: [Failure] {
        let doubt = isGroup && directory.mayHaveCreatedGroup(ticket, of: picked)
        return (doubt ? [.mayHaveBeenCreated] : []) + (failure.map { $0 == .mayHaveBeenCreated ? [] : [$0] } ?? [])
    }

    public func toggle(_ id: String) {
        guard !submitting else { return }
        if picked.remove(id) == nil { picked.insert(id) }
    }

    /// The sheet went away. A request that is out still ends, but opens nothing.
    public func close() { closed = true }

    /// The sign-in and the workspace it was opened in are still the ones shown.
    private var isShown: Bool { directory.isCurrent(ticket) && currentSlug() == ticket.slug }

    private var isLive: Bool { !closed && isShown }

    public func load() async {
        guard isLive, !loading else { return }
        loading = true
        defer { loading = false }
        loadFailure = nil
        // The reader is left out of the list, so who that is has to be known first.
        if currentUserID() == nil { await loadUser() }
        guard isLive else { return }
        guard currentUserID() != nil else {
            loadFailure = .unavailable
            return
        }
        await readPeople()
    }

    /// The list on screen stays when it cannot be read again.
    private func readPeople() async {
        guard isLive else { return }
        do {
            let members = try await ticket.client.workspaceListMembers(path: .init(slug: ticket.slug)).ok.body.json
            guard isLive, let me = currentUserID() else { return }
            let others = members.filter { $0.userId.caseInsensitiveCompare(me) != .orderedSame }
                .map { Person(id: $0.userId, name: $0.name) }
                .sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
            people = others
            picked.formIntersection(others.map(\.id))
        } catch {
            guard isLive, people == nil else { return }
            loadFailure = WorkspaceFailure(error)
        }
    }

    /// The sheet's button; [closing] takes the sheet away, and runs when it has nothing left to do:
    /// for a group as soon as the server has made it, before the list is read. True when the
    /// conversation opened, or is gone already.
    ///
    /// Whoever opened something else meanwhile is not taken from it.
    ///
    /// A group's POST is sent once: the route makes a new group every time and takes no
    /// idempotency key.
    public func submit(opening navigation: AppNavigation, closing: () -> Void = {}) async -> Bool {
        guard isLive, canSubmit else { return false }
        let chosen = (people ?? []).filter { picked.contains($0.id) }
        guard let first = chosen.first else { return false }
        let isGroup = chosen.count > 1
        submitting = true
        // Once let go, `submitting` may be of the next press.
        var held = true
        defer { if held { submitting = false } }
        failure = nil
        let moves = navigation.moves
        let removals = directory.removalCount
        if isGroup {
            guard await listsAreLoaded() else { return false }
            directory.groupPostBegan(ticket)
        }
        let channelID: String
        do {
            if isGroup {
                channelID = try await createGroup(chosen.map(\.id))
                // With the sheet gone nobody is told: the next one says it.
                directory.groupPostEnded(ticket, isLive ? .shown(userIDs: chosen.map(\.id)) : .unclear(userIDs: chosen.map(\.id)))
            } else {
                channelID = try await ticket.client.channelOpenDirectMessage(
                    path: .init(slug: ticket.slug), body: .json(.init(userId: first.id))
                ).ok.body.json.channelId
            }
        } catch {
            if isGroup {
                directory.groupPostEnded(
                    ticket,
                    Self.groupFailure(error) == .mayHaveBeenCreated
                        ? .unclear(userIDs: chosen.map(\.id)) : .notMade)
            }
            await failed(error, isGroup: isGroup) {
                held = false
                submitting = false
            }
            return false
        }
        // The server let the reader in, whatever the lists say next (UL-945).
        directory.noteSeen([channelID])
        guard isShown else { return false }
        // Taken away by the screens while the request was out: nothing to open.
        let takenAway = closed
        // The group exists: a sheet left over the list's read could be closed without a word of it.
        if isGroup, !takenAway { closing() }
        // Also with the sheet closed: the conversation exists and belongs in the list.
        await directory.load(workspace: ticket.slug)
        // A direct message keeps its sheet until it opens, so closing that one still counts.
        guard !takenAway, isShown, isGroup || !closed else { return false }
        // Removed before its own answer was handled: nothing to open. What was missing or removed
        // before the request is open again: the answer says so.
        if directory.isRemoved(channelID, after: removals) {
            if !isGroup { closing() }
            return true
        }
        directory.noteOpened(
            Conversation(id: channelID, people: chosen.map(\.name), isGroup: isGroup, active: true),
            members: chosen.map { MentionCandidate(userId: $0.id, name: $0.name) })
        if navigation.moves == moves { navigation.open(channel: channelID) }
        if !isGroup { closing() }
        return true
    }

    /// A group that may have been made is found by comparing the lists with those from before its POST:
    /// without them nothing is sent. False with a word on why, or when the sheet has no say any more.
    private func listsAreLoaded() async -> Bool {
        if !directory.hasLists(ticket) { await directory.load(workspace: ticket.slug) }
        // Another window's group may have gone out meanwhile.
        guard isLive, !directory.isCreatingGroup(ticket) else { return false }
        guard directory.hasLists(ticket) else {
            failure = directory.loadFailure == .offline ? .offline : .unavailable
            return false
        }
        return true
    }

    /// Sent once, and given up after `groupDeadline`: without an answer the group may exist.
    ///
    /// Whatever it is waiting for then: a token refresh goes on when its request is cancelled, so
    /// the request is not waited for. Cancelled, it is not sent again after the refresh.
    private func createGroup(_ userIDs: [String]) async throws -> String {
        creatingGroup = true
        defer { creatingGroup = false }
        let (client, slug, clock) = (ticket.client, ticket.slug, clock)
        let deadline = clock.now + Self.groupDeadline
        let post = Task {
            try await client.channelCreateGroupConversation(
                path: .init(slug: slug), body: .json(.init(userIds: userIDs))
            ).created.body.json.channelId
        }
        let timer = Task { await clock.pause(until: deadline) }
        defer {
            post.cancel()
            timer.cancel()
        }
        // The first of the two; the other one's word is dropped.
        let (answers, answer) = AsyncStream<Result<String, any Error>>.makeStream()
        Task { answer.yield(await post.result) }
        Task {
            await timer.value
            answer.yield(.failure(URLError(.timedOut)))
        }
        for await first in answers { return try first.get() }
        throw URLError(.timedOut)
    }

    private static func groupFailure(_ error: any Error) -> Failure {
        // A 408 is a proxy giving up on the answer, as a 502 or a 504: no refusal.
        if let status = error.apiError?.status, status != 408, (400..<500).contains(status) { return .groupRefused }
        return error.neverLeft ? .offline : .mayHaveBeenCreated
    }

    /// [letGo] frees the sheet for another press.
    private func failed(_ error: any Error, isGroup: Bool, letGo: () -> Void) async {
        guard isShown else { return }
        let status = error.apiError?.status
        if isGroup {
            let group = Self.groupFailure(error)
            failure = group
            if group == .groupRefused { await readPeople() }
            if group == .mayHaveBeenCreated {
                // The answer is recorded, and nothing is out: the list's read holds nobody.
                letGo()
                await directory.load(workspace: ticket.slug)
            }
        } else if status == 400 || status == 403 || status == 404 {
            failure = .forbidden
            await readPeople()
        } else {
            failure = error.isOffline ? .offline : .unavailable
        }
    }
}
