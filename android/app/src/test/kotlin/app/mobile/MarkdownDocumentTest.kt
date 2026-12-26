package app.mobile

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import app.mobile.ui.markdown.Block
import app.mobile.ui.markdown.Inline
import app.mobile.ui.markdown.ListItem
import app.mobile.ui.markdown.MarkdownDocument
import app.mobile.ui.markdown.MentionNames
import app.mobile.ui.markdown.MentionStyles
import app.mobile.ui.markdown.annotated
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cases of apps/web/src/shared/ui/markdown/markdown*.test.tsx that the app must show alike. */
class MarkdownDocumentTest {
    private fun paragraph(source: String) = (MarkdownDocument.parse(source).single() as Block.Paragraph).inlines

    private fun text(s: String) = Inline.Text(s)

    @Test
    fun emphasisStrongStrikeAndCode() {
        assertEquals(
            listOf(
                Inline.Strong(listOf(text("bold"))),
                text(" "),
                Inline.Emphasis(listOf(text("italic"))),
                text(" "),
                Inline.Strike(listOf(text("gone"))),
                text(" "),
                Inline.Code("a < b"),
            ),
            paragraph("**bold** _italic_ ~~gone~~ `a < b`"),
        )
    }

    @Test
    fun aPlainNewlineIsALineBreakAsInChat() {
        assertEquals(listOf(text("one"), Inline.LineBreak, text("two")), paragraph("one\ntwo"))
    }

    @Test
    fun linksKeepOnlyAllowedSchemes() {
        assertEquals(listOf(Inline.Link("https://example.com", listOf(text("site")))), paragraph("[site](https://example.com)"))
        assertEquals(listOf(Inline.Link("mailto:a@b.c", listOf(text("mail")))), paragraph("[mail](mailto:a@b.c)"))
        assertEquals(listOf(Inline.Link(null, listOf(text("x")))), paragraph("[x](javascript:alert(1))"))
        assertEquals(listOf(Inline.Link(null, listOf(text("x")))), paragraph("[x](data:text/html;base64,PHNjcmlwdD4=)"))
    }

    @Test
    fun safeUrlAllowList() {
        assertEquals("https://a.b", MarkdownDocument.safeUrl("https://a.b"))
        assertEquals("HTTP://a.b", MarkdownDocument.safeUrl("HTTP://a.b"))
        assertNull(MarkdownDocument.safeUrl("JavaScript:alert(1)"))
        assertNull(MarkdownDocument.safeUrl("vbscript:x"))
        assertNull(MarkdownDocument.safeUrl(" "))
        assertEquals("#note", MarkdownDocument.safeUrl("#note"))
    }

    @Test
    fun bareAndAngleAutolinksBecomeLinks() {
        val bare = paragraph("see https://example.com/a now")
        assertTrue(bare.contains(Inline.Link("https://example.com/a", listOf(text("https://example.com/a")))))

        assertEquals(listOf(Inline.Link("https://example.com", listOf(text("https://example.com")))), paragraph("<https://example.com>"))
    }

    @Test
    fun referenceLinksResolveTheirDefinition() {
        val blocks = MarkdownDocument.parse("Read [the docs][d].\n\n[d]: https://docs.example.com")
        val inlines = (blocks.first() as Block.Paragraph).inlines
        assertTrue(inlines.contains(Inline.Link("https://docs.example.com", listOf(text("the docs")))))
        assertEquals(1, blocks.size)
    }

    @Test
    fun anImageIsNotLoadedButKeptAsALinkToItsAddress() {
        assertEquals(listOf(Inline.Link("https://img.example.com/a.png", listOf(text("chart")))), paragraph("![chart](https://img.example.com/a.png)"))
        assertEquals(
            listOf(Inline.Link("https://img.example.com/a.png", listOf(text("https://img.example.com/a.png")))),
            paragraph("![](https://img.example.com/a.png)"),
        )
    }

    @Test
    fun rawHtmlIsDroppedAndTheTextAroundItStays() {
        val inlines = paragraph("before <b>bold</b> after")
        val all = inlines.filterIsInstance<Inline.Text>().joinToString("") { it.text }
        assertTrue(all.contains("before"))
        assertTrue(all.contains("after"))
        assertTrue(!all.contains("<b>"))
    }

    @Test
    fun headingsQuotesRulesAndCode() {
        val blocks = MarkdownDocument.parse("# Title\n\n> quoted\n\n---\n\n```kotlin\nval a = 1\nval b = 2\n```")
        assertEquals(
            listOf(
                Block.Heading(1, listOf(text("Title"))),
                Block.Quote(listOf(Block.Paragraph(listOf(text("quoted"))))),
                Block.Rule,
                Block.CodeBlock("val a = 1\nval b = 2"),
            ),
            blocks,
        )
    }

