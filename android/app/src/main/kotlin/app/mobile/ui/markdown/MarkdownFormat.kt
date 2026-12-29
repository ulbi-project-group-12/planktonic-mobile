package app.mobile.ui.markdown

/** The four buttons of the formatting bar, as on the web. */
enum class MarkdownFormat { BOLD, LIST, LINK, CODE }

/** The selection is `[start, end)`, in the same UTF-16 offsets as the web's. */
data class FormattedText(val text: String, val start: Int, val end: Int)

/**
 * Applies [format] to the selection between [anchor] and [focus], in either order: the web's `applyMarkdownFormat`
 * (`markdown-format.ts`, UL-192, UL-469), rule for rule, so both write the same Markdown. Bold and inline code that sit
 * right around the selection are taken away again; a list, a link and a fence are not.
 */
fun applyMarkdownFormat(text: String, anchor: Int, focus: Int, format: MarkdownFormat): FormattedText {
    val start = minOf(anchor, focus).coerceIn(0, text.length)
    val end = maxOf(anchor, focus).coerceIn(0, text.length)
    val field = Selected(text, start, end)
    return when (format) {
        MarkdownFormat.BOLD -> field.unwrapBold() ?: field.wrapBold()
        MarkdownFormat.LIST -> field.list()
        MarkdownFormat.LINK -> field.link()
        MarkdownFormat.CODE -> if ('\n' in field.selected) field.fence() else field.unwrapCode() ?: field.wrapCode()
    }
}

private const val BOLD_MARKER = "**"

private class Selected(val text: String, val start: Int, val end: Int) {
    val before = text.substring(0, start)
    val selected = text.substring(start, end)
    val after = text.substring(end)

    fun unwrapBold(): FormattedText? {
        // Markers in inline code are literal text.
        val masked = maskCodeSpans(text)
        val opening = masked.substring(0, start)
        val closing = masked.substring(end)
        val width = BOLD_MARKER.length
        val isExact = opening.endsWith(BOLD_MARKER) && !opening.dropLast(width).endsWith('*') &&
            closing.startsWith(BOLD_MARKER) && !closing.drop(width).startsWith('*')
        return if (isExact && endsWithOpener(opening, '*', width)) without(width) else null
    }

    /** `** text**` is not bold: spaces at the edges stay outside the markers. */
    fun wrapBold(): FormattedText {
        val core = selected.trim(::isJsSpace)
        val lead = if (core.isEmpty()) 0 else selected.indexOfFirst { !isJsSpace(it) }
        val inner = core.ifEmpty { selected }
        val from = start + lead
        val at = from + BOLD_MARKER.length
        return FormattedText(text.replaceRange(from, from + inner.length, BOLD_MARKER + inner + BOLD_MARKER), at, at + inner.length)
    }

    fun link(): FormattedText {
        val caret = if (selected.isEmpty()) start + 1 else end + 3
        return FormattedText("$before[$selected]()$after", caret, caret)
    }

    /** Whole lines, however little of them is selected. */
    fun list(): FormattedText {
        val from = before.lastIndexOf('\n') + 1
        if (selected.isEmpty()) return FormattedText(text.replaceRange(from, from, "- "), start + 2, start + 2)
        val to = text.indexOf('\n', end - 1).let { if (it == -1) text.length else it }
        val lines = text.substring(from, to).split('\n')
        return FormattedText(text.replaceRange(from, to, lines.joinToString("\n") { "- $it" }), start + 2, end + 2 * lines.size)
    }

    /** Longer than any run of backticks inside, or one of those would close it. */
    fun fence(): FormattedText {
        val fence = "`".repeat(maxOf(3, longestRun(selected) + 1))
        val open = (if (before.isEmpty() || before.endsWith('\n')) "" else "\n") + fence + "\n"
        val close = (if (selected.endsWith('\n')) "" else "\n") + fence + if (after.isEmpty() || after.startsWith('\n')) "" else "\n"
        return FormattedText(before + open + selected + close + after, start + open.length, end + open.length)
    }

