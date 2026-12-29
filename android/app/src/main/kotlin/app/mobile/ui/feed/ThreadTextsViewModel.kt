package app.mobile.ui.feed

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.chats.draftKey
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import javax.inject.Inject

/**
 * The saved copy of the open edits in threads (UL-989), for a process that ends: they come back to the sign-in
 * that wrote them, whether or not their threads are opened. One for the signed-in shell, within the room of [SavedTexts].
 * Unsent replies and drafts are in Room ([Drafts]).
 */
@HiltViewModel
class ThreadTextsViewModel @Inject constructor(
    private val composers: ThreadComposers,
    private val savedTexts: SavedTexts,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private var slots = emptySet<String>()

    init {
        savedState.keys().filter { it.startsWith(PREFIX) }.forEach { key ->
            val texts = try {
                savedState.get<String>(key)?.let { Json.decodeFromString(ThreadTexts.serializer(), it) }
            } catch (_: IllegalArgumentException) {
                null
            }
            // Written again below, unless it is of another sign-in.
            savedState.remove<String>(key)
            texts?.let(composers::restore)
            if (texts?.draft != null) keepWaiting(texts.copy(edit = null, editName = null))
        }
        viewModelScope.launch { composers.texts.collect(::save) }
    }

    /** The draft that an older version had here, apart from the open edits: until the disk is read, see [Drafts.adopt]. */
    private fun keepWaiting(draft: ThreadTexts) {
        val key = PREFIX + "draft:" + draft.rootId
        viewModelScope.launch {
            composers.waitingDrafts.collect { waiting ->
                if (draftKey(draft.channelId, draft.rootId) in waiting) savedState[key] = Json.encodeToString(ThreadTexts.serializer(), draft)
                else savedState.remove<String>(key)
            }
        }
    }

    private fun save(all: Map<String, ThreadTexts>) {
        val now = all.mapKeys { PREFIX + it.key }
        (slots - now.keys).forEach { key ->
            savedTexts.remove(this to key)
            savedState.remove<String>(key)
        }
        slots = now.keys
        now.forEach { (key, texts) ->
            val text = Json.encodeToString(ThreadTexts.serializer(), texts)
            savedTexts.put(this to key, listOf(texts.edit?.text, texts.edit?.picks), text.length) { fits ->
                if (fits) savedState[key] = text else savedState.remove<String>(key)
            }
        }
    }

    override fun onCleared() {
        slots.forEach { savedTexts.remove(this to it) }
        super.onCleared()
    }

    private companion object {
        const val PREFIX = "thread:"
    }
}
