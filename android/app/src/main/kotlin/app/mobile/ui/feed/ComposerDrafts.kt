package app.mobile.ui.feed

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.toMutableStateList
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * The channels whose composer holds typed text (UL-939). The text is the composer's own saved state, gone from the
 * composition while another screen covers the conversation; this is saved state too, of the signed-in shell.
 */
class ComposerDrafts(private val channels: SnapshotStateList<String> = mutableStateListOf()) {
    fun note(channelId: String, typed: Boolean) {
        if (!typed) channels.remove(channelId) else if (channelId !in channels) channels.add(channelId)
    }

    fun clear() = channels.clear()

    operator fun contains(channelId: String): Boolean = channelId in channels

    companion object {
        val Saver = listSaver<ComposerDrafts, String>({ it.channels.toList() }, { ComposerDrafts(it.toMutableStateList()) })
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
    return LocalComposerDrafts.current?.contains(channelId) == true || editing != null || givenBack != null
}