    /** The same run of backticks on both sides, that opens and closes one span, with the space [wrapCode] may have put inside. */
    fun unwrapCode(): FormattedText? {
        for (pad in listOf("", " ")) {
            if (!before.endsWith(pad) || !after.startsWith(pad)) continue
            val opening = before.dropLast(pad.length)
            val ticks = opening.length - opening.trimEnd('`').length
            if (ticks == 0 || leadingRun(after.drop(pad.length)) != ticks) continue
            if (endsWithOpener(opening, '`', ticks)) return without(ticks + pad.length)
        }
        return null
    }

    /** Spans that touch the selection are merged with it: their inner delimiters would show as code. */
    fun wrapCode(): FormattedText {
        val spans = codeSpans(text)
        val left = spans.firstOrNull { it.last + 1 == start }
        val right = spans.firstOrNull { it.first == end }
        val head = left?.let { spanContent(text.substring(it)) }.orEmpty()
        val tail = right?.let { spanContent(text.substring(it)) }.orEmpty()
        val code = head + selected + tail
        val marker = "`".repeat(longestRun(code) + 1)
        val pad = if (code.startsWith('`') || code.endsWith('`') || hasStrippedSpaces(code)) " " else ""
        val from = left?.first ?: start
        val to = right?.let { it.last + 1 } ?: end
        val at = from + marker.length + pad.length + head.length
        return FormattedText(text.replaceRange(from, to, marker + pad + code + pad + marker), at, at + selected.length)
    }

    private fun without(width: Int) = FormattedText(before.dropLast(width) + selected + after.drop(width), start - width, end - width)
}

/**
 * Whether the run of [width] times [char] that ends [before] opens a span and does not close an earlier one: spans do not
 * cross a blank line, so an odd count of such runs in the paragraph means that the last is open.
 */
private fun endsWithOpener(before: String, char: Char, width: Int): Boolean {
    val paragraph = before.substring(before.lastIndexOf("\n\n") + 1)
    return runs(paragraph, char).count { it.last - it.first + 1 == width } % 2 == 1
}

private fun runs(text: String, char: Char): List<IntRange> = Regex("${Regex.escape("$char")}+").findAll(text).map { it.range }.toList()

private fun longestRun(text: String): Int = runs(text, '`').maxOfOrNull { it.last - it.first + 1 } ?: 0

private fun leadingRun(text: String): Int = text.length - text.trimStart('`').length

/** Inline code with its delimiters: a run of backticks opens a span only when a later one of the same length closes it (CommonMark). */
private fun codeSpans(text: String): List<IntRange> {
    val runs = runs(text, '`')
    val spans = mutableListOf<IntRange>()
    var i = 0
    while (i < runs.size) {
        val open = runs[i]
        val closeAt = (i + 1 until runs.size).firstOrNull { runs[it].last - runs[it].first == open.last - open.first }
        if (closeAt == null || "\n\n" in text.substring(open.first, runs[closeAt].first)) {
            i += 1
        } else {
            spans += open.first..runs[closeAt].last
            i = closeAt + 1
        }
    }
    return spans
}

private fun maskCodeSpans(text: String): String =
    text.toCharArray().also { masked -> codeSpans(text).forEach { masked.fill(' ', it.first, it.last + 1) } }.concatToString()

/** A reader takes one space from each side of such code. */
private fun hasStrippedSpaces(code: String) = code.startsWith(' ') && code.endsWith(' ') && code.any { it != ' ' }

private fun spanContent(span: String): String {
    val inner = leadingRun(span).let { span.substring(it, span.length - it) }
    return if (hasStrippedSpaces(inner)) inner.substring(1, inner.length - 1) else inner
}

/** What `trim()` of JavaScript takes, which is not quite [Char.isWhitespace]. */
private fun isJsSpace(char: Char): Boolean =
    char in '\t'..'\r' || char == '\uFEFF' || char.category in setOf(CharCategory.SPACE_SEPARATOR, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)
