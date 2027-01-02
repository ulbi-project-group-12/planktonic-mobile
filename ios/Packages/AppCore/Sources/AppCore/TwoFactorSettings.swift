import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// Two-factor authentication of the account (UL-716), as the web's Security page: its status, the setup,
/// turning it off and new recovery codes. The key and the codes are in `state` only: they go with the
/// setup, with the sign-in and with the process. Codes that nobody has saved yet also outlive a visit to
/// another section.
///
/// One store belongs to one sign-in, exactly like `DeviceSessions`. Every change is sent once, and after a
/// lost answer the status is read to tell what happened.
@MainActor
@Observable
public final class TwoFactorSettings {
    public struct Status: Equatable, Sendable {
        public let enabled: Bool
        /// Nil when only the first is known.
        public let codesLeft: Int?
    }

    public enum Step: Int, Equatable, Sendable {
        case intro = 1
        case connect, verify
    }

    public enum Question: Equatable, Sendable, CaseIterable {
        case turnOff, newCodes
    }

    public enum Work: Equatable, Sendable {
        case start, confirm, turnOff, newCodes
    }

    /// Codes this app never showed; new ones help in both cases.
    public enum MissingCodes: Equatable, Sendable {
        /// Two-factor is on, turned on by a request whose answer was lost, or elsewhere.
        case turnedOn
        /// A lost answer: the old codes may have been replaced.
        case maybeReplaced
    }

    public enum Failure: Equatable, Sendable {
        case wrongCode
        case wrongPassword
        /// An account without a password cannot turn it on.
        case passwordRequired
        case setupExpired
        /// A platform admin cannot turn it off.
        case locked
        /// Asked for a second time right after the person confirmed.
        case notConfirmed
        case rateLimited
        case offline
        /// The request may have worked, and the status could not be read to find out.
        case unconfirmed
        case general
    }

    public struct State: Equatable, Sendable {
        /// Nil until read.
        public internal(set) var status: Status?
        public internal(set) var loading = false
        public internal(set) var loadFailure: Failure?
        /// The open step of the setup; the codes come after it.
        public internal(set) var step: Step?
        public internal(set) var key: SetupKey?
        /// Until the person says that they are saved, or closes them all the same.
        public internal(set) var codes: RecoveryCodes?
        public internal(set) var question: Question?
        /// Out now, up to the end of the read that follows it.
        public internal(set) var work: Work?
        /// Of the open step or question, else of the last one.
        public internal(set) var failure: Failure?
        public internal(set) var missing: MissingCodes?
        /// For the screen to say.
        public internal(set) var turnedOff = false
        /// No code of the setup, or no password and code of a question, before this moment.
        var setupRetryAt: ContinuousClock.Instant?
        var manageRetryAt: ContinuousClock.Instant?

        /// The setup, the codes and the questions share one sheet.
        public var showsSheet: Bool { step != nil || codes != nil || question != nil }

        /// Whether a swipe may close the sheet: never over codes, which are shown once, nor over a key that
        /// is being added to an app, nor while a change is out.
        public var sheetCanBeSwiped: Bool {
            guard codes == nil else { return false }
            return step.map { $0 == .intro } ?? (work == nil)
        }

        /// The key or the codes are on screen: also covered while the screen is recorded.
        public var showsSecret: Bool { codes != nil || step == .connect }
    }

    public private(set) var state = State()
    public let reauthentication: Reauthentication
    /// The account this store belongs to.
    public let accountID: String
    /// Set when the session that owns this store ends: a retired store sends nothing at all.
    @ObservationIgnored public private(set) var retired = false

    private let client: Client
    private let clock: any PauseClock
    private let devices: DeviceSessions?
    /// The screens that show this store now.
    @ObservationIgnored private var visits: Set<UUID> = []
    /// Counts the reads: an answer never replaces a later one's, nor what a change has told since.
    @ObservationIgnored private var loads = 0
    /// The answer to a code of the setup was lost: should two-factor turn out to be on, its codes were never
    /// shown. Until they are shown or that is told; a read that says "off" does not end it, since the lost
    /// request may still arrive.
    @ObservationIgnored private var confirmLost = false
    /// A code of the setup is out, and its answer may still bring the codes.
    @ObservationIgnored private var codesAwaited = false

