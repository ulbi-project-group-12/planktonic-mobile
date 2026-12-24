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
    private var loading = false
    private var closed = false

    /// Nil unless [directory] lists the workspace chosen on screen.
    public init?(
        directory: ChannelDirectory, currentSlug: @escaping () -> String?,
        currentUserID: @escaping () -> String?, loadUser: @escaping () async -> Void = {}
    ) {
        guard let ticket = directory.requestTicket(), ticket.slug == currentSlug() else { return nil }
        self.directory = directory
        self.ticket = ticket
        self.currentSlug = currentSlug
        self.currentUserID = currentUserID
        self.loadUser = loadUser
    }

    /// The people the search leaves on screen.
    public var shown: [Person] {
        let needle = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !needle.isEmpty else { return people ?? [] }
        return (people ?? []).filter { $0.name.localizedStandardContains(needle) }
    }

    /// One person is a direct message, never a group.
    public var isGroup: Bool { picked.count > 1 }

    public var canSubmit: Bool { !submitting && (1...Self.maxOthers).contains(picked.count) }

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

    /// The sheet's button. True when the sheet has nothing left to do and closes: the conversation
    /// opened, or it is gone already.
    ///
    /// A group's POST is sent once: the route makes a new group every time and takes no
    /// idempotency key.
    public func submit(opening navigation: AppNavigation) async -> Bool {
        guard isLive, canSubmit else { return false }
        let chosen = (people ?? []).filter { picked.contains($0.id) }
        guard let first = chosen.first else { return false }
        let isGroup = chosen.count > 1
        submitting = true
        defer { submitting = false }
        failure = nil
        let channelID: String
        do {
            if isGroup {
                channelID = try await ticket.client.channelCreateGroupConversation(
                    path: .init(slug: ticket.slug), body: .json(.init(userIds: chosen.map(\.id)))
                ).created.body.json.channelId
            } else {
                channelID = try await ticket.client.channelOpenDirectMessage(
                    path: .init(slug: ticket.slug), body: .json(.init(userId: first.id))
                ).ok.body.json.channelId
            }
        } catch {
            await failed(error, isGroup: isGroup)
            return false
        }
        guard isShown else { return false }
        // Also with the sheet closed: the conversation exists and belongs in the list.
        await directory.load(workspace: ticket.slug)
        guard isLive else { return false }
        // Removed before its own answer was handled: nothing to open.
        if directory.isLost(channelID) { return true }
        if directory.conversation(for: channelID) == nil {
            directory.noteOpened(
                Conversation(id: channelID, people: chosen.map(\.name), isGroup: isGroup, active: true),
                members: chosen.map { MentionCandidate(userId: $0.id, name: $0.name) })
        }
        navigation.open(channel: channelID)
        return true
    }

    private func failed(_ error: any Error, isGroup: Bool) async {
        guard isShown else { return }
        let status = error.apiError?.status
        if isGroup {
            if let status, (400..<500).contains(status) {
                failure = .groupRefused
                await readPeople()
            } else if error.neverLeft {
                failure = .offline
            } else {
                failure = .mayHaveBeenCreated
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
