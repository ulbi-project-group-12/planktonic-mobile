import APIClient
import Foundation
import Observation
import OpenAPIRuntime

public struct Workspace: Equatable, Identifiable, Sendable {
    public let id: String
    public let name: String
    public let slug: String

    public init(id: String, name: String, slug: String) {
        self.id = id
        self.name = name
        self.slug = slug
    }
}

/// An invitation as its link shows it, before it is accepted.
public struct InvitePreview: Equatable, Sendable {
    public let workspaceName: String
    public let workspaceSlug: String
    /// `MEMBER` or `ADMIN`.
    public let role: String
}

/// A secret invitation token waiting to be shown (never logged: it lets anyone join).
public struct PendingInvite: Equatable, Identifiable, Sendable {
    public let token: String
    public var id: String { token }

    public init(token: String) {
        self.token = token
    }
}

/// An invitation to a private channel (UL-620), as its link names it. Only the invited account can accept it.
public struct PendingChannelInvite: Equatable, Identifiable, Sendable {
    public let workspaceSlug: String
    public let channelID: String
    public let inviteID: String
    /// The link names no invitation: the sheet says so and asks for nothing.
    var isDamaged = false
    /// The sheet of this opening. What was pressed in one that is closed is not taken for a press in the
    /// next, also when that has the same link.
    public let id = UUID()
    /// The sign-in it was opened under; nil while nobody was signed in.
    fileprivate(set) var signIn: Int?

    fileprivate func isSameLink(as other: Self) -> Bool {
        (workspaceSlug, channelID, inviteID) == (other.workspaceSlug, other.channelID, other.inviteID)
    }
}

/// Why a workspace action failed, by status and `code` (packages/contracts/src/workspace.ts, invite.ts).
public enum WorkspaceFailure: Error, Equatable, Sendable {
    case slugTaken
    /// The server rejected a field: [code] is its error code, e.g. `workspace.slug_reserved`.
    case invalid(code: String?)
    case workspaceNotFound
    case inviteNotFound
    /// Expired, already used or revoked: [code] tells which (`invite.expired`, …).
    case inviteGone(code: String?)
    case inviteForbidden
    case offline
    case unavailable

    public init(_ error: any Error) {
        guard let api = error.apiError else {
            self = error.isOffline ? .offline : .unavailable
            return
        }
        switch (api.status, api.code) {
        case (409, "workspace.slug_taken"?): self = .slugTaken
        case (400, _): self = .invalid(code: api.issueCode ?? api.code)
        case (404, "invite.not_found"?): self = .inviteNotFound
        case (404, _): self = .workspaceNotFound
        case (410, _): self = .inviteGone(code: api.code)
        case (403, "invite.accept_forbidden"?): self = .inviteForbidden
        default: self = .unavailable
        }
    }
}

/// The rules of a workspace slug (WORKSPACE_SLUG_PATTERN and RESERVED_WORKSPACE_SLUGS).
public enum WorkspaceSlugRule {
    public static let maxLength = 40
    public static let reserved: Set<String> = ["create"]
    /// Longest name (WORKSPACE_NAME_MAX_LENGTH).
    public static let nameMaxLength = 80

    public static func isValid(_ slug: String) -> Bool {
        guard !slug.isEmpty, slug.count <= maxLength, !reserved.contains(slug),
            slug.allSatisfy(isSlugCharacter), slug.first != "-", slug.last != "-"
        else { return false }
        return true
    }

    /// A slug proposed from a name: Latin letters (other scripts transliterated), digits and single
    /// inner hyphens, at most 40 characters. Empty when nothing usable is left. Russian follows the
    /// web's table (apps/web/src/shared/lib/transliterate.ts), so both propose the same slug.
    public static func suggest(from name: String) -> String {
        let russian = name.lowercased().map { russianLatin[$0] ?? String($0) }.joined()
        let plain = russian.applyingTransform(StringTransform("Any-Latin; Latin-ASCII"), reverse: false) ?? russian
        var slug = ""
        for character in plain.lowercased() {
            if isSlugCharacter(character), character != "-" {
                slug.append(character)
            } else if !slug.isEmpty, slug.last != "-" {
                slug.append("-")
            }
        }
        slug = String(slug.prefix(maxLength))
        while slug.last == "-" { slug.removeLast() }
        return reserved.contains(slug) ? "" : slug
    }

