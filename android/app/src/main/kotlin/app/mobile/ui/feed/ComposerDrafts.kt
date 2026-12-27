package app.mobile.ui.feed

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * The channels whose composer had an edit open (UL-939), in the saved state of the signed-in shell. The draft and the
 * edit are the feed model's to tell; but after the process ended, a new model has the edit only once it has read who is
 * signed in; [edits] (channel to [FeedViewModel.restorationId]) says until then that one was open.
 */
class ComposerDrafts(private val edits: SnapshotStateMap<String, String> = mutableStateMapOf()) {
    fun noteEdit(channelId: String, open: Boolean, model: String) {
        if (open) edits[channelId] = model else edits.remove(channelId)
    }

    /** An edit was open under another model than [model]: it may not be restored yet. */
    fun editedBefore(channelId: String, model: String): Boolean = edits[channelId].let { it != null && it != model }

    companion object {
        val Saver = Saver<ComposerDrafts, HashMap<String, String>>(
            { HashMap(it.edits) },
            { saved -> ComposerDrafts(mutableStateMapOf<String, String>().apply { putAll(saved) }) },
        )
    }
}

val LocalComposerDrafts = staticCompositionLocalOf<ComposerDrafts?> { null }

@Composable
fun rememberComposerDrafts(): ComposerDrafts = rememberSaveable(saver = ComposerDrafts.Saver) { ComposerDrafts() }

/** What the composer of [channelId] has that a leave deletes besides files, each by a name of its own: a draft, an open edit. */
@Composable
fun composerTexts(channelId: String): Set<String> {
    // The feed's own model, see [ChannelFeedRoute].
    val feed: FeedViewModel = viewModel(key = "feed:$channelId")
    val editing by feed.editing.collectAsStateWithLifecycle()
    val drafts = LocalComposerDrafts.current
    val edit = editing
    return setOfNotNull(
        "draft".takeIf { feed.composer(channelId).draft.text.isNotBlank() },
        when {
            edit != null -> "edit ${edit.token}"
            // The same one, a moment before it is restored.
            drafts?.editedBefore(channelId, feed.restorationId) == true -> "edit"
            else -> null
        },
    )
}
