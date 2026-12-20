package app.mobile

import app.mobile.chats.ChannelReadPosition
import app.mobile.chats.OwnMessageEffect
import app.mobile.chats.UnreadChange
import app.mobile.chats.UnreadLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlin.math.max
import kotlin.random.Random
import org.junit.Test

/** Pure counter reconciliation: events, mentions, list answers and reads in any order (UL-789). */
class UnreadStateTest {
    private fun ledger(pointer: Long = 10, unread: Int = 0, mentions: Int = 0) =
        UnreadLedger.seeded(ChannelReadPosition(pointer, unread, mentions))

    @Test
    fun aForeignMessageAddsAtMostOnePerPosition() {
        val ledger = ledger()

        assertEquals(UnreadChange.UNCERTAIN, ledger.message(16, at = 1))
        assertEquals(ChannelReadPosition(10, 1, 0), ledger.state)
        assertEquals(UnreadChange.NONE, ledger.message(16, at = 2))
        assertEquals(ChannelReadPosition(10, 1, 0), ledger.state)
    }

    @Test
    fun aMentionAndItsMessageAreOnePositionInEitherOrder() {
        val mentionFirst = ledger()
        assertEquals(UnreadChange.UNCERTAIN, mentionFirst.message(12, mentionsReader = true, at = 1))
        assertEquals(ChannelReadPosition(10, 1, 1), mentionFirst.state)
        assertEquals(UnreadChange.NONE, mentionFirst.message(12, at = 2))
        assertEquals(ChannelReadPosition(10, 1, 1), mentionFirst.state)

        val messageFirst = ledger()
        assertEquals(UnreadChange.UNCERTAIN, messageFirst.message(12, at = 1))
        assertEquals(ChannelReadPosition(10, 1, 0), messageFirst.state)
        assertEquals(UnreadChange.EXACT, messageFirst.message(12, mentionsReader = true, at = 2))
        assertEquals(ChannelReadPosition(10, 1, 1), messageFirst.state)
    }

    @Test
    fun anOwnMessageMovesOnlyAcrossProvenOwnPositions() {
        val ledger = ledger()
        assertEquals(OwnMessageEffect.UNCERTAIN, ledger.ownMessage(12))
        assertEquals(10L, ledger.state?.lastReadSeq)

        assertEquals(OwnMessageEffect.MOVED, ledger.ownMessage(11))
        assertEquals(12L, ledger.state?.lastReadSeq)
    }

    @Test
    fun anOwnMessageIsBlockedByAKnownForeignOne() {
        val ledger = ledger()
        ledger.message(11, at = 1)

        assertEquals(OwnMessageEffect.BLOCKED, ledger.ownMessage(12))
        assertEquals(ChannelReadPosition(10, 1, 0), ledger.state)
    }

    @Test
    fun aListLowersAnInflatedCountWithoutDroppingLaterArrivals() {
        // Position 10 is the reader's own but unknown here; the optimistic count is too high.
        val ledger = ledger(pointer = 9, unread = 1)
        assertEquals(UnreadChange.UNCERTAIN, ledger.message(11, at = 1))
        assertEquals(ChannelReadPosition(9, 2, 0), ledger.state)

        assertEquals(UnreadChange.EXACT, ledger.loaded(ChannelReadPosition(9, 1, 0), requestedAt = 1))
        assertEquals(ChannelReadPosition(9, 1, 0), ledger.state)

        // An event after the answer's request still survives it.
        ledger.message(12, at = 2)
        ledger.loaded(ChannelReadPosition(9, 1, 0), requestedAt = 1)
        assertEquals(ChannelReadPosition(9, 2, 0), ledger.state)
    }

    @Test
    fun aListAnswerMayAlreadyContainAMessageWhoseEventArrivesLater() {
        val ledger = ledger(pointer = 9, unread = 1)
        ledger.message(11, at = 1)
        ledger.loaded(ChannelReadPosition(9, 3, 1), requestedAt = 1)
        ledger.message(12, at = 2)

        assertEquals(ChannelReadPosition(9, 3, 1), ledger.state)
    }

    @Test
    fun aMentionTheListAlreadyCountedIsNotAddedByItsLateEvent() {
        val ledger = ledger(pointer = 9, unread = 0)
        ledger.message(10, at = 1)
        ledger.message(11, at = 2)
        // The list was asked for after message 11, so it counts that message and its mention.
        ledger.loaded(ChannelReadPosition(9, 2, 1), requestedAt = 2)

        ledger.message(11, mentionsReader = true, at = 3)

        assertEquals(ChannelReadPosition(9, 2, 1), ledger.state)
    }

