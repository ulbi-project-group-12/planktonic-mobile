package app.mobile.chats

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * One channel visit's contiguous reading state (UL-789). A foreign row counts after a full pause
 * on screen in the active app; the reader's own rows and tombstones never need that pause and
 * never block. The frontier moves only from the stored pointer through positions proven
 * foreign-read or passable, so rows seen after a jump are remembered for the visit but are not
 * sent before the stretch reaches them.
 *
 * Calls are expected on the view-model's dispatcher, as the rest of the feed's read state is.
 */
class ChannelReadTracker(
    active: Boolean,
    readThroughSeq: Long?,
    private val dwellPauseMs: Long,
    private val sendPauseMs: Long,
    private val scope: CoroutineScope,
    private val send: suspend (Long) -> Unit,
    private val onReadThrough: (Long) -> Unit = {},
    /** A scope that outlives the visit, used only for the one owed mark disposal may send. */
    private val exitSend: ((Long) -> Unit)? = null,
) {
    var readThrough: Long = readThroughSeq ?: 0
        private set

    /** Whether the stored pointer is known at all. Until then pauses do not start on a guess. */
    var ready: Boolean = readThroughSeq != null
        private set

    private class Row(var job: Job? = null)

    private val rows = mutableMapOf<Long, Row>()

    /** Foreign rows whose full pause is done, including ones beyond a gap. */
    private val seenForeign = mutableSetOf<Long>()

    /** Positions that cannot be unread: the reader's own messages and deleted ones. */
    private val passable = mutableSetOf<Long>()

    private var active = active
    private val activityChanges = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
    private var confirmed = readThroughSeq ?: 0
    private var attempted = readThroughSeq ?: 0
    private var failedThrough: Long? = null
    private var retryRequested = false
    private var coolingDown = false
    private var cooldownJob: Job? = null
    private var disposed = false

    /** A row entered or left the qualifying part of the screen. Positions include tombstones. */
    fun update(seq: Long, onScreen: Boolean) {
        if (disposed) return
        if (!onScreen) {
            rows.remove(seq)?.job?.cancel()
            return
        }
        if (seq <= readThrough || seq in seenForeign || seq in passable) return
        val row = rows.getOrPut(seq) { Row() }
        startDwell(seq, row)
    }

    /** A loaded position is the reader's own or a tombstone, whether or not its row is visible. */
    fun notePassable(seq: Long) = notePassable(listOf(seq))

    /** A batch of newly proven passable positions; the frontier is examined once for all of them. */
    fun notePassable(seqs: Collection<Long>) {
        if (disposed) return
        for (seq in seqs) {
            if (seq <= readThrough) continue
            rows.remove(seq)?.job?.cancel()
            passable += seq
        }
        // Without the stored pointer there is no contiguous start yet. Keep the facts: when the
        // pointer arrives it may use these rows, but until then nothing moves on a guess.
        if (ready) advance()
    }

    /** The app's foreground and cover state. Time away does not count toward the pause. */
    fun setActive(next: Boolean) {
        if (disposed || active == next) return
        // What was read before leaving goes out now: the app may freeze before the cooldown ends.
        if (!next && readThrough > attempted && failedThrough != readThrough) sendFrontier()
        active = next
        if (next) {
            rows.forEach { (seq, row) -> startDwell(seq, row) }
        } else {
            rows.values.forEach { it.job?.cancel(); it.job = null }
        }
        if (next) retryFailed()
    }

    /** The stored read pointer moved forward. Never backwards. */
    fun setReadThrough(seq: Long) {
        if (disposed) return
        if (!ready) {
            ready = true
            readThrough = seq
            confirmed = maxOf(confirmed, seq)
            attempted = maxOf(attempted, seq)
            seenForeign.removeAll { it <= seq }
            passable.removeAll { it <= seq }
            rows.keys.toList().forEach { rowSeq -> rows[rowSeq]?.let { startDwell(rowSeq, it) } }
            advance()
            return
        }
        if (seq <= readThrough) return
        readThrough = seq
        confirmed = maxOf(confirmed, seq)
        attempted = maxOf(attempted, seq)
        if (failedThrough?.let { it <= seq } == true) failedThrough = null
        seenForeign.removeAll { it <= seq }
        passable.removeAll { it <= seq }
        rows.keys.filter { it <= seq }.forEach { rows.remove(it)?.job?.cancel() }
        // Rows read ahead in this visit count as soon as the stored stretch reaches them.
        advance()
    }

    /** Sends a failed frontier again now: event-driven, never a timer loop. */
    fun retryFailed() {
        if (disposed || !active) return
        retryRequested = true
        flush()
    }

    /** One final event-driven retry when the visit ends. */
    fun endVisit() = retryFailed()

    /** A test seam and the dwell job's completion path. */
    fun completeDwell(seq: Long) {
        if (!active || disposed) return
        val row = rows.remove(seq) ?: return
        row.job = null
        seenForeign += seq
        advance()
    }

    /**
     * Stops the tracker. What was read and not sent yet goes out now, unless [sending] is false:
     * after a sign-out the shared client would sign the mark as whoever signs in next.
     */
    fun dispose(sending: Boolean = true) {
        if (disposed) return
        rows.values.forEach { it.job?.cancel() }
        rows.clear()
        cooldownJob?.cancel()
        disposed = true
        if (sending && readThrough > confirmed) {
            // An in-flight mark is not proof either: the visit's scope may be cancelled right after
            // disposal. Marks are idempotent, so the surviving sender may repeat it once.
            val value = readThrough
            attempted = maxOf(attempted, value)
            if (exitSend != null) {
                exitSend.invoke(value)
            } else {
                scope.launch { runCatching { send(value) } }
            }
        }
    }

    private fun startDwell(seq: Long, row: Row) {
        if (!active || !ready || disposed || seq <= readThrough || row.job != null) return
        row.job = scope.launch {
            var remaining = dwellPauseMs
            while (remaining > 0) {
                while (!active && !disposed) activityChanges.first { it }
                if (disposed) return@launch
                val slice = minOf(DWELL_SLICE_MS, remaining)
                delay(slice)
                // Only a slice spent fully active counts. If the app covered the feed in the middle,
                // that slice is simply waited again: background time never finishes a pause early.
                if (active) remaining -= slice
            }
            completeDwell(seq)
        }
    }

    /** Moves the contiguous frontier over positions proven foreign-read or passable. */
    private fun advance() {
        var moved = false
        while (true) {
            val next = readThrough + 1
            val foreignRead = seenForeign.remove(next)
            val passablePosition = passable.remove(next)
            if (!foreignRead && !passablePosition) break
            readThrough = next
            moved = true
        }
        if (moved) {
            retryRequested = false
            onReadThrough(readThrough)
            flush()
        }
    }

    /** Sends the owed frontier at once; [whileInactive] is only for foreground loss and channel exit. */
    fun flush(whileInactive: Boolean = false) {
        if (disposed || !ready || (!active && !whileInactive) || coolingDown || readThrough <= attempted) return
        if (failedThrough == readThrough && !retryRequested) return
        retryRequested = false
        coolingDown = true
        sendFrontier()
        cooldownJob = scope.launch {
            delay(sendPauseMs)
            coolingDown = false
            flush()
        }
    }

    private fun sendFrontier() {
        val value = readThrough
        attempted = value
        scope.launch {
            try {
                send(value)
                confirmed = maxOf(confirmed, value)
                if (failedThrough == value) failedThrough = null
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (attempted == value) {
                    attempted = confirmed
                    failedThrough = value
                }
            }
        }
    }
    
    private companion object {
        /** Fine enough not to lend inactive time to a pause, coarse enough not to busy-wait. */
        const val DWELL_SLICE_MS = 25L
    }
}