    @Test
    fun listsOrderedBulletedAndTasks() {
        assertEquals(
            Block.ListBlock(
                ordered = true,
                start = 3,
                items = listOf(
                    ListItem(null, listOf(Block.Paragraph(listOf(text("three"))))),
                    ListItem(null, listOf(Block.Paragraph(listOf(text("four"))))),
                ),
            ),
            MarkdownDocument.parse("3. three\n4. four").single(),
        )
        val tasks = MarkdownDocument.parse("- [x] done\n- [ ] todo").single() as Block.ListBlock
        assertEquals(listOf(true, false), tasks.items.map { it.checked })
        assertEquals(listOf(listOf(text("done"))), (tasks.items.first().blocks).map { (it as Block.Paragraph).inlines })
    }

    @Test
    fun tables() {
        val table = MarkdownDocument.parse("| a | b |\n|---|---|\n| 1 | 2 |").single() as Block.Table
        assertEquals(listOf(listOf(text("a")), listOf(text("b"))), table.header)
        assertEquals(listOf(listOf(listOf(text("1")), listOf(text("2")))), table.rows)
    }

    @Test
    fun escapesShowTheCharacter() {
        assertEquals(listOf(text("*not italic*")), paragraph("\\*not italic\\*"))
    }

    @Test
    fun deepNestingIsCutAndShownAsSource() {
        val deep = ">".repeat(60) + " deep"

        val blocks = MarkdownDocument.parse(deep)

        fun depth(block: Block): Int = if (block is Block.Quote) 1 + (block.blocks.maxOfOrNull(::depth) ?: 0) else 0
        assertTrue(depth(blocks.single()) < MarkdownDocument.MAX_DEPTH)
    }

    private val ann = "0190a6f2-7c4e-7a10-8b2a-0123456789ab"

    @Test
    fun aMentionIsANodeOutsideCodeOnly() {
        assertEquals(listOf(text("hi "), Inline.Mention(ann), text(" and "), Inline.Mention(ann), text("!")), paragraph("hi <@$ann> and <@${ann.uppercase()}>!"))
        assertEquals(listOf(Inline.Code("<@$ann> <!here>")), paragraph("`<@$ann> <!here>`"))
        assertEquals(listOf(Block.CodeBlock("<@$ann>\n<!here>")), MarkdownDocument.parse("```\n<@$ann>\n<!here>\n```"))
        assertEquals(listOf(Block.CodeBlock("<!here>")), MarkdownDocument.parse("    <!here>"))
        assertEquals(
            listOf(Inline.Strong(listOf(Inline.Mention(ann))), text(" "), Inline.Link("https://example.com", listOf(Inline.Mention(ann)))),
            paragraph("**<@$ann>** [<@$ann>](https://example.com)"),
        )
    }

    /** CommonMark takes it for an HTML declaration: without the stand-in the whole line was dropped. */
    @Test
    fun hereTokenIsNotHtml() {
        assertEquals(
            listOf(Inline.Here, text(" look at "), Inline.Strong(listOf(text("this"))), Inline.LineBreak, text("and "), Inline.Here, text(" again")),
            paragraph("<!here> look at **this**\nand <!here> again"),
        )
        assertEquals("a real declaration is still dropped", emptyList<Block>(), MarkdownDocument.parse("<!DOCTYPE html>"))
    }

    @Test
    fun anEscapedHereStaysText() {
        assertEquals(listOf(text("b <!here> c")), paragraph("b \\<!here> c"))
        assertEquals(listOf(text("b \\"), Inline.Here), paragraph("b \\\\<!here>"))
    }

    @Test
    fun nothingElseTurnsIntoHere() {
        assertEquals(listOf(text("a <@here> \uFFFDhere\uFFFD")), paragraph("a <@here> \uE000here\uE000"))
        assertEquals(Inline.Link("!here", listOf(text("x"))), paragraph("[x](<!here>)").single())
    }

    @Test
    fun anUnknownIdShowsThePlaceholder() {
        val others = SpanStyle(fontWeight = FontWeight.Medium)
        val reader = SpanStyle(fontWeight = FontWeight.Bold)
        val me = "0190a6f2-7c4e-7a10-8b2a-ba9876543210"
        val shown = annotated(
            paragraph("<@$ann> <@$me> <@0190a6f2-7c4e-7a10-8b2a-aaaaaaaaaaaa> <!here>"), null, SpanStyle(),
            MentionNames(mapOf(ann to "Ann Lee", me to "Me"), me.uppercase(), "Former member"), MentionStyles(others, reader),
        )

        assertEquals("@Ann Lee @Me @Former member @here", shown.text)
        assertEquals(listOf(others, reader, others, reader), shown.spanStyles.map { it.item })
    }
}
