package app.mobile.ui.markdown

import app.mobile.chats.HERE_PICK_ID

/** [body] as it is read out: the words of the Markdown without its signs, on one line, mentions as names. */
fun plainText(body: String, mentions: MentionNames): String =
    MarkdownDocument.parse(body).joinToString(" ") { it.words(mentions) }.replace(Regex("\\s+"), " ").trim()

private fun Block.words(mentions: MentionNames): String = when (this) {
    is Block.Paragraph -> inlines.words(mentions)
    is Block.Heading -> inlines.words(mentions)
    is Block.Quote -> blocks.joinToString(" ") { it.words(mentions) }
    is Block.ListBlock -> items.joinToString(" ") { item -> item.blocks.joinToString(" ") { it.words(mentions) } }
    is Block.CodeBlock -> text
    Block.Rule -> ""
    is Block.Table -> (listOf(header) + rows).joinToString(" ") { row -> row.joinToString(" ") { it.words(mentions) } }
}

private fun List<Inline>.words(mentions: MentionNames): String = joinToString("") {
    when (it) {
        is Inline.Text -> it.text
        is Inline.Strong -> it.children.words(mentions)
        is Inline.Emphasis -> it.children.words(mentions)
        is Inline.Strike -> it.children.words(mentions)
        is Inline.Code -> it.text
        is Inline.Link -> it.children.words(mentions)
        Inline.LineBreak -> " "
        is Inline.Mention -> "@" + mentions.nameOf(it.userId)
        Inline.Here -> "@$HERE_PICK_ID"
    }
}
