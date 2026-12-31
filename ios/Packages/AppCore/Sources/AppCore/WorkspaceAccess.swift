/// What the server last said of the reader's access to one workspace, for the tasks (UL-1092) and the chats (UL-1099). It
/// belongs to the sign-in (`UnsavedTasks.workspace`), so it is one answer however often the reader switches. Every request
/// about the workspace that is refused is heard here (`ChannelDirectory.workspaceRefused`).
///
/// An answer lets the reader in only if it was asked for after the last refusal was **heard**: an earlier one can be from
/// before the access was lost. For the tasks any such answer does, and a refusal older than one has them only read again.
/// The chats show what the lists said, so for them only all the lists of the workspace do; and every refusal closes them,
/// however old its question is, as for one channel (UL-1076): the lists that are read then decide.
struct WorkspaceAccess {
    /// The newest one, also when the reader was let in since.
    private var refusal: UnsavedTasks.Closure?
    /// When the newest questions were asked whose answers let the reader in: any of them, and all the lists.
    private var answeredAt = 0
    private(set) var listedAt = 0

    /// Nil: the reader is in it, for all that is known.
    var closure: UnsavedTasks.Closure? { refusal.flatMap { $0.heardAt > answeredAt ? $0 : nil } }
    /// No lists have come since the refusal.
    var hidesLists: Bool { refusedAt > listedAt }
    /// When the last one of all was heard: whatever was asked for before it is not shown any more. 0: never refused.
    private(set) var refusedAt = 0

    enum Word {
        /// The reader was let in by an answer to a later question.
        case outdated
        /// The other lists of one load, all of them refused, or the late word of an older question.
        case known
        /// `again`: it was closed before.
        case new(again: Bool)
    }

    mutating func refuse(askedAt: Int) -> Word {
        defer { refusedAt = SavedOrder.next() }
        guard askedAt > answeredAt else { return .outdated }
        if let refusal, askedAt <= refusal.askedAt { return .known }
        let again = closure != nil
        refusal = .init(askedAt: askedAt, reason: .workspaceGone)
        return .new(again: again)
    }

    /// True when that opened it.
    mutating func letIn(askedAt: Int) -> Bool {
        let wasClosed = closure != nil
        if askedAt > answeredAt { answeredAt = askedAt }
        return wasClosed && closure == nil
    }

    /// All the lists asked for at [askedAt] have come. False: they are from before the last refusal, and open nothing.
    mutating func listed(askedAt: Int) -> Bool {
        guard askedAt > refusedAt else { return false }
        listedAt = max(listedAt, askedAt)
        return true
    }
}

/// The same for a store that has no directory: the search and the saved messages.
struct RefusalWatch {
    var isRefused: @MainActor () -> Bool = { false }
    /// See `ChannelDirectory.maySpeak`.
    var maySpeak: @MainActor (_ askedAt: Int) -> Bool = { _ in true }
}
