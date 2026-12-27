import Testing

@testable import AppCore

/// The web's table (`source-text.test.ts`).
struct TaskSourceTextTests {
    @Test(arguments: [
        ("Fix the login page", "Fix the login page"),
        ("**Fix** the `login` ~~page~~", "Fix the login page"),
        ("*italic* and _underlined_", "italic and underlined"),
        ("Fix `user_name_field`", "Fix user_name_field"),
        ("Fix user_name_field", "Fix user_name_field"),
        ("use the `_init_` method", "use the _init_ method"),
        ("``a`b``", "a`b"),
        ("use ``x`y`` here", "use x`y here"),
        ("see [the report](https://example.com) here", "see the report here"),
        ("![screenshot](https://example.com/x.png) broken", "screenshot broken"),
        ("## Heading", "Heading"),
        ("> quoted", "quoted"),
        ("- item", "item"),
        ("1. ordered", "ordered"),
        ("***both***", "both"),
        ("2 * 3 * 4", "2 * 3 * 4"),
        ("Привет, **мир**", "Привет, мир"),
    ]) func marksGo(line: String, title: String) {
        #expect(strippingMarkdown(line) == title)
    }

    @Test func theFirstLineWithWordsIsTheTitleAndTheBodyStaysRaw() {
        let draft = taskDraft(fromMessage: "**Bug:** login fails\nsteps to **reproduce**")
        #expect(draft.title == "Bug: login fails")
        #expect(draft.details == "**Bug:** login fails\nsteps to **reproduce**")
        #expect(taskDraft(fromMessage: "\n\n  \nBug report\nsteps").title == "Bug report")
        #expect(taskDraft(fromMessage: "Windows\r\nlines").title == "Windows")
        #expect(taskDraft(fromMessage: "") == ("", ""))
    }

    @Test func bothAreCutAsTheServerCounts() {
        #expect(taskDraft(fromMessage: String(repeating: "x", count: 200)).title.utf16.count == 80)
        #expect(taskDraft(fromMessage: String(repeating: "x", count: 1200)).details.utf16.count == 1000)
        // No half of an emoji: 79 letters leave no room for its two units.
        let title = taskDraft(fromMessage: String(repeating: "x", count: 79) + "🎉").title
        #expect(title == String(repeating: "x", count: 79))
    }
}
