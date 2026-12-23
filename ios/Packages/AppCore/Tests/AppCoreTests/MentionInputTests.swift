import Foundation
import Testing

@testable import AppCore

private let ivan = "0190a6f2-7c4e-7a10-8b2a-0123456789ab"
private let ann = "0190a6f2-7c4e-7a10-8b2a-ba9876543210"
private let annLee = "0190a6f2-7c4e-7a10-8b2a-aaaaaaaaaaaa"

struct MentionInputTests {
    private let people = [
        MentionCandidate(userId: ivan, name: "Ivan Petrov"),
        MentionCandidate(userId: ann, name: "Ann"),
        MentionCandidate(userId: annLee, name: "Ann Lee"),
    ]

    @Test func theTriggerIsTheAtBeingTyped() {
        #expect(findMentionTrigger("hi @Iv", caret: 6) == MentionTrigger(start: 3, query: "Iv"))
        #expect(findMentionTrigger("@", caret: 1) == MentionTrigger(start: 0, query: ""))
        #expect(findMentionTrigger("(@a", caret: 3) == MentionTrigger(start: 1, query: "a"))
        #expect(findMentionTrigger("hi @Iv and more", caret: 6) == MentionTrigger(start: 3, query: "Iv"))
    }

    @Test func noTriggerInAnAddressAfterTheQueryOrInCode() {
        #expect(findMentionTrigger("ann@example.com", caret: 15) == nil)
        #expect(findMentionTrigger("hi @Iv ", caret: 7) == nil)
        #expect(findMentionTrigger("hi @Iv\n", caret: 7) == nil)
        #expect(findMentionTrigger("`@Iv", caret: 4) == nil)
        #expect(findMentionTrigger("``\n`@Iv`", caret: 8) == nil)
        #expect(findMentionTrigger("```\n@Iv", caret: 7) == nil)
        #expect(findMentionTrigger("~~~\n@Iv", caret: 7) == nil)
        #expect(findMentionTrigger("text\n\n    @Iv", caret: 12) == nil)
    }

    @Test func filteringUsesNameAndWordPrefixesCaseInsensitively() {
        #expect(filterMentionCandidates(people, query: "pet", offerHere: false).map(\.userId) == [ivan])
        #expect(filterMentionCandidates(people, query: "ann", offerHere: false).map(\.userId) == [ann, annLee])
        #expect(filterMentionCandidates(people, query: "VAN", offerHere: false).isEmpty)
    }

    @Test func filteringCapsPeopleAtEightAndPutsHereLastOnlyWhenOfferedAndMatching() {
        let many = (1...10).map { MentionCandidate(userId: "u\($0)", name: "Ann \($0)") }
        #expect(filterMentionCandidates(many, query: "", offerHere: false).count == 8)
        let withHere = filterMentionCandidates(many, query: "", offerHere: true)
        #expect(withHere.count == 8)
        #expect(withHere.dropLast().count == 7)
        #expect(withHere.last?.userId == mentionHerePickID)
        #expect(filterMentionCandidates(people, query: "he", offerHere: true).map(\.userId) == [mentionHerePickID])
        #expect(filterMentionCandidates(people, query: "he", offerHere: false).isEmpty)
        #expect(filterMentionCandidates(people, query: "hex", offerHere: true).isEmpty)
    }

    @Test func duplicateNamesGetNumberedLabelsInListOrder() {
        let labelled = withMentionLabels([
            MentionCandidate(userId: ann, name: "Ann"),
            MentionCandidate(userId: ivan, name: "Ivan"),
            MentionCandidate(userId: annLee, name: "Ann"),
        ])
        #expect(labelled.map(\.label) == ["Ann (1)", "Ivan", "Ann (2)"])
    }

    @Test func generatedLabelsSkipTakenNamesAndReserveHere() {
        let labelled = withMentionLabels([
            MentionCandidate(userId: ann, name: "Ann"),
            MentionCandidate(userId: annLee, name: "Ann"),
            MentionCandidate(userId: ivan, name: "Ann (1)"),
            MentionCandidate(userId: "0190a6f2-7c4e-7a10-8b2a-bbbbbbbbbbbb", name: "here"),
        ])
        #expect(labelled.map(\.label) == ["Ann (2)", "Ann (3)", "Ann (1)", "here (1)"])
        #expect(Set(labelled.compactMap(\.label)).count == labelled.count)
    }

