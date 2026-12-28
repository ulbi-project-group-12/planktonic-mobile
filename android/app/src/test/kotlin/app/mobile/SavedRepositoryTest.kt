package app.mobile

import app.mobile.chats.SavedNotice.Kind
import app.mobile.chats.SavedRepository
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

/** The marks of saved messages and the writes (UL-606). The rules are those of `SavedMessagesTests.swift`. */
class SavedRepositoryTest {
    private fun SavedWorld.saves(vararg seqs: Long) = seqs.forEach { server.set(it, on = true) }

    private fun limited(millis: Long? = null) = httpError(429, if (millis == null) "{}" else """{"retryAfterMs":$millis}""")

    // Reading.

    @Test
    fun nothingIsSaidBeforeTheReadIsAnswered() = savedWorld {
        saves(2)
        val next = hold()
        open()
        assertEquals(listOf(null, null, null, null), marks())
        answer(next)
        assertEquals(listOf(false, true, false, false), marks())
        // Another screen of the same channel.
        open()
        assertEquals(1, server.count("ids general"))
    }

    @Test
    fun aFailedReadLeavesItUnknownAndTheLastOneStanding() = savedWorld {
        saves(2)
        server.failures += IOException()
        open()
        assertEquals(listOf(null, null, null, null), marks())
        later(3_600_000)
        assertEquals(1, server.count("ids general"))
        saved.close(channel)
        open()
        assertEquals(listOf(false, true, false, false), marks())
        saved.close(channel)
        server.failures += httpError(503)
        open()
        assertEquals(listOf(false, true, false, false), marks())
    }

    @Test
    fun anOlderAnswerNeverReplacesANewerOne() = savedWorld {
        val next = hold()
        open()
        disconnect()
        saves(3)
        connect()
        answer(next + 1)
        assertEquals(listOf(false, false, true, false), marks())
        answer(next)
        assertEquals(listOf(false, false, true, false), marks())
        // Nor does an older failure end the newer read.
        server.failures += noChannel()
        disconnect()
        connect()
        disconnect()
        saves(4)
        connect()
        answer(next + 2)
        assertEquals(listOf(false, false, true, false), marks())
        assertEquals(next + 4, server.asked.size)
        answer(next + 3)
        assertEquals(listOf(false, false, true, true), marks())
    }

    @Test
    fun aReconnectReadsTheChannelsOnScreen() = savedWorld {
        open()
        open(DM)
        saved.close("$DM")
        saves(1, 101)
        disconnect()
        connect()
        assertEquals(true, mark(1))
        assertEquals(false, mark(101))
        assertEquals(1, server.count("ids bob"))
    }

    @Test
    fun aRecoveredServerIsAskedOnceMore() = savedWorld {
        saves(1)
        server.failures += httpError(503)
        open()
        saved.recovered("other")
        now()
        assertEquals(1, server.count("ids general"))
        saved.recovered("team")
        now()
        assertEquals(true, mark(1))
        // Also when the read is still out.
        saved.close(channel)
        server.failures += httpError(503)
        val next = hold()
        open()
        saved.recovered("team")
        server.holds = false
        answer(next)
        assertEquals(4, server.count("ids general"))
        later(3_600_000)
        assertEquals(4, server.count("ids general"))
    }

    // Writing.

    @Test
    fun saveAndRemoveShowAtOnceAndAreReadAgain() = savedWorld {
        open()
        val next = hold()
        set(2, on = true)
        assertEquals(true, mark(2))
        answer(next)
        assertEquals(true, mark(2))
        assertEquals("ids general", server.names().last())
        answer(next + 1)
        set(2, on = false)
        assertEquals(false, mark(2))
        answerAll()
        assertEquals(false, mark(2))
        assertEquals(emptyList<Long>(), server.all())
        assertEquals(emptyList<Kind>(), notices)
    }

    @Test
    fun removeTappedWhileSaveIsOutReachesTheServerAfterIt() = savedWorld {
        open()
        val next = hold()
        set(2, on = true)
        set(2, on = false)
        assertEquals(false, mark(2))
        assertEquals(next + 1, server.asked.size)
        answer(next)
        assertEquals(listOf("save 2", "remove 2"), server.names().drop(next))
        assertEquals(false, mark(2))
        answerAll()
        assertEquals(emptyList<Long>(), server.all())
        assertEquals(false, mark(2))
    }

