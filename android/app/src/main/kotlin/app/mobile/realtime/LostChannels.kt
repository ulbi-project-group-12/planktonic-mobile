package app.mobile.realtime

import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignedIn
import app.mobile.chats.ChannelAnswer
import app.mobile.chats.Closing
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.PendingRemovals
import app.mobile.chats.ThreadWork
import app.mobile.files.AttachmentUploads
import app.mobile.realtime.RealtimeSync.RemovalCause
import app.mobile.realtime.RealtimeSync.RemovalResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Asks the server about the channels that the user may have lost, one at a time, and deletes those that it says are
 * lost, as `channel:removed` does ([RealtimeSync.removeMembership]):
 * - the noted ones ([PendingRemovals]): removals that Room could not finish (UL-902), leaves without a clear answer (UL-941);
 * - those with something on the device that no stored list has: the removal was missed without a connection (UL-889);
 * - those that the server refuses ([app.mobile.chats.ClosedChannels]), also when an older list still has them, as that of a
 *   workspace which is not open. A refusal that passes heals here, and nowhere else is it asked about again (UL-1055).
 *   Not those of a refused workspace (UL-1100), also when they were lost before: its list tells of all with one request, and their own
 *   "not found" may be only that of the workspace.
 *
 * All of these are only reasons to ask. The server sends no event for a return, so its answer counts only for the
 * [RealtimeSync.Membership] it was asked about:
 *
 * | The server says | Then |
 * |---|---|
 * | [ChannelAnswer.Lost], and nothing has changed since the question | the channel goes, as in a leave |
 * | [ChannelAnswer.Refused], and nothing has changed | the same, but nothing goes by a note without names: that stays |
 * | either of them, but something has changed | nothing is deleted, a note stays, asked again |
 * | [ChannelAnswer.Readable] | the messages stay, a note goes |
 * | anything else | nothing is deleted, a note stays, asked again |
 *
 * What the user writes and live events are such a change, and no more than that: the chat may still be open,
 * and an event late. They do not outweigh a later "not found". What is added to a chat while its channel is being
 * deleted, or after, was no part of the question, and is not asked about again before a list or a read has the channel, it
 * is noted, or the app starts anew. When the server refuses the removed channel once more, that is asked about, but takes nothing
 * of it ([RealtimeSync.removeMembership], UL-1083): a message goes back to the composer or stays as not sent, a file stays with the server's refusal.
 *
 * Asked at the start (the noted ones), on each connect, after every stored list and when a feed is refused. An answer
 * that is not clear ends the round, as the next channel would hear the same, and the next round begins with those that
 * were not asked for longest. The channel waits [FIRST_PAUSE_MS] first and [LONGEST_PAUSE_MS] at most; a connect ends
 * that wait. One that can be read waits [LONGEST_PAUSE_MS], unless a list has had it since or it is noted again; when it is
 * refused again in that time, it goes on with the growing pauses, but at once and without a longer one when only a part of it was
 * refused (UL-1077): those are not asked for without end, see [app.mobile.chats.ClosedChannels.mayAsk]. An answer to a question from before the last
 * refusal was heard opens nothing: it is asked once more, by the same rule. When somebody else's read has opened a channel, also while
 * its question was out, a later refusal of a part or a press is asked about at once. Any refusal after the end of a wait is. The
 * end of a wait is an occasion too, while connected. When Room fails the next occasion tries again,
 * and the end of such a pause is one. After a 429
 * nothing is asked before the server's time.
 */
