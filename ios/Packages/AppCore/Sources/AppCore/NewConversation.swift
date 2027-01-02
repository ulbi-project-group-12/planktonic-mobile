import APIClient
import Foundation
import Observation

/// Whoever can ask for the profile again. A protocol for the same reason as `SocketClock`.
@MainActor
public protocol ProfileSource {
    func refreshProfile() async
}

extension SessionStore: ProfileSource {}

/// The "New message" sheet of one workspace (UL-624): one person picked opens the direct message,
/// several create a group conversation.
///
/// It belongs to the sign-in and the workspace it was opened in. After the sheet closed, another
/// workspace was chosen or the sign-in ended, a late answer opens nothing.
///
/// A group is created once also after a lost answer (UL-1060): `CreateAttempt`, one for each workspace of the
/// sign-in, keeps the key of the request until it is known what was made.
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
        /// No clear answer to the POST of the people ticked: their group may exist.
        case mayHaveBeenCreated
        /// The same for people ticked earlier: if that group exists, this one is not made yet.
        case earlierMayExist
        /// A group of people ticked earlier exists, and this one was not made.
        case earlierExists
        /// A group was made earlier, and the reader has left it.
        case earlierLeft
        /// Another window has just made a group of the people ticked.
        case createdElsewhere
        case offline
        case unavailable
    }

    /// The other people of the workspace by name; nil until they are read, and again once the workspace was refused.
    public var people: [Person]? { directory.maySpeak(askedAt: readAt) ? read : nil }
    private var read: [Person]?
    /// When `read` was asked for.
    private var readAt = 0
    public var isRefused: Bool { directory.isRefused }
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
    private let profile: (any ProfileSource)?
    private let clock: any PauseClock
    /// A group's POST is out: its answer is the only word on whether the group exists.
    public private(set) var creatingGroup = false
    /// The load that is out. One that a connect has replaced changes nothing.
    private var loading: Int?
    private var wasOpened = false
    @ObservationIgnored private var unconfirmed = UnconfirmedRows()
    private var closed = false
    /// Its group was made or opened, and it is going: it makes no other one.
    private var isDone = false
    private let attempt: CreateAttempt<Set<String>>
    /// This stay of the sheet on screen, for `attempt`.
    private let opening: Int

    /// Nil unless [directory] lists the workspace chosen on screen.
    public init?(
        directory: ChannelDirectory, currentSlug: @escaping () -> String?,
        currentUserID: @escaping () -> String?, profile: (any ProfileSource)? = nil,
        clock: any PauseClock = SystemPauseClock()
    ) {
        self.clock = clock
        guard let ticket = directory.requestTicket(), ticket.slug == currentSlug() else { return nil }
        self.directory = directory
        self.ticket = ticket
        self.currentSlug = currentSlug
        self.currentUserID = currentUserID
        self.profile = profile
        attempt = directory.groupAttempt(for: ticket)
        opening = attempt.open()
        directory.tellOfConnects(self)
    }

    /// The people the search leaves on screen.
    public var shown: [Person] {
        let needle = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !needle.isEmpty else { return people ?? [] }
        return (people ?? []).filter { $0.name.localizedStandardContains(needle) }
    }

    /// One person is a direct message, never a group.
    public var isGroup: Bool { picked.count > 1 }

    /// The reader cannot close the sheet while a group is being created: nothing else would tell them what
    /// came of it. The screens can still take it away: another workspace, the end of the sign-in.
    public var canClose: Bool { !creatingGroup }

    /// The longest the sheet is held by a group's POST.
    private static let groupDeadline: Duration = .seconds(30)

    /// No second group while one is being created, also by another sheet of this workspace.
    public var canSubmit: Bool {
        !submitting && !isCreating && !isDone && !isRefused && people != nil && (1...Self.maxOthers).contains(picked.count)
    }

    /// What the button waits for: a group being created, here, in another window, or by an earlier sheet that
    /// went with a workspace switch.
    public var isCreating: Bool { creatingGroup || (isGroup && attempt.isSending) }

    private var pickedPeople: Set<String> { Set(picked.map { $0.lowercased() }) }

    private var earlier: CreateAttempt<Set<String>>.Earlier? {
        isDone ? nil : attempt.earlier(in: opening, holding: pickedPeople)
    }

    /// What the sheet says: what is known of the groups asked for in this workspace, by this sheet or another
    /// one, and its own failure. It forbids nothing. An api from before the key ignores it, and nothing in its
    /// answers says so: the words for a lost answer promise no more than "should" and "may".
    public var notices: [Failure] {
        var said: [Failure] = []
        if let earlier {
            said = [earlier.id == nil ? .earlierLeft : earlier.isFromOtherForm ? .createdElsewhere : .earlierExists]
        } else if isGroup, !isDone, !attempt.isSending, !attempt.unanswered.isEmpty {
            let people = pickedPeople
            said = [attempt.unanswered.allSatisfy { $0 == people } ? .mayHaveBeenCreated : .earlierMayExist]
        }
        return said + (failure.map { [$0] } ?? [])
    }

    /// The group that `notices` says exists, to be opened with `openEarlier`.
    public var earlierGroupID: String? { earlier?.id }

    /// A few names of who is in it; nil when they are not known here.
    public var earlierNames: String? {
        guard let earlier, let id = earlier.id else { return nil }
        let made = earlier.content ?? []
        let names =
            (directory.hidesName(id) ? nil : directory.conversation(for: id)?.people)
            ?? (people ?? []).filter { made.contains($0.id.lowercased()) }.map(\.name)
        let short = names.prefix(3).joined(separator: ", ")
        guard !short.isEmpty else { return nil }
        return names.count > 3 || short.count > 40 ? short.prefix(40).trimmingCharacters(in: .whitespaces) + "\u{2026}" : short
    }

    public func toggle(_ id: String) {
        guard !submitting else { return }
        if picked.remove(id) == nil { picked.insert(id) }
    }

    /// The sheet went away. A request that is out still ends, but opens nothing.
    public func close() {
        closed = true
        // Taken away with its workspace, it may not have had the time to say anything.
        if isShown { attempt.close(opening) }
    }

    /// The sign-in and the workspace it was opened in are still the ones shown.
    private var isShown: Bool { directory.isCurrent(ticket) && currentSlug() == ticket.slug }

    private var isLive: Bool { !closed && isShown }

    /// "Try again" of a refused workspace: only its lists open it.
    public func reopen() async {
        guard isLive else { return }
        await directory.load(workspace: ticket.slug)
    }

    public func load() async {
        guard isLive, loading == nil else { return }
        wasOpened = true
        let turn = SavedOrder.next()
        loading = turn
        defer { if loading == turn { loading = nil } }
        loadFailure = nil
        // The reader is left out of the list, so who that is has to be known first.
        if currentUserID() == nil { await profile?.refreshProfile() }
        guard isLive else { return }
        guard currentUserID() != nil else {
            guard loading == turn else { return }
            loadFailure = .unavailable
            return
        }
        // Refused, and let in again, while the answer was on its way: it is of before, and nobody else asks.
        repeat { await readPeople() } while isLive && loading == turn && !isRefused && people == nil && loadFailure == nil
    }

    /// The people of before may be gone since (`UnconfirmedRows`). The ticks, the search and a request that is out stay.
    func connected() {
        guard isLive, wasOpened, !isRefused else { return }
        _ = unconfirmed.connected(hasRows: people != nil, on: directory.pauses) { [weak self] in self?.takeOut() }
        loading = nil
        Task { await load() }
    }

    /// No read has confirmed them. One that is out brings them back.
    private func takeOut() {
        unconfirmed.settle()
        read = nil
    }

    /// The list on screen stays when it cannot be read again, if it is confirmed and the socket is connected.
    private func readPeople() async {
        guard isLive else { return }
        let askedAt = SavedOrder.next()
        do {
            let members = try await ticket.client.workspaceListMembers(path: .init(slug: ticket.slug)).ok.body.json
            guard isLive, directory.maySpeak(askedAt: askedAt), unconfirmed.isConfirmed(by: askedAt), let me = currentUserID()
            else { return }
            unconfirmed.settle()
            let others = members.filter { $0.userId.caseInsensitiveCompare(me) != .orderedSame }
                .map { Person(id: $0.userId, name: $0.name) }
                .sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
            (read, readAt) = (others, askedAt)
            picked.formIntersection(others.map(\.id))
        } catch {
            if ChannelDirectory.isRefusal(error) { directory.workspaceRefused(to: ticket, askedAt: askedAt) }
            guard isLive, directory.maySpeak(askedAt: askedAt), unconfirmed.isConfirmed(by: askedAt) else { return }
            if unconfirmed.failed(isConnected: !directory.isOffline) { takeOut() }
            guard people == nil else { return }
            loadFailure = WorkspaceFailure(error)
        }
    }

    /// The sheet's button; [closing] takes the sheet away, and runs when it has nothing left to do:
    /// for a group as soon as the server has made it, before the list is read. True when the
    /// conversation opened, or is gone already.
    ///
    /// Whoever opened something else meanwhile is not taken from it.
    ///
    /// A press sends one request, and nothing is sent without one. A group's repeats its key while an earlier
    /// answer is missing: the server then opens the group it has made.
    public func submit(opening navigation: AppNavigation, closing: () -> Void = {}) async -> Bool {
        guard isLive, canSubmit else { return false }
        let chosen = (people ?? []).filter { picked.contains($0.id) }
        guard let first = chosen.first else { return false }
        let isGroup = chosen.count > 1
        var sending: CreateAttempt<Set<String>>.Sending?
        if isGroup {
            sending = attempt.begin(Set(chosen.map { $0.id.lowercased() }), in: opening, now: clock.now)
            guard sending != nil else { return false }
        }
        submitting = true
        // Once let go, `submitting` may be of the next press.
        var held = true
        defer { if held { submitting = false } }
        failure = nil
        let place = navigation.place
        let removals = directory.removalCount
        let askedAt = SavedOrder.next()
        let channelID: String
        do {
            if let sending {
                channelID = try await Departure.$mayLeave.withValue(mayLeave) {
                    try await createGroup(chosen.map(\.id), key: sending.key)
                }
                // With the sheet gone nobody is told: the next press finds the group.
                isDone = isLive
                attempt.made(channelID, by: sending, isShown: isLive, now: clock.now)
            } else {
                channelID = try await Departure.$mayLeave.withValue(mayLeave) {
                    try await ticket.client.channelOpenDirectMessage(
                        path: .init(slug: ticket.slug), body: .json(.init(userId: first.id))
                    ).ok.body.json.channelId
                }
            }
        } catch {
            // Another 403 or 404 is about the people picked.
            if error.apiError?.code == "workspace.not_found" { directory.workspaceRefused(to: ticket, askedAt: askedAt) }
            guard let sending else {
                await directFailed(error, askedAt: askedAt)
                return false
            }
            let outcome = CreateFailure(error, keyUsed: "channel.client_request_id_reused", naming: "channelId")
            attempt.failed(outcome, sending, isShown: isLive, now: clock.now)
            await groupFailed(outcome, error, askedAt: askedAt) {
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
        // Refused since the press, also when that is over: only a list of after it says that the conversation is the reader's.
        guard directory.maySpeak(askedAt: askedAt) || directory.conversation(for: channelID) != nil else { return false }
        // Removed before its own answer was handled: nothing to open. What was missing or removed
        // before the request is open again: the answer says so.
        if directory.isRemoved(channelID, after: removals) {
            if !isGroup { closing() }
            return true
        }
        directory.noteOpened(
            Conversation(id: channelID, people: chosen.map(\.name), isGroup: isGroup, active: true),
            members: chosen.map { MentionCandidate(userId: $0.id, name: $0.name) })
        if navigation.place == place { navigation.open(channel: channelID) }
        if !isGroup { closing() }
        return true
    }

    /// Asked right before each sending, which can wait for a new token: nothing leaves for a refused workspace.
    private var mayLeave: @Sendable () async -> Bool {
        { @MainActor [directory, ticket] in !directory.isRefused(ticket) }
    }

    /// The button of a notice that a group exists already. [closing] takes the sheet away.
    ///
    /// A listed group opens at once. One that no list names, or that is closed here, is asked for itself: a list
    /// can lack a group that exists, and a row can outlive a removal. Only its refusal or a removal heard
    /// meanwhile says that the reader is out.
    public func openEarlier(in navigation: AppNavigation, closing: () -> Void = {}) async {
        guard isLive, !submitting, let id = earlier?.id else { return }
        submitting = true
        defer { submitting = false }
        failure = nil
        if directory.conversation(for: id) == nil || !directory.reaches(id) {
            let place = navigation.place
            let removals = directory.removalCount
            let seen = directory.sightings.count(in: id)
            let askedAt = SavedOrder.next()
            do {
                let group = try await ticket.client.channelGetById(path: .init(slug: ticket.slug, channelId: id)).ok.body.json
                // A feed that was refused opens only by a read of its own.
                if isLive { await directory.reopen(id) }
                guard isLive, directory.maySpeak(askedAt: askedAt), earlier?.id == id, navigation.place == place else { return }
                guard !directory.isRemoved(id, after: removals) else { return attempt.earlierIsGone() }
                let people = group.groupParticipants ?? []
                directory.noteOpened(
                    Conversation(id: id, people: people.map(\.name), isGroup: true, active: people.contains(where: \.active)),
                    members: people.filter(\.active).map { MentionCandidate(userId: $0.userId, name: $0.name) })
            } catch {
                if ChannelDirectory.namesWorkspace(error) { directory.workspaceRefused(to: ticket, askedAt: askedAt) }
                // The workspace was refused since, or with this: that says nothing of the group, and the button stays.
                guard directory.maySpeak(askedAt: askedAt) else { return }
                if MessageFeed.closesChannel(error), directory.isSameSignIn(ticket) {
                    directory.noteRefused(id, askedAt: askedAt)
                }
                guard isLive, earlier?.id == id else { return }
                if directory.isRemoved(id, after: removals) { return attempt.earlierIsGone() }
                guard MessageFeed.closesChannel(error) else {
                    failure = error.isOffline ? .offline : .unavailable
                    return
                }
                // Let in since the question: the refusal is the older news, and the button is still there.
                if directory.sightings.count(in: id) == seen { attempt.earlierIsGone() }
                return
            }
        }
        // As after a creation: a tap on the sheet while it goes makes nothing.
        isDone = true
        navigation.open(channel: id)
        closing()
    }

    /// Sent once, and given up after `groupDeadline`: without an answer the group may exist.
    ///
    /// Whatever it is waiting for then: a token refresh goes on when its request is cancelled, so
    /// the request is not waited for. Cancelled, it is not sent again after the refresh.
    private func createGroup(_ userIDs: [String], key: String) async throws -> String {
        creatingGroup = true
        defer { creatingGroup = false }
        let (client, slug, clock) = (ticket.client, ticket.slug, clock)
        let deadline = clock.now + Self.groupDeadline
        let post = Task {
            try await client.channelCreateGroupConversation(
                path: .init(slug: slug), body: .json(.init(clientRequestId: .value(key), userIds: userIDs))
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

    /// [letGo] frees the sheet for another press.
    private func groupFailed(_ outcome: CreateFailure, _ error: any Error, askedAt: Int, letGo: () -> Void) async {
        if case .keyUsed(let id?) = outcome {
            // The server let the reader in, whatever the lists say next (UL-945).
            directory.noteSeen([id])
        }
        guard isShown else { return }
        if outcome == .refused {
            guard !isOfWorkspace(error, askedAt: askedAt) else { return }
            failure = error.neverLeft ? .offline : .groupRefused
            if failure == .groupRefused { await readPeople() }
            return
        }
        // `attempt` says it, and nothing is out: the list's read holds nobody.
        letGo()
        await directory.load(workspace: ticket.slug)
    }

    /// Nothing was sent, or it was refused with the workspace: the sheet says that, and it is not about the people.
    private func isOfWorkspace(_ error: any Error, askedAt: Int) -> Bool {
        error.isHeldBack || ChannelDirectory.isRefusal(error) && !directory.maySpeak(askedAt: askedAt)
    }

    private func directFailed(_ error: any Error, askedAt: Int) async {
        guard isShown, !isOfWorkspace(error, askedAt: askedAt) else { return }
        let status = error.apiError?.status
        if status == 400 || status == 403 || status == 404 {
            failure = .forbidden
            await readPeople()
        } else {
            failure = error.isOffline ? .offline : .unavailable
        }
    }
}

extension NewConversation: ReadsOnConnect {}