    @Test
    fun quickPressesEndAtTheLastWish() = savedWorld {
        open()
        val next = hold()
        for (on in listOf(true, false, true, true)) set(2, on)
        assertEquals(true, mark(2))
        answerAll()
        // The last ones are what the first request asks for already.
        assertEquals(listOf("save 2", "ids general"), server.names().drop(next))
        assertEquals(listOf(2L), server.all())
        assertEquals(true, mark(2))
    }

    @Test
    fun theLastWishGoesOutAlsoAfterAFailureAndOnlyItsEndIsTold() = savedWorld {
        for (failure in listOf(httpError(400), IOException(), limited(1_000), httpError(500))) {
            saves(2)
            val told = notices.size
            server.writes += failure to false
            val next = hold()
            set(2, on = true)
            set(2, on = false)
            answer(next)
            assertEquals("remove 2", server.names().last())
            answerAll()
            assertEquals(emptyList<Long>(), server.all())
            assertEquals(told, notices.size)
            assertEquals(false, mark(2))
            later(5_000)
        }
    }

    @Test
    fun aFailedWriteFallsBackToWhatTheServerConfirmed_notToAnEarlierGuess() = savedWorld {
        saves(2)
        open()
        server.writes += httpError(400) to false
        set(2, on = false)
        assertEquals(true, mark(2))
        server.writes += httpError(400) to false
        set(3, on = true)
        assertEquals(false, mark(3))
        assertEquals(listOf(Kind.REMOVE_FAILED, Kind.SAVE_FAILED), notices)
        // Nothing was known before, and nothing is after it.
        server.failures += IOException()
        open(DM)
        server.failures += IOException()
        server.writes += httpError(400) to false
        set(101, on = true)
        assertNull(mark(101))
    }

    @Test
    fun aReadDuringAWriteSaysNothingOfItsMessage_theSettleReadsAgain() = savedWorld {
        saves(1)
        open()
        server.isSlow = true
        val next = hold()
        set(2, on = true)
        disconnect()
        connect()
        // The server had not done it when it was asked.
        answer(next + 1)
        assertEquals(listOf(true, true, false, false), marks())
        answer(next)
        assertEquals(true, mark(2))
        assertEquals(listOf("save 2", "ids general", "ids general"), server.names().drop(next))
        // Somebody removed it on another device meanwhile: the last read tells.
        answer(next + 2)
        assertEquals(true, mark(2))
        // The same with the write answered first.
        set(2, on = false)
        disconnect()
        connect()
        answer(next + 3)
        answer(next + 4)
        assertEquals(false, mark(2))
        server.set(2, on = true)
        answerAll()
        assertEquals(false, mark(2))
    }

    @Test
    fun writesBeforeAnyListAreKnownUntilAListLoads() = savedWorld {
        server.failures += listOf(IOException(), IOException())
        open()
        set(2, on = true)
        assertEquals(listOf(null, true, null, null), marks())
        server.set(2, on = false)
        disconnect()
        connect()
        assertEquals(listOf(false, false, false, false), marks())
    }

    @Test
    fun aLostAnswerIsSettledByALaterRead() = savedWorld {
        open()
        for (isDone in listOf(true, false)) for (failure in listOf(IOException(), httpError(408), httpError(502))) {
            server.set(2, on = false)
            val told = notices.size
            server.writes += failure to isDone
            val next = hold()
            set(2, on = true)
            answer(next)
            // Neither saved nor not saved.
            assertNull(mark(2))
            assertEquals(told, notices.size)
            answer(next + 1)
            assertEquals(isDone, mark(2))
            assertEquals(if (isDone) emptyList() else listOf(Kind.SAVE_FAILED), notices.drop(told))
            server.holds = false
            later(1_000)
        }
    }

    @Test
    fun aLostAnswerIsUnclearWhenNothingCanBeRead() = savedWorld {
        open()
        server.writes += IOException() to true
        server.failures += IOException()
        set(2, on = true)
        assertEquals(listOf(Kind.UNCLEAR), notices)
        assertNull(mark(2))
        assertEquals(false, mark(1))
        // A read that was out before the answer was lost is not enough.
        disconnect()
        connect()
        assertEquals(true, mark(2))
        server.isSlow = true
        server.writes += IOException() to true
        val next = hold()
        set(2, on = false)
        disconnect()
        connect()
        answer(next)
        answer(next + 1)
        assertNull(mark(2))
        answer(next + 2)
        assertEquals(false, mark(2))
        assertEquals(listOf(Kind.UNCLEAR), notices)
    }

    @Test
    fun aLostAnswerIsReadAlsoWithoutTheChannelOnScreen() = savedWorld {
        server.writes += IOException() to false
        set(101, on = false)
        assertEquals(listOf("remove 101", "ids bob"), server.names())
        assertEquals(false, mark(101))
        assertEquals(emptyList<Kind>(), notices)
    }