    private static let alreadyOn = "auth.two_factor_already_enabled"
    private static let notOn = "auth.two_factor_not_enabled"
    private static let off = Status(enabled: false, codesLeft: 0)

    public init(
        client: Client, accountID: String, devices: DeviceSessions? = nil, clock: any PauseClock = SystemPauseClock()
    ) {
        self.client = client
        self.accountID = accountID
        self.devices = devices
        self.clock = clock
        reauthentication = Reauthentication(client: client, clock: clock)
    }

    /// Seconds until the next code of the setup, or the next password and code, may be sent; 0 for now.
    public var setupRetryIn: Int { clock.secondsLeft(until: state.setupRetryAt) }
    public var manageRetryIn: Int { clock.secondsLeft(until: state.manageRetryAt) }

    // MARK: - The screen

    /// A screen is up. More than one can be, in several windows of an iPad: they all show the same.
    func enter(_ visit: UUID) {
        guard !retired else { return }
        visits.insert(visit)
    }

    /// The screen is gone, and with the last one the setup. A request that is out goes on.
    func leave(_ visit: UUID) {
        guard visits.remove(visit) != nil, visits.isEmpty else { return }
        loads += 1
        tidy()
        reauthentication.cancel()
    }

    /// Reads the status: when the screen opens, when the app is in front again, and when asked to. Not
    /// during a change, which tells it by itself.
    public func load() async {
        guard state.work == nil else { return }
        await read()
    }

    /// What the next visit finds: codes not saved yet, what must still be told, and what is out.
    private func tidy() {
        let confirming = state.work == .confirm
        var left = State()
        left.step = confirming ? state.step : nil
        left.key = confirming ? state.key : nil
        left.codes = state.codes
        left.work = state.work
        left.missing = state.missing
        left.setupRetryAt = state.setupRetryAt
        left.manageRetryAt = state.manageRetryAt
        state = left
    }

    // MARK: - The setup

    /// Not over codes that are still shown, like `ask`: they are closed first.
    public func openSetup() {
        guard !retired, state.status?.enabled == false, state.work == nil, state.codes == nil else { return }
        state.step = .intro
        state.failure = nil
        state.turnedOff = false
    }

    /// One step back, and from the first one out. The key stays good, so a way back and forth asks for no
    /// other.
    public func back() {
        guard state.work != .confirm else { return }
        switch state.step {
        case .verify?: state.step = .connect
        case .connect?: state.step = .intro
        case .intro?, nil: return closeSetup()
        }
        state.failure = nil
    }

    /// Closes the setup, and the key goes with it. Not while a code is out, whose answer has the recovery
    /// codes.
    public func closeSetup() {
        guard state.step != nil, state.work != .confirm else { return }
        state.step = nil
        state.key = nil
        state.failure = nil
        if state.work == .start { reauthentication.cancel() }
        // The status under it may be the one from before a code whose answer was lost.
        if confirmLost { Task { await load() } }
    }

    /// From the first step to the key.
    public func start() async {
        if state.step == .intro, state.key != nil, state.work == nil {
            state.step = .connect
            state.failure = nil
            return
        }
        guard begin(.start, after: state.setupRetryAt, if: state.step == .intro) else { return }
        let reply = await result {
            try await self.reauthentication.confirmed(wanted: { self.isAt(.intro) }) {
                try await self.client.authTwoFactorSetupStart().ok.body.json
            }
        }
        guard !retired else { return }
        switch reply {
        case .success(let key?) where state.step == .intro:
            state.key = SetupKey(secret: key.secret, address: key.otpauthUrl)
            state.step = .connect
        case .failure(let error) where state.step == .intro: refuse(error)
        // Closed meanwhile. A wait holds for the next setup too.
        case .failure(let error): state.setupRetryAt = wait(error) ?? state.setupRetryAt
        case .success: break
        }
        finish()
        if case .failure(let error) = reply, error.apiError?.code == Self.alreadyOn { await read() }
    }

