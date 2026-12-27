/// What a composer writes into: the draft of a channel (`MessageFeed`) or of a thread (`ThreadComposer`),
/// and beside it the open edit of a stored message there.
@MainActor
public protocol ComposerDraft: AnyObject {
    var draft: String { get set }
    /// The mentions picked from the `@` suggestions while this draft was written.
    var mentionPicks: [MentionPick] { get set }
    var changes: MessageChanges { get }
    /// Who the `@` suggestions offer.
    var mentionCandidates: [MentionCandidate] { get }
}

extension ComposerDraft {
    /// What the composer's field shows: the open edit, else the draft.
    public var composerText: String { changes.edit?.text ?? draft }

    /// The field's new text. [editing] is the `token` of the edit the field was drawn for, nil for
    /// the draft: what a field reports late never lands in the other one.
    public func setComposerText(_ text: String, editing token: Int?) {
        guard changes.edit?.token == token else { return }
        if let token { changes.setText(text, token: token) } else { draft = text }
    }

    /// The body the server would get from the field now, mention tokens included.
    public var composerBody: String {
        changes.edit?.body ?? draftBody
    }

    var draftBody: String { encodeMentions(draft, picks: keepPresentPicks(draft, picks: mentionPicks)) }

    var composerPicks: [MentionPick] {
        get { changes.edit?.picks ?? mentionPicks }
        set { if changes.edit != nil { changes.setPicks(newValue) } else { mentionPicks = newValue } }
    }

    /// Keeps only picks whose exact label is still present, after any change of the field.
    public func pruneMentionPicks() {
        composerPicks = keepPresentPicks(composerText, picks: composerPicks)
    }

    /// A press on the formatting bar, for the text the field shows: the draft or the open edit. [editing] as in
    /// `setComposerText`. Without a known [selection] it is the end of the text. Returns the selection to show.
    public func format(
        _ format: MarkdownFormat, selection: Range<Int>?, editing token: Int?
    ) -> MarkdownFormatResult? {
        guard changes.edit?.token == token else { return nil }
        let text = composerText
        let end = text.utf16.count
        let result = applyMarkdownFormat(text, selection: selection ?? end..<end, format: format)
        setComposerText(result.text, editing: token)
        return result
    }

    /// Remembers a picked suggestion; picking the same label again replaces the earlier pick.
    public func recordMentionPick(label: String, userId: String) {
        composerPicks = composerPicks.filter { $0.label != label } + [MentionPick(label: label, userId: userId)]
    }

    /// The body this draft sends now: pruned picks encoded as mention tokens. Sending keeps this
    /// body, so retrying a failure sends exactly it again.
    public func prepareDraftForSend() -> String {
        mentionPicks = keepPresentPicks(draft, picks: mentionPicks)
        return encodeMentions(draft, picks: mentionPicks)
    }
}
