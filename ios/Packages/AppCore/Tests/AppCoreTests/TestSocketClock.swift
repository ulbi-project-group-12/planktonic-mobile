import Foundation

@testable import AppCore

/// The socket's time as a test wants it. No closure has a default value: that is what `SocketClock` replaced.
final class TestSocketClock: SocketClock {
    private let waiting: @Sendable (Double) async throws -> Void
    private let listening: @Sendable (Double) async throws -> Void
    private let random: @Sendable () -> Double

    init(
        wait: @escaping @Sendable (Double) async throws -> Void,
        silence: @escaping @Sendable (Double) async throws -> Void,
        jitter: @escaping @Sendable () -> Double
    ) {
        (waiting, listening, random) = (wait, silence, jitter)
    }

    func wait(_ seconds: Double) async throws { try await waiting(seconds) }
    func silence(_ seconds: Double) async throws { try await listening(seconds) }
    func jitter() -> Double { random() }

    /// A connection is never found dead: a fake server sends no pings, and a slow test can outlast the 45 seconds.
    static var neverSilent: TestSocketClock {
        TestSocketClock(
            wait: { try await Task.sleep(for: .seconds($0)) }, silence: { _ in try await Task.sleep(for: .seconds(3600)) },
            jitter: { 0.5 })
    }
}

/// The socket's time moved by hand.
struct HandMovedSocketClock: SocketClock {
    let time: ManualClock

    func wait(_ seconds: Double) async throws {
        await time.pause(until: time.now + .seconds(seconds))
        try Task.checkCancellation()
    }
    func silence(_ seconds: Double) async throws { try await wait(seconds) }
    func jitter() -> Double { 0.5 }
}

/// Counts calls from a `@Sendable` server closure.
final class CallCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    var value: Int { lock.withLock { count } }
    func next() -> Int {
        lock.withLock {
            defer { count += 1 }
            return count
        }
    }
}

/// An account that counts what it was asked.
@MainActor
class TestAccount: RealtimeAccount {
    let retries = CallCounter()
    let checks = CallCounter()
    private let unansweredChecks: Int

    /// The first [unansweredChecks] viewer checks get no answer.
    init(unansweredChecks: Int = 0) { self.unansweredChecks = unansweredChecks }

    func loadUser() async {}
    func retryAttachments() async { _ = retries.next() }
    func checkViewer() async -> Bool { checks.next() >= unansweredChecks }
}

/// An account of which only the profile matters.
@MainActor
final class ProfileReload: TestAccount {
    private let session: SessionStore

    init(session: SessionStore) { self.session = session }

    override func loadUser() async { await session.refreshProfile() }
}
