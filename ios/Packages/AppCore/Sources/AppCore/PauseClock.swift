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
