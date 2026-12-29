import Foundation

/// The clock behind the reading pauses (UL-769). A protocol rather than a stored async closure, so
/// a test moves the time by hand.
public protocol PauseClock: Sendable {
    var now: ContinuousClock.Instant { get }
    /// Returns at [deadline], or earlier when the task is cancelled: the caller checks for that.
    func pause(until deadline: ContinuousClock.Instant) async
}

public struct SystemPauseClock: PauseClock {
    public init() {}
    public var now: ContinuousClock.Instant { ContinuousClock.now }
    public func pause(until deadline: ContinuousClock.Instant) async {
        try? await ContinuousClock().sleep(until: deadline)
    }
}

extension PauseClock {
    /// What [work] says within [limit], else a timeout. The work itself goes on.
    @MainActor
    func result<Value: Sendable, Failure>(
        of work: Task<Value, Failure>, within limit: Duration
    ) async throws -> Value {
        let end = now + limit
        let timer = Task { await pause(until: end) }
        defer { timer.cancel() }
        // The first of the two; the other one's word is dropped.
        let (answers, answer) = AsyncStream<Result<Value, any Error>>.makeStream()
        Task { answer.yield((await work.result).mapError { $0 }) }
        Task {
            await timer.value
            answer.yield(.failure(URLError(.timedOut)))
        }
        for await first in answers { return try first.get() }
        throw URLError(.timedOut)
    }
}
