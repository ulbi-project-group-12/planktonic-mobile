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
 * [file] keeps those that may have something in Room for the next process; null: they end with the process.
 */
@Singleton
class ClosedChannels(private val file: SecretFile? = null) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(PreferencesSecretFile(context, "channels", file = "closed_channels"))

    /** On the disk, and what should be there. */
    private var written: Set<String> = file?.read()?.decodeToString()?.split('\n').orEmpty().filterTo(mutableSetOf()) { it.isNotEmpty() }
    private var stored = written
    private val idsState = MutableStateFlow(written)
    val ids: StateFlow<Set<String>> = idsState.asStateFlow()

    /** Those of [ids] that the server refused: they are asked about. */
    @Volatile
    var refused: Set<String> = written
        private set

    private val pressesFlow = MutableSharedFlow<String>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The reader asks to try again: `RealtimeSync` reads the channel. */
    val presses: SharedFlow<String> = pressesFlow

    fun retry(channelId: String) {
        pressesFlow.tryEmit(channelId)
    }

    /** By id in lower case, those that a press is asking about now. */
    val asking = MutableStateFlow<Set<String>>(emptySet())

    /** Under the lock of the ledger. [stored]: those of which something may be on the device in the next process. */
    @Synchronized
    internal fun set(ids: Set<String>, refused: Set<String>, stored: Set<String>) {
        this.refused = refused.toSet()
        if (idsState.value != ids) idsState.value = ids.toSet()
        this.stored = stored.toSet()
        write()
    }

    /** A write that failed is tried again with the next change, and by the loop that asks about these channels. */
    @Synchronized
    internal fun write() {
        if (written == stored) return
        if (file?.write(if (stored.isEmpty()) null else stored.joinToString("\n").toByteArray()) != false) written = stored
    }

    operator fun contains(channelId: String): Boolean = channelId.lowercase() in ids.value

    fun observe(channelId: String, lost: Flow<Boolean>): Flow<ChannelClosure> = combine(ids, lost) { ids, isLost ->
        if (channelId.lowercase() !in ids) ChannelClosure.OPEN else if (isLost) ChannelClosure.LOST else ChannelClosure.REFUSED
    }.distinctUntilChanged()
}