    @Test
    fun aMessageAMarkAnswerAlreadyCountedIsNotAddedByItsLateEvent() {
        val late = ledger(pointer = 9, unread = 1)
        late.read(10, unreadCount = 1, mentionCount = 0)
        late.message(11, at = 1)
        assertEquals(1, late.state?.unreadCount)

        val early = ledger(pointer = 9, unread = 1)
        early.message(11, at = 1)
        early.read(10, unreadCount = 1, mentionCount = 0)
        assertEquals(1, early.state?.unreadCount)
    }

    @Test
    fun aMessageAfterTheAnswerIsStillAddedInEitherOrder() {
        val list = ledger(pointer = 9, unread = 1)
        list.message(11, at = 1)
        list.loaded(ChannelReadPosition(9, 1, 0), requestedAt = 0)
        assertEquals(2, list.state?.unreadCount)

        val mark = ledger(pointer = 9, unread = 1)
        mark.message(11, at = 1)
        mark.read(10, unreadCount = 0, mentionCount = 0)
        assertEquals(1, mark.state?.unreadCount)
    }

    @Test
    fun aReadAtANewerPointerWinsAndAnOlderOneIsIgnored() {
        val ledger = ledger()
        ledger.message(11, at = 1)
        ledger.message(12, at = 2)

        assertEquals(UnreadChange.EXACT, ledger.read(12, unreadCount = 1, mentionCount = 0))
        assertEquals(ChannelReadPosition(12, 1, 0), ledger.state)
        assertEquals(UnreadChange.NONE, ledger.read(11, unreadCount = 5, mentionCount = 3))
        assertEquals(ChannelReadPosition(12, 1, 0), ledger.state)
    }

    @Test
    fun aReadWithoutCountsSubtractsOnlyKnownForeignPositions() {
        val ledger = ledger(unread = 3, mentions = 1)
        ledger.message(11, at = 1)

        // Nobody told about 12: it may have been unread, so only a list can settle the count.
        assertEquals(UnreadChange.UNCERTAIN, ledger.read(12, unreadCount = null, mentionCount = null))
        assertEquals(ChannelReadPosition(12, 2, 1), ledger.state)

        val known = ledger(unread = 3)
        known.message(11, at = 1)
        assertEquals(UnreadChange.EXACT, known.read(11, unreadCount = null, mentionCount = null))
    }

    @Test
    fun aStoredCountThatIsTooHighDoesNotMakeTheServersLookOld() {
        val ledger = ledger(pointer = 9, unread = 7, mentions = 2)

        assertEquals(UnreadChange.EXACT, ledger.loaded(ChannelReadPosition(9, 1, 0), requestedAt = 0))

        assertEquals(ChannelReadPosition(9, 1, 0), ledger.state)
    }

    @Test
    fun mentionsNeverExceedAnUnreadCountThatCameAlone() {
        val ledger = ledger(unread = 5, mentions = 4)

        assertEquals(UnreadChange.UNCERTAIN, ledger.read(13, unreadCount = 2, mentionCount = null))

        assertEquals(ChannelReadPosition(13, 2, 2), ledger.state)
    }

    @Test
    fun aReadWithoutAMentionCountKeepsTheMentionsKnownAboveIt() {
        val ledger = ledger(pointer = 9)
        ledger.message(10, at = 1)
        ledger.message(11, mentionsReader = true, at = 2)
        ledger.loaded(ChannelReadPosition(9, 2, 1), requestedAt = 2)
        // An edit mentions the reader in 10; the count of one does not have it yet.
        ledger.message(10, mentionsReader = true, at = 3)

        ledger.read(10, unreadCount = 1, mentionCount = null)

        assertEquals(ChannelReadPosition(10, 1, 1), ledger.state)
    }

    @Test
    fun aReadWithoutAMentionCountIsAGuessEvenWhenNoneIsLeft() {
        val ledger = ledger(pointer = 9)
        ledger.message(10, mentionsReader = true, at = 1)
        // The one the list counts may be another: 10 may have been deleted and a later one missed.
        ledger.loaded(ChannelReadPosition(9, 3, 1), requestedAt = 1)

        assertEquals(UnreadChange.UNCERTAIN, ledger.read(10, unreadCount = 2, mentionCount = null))

        assertEquals(ChannelReadPosition(10, 2, 0), ledger.state)
    }

    @Test
    fun aMentionEventAfterItsMessageWasDeletedIsNotCounted() {
        val ledger = ledger()
        ledger.message(11, at = 1)
        ledger.messageDeleted(11)

        ledger.message(11, mentionsReader = true, at = 2)

        // The position stays unread, as on the server.
        assertEquals(ChannelReadPosition(10, 1, 0), ledger.state)
    }