    @Test
    fun aPressAfterALostAnswerIsANewRequest() = savedWorld {
        open()
        server.writes += IOException() to false
        val next = hold()
        set(2, on = true)
        answer(next)
        set(2, on = true)
        assertEquals(listOf("save 2", "ids general", "save 2"), server.names().drop(next))
        assertEquals(true, mark(2))
        answerAll()
        assertEquals(listOf(2L), server.all())
        assertEquals(true, mark(2))
        assertEquals(emptyList<Kind>(), notices)
    }

    @Test
    fun aMessageThatIsGoneIsNoLossOfTheChannel() = savedWorld {
        saves(1)
        open()
        somebodyDeletes(2)
        api.listFailure = { IOException() }
        server.failures += IOException()
        set(2, on = true)
        assertEquals(listOf(Kind.MESSAGE_GONE), notices)
        assertEquals(listOf(true, false, false, false), marks())
        assertFalse(messages.reactions.isRefused(channel))
        server.writes += noMessage() to true
        set(1, on = false)
        assertEquals(false, mark(1))
        assertEquals(1, notices.size)
    }

    // Too many requests.

    @Test
    fun a429HoldsTheReadsAndNotThePresses() = savedWorld {
        open()
        server.writes += limited(20_000) to false
        set(2, on = true)
        assertEquals(listOf(Kind.SAVE_FAILED), notices)
        assertEquals(false, mark(2))
        val asked = server.asked.size
        open(DM)
        disconnect()
        connect()
        assertEquals(asked, server.asked.size)
        set(3, on = true)
        assertEquals(listOf("save 3"), server.names().drop(asked))
        assertEquals(true, mark(3))
        later(19_000)
        assertEquals(asked + 1, server.asked.size)
        later(1_000)
        assertEquals(setOf("ids general", "ids bob"), server.names().drop(asked + 1).toSet())
        later(3_600_000)
        assertEquals(asked + 3, server.asked.size)
    }

    @Test
    fun aLostAnswerDuringThePauseIsToldAtOnce() = savedWorld {
        open()
        server.writes += listOf(IOException() to true, limited(20_000) to false, IOException() to true)
        val next = hold()
        set(1, on = true)
        answer(next)
        set(3, on = true)
        // The read is out already: it tells of the first one.
        answer(next + 2)
        assertEquals(listOf(Kind.SAVE_FAILED), notices)
        answer(next + 1)
        assertEquals(true, mark(1))
        server.holds = false
        set(4, on = true)
        assertEquals(listOf(Kind.SAVE_FAILED, Kind.UNCLEAR), notices)
        assertNull(mark(4))
        later(20_000)
        assertEquals(true, mark(4))
    }

    /** It waited for a read behind the one that is out. */
    @Test
    fun aPauseThatBeginsLaterEndsTheWaitToo() = savedWorld {
        val next = hold()
        open()
        server.writes += listOf(IOException() to true, limited(20_000) to false)
        set(1, on = true)
        set(3, on = true)
        answer(next + 1)
        assertEquals(emptyList<Kind>(), notices)
        answer(next + 2)
        assertEquals(setOf(Kind.UNCLEAR, Kind.SAVE_FAILED), notices.toSet())
        answer(next)
        assertNull(mark(1))
        server.holds = false
        later(20_000)
        assertEquals(true, mark(1))
        assertEquals(2, notices.size)
    }

    @Test
    fun aPauseEndsWithTheSignIn() = savedWorld {
        server.writes += limited(60_000) to false
        set(2, on = true)
        signOut()
        signIn("next")
        open()
        assertEquals(false, mark(2))
    }

    @Test
    fun withoutATimeFromTheServerThePausesGrow() = savedWorld {
        open()
        var pause = SavedRepository.FIRST_PAUSE_MS
        repeat(7) {
            server.writes += limited() to false
            set(2, on = true)
            val asked = server.count("ids general")
            disconnect()
            connect()
            server.failures += httpError(503)
            later(pause - 1)
            assertEquals("pause $it", asked, server.count("ids general"))
            later(1)
            assertEquals("pause $it", asked + 1, server.count("ids general"))
            pause = (pause * 2).coerceAtMost(SavedRepository.LONGEST_PAUSE_MS)
        }
        // An answer ends the row.
        disconnect()
        connect()
        server.writes += limited() to false
        set(2, on = true)
        val asked = server.count("ids general")
        disconnect()
        connect()
        later(SavedRepository.FIRST_PAUSE_MS)
        assertEquals(asked + 1, server.count("ids general"))
    }