    @Test func fencesInsideQuotesAndListsAreCode() {
        let picks = [MentionPick(label: "Ann", userId: ann)]
        #expect(encodeMentions("> ~~~\n> @Ann\n> ~~~\n@Ann", picks: picks) == "> ~~~\n> @Ann\n> ~~~\n<@\(ann)>")
        #expect(encodeMentions("- ```\n  @Ann\n  ```", picks: picks) == "- ```\n  @Ann\n  ```")
        #expect(findMentionTrigger("> ```\n> @An", caret: 11) == nil)
    }

    @Test func aFenceEndsWithItsContainerAndKeepsOnlyItsOwnPrefix() {
        let picks = [MentionPick(label: "Ann", userId: ann)]
        // The quote ends at the blank line, so its unclosed fence ends there too.
        #expect(encodeMentions("> ~~~\n> code\n\n@Ann", picks: picks) == "> ~~~\n> code\n\n<@\(ann)>")
        // Inside a root fence `> ~~~` is code, not a closing fence.
        #expect(encodeMentions("~~~\n> ~~~\n@Ann\n~~~", picks: picks) == "~~~\n> ~~~\n@Ann\n~~~")
        // A list item's fence ends at a line that leaves the item.
        #expect(encodeMentions("- ~~~\n  x\n@Ann", picks: picks) == "- ~~~\n  x\n<@\(ann)>")
    }

    @Test func aPickedLabelKeepsItsPersonWhenTheRosterChanges() {
        // Ann was picked as `ann`; after a rename `annLee` is also called Ann.
        let labelled = withMentionLabels(
            [MentionCandidate(userId: ann, name: "Alice"), MentionCandidate(userId: annLee, name: "Ann")],
            keeping: [MentionPick(label: "Ann", userId: ann)])
        #expect(labelled.map(\.label) == ["Ann", "Ann (1)"])
    }

    @Test func aBackslashBeforeTheClosingBacktickDoesNotEscapeIt() {
        let picks = [MentionPick(label: "Ann", userId: ann)]
        #expect(encodeMentions("`@Ann\\` @Ann", picks: picks) == "`@Ann\\` <@\(ann)>")
    }

    @Test func insertingReplacesTheQueryAndAddsOneSpace() {
        let text = "hi @Iv"
        let trigger = findMentionTrigger(text, caret: 6)!
        #expect(insertMention(text, trigger: trigger, caret: 6, label: "Ivan Petrov") == (value: "hi @Ivan Petrov ", caret: 16))
    }

    @Test func insertingReusesWhitespaceAlreadyAfterTheCaret() {
        let text = "@I next"
        let trigger = findMentionTrigger(text, caret: 2)!
        #expect(insertMention(text, trigger: trigger, caret: 2, label: "Ivan") == (value: "@Ivan next", caret: 6))
    }

    @Test func presentPicksSurviveOnlyWhileTheirExactLabelIsPresent() {
        let picks = [MentionPick(label: "Ann", userId: ann), MentionPick(label: "Ivan", userId: ivan)]
        #expect(keepPresentPicks("hi @Ann", picks: picks) == [picks[0]])
        #expect(keepPresentPicks("hi @Annabel", picks: picks).isEmpty)
        #expect(keepPresentPicks("hi x@Ann", picks: picks).isEmpty)
    }