    @Test
    fun aMentionOfACountedMessageIsNotAddedButAskedAbout() {
        val ledger = ledger(pointer = 9)
        ledger.message(10, at = 1)
        ledger.loaded(ChannelReadPosition(9, 1, 0), requestedAt = 1)

        // Either the list had it, or an edit has just added it: the server knows.
        assertEquals(UnreadChange.UNCERTAIN, ledger.message(10, mentionsReader = true, at = 2))
        assertEquals(ChannelReadPosition(9, 1, 0), ledger.state)
    }

    @Test
    fun aMentionEventWhoseMessageTheListCountedIsNotAddedEvenWhenItComesFirst() {
        val ledger = UnreadLedger.empty()
        ledger.loaded(ChannelReadPosition(9, 3, 1), requestedAt = 0)

        assertEquals(UnreadChange.UNCERTAIN, ledger.message(12, mentionsReader = true, at = 1))

        assertEquals(ChannelReadPosition(9, 3, 1), ledger.state)
    }

    @Test
    fun aRepeatedReadWithALowerCountAsksForTheList() {
        val ledger = ledger(pointer = 12, unread = 2)
        assertEquals(UnreadChange.UNCERTAIN, ledger.read(12, unreadCount = 0, mentionCount = 0))

        // A live message since the read explains the difference.
        val live = ledger(pointer = 12)
        live.message(13, at = 1)
        assertEquals(UnreadChange.NONE, live.read(12, unreadCount = 0, mentionCount = 0))
    }

    private enum class ModelKind { FOREIGN, MENTION, OWN }

    private sealed interface ModelEvent {
        data class Message(val seq: Long, val own: Boolean) : ModelEvent
        data class Mention(val seq: Long) : ModelEvent
        data class Read(val answer: ModelAnswer) : ModelEvent
    }

    private data class ModelAnswer(val state: ChannelReadPosition, val newest: Long)

    /** The server as the api defines it, and a client that hears of it late and in pieces. */
    private class UnreadModel {
        val log = mutableListOf<ModelKind>()
        var pointer = 0L
        val events = mutableListOf<ModelEvent>()
        val markAnswers = mutableListOf<ModelAnswer>()
        var listRequestedAt: Long? = null
        var listAnswer: ModelAnswer? = null
        val ledger = UnreadLedger.empty()
        var clock = 0L
        /** What the client was told of, by an event or inside an answer it applied. */
        val told = mutableSetOf<Long>()
        val toldMentions = mutableSetOf<Long>()

        fun positions(above: Long, through: Long, match: (ModelKind) -> Boolean): Set<Long> {
            if (through <= above) return emptySet()
            return (above + 1..through).filter { match(log[(it - 1).toInt()]) }.toSet()
        }

        fun answer(): ModelAnswer {
            val newest = log.size.toLong()
            return ModelAnswer(
                ChannelReadPosition(
                    pointer,
                    positions(pointer, newest) { it != ModelKind.OWN }.size,
                    positions(pointer, newest) { it == ModelKind.MENTION }.size,
                ),
                newest,
            )
        }

        fun post(kind: ModelKind, eventLost: Boolean) {
            val seq = log.size.toLong() + 1
            val free = positions(pointer, seq - 1) { it != ModelKind.OWN }.isEmpty()
            log += kind
            if (kind == ModelKind.OWN && free) pointer = seq
            if (!eventLost) events += ModelEvent.Message(seq, own = kind == ModelKind.OWN)
            if (kind == ModelKind.MENTION) events += ModelEvent.Mention(seq)
        }

        fun mark(seq: Long) {
            pointer = max(pointer, seq)
            events += ModelEvent.Read(answer())
            markAnswers += answer()
        }

        fun tell(answer: ModelAnswer) {
            told += positions(0, answer.newest) { it != ModelKind.OWN }
            toldMentions += positions(0, answer.newest) { it == ModelKind.MENTION }
        }

        fun applyMark(answer: ModelAnswer) {
            val change = ledger.read(answer.state.lastReadSeq, answer.state.unreadCount, answer.state.mentionCount)
            if (change != UnreadChange.NONE) tell(answer)
        }

        fun handle(event: ModelEvent) {
            when (event) {
                is ModelEvent.Message -> if (event.own) {
                    ledger.ownMessage(event.seq)
                } else {
                    clock++
                    ledger.message(event.seq, at = clock)
                    told += event.seq
                }
                is ModelEvent.Mention -> {
                    clock++
                    ledger.message(event.seq, mentionsReader = true, at = clock)
                    told += event.seq
                    toldMentions += event.seq
                }
                is ModelEvent.Read -> applyMark(event.answer)
            }
        }

