import APIClient
import Foundation
import Observation

/// A channel that exists, for the window that did not open it.
public struct MadeChannel: Equatable, Sendable {
    public let id: String
    public let name: String
    /// A list has named it to the window.
    var wasListed = false
}

/// The new channel of one project (UL-618): what the sheet holds, and what is known of the requests sent from it. It
/// outlives the sheet, for the sign-in only, and every window that opens the sheet of this project shows the same one.
///
/// The route takes no idempotency key, so this is not a `CreateAttempt`: after a lost answer nothing tells which
/// request made a channel. A name is one in the whole workspace, so a repeat makes no second channel of it.
@MainActor
@Observable
final class ChannelCreation {
    struct Text: Equatable, Sendable {
        var name = ""
        var details = ""
        var isPrivate = false

        /// As it is sent.
        var trimmed: Text {
            Text(name: name.trimmedAsOnServer, details: details.trimmedAsOnServer, isPrivate: isPrivate)
        }
        var isEmpty: Bool { trimmed.name.isEmpty && trimmed.details.isEmpty }
    }

    /// The requests without a clear answer.
    struct Doubt: Equatable {
        struct Asked: Equatable {
            let name: String
            /// The channels that no request for the name made: all of the project before the first, archived ones too.
            var before: Set<String>
        }

        var asked: [Asked]
        /// What was sent last.
        var sent: Text

        func mayHaveMade(_ channel: ChannelSummary) -> Bool {
            asked.contains { Self.isSame($0.name, channel.name) && !$0.before.contains(channel.id.lowercased()) }
        }

        static func isSame(_ one: String, _ other: String) -> Bool { one.lowercased() == other.lowercased() }
    }

    var text = Text()
    var failure: NewChannel.Failure?
    /// The doubt there will be if the answer of the request that is out is lost.
    private(set) var sending: Doubt?
    private(set) var doubt: Doubt?
    /// Its channel was made or opened: the sheets go.
    fileprivate(set) var isDone = false
    /// The sheets that show it.
    @ObservationIgnored private var stays: [Stay] = []
    private struct Stay { weak var sheet: NewChannel? }
    /// The sheet whose window the channel opens in: the one of the press, or the first one opened after that has gone.
    @ObservationIgnored fileprivate weak var opener: NewChannel?

    var shown: [NewChannel] { stays.compactMap(\.sheet).filter(\.hasReader) }

    func add(_ sheet: NewChannel) { stays = stays.filter { $0.sheet != nil } + [Stay(sheet: sheet)] }

    /// One more request, while the project has [channels].
    func begin(_ sent: Text, among channels: [ChannelSummary]) {
        var next = doubt ?? Doubt(asked: [], sent: sent)
        if !next.asked.contains(where: { Doubt.isSame($0.name, sent.name) }) {
            next.asked.append(.init(name: sent.name, before: Set(channels.map { $0.id.lowercased() })))
        }
        next.sent = sent
        sending = next
    }

    func end(isLost: Bool) {
        if isLost { doubt = sending }
        sending = nil
    }

    /// The reader has gone to [channel], which one of the requests may have made.
    func settle(_ channel: ChannelSummary) {
        guard var rest = doubt else { return }
        rest.asked.removeAll { Doubt.isSame($0.name, channel.name) }
        for index in rest.asked.indices { rest.asked[index].before.insert(channel.id.lowercased()) }
        doubt = rest.asked.isEmpty ? nil : rest
    }
}

/// The new channels of the sign-in, by workspace and project, and the pause that a 429 asked for.
@MainActor
@Observable
final class ChannelCreations {
    struct Place: Hashable {
        let slug: String
        let projectKey: String
    }

    private(set) var isResting = false
    @ObservationIgnored private var restsUntil: ContinuousClock.Instant?
    @ObservationIgnored private var rest: Task<Void, Never>?
    @ObservationIgnored private var signIn: Int?
    @ObservationIgnored private var all: [Place: ChannelCreation] = [:]

    func creation(at place: Place, signIn: Int) -> ChannelCreation {
        if self.signIn != signIn { clear() }
        self.signIn = signIn
        let creation = all[place] ?? ChannelCreation()
        all[place] = creation
        return creation
    }

    /// The next sheet starts anew.
    func remove(_ creation: ChannelCreation) { all = all.filter { $0.value !== creation } }

