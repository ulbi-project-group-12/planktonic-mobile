package app.mobile.chats

import android.content.Context
import app.mobile.auth.PreferencesSecretFile
import app.mobile.auth.SecretFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject
import javax.inject.Singleton

/** Whether a channel may show. */
enum class ChannelClosure {
    OPEN,

    /** The server refused it, and that may pass: the reader can try again. */
    REFUSED,

    /** It was removed from the device, and no list has it since: the loss is certain. */
    LOST,
}

/**
 * The channels of which nothing shows (UL-1055), by id in lower case: the server refused the reader, or they were removed. Each opens
 * again with a read of its messages that was asked for after that, see [ReactionLedger], the only one that changes this.
 *
 * [file] keeps the refused ones for the next process, which has their messages in Room; null: they end with the process.
 */
@Singleton
class ClosedChannels(private val file: SecretFile? = null) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(PreferencesSecretFile(context, "channels", file = "closed_channels"))

    /** On the disk. */
    private var written: Set<String> = file?.read()?.decodeToString()?.split('\n').orEmpty().filterTo(mutableSetOf()) { it.isNotEmpty() }
    private val idsState = MutableStateFlow(written)
    val ids: StateFlow<Set<String>> = idsState.asStateFlow()

    /** Those of [ids] that the server refused: something of them may be on the device. */
    @Volatile
    var refused: Set<String> = written
        private set

    private val pressesFlow = MutableSharedFlow<String>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The reader asks to try again where no feed is at hand: `RealtimeSync` reads the channel. */
    val presses: SharedFlow<String> = pressesFlow

    fun retry(channelId: String) {
        pressesFlow.tryEmit(channelId)
    }

    /** Under the lock of the ledger. */
    internal fun set(ids: Set<String>, refused: Set<String>) {
        this.refused = refused.toSet()
        if (idsState.value != ids) idsState.value = ids.toSet()
        if (written == refused) return
        // One that fails is tried again with the next change.
        if (file?.write(if (refused.isEmpty()) null else refused.joinToString("\n").toByteArray()) != false) written = refused.toSet()
    }

    operator fun contains(channelId: String): Boolean = channelId.lowercase() in ids.value

    fun observe(channelId: String, lost: Flow<Boolean>): Flow<ChannelClosure> = combine(ids, lost) { ids, isLost ->
        if (channelId.lowercase() !in ids) ChannelClosure.OPEN else if (isLost) ChannelClosure.LOST else ChannelClosure.REFUSED
    }.distinctUntilChanged()
}