    @Test func encodingUsesPickedLabelsOutsideCodeOnly() {
        let picks = [
            MentionPick(label: "Ann", userId: ann),
            MentionPick(label: "Ann Lee", userId: annLee.uppercased()),
            MentionPick(label: "here", userId: mentionHerePickID),
        ]
        #expect(encodeMentions("@Ann Lee, @Ann, @Annabel, x@Ann, @here", picks: picks)
            == "<@\(annLee)>, <@\(ann)>, @Annabel, x@Ann, <!here>")
        #expect(encodeMentions("`@Ann` @Ann\n```\n@Ann\n```", picks: picks)
            == "`@Ann` <@\(ann)>\n```\n@Ann\n```")
        #expect(encodeMentions("@Ann hi", picks: []) == "@Ann hi")
    }

    @Test func labelsWithRegexCharactersAreLiteral() {
        #expect(encodeMentions("@A.B (QA)", picks: [MentionPick(label: "A.B (QA)", userId: ann)]) == "<@\(ann)>")
    }

    @Test func indentedCodeIsNotEncoded() {
        #expect(encodeMentions("text\n\n    @Ann", picks: [MentionPick(label: "Ann", userId: ann)]) == "text\n\n    @Ann")
    }

    @Test func mentionedIdsAreDistinctLowercaseAndInFirstAppearanceOrder() {
        #expect(mentionToken(ann.uppercased()) == "<@\(ann)>")
        #expect(mentionedUserIDs("<@\(ann.uppercased())> and <@\(ivan)> then <@\(ann)>") == [ann, ivan])
    }

    // MARK: decoding for the editor (UL-507)

    @Test func aStoredBodyOpensWithNamesAndTheirPicks() {
        let (text, picks) = decodeMentions("<@\(ann)>, <!here> and <@\(annLee)>", candidates: people)
        #expect(text == "@Ann, @here and @Ann Lee")
        #expect(Set(picks.map(\.userId)) == [ann, annLee, mentionHerePickID])
    }

    @Test func aRenamedMemberShowsTheNameOfNow() {
        let renamed = [MentionCandidate(userId: ann, name: "Anna K.")]
        #expect(decodeMentions("hi <@\(ann)>", candidates: renamed).text == "hi @Anna K.")
    }

    @Test func peopleWithOneNameStayApart() {
        let twins = withMentionLabels([
            MentionCandidate(userId: ann, name: "Ann"), MentionCandidate(userId: annLee, name: "Ann"),
        ])
        let body = "<@\(annLee)> not <@\(ann)>"
        let (text, picks) = decodeMentions(body, candidates: twins)
        #expect(text == "@Ann (2) not @Ann (1)")
        #expect(encodeMentions(text, picks: picks) == body)
    }

    @Test func whatCannotComeBackStaysAToken() {
        let stranger = "0190a6f2-7c4e-7a10-8b2a-bbbbbbbbbbbb"
        for body in [
            "hi <@\(stranger)>", "`<@\(ann)>`", "<@\(ann)>s", "<@\(ann.uppercased())>", "@Ann is not <@\(ann)>",
        ] {
            #expect(decodeMentions(body, candidates: people).text == body)
        }
        // The one in code stays, the same person outside it gets the name.
        #expect(decodeMentions("`<@\(ann)>` <@\(ann)>", candidates: people).text == "`<@\(ann)>` @Ann")
        // Only the token that cannot come back stays.
        #expect(decodeMentions("<@\(ann)>s and <@\(ivan)>", candidates: people).text == "<@\(ann)>s and @Ivan Petrov")
    }

    @Test func decodingAndEncodingGivesTheBodyBack() {
        let pieces = [
            "<@\(ann)>", "<@\(annLee)>", "<@\(ivan)>", "<!here>", "@Ann", "@here", " Lee", " ", "x", "`", "```\n", "\n",
            "    ", "\u{1F469}\u{200D}\u{1F4BB}", "e\u{301}", "<@", ">", "\\", "\r\n", "(", "<@0190a6f2-7c4e-7a10-8b2a-bbbbbbbbbbbb>",
        ]
        var seed: UInt64 = 507
        func next(_ bound: Int) -> Int {
            seed = seed &* 6_364_136_223_846_793_005 &+ 1_442_695_040_888_963_407
            return Int((seed >> 33) % UInt64(bound))
        }
        for _ in 0..<2_000 {
            let body = (0..<(1 + next(9))).map { _ in pieces[next(pieces.count)] }.joined()
            let (text, picks) = decodeMentions(body, candidates: people)
            #expect(Array(encodeMentions(text, picks: picks).utf16) == Array(body.utf16), "\(body.debugDescription)")
        }
    }
}
