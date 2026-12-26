package app.mobile.ui.markdown

import app.mobile.chats.HERE_MENTION
import app.mobile.chats.USER_MENTION
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.MarkdownParser

/** Inline content of a message (UL-517). */
sealed interface Inline {
    data class Text(val text: String) : Inline

    data class Strong(val children: List<Inline>) : Inline

    data class Emphasis(val children: List<Inline>) : Inline

    data class Strike(val children: List<Inline>) : Inline

    data class Code(val text: String) : Inline

    /** [url] is null when its scheme is not allowed: the text stays, the link does not. */
    data class Link(val url: String?, val children: List<Inline>) : Inline

    data object LineBreak : Inline

    /** `<@userId>` (UL-596); the id is in lower case. */
    data class Mention(val userId: String) : Inline

    /** `<!here>`. */
    data object Here : Inline
}

/** Block content of a message. */
sealed interface Block {
    data class Paragraph(val inlines: List<Inline>) : Block

    data class Heading(val level: Int, val inlines: List<Inline>) : Block

    data class Quote(val blocks: List<Block>) : Block

    data class ListBlock(val ordered: Boolean, val start: Int, val items: List<ListItem>) : Block

    data class CodeBlock(val text: String) : Block

    data object Rule : Block

    data class Table(val header: List<List<Inline>>, val rows: List<List<List<Inline>>>) : Block
}

/** [checked] is null for an ordinary item, true or false for a task list item. */
data class ListItem(val checked: Boolean?, val blocks: List<Block>)

/**
 * Markdown as the web shows it (apps/web/src/shared/ui/markdown): GitHub-flavoured, plain newlines
 * as line breaks (soft breaks, as in chat), raw HTML dropped with the text around it kept, links
 * only for http, https and mailto, images never loaded but kept as a link to their address, and
 * nesting cut at [MAX_DEPTH] levels, past which the source shows as text. Mentions are nodes, except in code (UL-596).
 */
object MarkdownDocument {
    /** MAX_DEPTH in remark-limit-depth.ts. */
    const val MAX_DEPTH = 20

    private val ALLOWED_SCHEMES = setOf("http", "https", "mailto")
    private val SCHEME = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")
    private val ESCAPE = Regex("""\\([!-/:-@\[-`{-~])""")
    private val ENTITIES = mapOf("&amp;" to "&", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"", "&#39;" to "'", "&nbsp;" to "\u00A0")
    private val ENTITY = Regex("&(amp|lt|gt|quot|#39|nbsp);")

    /**
     * `<!here>` goes through the parser as this text, as on the web (remark-mentions.ts): after it, an escaped one
     * would look the same, and no version of the parser can take it for an HTML declaration. It is `<!here>` again
     * wherever it is no mention. The character is taken out of the body first, so nobody can write the stand-in themself.
     */
    private const val HERE_STAND_IN = "\uE000here\uE000"

    fun parse(body: String): List<Block> {
        val source = withHereStandIns(body.replace('\uE000', '\uFFFD'))
        val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(source)
        return Builder(source, linkDefinitions(tree, source)).blocks(tree, 0)
    }

    /** `\<!here>` is escaped by its author and stays text; `\\<!here>` is not. */
    private fun withHereStandIns(source: String): String {
        var at = source.indexOf(HERE_MENTION)
        if (at < 0) return source
        return buildString {
            var from = 0
            while (at >= 0) {
                var slashes = 0
                while (at - slashes > 0 && source[at - slashes - 1] == '\\') slashes++
                append(source, from, at).append(if (slashes % 2 == 0) HERE_STAND_IN else HERE_MENTION)
                from = at + HERE_MENTION.length
                at = source.indexOf(HERE_MENTION, from)
            }
            append(source, from, source.length)
        }
    }

    private fun split(inline: Inline): List<Inline> = when (inline) {
        is Inline.Text -> mentions(inline.text)
        is Inline.Strong -> listOf(Inline.Strong(inline.children.flatMap(::split)))
        is Inline.Emphasis -> listOf(Inline.Emphasis(inline.children.flatMap(::split)))
        is Inline.Strike -> listOf(Inline.Strike(inline.children.flatMap(::split)))
        is Inline.Link -> listOf(Inline.Link(inline.url, inline.children.flatMap(::split)))
        else -> listOf(inline)
    }

    private fun String.withHere() = replace(HERE_STAND_IN, HERE_MENTION)

