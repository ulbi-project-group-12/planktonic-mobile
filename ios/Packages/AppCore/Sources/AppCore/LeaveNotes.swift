import Foundation

/// The notes of one sign-in as the device keeps them (UL-945).
public struct StoredLeaveNotes: Codable, Equatable, Sendable {
    /// `StoredSession.key`: the channels of another sign-in mean nothing.
    let signIn: String
    let accountId: String
    /// By lowercased channel id: the messages that were unsent there when it was noted.
    let channels: [String: Set<String>]
    /// Messages of a membership whose end is confirmed, not yet marked or deleted. Like the marks they hold
    /// whoever is signed in. Nil without any.
    var owed: Set<String>? = nil
}

/// Channels the reader may be out of while their messages are still on the device, noted before a leave is
/// asked for: neither a lost answer nor the end of the app forgets it. A note proves nothing: it says what to
/// ask the server about (`LostChannels`), and at a start which messages must not go out by themselves.
///
/// Once the end of the membership is confirmed, the messages move to `owed`, before the first is deleted:
/// no later answer changes that, and each leaves it when it is marked or deleted.
///
/// If the device cannot write the notes, they hold while the app runs, and are written again with the next
/// question. Notes that cannot be read are not taken for none: see `Outbox.retryNotes`.
@MainActor
final class LeaveNotes {
    private struct Note {
        /// Of `SavedOrder`: a read asked for before says nothing about the note.
        let number: Int
        var messages: Set<String>
    }

    private var notes: [String: Note] = [:]
    private(set) var owed: Set<String> = []
    /// The leaves that are out, by channel: one for each window. The server may not have come to them yet.
    private var leaves: [String: Int] = [:]
    /// The device has notes that this run does not know. Nothing is written over them.
    private(set) var isUnreadable = false
    /// What the device has, unless a write failed.
    private var stored: StoredLeaveNotes?
    private var isStored = true
    private var retired = false
    private let storage: (any OutboxStorage)?
    private let signIn: String
    private let accountID: String

    init(storage: (any OutboxStorage)?, signIn: String, accountID: String) {
        (self.storage, self.signIn, self.accountID) = (storage, signIn, accountID)
        read()
        write()
    }

    /// Adds what the device has to what is known here.
    func read() {
        do {
            stored = try storage?.loadLeaveNotes()
            (isStored, isUnreadable) = (true, false)
        } catch {
            return isUnreadable = true
        }
        guard let stored else { return }
        owed.formUnion(stored.owed ?? [])
        guard stored.signIn == signIn, stored.accountId.caseInsensitiveCompare(accountID) == .orderedSame
        else { return }
        add(stored.channels)
    }

    /// Gives up what could not be read: the next write replaces it.
    func replace() { (isStored, isUnreadable) = (false, false) }

    var channels: Set<String> { Set(notes.keys) }

    /// Differs for each note of the channel; nil without one.
    func number(of id: String) -> Int? { notes[id]?.number }

    func messages(of id: String) -> Set<String> { notes[id]?.messages ?? [] }

    func isLeaving(_ id: String) -> Bool { leaves[id] != nil }

    /// Messages of an earlier note stay in it: the device may still have them.
    private func add(_ unsent: [String: Set<String>]) {
        for (id, unsent) in unsent {
            notes[id] = Note(number: SavedOrder.next(), messages: unsent.union(messages(of: id)))
        }
    }

    /// The reader is in: only [messages] still need the note.
    func end(_ id: String, except messages: Set<String>) {
        if messages.isEmpty { notes[id] = nil } else { notes[id]?.messages = messages }
        write()
    }

    /// The reader is out: [messages] are owed their deletion.
    func lose(_ channels: Set<String>, owing messages: Set<String>) {
        for id in channels { notes[id] = nil }
        owed.formUnion(messages)
        write()
    }

    func settle(_ messages: Set<String>) {
        owed.subtract(messages)
        write()
    }

    /// Before the request goes out.
    func leaveBegan(_ id: String, unsent messages: Set<String>) {
        leaves[id, default: 0] += 1
        add([id: messages])
        write()
    }

    /// Noted anew: a read from while the leave was out does not end the note.
    func leaveEnded(_ id: String) {
        leaves[id] = leaves[id].flatMap { $0 > 1 ? $0 - 1 : nil }
        add([id: []])
        write()
    }

    /// Nothing when the device has them already.
    func write() {
        let isEmpty = notes.isEmpty && owed.isEmpty
        let now = StoredLeaveNotes(
            signIn: signIn, accountId: accountID, channels: notes.mapValues(\.messages),
            owed: owed.isEmpty ? nil : owed)
        guard !retired, !isUnreadable, !isStored || stored != (isEmpty ? nil : now) else { return }
        do {
            try storage?.saveLeaveNotes(isEmpty ? nil : now)
            (stored, isStored) = (isEmpty ? nil : now, true)
        } catch {
            isStored = false
        }
    }

    func retire() { retired = true }
}
