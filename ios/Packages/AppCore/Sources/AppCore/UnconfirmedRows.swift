import Foundation

/// Whether the rows of a list may show after a connect (UL-1121, the web's `unconfirmed-data.ts`, Android's
/// `UnconfirmedRows`).
///
/// The events of a stretch without a connection are missed, and one of them may have said that the reader lost what the rows
/// name. So from a connect on only a whole read that was asked for after it confirms them. Rows on screen stay for `limit`
/// at most, counted from the first connect since the last good read, so a healthy read changes nothing unseen. They go at
/// once when that read fails, or when the list knows that nobody looks (`isShown`: only the pins do; the others keep them
/// as long as if they were on screen). Without a connection they stay until a read fails.
///
/// Each list owns one and asks it in its own isolation. What goes is gone for the list: no live event has anything to bring
/// back, and the next good read does.
@MainActor
struct UnconfirmedRows {
    /// `CONFIRM_LIMIT_MS` of the web.
    static let limit: Duration = .seconds(2)

    /// When the last connect was heard, in the order of `SavedOrder`.
    private(set) var connectedAt = 0
    private var timer: Task<Void, Never>?

    /// The rows are from before a connect, and still show.
    var isInDoubt: Bool { timer != nil }

    /// The socket is connected. [whenOver] has to take the rows out; it is not called once they are settled.
    /// True: nobody looks at them, so they go now.
    mutating func connected(
        hasRows: Bool, isShown: Bool = true, on clock: any PauseClock, whenOver: @escaping @MainActor () -> Void
    ) -> Bool {
        connectedAt = SavedOrder.next()
        guard hasRows, isShown else { return hasRows }
        // Another connect gives them no more time.
        guard timer == nil else { return false }
        let end = clock.now + Self.limit
        timer = Task {
            await clock.pause(until: end)
            if !Task.isCancelled { whenOver() }
        }
        return false
    }

    /// Whether an answer to what was asked for then tells what the reader may see now.
    func isConfirmed(by askedAt: Int) -> Bool { askedAt > connectedAt }

    /// A read asked for since the connect has failed. True: the rows go.
    func failed(isConnected: Bool) -> Bool { isInDoubt || !isConnected }

    /// A whole read has succeeded, or the rows are gone.
    mutating func settle() {
        timer?.cancel()
        timer = nil
    }
}

/// A screen that reads a list for itself: the directory tells it of every connect.
@MainActor
protocol ReadsOnConnect: AnyObject {
    func connected()
}