    /// The key is in the authenticator.
    public func connected() {
        if state.step == .connect { state.step = .verify }
    }

    /// The first code of the authenticator turns two-factor on.
    public func confirm(code: String) async {
        guard begin(.confirm, after: state.setupRetryAt, if: state.step == .verify) else { return }
        codesAwaited = true
        let reply = await result {
            try await self.reauthentication.confirmed(wanted: { self.isAt(.verify) }) {
                try await self.client.authTwoFactorSetupConfirm(body: .json(.init(code: code))).ok.body.json
            }
        }
        guard !retired else { return }
        codesAwaited = false
        switch reply {
        case .success(let answer?):
            show(answer.recoveryCodes, turnedOn: true)
            finish()
            // The server has signed the others out.
            if devices?.sessions != nil { await devices?.load() }
        case .success(nil):
            settle()
            finish()
        case .failure(let error) where error.mayHaveWorked:
            confirmLost = true
            let read = await read()
            guard !retired else { return }
            if state.step != nil {
                refuse(error, statusRead: read)
                settle()
            }
            finish()
        case .failure(let error):
            refuse(error)
            settle()
            finish()
            if error.apiError?.code == Self.alreadyOn { await read() }
        }
    }

    /// "Is it you" may be asked for [step] only while the person is there.
    private func isAt(_ step: Step) -> Bool { !visits.isEmpty && state.step == step }

    /// What a read has said while the codes were awaited counts now that they did not come.
    private func settle() {
        if let status = state.status, status.enabled { know(status) }
    }

    /// The person has saved the codes, or closes them without.
    public func closeCodes() {
        state.codes = nil
    }

    // MARK: - Turning it off, and new codes

    public func ask(_ question: Question) {
        guard !retired, state.status?.enabled == true, state.work == nil, state.codes == nil else { return }
        state.question = question
        state.failure = nil
        state.turnedOff = false
    }

    public func dismissQuestion() {
        guard state.question != nil, state.work == nil else { return }
        // As in `closeSetup`.
        if state.failure == .unconfirmed { Task { await load() } }
        state.question = nil
        state.failure = nil
    }

    /// The answer yes to the open question. [code] is the authenticator's or a recovery code. It is sent
    /// once: after a lost answer only the person asks again.
    public func answer(_ question: Question, password: String, code: String) async {
        let work: Work = question == .turnOff ? .turnOff : .newCodes
        guard begin(work, after: state.manageRetryAt, if: state.question == question) else { return }
        switch question {
        case .turnOff:
            let reply = await result {
                _ = try await self.client.authTwoFactorDisable(body: .json(.init(code: code, password: password))).ok
            }
            await turnOff(reply)
        case .newCodes:
            let reply = await result {
                try await self.client.authTwoFactorRecoveryCodes(body: .json(.init(code: code, password: password)))
                    .ok.body.json.recoveryCodes
            }
            await showNewCodes(reply)
        }
    }

    private func turnOff(_ reply: Result<Void, any Error>) async {
        guard !retired else { return }
        let asked = state.question != nil
        switch reply {
        case .success: told(Self.off, turnedOff: asked)
        // Off already is what was asked for.
        case .failure(let error) where error.apiError?.code == Self.notOn: told(Self.off, turnedOff: asked)
        case .failure(let error) where error.mayHaveWorked:
            let read = await read()
            guard !retired else { return }
            if read, state.status?.enabled == false {
                state.turnedOff = asked
            } else if state.question != nil {
                refuse(error, statusRead: read)
            }
        case .failure(let error): refuse(error)
        }
        finish()
    }

