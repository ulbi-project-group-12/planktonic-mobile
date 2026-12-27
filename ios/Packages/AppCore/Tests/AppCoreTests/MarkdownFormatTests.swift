import Foundation
import Testing

@testable import AppCore

/// The cases of the web's `markdown-format.test.ts`, one for one, and those of a phone.
struct MarkdownFormatTests {
    struct Case: Sendable, CustomTestStringConvertible {
        let text: String
        let selection: Range<Int>
        let format: MarkdownFormat
        let result: String
        /// The text selected afterwards.
        let selected: String
        let start: Int
        var unwrapped = false
        var testDescription: String { "\(format) \(selection) of \(text.debugDescription)" }

        init(
            _ text: String, _ selection: Range<Int>, _ format: MarkdownFormat, _ result: String, _ selected: String,
            at start: Int, unwrapped: Bool = false
        ) {
            (self.text, self.selection, self.format, self.result) = (text, selection, format, result)
            (self.selected, self.start, self.unwrapped) = (selected, start, unwrapped)
        }
    }

    static let cases: [Case] = [
        Case("Hello world", 6..<11, .bold, "Hello **world**", "world", at: 8),
        Case("Hello ", 6..<6, .bold, "Hello ****", "", at: 8),
        Case("See docs", 4..<8, .link, "See [docs]()", "", at: 11),
        Case("See ", 4..<4, .link, "See []()", "", at: 5),
        Case("Use const", 4..<9, .code, "Use `const`", "const", at: 5),
        Case("Use ", 4..<4, .code, "Use ``", "", at: 5),
        Case("line1\nline2", 0..<11, .code, "```\nline1\nline2\n```", "line1\nline2", at: 4),
        Case("intro\nline1\nline2\noutro", 6..<17, .code, "intro\n```\nline1\nline2\n```\noutro", "line1\nline2", at: 10),
        Case("a\nb c", 0..<3, .code, "```\na\nb\n```\n c", "a\nb", at: 4),
        Case("a\nb", 0..<3, .code, "```\na\nb\n```", "a\nb", at: 4),
        Case("one\ntwo\nthree", 0..<13, .list, "- one\n- two\n- three", "one\n- two\n- three", at: 2),
        Case("first\nsecond", 2..<8, .list, "- first\n- second", "rst\n- se", at: 4),
        Case("Hello\nworld", 9..<9, .list, "Hello\n- world", "", at: 11),
        Case("abc def ghi", 4..<7, .bold, "abc **def** ghi", "def", at: 6),
        Case("", 0..<0, .bold, "****", "", at: 2),
        Case("", 0..<0, .list, "- ", "", at: 2),
        Case("Hello **world**", 8..<13, .bold, "Hello world", "world", at: 6, unwrapped: true),
        Case("Hi ****", 5..<5, .bold, "Hi ", "", at: 3, unwrapped: true),
        Case("run `npm i` now", 5..<10, .code, "run npm i now", "npm i", at: 4, unwrapped: true),
        Case("***x***", 3..<4, .bold, "*****x*****", "x", at: 5),
        Case("see:\n```js\nx\n```", 0..<16, .code, "````\nsee:\n```js\nx\n```\n````", "see:\n```js\nx\n```", at: 5),
        Case("a`b", 0..<3, .code, "``a`b``", "a`b", at: 2),
        Case("`x`", 0..<3, .code, "`` `x` ``", "`x`", at: 3),
        Case("`` `x` ``", 3..<6, .code, "`x`", "`x`", at: 0, unwrapped: true),
        Case("``a`b``", 2..<5, .code, "a`b", "a`b", at: 0, unwrapped: true),
        Case("**one**gap**two**", 7..<10, .bold, "**one****gap****two**", "gap", at: 9),
        Case("`one`gap`two`", 5..<8, .code, "`onegaptwo`", "gap", at: 4),
        Case("see `one`gap now", 9..<12, .code, "see `onegap` now", "gap", at: 8),
        Case("see gap`two` now", 4..<7, .code, "see `gaptwo` now", "gap", at: 5),
        Case("``a`b``gap", 7..<10, .code, "``a`bgap``", "gap", at: 5),
        Case("`` `x` ``gap", 9..<12, .code, "`` `x`gap ``", "gap", at: 6),
        Case("`**` **word**", 7..<11, .bold, "`**` word", "word", at: 5, unwrapped: true),
        Case("`**x**`", 3..<4, .bold, "`****x****`", "x", at: 5),
        Case("`**` **one**gap**two**", 12..<15, .bold, "`**` **one****gap****two**", "gap", at: 14),
        Case("**one** and **two**", 14..<17, .bold, "**one** and two", "two", at: 12, unwrapped: true),
        Case("`one` and `two`", 11..<14, .code, "`one` and two", "two", at: 10, unwrapped: true),
        Case("hello world", 0..<6, .bold, "**hello** world", "hello", at: 2),
        Case("say  hi", 3..<7, .bold, "say  **hi**", "hi", at: 7),
        Case("a x b", 1..<4, .code, "a`  x  `b", " x ", at: 3),
        Case("a`  x  `b", 3..<6, .code, "a x b", " x ", at: 1, unwrapped: true),
        Case(" x", 0..<2, .code, "` x`", " x", at: 1),
        Case("a \t b", 1..<4, .code, "a`  \t  `b", " \t ", at: 3),
        Case("a`  \t  `b", 3..<6, .code, "a \t b", " \t ", at: 1, unwrapped: true),
        Case("a   b", 1..<4, .code, "a`   `b", "   ", at: 2),
        // A blank line ends a paragraph: the run before it opens nothing.
        Case("**a\n\n**b**", 7..<8, .bold, "**a\n\nb", "b", at: 5, unwrapped: true),
        // UTF-16, as the fields count: the emoji is two units, the family eight.
        Case("\u{1F600} hi", 3..<5, .bold, "\u{1F600} **hi**", "hi", at: 5),
        Case("\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467} да", 9..<11, .code, "\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467} `да`", "да", at: 10),
        // A selection of an older, longer text.
        Case("ab", 1..<9, .bold, "a**b**", "b", at: 3),
        Case("ab", 7..<9, .bold, "ab****", "", at: 4),
    ]

    @Test(arguments: cases) func formats(_ item: Case) {
        let result = applyMarkdownFormat(item.text, selection: item.selection, format: item.format)
        #expect(result.text == item.result)
        #expect(result.selection.lowerBound == item.start)
        #expect(String(decoding: Array(result.text.utf16)[result.selection], as: UTF16.self) == item.selected)
        #expect(result.unwrapped == item.unwrapped)
    }

    /// A field can still hold the caret of a text that another window has changed since.
    @Test func aCaretOfAnotherTextIsNoOffset() {
        let long = "Привет, \u{1F600} мир"
        #expect(utf16Offset(of: long.endIndex, in: long) == long.utf16.count)
        #expect(utf16Offset(of: long.endIndex, in: "") == nil)
        #expect(utf16Offset(of: long.endIndex, in: "Да") == nil)
        // The strings of a text view are not Swift's own.
        let bridged = NSMutableString(string: long) as String
        #expect(utf16Offset(of: bridged.endIndex, in: long) == long.utf16.count)
        #expect(utf16Offset(of: bridged.index(bridged.startIndex, offsetBy: 3), in: long) == 3)
        #expect(utf16Offset(of: long.index(long.startIndex, offsetBy: 9), in: bridged) == 10)
        #expect(utf16Offset(of: bridged.endIndex, in: "Да") == nil)
    }
}
