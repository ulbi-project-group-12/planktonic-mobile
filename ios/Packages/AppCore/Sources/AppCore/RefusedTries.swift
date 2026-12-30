/// How often one part of a channel (the pins, the saved marks, the names, the right to moderate, a thread) may be refused
/// with the whole channel although a page is let in right after. Each such refusal closes the channel for one read, so
/// with the tries used up that part is not asked for again: not by a reconnect or a resume, nor by a read that was still
/// waited for. Each part forgets that one then, and looks here before every request. New tries come with a
/// visit, the reader's own wish, an event about the part or the membership, and a refused page that a later one takes
/// back.
struct RefusedTries {
    private static let limit = 3
    private var contradicted = 0
    private var isRefused = false

    var isUsedUp: Bool { contradicted >= Self.limit }

    mutating func noteRefused() { isRefused = true }

    /// An event about the part, or a press of the reader on it: a reason to ask once more, not three times.
    mutating func allowOne() { (contradicted, isRefused) = (min(contradicted, Self.limit - 1), false) }

    /// A page asked for after the refusal was let in.
    mutating func noteLetIn() {
        if isRefused { (contradicted, isRefused) = (contradicted + 1, false) }
    }
}
