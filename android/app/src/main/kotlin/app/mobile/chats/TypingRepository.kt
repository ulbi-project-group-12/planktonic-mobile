package app.mobile.chats

import app.mobile.auth.SignOutHook
import app.mobile.data.Clock
import app.mobile.di.ApplicationScope
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.Realtime
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Somebody typing whose name is known; [id] in lower case. */
data class Typist(val id: String, val name: String)

/**
 * Who types in the channels on screen, and when the user's own typing is told (UL-987). In memory only: nothing is read from
 * the server, kept for a reconnect or made up for after one.
 *
 * The others: `typing` shows a person for [LIFETIME_MS], a further one goes on from there, and their `message:new` ends it.
 * What was heard belongs to one connection and one opening of the channel ([Opening]): it never comes back after either.
 *
 * The user: one packet in [SEND_INTERVAL_MS] for a channel, whichever of its fields or threads in whichever window it comes from.
 */
@Singleton
class TypingRepository @Inject constructor(
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val clock: Clock,
    @ApplicationScope private val scope: CoroutineScope,
) : SignOutHook {
    /** What tells one opening of a channel from the next, also when nobody saw it closed in between. */
    private data class Opening(val refusal: Long, val opening: Long?, val removals: Int, val listings: Int)

    /** A channel that a screen has: its feed, or a thread of it. */
    private class Room {
        var screens = 0
        var watch: Job? = null

        /** Ends it soon after the last screen went, if none came meanwhile. */
        var leaving: Job? = null

        /** What the stored lists say of it; null: not listed, or not read yet. */
        var listed: Listed? = null
        var opening: Opening? = null

        /** When each person goes, by id in lower case, in the order they began: a repeat moves no name under the reader's eyes. */
        val until = LinkedHashMap<String, Long>()
    }

    private val lock = Any()

    /** By channel id in lower case, as everything here. */
    private val rooms = mutableMapOf<String, Room>()
    private val mutableTypists = MutableStateFlow<Map<String, List<String>>>(emptyMap())

    /** By channel, the ids of who types there now, the reader and people without a known name too. */
    val typists: StateFlow<Map<String, List<String>>> = mutableTypists.asStateFlow()

    /** The server has accepted the connection, in this sign-in. */
    private var live = false
    private var slug: String? = null
    private var timer: Job? = null

    /** When TalkBack last named a person, by channel and person. */
    private val spoken = mutableMapOf<Pair<String, String>, Long>()

    /** When the last packet of a channel was written. */
    private val writtenAt = mutableMapOf<String, Long>()

    init {
        val closed = messages.closedChannels
        scope.launch { combine(closed.ids, closed.closings, closed.openings, messages.removalCounts, messages.left) { _, _, _, _, _ -> }.collect { dropFormer() } }
        scope.launch { conversations.storedLists.collect { dropFormer() } }
    }

    // Screens.

    /** A screen shows the channel or a thread of it; [close] when it goes. */
    fun open(channelId: String): Unit = synchronized(lock) {
        val id = channelId.lowercase()
        val room = rooms.getOrPut(id, ::Room)
        room.screens += 1
        if (room.watch == null) room.watch = watch(room, id, channelId)
    }

    /** A rotation, or a thread that opens over the feed, has the next screen in a moment: only then is it left. */
    fun close(channelId: String): Unit = synchronized(lock) {
        val id = channelId.lowercase()
        val room = rooms[id] ?: return
        room.screens -= 1
        room.leaving?.cancel()
        room.leaving = scope.launch {
            delay(LEAVE_PAUSE_MS)
            synchronized(lock) {
                if (room.screens > 0 || rooms[id] !== room) return@launch
                rooms -= id
                room.watch?.cancel()
                publish()
            }
        }
    }

    private fun watch(room: Room, id: String, channelId: String): Job = scope.launch {
        conversations.observeListed(channelId).retryWhen { failure, _ ->
            // Room failed: its last word stays.
            if (failure !is CancellationException) delay(ROOM_PAUSE_MS)
            failure !is CancellationException
        }.collect { listed ->
            synchronized(lock) {
                // It may have waited here while the channel was left and opened again: what it read is of the past.
                if (rooms[id] !== room) return@collect
                room.listed = listed
                if (!room.isHeard(id)) room.until.clear()
                publish()
            }
        }
    }

    // The others.

    /** Before anything of that connection is heard, and at its break, not after the pause that follows. */
    fun noteConnection(state: ConnectionState): Unit = synchronized(lock) {
        when (state) {
            // The end of the catch-up begins nothing: after a sign-out it may still come for the former connection.
            ConnectionState.CONNECTED -> return
            ConnectionState.SYNCING -> live = true
            else -> live = false
        }
        forget()
    }

    /** The workspace on screen. */
    fun openWorkspace(slug: String?): Unit = synchronized(lock) {
        if (slug == this.slug) return
        this.slug = slug
        forget()
    }

    /** `typing` came. */
    fun heard(channelId: String, userId: String): Unit = synchronized(lock) {
        val id = channelId.lowercase()
        val room = rooms[id] ?: return
        if (!live || !room.isHeard(id)) return
        room.keepOpening(id)
        room.until[userId.lowercase()] = clock.elapsedRealtime() + LIFETIME_MS
        publish()
        startTimer()
    }

    /** Their message came. */
    fun wrote(channelId: String, userId: String): Unit = synchronized(lock) {
        if (rooms[channelId.lowercase()]?.until?.remove(userId.lowercase()) != null) publish()
    }

    override suspend fun onSignOut() = synchronized(lock) {
        // The socket is closed a moment later: it is not for the next user.
        live = false
        spoken.clear()
        writtenAt.clear()
        forget()
    }

    /** Under [lock]: the channel is open and in the lists, takes messages, and the user is not just leaving it. */
    private fun Room.isHeard(id: String) = listed?.archived == false && id !in messages.closedChannels && !conversations.isLost(id) &&
        messages.left.value.none { it.equals(id, ignoreCase = true) }

    /** Under [lock]: what was heard in another opening is of the past. */
    private fun Room.keepOpening(id: String) {
        val now = Opening(messages.closedChannels.lastRefusal(id), messages.closedChannels.openings.value[id], messages.removals(id), conversations.listings(id))
        if (now != opening) until.clear()
        opening = now
    }

    private fun dropFormer() = synchronized(lock) {
        for ((id, room) in rooms) if (room.isHeard(id)) room.keepOpening(id) else room.until.clear()
        publish()
    }

    /** Under [lock]. */
    private fun forget() {
        rooms.values.forEach { it.until.clear() }
        publish()
    }

    /** Under [lock]. */
    private fun publish() {
        mutableTypists.value = rooms.filterValues { it.until.isNotEmpty() }.mapValues { it.value.until.keys.toList() }
    }

    /** Under [lock]. One for all; a new expiry is the latest of them, so a pause under way is never too long. */
    private fun startTimer() {
        if (timer != null) return
        val next = rooms.values.flatMap { it.until.values }.minOrNull() ?: return
        timer = scope.launch {
            delay((next - clock.elapsedRealtime()).coerceAtLeast(1))
            synchronized(lock) {
                val now = clock.elapsedRealtime()
                rooms.values.forEach { room -> room.until.values.removeAll { it <= now } }
                publish()
                timer = null
                startTimer()
            }
        }
    }

    /**
     * Whom TalkBack is to name when the line of [old] became that of [now]: only who joined it, and nobody twice in
     * [SPEECH_PAUSE_MS], whichever window asks.
     */
    fun toSpeak(channelId: String, old: List<Typist>, now: List<Typist>): List<Typist> = synchronized(lock) {
        val known = old.mapTo(mutableSetOf()) { it.id }
        val at = clock.elapsedRealtime()
        spoken.values.removeAll { at - it >= SPEECH_PAUSE_MS }
        now.filter { it.id !in known && (channelId.lowercase() to it.id) !in spoken }.onEach { spoken[channelId.lowercase() to it.id] = at }
    }

    // The user.

    /**
     * The user added text in a field of the channel or of a thread in it. [emit] writes the packet to the connection that is up,
     * at once or not at all: false holds nothing, and the next letter tries again.
     */
    fun typed(channelId: String, emit: () -> Boolean): Unit = synchronized(lock) {
        val id = channelId.lowercase()
        val now = clock.elapsedRealtime()
        if (!live || !takesTyping(id) || writtenAt[id].let { it != null && now - it < SEND_INTERVAL_MS }) return
        if (emit()) writtenAt[id] = now
    }

    fun tell(channelId: String, over: Realtime) = typed(channelId) { over.emit(TYPING, buildJsonObject { put("channelId", channelId) }) }

    /** A message or a reply is sent: the next letter begins another one. */
    fun sent(channelId: String): Unit = synchronized(lock) { writtenAt -= channelId.lowercase() }

    /** Under [lock]. Not to somebody who has left the workspace. */
    private fun takesTyping(id: String): Boolean = rooms[id]?.let { it.isHeard(id) && it.listed?.peerLeft == false } == true

    companion object {
        /** `TYPING_EVENT`, both ways, `TYPING_EXPIRES_AFTER_MS` and `TYPING_SEND_INTERVAL_MS` in packages/contracts/src/realtime.ts. */
        const val TYPING = "typing"
        internal const val LIFETIME_MS = 5_000L
        internal const val SEND_INTERVAL_MS = 3_000L

        internal const val SPEECH_PAUSE_MS = 10_000L

        /** Longer than a rotation takes. */
        internal const val LEAVE_PAUSE_MS = 1_000L
        private const val ROOM_PAUSE_MS = 5_000L
    }
}