    /** The mentions of a piece of text as nodes, the text around them as it is. */
    private fun mentions(text: String): List<Inline> {
        val found = (USER_MENTION.findAll(text) + Regex(HERE_STAND_IN).findAll(text)).sortedBy { it.range.first }.toList()
        if (found.isEmpty()) return listOf(Inline.Text(text))
        val out = mutableListOf<Inline>()
        var from = 0
        for (match in found) {
            if (match.range.first > from) out += Inline.Text(text.substring(from, match.range.first))
            out += if (match.value == HERE_STAND_IN) Inline.Here else Inline.Mention(match.groupValues[1].lowercase())
            from = match.range.last + 1
        }
        if (from < text.length) out += Inline.Text(text.substring(from))
        return out
    }

    /** A link target, or null when the scheme is outside the allow-list. Relative and `#` stay. */
    fun safeUrl(raw: String): String? {
        val url = raw.trim().removePrefix("<").removeSuffix(">").trim()
        if (url.isEmpty()) return null
        val scheme = SCHEME.find(url)?.groupValues?.get(1)?.lowercase() ?: return url
        return url.takeIf { scheme in ALLOWED_SCHEMES }
    }

    private fun unescape(text: String): String =
        ENTITY.replace(ESCAPE.replace(text) { it.groupValues[1] }) { ENTITIES.getValue(it.value) }

    private fun normalizeLabel(label: String) = label.trim().removePrefix("[").removeSuffix("]").trim().lowercase().replace(Regex("\\s+"), " ")

    private fun linkDefinitions(root: ASTNode, source: String): Map<String, String> {
        val found = mutableMapOf<String, String>()
        fun walk(node: ASTNode) {
            if (node.type == MarkdownElementTypes.LINK_DEFINITION) {
                val label = node.child(MarkdownElementTypes.LINK_LABEL)?.getTextInNode(source)?.toString()
                val destination = node.child(MarkdownElementTypes.LINK_DESTINATION)?.getTextInNode(source)?.toString()
                if (label != null && destination != null) found.putIfAbsent(normalizeLabel(label), destination)
            } else {
                node.children.forEach(::walk)
            }
        }
        walk(root)
        return found
    }

    private fun ASTNode.child(type: IElementType): ASTNode? = children.firstOrNull { it.type == type }

    private class Builder(private val source: String, private val definitions: Map<String, String>) {
        private fun text(node: ASTNode) = node.getTextInNode(source).toString()

        fun blocks(parent: ASTNode, depth: Int): List<Block> = parent.children.mapNotNull { block(it, depth + 1) }

        private fun block(node: ASTNode, depth: Int): Block? {
            if (depth >= MAX_DEPTH) return Block.Paragraph(listOf(Inline.Text(text(node).withHere())))
            return when (node.type) {
                MarkdownElementTypes.PARAGRAPH -> Block.Paragraph(trim(inlines(node, depth)))
                MarkdownElementTypes.ATX_1, MarkdownElementTypes.SETEXT_1 -> heading(1, node, depth)
                MarkdownElementTypes.ATX_2, MarkdownElementTypes.SETEXT_2 -> heading(2, node, depth)
                MarkdownElementTypes.ATX_3 -> heading(3, node, depth)
                MarkdownElementTypes.ATX_4 -> heading(4, node, depth)
                MarkdownElementTypes.ATX_5 -> heading(5, node, depth)
                MarkdownElementTypes.ATX_6 -> heading(6, node, depth)
                MarkdownElementTypes.BLOCK_QUOTE -> Block.Quote(blocks(node, depth))
                MarkdownElementTypes.UNORDERED_LIST -> list(false, node, depth)
                MarkdownElementTypes.ORDERED_LIST -> list(true, node, depth)
                MarkdownElementTypes.CODE_FENCE -> Block.CodeBlock(fence(node).withHere())
                MarkdownElementTypes.CODE_BLOCK -> Block.CodeBlock(indentedCode(node).withHere())
                MarkdownTokenTypes.HORIZONTAL_RULE -> Block.Rule
                GFMElementTypes.TABLE -> table(node, depth)
                // Raw HTML is dropped, as on the web; link definitions only feed reference links.
                else -> null
            }
        }

        private fun heading(level: Int, node: ASTNode, depth: Int): Block {
            val content = node.children.firstOrNull {
                it.type == MarkdownTokenTypes.ATX_CONTENT || it.type == MarkdownTokenTypes.SETEXT_CONTENT
            }
            return Block.Heading(level, content?.let { trim(inlines(it, depth)) } ?: emptyList())
        }

