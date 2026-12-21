import Foundation

@testable import AppCore

/// Time that moves only when the test says so. Without `advance` no pause ever ends.
final class ManualClock: PauseClock, @unchecked Sendable {
    private struct Waiter {
        let deadline: ContinuousClock.Instant
        let continuation: CheckedContinuation<Void, Never>
    }

    private let lock = NSLock()
    private var time = ContinuousClock.now
    private var waiters: [UUID: Waiter] = [:]

    var now: ContinuousClock.Instant { lock.withLock { time } }
    /// Pauses running right now.
    var waiting: Int { lock.withLock { waiters.count } }

    func advance(by duration: Duration) {
        let due = lock.withLock {
            time += duration
            let due = waiters.filter { $0.value.deadline <= time }
            for id in due.keys { waiters[id] = nil }
            return due.values.map(\.continuation)
        }
        for continuation in due { continuation.resume() }
    }

    func pause(until deadline: ContinuousClock.Instant) async {
        let id = UUID()
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let over = lock.withLock {
                    if deadline <= time || Task.isCancelled { return true }
                    waiters[id] = Waiter(deadline: deadline, continuation: continuation)
                    return false
                }
                if over { continuation.resume() }
            }
        } onCancel: {
            lock.withLock { waiters.removeValue(forKey: id) }?.continuation.resume()
        }
    }
}

extension RealtimeStore {
    /// What the socket does on a CONNECT: first its status, then the catch-up.
    func connect() async {
        apply(.connected)
        await connected()
    }
}