        fun applyList() {
            val requestedAt = listRequestedAt ?: return
            val answer = listAnswer ?: return
            if (ledger.loaded(answer.state, requestedAt) != UnreadChange.NONE) tell(answer)
            listRequestedAt = null
            listAnswer = null
        }

        fun step(shuffled: Boolean, ownEventsLost: Boolean, random: Random) {
            when (random.nextInt(12)) {
                0, 1 -> post(ModelKind.FOREIGN, eventLost = false)
                2 -> post(ModelKind.MENTION, eventLost = false)
                3 -> post(ModelKind.OWN, eventLost = ownEventsLost && random.nextBoolean())
                4 -> if (log.isNotEmpty()) mark(random.nextLong(1, log.size.toLong() + 1))
                5 -> if (listRequestedAt == null) listRequestedAt = clock
                6 -> if (listRequestedAt != null && listAnswer == null) listAnswer = answer()
                7 -> applyList()
                8 -> if (markAnswers.isNotEmpty()) applyMark(markAnswers.removeFirst())
                else -> {
                    if (events.isEmpty()) return
                    val index = if (shuffled) random.nextInt(events.size) else 0
                    handle(events.removeAt(index))
                }
            }
        }
    }

    @Test
    fun randomizedOrdersNeverHideAMessageAndSettleOnTheServerCount() {
        for (shuffled in listOf(false, true)) for (ownEventsLost in listOf(false, true)) {
            for (seed in 1L..1_500L) {
                val random = Random(seed)
                val model = UnreadModel()
                var failed = false
                for (step in 0 until 60) {
                    model.step(shuffled, ownEventsLost, random)
                    val state = model.ledger.state ?: continue
                    val told = model.told.count { it > state.lastReadSeq }
                    val mentions = model.toldMentions.count { it > state.lastReadSeq }
                    val hidden = state.unreadCount < told || state.mentionCount < mentions
                    assertFalse("too low: seed $seed, step $step, $state, told $told, mentions $mentions", hidden)
                    // Events in order and no own message missed: the count is exact at every step.
                    val exact = shuffled || ownEventsLost || state.unreadCount == told
                    assertTrue("not exact: seed $seed, step $step, $state, told $told", exact)
                    if (hidden || !exact) {
                        failed = true
                        break
                    }
                }
                if (failed) return

                while (model.events.isNotEmpty()) model.handle(model.events.removeFirst())
                model.applyList()
                model.listRequestedAt = model.clock
                model.listAnswer = model.answer()
                model.applyList()

                // The local pointer may stand ahead of the server's, over the reader's own messages.
                val local = model.ledger.state
                val server = model.answer().state
                val between = model.positions(server.lastReadSeq, local?.lastReadSeq ?: 0) { it != ModelKind.OWN }
                val settled = between.isEmpty() && (local?.lastReadSeq ?: -1) >= server.lastReadSeq &&
                    local?.unreadCount == server.unreadCount && local.mentionCount == server.mentionCount
                assertTrue("not settled: seed $seed, ${model.ledger.state}, ${model.answer().state}", settled)
                if (!settled) return
            }
        }
    }

    @Test
    fun aMentionAddedAfterTheListWasAskedForIsKeptAndDoubted() {
        val ledger = ledger(pointer = 9)
        ledger.message(10, at = 1)
        // The list is asked for at 2; an edit adds the mention before its answer comes.
        ledger.message(10, mentionsReader = true, at = 3)

        assertEquals(UnreadChange.UNCERTAIN, ledger.loaded(ChannelReadPosition(9, 1, 0), requestedAt = 2))
        assertEquals(ChannelReadPosition(9, 1, 1), ledger.state)
        assertEquals(UnreadChange.EXACT, ledger.loaded(ChannelReadPosition(9, 1, 1), requestedAt = 4))
        assertEquals(ChannelReadPosition(9, 1, 1), ledger.state)
    }

    @Test
    fun anOwnPositionAlreadyReadProvesNothingAboutALaterOne() {
        val ledger = ledger(pointer = 10, unread = 2)
        assertEquals(OwnMessageEffect.BLOCKED, ledger.ownMessage(10))

        // 11 and 12 were missed: nobody here knows that 11 was one of the two.
        assertEquals(UnreadChange.UNCERTAIN, ledger.read(11, unreadCount = null, mentionCount = null))
    }
}
