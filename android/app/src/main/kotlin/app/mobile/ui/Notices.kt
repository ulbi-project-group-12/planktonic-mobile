package app.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * [body] with the [notices] of a sheet under it, above the button at the bottom of the sheet, which does not move when a text
 * comes. [rowHeight] and [rowText] are the least that stays in sight of the body: a row with one line of text in it. One line
 * of the notices goes before that.
 */
@Composable
internal fun BodyWithNotices(
    hasNotices: Boolean,
    modifier: Modifier,
    rowHeight: Dp,
    rowPadding: Dp,
    rowText: TextUnit,
    body: @Composable () -> Unit,
    notices: @Composable () -> Unit,
) = Layout(
    content = {
        Box { body() }
        Box { notices() }
    },
    modifier = modifier,
) { (body, notices), constraints ->
    val loose = constraints.copy(minHeight = 0)
    val room = constraints.maxHeight
    val oneRow = maxOf(rowHeight.roundToPx(), rowPadding.roundToPx() + rowText.roundToPx())
    val oneLine = if (hasNotices) 8.dp.roundToPx() + 20.sp.roundToPx() else 0
    val forNotices = maxOf(room - oneRow, oneLine).coerceIn(0, minOf(room, 240.dp.roundToPx()))
    val noticesPart = notices.measure(loose.copy(maxHeight = forNotices))
    val bodyPart = body.measure(loose.copy(maxHeight = room - noticesPart.height))
    layout(constraints.maxWidth, bodyPart.height + noticesPart.height) {
        bodyPart.placeRelative(0, 0)
        noticesPart.placeRelative(0, bodyPart.height)
    }
}

/**
 * Texts that scroll where there is no room for all of them, with an arrow at the edge while there is more below. They start
 * from the top again with each new [subject].
 */
@Composable
internal fun ScrollingNotices(vararg subject: Any?, content: @Composable () -> Unit) {
    val scroll = rememberScrollState()
    LaunchedEffect(*subject) { scroll.scrollTo(0) }
    Box(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(scroll).padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) { content() }
        // In the margin beside the text. The scrolling itself is told to a screen reader.
        if (scroll.canScrollForward) {
            Icon(
                painterResource(app.mobile.R.drawable.ic_arrow_drop_down),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.BottomEnd).testTag(MORE_BELOW),
            )
        }
    }
}

/** For tests: the arrow while the notices go on below. */
const val MORE_BELOW = "more_below"

/** Takes its room also while it is not [isShown]. */
@Composable
internal fun Notice(text: String, isShown: Boolean) {
    val semantics = if (isShown) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier.alpha(0f).clearAndSetSemantics {}
    Text(text, style = MaterialTheme.typography.bodyMedium, modifier = semantics)
}
