package app.mobile.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/** A message body rendered like the web's `<Markdown softBreaks>` (UL-517). */
@Composable
fun Markdown(source: String, modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.bodyMedium) {
    val blocks = remember(source) { MarkdownDocument.parse(source) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { BlockView(it, style) }
    }
}

@Composable
private fun BlockView(block: Block, style: TextStyle) {
    val colors = MaterialTheme.colorScheme
    when (block) {
        is Block.Paragraph -> InlineText(block.inlines, style)
        is Block.Heading -> InlineText(
            block.inlines,
            style.merge(if (block.level == 1) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall)
                .copy(fontWeight = FontWeight.Bold),
            Modifier.semantics { heading() },
        )
        is Block.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Column(Modifier.width(2.dp).fillMaxHeight().background(colors.outline)) {}
            Column(Modifier.padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                block.blocks.forEach { BlockView(it, style.copy(color = colors.onSurfaceVariant)) }
            }
        }
        is Block.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            block.items.forEachIndexed { index, item ->
                Row {
                    val marker = when {
                        item.checked == true -> "☑"
                        item.checked == false -> "☐"
                        block.ordered -> "${block.start + index}."
                        else -> "•"
                    }
                    Text(marker, style = style, modifier = Modifier.width(24.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { item.blocks.forEach { BlockView(it, style) } }
                }
            }
        }
        is Block.CodeBlock -> SelectionContainer {
            Text(
                block.text,
                style = style.copy(fontFamily = FontFamily.Monospace, fontSize = MaterialTheme.typography.bodySmall.fontSize),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 384.dp)
                    .background(colors.surfaceVariant, RoundedCornerShape(6.dp))
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp),
            )
        }
        Block.Rule -> HorizontalDivider(Modifier.padding(vertical = 6.dp))
        is Block.Table -> Column(Modifier.horizontalScroll(rememberScrollState())) {
            val all = listOf(block.header) + block.rows
            all.forEachIndexed { rowIndex, row ->
                Row(Modifier.height(IntrinsicSize.Min)) {
                    row.forEach { cell ->
                        val header = rowIndex == 0 && block.header.isNotEmpty()
                        InlineText(
                            cell,
                            if (header) style.copy(fontWeight = FontWeight.SemiBold) else style,
                            Modifier
                                .width(140.dp)
                                .fillMaxHeight()
                                .border(1.dp, colors.outlineVariant)
                                .background(if (header) colors.surfaceVariant else Color.Transparent)
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InlineText(inlines: List<Inline>, style: TextStyle, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val linkStyles = TextLinkStyles(SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline))
    val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace, background = colors.surfaceVariant)
    val text = remember(inlines, colors) { annotated(inlines, linkStyles, codeStyle) }
    Text(text, style = style, modifier = modifier)
}

/** The inline model as one styled string; links open in the browser (LinkAnnotation.Url). */
fun annotated(inlines: List<Inline>, linkStyles: TextLinkStyles?, codeStyle: SpanStyle): AnnotatedString = buildAnnotatedString {
    fun appendAll(list: List<Inline>) {
        for (inline in list) {
            when (inline) {
                is Inline.Text -> append(inline.text)
                Inline.LineBreak -> append('\n')
                is Inline.Code -> withStyle(codeStyle) { append(inline.text) }
                is Inline.Strong -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendAll(inline.children) }
                is Inline.Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendAll(inline.children) }
                is Inline.Strike -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { appendAll(inline.children) }
                is Inline.Link -> if (inline.url != null && !inline.url.startsWith("#")) {
                    withLink(LinkAnnotation.Url(inline.url, linkStyles)) { appendAll(inline.children) }
                } else {
                    appendAll(inline.children)
                }
            }
        }
    }
    appendAll(inlines)
}