    private func showNewCodes(_ reply: Result<[String], any Error>) async {
        guard !retired else { return }
        switch reply {
        case .success(let codes): show(codes, turnedOn: false)
        case .failure(let error) where error.apiError?.code == Self.notOn: told(Self.off)
        case .failure(let error) where error.mayHaveWorked:
            // No read can tell the old codes from new ones.
            state.question = nil
            state.missing = .maybeReplaced
            await read()
            guard !retired else { return }
        case .failure(let error): refuse(error)
        }
        finish()
    }

    // MARK: - The sign-in

    /// Ends the store with its sign-in: nothing of the account is left here, requests not sent yet are never
    /// sent, and answers already on their way change nothing.
    public func retire() {
        retired = true
        loads += 1
        confirmLost = false
        codesAwaited = false
        visits = []
        state = State()
        reauthentication.retire()
    }

    // MARK: - Inside

    private func result<Value>(_ request: @MainActor () async throws -> Value) async -> Result<Value, any Error> {
        do { return .success(try await request()) } catch { return .failure(error) }
    }

    /// Takes the turn for [work], one at a time and not before the wait of the last 429 is over.
    private func begin(_ work: Work, after wait: ContinuousClock.Instant?, if open: Bool) -> Bool {
        guard !retired, open, state.work == nil, clock.secondsLeft(until: wait) == 0 else { return false }
        state.work = work
        state.failure = nil
        return true
    }

    private func finish() {
        state.work = nil
        if visits.isEmpty { tidy() }
    }

    private func show(_ codes: [String], turnedOn: Bool) {
        confirmLost = false
        state.codes = RecoveryCodes(codes, turnedOn: turnedOn)
        state.step = nil
        state.key = nil
        state.question = nil
        state.missing = nil
        told(Status(enabled: true, codesLeft: codes.count))
    }

    /// The answer to a change says it. A read asked before may still tell of the time before.
    private func told(_ status: Status, turnedOff: Bool = false) {
        loads += 1
        state.loading = false
        state.loadFailure = nil
        know(status, answered: true)
        state.turnedOff = turnedOff
    }

    /// What the server says of the status. On, with an open setup or after a lost answer to one: the setup is
    /// over, and its codes were never shown here. Not while the answer that has them may still come:
    /// [answered] is false for a read.
    private func know(_ status: Status, answered: Bool = false) {
        state.status = status
        guard status.enabled else {
            // The setup may go on; a question about what is off may not.
            state.question = nil
            state.missing = nil
            if state.step == nil || state.failure == .unconfirmed { state.failure = nil }
            return
        }
        let awaited = codesAwaited && !answered
        guard state.codes == nil, !awaited, confirmLost || state.step != nil else {
            if state.failure == .unconfirmed { state.failure = nil }
            return
        }
        confirmLost = false
        state.step = nil
        state.key = nil
        state.failure = nil
        state.missing = state.missing ?? .turnedOn
    }

    /// When a 429 lets the next request through; nil for any other failure.
    private func wait(_ error: any Error) -> ContinuousClock.Instant? {
        error.apiError?.status == 429 ? clock.now + error.limitedWait : nil
    }

    /// [statusRead]: the status was read after a lost answer, and the request had not worked; nil when that
    /// was not asked. By code: several 403s and 409s meet here, which `AuthFailure` takes for others.
    private func refuse(_ error: any Error, statusRead: Bool? = nil) {
        if let until = wait(error) {
            if state.step != nil { state.setupRetryAt = until } else { state.manageRetryAt = until }
        }
        if statusRead == false { return state.failure = .unconfirmed }
        guard let api = error.apiError else { return state.failure = error.isOffline ? .offline : .general }
        switch (api.status, api.code) {
        case (429, _): state.failure = .rateLimited
        case (_, "auth.two_factor_invalid"?): state.failure = .wrongCode
        case (_, "auth.invalid_credentials"?): state.failure = .wrongPassword
        case (_, "auth.two_factor_password_required"?): state.failure = .passwordRequired
        case (_, "auth.two_factor_setup_expired"?), (_, "auth.two_factor_setup_not_started"?):
            state.failure = .setupExpired
            state.step = .intro
            state.key = nil
        case (_, "platform.two_factor_locked"?):
            state.failure = .locked
            state.question = nil
        case (_, Self.alreadyOn?): told(Status(enabled: true, codesLeft: nil))
        default: state.failure = error.needsReauthentication ? .notConfirmed : .general
        }
    }

