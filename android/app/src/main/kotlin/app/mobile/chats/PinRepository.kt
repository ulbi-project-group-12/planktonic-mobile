package app.mobile.chats

import app.mobile.api.apis.PinsApi
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.PinsList200ResponsePinsInner
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.data.local.MessageEntity
import app.mobile.di.ApplicationScope
import app.mobile.files.UploadApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import retrofit2.HttpException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** A pinned message (UL-604). */
data class ChannelPin(
    val message: MessageEntity,
    /** Epoch milliseconds. */
    val pinnedAt: Long,
) {
    val messageId: String get() = message.id.orEmpty()
}

/** The pins of the channel on screen. */
data class PinsState(
    val channelId: String,
    /** The newest pin first; null until a read succeeds, and again after a refusal. */
    val pins: List<ChannelPin>? = null,
    val loading: Boolean = false,
    /** The last read failed: [pins] may be out of date. */
    val failed: Boolean = false,
    /** The messages whose pin or unpin has no answer yet. */
    val changing: Set<String> = emptySet(),
)

/** Why a pin or an unpin did not go through, for whoever has [channelId] open. */
data class PinNotice(val channelId: String, val kind: Kind) {
    enum class Kind {
        PIN_FAILED,
        UNPIN_FAILED,

        /** Nobody can pin there: archived meanwhile. */
        FORBIDDEN,
        MESSAGE_GONE,

        /** The answer was lost, and the list could not be read either. */
        UNCLEAR,
    }
}

/** With [pin] and no other copy of its message; the server's order is the newest pin first. */
fun List<ChannelPin>.withPin(pin: ChannelPin): List<ChannelPin> {
    val others = withoutPin(pin.messageId)
    val place = others.indexOfFirst { it.pinnedAt <= pin.pinnedAt }.takeIf { it >= 0 } ?: others.size
    return others.take(place) + pin + others.drop(place)
}

fun List<ChannelPin>.withoutPin(messageId: String): List<ChannelPin> = filterNot { it.messageId == messageId }

/**
 * The pins of the channel on screen (UL-604), in memory only; the rules are those of `ChannelPins.swift`. An event
 * changes a loaded list at once, and then the list is read again, since events may come out of order.
 *
 * One read is out at a time and at most one follows it, so a burst of events is no burst of requests. What was heard
 * after a read was asked for ([heard], [copies]) is laid over its answer. The order in which things were asked for
 * decides, by the moments of [ReactionLedger], which the feed's own reads share. After a 403 or 404 nothing shows until
 * a read asked for later succeeds. No read is repeated by itself but the ones in [recovered] and [readAfterRefusal].
 */
