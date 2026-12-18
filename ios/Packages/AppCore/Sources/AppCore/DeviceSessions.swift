import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// One signed-in device of the account, as the Devices screen shows it (packages/contracts/src/auth/sessions.ts).
public struct DeviceSession: Equatable, Identifiable, Sendable {
    public let id: String
    public let browser: String?
    public let os: String?
    public let signedInAt: Date
    public let lastActiveAt: Date
    public let isCurrent: Bool

    public init(id: String, browser: String?, os: String?, signedInAt: Date, lastActiveAt: Date, isCurrent: Bool) {
        self.id = id
        self.browser = browser
        self.os = os
        self.signedInAt = signedInAt
        self.lastActiveAt = lastActiveAt
        self.isCurrent = isCurrent
    }

    /// "Chrome 130 · Windows 11"; the server sends nil for what it could not read from User-Agent.
    public func label(unknownDevice: String) -> String {
        let parts = [browser, os].compactMap { $0 }.filter { !$0.isEmpty }
        return parts.isEmpty ? unknownDevice : parts.joined(separator: " · ")
    }
}

/// The account's active sessions (UL-714), most recently active first as the server sends them.
/// Ending one session or all others always reloads the list afterwards: an answer lost on the way
/// may still have ended the session, and only the server knows what is active now.
@MainActor
@Observable
public final class DeviceSessions {
    /// Loaded sessions in the server's order; nil until the first successful load.
    public private(set) var sessions: [DeviceSession]?
    public private(set) var loading = false
    public private(set) var loadFailure: WorkspaceFailure?
    /// The last end request failed. The reloaded list stays whatever it is; this is only about the write.
    public private(set) var endFailure: WorkspaceFailure?
    /// The session whose end request (or the reload after it) is running; rows use it for progress.
    public private(set) var endingSessionID: String?
    /// The bulk end request (or the reload after it) is running.
    public private(set) var endingOtherSessions = false

    /// The account this store belongs to. A new sign-in gets a new store, so one account's sessions
    /// can never be shown or ended as another's.
    public let accountID: String
    private let client: Client
    /// An answer read before a newer load started never replaces what the newer one fetched.
    private var loadGeneration = 0
    /// Set when the session that owns this store ends. The client is shared and signs each request
    /// with the tokens current when it goes out, so a retired store must send nothing at all.
    @ObservationIgnored public private(set) var retired = false

    public init(client: Client, accountID: String) {
        self.client = client
        self.accountID = accountID
    }

    /// Every end action is locked until its reload finishes, so a second tap can neither send the
    /// same DELETE again nor race the first one.
    public var endInFlight: Bool {
        endingSessionID != nil || endingOtherSessions
    }

    /// Loads or reloads the list. A failed reload keeps the list already shown.
    public func load() async {
        guard !retired else { return }
        loadGeneration += 1
        let started = loadGeneration
        loading = true
        defer {
            if started == loadGeneration, !retired { loading = false }
        }
        do {
            let answer = try await client.authListSessions().ok.body.json
            guard started == loadGeneration, !retired else { return }
            sessions = answer.map {
                DeviceSession(
                    id: $0.id, browser: $0.browser, os: $0.os, signedInAt: $0.signedInAt,
                    lastActiveAt: $0.lastActiveAt, isCurrent: $0.isCurrent)
            }
            loadFailure = nil
        } catch {
            guard started == loadGeneration, !retired, !Self.isCancellation(error) else { return }
            loadFailure = WorkspaceFailure(error)
        }
    }

    /// Ends one other session. The current one ends through sign-out only; a 404 means it is
    /// already gone, which is what the user asked for. True means no failure has to be shown.
    @discardableResult
    public func end(_ session: DeviceSession) async -> Bool {
        guard !retired, !endInFlight, !session.isCurrent else { return false }
        endingSessionID = session.id
        endFailure = nil
        let failure = await endOne(session.id)
        return await finishEnd(failure)
    }

    /// Ends every session except the current one.
    @discardableResult
    public func endOtherSessions() async -> Bool {
        guard !retired, !endInFlight else { return false }
        endingOtherSessions = true
        endFailure = nil
        let failure: WorkspaceFailure?
        do {
            _ = try await client.authRevokeOtherSessions().ok
            failure = nil
        } catch {
            failure = Self.isCancellation(error) ? nil : WorkspaceFailure(error)
        }
        return await finishEnd(failure)
    }

    /// The user left the screen: the next visit does not open with an old failure.
    public func dismissEndFailure() {
        endFailure = nil
    }

    /// Ends the store with its sign-in: requests not sent yet are never sent, and answers already
    /// on their way change nothing.
    public func retire() {
        retired = true
        loadGeneration += 1
        loading = false
        endingSessionID = nil
        endingOtherSessions = false
    }

    private func endOne(_ sessionID: String) async -> WorkspaceFailure? {
        do {
            _ = try await client.authRevokeSession(path: .init(sessionId: sessionID)).ok
            return nil
        } catch {
            if error.apiError?.status == 404, error.apiError?.code == "auth.session_not_found" { return nil }
            return Self.isCancellation(error) ? nil : WorkspaceFailure(error)
        }
    }

    /// The reload belongs to the action: the buttons stay locked while it runs, on success and on
    /// failure alike. Retirement wins over every answer and skips even that reload.
    private func finishEnd(_ failure: WorkspaceFailure?) async -> Bool {
        if !retired { await load() }
        guard !retired else { return failure == nil }
        endingSessionID = nil
        endingOtherSessions = false
        endFailure = failure
        return failure == nil
    }

    private nonisolated static func isCancellation(_ error: any Error) -> Bool {
        if error is CancellationError { return true }
        if let error = error as? ClientError { return isCancellation(error.underlyingError) }
        return (error as? URLError)?.code == .cancelled
    }
}