    /// Latin for the Russian lowercase alphabet U+0430…U+044F in its order (hard and soft signs
    /// drop out), plus yo (U+0451). Built from code points: Swift sources stay free of Cyrillic
    /// (pnpm check:cyrillic, docs/i18n.md).
    private static let russianLatin: [Character: String] = {
        let latin = [
            "a", "b", "v", "g", "d", "e", "zh", "z", "i", "y", "k", "l", "m", "n", "o", "p",
            "r", "s", "t", "u", "f", "kh", "ts", "ch", "sh", "shch", "", "y", "", "e", "yu", "ya",
        ]
        var table: [Character: String] = [:]
        for (index, value) in latin.enumerated() {
            table[Character(Unicode.Scalar(0x0430 + index)!)] = value
        }
        table[Character(Unicode.Scalar(0x0451)!)] = "yo"
        return table
    }()

    private static func isSlugCharacter(_ character: Character) -> Bool {
        character.isASCII && (character.isLowercase || character.isNumber || character == "-")
    }
}

/// The user's workspaces and the current one (UL-503). The current slug is kept on the device and
/// restored at launch; when it is no longer in the list (left, removed: the api answers 403/404)
/// the first one is current.
@MainActor
@Observable
public final class WorkspaceStore {
    public private(set) var workspaces: [Workspace] = []
    public private(set) var currentSlug: String?
    /// False until the list has loaded once.
    public private(set) var loaded = false
    /// The last load failed and nothing is shown yet.
    public private(set) var loadFailure: WorkspaceFailure?
    /// An invitation link opened (or returned by a sign-in) and not answered yet.
    public var pendingInvite: PendingInvite?

    /// See `channelInvite`: also one of another sign-in.
    private var openedChannelInvite: PendingChannelInvite?

    let sessionClient: SessionClient
    /// Of the sign-in at the moment of the call.
    private var client: Client { sessionClient.current }
    private let defaults: UserDefaults
    private let storageKey: String
    /// Bumped by every load and reset: an answer to an older one is dropped (a list of the user
    /// before a sign-out, or one from before an invitation was accepted).
    private var generation = 0
    /// `generation` before the newest search that changed the list: a load from then or earlier knows less.
    private var outdated = 0
    /// Counts what the user chose: the newest one wins.
    private(set) var choices = 0
    /// Bumped by reset only: a workspace created or joined before a sign-out is not the next user's.
    private var scope = 0

    public init(client: SessionClient, defaults: UserDefaults = .standard, storageKey: String = "workspace.current") {
        sessionClient = client
        self.defaults = defaults
        self.storageKey = storageKey
        currentSlug = defaults.string(forKey: storageKey)
    }

    public var current: Workspace? {
        workspaces.first { $0.slug == currentSlug }
    }

    /// The channel invitation to show. One opened while signed out waits for whoever signs in next; after
    /// that it is of that sign-in alone, and nobody else sees it.
    public var channelInvite: PendingChannelInvite? {
        guard let invite = openedChannelInvite, invite.signIn == nil || invite.signIn == sessionClient.signIn
        else { return nil }
        return invite
    }

    public func open(channelInvite destination: AppDestination) {
        var invite = PendingChannelInvite(workspaceSlug: "", channelID: "", inviteID: "", isDamaged: true)
        switch destination {
        case .channelInvite(let slug, let channelID, let inviteID):
            if UUID(uuidString: channelID) != nil, UUID(uuidString: inviteID) != nil {
                invite = PendingChannelInvite(workspaceSlug: slug, channelID: channelID, inviteID: inviteID)
            }
        case .damagedChannelInvite: break
        default: return
        }
        // Tapped again while its sheet is open: that one goes on, with what is on its way.
        if let shown = channelInvite, shown.isSameLink(as: invite) { return }
        invite.signIn = sessionClient.signIn
        openedChannelInvite = invite
    }

    /// Somebody has signed in: a link opened before that is theirs from now on, also when their session ends
    /// before the app's screens show.
    public func claimChannelInvite() {
        if openedChannelInvite?.signIn == nil { openedChannelInvite?.signIn = sessionClient.signIn }
    }

    public func closeChannelInvite(_ id: PendingChannelInvite.ID) {
        if openedChannelInvite?.id == id { openedChannelInvite = nil }
    }

    /// Loads the list and settles the current workspace.
    public func load() async {
        // An answer that is only older than a search is asked for again: the search's list may itself be from
        // before a workspace was joined, and nobody else would ask.
        while await loadOnce() {}
    }

    /// True when the answer was dropped for that reason alone.
    private func loadOnce() async -> Bool {
        generation += 1
        let started = generation
        do {
            let list = try await client.workspaceList().ok.body.json
            guard started == generation else { return false }
            guard started > outdated else { return !Task.isCancelled }
            workspaces = list.map { Workspace(id: $0.id, name: $0.name, slug: $0.slug) }
            loaded = true
            loadFailure = nil
            settleCurrent()
        } catch {
            guard started == generation else { return false }
            guard started > outdated else { return !Task.isCancelled }
            loadFailure = WorkspaceFailure(error)
        }
        return false
    }

