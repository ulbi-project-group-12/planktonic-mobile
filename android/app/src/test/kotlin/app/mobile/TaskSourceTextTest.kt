package app.mobile

import app.mobile.tasks.stripMarkdown
import app.mobile.tasks.taskDraftFromMessage
import org.junit.Assert.assertEquals
import org.junit.Test

/** The web's table (`create-task-from-message/model/source-text.test.ts`), and what Kotlin could do otherwise (UL-643). */
class TaskSourceTextTest {
    @Test
    fun aLineLosesTheMarksOfMarkdown() {
        val table = listOf(
            "Fix the login page" to "Fix the login page",
            "**Fix** the `login` ~~page~~" to "Fix the login page",
            "*italic* and _underlined_" to "italic and underlined",
            "Fix `user_name_field`" to "Fix user_name_field",
            "Fix user_name_field" to "Fix user_name_field",
            "use the `_init_` method" to "use the _init_ method",
            "``a`b``" to "a`b",
            "use ``x`y`` here" to "use x`y here",
            "see [the report](https://example.com) here" to "see the report here",
            "![screenshot](https://example.com/x.png) broken" to "screenshot broken",
            "## Heading" to "Heading",
            "> quoted" to "quoted",
            "- item" to "item",
            "1. ordered" to "ordered",
            "***both***" to "both",
            "2 * 3 * 4" to "2 * 3 * 4",
            "**Починить** вход" to "Починить вход",
            "`\$1` and `\\2`" to "\$1 and \\2",
        )
        for ((line, plain) in table) assertEquals(line, plain, stripMarkdown(line))
    }

    @Test
    fun theFirstLineIsTheTitleAndAllOfItTheDescription() {
        val table = listOf(
            "**Bug:** login fails\nsteps to **reproduce**" to "Bug: login fails",
            "\n\n  \nBug report\nsteps" to "Bug report",
            "one\r\ntwo" to "one",
            "" to "",
        )
        for ((body, title) in table) assertEquals(body, title to body, taskDraftFromMessage(body))
    }

    @Test
    fun bothAreCutToWhatTheServerTakesButNeverInsideACharacter() {
        val (title, details) = taskDraftFromMessage("x".repeat(1200))
        assertEquals(80 to 1000, title.length to details.length)
        assertEquals("y".repeat(79), taskDraftFromMessage("y".repeat(79) + "🎉").first)
        assertEquals("y".repeat(78) + "🎉", taskDraftFromMessage("y".repeat(78) + "🎉!").first)
    }
}
