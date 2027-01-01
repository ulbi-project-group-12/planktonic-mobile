import APIClient
import Foundation
import Observation

/// How many notifications of all workspaces are unread (UL-1004). It is only ever the server's own number, asked for again after
/// everything that may have changed it: nothing is added or subtracted here, so no order of events and answers can leave it
/// wrong. One request at a time: what came during it brings one more after it.
///
/// A failure keeps the last number and is repeated by itself, as nobody would see that the number is wrong. Without a
/// connection only what the reader does asks; the next connect asks anyway.
@MainActor
@Observable
final class NotificationCount {
    /// `COUNT_RELOAD_DELAY_MS` of the web: what comes within it is one request.
    static let gather: Duration = .milliseconds(300)
    static let firstPause: Duration = .seconds(10)
    static let longestPause: Duration = .seconds(300)
    static let limit: Duration = .seconds(30)

    /// Nil before the server has said it.
    private(set) var value: Int?
    @ObservationIgnored private var request: Task<Int, any Error>?
    /// The next one: after what else comes, or after a failure.
    @ObservationIgnored private var wait: (run: Task<Void, Never>, isRepeat: Bool)?
    @ObservationIgnored private var isWanted = false
    /// The reader did something: it waits neither for a connection nor for a repeat.
    @ObservationIgnored private var isAsked = false
    @ObservationIgnored private var nextPause = firstPause
    @ObservationIgnored private var isConnected = true
    @ObservationIgnored private var isLive = true

    private let client: Client
    private let clock: any PauseClock
    /// The server has asked for a pause (429), to whichever request of the notification centre.
    @ObservationIgnored var isHeld: @MainActor () -> Bool = { false }
    @ObservationIgnored var onLimit: @MainActor (Duration) -> Void = { _ in }
    @ObservationIgnored var onAnswer: @MainActor () -> Void = {}

    init(client: Client, clock: any PauseClock) { (self.client, self.clock) = (client, clock) }

    /// Something may have changed it.
    func want(isAsked: Bool = false) {
        guard isLive else { return }
        isWanted = true
        if isAsked {
            self.isAsked = true
            // A repeat may be minutes away.
            if wait?.isRepeat == true { endWait() }
        }
        plan(after: Self.gather)
    }

    /// At once. A request of before the connect may hang on the connection that is gone, and its answer says nothing.
    func connected() {
        guard isLive else { return }
        isConnected = true
        request?.cancel()
        request = nil
        endWait()
        (isWanted, nextPause) = (true, Self.firstPause)
        ask()
    }

    func disconnected() { isConnected = false }

    /// The server answers again: a repeat does not wait for its time.
    func recovered() { if wait?.isRepeat == true { connected() } }

    /// The pause of the server is over.
    func released() {
        // By now the press is long over.
        if !isConnected { isAsked = false }
        ask()
    }

    func retire() {
        isLive = false
        request?.cancel()
        request = nil
        endWait()
        (value, isWanted, isAsked) = (nil, false, false)
    }

    private func endWait() {
        wait?.run.cancel()
        wait = nil
    }

    private func plan(after pause: Duration, isRepeat: Bool = false) {
        guard request == nil, wait == nil else { return }
        let end = clock.now + pause
        let run = Task { [weak self, clock] in
            await clock.pause(until: end)
            guard !Task.isCancelled, let self else { return }
            wait = nil
            ask()
        }
        wait = (run, isRepeat)
    }

    private func ask() {
        guard isLive, isWanted, request == nil, !isHeld(), isConnected || isAsked else { return }
        endWait()
        (isWanted, isAsked) = (false, false)
        let mine = Task { [client] in try await client.notificationGetUnreadCount().ok.body.json.unreadCount }
        request = mine
        Task { [weak self, clock] in
            do {
                let count = try await clock.result(of: mine, within: Self.limit)
                self?.land(count, of: mine)
            } catch {
                self?.fail(error, of: mine)
            }
        }
    }

    private func land(_ count: Int, of mine: Task<Int, any Error>) {
        guard request == mine else { return }
        request = nil
        (value, nextPause) = (max(count, 0), Self.firstPause)
        onAnswer()
        // What came since may not be in it.
        if isWanted { plan(after: Self.gather) }
    }

    private func fail(_ error: any Error, of mine: Task<Int, any Error>) {
        guard request == mine else { return }
        // Without an answer in time it would stay out beside the next one.
        mine.cancel()
        request = nil
        isWanted = true
        if let api = error.apiError, api.status == 429 { return onLimit(api.limitedFor) }
        if isAsked { return ask() }
        plan(after: nextPause, isRepeat: true)
        nextPause = min(nextPause * 2, Self.longestPause)
    }
}
