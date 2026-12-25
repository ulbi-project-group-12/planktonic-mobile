import Foundation

/// The notes of one sign-in as the device keeps them (UL-945).
public struct StoredLeaveNotes: Codable, Equatable, Sendable {
    /// `StoredSession.key`: the notes of another sign-in mean nothing.
    let signIn: String
    let accountId: String
    /// By lowercased channel id: the messages that were unsent there when it was noted.
    let channels: [String: Set<String>]
}

/// Channels the reader may be out of while their messages are still on the device: a leave was asked for, or
/// a removal is being applied. Written before the request or the deletion, so neither a lost answer nor the
/// end of the app forgets it. A note proves nothing: it says what to ask the server about (`LostChannels`),
/// and at a start which messages must not go out by themselves.
///
/// It goes once the channel's messages are deleted, or with a read that has the channel and was asked for
/// after the note. If the device cannot write it, it holds while the app runs, and is written again with the
/// next question.
@MainActor
final class LeaveNotes {
    private struct Note {
        /// Of `SavedOrder`: a read asked for before says nothing about the note.
        let number: Int
        let messages: Set<String>
    }

    private var notes: [String: Note] = [:]
    /// The leaves that are out, by channel: one for each window. The server may not have come to them yet.
    private var leaves: [String: Int] = [:]
    /// What the device has; nil: not known, a write failed.
    private var stored: [String: Set<String>]? = [:]
    private var retired = false
    private let storage: (any OutboxStorage)?
    private let signIn: String
    private let accountID: String

    init(storage: (any OutboxStorage)?, signIn: String, accountID: String) {
        (self.storage, self.signIn, self.accountID) = (storage, signIn, accountID)
        guard let found = storage?.loadLeaveNotes() else { return }
        if found.signIn == signIn, found.accountId.caseInsensitiveCompare(accountID) == .orderedSame {
            notes = found.channels.mapValues { Note(number: SavedOrder.next(), messages: $0) }
            stored = found.channels
        } else {
            stored = nil
            write()
        }
    }

    var channels: Set<String> { Set(notes.keys) }

    /// Differs for each note of the channel; nil without one.
    func number(of id: String) -> Int? { notes[id]?.number }

    func messages(of id: String) -> Set<String> { notes[id]?.messages ?? [] }

    func isLeaving(_ id: String) -> Bool { leaves[id] != nil }

    /// [unsent]: the messages, by channel. Those of an earlier note stay in it: the device may still have them.
    func note(_ unsent: [String: Set<String>]) {
        for (id, unsent) in unsent {
            notes[id] = Note(number: SavedOrder.next(), messages: unsent.union(messages(of: id)))
        }
        write()
    }

    func drop(_ ids: Set<String>) {
        for id in ids { notes[id] = nil }
        write()
    }

    /// Before the request goes out.
    func leaveBegan(_ id: String, unsent messages: Set<String>) {
        leaves[id, default: 0] += 1
        note([id: messages])
    }

    /// Noted anew: a read from while the leave was out does not end the note.
    func leaveEnded(_ id: String) {
        leaves[id] = leaves[id].flatMap { $0 > 1 ? $0 - 1 : nil }
        note([id: []])
    }

    /// Nothing when the device has them already.
    func write() {
        let now = notes.mapValues(\.messages)
        guard !retired, stored != now else { return }
        do {
            try storage?.saveLeaveNotes(
                now.isEmpty ? nil : StoredLeaveNotes(signIn: signIn, accountId: accountID, channels: now))
            stored = now
        } catch {
            stored = nil
        }
    }

    func retire() { retired = true }
}
