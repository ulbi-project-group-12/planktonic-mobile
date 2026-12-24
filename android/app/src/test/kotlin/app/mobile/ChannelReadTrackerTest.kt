package app.mobile

import app.mobile.chats.ChannelReadTracker
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The per-visit contiguous reading frontier: pauses, gaps, own rows and failure retries (UL-789). */
@OptIn(ExperimentalCoroutinesApi::class)
class ChannelReadTrackerTest {
    @Test
    fun aForeignRowCountsOnlyAfterItsOwnFullSecond() = runTest {
        val sent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, { sent += it })
        tracker.update(12, onScreen = true)
        tracker.update(11, onScreen = true)
        runCurrent()

        advanceTimeBy(999)
        runCurrent()
        assertEquals(emptyList<Long>(), sent)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(12L), sent)
    }

    @Test
    fun rowsBeyondAGapAreRememberedButNeverSentEarly() = runTest {
        val sent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, { sent += it })
        tracker.update(13, onScreen = true)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(emptyList<Long>(), sent)

        tracker.update(12, onScreen = true)
        tracker.update(11, onScreen = true)
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(listOf(13L), sent)
    }

    @Test
    fun ownAndDeletedPositionsDoNotBlockTheStretch() = runTest {
        val sent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, { sent += it })
        tracker.notePassable(listOf(11L, 12L))
        tracker.update(13, onScreen = true)
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(listOf(12L, 13L), sent)
    }

    @Test
    fun aGapThatTurnsOutForeignMustStillBeSeen() = runTest {
        val sent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, { sent += it })
        tracker.update(13, onScreen = true)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(emptyList<Long>(), sent)
        tracker.notePassable(11)

        tracker.update(12, onScreen = true)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(11L, 13L), sent)
    }

    @Test
    fun scrollingAwayRestartsThePause() = runTest {
        val sent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, { sent += it })
        tracker.update(11, onScreen = true)
        advanceTimeBy(500)
        tracker.update(11, onScreen = false)
        tracker.update(11, onScreen = true)
        advanceTimeBy(999)
        runCurrent()
        assertEquals(emptyList<Long>(), sent)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(11L), sent)
    }

    @Test
    fun backgroundTimeDoesNotCount() = runTest {
        val sent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, { sent += it })
        tracker.update(11, onScreen = true)
        advanceTimeBy(500)
        tracker.setActive(false)
        advanceTimeBy(5_000)
        tracker.setActive(true)
        advanceTimeBy(999)
        runCurrent()
        assertEquals(emptyList<Long>(), sent)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(11L), sent)
    }

    @Test
    fun aColdOpenWithoutThePointerStartsNoPauseOnAGuess() = runTest {
        val sent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(true, null, 1_000, 1_000, backgroundScope, { sent += it })
        tracker.update(260, onScreen = true)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(emptyList<Long>(), sent)

        tracker.setReadThrough(200)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        // 201..259 are unknown, so the row seen at 260 is remembered but cannot be sent yet.
        assertEquals(emptyList<Long>(), sent)
    }

    @Test
    fun aNewerServerReadConnectsRowsSeenAheadWhileAnOlderOneIsIgnored() = runTest {
        val sent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, { sent += it })
        tracker.update(13, onScreen = true)
        advanceTimeBy(1_000)
        runCurrent()
        tracker.setReadThrough(12)
        runCurrent()
        assertEquals(listOf(13L), sent)

        tracker.setReadThrough(11)
        tracker.notePassable(14)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(13L, 14L), sent)
    }

    @Test
    fun aFailedMarkDoesNotGoBackBelowWhatTheServerConfirmedMeanwhile() = runTest {
        val sent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, {
            sent += it
            throw IOException("offline")
        })
        tracker.notePassable(11)
        runCurrent()
        assertEquals(listOf(11L), sent)

        // Another device read the same position: nothing is owed any more.
        tracker.setReadThrough(11)
        tracker.retryFailed()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(11L), sent)
    }

    @Test
    fun disposalFlushesOnlyWhenItMaySend() = runTest {
        val sent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, { sent += it })
        tracker.notePassable(11)
        tracker.notePassable(12)
        tracker.dispose(sending = true)
        runCurrent()
        assertEquals(listOf(11L, 12L), sent)

        val blockedSent = mutableListOf<Long>()
        val blocked = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, { blockedSent += it })
        blocked.notePassable(11)
        blocked.notePassable(12)
        blocked.dispose(sending = false)
        runCurrent()
        assertEquals(listOf(11L), blockedSent)
    }

    @Test
    fun disposalRepeatsAnUnconfirmedFrontierInTheExitSender() = runTest {
        val sent = mutableListOf<Long>()
        val exitSent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(
            true, 10, 1_000, 1_000, backgroundScope, { seq ->
                sent += seq
                kotlinx.coroutines.awaitCancellation()
            },
            exitSend = { exitSent += it },
        )
        tracker.notePassable(11)
        runCurrent()
        tracker.dispose(sending = true)

        assertEquals(listOf(11L), sent)
        assertEquals(listOf(11L), exitSent)
    }

    @Test
    fun aReconnectWhileTheMarkIsOutSendsItAgainWhenItFails() = runTest {
        val sent = mutableListOf<Long>()
        val tracker = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, {
            sent += it
            if (sent.size == 1) {
                delay(5_000)
                throw IOException("the old connection")
            }
        })
        tracker.notePassable(11)
        advanceTimeBy(3_000)
        tracker.retryFailed()
        // It fails at 5000 and does not wait for a pause.
        advanceTimeBy(2_000)
        runCurrent()

        assertEquals(listOf(11L, 11L), sent)
    }

    /** A tracker read to 4 whose server answers as [answer] does, and when each mark went out. */
    private class Marks(
        test: TestScope,
        scope: CoroutineScope = test.backgroundScope,
        canRetry: (Exception) -> Boolean = { true },
    ) {
        var answer: suspend (Long) -> Unit = { throw IOException("offline") }
        val sent = mutableListOf<Pair<Long, Long>>()
        val exitSent = mutableListOf<Long>()
        val seqs: List<Long> get() = sent.map { it.second }
        val tracker = ChannelReadTracker(
            true, 4, 1_000, 500, scope,
            send = { seq ->
                sent += test.testScheduler.currentTime to seq
                answer(seq)
            },
            exitSend = { exitSent += it },
            canRetry = canRetry,
        )
    }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun aNewPositionDoesNotSkipThePause() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        runCurrent()
        marks.tracker.notePassable(6)
        pass(1_999)
        assertEquals(listOf(0L to 5L), marks.sent)

        pass(1)
        assertEquals(listOf(0L to 5L, 2_000L to 6L), marks.sent)
    }

    @Test
    fun aRefusedMarkWaitsTwoSecondsThenFourUpToThirty() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        // A busy channel: something new is read all the time.
        for (seq in 6L..200L) {
            pass(500)
            marks.tracker.notePassable(seq)
        }
        assertEquals(listOf(0L, 2_000L, 6_000L, 14_000L, 30_000L, 60_000L, 90_000L), marks.sent.map { it.first })
    }

    @Test
    fun aFailedMarkIsRepeatedWithoutAnyEvent() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        runCurrent()
        marks.answer = {}
        pass(2_000)
        assertEquals(listOf(5L, 5L), marks.seqs)
        pass(120_000)
        assertEquals(listOf(5L, 5L), marks.seqs)
    }

    @Test
    fun positionsReadDuringThePauseGoOutAsOneFurthestMark() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        runCurrent()
        marks.answer = {}
        for (seq in 6L..8L) {
            pass(100)
            marks.tracker.notePassable(seq)
        }
        // On screen beyond a row nobody has seen: never part of the mark.
        marks.tracker.update(10, onScreen = true)
        pass(60_000)
        assertEquals(listOf(5L, 8L), marks.seqs)
    }

    @Test
    fun aMarkThatGetsThroughResetsThePause() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        pass(2_000)
        marks.answer = {}
        pass(4_000)
        assertEquals(listOf(0L, 2_000L, 6_000L), marks.sent.map { it.first })

        marks.answer = { throw IOException("offline") }
        pass(4_000)
        marks.tracker.notePassable(6)
        pass(2_000)
        assertEquals(listOf(10_000L, 12_000L), marks.sent.drop(3).map { it.first })
    }

    @Test
    fun aLateAnswerOfAnOlderMarkDoesNotReset() = runTest {
        val marks = Marks(this)
        marks.answer = { seq -> if (seq == 5L) delay(1_000) else throw IOException("offline") }
        marks.tracker.notePassable(5)
        runCurrent()
        marks.tracker.notePassable(6)
        // 6 goes out at 500 and fails; 5 gets through at 1000, in the middle of the pause.
        pass(10_000)
        assertEquals(listOf(0L to 5L, 500L to 6L, 2_500L to 6L, 6_500L to 6L), marks.sent)
    }

    @Test
    fun aReconnectSendsAtOnceAndStartsFromTwoSeconds() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        pass(7_000)
        marks.tracker.retryFailed()
        pass(2_000)
        // Nothing of the pause that was running at 7000 is left: it would have ended at 14000.
        pass(3_999)
        assertEquals(listOf(0L, 2_000L, 6_000L, 7_000L, 9_000L), marks.sent.map { it.first })
        pass(1)
        assertEquals(13_000L, marks.sent.last().first)
        pass(1_500)
        assertEquals(6, marks.sent.size)
    }

    @Test
    fun aRefusalForGoodIsNotRepeatedByTheTimer() = runTest {
        val marks = Marks(this, canRetry = { false })
        marks.tracker.notePassable(5)
        pass(1_000)
        assertEquals(listOf(5L), marks.seqs)
        // A further position is worth asking for, after the same pause.
        marks.tracker.notePassable(6)
        pass(999)
        assertEquals(listOf(5L), marks.seqs)
        pass(1)
        assertEquals(listOf(5L, 6L), marks.seqs)

        pass(120_000)
        marks.tracker.setActive(false)
        marks.tracker.setActive(true)
        pass(1_000)
        assertEquals(listOf(5L, 6L), marks.seqs)

        marks.tracker.retryFailed()
        runCurrent()
        assertEquals(listOf(5L, 6L, 6L), marks.seqs)
    }

    @Test
    fun aMarkFromAnotherDeviceEndsTheWaiting() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        pass(3_000)
        marks.tracker.setReadThrough(5)
        pass(60_000)
        assertEquals(listOf(5L, 5L), marks.seqs)

        // And the next failure starts from the short pause.
        marks.tracker.notePassable(6)
        pass(2_000)
        assertEquals(listOf(63_000L to 6L, 65_000L to 6L), marks.sent.drop(2))
    }

    @Test
    fun whatWasReadBeyondAnotherDevicesMarkIsStillSent() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        runCurrent()
        marks.tracker.notePassable(6)
        pass(1_000)
        marks.answer = {}
        marks.tracker.setReadThrough(5)
        pass(60_000)
        assertEquals(listOf(0L to 5L, 1_000L to 6L), marks.sent)
    }

    @Test
    fun anOldPointerToldAgainDoesNotEndThePause() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        runCurrent()
        marks.tracker.setReadThrough(4)
        pass(1_999)
        assertEquals(listOf(5L), marks.seqs)
    }

    @Test
    fun coveringAndUncoveringTheFeedDoesNotSkipThePause() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        runCurrent()
        marks.tracker.notePassable(6)
        for (step in 1..3) {
            pass(300)
            marks.tracker.setActive(false)
            marks.tracker.setActive(true)
        }
        pass(1_099)
        assertEquals(listOf(5L), marks.seqs)
        pass(1)
        assertEquals(listOf(5L, 6L), marks.seqs)
    }

    @Test
    fun whatWasReadBeforeLeavingGoesOutOnceWhenThePauseEnds() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        runCurrent()
        marks.tracker.notePassable(6)
        marks.tracker.setActive(false)
        pass(120_000)
        // One attempt with nobody there, no loop in the background.
        assertEquals(listOf(0L to 5L, 2_000L to 6L), marks.sent)

        marks.answer = {}
        marks.tracker.setActive(true)
        runCurrent()
        assertEquals(listOf(5L, 6L, 6L), marks.seqs)
    }

    @Test
    fun aLeaveThatAnotherDeviceMadeUpForSendsNothingLater() = runTest {
        // The other device has read as far as this visit, and further.
        for (pointer in listOf(6L, 8L)) {
            val marks = Marks(this)
            marks.answer = { if (marks.sent.size == 1) throw IOException("offline") }
            marks.tracker.notePassable(5)
            runCurrent()
            marks.tracker.notePassable(6)
            marks.tracker.setActive(false)
            marks.tracker.setReadThrough(pointer)
            // An own message from elsewhere, while a dialog is still over the feed.
            marks.tracker.notePassable(pointer + 1)
            pass(60_000)
            assertEquals(listOf(5L), marks.seqs)

            marks.tracker.setActive(true)
            runCurrent()
            assertEquals(listOf(5L, pointer + 1), marks.seqs)
        }
    }

    @Test
    fun aLeaveThatAnotherDeviceMadeUpForInPartIsStillSentOnce() = runTest {
        val marks = Marks(this)
        marks.answer = { if (marks.sent.size == 1) throw IOException("offline") }
        marks.tracker.notePassable(5)
        runCurrent()
        marks.tracker.notePassable(6)
        marks.tracker.setActive(false)
        marks.tracker.setReadThrough(5)
        pass(1_000)
        marks.tracker.notePassable(7)
        pass(60_000)
        assertEquals(listOf(5L, 6L), marks.seqs)
    }

    @Test
    fun aMarkThatFailsWhileTheReaderLeavesIsNotRepeatedInTheBackground() = runTest {
        // As on the main thread, where a mark may fail before the call that sent it returns.
        val marks = Marks(this, CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)))
        marks.answer = {}
        marks.tracker.notePassable(5)
        marks.tracker.notePassable(6)
        marks.answer = { throw IOException("offline") }
        marks.tracker.setActive(false)
        pass(60_000)
        assertEquals(listOf(0L to 5L, 0L to 6L), marks.sent)
    }

    @Test
    fun aReconnectAwayFromTheFeedEndsThePauseForTheReturn() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        pass(7_000)
        marks.answer = {}
        marks.tracker.setActive(false)
        marks.tracker.retryFailed()
        marks.tracker.setActive(true)
        runCurrent()
        assertEquals(listOf(0L, 2_000L, 6_000L, 7_000L), marks.sent.map { it.first })
    }

    @Test
    fun aRowAlreadySeenForASecondIsNotTimedAgainAfterAFailedMark() = runTest {
        val marks = Marks(this)
        marks.tracker.update(5, onScreen = true)
        pass(500)
        marks.tracker.update(6, onScreen = true)
        // 5 fails at 1000, 6 has had its second at 1500.
        pass(1_000)
        marks.answer = {}
        marks.tracker.update(6, onScreen = false)
        marks.tracker.update(6, onScreen = true)
        pass(1_500)
        assertEquals(listOf(1_000L to 5L, 3_000L to 6L), marks.sent)
    }

    @Test
    fun disposeStopsTheTimer() = runTest {
        for (sending in listOf(true, false)) {
            val marks = Marks(this)
            marks.tracker.notePassable(5)
            runCurrent()
            marks.tracker.notePassable(6)
            marks.tracker.dispose(sending)
            runCurrent()
            assertEquals(0, backgroundScope.coroutineContext.job.children.count())
            marks.tracker.retryFailed()
            pass(60_000)
            assertEquals(listOf(5L), marks.seqs)
            // The one last attempt of a visit, as before.
            assertEquals(if (sending) listOf(6L) else emptyList(), marks.exitSent)
        }
    }

    @Test
    fun aMarkThatFailsAfterDisposeStartsNoTimer() = runTest {
        val marks = Marks(this)
        marks.answer = {
            delay(1_000)
            throw IOException("offline")
        }
        marks.tracker.notePassable(5)
        runCurrent()
        marks.tracker.dispose(sending = false)
        pass(1_000)
        assertEquals(listOf(5L), marks.seqs)
        assertEquals(0, backgroundScope.coroutineContext.job.children.count())
    }

    @Test
    fun aMarkThatFailsThoughTheServerHasItStartsNoPause() = runTest {
        val marks = Marks(this)
        marks.answer = {
            delay(1_000)
            throw IOException("the answer was lost")
        }
        marks.tracker.notePassable(5)
        pass(900)
        marks.tracker.setReadThrough(5)
        pass(200)
        marks.tracker.notePassable(6)
        runCurrent()
        assertEquals(listOf(0L to 5L, 1_100L to 6L), marks.sent)
    }

    @Test
    fun aMarkSentAfterTheReconnectWaitsItsPause() = runTest {
        val marks = Marks(this)
        marks.tracker.notePassable(5)
        pass(1_000)
        marks.tracker.retryFailed()
        pass(1_999)
        assertEquals(listOf(0L, 1_000L), marks.sent.map { it.first })
        pass(1)
        assertEquals(listOf(0L, 1_000L, 3_000L), marks.sent.map { it.first })
    }
}