internal class LostChannels(
    private val sync: RealtimeSync,
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val uploads: AttachmentUploads?,
    private val threadWork: ThreadWork?,
    private val removals: PendingRemovals,
    private val signIns: SignIns,
    private val scope: CoroutineScope,
    private val connected: Flow<Boolean>,
) {
    /**
     * A channel's wait. It is over at once when a list has the channel again: [listings] is from the question. After a
     * [removal] there is no wait: a new reason counts at once. Neither holds when [isFirm]: the one before ended so already,
     * and a list that keeps naming what the server refuses is no reason to ask without end.
     */
    private class Pause(
        val length: Long, val listings: Int, val readable: Boolean,
        /** The pause to go on from when the channel is refused again. */
        val refusals: Long = 0,
        val removal: Boolean = false, val isFirm: Boolean = false,
    ) {
        @Volatile
        var over = false
        var end: Job? = null

        /** The newest refusal that this pause comes after: only a later one is news. */
        var refusedAt = 0L

        /** Read by somebody else since the question. */
        var wasOpened = false

        /** The question had no clear answer, and the channel was open by then. */
        var isOpen = false

        /** Could be read when it was last asked for, whoever asked. */
        val couldBeRead get() = readable || wasOpened || isOpen
    }

    /** As it was when its turn was planned. [changes] of [PendingRemovals], for one without a note; null: it has one. */
    private class Candidate(val id: String, val changes: Int?, val listings: Int)

    private val occasions = Channel<Unit>(Channel.CONFLATED)

    /** By lowercase id. Guards itself, [limits] and [turns]; nothing under it suspends. */
    private val pauses = mutableMapOf<String, Pause>()

    /** The number of the last question about each channel, by lowercase id. */
    private val turns = mutableMapOf<String, Int>()

    /**
     * Not found while one of these workspaces was refused, and nobody knows of which one the channel is, by lowercase id. Nothing of it is
     * deleted (UL-1100), and it is asked about again only when others are refused or its workspace is known.
     */
    private val unsure = mutableMapOf<String, Set<String>>()
    private var questions = 0

    private var listAsk: Job? = null
    private var isListOwed = false

    /** The channel that a question is out about. */
    private var asking: String? = null

    /** They run until the server's times after a 429, and the last one counts: its limit is the user's, not a channel's. */
    private val limits = mutableSetOf<Job>()

    /** How long the last 429 in a row without a time was waited for; 0 after any other answer. */
    private var guessedLimit = 0L

    fun ask() {
        occasions.trySend(Unit)
    }

    /** What did not answer may do so now. The server's own time is not over by that. */
    fun noteConnected() {
        synchronized(pauses) { drop { !it.readable } }
        ask()
    }

    /** These were refused: whoever could be read a while ago is asked again, but not without end if it answers both ways. */
    fun noteClosed(closings: Map<String, Closing>) {
        if (closings.isEmpty()) return
        synchronized(pauses) {
            for ((id, closing) in closings) {
                val pause = pauses[id]?.takeIf { it.couldBeRead && !it.over && id != asking && closing.at > it.refusedAt } ?: continue
                when {
                    closing.pagesAt <= pause.refusedAt -> pause.over = true
                    // Its end is soon enough, and the next one is longer.
                    !pause.readable -> Unit
                    else -> start(id, Pause(longer(pause.refusals), pause.listings, readable = false), closings)
                }
            }
            // Those that wait were not let in: the refusal is the answer to the question itself, or says the same. After the end of
            // a wait nobody else asks about one that is newer. The one that is asked about now is dealt with there.
            if (closings.none { (id, closing) -> id != asking && pauses[id].let { it == null || it.over && (it.couldBeRead || closing.at > it.refusedAt) } }) return
        }
        ask()
    }

    /** Somebody else's read has opened them, though they may be closed again by now. */
    fun noteOpened(ids: Set<String>) = synchronized(pauses) {
        val closings = closings()
        for (id in ids) {
            val pause = pauses[id]?.takeIf { id != asking } ?: continue
            if (closings[id].let { it == null || it.at > pause.refusedAt }) pause.wasOpened = true
        }
    }

    /** The reader has asked about the channel and was refused. */
    fun askSoon(channelId: String) {
        synchronized(pauses) { pauses[channelId.lowercase()]?.over = true }
        ask()
    }

    /** With the locks of a sign-out. */
    fun reset() = synchronized(pauses) {
        drop { true }
        turns.clear()
        unsure.clear()
        limits.forEach { it.cancel() }
        limits.clear()
        guessedLimit = 0
    }

    /** Never returns: the one that asks. */
    suspend fun run() {
        for (occasion in occasions) {
            removals.forgetOthers { signIns.currentId }
            removals.retryWrite()
            messages.closedChannels.write()
            signIns.boundOr(Unit) { askAll() }
            // The sign-in ended during a question. What the next one has heard since was left to that.
            if (synchronized(pauses) { asking.also { asking = null } } != null) ask()
        }
    }

    private suspend fun SignedIn.askAll() {
        var removed = false
        for (candidate in due()) {
            // A press may have heard of a limit meanwhile. Its end asks again.
            if (isLimited()) break
            val asked = sync.membership(candidate.id)
            val notices = sync.notices(candidate.id)
            // Before the note is looked at: what comes in between is no part of the question. Without a note, from before
            // the device was looked through: a removal since then has done it, and what came after that one stays.
            val changes = candidate.changes ?: removals.changes(candidate.id)
            try {
                val note = removals.of(candidate.id)
                val current = if (candidate.changes == null) note != null
                else removals.changes(candidate.id) == changes && candidate.listings == asked.listings
                if (!current || note?.held == true) continue
                synchronized(pauses) {
                    turns[candidate.id.lowercase()] = ++questions
                    asking = candidate.id.lowercase()
                }
                val askedAt = messages.reactions.nextMoment()
                val answer = messages.askAccess(candidate.id)
                if (answer !is ChannelAnswer.Limited) synchronized(pauses) { guessedLimit = 0 }
                // A leave, a removal or a read that took the note away since, whatever has become of it: the answer is older.
                val isAsNoted = { removals.changes(candidate.id) == changes }
                val cause = when (answer) {
                    ChannelAnswer.Lost -> RemovalCause.LOSS
                    ChannelAnswer.Refused -> RemovalCause.REFUSAL
                    else -> null
                }
                val refused = messages.closedChannels.workspaces.value.keys
                val isUnsure = cause != null && note == null && messages.mayBeOfRefused(candidate.id)
                if (isUnsure) synchronized(pauses) { unsure[candidate.id.lowercase()] = refused }
                val result = if (cause == null || isUnsure) RemovalResult.NOTHING_DELETED
                else sync.removeMembership(candidate.id, cause, isAsNoted) { now ->
                    // Without a note the channel's "not found" may only be that of the workspace, which was refused meanwhile: nothing is deleted.
                    now == asked && sync.notices(candidate.id) == notices && (note != null || messages.closedChannels.workspaceOf(candidate.id) == null)
                }
                if (result != RemovalResult.NOTHING_DELETED) {
                    removed = true
                    pause(candidate.id, asked.listings, removal = true)
                    continue
                }
                if (answer == ChannelAnswer.Readable && note != null) {
                    removals.drop(note)
                    messages.lostTexts.noteBack(candidate.id)
                    messages.doubt(candidate.id)
                }
                land(candidate.id, asked.listings, isReadable = answer == ChannelAnswer.Readable, askedAt)
                if (answer is ChannelAnswer.Limited) limit(answer.retryAfterMs)
                // The next channel would hear the same.
                if (cause == null && answer != ChannelAnswer.Readable) break
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ended: SignInChangedException) {
                throw ended
            } catch (_: Exception) {
                // Room failed: the channel is noted if its deletion had begun. The next occasion tries again, the end of a pause at the latest.
                pause(candidate.id, asked.listings, isOver = true)
            }
        }
        // Once for all of them. A list read before may still be on its way and bring a channel back.
        if (removed) askForList()
    }

    /**
     * One read for all that ask for it: during a connect, once its catch-up has found every channel that is lost, and for
     * those that ask within [FIRST_PAUSE_MS] of the last one, at the end of that.
     */
    fun askForList() {
        synchronized(pauses) {
            isListOwed = true
            if (listAsk?.isActive == true) return
            listAsk = scope.launch {
                while (true) {
                    connected.first { it }
                    synchronized(pauses) {
                        if (!isListOwed) {
                            listAsk = null
                            return@launch
                        }
                        isListOwed = false
                    }
                    sync.askForList()
                    delay(FIRST_PAUSE_MS)
                }
            }
        }
    }

    private fun isLimited() = synchronized(pauses) { limits.isNotEmpty() }

    /** Whom to ask about now: those not asked for longest first, so one that never answers holds up no other. */
    private suspend fun SignedIn.due(): List<Candidate> {
        if (isLimited()) return emptyList()
        val changes = removals.allChanges()
        val noted = removals.notes.filterNot { it.held }.map { it.channelId }
        val known = noted.mapTo(mutableSetOf()) { it.lowercase() }
        val missing = try {
            missing().filter { known.add(it.lowercase()) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Room failed: the notes are not in it. The end of the pause tries again.
            pause(ROOM, listings = 0)
            emptyList()
        }
        val candidates = noted.map { Candidate(it, changes = null, conversations.listings(it)) } +
            missing.map { Candidate(it, changes[it.lowercase()] ?: 0, conversations.listings(it)) }
        return synchronized(pauses) {
            // A note is newer than the answer that the channel could be read, which ended the one before.
            fun waits(candidate: Candidate) = pauses[candidate.id.lowercase()]
                ?.let { !it.over && (it.isFirm || !it.removal && it.listings == candidate.listings) && !(it.readable && candidate.changes == null) } == true
            candidates.filterNot(::waits).sortedBy { turns[it.id.lowercase()] ?: 0 }
        }
    }

    private suspend fun missing(): List<String> {
        // What is written or attached in the open chat after the removal stays there, see [ConversationRepository.isRemoved]: also when the
        // channel was refused since, which is asked about only to open it again.
        val now = messages.closedChannels.snapshot()
        val closed = now.ids
        val attached = uploads?.items?.value.orEmpty().keys + threadWork?.items?.value.orEmpty().keys
        val stored = messages.storedChannels(attached = attached + closed)
            .filterNot { conversations.isRemoved(it) && it.lowercase() !in now.closings }
        val refused = closed + messages.refused.value.map { it.lowercase() }
        // The lists of an earlier process say nothing about now, nor do the others before the first list of the open workspace.
        val hasList = sync.currentSlug()?.let { conversations.hasListAnswer(it) } == true
        val listed = if (hasList) conversations.listedChannels().mapTo(mutableSetOf()) { it.lowercase() } else null
        val all = messages.closedChannels.workspaces.value.keys
        return stored.filter { it.lowercase() !in now.withWorkspace && !(synchronized(pauses) { unsure[it.lowercase()] } == all && messages.mayBeOfRefused(it)) }.filter { id -> id.lowercase().let { it in refused || listed != null && it !in listed } }
    }

    /** What comes after a question that deleted nothing or was not asked to its end. [removal]: the channel is gone. [isOver]: Room failed. */
    private suspend fun SignedIn.pause(channelId: String, listings: Int, removal: Boolean = false, isOver: Boolean = false) = write {
        synchronized(pauses) {
            asking = null
            start(channelId.lowercase(), next(channelId.lowercase(), listings, removal).also { it.over = isOver }, closings())
        }
    }

    /**
     * The answer to the question about the channel, asked for at [askedAt], that deleted nothing. The look at the channel, the pause
     * and the end of the question are one step under the lock of [pauses]: what is heard before it is in that look, and what is heard
     * after it meets the pause.
     */
    private suspend fun SignedIn.land(channelId: String, listings: Int, isReadable: Boolean, askedAt: Long) = write {
        val key = channelId.lowercase()
        val isAtOnce = synchronized(pauses) {
            val closed = messages.closedChannels.snapshot()
            val closing = closed.closings[key]
            val refusals = pauses[key]?.let { if (it.readable) it.refusals else it.length } ?: 0
            asking = null
            when {
                !isReadable -> start(key, next(key, listings).also { it.isOpen = key !in closed.ids }, closed.closings)
                closing == null -> start(key, if (key in closed.ids) next(key, listings) else Pause(LONGEST_PAUSE_MS, listings, readable = true, refusals), closed.closings)
                // Refused again while it was asked, which is newer than this answer: once more, at once unless pages are refused again and again.
                closing.pagesAt > askedAt -> start(key, Pause(longer(refusals), listings, readable = false).also { it.over = refusals == 0L }, closed.closings)
                else -> start(key, Pause(LONGEST_PAUSE_MS, listings, readable = true, refusals).also { it.over = true }, closed.closings)
            }
            isReadable && closing != null && pauses[key]?.over == true
        }
        if (isAtOnce) ask()
    }

    /** Under the lock of [pauses]: the pause after an answer that is not clear, or a [removal]. */
    private fun next(key: String, listings: Int, removal: Boolean = false): Pause {
        val last = pauses[key]
        val refusals = last?.let { if (it.readable) it.refusals else it.length } ?: 0
        val isFirm = last != null && !last.readable && (last.isFirm || !last.over && (last.removal || last.listings != listings))
        return Pause(longer(refusals), listings, readable = false, refusals, removal, isFirm)
    }

    private fun closings() = messages.closedChannels.closings.value

    private fun longer(length: Long) = (length * 2).coerceIn(FIRST_PAUSE_MS, LONGEST_PAUSE_MS)

    /** Under the lock of [pauses]. [closings]: as [next] was made from them, for [Pause.refusedAt]. */
    private fun start(key: String, next: Pause, closings: Map<String, Closing>) {
        next.refusedAt = closings[key]?.at ?: 0
        pauses.put(key, next)?.end?.cancel()
        next.end = scope.launch {
            delay(next.length)
            next.over = true
            askOnceConnected()
        }
    }

    /** [named]: the server's time, in milliseconds. */
    private suspend fun SignedIn.limit(named: Long?) = write {
        synchronized(pauses) {
            guessedLimit = if (named != null) 0 else (guessedLimit * 2).coerceIn(FIRST_PAUSE_MS, LONGEST_PAUSE_MS)
            val length = named ?: guessedLimit
            // Beside those that run: a shorter time ends no longer one.
            val next = scope.launch(start = CoroutineStart.LAZY) {
                delay(length)
                val ended = currentCoroutineContext()[Job]
                val isLast = synchronized(pauses) { limits.remove(ended) && limits.isEmpty() }
                if (isLast) askOnceConnected()
            }
            limits += next
            next.start()
        }
    }

    /** One without a time makes a wait that has begun no longer: presses are not held back, and any number of them may hear it. */
    suspend fun SignedIn.limitAfterPress(named: Long?) {
        if (named != null || !isLimited()) limit(named)
    }

    private suspend fun askOnceConnected() {
        connected.first { it }
        ask()
    }

    /** Under the lock of [pauses]. */
    private fun drop(which: (Pause) -> Boolean) {
        pauses.values.filter(which).forEach { it.end?.cancel() }
        pauses.values.removeAll(which)
    }

    companion object {
        /** In place of a channel's id: the wait after Room could not say what is on the device. */
        private const val ROOM = ""

        const val FIRST_PAUSE_MS = 10_000L
        const val LONGEST_PAUSE_MS = 600_000L
    }
}