        private fun list(ordered: Boolean, node: ASTNode, depth: Int): Block {
            val items = node.children.filter { it.type == MarkdownElementTypes.LIST_ITEM }
            val start = items.firstOrNull()?.child(MarkdownTokenTypes.LIST_NUMBER)?.let { number ->
                text(number).trim().trimEnd('.', ')').toIntOrNull()
            } ?: 1
            return Block.ListBlock(
                ordered,
                start,
                items.map { item ->
                    val box = findCheckBox(item)
                    ListItem(box?.let { text(it).contains('x', ignoreCase = true) }, blocks(item, depth))
                },
            )
        }

        /** GFM puts the task box at the start of the item, or of its first paragraph. */
        private fun findCheckBox(item: ASTNode): ASTNode? =
            item.child(GFMTokenTypes.CHECK_BOX) ?: item.child(MarkdownElementTypes.PARAGRAPH)?.child(GFMTokenTypes.CHECK_BOX)

        private fun fence(node: ASTNode): String {
            val lines = StringBuilder()
            var started = false
            for (child in node.children) {
                when (child.type) {
                    MarkdownTokenTypes.CODE_FENCE_START, MarkdownTokenTypes.FENCE_LANG -> Unit
                    MarkdownTokenTypes.CODE_FENCE_END -> break
                    MarkdownTokenTypes.EOL -> if (started) lines.append('\n') else started = true
                    else -> if (started) lines.append(text(child))
                }
            }
            return lines.toString().removeSuffix("\n")
        }

        private fun indentedCode(node: ASTNode): String =
            node.children.joinToString("") { child ->
                if (child.type == MarkdownTokenTypes.CODE_LINE) text(child).removeIndent() else text(child)
            }.trimEnd('\n')

        private fun String.removeIndent(): String {
            var cut = 0
            while (cut < 4 && cut < length && this[cut] == ' ') cut++
            return if (cut == 0 && startsWith("\t")) substring(1) else substring(cut)
        }

        private fun table(node: ASTNode, depth: Int): Block {
            fun cells(row: ASTNode) = row.children.filter { it.type == GFMTokenTypes.CELL }.map { trim(inlines(it, depth)) }
            val header = node.child(GFMElementTypes.HEADER)?.let(::cells) ?: emptyList()
            val rows = node.children.filter { it.type == GFMElementTypes.ROW }.map(::cells)
            return Block.Table(header, rows)
        }

        fun inlines(parent: ASTNode, depth: Int): List<Inline> {
            val out = mutableListOf<Inline>()
            for (child in parent.children) inline(child, depth + 1, out)
            return merge(out)
        }

        private fun inline(node: ASTNode, depth: Int, out: MutableList<Inline>) {
            if (depth >= MAX_DEPTH) {
                out += Inline.Text(text(node))
                return
            }
            when (node.type) {
                MarkdownTokenTypes.EOL, MarkdownTokenTypes.HARD_LINE_BREAK -> out += Inline.LineBreak
                MarkdownElementTypes.STRONG -> out += Inline.Strong(inner(node, depth, MarkdownTokenTypes.EMPH))
                MarkdownElementTypes.EMPH -> out += Inline.Emphasis(inner(node, depth, MarkdownTokenTypes.EMPH))
                GFMElementTypes.STRIKETHROUGH -> out += Inline.Strike(inner(node, depth, GFMTokenTypes.TILDE))
                MarkdownElementTypes.CODE_SPAN -> out += Inline.Code(codeSpan(node).withHere())
                MarkdownElementTypes.INLINE_LINK -> out += link(node, depth, node.child(MarkdownElementTypes.LINK_DESTINATION)?.let(::text))
                MarkdownElementTypes.FULL_REFERENCE_LINK -> out += link(node, depth, reference(node.child(MarkdownElementTypes.LINK_LABEL)))
                MarkdownElementTypes.SHORT_REFERENCE_LINK -> out += link(node, depth, reference(node.child(MarkdownElementTypes.LINK_LABEL)))
                MarkdownElementTypes.AUTOLINK -> {
                    val url = node.children.firstOrNull { it.type == MarkdownTokenTypes.AUTOLINK }?.let(::text) ?: text(node)
                    out += autolink(url.removePrefix("<").removeSuffix(">"))
                }
                GFMTokenTypes.GFM_AUTOLINK -> out += autolink(text(node))
                MarkdownElementTypes.IMAGE -> out += image(node)
                MarkdownTokenTypes.HTML_TAG -> Unit
                GFMTokenTypes.CHECK_BOX -> Unit
                MarkdownTokenTypes.ESCAPED_BACKTICKS -> out += Inline.Text(text(node).replace("\\`", "`"))
                else -> if (node.children.isEmpty()) {
                    out += Inline.Text(unescape(text(node)))
                } else {
                    node.children.forEach { inline(it, depth + 1, out) }
                }
            }
        }