    /// The limit is of the account, so it holds for every project. Of two waits the later end counts.
    func rest(for wait: Duration, _ clock: any PauseClock) {
        let end = max(clock.now + wait, restsUntil ?? clock.now)
        (restsUntil, isResting) = (end, true)
        rest?.cancel()
        rest = Task { [weak self] in
            await clock.pause(until: end)
            if !Task.isCancelled { self?.endRest() }
        }
    }

    private func endRest() {
        rest?.cancel()
        (rest, restsUntil, isResting) = (nil, nil, false)
    }

    /// The sign-in is over.
    func clear() {
        all = [:]
        signIn = nil
        endRest()
    }
}

/// The "New channel" sheet of one project in one window (UL-618).
///
/// A press sends one request, which is never repeated. A clear answer opens the channel, or says what is wrong at its
/// field. Without one nobody can know: the sheet says that the channel may exist, the list is read once, and a channel
/// of a name that was sent, which the project did not have before, is named and offered. It is never opened by itself.
///
/// While the request is out the sheet is locked, also one that is opened again after a workspace switch. If the reader
/// wanted something else by the time of the answer, the window only tells of the channel (`MadeChannel`).
@MainActor
@Observable
public final class NewChannel: Identifiable {
    /// `CHANNEL_NAME_MAX_LENGTH` and `CHANNEL_DESCRIPTION_MAX_LENGTH` in packages/contracts, which count UTF-16
    /// units.
    public nonisolated static let nameMax = 80
    public nonisolated static let descriptionMax = 1000
    /// The longest the sheet is held by a request.
    static let deadline: Duration = .seconds(30)

    public enum Failure: Equatable, Sendable {
        case nameRequired, nameTooLong, nameHasNull
        /// In the whole workspace: the channel that has the name may be archived, or one the reader cannot see.
        case nameTaken
        case nameRefused
        case descriptionTooLong, descriptionHasNull, descriptionRefused
        case refused
        /// The request never left.
        case offline

        public var isOfName: Bool {
            switch self {
            case .nameRequired, .nameTooLong, .nameHasNull, .nameTaken, .nameRefused: true
            default: false
            }
        }
        public var isOfDescription: Bool {
            switch self {
            case .descriptionTooLong, .descriptionHasNull, .descriptionRefused: true
            default: false
            }
        }
    }

    /// What the project allows, by the newest lists and refusals.
    public enum Access: Equatable, Sendable {
        /// Its channels are not read: a new one could not be told from an older one.
        case loading
        case open, forbidden, gone
    }

    private let directory: ChannelDirectory
    private let navigation: AppNavigation
    private let ticket: ChannelDirectory.RequestTicket
    private let projectKey: String
    private let clock: any PauseClock
    private let creation: ChannelCreation
    private var closed = false
    /// `AppNavigation.place` when the reader last asked for the channel: at the press, or when the sheet of a request
    /// that is out was opened again.
    @ObservationIgnored private var place: [Int]

    /// Nil unless the project on screen allows it.
    public init?(
        directory: ChannelDirectory, projectKey: String, navigation: AppNavigation,
        clock: any PauseClock = SystemPauseClock()
    ) {
        guard let ticket = directory.requestTicket(), !navigation.hasLeft(workspace: ticket.slug),
            directory.chatProjects.contains(where: { $0.key == projectKey && $0.canCreateChannel })
        else { return nil }
        (self.directory, self.navigation, self.ticket) = (directory, navigation, ticket)
        (self.projectKey, self.clock) = (projectKey, clock)
        creation = directory.channelCreations.creation(
            at: .init(slug: ticket.slug, projectKey: projectKey), signIn: ticket.signIn)
        place = navigation.place
        if creation.sending != nil, creation.opener?.hasReader != true { creation.opener = self }
        creation.add(self)
    }

    public var name: String {
        get { creation.text.name }
        set { edit(\.name, newValue) { $0.isOfDescription } }
    }
    public var details: String {
        get { creation.text.details }
        set { edit(\.details, newValue) { $0.isOfName } }
    }
    public var isPrivate: Bool {
        get { creation.text.isPrivate }
        set { edit(\.isPrivate, newValue) { $0.isOfName || $0.isOfDescription } }
    }

    /// [keeps]: a failure that is about another field stays true.
    private func edit<Value: Equatable>(
        _ field: WritableKeyPath<ChannelCreation.Text, Value>, _ value: Value, keeps: (Failure) -> Bool
    ) {
        guard !isSending, creation.text[keyPath: field] != value else { return }
        creation.text[keyPath: field] = value
        if let failure = creation.failure, !keeps(failure) { creation.failure = nil }
    }