    // The channel is lost.

    @Test
    fun aRefusalHidesTheMarksUntilALaterReadSucceeds() = savedWorld {
        saves(1)
        open()
        api.listFailure = { noChannel() }
        server.readable -= CHANNEL
        saved.close(channel)
        open()
        assertEquals(listOf(null, null, null, null), marks())
        assertTrue(messages.reactions.isRefused(channel))
        later(3_600_000)
        assertEquals(2, server.count("ids general"))
        // The feed can read it again.
        server.readable += CHANNEL
        api.listFailure = null
        messages.refreshLatest(channel)
        now()
        assertEquals(listOf(true, false, false, false), marks())
        assertEquals(3, server.count("ids general"))
    }

    @Test
    fun aRefusalHeardElsewhereHidesThemToo() = savedWorld {
        saves(1)
        open()
        val next = hold()
        disconnect()
        connect()
        messages.noteRefused(channel, messages.reactions.nextMoment())
        now()
        assertNull(mark(1))
        // Asked for before the refusal.
        answer(next)
        assertNull(mark(1))
        messages.refreshLatest(channel)
        now()
        answerAll()
        assertEquals(true, mark(1))
    }

    @Test
    fun anOlderRefusalSaysNothingAgainstALaterAnswer() = savedWorld {
        server.writes += noChannel() to false
        val next = hold()
        set(2, on = true)
        open()
        answer(next + 1)
        assertEquals(false, mark(1))
        answer(next)
        assertEquals(false, mark(1))
        assertFalse(messages.reactions.isRefused(channel))
        assertEquals(listOf(Kind.SAVE_FAILED), notices)
    }

    @Test
    fun aRefusalThatOnlyTheSavesGetIsNoLoop() = savedWorld {
        repeat(20) { server.failures += httpError(403) }
        open()
        repeat(5) { messages.refreshLatest(channel); now() }
        later(3_600_000)
        assertEquals(1 + SavedRepository.REFUSED_TRIES, server.count("ids general"))
        assertNull(mark(1))
    }

    @Test
    fun nothingOfARemovedChannelStays() = savedWorld {
        saves(1)
        open()
        val next = hold()
        disconnect()
        connect()
        set(2, on = true)
        set(2, on = false)
        repeat(2) { remove() }
        assertEquals(listOf(null, null, null, null), marks())
        answerAll()
        assertEquals(listOf(null, null, null, null), marks())
        assertEquals(listOf("ids general", "save 2"), server.names().drop(next))
        assertEquals(emptyList<Kind>(), notices)
        // In a list of chats again.
        server.readable += CHANNEL
        conversations.refresh("team")
        now()
        assertEquals(next + 2, server.asked.size)
        channelsApi.directMessages = { listOf(directMessage("Ada").copy(channelId = CHANNEL)) }
        repeat(2) { conversations.refresh("team") }
        now()
        assertEquals(listOf(true, true, false, false), marks())
        assertEquals(next + 3, server.asked.size)
        // Without a feed on screen nothing is read.
        saved.close(channel)
        messages.removeChannels(listOf(channel))
        conversations.refresh("team")
        now()
        assertEquals(next + 3, server.asked.size)
    }

    @Test
    fun aRemovalWithoutAnyWatcherYetIsSeenByTheNextRead() = savedWorld {
        saves(1)
        open()
        val next = hold()
        saved.close(channel)
        saved.open(channel)
        messages.removeChannels(listOf(channel))
        saved.close(channel)
        saved.open(channel)
        assertNull(mark(1))
        now()
        answer(next)
        assertNull(mark(1))
        answerAll()
        assertEquals(true, mark(1))
    }

    // Another person, another workspace.

    @Test
    fun queuedWritesAreNeverSentAfterSignOut() = savedWorld {
        open()
        val next = hold()
        set(2, on = true)
        set(2, on = false)
        signOut()
        assertEquals(listOf(null, null, null, null), marks())
        signIn("next")
        answerAll()
        assertEquals(listOf("save 2"), server.names().drop(next))
        assertEquals(emptyMap<Any, Any>(), saved.marks.value)
        assertEquals(emptyList<Kind>(), notices)
    }

    @Test
    fun aLateAnswerOfThePreviousAccountIsDropped() = savedWorld {
        saves(1)
        val next = hold()
        open()
        set(2, on = true)
        signOut()
        signIn("next")
        server.set(1, on = false)
        server.set(2, on = false)
        open()
        answer(next)
        answer(next + 1)
        assertEquals(listOf(null, null, null, null), marks())
        answerAll()
        assertEquals(listOf(false, false, false, false), marks())
    }