    /// True when this read's answer is what the state shows now. Nothing is read for a screen that was left:
    /// the next visit does.
    @discardableResult
    private func read() async -> Bool {
        guard !retired, !visits.isEmpty else { return false }
        loads += 1
        let load = loads
        state.loading = true
        let reply = await result { try await self.client.authTwoFactorStatus().ok.body.json }
        guard !retired, load == loads else { return false }
        state.loading = false
        switch reply {
        case .success(let answer):
            state.loadFailure = nil
            know(Status(enabled: answer.enabled, codesLeft: Int(answer.recoveryCodesRemaining)))
            return true
        case .failure(let error):
            // The screen went, or the app left the front: the next read tells.
            if error.isCancelled { return false }
            switch error.apiError?.status {
            case 429?: state.loadFailure = .rateLimited
            case nil where error.isOffline: state.loadFailure = .offline
            default: state.loadFailure = .general
            }
            if [403, 404].contains(error.apiError?.status) {
                state.status = nil
                state.question = nil
            }
            return false
        }
    }
}

/// The new authenticator's key and the `otpauth://` address with it. Never printed, not even by a dump of
/// the state.
public final class SetupKey: Equatable, Sendable, CustomReflectable {
    public let secret: String
    let address: String

    init(secret: String, address: String) {
        self.secret = secret
        self.address = address
    }

    /// In groups of four, as an authenticator shows it.
    public var grouped: String {
        var groups: [Substring] = []
        var rest = secret[...]
        while !rest.isEmpty {
            groups.append(rest.prefix(4))
            rest = rest.dropFirst(4)
        }
        return groups.joined(separator: " ")
    }

    /// For the authenticator on this device. Only an address of that kind is ever opened.
    public var authenticatorURL: URL? {
        URL(string: address).flatMap { $0.scheme?.lowercased() == "otpauth" ? $0 : nil }
    }

    /// For one on another device.
    public func qrCode() -> QRCode? { QRCode(address) }

    public var customMirror: Mirror { Mirror(self, children: []) }
    public static func == (one: SetupKey, other: SetupKey) -> Bool { one === other }
}

/// Shown once: the server keeps only their hashes. Never printed either.
public final class RecoveryCodes: Equatable, Sendable, CustomReflectable {
    public let codes: [String]
    /// With them two-factor was turned on, and the other devices were signed out.
    public let turnedOn: Bool

    init(_ codes: [String], turnedOn: Bool) {
        self.codes = codes
        self.turnedOn = turnedOn
    }

    /// To copy or share, one a line.
    public var text: String { codes.joined(separator: "\n") }

    /// [code] character by character, for VoiceOver.
    public static func spelled(_ code: String) -> String {
        code.filter { $0 != "-" }.map(String.init).joined(separator: " ")
    }

    public var customMirror: Mirror { Mirror(self, children: []) }
    public static func == (one: RecoveryCodes, other: RecoveryCodes) -> Bool { one === other }
}

/// A screen's stay at the settings. It also ends with the screen's memory: a window that is closed may never
/// say that its screen is gone.
@MainActor
public final class TwoFactorVisit {
    private let id = UUID()
    private var settings: TwoFactorSettings?

    public init() {}

    public func begin(_ settings: TwoFactorSettings) {
        if self.settings !== settings { end() }
        self.settings = settings
        settings.enter(id)
    }

    public func end() {
        settings?.leave(id)
        settings = nil
    }

    deinit {
        guard let settings else { return }
        Task { @MainActor [id] in settings.leave(id) }
    }
}

extension Error {
    /// The request was given up by its caller.
    fileprivate var isCancelled: Bool {
        let underlying = (self as? ClientError)?.underlyingError ?? self
        return underlying is CancellationError || (underlying as? URLError)?.code == .cancelled
    }
}