    /// Looks for [slug] in a new list and adds only that workspace, joined since the last one. The rest waits
    /// for the next `load`: without the current workspace the list would choose another one, which deletes
    /// what is unsent, and nobody asked for that. `workspaceNotFound`: the reader is not in it.
    ///
    /// Until a first list has loaded this one stands in for it, whole. It does not count as loaded when the
    /// open workspace is not in it: only a `load` leaves that one.
    func find(_ slug: String) async -> WorkspaceFailure? {
        let (started, before) = (scope, generation)
        do {
            let list = try await client.workspaceList().ok.body.json
                .map { Workspace(id: $0.id, name: $0.name, slug: $0.slug) }
            guard started == scope else { return .unavailable }
            let found = list.first { $0.slug == slug }
            if !loaded {
                workspaces = list
                if currentSlug == nil || current != nil {
                    (loaded, loadFailure, outdated) = (true, nil, before)
                    settleCurrent()
                }
            } else if let found, !workspaces.contains(where: { $0.slug == slug }) {
                workspaces.append(found)
                outdated = before
            }
            return found == nil ? .workspaceNotFound : nil
        } catch {
            return error.isOffline ? .offline : .unavailable
        }
    }

    /// The user wants something whose workspace is known later: a choice that still waits yields to it. Returns `choices`, which
    /// stays so until they choose again.
    func beginChoice() -> Int {
        choices += 1
        return choices
    }

    /// Opens [slug] if it is one of the user's; otherwise reloads the list once (just joined).
    public func select(_ slug: String) async {
        let mine = beginChoice()
        if !workspaces.contains(where: { $0.slug == slug }) { await load() }
        // Another one was chosen during the load.
        if mine == choices { enter(slug) }
    }

    /// The same at once; false when [slug] is not in the list. Also of the one that is open: an older wish that still waits
    /// does not take it back.
    @discardableResult
    func enter(_ slug: String) -> Bool {
        guard workspaces.contains(where: { $0.slug == slug }) else { return false }
        choices += 1
        setCurrent(slug)
        return true
    }

    /// The new one becomes current unless the user has chosen something newer meanwhile; it is in the list either way.
    public func create(name: String, slug: String) async -> WorkspaceFailure? {
        let (started, mine) = (scope, beginChoice())
        do {
            let created = try await client.workspaceCreate(
                body: .json(.init(name: name.trimmingCharacters(in: .whitespacesAndNewlines), slug: slug))
            ).created.body.json
            guard started == scope else { return nil }
            let workspace = Workspace(id: created.id, name: created.name, slug: created.slug)
            workspaces.append(workspace)
            if mine == choices || currentSlug == nil { enter(workspace.slug) }
            return nil
        } catch {
            return WorkspaceFailure(error)
        }
    }

    public func preview(_ invite: PendingInvite) async -> Result<InvitePreview, WorkspaceFailure> {
        do {
            let answer = try await client.invitePreview(body: .json(.init(token: invite.token))).ok.body.json
            return .success(
                InvitePreview(
                    workspaceName: answer.workspaceName, workspaceSlug: answer.workspaceSlug,
                    role: answer.role))
        } catch {
            return .failure(WorkspaceFailure(error))
        }
    }

    /// Joins (or finds the user already in) the invitation's workspace and makes it current, unless they have chosen something
    /// newer meanwhile.
    public func accept(_ invite: PendingInvite) async -> WorkspaceFailure? {
        let (started, mine) = (scope, beginChoice())
        do {
            let answer = try await client.inviteAccept(body: .json(.init(token: invite.token))).ok.body.json
            sessionClient.sightings.noteEverywhere()
            if pendingInvite == invite { pendingInvite = nil }
            guard started == scope else { return nil }
            // Current even if the reload fails; a later list settles it if the slug is missing.
            if mine == choices { setCurrent(answer.workspaceSlug) }
            await load()
            return nil
        } catch {
            return WorkspaceFailure(error)
        }
    }

    /// Signed out: forget the list and the current workspace. A pending invitation stays, to be
    /// answered after the next sign-in; one to a channel only if nobody has seen it.
    public func reset() {
        if openedChannelInvite?.signIn != nil { openedChannelInvite = nil }
        generation += 1
        scope += 1
        workspaces = []
        loaded = false
        loadFailure = nil
        currentSlug = nil
        defaults.removeObject(forKey: storageKey)
    }

    private func settleCurrent() {
        if let currentSlug, workspaces.contains(where: { $0.slug == currentSlug }) { return }
        if let first = workspaces.first {
            setCurrent(first.slug)
        } else {
            currentSlug = nil
            defaults.removeObject(forKey: storageKey)
        }
    }

    private func setCurrent(_ slug: String) {
        currentSlug = slug
        defaults.set(slug, forKey: storageKey)
    }
}