    private var project: ProjectChannels? {
        guard directory.workspaceSlug == ticket.slug else { return nil }
        return directory.chatProjects.first { $0.key == projectKey }
    }

    /// Nil while the project may not be named.
    public var projectName: String? { project?.name }

    public var access: Access {
        guard directory.workspaceSlug == ticket.slug, directory.loadedSlug == ticket.slug else { return .loading }
        guard let project else { return .gone }
        guard project.canCreateChannel else { return .forbidden }
        return project.channelsAreRead ? .open : .loading
    }

    /// Not said while `access` says more: a 403 and a 404 are `refused` for the case that the lists still allow it.
    public var failure: Failure? {
        creation.failure == .refused && (access == .forbidden || access == .gone) ? nil : creation.failure
    }
    /// After a 429, for every project.
    public var isResting: Bool { directory.channelCreations.isResting }
    /// The request is out, from this sheet or another one of the project.
    public var isSending: Bool { creation.sending != nil }
    /// The reader cannot close the sheet then: nothing else would tell them of a refusal.
    public var canClose: Bool { !isSending }
    public var canSubmit: Bool { !isSending && !isResting && !creation.isDone && access == .open }
    /// The sheet has nothing left to do.
    public var isDone: Bool { creation.isDone }
    /// An earlier press may have made a channel. No later failure takes that back.
    public var mayExist: Bool { creation.doubt != nil }

    /// A channel that an earlier press may have made: it has a name that was sent, and is new in this project.
    public var found: ChannelSummary? {
        guard let doubt = creation.doubt else { return nil }
        return project?.channels.first {
            doubt.mayHaveMade($0) && !directory.hidesName($0.id)
        }
    }

    var isShown: Bool {
        !closed && directory.isSameSignIn(ticket) && !navigation.hasLeft(workspace: ticket.slug)
    }

    /// Somebody can be told through it. Only what is done for an answer or for another window asks this: a press on the
    /// sheet itself always counts.
    var hasReader: Bool { isShown && !navigation.isGone }

    /// The sheet opened. A project whose channels could not be read with it is asked for once more.
    public func prepare() async {
        if isShown, access == .loading { await directory.reload() }
    }

    /// "Cancel": the text goes, unless it may have made a channel. Then the reader closes the sheet to look for that,
    /// and finds the text again. The text of a sheet that another window shows too stays there.
    public func cancel() {
        guard canClose, isShown else { return }
        leave()
        if creation.shown.isEmpty, creation.doubt == nil || creation.text.isEmpty {
            directory.channelCreations.remove(creation)
        }
    }

    /// The sheet went away. Not by "Cancel", so the next one starts with its text; with its workspace gone, also with
    /// the reason of a refusal, which the reader may not have seen.
    public func close() {
        if isShown { leave() }
        closed = true
    }

    /// The reader has seen the failure, unless another window goes on showing it.
    private func leave() {
        closed = true
        if creation.shown.isEmpty { creation.failure = nil }
    }

    public func submit() async {
        guard isShown, canSubmit else { return }
        creation.failure = invalid
        guard creation.failure == nil else { return }
        let sent = creation.text.trimmed
        creation.begin(sent, among: directory.knownChannels(of: projectKey))
        creation.opener = self
        place = navigation.place
        let removals = directory.removalCount
        let askedAt = SavedOrder.next()
        do {
            let made = try await create(sent)
            guard directory.isSameSignIn(ticket) else { return }
            // Refused since the press, also when that is over: only a list of after it says that the channel is the reader's.
            // Until then the answer is as good as lost, and `found` names the channel once it is listed.
            guard !isHere || directory.maySpeak(askedAt: askedAt) || directory.projectChannel(made.id) != nil else {
                creation.end(isLost: true)
                return await directory.reload()
            }
            await opened(made, after: removals)
        } catch {
            let isLost = CreateFailure(error, keyUsed: "", naming: "") == .lost
            guard directory.isSameSignIn(ticket) else { return }
            creation.end(isLost: isLost)
            await failed(error, isLost: isLost, askedAt: askedAt)
        }
    }

    /// The lists of the project's workspace are the ones here.
    private var isHere: Bool { directory.workspaceSlug == ticket.slug }