@Singleton
class PinRepository @Inject constructor(
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val pinsApi: SessionApi<PinsApi>,
    private val signIns: SignIns,
    @ApplicationScope private val scope: CoroutineScope,
) : SignOutHook {
    private class Reading(val at: Long)

    /** The last word on whether a message is pinned; [pin] is null when it is not. */
    private class Heard(val at: Long, val pin: ChannelPin?)

    private class Write(val channelId: String, val messageId: String, val on: Boolean, val at: Long, val removals: Int, val visit: Int) {
        /** An event says what was asked for, so the row waits no more. It may be of somebody else's: a lost answer is still told. */
        var isDone = false

        /** When its answer was lost: a read asked for later tells what became of it. */
        var lostAt: Long? = null
    }

    private val ledger = messages.reactions

    private val stateFlow = MutableStateFlow<PinsState?>(null)

    /** Null without a channel. */
    val state: StateFlow<PinsState?> = stateFlow.asStateFlow()

    private val noticesFlow = MutableSharedFlow<PinNotice>(extraBufferCapacity = 16)
    val notices: SharedFlow<PinNotice> = noticesFlow

    private val lock = Any()

    // All below under [lock].
    private var channelId: String? = null
    private var signIn = 0

    /** Grows when another channel or sign-in begins here, and with a removal: what was asked before concerns nothing here. */
    private var visit = 0
    private var removals = 0
    private var watcher: Job? = null

    /** The channels whose feed is on screen, the last one to come at the end: during a transition there are two. */
    private val onScreen = LinkedHashSet<String>()

    /** [channelId] is one of them; without a feed nothing is read. */
    private var isShown = false
    private var isLive = false
    private var slug: String? = null

    private var reading: Reading? = null

    /** One more read once [reading] has ended, or the [pauses] are over. */
    private var isWanted = false

    /** The server has asked for them (429); each is kept to its end. */
    private val pauses = mutableSetOf<Job>()

    /** When the read that brought the list was asked for, and the last request that the server answered in full. */
    private var listAt = 0L
    private var answeredAt = 0L

    /** Refused, and since when; the reads made because the channel can be read all the same. */
    private var isRefused = false
    private var triesAfterRefusal = 0
    private var isRemoved = false

    /** When the server was found to answer again on this connection, see [recovered]. */
    private var recoveredAt = 0L

    /** What was heard, for the answers that are older. The newest [HEARD_LIMIT] are enough. */
    private val heard = LinkedHashMap<String, Heard>()
    private val copies = LinkedHashMap<String, MessageEntity>()
    private val writes = mutableMapOf<String, Write>()

    init {
        scope.launch { messages.answers.collect(::applyCopy) }
        scope.launch {
            conversations.storedLists.collect { listed ->
                synchronized(lock) { if (isRemoved && listed.any { it.equals(channelId, ignoreCase = true) }) want() }
            }
        }
    }

    // The screen.

    /** A feed of the channel came on screen. */
    fun open(channelId: String): Unit = synchronized(lock) {
        val id = channelId.lowercase()
        onScreen -= id
        onScreen += id
        val current = signIns.current ?: return
        // A sign-out has forgotten the channel.
        if (this.channelId != id) {
            forget()
            this.channelId = id
            signIn = current
            removals = messages.removals(id)
            stateFlow.value = PinsState(id)
            watcher = watch(id)
        } else if (isShown) {
            return
        }
        isShown = true
        ask()
    }

    /**
     * The last feed of the channel left the screen. What is known stays, and events go on changing it. A feed below
     * that never left, after a quick way there and back, does not say again that it is shown: its channel is back.
     */
    fun close(channelId: String): Unit = synchronized(lock) {
        val id = channelId.lowercase()
        onScreen -= id
        if (id != this.channelId) return
        isShown = false
        onScreen.lastOrNull()?.let(::open)
    }

    /** The reader asks: the list was opened, or its read had failed. */
    fun reload(channelId: String): Unit = synchronized(lock) {
        if (channelId.lowercase() == this.channelId && reading == null) ask()
    }

    /** Under [lock]: a new reason to believe that the server answers. */
    private fun ask() {
        triesAfterRefusal = 0
        want()
    }

    /** What anybody hears of the channel counts for its pins. */
    private fun watch(channelId: String): Job = scope.launch {
        combine(ledger.changes, messages.observeRemovals(channelId)) { _, _ -> }.collect {
            synchronized(lock) { if (channelId == this@PinRepository.channelId) checkChannel() }
        }
    }

    /** Under [lock]: whether the channel was removed since the last look. Then nothing of it stays. */
    private fun noteRemoval(): Boolean {
        val now = messages.removals(channelId ?: return false)
        if (now == removals) return false
        removals = now
        empty()
        isRemoved = true
        return true
    }

    /** Under [lock]. Also before an answer is taken: the [watcher] may not have run yet. */
    private fun checkChannel() {
        val id = channelId ?: return
        if (noteRemoval()) return
        // A refusal is as old as its answer. It counts also when the channel was read since: the pins were not.
        if (stateFlow.value?.pins != null && ledger.refusedAt(id) > listAt) refuse()
        readAfterRefusal()
    }

    /** Under [lock]. */
    private fun refuse() {
        isRefused = true
        show { it.copy(pins = null, failed = true) }
    }

    /** Under [lock]: refused, but the channel can be read. */
    private fun readAfterRefusal() {
        val id = channelId ?: return
        if (!isRefused || reading != null || ledger.isRefused(id) || triesAfterRefusal >= REFUSED_TRIES) return
        triesAfterRefusal += 1
        want()
    }

    // The connection, from its one owner.

    /** The workspace on screen. */
    fun openWorkspace(slug: String?): Unit = synchronized(lock) { this.slug = slug }

    /** The catch-up of a connect is over. Events were missed before it, so an answer asked for earlier may lack them. */
    fun connected(): Unit = synchronized(lock) {
        isLive = true
        recoveredAt = 0
        reading = null
        ask()
    }

    fun disconnected(): Unit = synchronized(lock) {
        isLive = false
        recoveredAt = 0
    }

    /**
     * The server answers again for the workspace [slug], which the connect found failing: what failed here is read once
     * more, also a read that is still out.
     */
    fun recovered(slug: String): Unit = synchronized(lock) {
        if (!isLive || slug != this.slug || isRefused || isRemoved) return
        if (reading != null) recoveredAt = ledger.nextMoment() else if (stateFlow.value?.failed == true) want()
    }

    // Reading.

    /** Under [lock]. The [watcher] may not have run yet, and what is asked for now is asked for after the removal. */
    private fun want() {
        noteRemoval()
        if (!isShown) return
        if (reading == null && pauses.isEmpty()) return read()
        isWanted = true
        show { it }
    }

    /** Under [lock]. */
    private fun read() {
        val id = channelId ?: return
        isWanted = false
        isRefused = false
        isRemoved = false
        val next = Reading(ledger.nextMoment())
        reading = next
        show { it }
        val signIn = signIn
        scope.launch {
            val failure = try {
                signIns.bound(signIn) { land(next, pinsApi { pinsList(UUID.fromString(id)) }.pins) }
                return@launch
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                error
            }
            fail(id, signIn, next, failure)
        }
    }

    /** Under [lock]: whether the answer to [reading] still concerns anybody. */
    private fun isCurrent(reading: Reading): Boolean {
        checkChannel()
        return this.reading === reading
    }

    private fun land(reading: Reading, answer: List<PinsList200ResponsePinsInner>): Unit = synchronized(lock) {
        if (!isCurrent(reading)) return
        val id = channelId ?: return
        this.reading = null
        if (ledger.refusedAt(id) > reading.at) {
            // The channel was refused since; it may be readable again by now.
            refuse()
            readAfterRefusal()
        } else {
            var pins = answer.mapNotNull(::pinOf).mapNotNull { it.withNewest(copies[it.messageId]) }
            for ((messageId, news) in heard) {
                if (news.at <= reading.at) continue
                val pin = news.pin?.withNewest(pins.copyOf(messageId))?.withNewest(copies[messageId])
                pins = if (pin == null) pins.withoutPin(messageId) else pins.withPin(pin)
            }
            listAt = reading.at
            answeredAt = maxOf(answeredAt, reading.at)
            triesAfterRefusal = 0
            show { it.copy(pins = pins, failed = false) }
        }
        settleLost(reading)
        if (isWanted) want()
    }

    private suspend fun fail(channelId: String, signIn: Int, reading: Reading, error: Exception) {
        val answer = (error as? HttpException)?.let(UploadApiException::of)
        val isRefusal = answer?.status in REFUSALS
        val isNews = synchronized(lock) {
            val isCurrent = isCurrent(reading)
            hold(answer, signIn)
            if (!isCurrent) return
            this.reading = null
            val isOutdated = answeredAt > reading.at
            if (isRefusal && !isOutdated) refuse() else show { it.copy(failed = true) }
            settleLost(reading)
            if (isWanted || (!isRefusal && recoveredAt > reading.at)) want()
            isRefusal && !isOutdated
        }
        if (isNews) noteRefused(channelId, signIn, reading.at)
    }

    /** The rest of the channel hears it: its feed hides what a refusal hides, and its own read decides. The [watcher] hears of both. */
    private suspend fun noteRefused(channelId: String, signIn: Int, askedAt: Long) {
        signIns.boundOr(Unit, signIn) {
            if (messages.noteRefused(channelId, askedAt)) {
                try {
                    messages.refreshLatest(channelId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Under [lock]: after a 429, of a list or of a write, no list is asked for before the server's time, whatever the
     * channel. A write is not held back: the reader has pressed and is owed an answer now, also when that is another
     * 429, while one kept for later would pin a message for everybody long after the press. It is never repeated.
     */
    private fun hold(answer: UploadApiException?, signIn: Int) {
        if (answer?.status != 429 || signIn != signIns.current) return
        val pause = scope.launch(start = CoroutineStart.LAZY) {
            delay(answer.retryAfterMs ?: DEFAULT_PAUSE_MS)
            synchronized(lock) {
                pauses -= coroutineContext.job
                checkChannel()
                if (isWanted) want()
            }
        }
        pauses += pause
        pause.start()
        // The read that would tell is far off now, unless it is out already.
        for (write in writes.values.filter { write -> write.lostAt.let { it != null && it > (reading?.at ?: 0) } }) {
            end(write)
            tell(write, PinNotice.Kind.UNCLEAR)
        }
    }

    // Events. They come one at a time, and none waits for a read.

    /** `pin:added`. */
    fun applyAdded(wire: PinsList200ResponsePinsInner) {
        val pin = pinOf(wire)
        synchronized(lock) {
            if (wire.channelId.toString() != channelId) return
            checkChannel()
            if (pin != null) hear(pin.messageId, pin, isEvent = true)
            want()
        }
    }

    /** `pin:removed`. */
    fun applyRemoved(channelId: String, messageId: String): Unit = synchronized(lock) {
        if (channelId.lowercase() != this.channelId) return
        checkChannel()
        hear(messageId.lowercase(), null, isEvent = true)
        want()
    }

    /** `message:updated` and `message:deleted`. */
    fun applyMessage(wire: MessagesList200ResponseMessagesInner) {
        if (wire.seq.toLongOrNull() != null) applyCopy(messages.entityFromWire(wire))
    }

    /** A copy of a message, whatever brought it. The server says nothing more of the pin of a deleted one. */
    private fun applyCopy(row: MessageEntity) {
        val messageId = row.id?.lowercase() ?: return
        synchronized(lock) {
            if (row.channelId.lowercase() != channelId) return
            checkChannel()
            if (copies[messageId].let { it == null || !MessageRepository.isStaleCopy(it, row) }) copies.putBounded(messageId, row)
            val pins = stateFlow.value?.pins ?: return
            if (pins.none { it.messageId == messageId }) return
            if (row.deleted) {
                show { it.copy(pins = pins.withoutPin(messageId)) }
                want()
            } else {
                show { it.copy(pins = pins.mapNotNull { pin -> if (pin.messageId == messageId) pin.withNewest(row) else pin }) }
            }
        }
    }

    /** Under [lock]. Only a list that was loaded is changed: a part of one would look like all of it. */
    private fun hear(messageId: String, pin: ChannelPin?, isEvent: Boolean) {
        if (isEvent) writes[messageId]?.let { if (it.on == (pin != null)) it.isDone = true }
        // The event may have an older text than the list, and it is laid over the next answer too.
        val newest = pin?.withNewest(stateFlow.value?.pins?.copyOf(messageId))?.withNewest(copies[messageId])
        heard.putBounded(messageId, Heard(ledger.nextMoment(), newest))
        show { it.copy(pins = if (newest == null) it.pins?.withoutPin(messageId) else it.pins?.withPin(newest)) }
    }

    private fun List<ChannelPin>.copyOf(messageId: String): MessageEntity? = firstOrNull { it.messageId == messageId }?.message

    /** Null for a row that the feed could not show or open. */
    private fun pinOf(wire: PinsList200ResponsePinsInner): ChannelPin? {
        if (wire.message.seq.toLongOrNull() == null) return null
        val message = messages.entityFromWire(wire.message)
        return ChannelPin(message, wire.pinnedAt.toInstant().toEpochMilli()).takeUnless { message.deleted }
    }

    /** With [copy] if that is the newer one; null when that one is deleted, which is final. */
    private fun ChannelPin.withNewest(copy: MessageEntity?): ChannelPin? = when {
        copy == null -> this
        copy.deleted -> null
        MessageRepository.isStaleCopy(message, copy) -> this
        else -> copy(message = copy.copy(forwardedJson = copy.forwardedJson ?: message.forwardedJson))
    }

    // Writing. Neither is shown before the server has answered: everybody in the channel sees a pin.

    fun pin(channelId: String, messageId: String) = write(channelId.lowercase(), messageId.lowercase(), on = true)

    fun unpin(channelId: String, messageId: String) = write(channelId.lowercase(), messageId.lowercase(), on = false)

    /** In the application's scope: it goes through also when the feed is left. */
    private fun write(channelId: String, messageId: String, on: Boolean) {
        val current = signIns.current ?: return
        val write = synchronized(lock) {
            writes[messageId]?.let { if (it.on == on && !it.isDone) return }
            Write(channelId, messageId, on, ledger.nextMoment(), messages.removals(channelId), visit).also {
                writes[messageId] = it
                show { state -> state }
            }
        }
        scope.launch {
            val channel = UUID.fromString(channelId)
            val message = UUID.fromString(messageId)
            val failure = try {
                signIns.bound(current) {
                    val pin = pinsApi { if (on) pinsPin(channel, message) else null.also { pinsUnpin(channel, message) } }
                    done(write, pin)
                }
                return@launch
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                error
            }
            if (failure is SignInChangedException) end(write) else fail(write, current, failure)
        }
    }

    /** Under [lock]: the write concerns the list that is here. */
    private fun isHere(write: Write): Boolean = write.visit == visit && write.channelId == channelId

    private fun end(write: Write): Unit = synchronized(lock) {
        writes.remove(write.messageId, write)
        show { it }
    }

    private fun done(write: Write, answer: PinsList200ResponsePinsInner?) {
        val pin = answer?.let(::pinOf)
        synchronized(lock) {
            checkChannel()
            writes.remove(write.messageId, write)
            if (write.channelId == channelId) {
                if (isHere(write)) {
                    answeredAt = maxOf(answeredAt, write.at)
                    // Of what was heard meanwhile nobody knows whether it came before; the read tells.
                    val isOvertaken = heard[write.messageId].let { it != null && it.at > write.at }
                    if (!isOvertaken && (pin != null || !write.on)) hear(write.messageId, pin, isEvent = false)
                }
                // An answer from before a removal is no sign that the user is back.
                if (!isRemoved) want()
            }
            show { it }
        }
    }

    private suspend fun fail(write: Write, signIn: Int, error: Exception) {
        val answer = (error as? HttpException)?.let(UploadApiException::of)
        val status = answer?.status
        val code = answer?.code.orEmpty()
        val failed = if (write.on) PinNotice.Kind.PIN_FAILED else PinNotice.Kind.UNPIN_FAILED
        val isUnclear = status == null || status >= 500 || status == 408
        val isNews = synchronized(lock) {
            checkChannel()
            hold(answer, signIn)
            // The channel is gone from the device, and the message with it.
            if (write.removals != messages.removals(write.channelId)) return end(write)
            if (isUnclear) return lose(write)
            val isOfChannel = status in REFUSALS && !code.startsWith("pin.") && code != "message.not_found"
            val isRefusal = isOfChannel && !(write.channelId == channelId && answeredAt > write.at)
            end(write)
            tell(
                write,
                when {
                    status == 403 && code.startsWith("pin.") -> PinNotice.Kind.FORBIDDEN
                    status == 404 && code == "message.not_found" -> PinNotice.Kind.MESSAGE_GONE
                    else -> failed
                },
            )
            if (write.channelId == channelId) if (isRefusal) refuse() else if (status != 429) want()
            isRefusal
        }
        if (isNews) noteRefused(write.channelId, signIn, write.at)
    }

    /**
     * Under [lock]. The server may have done it all the same: a read asked for from now on says. An event that said so
     * is not enough, since somebody else may have done the same, or have turned it back by now.
     */
    private fun lose(write: Write) {
        write.lostAt = ledger.nextMoment()
        if (write.channelId == channelId) want()
        // Nothing is read for a channel that is not on screen, nor now after a 429.
        if (!isHere(write) || !isShown || pauses.isNotEmpty()) {
            end(write)
            tell(write, PinNotice.Kind.UNCLEAR)
        }
    }

    /** Under [lock]: [reading] has ended. */
    private fun settleLost(reading: Reading) {
        for (write in writes.values.filter { write -> write.lostAt.let { it != null && it < reading.at } }) {
            end(write)
            val pins = stateFlow.value?.takeIf { !it.failed }?.pins
            when {
                pins == null -> tell(write, PinNotice.Kind.UNCLEAR)
                pins.any { it.messageId == write.messageId } != write.on -> tell(write, if (write.on) PinNotice.Kind.PIN_FAILED else PinNotice.Kind.UNPIN_FAILED)
            }
        }
    }

    private fun tell(write: Write, kind: PinNotice.Kind) = noticesFlow.tryEmit(PinNotice(write.channelId, kind))

    // The rest.

    /** Under [lock]. */
    private fun show(change: (PinsState) -> PinsState) {
        val id = channelId ?: return
        stateFlow.value = stateFlow.value?.let(change)?.copy(
            loading = reading != null || (isShown && isWanted),
            changing = writes.values.filter { it.channelId == id && !it.isDone }.mapTo(mutableSetOf()) { it.messageId },
        )
    }

    /** Under [lock]: nothing asked before concerns the list any more. */
    private fun empty() {
        visit += 1
        reading = null
        isWanted = false
        isRefused = false
        triesAfterRefusal = 0
        recoveredAt = 0
        heard.clear()
        copies.clear()
        // A lost one waits for a read of the list that is gone.
        writes.values.removeAll { it.lostAt != null }
        show { it.copy(pins = null, failed = true) }
    }

    /** Under [lock]. */
    private fun forget() {
        empty()
        watcher?.cancel()
        watcher = null
        channelId = null
        isShown = false
        isRemoved = false
        listAt = 0
        answeredAt = 0
        stateFlow.value = null
    }

    override suspend fun onSignOut(): Unit = synchronized(lock) {
        forget()
        writes.clear()
        pauses.forEach(Job::cancel)
        pauses.clear()
    }

    private fun <T : Any> LinkedHashMap<String, T>.putBounded(key: String, value: T) {
        // The last one heard at the end.
        remove(key)
        if (size >= HEARD_LIMIT) remove(keys.first())
        put(key, value)
    }

    internal companion object {
        private val REFUSALS = setOf(403, 404)

        /** Reads after a refusal that the rest of the channel does not share. */
        const val REFUSED_TRIES = 3
        private const val DEFAULT_PAUSE_MS = 10_000L

        /** Only what races an answer matters. */
        private const val HEARD_LIMIT = 500
    }
}