        /** The children between the delimiters at both ends (`**`, `_`, `~~`, or `[` and `]`). */
        private fun inner(node: ASTNode, depth: Int, open: IElementType, close: IElementType = open): List<Inline> {
            val children = node.children
            val first = children.indexOfFirst { it.type != open }.takeIf { it >= 0 } ?: return emptyList()
            val last = children.indexOfLast { it.type != close }
            if (last < first) return emptyList()
            val out = mutableListOf<Inline>()
            for (child in children.subList(first, last + 1)) inline(child, depth + 1, out)
            return merge(out)
        }

        private fun codeSpan(node: ASTNode): String {
            val raw = node.children.dropWhile { it.type == MarkdownTokenTypes.BACKTICK }
                .dropLastWhile { it.type == MarkdownTokenTypes.BACKTICK }
                .joinToString("") { if (it.type == MarkdownTokenTypes.EOL) " " else text(it) }
            // CommonMark: one space on each side is stripped when both are there and it is not all spaces.
            return if (raw.length >= 2 && raw.startsWith(' ') && raw.endsWith(' ') && raw.isNotBlank()) raw.substring(1, raw.length - 1) else raw
        }

        private fun reference(label: ASTNode?): String? = label?.let { definitions[normalizeLabel(text(it))] }

        private fun link(node: ASTNode, depth: Int, destination: String?): Inline {
            val label = node.child(MarkdownElementTypes.LINK_TEXT) ?: node.child(MarkdownElementTypes.LINK_LABEL)
            val children = label?.let { inner(it, depth, MarkdownTokenTypes.LBRACKET, MarkdownTokenTypes.RBRACKET) } ?: emptyList()
            return Inline.Link(destination?.let { safeUrl(unescape(it).withHere()) }, children)
        }

        private fun autolink(url: String): Inline {
            val target = if (url.contains('@') && !url.contains(':')) "mailto:$url" else url
            val safe = safeUrl((if (SCHEME.containsMatchIn(target)) target else "https://$target").withHere())
            return Inline.Link(safe, listOf(Inline.Text(url)))
        }

        /** Remote images are not loaded: the image becomes a link to its address, labelled by its alt. */
        private fun image(node: ASTNode): Inline {
            val link = node.children.firstOrNull {
                it.type == MarkdownElementTypes.INLINE_LINK ||
                    it.type == MarkdownElementTypes.FULL_REFERENCE_LINK ||
                    it.type == MarkdownElementTypes.SHORT_REFERENCE_LINK
            } ?: return Inline.Text(text(node))
            val destination = when (link.type) {
                MarkdownElementTypes.INLINE_LINK -> link.child(MarkdownElementTypes.LINK_DESTINATION)?.let(::text)
                else -> reference(link.child(MarkdownElementTypes.LINK_LABEL))
            }?.let { unescape(it).withHere() }
            val alt = (link.child(MarkdownElementTypes.LINK_TEXT) ?: link.child(MarkdownElementTypes.LINK_LABEL))
                ?.let(::text)?.removePrefix("[")?.removeSuffix("]")?.let { unescape(it).withHere() }.orEmpty()
            val url = destination?.let(::safeUrl) ?: return Inline.Text(alt)
            return Inline.Link(url, listOf(Inline.Text(alt.ifEmpty { url })))
        }

        private fun trim(list: List<Inline>): List<Inline> {
            val withoutBreaks = list.dropWhile { it == Inline.LineBreak }.dropLastWhile { it == Inline.LineBreak }.toMutableList()
            (withoutBreaks.firstOrNull() as? Inline.Text)?.let { withoutBreaks[0] = Inline.Text(it.text.trimStart()) }
            (withoutBreaks.lastOrNull() as? Inline.Text)?.let { withoutBreaks[withoutBreaks.lastIndex] = Inline.Text(it.text.trimEnd()) }
            return withoutBreaks.filterNot { it is Inline.Text && it.text.isEmpty() }.flatMap(::split)
        }

        /** Adjacent text pieces become one, so the model stays small and easy to compare. */
        private fun merge(list: List<Inline>): List<Inline> {
            val out = mutableListOf<Inline>()
            for (item in list) {
                val previous = out.lastOrNull()
                if (item is Inline.Text && previous is Inline.Text) out[out.lastIndex] = Inline.Text(previous.text + item.text) else out += item
            }
            return out
        }
    }
}