    private func opened(_ made: ChannelSummary, after removals: Int) async {
        let opener = creation.opener ?? self
        let others = creation.shown.filter { $0 !== opener }
        let isListed = isHere && directory.noteCreated(made, in: projectKey, after: removals)
        // The shell of the press has gone, and nobody else can be told: as good as lost, so the next sheet names it.
        let isUntold = isListed && opener.navigation.isGone && others.isEmpty
        creation.end(isLost: isUntold)
        if !isUntold {
            directory.channelCreations.remove(creation)
            creation.isDone = true
        }
        // Shown again, that workspace reads its lists.
        guard isHere else { return }
        if isListed, !isUntold {
            if opener.place == opener.navigation.place {
                opener.navigation.open(channel: made.id)
            } else {
                opener.tell(made)
            }
            for other in others { other.tell(made) }
        }
        await directory.reload()
    }

    private func tell(_ made: ChannelSummary) {
        if !navigation.hasLeft(workspace: ticket.slug) { navigation.tell(MadeChannel(id: made.id, name: made.name)) }
    }

    private func failed(_ error: any Error, isLost: Bool, askedAt: Int) async {
        switch error.apiError?.status {
        case _ where isLost: break
        // It says itself that the workspace is refused, and nothing was sent.
        case nil where error.isHeldBack: break
        case 404 where ChannelDirectory.namesWorkspace(error):
            creation.failure = .refused
            directory.workspaceRefused(to: ticket, askedAt: askedAt)
        case nil: creation.failure = .offline
        case 400:
            let paths = error.apiError?.issuePaths ?? []
            creation.failure =
                paths.contains("name") ? .nameRefused : paths.contains("description") ? .descriptionRefused : .refused
        case 403 where error.isOfAccount: creation.failure = .refused
        // `access` says these two, until a list says otherwise.
        case 403:
            creation.failure = .refused
            if isHere { await directory.creationRefused(projectKey, .forbidden, askedAt: askedAt) }
        case 404:
            creation.failure = .refused
            if isHere { await directory.creationRefused(projectKey, .gone, askedAt: askedAt) }
        case 409: creation.failure = .nameTaken
        case 429: directory.channelCreations.rest(for: error.apiError?.limitedFor ?? .zero, clock)
        default: creation.failure = .refused
        }
        // Once, to name what a lost answer may have made. The sheet is free by now.
        if isLost || creation.failure == .nameTaken && mayExist, isHere { await directory.reload() }
    }

    /// The button of `found`. True when the sheet is to go. Only the text that was sent for this very channel goes with
    /// it: any other may be in no channel, so the next sheet starts with it.
    public func openFound() -> Bool {
        guard isShown, !isSending, let found else { return false }
        leave()
        let text = creation.text.trimmed
        let isSent = text == creation.doubt?.sent && ChannelCreation.Doubt.isSame(text.name, found.name)
        creation.settle(found)
        if isSent, mayExist {
            // Other names are still in doubt.
            creation.text = .init()
        } else if isSent {
            directory.channelCreations.remove(creation)
            creation.isDone = true
        }
        navigation.open(channel: found.id)
        return true
    }

    private var invalid: Failure? {
        let text = creation.text.trimmed
        if text.name.isEmpty { return .nameRequired }
        if text.name.utf16.count > Self.nameMax { return .nameTooLong }
        if text.name.unicodeScalars.contains("\0") { return .nameHasNull }
        if text.details.utf16.count > Self.descriptionMax { return .descriptionTooLong }
        return text.details.unicodeScalars.contains("\0") ? .descriptionHasNull : nil
    }

    /// Sent once, and given up after `deadline`. Cancelled then, it is not sent again after a token refresh.
    private func create(_ text: ChannelCreation.Text) async throws -> ChannelSummary {
        let (client, slug, projectKey) = (ticket.client, ticket.slug, projectKey)
        // As for a new message: right before each sending.
        let mayLeave: @Sendable () async -> Bool = { @MainActor [directory, ticket] in !directory.isRefused(ticket) }
        let post = Departure.$mayLeave.withValue(mayLeave) { Task {
            let made = try await client.channelCreate(
                path: .init(slug: slug, key: projectKey),
                body: .json(
                    .init(description: text.details, name: text.name, _type: text.isPrivate ? ._private : ._public))
            ).created.body.json
            return ChannelSummary(
                id: made.id, name: made.name, access: made._type == "PRIVATE" ? .private : .public)
        } }
        defer { post.cancel() }
        return try await clock.result(of: post, within: Self.deadline)
    }
}
