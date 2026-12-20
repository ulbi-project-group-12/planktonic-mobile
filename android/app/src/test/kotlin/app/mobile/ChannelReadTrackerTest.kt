package app.mobile

import app.mobile.chats.ChannelReadTracker
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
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
    fun aFailedMarkWaitsForAnEventRatherThanLooping() = runTest {
        val sent = mutableListOf<Long>()
        var fail = true
        val tracker = ChannelReadTracker(true, 10, 1_000, 1_000, backgroundScope, {
            sent += it
            if (fail) throw IOException("offline")
        })
        tracker.update(11, onScreen = true)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(11L), sent)

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(11L), sent)

        fail = false
        tracker.retryFailed()
        runCurrent()
        assertEquals(listOf(11L, 11L), sent)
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
        advanceTimeBy(10_000)

        assertEquals(listOf(11L, 11L), sent)
    }
}
