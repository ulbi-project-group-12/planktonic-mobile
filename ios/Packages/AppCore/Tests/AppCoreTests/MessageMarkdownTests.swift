import Foundation
import Testing

@testable import AppCore

struct MessageMarkdownTests {
    private func plain(_ block: MessageMarkdown.Block) -> String {
        String(block.text.characters)
    }

    @Test func aNewlineInsideAParagraphIsALineBreak() {
        #expect(MessageMarkdown.hardBreaks("one\ntwo") == "one  \ntwo")
        // Blank lines still separate paragraphs; code keeps its lines.
        #expect(MessageMarkdown.hardBreaks("one\n\ntwo") == "one\n\ntwo")
        #expect(MessageMarkdown.hardBreaks("```\na\nb\n```") == "```\na\nb\n```")
        let markdown = MessageMarkdown("one\ntwo")
        #expect(markdown.blocks.count == 1)
        #expect(plain(markdown.blocks[0]).contains("one"))
        #expect(plain(markdown.blocks[0]).contains("two"))
    }

    @Test func blocksKeepTheirKinds() {
        let markdown = MessageMarkdown("# Title\n\n- a\n- b\n\n1. first\n\n> quoted\n\n```swift\nlet x = 1\n```\n\n---")
        let kinds = markdown.blocks.map(\.kind)
        #expect(kinds.first == .heading(level: 1))
        #expect(kinds.contains(.listItem(ordinal: nil, depth: 1)))
        #expect(kinds.contains(.listItem(ordinal: 1, depth: 1)))
        #expect(markdown.blocks.contains { $0.quoted && plain($0) == "quoted" })
        #expect(kinds.contains(.code(language: "swift")))
        #expect(kinds.last == .thematicBreak)
    }

    @Test func onlyWebSchemesStayLinks() {
        let markdown = MessageMarkdown("[ok](https://example.com) [mail](mailto:a@example.com) [bad](javascript:alert(1)) [app](file:///etc/passwd)")
        let links = markdown.blocks.flatMap { $0.text.runs.compactMap(\.link) }
        #expect(links.map(\.absoluteString) == ["https://example.com", "mailto:a@example.com"])
        #expect(MessageMarkdown.isAllowed(URL(string: "HTTPS://example.com")!))
        #expect(!MessageMarkdown.isAllowed(URL(string: "javascript:alert(1)")!))
    }

    @Test func imagesAreLinksNeverLoaded() {
        let markdown = MessageMarkdown("![diagram](https://example.com/a.png)")
        let runs = markdown.blocks.flatMap { $0.text.runs }
        #expect(runs.allSatisfy { $0.imageURL == nil })
        #expect(runs.compactMap(\.link).map(\.absoluteString) == ["https://example.com/a.png"])
    }

    @Test func aTableIsOneBlockWithItsRows() {
        let markdown = MessageMarkdown("| a | b |\n|---|---|\n| 1 | 2 |")
        let tables = markdown.blocks.filter { $0.kind == .table }
        #expect(tables.count == 1)
        #expect(plain(tables[0]) == "a | b\n1 | 2")
    }

    @Test func hardBreakEdgeCases() {
        // A longer fence is not closed by a shorter one.
        #expect(MessageMarkdown.hardBreaks("````\n```\na\nb\n````") == "````\n```\na\nb\n````")
        // Inline code that starts a line is not a fence.
        #expect(MessageMarkdown.hardBreaks("```x``` y\nz") == "```x``` y  \nz")
        // A fence in a quote keeps its code lines.
        #expect(MessageMarkdown.hardBreaks("> ```\n> a\n> b\n> ```") == "> ```\n> a\n> b\n> ```")
        // A backslash is already a break.
        #expect(MessageMarkdown.hardBreaks("one\\\ntwo") == "one\\\ntwo")
        // An indented line continuing a list item still breaks.
        #expect(MessageMarkdown.hardBreaks("- item\n    more\n    end") == "- item  \n    more  \n    end")
    }

    @Test func imagesWithoutAltShowTheirAddressAndLinkedImagesKeepTheTarget() {
        #expect(MessageMarkdown.labelBareImages("![](https://e.com/a.png)") == "![https://e.com/a.png](https://e.com/a.png)")
        let linked = MessageMarkdown("[![badge](https://e.com/b.svg)](https://site.example)")
        let links = linked.blocks.flatMap { $0.text.runs.compactMap(\.link) }
        #expect(links.map(\.absoluteString) == ["https://site.example"])
    }

    @Test func aSecondParagraphOfAListItemHasNoMarker() {
        let markdown = MessageMarkdown("- first\n\n  second\n- next")
        let kinds = markdown.blocks.map(\.kind)
        #expect(kinds == [.listItem(ordinal: nil, depth: 1), .listItemContinuation(depth: 1), .listItem(ordinal: nil, depth: 1)])
    }

    @Test func plainTextIsOneParagraph() {
        let markdown = MessageMarkdown("just text")
        #expect(markdown.blocks.map(\.kind) == [.paragraph])
        #expect(plain(markdown.blocks[0]) == "just text")
    }
}
