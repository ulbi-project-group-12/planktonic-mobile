package app.mobile.ui.feed

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.toMutableStateList
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * The channels whose composer holds typed text (UL-939). The text is the composer's own saved state, gone from the
 * composition while another screen covers the conversation; this is saved state too, of the signed-in shell.
 *
 * An open edit is the feed model's to tell. After the process ended, a new model has it only once it has read who is
 * signed in; [edits] (channel to [FeedViewModel.restorationId]) says until then that one was open.
 */
class ComposerDrafts(
    private val channels: SnapshotStateList<String> = mutableStateListOf(),
    private val edits: SnapshotStateMap<String, String> = mutableStateMapOf(),
) {
    fun note(channelId: String, typed: Boolean) {
        if (!typed) channels.remove(channelId) else if (channelId !in channels) channels.add(channelId)
    }

    fun noteEdit(channelId: String, open: Boolean, model: String) {
        if (open) edits[channelId] = model else edits.remove(channelId)
    }

    /** An edit was open under another model than [model]: it may not be restored yet. */
    fun editedBefore(channelId: String, model: String): Boolean = edits[channelId].let { it != null && it != model }

    /** The typed text only: an open edit lives in the feed's model. */
    fun clear() = channels.clear()

    operator fun contains(channelId: String): Boolean = channelId in channels

    companion object {
        val Saver = listSaver<ComposerDrafts, Any>(
            { listOf(ArrayList(it.channels), HashMap(it.edits)) },
            { saved ->
                @Suppress("UNCHECKED_CAST")
                ComposerDrafts(
                    (saved[0] as List<String>).toMutableStateList(),
                    mutableStateMapOf<String, String>().apply { putAll(saved[1] as Map<String, String>) },
                )
            },
        )
    }
}

val LocalComposerDrafts = staticCompositionLocalOf<ComposerDrafts?> { null }

@Composable
fun rememberComposerDrafts(): ComposerDrafts = rememberSaveable(saver = ComposerDrafts.Saver) { ComposerDrafts() }

/** Whether the composer of [channelId] has something a leave deletes besides files: text, or an open edit. */
@Composable
fun hasComposerDraft(channelId: String): Boolean {
    // The feed's own model, see [ChannelFeedRoute].
    val feed: FeedViewModel = viewModel(key = "feed:$channelId")
    val editing by feed.editing.collectAsStateWithLifecycle()
    // Given back after a send that failed, and not in the field yet.
    val givenBack by feed.unsentText.collectAsStateWithLifecycle()
    val drafts = LocalComposerDrafts.current
    return drafts?.contains(channelId) == true || drafts?.editedBefore(channelId, feed.restorationId) == true ||
        editing != null || givenBack != null
}
