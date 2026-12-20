@testable import AppCore

/// The steps of a send one at a time, so a test can put something between them.
extension MessageFeed {
    func enqueue(_ text: String) -> String? {
        if case .queued(let id) = put(text) { id } else { nil }
    }

    /// Sends what waits in this channel, with the load that a stored message asks for.
    func deliver(_ clientMsgId: String) async {
        await unsent.startSending(in: channelID).value
        await followUp?.value
    }
}