    /** The request of the account before is still out: the same press of the next one is no part of it. */
    @Test
    fun aPressDoesNotJoinOneOfThePreviousAccount() = savedWorld {
        val next = hold()
        set(2, on = true)
        signOut()
        signIn("next")
        set(2, on = true)
        assertEquals(listOf("save 2", "save 2"), server.names())
        answer(next)
        answerAll()
        assertEquals(listOf(2L), server.all())
    }

    @Test
    fun aRefusalOfThePreviousAccountIsDropped() = savedWorld {
        server.failures += noChannel()
        server.writes += limited(60_000) to false
        val next = hold()
        open()
        set(2, on = true)
        signOut()
        signIn("next")
        answer(next)
        answer(next + 1)
        assertFalse(messages.reactions.isRefused(channel))
        server.holds = false
        open()
        assertEquals(false, mark(2))
        assertEquals(emptyList<Kind>(), notices)
    }

    /** Between the clearing of a sign-out and its end: nothing of the press may wait for the next person. */
    @Test
    fun aPressDuringTheSignOutHoldsUpNoLaterOne() = savedWorld {
        tokens.signIns.change {
            saved.onSignOut()
            saved.set(channel, "${server.row(2).id}", on = true)
            tokens.save(null)
        }
        now()
        signIn("next")
        set(2, on = true)
        assertEquals(listOf("save 2"), server.names())
        assertEquals(listOf(2L), server.all())
    }

    /** The failure is told where the last press was. */
    @Test
    fun aPressFromAnotherWorkspaceTakesTheNoticeAlong() = savedWorld {
        saves(1)
        val slugs = mutableListOf<String?>()
        scope.launch { saved.notices.collect { slugs += it.slug } }
        val next = hold()
        set(1, on = false, fromList = true)
        workspaces.switchTo("other")
        now()
        server.writes += httpError(400) to false
        set(1, on = true, fromList = true)
        set(1, on = false, fromList = true)
        answer(next)
        server.set(1, on = true)
        answerAll()
        // The first request did it, so nothing is left to fail.
        assertEquals(emptyList<String?>(), slugs)
        hold()
        server.writes += httpError(400) to false
        workspaces.switchTo("team")
        now()
        set(1, on = false, fromList = true)
        workspaces.switchTo("other")
        now()
        set(1, on = false, fromList = true)
        answerAll()
        assertEquals(listOf<String?>("other"), slugs)
    }

    /** The channel and the person are the same, and the last press is the reader's word. */
    @Test
    fun aWishThatWaitsIsSentAlsoAfterAWorkspaceSwitch() = savedWorld {
        open()
        val next = hold()
        set(2, on = true)
        set(2, on = false)
        workspaces.switchTo("other")
        now()
        answerAll()
        assertEquals(listOf("save 2", "remove 2", "ids general"), server.names().drop(next))
        assertEquals(emptyList<Long>(), server.all())
        assertEquals(false, mark(2))
        assertEquals(emptyList<Kind>(), notices)
    }

    // Any order.

    /** Without failures the server and the mark end at the last wish, whatever the order of the answers. */
    @Test
    fun anyPressesEndAtTheLastWish() {
        for (seed in 1..300) {
            val random = Random(seed)
            savedWorld {
                val log = mutableListOf<String>()
                open()
                server.holds = true
                val wishes = mutableMapOf<Long, Boolean>()
                repeat(30) {
                    val out = server.asked.indices.filter { !server.asked[it].gate.isCompleted }
                    server.isSlow = random.nextBoolean()
                    when (random.nextInt(8)) {
                        in 0..3 -> {
                            val seq = random.nextLong(1, 4)
                            wishes[seq] = random.nextBoolean()
                            log += "$seq ${wishes[seq]}"
                            set(seq, wishes.getValue(seq))
                        }
                        4 -> { log += "reconnect"; disconnect(); connect() }
                        else -> out.randomOrNull(random)?.let { log += "answer ${server.asked[it].name}"; answer(it) }
                    }
                    for ((seq, wish) in wishes) assertEquals("seed $seed: $log", wish, mark(seq))
                }
                answerAll()
                for ((seq, wish) in wishes) {
                    assertEquals("seed $seed: $log", wish, seq in server.all())
                    assertEquals("seed $seed: $log", wish, mark(seq))
                }
                assertEquals(emptyList<Kind>(), notices)
            }
        }
    }
}
