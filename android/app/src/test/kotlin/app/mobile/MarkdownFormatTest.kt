package app.mobile

import app.mobile.ui.markdown.FormattedText
import app.mobile.ui.markdown.MarkdownFormat
import app.mobile.ui.markdown.MarkdownFormat.BOLD
import app.mobile.ui.markdown.MarkdownFormat.CODE
import app.mobile.ui.markdown.MarkdownFormat.LINK
import app.mobile.ui.markdown.MarkdownFormat.LIST
import app.mobile.ui.markdown.applyMarkdownFormat
import org.junit.Assert.assertEquals
import org.junit.Test

/** The cases of the web's `markdown-format.test.ts`, in its order; `|` marks the ends of the selection, one `|` the caret. */
class MarkdownFormatTest {
    private fun parsed(marked: String): FormattedText {
        val parts = marked.split('|')
        val start = parts[0].length
        return FormattedText(parts.joinToString(""), start, if (parts.size == 3) start + parts[1].length else start)
    }

    private fun check(format: MarkdownFormat, from: String, to: String): String {
        val field = parsed(from)
        val result = applyMarkdownFormat(field.text, field.start, field.end, format)
        assertEquals("$format of $from", parsed(to), result)
        assertEquals("backwards", result, applyMarkdownFormat(field.text, field.end, field.start, format))
        return to
    }

    @Test
    fun bold() {
        check(BOLD, "Hello |world|", "Hello **|world|**")
        check(BOLD, "Hello |", "Hello **|**")
        check(BOLD, "abc |def| ghi", "abc **|def|** ghi")
        check(BOLD, "|", "**|**")
        check(BOLD, "|hello |world", "**|hello|** world")
        check(BOLD, "say|  hi|", "say  **|hi|**")
        check(BOLD, "a|\u00a0\uFEFFb\u3000|c", "a\u00a0\uFEFF**|b|**\u3000c")
        check(BOLD, "a|  |b", "a**|  |**b")
    }

    @Test
    fun boldTwiceIsTakenAway() {
        check(BOLD, check(BOLD, "Hello |world|", "Hello **|world|**"), "Hello |world|")
        check(BOLD, check(BOLD, "Hi |", "Hi **|**"), "Hi |")
        check(BOLD, "**one** and **|two|**", "**one** and |two|")
    }

    @Test
    fun boldLeavesOtherMarkersAlone() {
        check(BOLD, "***|x|***", "*****|x|*****")
        check(BOLD, "**|x|***", "****|x|*****")
        check(BOLD, "**one**|gap|**two**", "**one****|gap|****two**")
        check(BOLD, "`**` **|word|**", "`**` |word|")
        check(BOLD, "`**|x|**`", "`****|x|****`")
        check(BOLD, "`**` **one**|gap|**two**", "`**` **one****|gap|****two**")
        check(BOLD, "**open\n\n**|x|**", "**open\n\n|x|")
    }

    /** A paste may be of any length. With a copy of the text for each span this takes minutes. */
    @Test(timeout = 20_000)
    fun aLongTextOfManySpansIsFormattedAtOnce() {
        val text = "`x` ".repeat(500_000)
        val bold = applyMarkdownFormat(text, text.length - 1, text.length - 1, BOLD)
        assertEquals(text.length + 4, bold.text.length)
    }

    @Test
    fun link() {
        check(LINK, "See |docs|", "See [docs](|)")
        check(LINK, "See |", "See [|]()")
    }

    @Test
    fun list() {
        check(LIST, "|one\ntwo\nthree|", "- |one\n- two\n- three|")
        check(LIST, "fi|rst\nse|cond", "- fi|rst\n- se|cond")
        check(LIST, "Hello\nwor|ld", "Hello\n- wor|ld")
        check(LIST, "|", "- |")
        check(LIST, "|one\n|two", "- |one\n|two")
    }

    @Test
    fun inlineCode() {
        check(CODE, "Use |const|", "Use `|const|`")
        check(CODE, "Use |", "Use `|`")
        check(CODE, "run `|npm i|` now", "run |npm i| now")
        check(CODE, "|a`b|", "``|a`b|``")
        check(CODE, check(CODE, "|`x`|", "`` |`x`| ``"), "|`x`|")
        check(CODE, "``|a`b|``", "|a`b|")
        check(CODE, "`one` and `|two|`", "`one` and |two|")
    }

    @Test
    fun codeMergesTheSpansItTouches() {
        check(CODE, "`one`|gap|`two`", "`one|gap|two`")
        check(CODE, "``one``|gap|``two``", "`one|gap|two`")
        check(CODE, "`a\n\nb`|gap|", "`a\n\nb``|gap|`")
        check(CODE, "`|x|``", "``|x|```")
        check(CODE, "see `one`|gap| now", "see `one|gap|` now")
        check(CODE, "see |gap|`two` now", "see `|gap|two` now")
        check(CODE, "``a`b``|gap|", "``a`b|gap|``")
        check(CODE, "`` `x` ``|gap|", "`` `x`|gap| ``")
    }

    @Test
    fun codeKeepsTheSpacesAtItsEdges() {
        check(CODE, check(CODE, "a| x |b", "a` | x | `b"), "a| x |b")
        check(CODE, "| x|", "`| x|`")
        check(CODE, check(CODE, "a| \t |b", "a` | \t | `b"), "a| \t |b")
        check(CODE, "a|   |b", "a`|   |`b")
    }

    @Test
    fun severalLinesAreFenced() {
        check(CODE, "|line1\nline2|", "```\n|line1\nline2|\n```")
        check(CODE, "intro\n|line1\nline2|\noutro", "intro\n```\n|line1\nline2|\n```\noutro")
        check(CODE, "a|b\nc|d", "a\n```\n|b\nc|\n```\nd")
        check(CODE, "|see:\n```js\nx\n```|", "````\n|see:\n```js\nx\n```|\n````")
        check(CODE, "|a\n|b", "```\n|a\n|```\nb")
    }

    /** Offsets count as the field's do, and one that is older than the text does not throw. */
    @Test
    fun theSelectionMayBeAnywhere() {
        check(BOLD, "\uD83D\uDE00 |x|", "\uD83D\uDE00 **|x|**")
        assertEquals(FormattedText("ab****", 4, 4), applyMarkdownFormat("ab", 9, 7, BOLD))
        assertEquals(FormattedText("**ab**", 2, 4), applyMarkdownFormat("ab", -3, 9, BOLD))
    }
}
