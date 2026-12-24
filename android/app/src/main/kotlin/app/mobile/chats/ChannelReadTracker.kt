package app.mobile.chats

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One channel visit's contiguous reading state (UL-789). A foreign row counts after a full pause
 * on screen in the active app; the reader's own rows and tombstones never need that pause and
 * never block. The frontier moves only from the stored pointer through positions proven
 * foreign-read or passable, so rows seen after a jump are remembered for the visit but are not
 * sent before the stretch reaches them.
 *
 * After a mark fails nothing is sent for a pause that each further failure doubles, from
 * [MARK_RETRY_MS] to [LONGEST_MARK_RETRY_MS] (UL-838); then the furthest position read by that time
 * goes out. [retryFailed] ends the pause. A position refused for good (not [canRetry]) is not sent
 * again by the pause alone, only by [retryFailed] or as part of a further one.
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
    /** Whether the same mark can get through later, after it failed with this. */
    private val canRetry: (Exception) -> Boolean = { true },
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
    private var confirmed = readThroughSeq ?: 0
    private var attempted = readThroughSeq ?: 0

    /** Running after a failed mark; nothing is sent meanwhile. */
    private var retryJob: Job? = null
    private var nextRetryPause = MARK_RETRY_MS

    /** The position of the last mark that started a pause. */
    private var failed = 0L

    /** The position of a mark that cannot get through. */
    private var refused: Long? = null

    /** Grows with [retryFailed]: a mark sent before one says nothing about the time after it. */
    private var round = 0

    /**
     * What was read before the reader left during a pause: it still has its one attempt when the pause
     * ends, unless the server has it by then. 0 when nothing waits so.
     */
    private var leftThrough = 0L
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
        // Only the pause after a failure holds it back.
        leftThrough = if (!next && isOwed() && retryJob != null) readThrough else 0
        if (!next && isOwed() && leftThrough == 0L) sendFrontier()
        active = next
        if (next) {
            rows.forEach { (seq, row) -> startDwell(seq, row) }
        } else {
            rows.values.forEach { it.job?.cancel(); it.job = null }
        }
        if (next) flush()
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
        // The server has this position even when this visit had read that far already: a mark that
        // failed here needs no second try, and a later failure does not go back below it.
        confirmed = maxOf(confirmed, seq)
        attempted = maxOf(attempted, seq)
        if (seq >= failed) endPause()
        if (seq <= readThrough) {
            // Something further may have waited for the end of that pause.
            flush()
            return
        }
        readThrough = seq
        seenForeign.removeAll { it <= seq }
        passable.removeAll { it <= seq }
        rows.keys.filter { it <= seq }.forEach { rows.remove(it)?.job?.cancel() }
        // Rows read ahead in this visit count as soon as the stored stretch reaches them.
        advance()
    }

    /** The connection or the reader is back: a failed frontier goes out now, and pauses start short again. */
    fun retryFailed() {
        if (disposed) return
        round += 1
        refused = null
        endPause()
        flush()
    }

    private fun completeDwell(seq: Long) {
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
        retryJob?.cancel()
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
            // Leaving the screen, the foreground or an uncovered feed cancels the pause (setActive).
            delay(dwellPauseMs)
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
            onReadThrough(readThrough)
            flush()
        }
    }

    /** Something was read that the server does not have, is not being told and has not refused for good. */
    private fun isOwed(): Boolean = readThrough > attempted && refused.let { it == null || readThrough > it }

    /** Sends the owed frontier, at most once per cooldown and never during the pause after a failure. */
    private fun flush() {
        if (disposed || !ready || coolingDown || retryJob != null || !isOwed()) return
        if (!active && leftThrough <= confirmed) return
        leftThrough = 0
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
        val sentIn = round
        attempted = value
        scope.launch {
            try {
                send(value)
                confirmed = maxOf(confirmed, value)
                // A late answer to an older mark does not say that the failed one gets through now.
                if (value >= failed) endPause()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!disposed && attempted == value) onFailure(value, error, sentIn)
            }
        }
    }

    private fun onFailure(value: Long, error: Exception, sentIn: Int) {
        attempted = confirmed
        when {
            // The server has it after all: another device made the mark, or only the answer was lost.
            value <= confirmed -> flush()
            // A reconnect or a return while this one was out asked for the retry.
            sentIn != round -> flush()
            else -> {
                failed = value
                if (!canRetry(error)) refused = value
                pauseThenRetry()
            }
        }
    }

    private fun pauseThenRetry() {
        val pause = nextRetryPause
        nextRetryPause = minOf(LONGEST_MARK_RETRY_MS, pause * 2)
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(pause)
            retryJob = null
            flush()
        }
    }

    private fun endPause() {
        retryJob?.cancel()
        retryJob = null
        nextRetryPause = MARK_RETRY_MS
    }

    companion object {
        /** The pause after a first failure, and the longest one: the web's numbers. */
        internal const val MARK_RETRY_MS = 2_000L
        internal const val LONGEST_MARK_RETRY_MS = 30_000L
    }
}
