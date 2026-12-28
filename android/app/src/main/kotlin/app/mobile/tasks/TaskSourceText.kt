package app.mobile.tasks

/** What "Create task" on a message starts with: the web's `taskDraftFromMessage` (`create-task-from-message/model/source-text.ts`). */
fun taskDraftFromMessage(body: String): Pair<String, String> {
    val line = body.split('\n').firstOrNull { it.isNotBlank() }.orEmpty()
    return stripMarkdown(line).cut(NewTaskController.TITLE_MAX) to body.cut(NewTaskController.DESCRIPTION_MAX)
}

/** One line without the marks of Markdown (`strip-markdown.ts`). What a code span holds stays as it is. */
internal fun stripMarkdown(line: String): String {
    val spans = mutableListOf<String>()
    val text = CODE.replace(line) {
        spans += it.groupValues[2]
        "$HELD${spans.lastIndex}$HELD"
    }
        .replace(STARS) { it.groupValues[2] }
        .replace(UNDERSCORES) { it.groupValues[2] }
        .replace(STRIKE) { it.groupValues[1] }
        .replace(LINK) { it.groupValues[1] }
        .replace(LEADING, "")
        .trim()
    return HELD_SPAN.replace(text) { found -> found.groupValues[1].toIntOrNull()?.let(spans::getOrNull).orEmpty() }
}

private const val HELD = '\uFFFF'
private val CODE = Regex("(`+)([\\s\\S]*?)\\1(?!`)")
private val STARS = Regex("(\\*{1,3})(\\S(?:.*?\\S)?|\\S)\\1")

/** `\w` of JavaScript is ASCII only. */
private val UNDERSCORES = Regex("(?<![A-Za-z0-9_\uFFFF])(_{1,3})(\\S(?:.*?\\S)?|\\S)\\1(?![A-Za-z0-9_\uFFFF])")
private val STRIKE = Regex("~~(.*?)~~")
private val LINK = Regex("!?\\[([^\\]]*)\\]\\([^)]*\\)")
private val LEADING = Regex("^\\s{0,3}(#{1,6}|>|[-+*]|\\d+\\.)\\s+")
private val HELD_SPAN = Regex("\uFFFF([0-9]+)\uFFFF")

/** At most [limit] UTF-16 units, as the server counts, and no half of a character. */
private fun String.cut(limit: Int): String =
    take(limit).let { if (it.length < length && it.last().isHighSurrogate()) it.dropLast(1) else it }
