package app.mobile.ui.feed

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.chats.REACTION_EMOJIS
import app.mobile.chats.has
import app.mobile.data.local.Reaction

/** The chips under a message (UL-602); where nobody can react they are labels. [onAdd] opens the picker. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReactionChips(item: FeedItem, onReact: (String) -> Unit, onAdd: () -> Unit) {
    if (item.reactions.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        for (chip in item.reactions) ReactionChip(chip, if (item.canReact) ({ onReact(chip.emoji) }) else null)
        if (item.canReact) {
            Surface(onClick = onAdd, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Icon(
                    painterResource(R.drawable.ic_add_reaction),
                    contentDescription = stringResource(R.string.feed_add_reaction),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp).size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun ReactionChip(chip: Reaction, onClick: (() -> Unit)?) {
    val count = pluralStringResource(R.plurals.feed_reaction_count, chip.count, chip.count)
    val label = stringResource(
        when {
            onClick == null -> if (chip.mine) R.string.feed_reaction_mine_label else R.string.feed_reaction_label
            else -> if (chip.mine) R.string.feed_reaction_mine else R.string.feed_reaction
        },
        chip.emoji,
        count,
    )
    val colors = MaterialTheme.colorScheme
    val color = if (chip.mine) colors.primaryContainer else colors.surfaceContainerHigh
    // Not by the color alone.
    val border = if (chip.mine) BorderStroke(1.dp, colors.primary) else null
    val content = @Composable {
        Text(
            "${chip.emoji} ${chip.count}",
            style = MaterialTheme.typography.labelLarge,
            color = if (chip.mine) colors.onPrimaryContainer else colors.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp).clearAndSetSemantics { contentDescription = label },
        )
    }
    if (onClick == null) {
        Surface(shape = MaterialTheme.shapes.large, color = color, border = border, content = content)
    } else {
        Surface(selected = chip.mine, onClick = onClick, shape = MaterialTheme.shapes.large, color = color, border = border, content = content)
    }
}

/** It takes the window's focus, so nothing counts as read behind it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReactionPickerSheet(item: FeedItem, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) { ReactionPicker(item.reactions, onPick) }
}

@Composable
internal fun ReactionPicker(chips: List<Reaction>, onPick: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
        Text(
            stringResource(R.string.feed_add_reaction),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp).semantics { heading() },
        )
        for (row in REACTION_EMOJIS.chunked(PICKER_COLUMNS)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (emoji in row) {
                    val label = stringResource(R.string.feed_react_with, emoji)
                    val isMine = chips.has(emoji)
                    Surface(
                        selected = isMine,
                        onClick = { onPick(emoji) },
                        shape = MaterialTheme.shapes.large,
                        color = if (isMine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.weight(1f).padding(vertical = 4.dp),
                    ) {
                        Box(Modifier.heightIn(min = 56.dp), contentAlignment = Alignment.Center) {
                            Text(emoji, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.clearAndSetSemantics { contentDescription = label })
                        }
                    }
                }
            }
        }
    }
}

private const val PICKER_COLUMNS = 4
