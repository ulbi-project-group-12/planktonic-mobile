import Foundation
import Observation

/// Why a request that carries a `clientRequestId` made nothing the reader was told of.
enum CreateFailure: Equatable {
    /// Something was made earlier under this key, and not of this content. Its id, nil when the reader
    /// cannot read it now.
    case keyUsed(String?)
    /// This request made nothing. It says nothing about the earlier ones.
    case refused
    /// No clear answer: it may have been made.
    case lost

    /// [code] is the api's code for a used key; the 409 names what was made in [field].
    ///
    /// The refusals are the web's (`create-attempts.ts`): 4xx but for 408, which is a proxy giving up, and
    /// what never left the device. A 426 comes without its status and counts as lost: that only keeps the key.
    init(_ error: any Error, keyUsed code: String, naming field: String) {
        guard let api = error.apiError else {
            self = error.neverLeft ? .refused : .lost
            return
        }
        if api.status == 409, api.code == code {
            let body = api.conflictBody.flatMap { try? JSONSerialization.jsonObject(with: $0) } as? [String: Any]
            self = .keyUsed(body?[field] as? String)
        } else {
            self = (400..<500).contains(api.status) && api.status != 408 ? .refused : .lost
        }
    }
}

/// One thing being created until it is known what became of it, so that a repeat after a lost answer makes
/// no second one (UL-1060; `create-attempts.ts` on the web). For an api that takes a `clientRequestId`.
///
/// One key serves until the fate of everything sent under it is known, also when the content has changed
/// since: the server then makes the new content, or says what is there already. A new key before that could
/// make a second thing. Nothing is sent from here, and never twice for one press.
///
/// Its owner keeps one for each sign-in and place (a workspace, a project), longer than any form, and
/// `clear`s it when the sign-in ends. In memory only: a restart of the app forgets it.
@MainActor
@Observable
final class CreateAttempt<Content: Equatable & Sendable> {
    /// A request on its way.
    struct Sending {
        let key: String
        let content: Content
        fileprivate let number: Int
    }

    /// Something that exists already. The key is free again: another press makes a separate thing.
    struct Earlier {
        /// Nil when the reader cannot read it now.
        fileprivate(set) var id: String?
        /// What it was made of, as far as that is known.
        let content: Content?
        /// Made just now from another form, rather than found under a used key.
        let isFromOtherForm: Bool
        /// The form it was made from, when that one stays: its content had changed since the press.
        fileprivate let keeper: Int?
        /// The forms opened by then: they were on screen when it came up.
        fileprivate let openings: Int
        fileprivate let at: ContinuousClock.Instant
        fileprivate var isTold: Bool
    }

    /// The content that is on its way.
    private(set) var underWay: Content?
    var isSending: Bool { underWay != nil }
    /// Everything sent under the key without a clear answer: any one of it may have been made.
    private(set) var unanswered: [Content] = []
    private var earlier: Earlier?
    @ObservationIgnored private var key: String?
    /// The key of an answer that nobody was there to be told of.
    @ObservationIgnored private var untold: String?
    @ObservationIgnored private var openings = 0
    @ObservationIgnored private var sends = 0

    /// How long the button of a form means nothing after `Earlier` came up in it: the second press of a
    /// double tap must not make a separate thing. `MOVED_PRESS_GUARD_MS` on the web.
    static var pressGuard: Duration { .milliseconds(500) }

    /// A form came on screen. The number stands for this stay of it.
    func open() -> Int {
        openings += 1
        return openings
    }

    /// The form [opening] went away: what it said about an earlier thing is not said again.
    func close(_ opening: Int) {
        if let earlier, isSeen(earlier, in: opening) { self.earlier?.isTold = true }
    }

    /// What exists already, for the form [opening] that now holds [content].
    func earlier(in opening: Int, holding content: Content) -> Earlier? {
        guard let earlier, isSeen(earlier, in: opening) else { return nil }
        // Another form's success matters only to one that would make the same.
        return earlier.isFromOtherForm && earlier.keeper != opening && earlier.content != content ? nil : earlier
    }

    private func isSeen(_ earlier: Earlier, in opening: Int) -> Bool {
        !earlier.isTold || opening <= earlier.openings
    }

    /// Whether the reader has yet to learn what became of the content sent under [key].
    func isOpen(_ key: String) -> Bool {
        key == untold || key == self.key && (isSending || !unanswered.isEmpty)
    }

    /// The content sent under [key] is in a form again.
    func isShownAgain(_ key: String) { if untold == key { untold = nil } }

    /// The reader was told of it, but it cannot be read any more.
    func earlierIsGone() { earlier?.id = nil }

    /// A press in the form [opening]. Nil when nothing may be sent for it: a request is on its way, or the
    /// button has only just changed its meaning.
    func begin(_ content: Content, in opening: Int, now: ContinuousClock.Instant) -> Sending? {
        guard !isSending else { return nil }
        if let earlier = earlier(in: opening, holding: content), opening <= earlier.openings,
            now - earlier.at < Self.pressGuard
        {
            return nil
        }
        let key = (unanswered.isEmpty ? nil : key) ?? ClientMessageID.make()
        self.key = key
        untold = nil
        earlier = nil
        underWay = content
        sends += 1
        return Sending(key: key, content: content, number: sends)
    }

    /// [id] was made. Without a form to tell the reader ([isShown]) it counts as unanswered: the next press
    /// then finds it rather than make another. [keeper]: the form that sent it and stays with other content.
    func made(
        _ id: String, by sending: Sending, isShown: Bool, keeper: Int? = nil, now: ContinuousClock.Instant
    ) {
        guard isShown else { return failed(.lost, sending, isShown: false, now: now) }
        guard finish(sending) else { return }
        unanswered = []
        earlier = Earlier(
            id: id, content: sending.content, isFromOtherForm: true, keeper: keeper, openings: openings, at: now,
            isTold: true)
    }

    func failed(_ failure: CreateFailure, _ sending: Sending, isShown: Bool, now: ContinuousClock.Instant) {
        guard finish(sending) else { return }
        if !isShown { untold = sending.key }
        switch failure {
        // The earlier ones may still have been made.
        case .refused: break
        case .lost:
            if !unanswered.contains(sending.content) { unanswered.append(sending.content) }
        case .keyUsed(let id):
            let others = unanswered.filter { $0 != sending.content }
            unanswered = []
            earlier = Earlier(
                id: id, content: others.count == 1 ? others[0] : nil, isFromOtherForm: false, keeper: nil,
                openings: openings, at: now, isTold: isShown)
        }
    }

    /// False for an answer from before `clear`.
    private func finish(_ sending: Sending) -> Bool {
        guard isSending, sending.number == sends else { return false }
        underWay = nil
        return true
    }

    /// The sign-in is over: nothing of it is kept, and an answer still on its way changes nothing.
    func clear() {
        sends += 1
        underWay = nil
        unanswered = []
        earlier = nil
        key = nil
        untold = nil
    }
}
