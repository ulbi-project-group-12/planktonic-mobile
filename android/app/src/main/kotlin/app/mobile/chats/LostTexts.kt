package app.mobile.chats

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/** What the user pressed Send or Save on in this process, and what went with a channel they lost before the server had it. */
data class LostText(
    /** The `clientMsgId`, or the name of an edit. */
    val key: String,
    val channelId: String,
    /** Null in the channel itself. */
    val rootId: String?,
    val signIn: Int,
    /** As it was typed; blank when there were only files. */
    val text: String,
    val hasFiles: Boolean = false,
    val isEdit: Boolean = false,
)

/**
 * Those texts, until the user closes the notice about them (UL-1055): the loss deletes them (UL-889), and nobody else would say
 * so. In memory only, and for the sign-in that wrote them.
 */
@Singleton
class LostTexts @Inject constructor() {
    private val state = MutableStateFlow<List<LostText>>(emptyList())
    val all: StateFlow<List<LostText>> = state.asStateFlow()

    fun of(signIns: Flow<Int?>): Flow<List<LostText>> = combine(state, signIns) { all, signIn -> all.filter { it.signIn == signIn } }.distinctUntilChanged()

    fun add(texts: List<LostText>) {
        val keys = texts.mapTo(mutableSetOf()) { it.key }
        state.update { all -> all.filterNot { it.key in keys } + texts }
    }

    /** The user has read of them, or the server has them after all. */
    fun close(keys: Collection<String>) = state.update { all -> all.filterNot { it.key in keys } }

    fun clear() {
        state.value = emptyList()
    }
}
