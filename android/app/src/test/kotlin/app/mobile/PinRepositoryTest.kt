package app.mobile

import app.mobile.chats.ClosedChannels
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelPin
import app.mobile.chats.PinNotice.Kind
import app.mobile.chats.PinRepository
import app.mobile.chats.withPin
import app.mobile.chats.withoutPin
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.attachments
import app.mobile.data.local.previewBody
import app.mobile.realtime.ConnectionState
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pinned messages (UL-604), through the real realtime handler. The rules are those of `ChannelPinsTests.swift`. */
class PinRepositoryTest {
    private fun PinWorld.pinned(vararg seqs: Long) = seqs.forEach { server.set(it, on = true) }

    /** From now on every answer waits; returns the number of the next request. */
    private fun PinWorld.hold(): Int {
        server.holds = true
        return server.asked.size
    }

    private fun limited(millis: Long) = httpError(429, """{"retryAfterMs":$millis}""")

    private fun pinOf(seq: Long, at: Long) = ChannelPin(reactionRow().copy(id = "m$seq", seq = seq), at)

    @Test
    fun aPinHasOneCopyAndTheNewestIsFirst() {
        val list = listOf(pinOf(2, 20), pinOf(1, 10))
        assertEquals(listOf(3L, 2L, 1L), list.withPin(pinOf(3, 30)).map { it.message.seq })
        assertEquals(listOf(1L, 2L), list.withPin(pinOf(1, 30)).map { it.message.seq })
        assertEquals(listOf(2L, 3L, 1L), list.withPin(pinOf(3, 15)).map { it.message.seq })
        assertEquals(listOf(2L, 1L, 3L), list.withPin(pinOf(3, 5)).map { it.message.seq })
        assertEquals(listOf(2L), list.withoutPin("m1").map { it.message.seq })
    }

    @Test
    fun theListIsReadWhenTheChannelIsShown() = pinWorld(before = { pinned(1, 3) }) {
        assertEquals(listOf(3L, 1L), shown())
        assertEquals(1, server.lists())
        assertFalse(state!!.loading || state!!.failed)
        // Another screen of the same channel.
        open()
        pins.reload("${idOf("channel:other")}")
        now()
        assertEquals(1, server.lists())
        // The reader opens the list twice while it is read.
        val next = hold()
        repeat(3) { pins.reload(channel) }
        now()
        answer(next)
        assertEquals(2, server.lists())
    }

    @Test
    fun pinAndUnpinPatchAndRefetch() = pinWorld(before = { pinned(1) }) {
        val next = hold()
        pin(2)
        assertEquals(listOf(1L), shown())
        assertEquals(setOf("${idOf("message:2")}"), state!!.changing)
        answer(next)
        assertEquals(listOf(2L, 1L), shown())
        assertEquals(emptySet<String>(), state!!.changing)
        assertEquals("list", server.asked.last().name)
        answer(next + 1)
        unpin(1)
        answer(next + 2)
        assertEquals(listOf(2L), shown())
        assertEquals("list", server.asked.last().name)
        answer(next + 3)
        assertEquals(listOf(2L), shown())
        // Idempotent on the server.
        server.holds = false
        pin(2)
        unpin(4)
        assertEquals(listOf(2L), shown())
        assertEquals(emptyList<Kind>(), notices)
    }

    @Test
    fun aSecondTapWhileTheFirstIsOutSendsNothing() = pinWorld {
        val next = hold()
        pin(2)
        pin(2)
        assertEquals(listOf("pin 2"), server.writeNames())
        // Its event came: what the reader sees is pinned, so this is a new wish.
        hear("pin:added", added(2))
        assertEquals(emptySet<String>(), state!!.changing)
        unpin(2)
        assertEquals(listOf("pin 2", "unpin 2"), server.writeNames())
        server.holds = false
        for (index in next until server.asked.size) answer(index)
        assertEquals(emptyList<Long>(), shown())
        assertEquals(emptySet<String>(), state!!.changing)
    }

    @Test
    fun anAnswerNeverOverridesALaterEvent() = pinWorld {
        val next = hold()
        pin(2)
        somebodyUnpins(2)
        answer(next)
        assertEquals(emptyList<Long>(), shown())
    }

    @Test
    fun anOlderListAnswerNeverReplacesANewerOne() = pinWorld(before = { pinned(1) }) {
        val next = hold()
        pins.reload(channel)
        now()
        disconnect()
        server.set(2, on = true)
        connect()
        answer(next + 1)
        assertEquals(listOf(2L, 1L), shown())
        answer(next)
        assertEquals(listOf(2L, 1L), shown())
    }

    @Test
    fun aListReadBeforeAnEditDoesNotBringTheOldTextBack() = pinWorld(before = { pinned(1, 2) }) {
        val next = hold()
        pins.reload(channel)
        now()
        val old = api.server.first { it.seq == "1" }
        somebodyEdits(1, "new")
        assertEquals(listOf("m2", "new"), bodies())
        // An event that came late.
        hear("message:updated", message(old))
        answer(next)
        assertEquals(listOf("m2", "new"), bodies())
        assertEquals(next + 1, server.asked.size)
    }

    @Test
    fun anEditDuringTheFirstReadIsOverItsAnswer() = pinWorld(before = { pinned(1); hold() }) {
        somebodyEdits(1, "new")
        somebodyDeletes(2)
        answer(0)
        assertEquals(listOf("new"), bodies())
    }

    @Test
    fun aDeletionDuringTheReadIsOverItsAnswer() = pinWorld(before = { pinned(1, 2); hold() }) {
        somebodyDeletes(2)
        answer(0)
        assertEquals(listOf(1L), shown())
    }

    @Test
    fun anOlderCopyChangesNothing() = pinWorld(before = { pinned(1) }) {
        val old = api.server.first { it.seq == "1" }
        somebodyEdits(1, "new")
        hear("message:updated", message(old))
        assertEquals(listOf("new"), bodies())
        // Nor one in an event of the pin.
        hold()
        hear("pin:added", added(1) { it.copy(message = old) })
        assertEquals(listOf("new"), bodies())
    }

    @Test
    fun onlyALoadedListIsPatched() = pinWorld(before = { server.failure = { IOException() } }) {
        assertTrue(state!!.failed)
        somebodyPins(2)
        assertNull(state!!.pins)
        somebodyUnpins(2)
        somebodyEdits(1, "new")
        pin(3)
        assertNull(state!!.pins)
        assertEquals(4, server.lists())
    }

    @Test
    fun aPinEventPatchesAtOnceAndRefetches() = pinWorld(before = { pinned(1) }) {
        val next = hold()
        somebodyPins(2)
        assertEquals(listOf(2L, 1L), shown())
        assertEquals(next + 1, server.asked.size)
        answer(next)
        somebodyUnpins(1)
        assertEquals(listOf(2L), shown())
        assertEquals(next + 2, server.asked.size)
        assertEquals(listOf("m2"), bodies())
    }

    @Test
    fun anEventDuringTheReadIsLaidOverItsAnswer() = pinWorld(before = { pinned(1); hold() }) {
        somebodyPins(2)
        somebodyUnpins(1)
        answer(0)
        assertEquals(listOf(2L), shown())
        assertEquals(2, server.lists())
        // What was heard before the second read was asked for says nothing against its answer.
        answer(1)
        assertEquals(listOf(2L), shown())
        assertEquals(2, server.lists())
    }

    @Test
    fun eventsOutOfOrderEndAtTheServersList() = pinWorld {
        val next = hold()
        server.set(2, on = true)
        val added = added(2)
        server.set(2, on = false)
        hear("pin:removed", removed(2))
        hear("pin:added", added)
        assertEquals(listOf(2L), shown())
        answer(next)
        assertEquals(listOf(2L), shown())
        answer(next + 1)
        assertEquals(emptyList<Long>(), shown())
    }

    @Test
    fun aBurstOfEventsCostsOneReadMore() = pinWorld {
        val next = hold()
        repeat(20) { if (it % 2 == 0) somebodyPins(1) else somebodyUnpins(1) }
        assertEquals(next + 1, server.asked.size)
        answer(next)
        assertEquals(next + 2, server.asked.size)
        answer(next + 1)
        assertEquals(next + 2, server.asked.size)
    }

    @Test
    fun aDeletedMessageLeavesThePinsAndRefetches() = pinWorld(before = { pinned(1, 2) }) {
        val next = hold()
        somebodyDeletes(1)
        assertEquals(listOf(2L), shown())
        assertEquals(next + 1, server.asked.size)
        answer(next)
        // Not pinned: nothing to read.
        somebodyDeletes(3)
        somebodyEdits(4, "new")
        assertEquals(next + 1, server.asked.size)
    }

    @Test
    fun theReadersOwnEditAndDeletionReachThePins() = pinWorld(before = { pinned(1, 2) }) {
        messages.edit("$ADA", clientMsgId(1), "mine")
        now()
        api.server.replaceAll { if (it.seq == "1" || it.seq == "2") it.copy(authorId = ME) else it }
        messages.refreshLatest(channel)
        messages.edit("$ME", clientMsgId(1), "mine")
        now()
        assertEquals(listOf("m2", "mine"), bodies())
        messages.delete("$ME", clientMsgId(2))
        now()
        assertEquals(listOf(1L), shown())
    }

    private fun PinWorld.clientMsgId(seq: Long) = "${api.server.first { it.seq == "$seq" }.clientMsgId}"

    @Test
    fun theCopyReadAfterAConflictReachesThePins() = pinWorld(before = { pinned(1) }) {
        api.server.replaceAll { if (it.seq == "1") it.copy(authorId = ME) else it }
        messages.refreshLatest(channel)
        somebodyEdits(1, "elsewhere", heard = false)
        assertEquals(listOf("m1"), bodies())
        messages.edit("$ME", clientMsgId(1), "mine")
        now()
        assertEquals(listOf("elsewhere"), bodies())
        somebodyEdits(1, "again", heard = false)
        messages.readMessage(dao.messages.value.first { it.seq == 1L })
        now()
        assertEquals(listOf("again"), bodies())
    }

    @Test
    fun whatIsOfAnotherChannelOrNotReadableIsIgnored() = pinWorld(before = { pinned(1) }) {
        server.set(2, on = true)
        val other = idOf("channel:other")
        val lists = server.lists()
        hear("pin:added", added(2) { it.copy(channelId = other) })
        hear("pin:removed", removed(1, "$other"))
        hear("pin:added", buildJsonObject { put("pin", "?") })
        hear("pin:added", JsonObject(emptyMap()))
        hear("pin:removed", buildJsonObject { put("channelId", channel) })
        hear("message:deleted", message(api.server.first { it.seq == "1" }.copy(channelId = other, version = 2, deletedAt = api.server.first().createdAt)))
        assertEquals(listOf(1L), shown())
        assertEquals(lists, server.lists())
        // Without a place in the channel there is nothing to go to.
        hear("pin:added", added(2) { it.copy(message = it.message.copy(seq = "?")) })
        assertEquals(listOf(2L, 1L), shown())
        assertEquals(lists + 1, server.lists())
    }

    @Test
    fun aFailedReadIsNotRepeatedByItself() = pinWorld(before = { pinned(1); server.failures += httpError(503) }) {
        assertNull(shown())
        assertTrue(state!!.failed && !state!!.loading)
        later(3_600_000)
        assertEquals(1, server.lists())
        pins.reload(channel)
        now()
        assertEquals(listOf(1L), shown())
        assertFalse(state!!.failed)
        // A list that was read stays, and is said to be old.
        server.failures += IOException()
        pins.reload(channel)
        now()
        assertEquals(listOf(1L), shown())
        assertTrue(state!!.failed)
        assertEquals(emptyList<Kind>(), notices)
    }

    @Test
    fun aLimitedReadWaitsForTheServersTime() = pinWorld(before = { pinned(1); server.failures += httpError(429, """{"retryAfterMs":20000}""") }) {
        later(60_000)
        assertEquals(1, server.lists())
        server.failures += httpError(429, """{"retryAfterMs":20000}""")
        pins.reload(channel)
        now()
        somebodyPins(2)
        pins.reload(channel)
        connect()
        assertEquals(2, server.lists())
        // Nothing is on its way: the reader sees that, and not a wait.
        assertTrue(state!!.failed)
        assertFalse(state!!.loading)
        later(19_000)
        assertEquals(2, server.lists())
        later(2_000)
        assertEquals(3, server.lists())
        assertEquals(listOf(2L, 1L), shown())
    }

    /** UL-1122: nothing is on its way, and the pins of before the connect go. */
    @Test
    fun pinsThatAreHiddenDuringAPauseSayThatTheyFailed() = pinWorld(before = { pinned(1) }) {
        server.writes += limited(20_000) to false
        pin(2)
        connect()
        later(1_999)
        assertEquals(listOf(1L), shown())
        later(1)
        assertEquals(listOf(null, true, false), state!!.let { listOf(it.pins, it.failed, it.loading) })
        later(20_000)
        assertEquals(listOf(1L), shown())
        assertFalse(state!!.failed)
    }

    /** All of the server's time, also after a shorter one that came later. */
    @Test
    fun aLongPauseIsKeptToItsEnd() = pinWorld(before = { pinned(1); server.failures += limited(90_000) }) {
        server.writes += limited(5_000) to false
        pin(2)
        pins.reload(channel)
        later(89_000)
        assertEquals(1, server.lists())
        later(2_000)
        assertEquals(2, server.lists())
        assertEquals(listOf(1L), shown())
    }

    /** The press itself goes out during a pause of the lists, and is never repeated. */
    @Test
    fun aLimitedWriteHoldsTheReadsBackAndIsNotRepeated() = pinWorld(before = { pinned(1) }) {
        server.writes += limited(20_000) to false
        pin(2)
        assertEquals(listOf(Kind.PIN_FAILED), notices)
        pins.reload(channel)
        somebodyPins(3)
        connect()
        assertEquals(1, server.lists())
        pin(4)
        assertEquals(listOf("pin 2", "pin 4"), server.writeNames())
        later(19_000)
        assertEquals(1, server.lists())
        later(2_000)
        assertEquals(2, server.lists())
        assertEquals(listOf(4L, 3L, 1L), shown())
        later(3_600_000)
        assertEquals(listOf("pin 2", "pin 4"), server.writeNames())
    }

    /** The server's time concerns the reader, not the channel or the read; and nobody who signs in next. */
    @Test
    fun aLimitedReadThatWasReplacedHoldsTheNextOnesBack() = pinWorld(before = { pinned(1) }) {
        server.failures += limited(20_000)
        val next = hold()
        pins.reload(channel)
        now()
        connect()
        answer(next)
        answer(next + 1)
        assertEquals(listOf(1L), shown())
        pins.reload(channel)
        now()
        assertEquals(next + 2, server.asked.size)
        later(21_000)
        assertEquals(next + 3, server.asked.size)
        // Also one whose channel is gone.
        server.writes += limited(20_000) to false
        pin(2)
        messages.removeChannels(listOf(channel))
        now()
        answer(next + 3)
        pins.reload(channel)
        now()
        assertEquals(next + 4, server.asked.size)
        signOut()
        tokens.signIns.change { tokens.save(Tokens("a2", "r2")) }
        open()
        assertEquals(next + 5, server.asked.size)
    }

    /** The list that would tell comes only after the pause. */
    @Test
    fun aLostAnswerIsToldWhenAPauseBegins() = pinWorld(before = { pinned(1) }) {
        val next = hold()
        pins.reload(channel)
        now()
        server.writes += IOException() to true
        pin(2)
        server.writes += limited(90_000) to false
        pin(3)
        answer(next + 1)
        assertEquals(emptyList<Kind>(), notices)
        answer(next + 2)
        assertEquals(listOf(Kind.UNCLEAR, Kind.PIN_FAILED), notices)
        assertEquals(emptySet<String>(), state!!.changing)
        answer(next)
        later(91_000)
        assertEquals(2, notices.size)
    }

    @Test
    fun aRefusedListHidesAndIsNotAskedWithoutEnd() = pinWorld(before = { pinned(1) }) {
        server.failure = { noChannel() }
        pins.reload(channel)
        now()
        assertNull(shown())
        assertTrue(state!!.failed)
        // The channel is read at once, and can be: so the pins are asked for again, a few times.
        assertEquals(1 + ClosedChannels.REFUSED_TRIES, server.lists())
        later(3_600_000)
        assertEquals(1 + ClosedChannels.REFUSED_TRIES, server.lists())
        assertFalse(messages.reactions.isRefused(channel))
        // When the reader asks, all of it once more.
        pins.reload(channel)
        later(3_600_000)
        assertEquals(1 + 2 * ClosedChannels.REFUSED_TRIES, server.lists())
        server.failure = null
        somebodyPins(2)
        assertEquals(listOf(2L, 1L), shown())
    }

    @Test
    fun aRefusedChannelIsReadAgainOnceItsFeedIs() {
        for (code in listOf(403, 404)) {
            pinWorld(before = { pinned(1) }) {
                api.listFailure = { httpError(code) }
                server.failure = { httpError(code) }
                pins.reload(channel)
                now()
                assertNull(shown())
                assertEquals(2, server.lists())
                assertTrue(messages.reactions.isRefused(channel))
                api.listFailure = null
                server.failure = null
                now()
                assertEquals(2, server.lists())
                // Any number of times.
                repeat(ClosedChannels.REFUSED_TRIES + 1) {
                    messages.refreshLatest(channel)
                    now()
                    assertEquals(listOf(1L), shown())
                    val lists = server.lists()
                    messages.refreshLatest(channel)
                    now()
                    assertEquals("over", lists, server.lists())
                    api.listFailure = { httpError(code) }
                    runCatching { messages.refreshLatest(channel) }
                    now()
                    assertNull(shown())
                    api.listFailure = null
                }
            }
        }
    }

    /** The messages were read after the refused request went out, so nothing else would ask again. */
    @Test
    fun aRefusalOlderThanAReadOfTheMessagesIsAskedAboutAgain() {
        for (isOver in listOf(true, false)) pinWorld(before = { pinned(1) }) {
            val next = hold()
            repeat(if (isOver) 1 else 20) { server.failures += noChannel() }
            pins.reload(channel)
            messages.refreshLatest(channel)
            now()
            server.holds = false
            val lists = server.lists()
            answer(next)
            assertEquals(if (isOver) listOf(1L) else null, shown())
            assertEquals(lists + if (isOver) 1 else ClosedChannels.REFUSED_TRIES - 1, server.lists())
        }
    }

    @Test
    fun aRefusalHeardElsewhereHidesThePins() = pinWorld(before = { pinned(1) }) {
        api.listFailure = { noChannel() }
        runCatching { messages.refreshLatest(channel) }
        now()
        assertNull(shown())
        assertEquals(1, server.lists())
        api.listFailure = null
        messages.refreshLatest(channel)
        now()
        assertEquals(listOf(1L), shown())
    }

    @Test
    fun anAnswerAskedBeforeARefusalShowsNothing() = pinWorld(before = { pinned(1); hold() }) {
        api.listFailure = { noChannel() }
        runCatching { messages.refreshLatest(channel) }
        now()
        answer(0)
        assertNull(shown())
        assertEquals(1, server.lists())
        api.listFailure = null
        messages.refreshLatest(channel)
        now()
        assertNull(shown())
        answer(1)
        assertEquals(listOf(1L), shown())
    }

    /** The channel was refused and read again while the list was on its way. */
    @Test
    fun anAnswerAskedBeforeARefusalThatIsOverIsAskedForAgain() = pinWorld(before = { pinned(1); hold() }) {
        api.listFailure = { noChannel() }
        runCatching { messages.refreshLatest(channel) }
        api.listFailure = null
        messages.refreshLatest(channel)
        now()
        answer(0)
        assertNull(shown())
        answer(1)
        assertEquals(listOf(1L), shown())
    }

    /** Of a list that a write has replaced: the list that is out was asked for before the refusal was heard. */
    @Test
    fun aRefusalOfAReplacedListCounts() = pinWorld(before = { pinned(1) }) {
        val next = hold()
        server.failures += noChannel()
        pins.reload(channel)
        now()
        pin(2)
        answer(next + 1)
        assertEquals(listOf(2L, 1L), shown())
        answer(next)
        assertNull(shown())
        assertFalse("read again at once", messages.reactions.isRefused(channel))
        for (index in next + 2..server.asked.lastIndex) answer(index)
        for (index in next + 2..server.asked.lastIndex) answer(index)
        assertEquals(listOf(2L, 1L), shown())
        assertFalse(state!!.failed)
    }

    @Test
    fun aReconnectReadsThePinsAgain() = pinWorld(before = { pinned(1) }) {
        disconnect()
        assertEquals(listOf(1L), shown())
        somebodyPins(2, heard = false)
        connect()
        assertEquals(listOf(2L, 1L), shown())
        assertEquals(2, server.lists())
    }

    /** The feed of the connect fails, and so does the read of the pins; then the server is back on the same connection. */
    @Test
    fun aFailedReadAtTheConnectIsMadeOnceMoreWhenTheServerIsBack() {
        for (isStillOut in listOf(false, true)) {
            pinWorld(before = { pinned(1) }) {
                disconnect()
                api.listFailure = { httpError(503) }
                server.failures += httpError(503)
                if (isStillOut) hold()
                connect()
                assertEquals(2, server.lists())
                api.listFailure = null
                later(120_000)
                if (isStillOut) {
                    assertEquals(2, server.lists())
                    server.holds = false
                    answer(server.asked.size - 1)
                }
                assertEquals(3, server.lists())
                assertFalse(state!!.failed)
                later(3_600_000)
                assertEquals(3, server.lists())
            }
        }
    }

    @Test
    fun aRecoveryOfAnotherWorkspaceOrConnectionChangesNothing() = pinWorld(before = { pinned(1) }) {
        server.failure = { httpError(503) }
        pins.reload(channel)
        now()
        assertEquals(2, server.lists())
        pins.recovered("other")
        disconnect()
        pins.recovered("team")
        now()
        assertEquals(2, server.lists())
        connect()
        assertEquals(3, server.lists())
        pins.recovered("team")
        now()
        assertEquals(4, server.lists())
        // One that a read was out for ends with its connection.
        val next = hold()
        pins.reload(channel)
        now()
        pins.recovered("team")
        disconnect()
        answer(next)
        assertEquals(next + 1, server.asked.size)
        // A loaded list needs none.
        server.holds = false
        server.failure = null
        connect()
        val lists = server.lists()
        pins.recovered("team")
        now()
        assertEquals(lists, server.lists())
    }

    @Test
    fun aRecoveryDoesNotAskAfterARefusal() = pinWorld(before = { pinned(1) }) {
        api.listFailure = { noChannel() }
        server.failure = { noChannel() }
        val next = hold()
        pins.reload(channel)
        now()
        pins.recovered("team")
        answer(next)
        pins.recovered("team")
        now()
        assertEquals(next + 1, server.asked.size)
    }

    @Test
    fun aLateAnswerOfThePreviousChannelOrAccountIsDropped() = pinWorld(before = { pinned(1); hold() }) {
        val other = "${idOf("channel:other")}"
        open(other)
        answer(0)
        assertEquals(other, state!!.channelId)
        assertNull(state!!.pins)
        answer(1)
        assertEquals(emptyList<Long>(), shown())
        open()
        assertNull(state!!.pins)
        signOut()
        assertNull(state)
        answer(2)
        assertNull(state)
        tokens.signIns.change { tokens.save(Tokens("a2", "r2")) }
        open()
        assertNull(state!!.pins)
        server.failures += IOException()
        answer(3)
        assertEquals(listOf(1L), shown())
    }

    @Test
    fun aFailureOfThePreviousAccountIsDropped() = pinWorld(before = { pinned(1); server.failures += noChannel(); hold() }) {
        signOut()
        tokens.signIns.change { tokens.save(Tokens("a2", "r2")) }
        open()
        answer(0)
        assertFalse(state!!.failed)
        answer(1)
        assertEquals(listOf(1L), shown())
        assertFalse(messages.reactions.isRefused(channel))
    }

    @Test
    fun aHiddenFeedReadsNothing() = pinWorld(before = { pinned(1) }) {
        pins.close("${idOf("channel:other")}")
        pins.reload(channel)
        now()
        assertEquals(2, server.lists())
        pins.close(channel)
        somebodyPins(2)
        disconnect()
        connect()
        assertEquals(2, server.lists())
        // Nobody looks, and nothing confirms them (UL-1122).
        assertNull(shown())
        assertFalse(state!!.loading)
        somebodyPins(3, heard = false)
        open()
        assertEquals(3, server.lists())
        assertEquals(listOf(3L, 2L, 1L), shown())
    }

    @Test
    fun nothingOfARemovedChannelStays() = pinWorld(before = { pinned(1) }) {
        val next = hold()
        pins.reload(channel)
        pin(2)
        server.writes += pinForbidden() to false
        pin(3)
        api.listFailure = { noChannel() }
        repeat(2) { messages.removeChannels(listOf(channel)) }
        now()
        assertNull(shown())
        for (index in next..next + 2) answer(index)
        assertNull(shown())
        assertEquals(emptyList<Kind>(), notices)
        assertEquals(next + 3, server.asked.size)
        later(3_600_000)
        assertEquals(next + 3, server.asked.size)
        // The next list of chats that has it again.
        server.holds = false
        conversations.refresh("team")
        now()
        assertEquals(next + 3, server.asked.size)
        channelsApi.directMessages = { listOf(directMessage("Ada").copy(channelId = CHANNEL)) }
        api.listFailure = null
        messages.refreshLatest(channel)
        conversations.refresh("team")
        now()
        assertEquals(listOf(2L, 1L), shown())
        assertEquals(next + 4, server.asked.size)
        conversations.refresh("team")
        now()
        assertEquals(next + 4, server.asked.size)
    }

    /** Whoever asks right after the removal: the watcher has not run yet. */
    @Test
    fun aReadRightAfterARemovalDoesNotKeepTheOldList() {
        for (ask in listOf<suspend PinWorld.() -> Unit>({ pins.reload(channel) }, { pins.connected() }, { pins.close(channel); pins.open(channel) })) {
            pinWorld(before = { pinned(1) }) {
                val next = hold()
                server.failures += IOException()
                messages.removeChannels(listOf(channel))
                ask()
                assertNull(shown())
                now()
                assertNull(shown())
                assertEquals("closed", next, server.asked.size)
                messages.refreshLatest(channel)
                now()
                answer(next)
                assertNull(shown())
                pins.reload(channel)
                now()
                answer(next + 1)
                assertEquals(listOf(1L), shown())
            }
        }
        // Not asked for before the server's time; until then nothing of it shows either.
        pinWorld(before = { pinned(1) }) {
            server.writes += limited(20_000) to false
            pin(2)
            messages.removeChannels(listOf(channel))
            pins.reload(channel)
            assertNull(shown())
            now()
            messages.refreshLatest(channel)
            now()
            assertNull(shown())
            later(21_000)
            assertEquals(listOf(1L), shown())
        }
        // One that was asked for before the removal is not made after it.
        pinWorld(before = { pinned(1) }) {
            server.writes += limited(20_000) to false
            pin(2)
            pins.reload(channel)
            // Both come at one moment: nobody has heard of the removal when the pause ends.
            test.advanceTimeBy(20_000)
            messages.removeChannels(listOf(channel))
            now()
            assertNull(shown())
            assertEquals(1, server.lists())
        }
    }

    /** A quick way there and back: the first channel's feed never left the screen, so it does not say that it is shown. */
    @Test
    fun theChannelBelowIsReadAgainWhenTheOneOverItLeaves() = pinWorld(before = { pinned(1) }) {
        val other = "${idOf("channel:other")}"
        open(other)
        pins.reload(channel)
        now()
        assertEquals(other, state!!.channelId)
        pins.close(other)
        now()
        assertEquals(channel, state!!.channelId)
        assertEquals(listOf(1L), shown())
        // The usual way: the first one leaves after the second has come.
        open(other)
        pins.close(channel)
        val lists = server.lists()
        pins.close(other)
        now()
        assertEquals(other, state!!.channelId)
        assertEquals(lists, server.lists())
        // Of several, the one that came last.
        for (id in listOf(other, channel, other, "${idOf("channel:third")}")) open(id)
        pins.close("${idOf("channel:third")}")
        assertEquals(other, state!!.channelId)
    }

    @Test
    fun pinFailureShowsTheTextAndKeepsTheServersState() {
        val cases = listOf(
            pinForbidden() to Kind.FORBIDDEN,
            noMessage() to Kind.MESSAGE_GONE,
            httpError(400) to Kind.PIN_FAILED,
            httpError(429) to Kind.PIN_FAILED,
        )
        for ((failure, kind) in cases) {
            pinWorld(before = { pinned(1) }) {
                server.writes += failure to false
                val next = hold()
                pin(2)
                answer(next)
                assertEquals(listOf(kind), notices)
                // Nor is anything hidden until the list is read.
                assertEquals(listOf(1L), shown())
                server.holds = false
                if (server.asked.size > next + 1) answer(next + 1)
                assertEquals(listOf(1L), shown())
                assertEquals(emptySet<String>(), state!!.changing)
                assertEquals(if (failure.code() == 429) 1 else 2, server.lists())
                later(3_600_000)
                assertEquals(listOf("pin 2"), server.writeNames())
            }
        }
        pinWorld(before = { pinned(1) }) {
            server.writes += httpError(400) to false
            unpin(1)
            assertEquals(listOf(Kind.UNPIN_FAILED), notices)
            assertEquals(listOf(1L), shown())
        }
    }

    @Test
    fun aWriteRefusedByTheChannelHidesThePins() = pinWorld(before = { pinned(1) }) {
        api.listFailure = { noChannel() }
        server.writes += noChannel() to false
        pin(2)
        assertEquals(listOf(Kind.PIN_FAILED), notices)
        assertNull(shown())
        assertTrue(messages.reactions.isRefused(channel))
        assertEquals(1, server.lists())
        api.listFailure = null
        messages.refreshLatest(channel)
        now()
        assertEquals(listOf(1L), shown())
        // Also when a read asked for later was answered: one more is.
        val next = hold()
        server.writes += noChannel() to false
        pin(2)
        pins.reload(channel)
        now()
        answer(next + 1)
        assertEquals(listOf(1L), shown())
        answer(next)
        assertNull(shown())
        assertFalse(messages.reactions.isRefused(channel))
        answer(next + 2)
        assertEquals(listOf(1L), shown())
        assertEquals(listOf(Kind.PIN_FAILED, Kind.PIN_FAILED), notices)
    }

    @Test
    fun aLostAnswerIsSettledByTheNextRead() {
        for (failure in listOf(IOException(), httpError(503), httpError(408), bareError(403), bareError(404))) {
            for (isDone in listOf(true, false)) {
                pinWorld(before = { pinned(1) }) {
                    server.writes += failure to isDone
                    pin(2)
                    assertEquals(if (isDone) emptyList() else listOf(Kind.PIN_FAILED), notices)
                    assertEquals(if (isDone) listOf(2L, 1L) else listOf(1L), shown())
                    server.writes += failure to isDone
                    notices.clear()
                    unpin(1)
                    assertEquals(if (isDone) emptyList() else listOf(Kind.UNPIN_FAILED), notices)
                    assertEquals(emptySet<String>(), state!!.changing)
                }
            }
        }
        // Nor can the list be read.
        pinWorld {
            server.failure = { IOException() }
            server.writes += IOException() to true
            pin(2)
            assertEquals(listOf(Kind.UNCLEAR), notices)
            assertEquals(emptySet<String>(), state!!.changing)
        }
        // Nor may it be asked for now.
        pinWorld(before = { server.failures += httpError(429, """{"retryAfterMs":20000}""") }) {
            server.writes += IOException() to true
            pin(2)
            assertEquals(listOf(Kind.UNCLEAR), notices)
        }
    }

    /** One that was asked for before the answer was lost says nothing of it. */
    @Test
    fun aReadFromBeforeDoesNotSettleALostAnswer() = pinWorld {
        val next = hold()
        pins.reload(channel)
        now()
        server.writes += IOException() to true
        pin(2)
        answer(next + 1)
        answer(next)
        assertEquals(emptyList<Kind>(), notices)
        assertEquals(1, state!!.changing.size)
        answer(next + 2)
        assertEquals(emptyList<Kind>(), notices)
        assertEquals(listOf(2L), shown())
        assertEquals(emptySet<String>(), state!!.changing)
    }

    /** The same event comes when somebody else does the same: only a list read later tells what is true now. */
    @Test
    fun aLostAnswerWhoseEventCameIsStillToldByTheList() {
        // As the reader asked for: nothing to say.
        pinWorld {
            val next = hold()
            server.writes += IOException() to true
            pin(2)
            hear("pin:added", added(2))
            assertEquals(emptySet<String>(), state!!.changing)
            server.holds = false
            for (index in next until server.asked.size) answer(index)
            assertEquals(emptyList<Kind>(), notices)
            assertEquals(listOf(2L), shown())
        }
        // Somebody else pinned it, and took the pin away again.
        pinWorld {
            val next = hold()
            server.writes += IOException() to false
            pin(2)
            somebodyPins(2)
            somebodyUnpins(2, heard = false)
            answer(next)
            answer(next + 1)
            assertEquals(emptyList<Kind>(), notices)
            answer(next + 2)
            assertEquals(listOf(Kind.PIN_FAILED), notices)
            assertEquals(emptyList<Long>(), shown())
        }
        // The list cannot be read, or nothing reads it.
        for (isHidden in listOf(false, true)) {
            pinWorld {
                val next = hold()
                server.writes += IOException() to false
                pin(2)
                if (isHidden) pins.close(channel)
                server.failure = { IOException() }
                somebodyPins(2)
                for (index in next until next + 3) if (index < server.asked.size) answer(index)
                assertEquals(listOf(Kind.UNCLEAR), notices)
            }
        }
    }

    /** The list read before has the newer text, and the event is laid over the next answer too. */
    @Test
    fun aLateEventDoesNotBringTheOldTextBackWithTheNextAnswer() = pinWorld(before = { pinned(1) }) {
        val late = added(1)
        somebodyEdits(1, "new", heard = false)
        val next = hold()
        // The first answer to bring the edit.
        pins.reload(channel)
        now()
        hear("pin:added", late)
        answer(next)
        assertEquals(listOf("new"), bodies())
        // Shown, and not in the answer that is on its way.
        server.set(1, on = false)
        answer(next + 1)
        server.set(1, on = true)
        pins.reload(channel)
        now()
        answer(next + 2)
        assertEquals(listOf("new"), bodies())
        server.set(1, on = false)
        pins.reload(channel)
        now()
        server.set(1, on = true)
        hear("pin:added", late)
        assertEquals(listOf("new"), bodies())
        answer(next + 3)
        assertEquals(listOf("new"), bodies())
    }

    /** The list has a newer copy than the event, which was sent before the edit. */
    @Test
    fun anEventNeverBringsAnOlderCopyThanTheListHas() = pinWorld(before = { pinned(1) }) {
        val late = added(1)
        somebodyEdits(1, "new", heard = false)
        pins.reload(channel)
        now()
        hold()
        hear("pin:added", late)
        assertEquals(listOf("new"), bodies())
    }

    @Test
    fun aWriteOfAnotherChannelTouchesNothingHere() = pinWorld(before = { pinned(1) }) {
        val other = "${idOf("channel:other")}"
        val next = hold()
        pin(2)
        open(other)
        answer(next + 1)
        assertEquals(emptyList<Long>(), shown())
        answer(next)
        assertEquals(emptyList<Long>(), shown())
        assertEquals(next + 2, server.asked.size)
        // Back, and somebody has taken the pin away meanwhile.
        server.set(2, on = true)
        open()
        answer(next + 2)
        pin(4)
        open(other)
        server.set(4, on = false)
        open()
        val back = server.asked.size
        answer(back - 1)
        assertEquals(listOf(2L, 1L), shown())
        answer(next + 3)
        assertEquals(listOf(2L, 1L), shown())
        assertEquals("list", server.asked.last().name)
        open(other)
        val then = server.asked.size
        answer(then - 1)
        // Lost after the reader went on: the text goes to whoever has that channel open.
        server.writes += IOException() to false
        pins.pin(channel, "${idOf("message:3")}")
        now()
        answer(then)
        assertEquals(listOf(Kind.UNCLEAR), notices)
        assertEquals(then + 1, server.asked.size)
        // After a sign-out nobody is told.
        notices.clear()
        server.writes += pinForbidden() to false
        pins.pin(channel, "${idOf("message:3")}")
        now()
        signOut()
        answer(then + 1)
        assertEquals(emptyList<Kind>(), notices)
    }

    /** What waits for the next list says nothing of another channel's. */
    @Test
    fun aLostAnswerIsForgottenWithItsChannel() = pinWorld {
        val next = hold()
        server.writes += IOException() to true
        pin(2)
        answer(next)
        open("${idOf("channel:other")}")
        answer(next + 2)
        assertEquals(emptyList<Long>(), shown())
        assertEquals(emptyList<Kind>(), notices)
    }

    /** The session ends, and what is stored of it goes a moment later. */
    @Test
    fun nobodyIsToldAfterTheEndOfTheSession() = pinWorld {
        val next = hold()
        pins.reload(channel)
        pin(2)
        pins.reload(channel)
        tokens.signIns.change { tokens.save(null) }
        for (index in next until server.asked.size) answer(index)
        assertEquals(emptyList<Kind>(), notices)
        assertEquals(emptySet<String>(), state!!.changing)
    }

    /** The feed is in Room, the pins are not. */
    @Test
    fun aDeletionReachesThePinsAlsoWhenRoomFails() = pinWorld(before = { pinned(1, 2) }) {
        dao.afterFind = { throw IllegalStateException("disk") }
        runCatching { somebodyDeletes(1) }.let { assertTrue("the test is about a failing Room", it.isFailure) }
        now()
        assertEquals(listOf(2L), shown())
    }

    /** Only somebody in the channel hears of its pins; they change no count. */
    @Test
    fun aPinEventIsASignOfMembershipAndCountsNothing() = pinWorld(before = { pinned(1) }) {
        val rows = conversationDao.rows.value
        for (event in listOf<suspend () -> Unit>({ somebodyPins(2) }, { somebodyUnpins(2) })) {
            val before = sync.membership(channel)
            event()
            assertFalse(sync.membership(channel).hasNoSignOfReturnSince(before))
        }
        assertEquals(rows, conversationDao.rows.value)
    }

    @Test
    fun aForwardedMessageWithoutACommentIsShownWithItsOriginal() {
        fun row(body: String, forwarded: String?) = reactionRow().copy(body = body, forwardedJson = forwarded)
        val original = """{"body":"original","channelId":"$CHANNEL","createdAt":"2026-12-10T10:00:00Z","messageId":"${idOf("message:9")}"}"""
        assertEquals("original", row("", original).previewBody())
        assertEquals("comment", row("comment", original).previewBody())
        assertEquals("", row("", null).previewBody())
        assertEquals("", row("", "{").previewBody())
    }

    /**
     * Random orders of everything that may happen, with other channels, workspaces and accounts in between. After a refusal nothing shows until a list asked for later has come;
     * a deleted message whose event was heard never does; and once the connection is back and the server answers, the
     * list is the server's. No list is asked for before the time that a 429 names. A lost answer is told unless a list
     * asked for later has what the reader wanted.
     */
    @Test
    fun anyOrderEndsAtTheServersList() {
        for (seed in 1..500) {
            val random = Random(seed)
            val log = mutableListOf<String>()
            pinWorld(before = { pinned(1, 2); server.holds = true }) {
                val events = ArrayDeque<Pair<String, JsonObject>>()
                val gone = mutableSetOf<Long>()
                var isUp = true
                var refused = -1
                var landed = -1
                // The newest request that the server answered in full: an older refusal says nothing against it.
                // Of this account, and of this visit of the channel.
                var account = 0
                var visit = 0
                var quietUntil = 0L
                var lists = 0
                val lost = mutableMapOf<Long, Pair<Boolean, Int>>()
                fun time() = test.testScheduler.currentTime
                fun enter() {
                    refused = -1
                    landed = -1
                    visit = server.asked.size
                    lost.clear()
                }
                fun out() = server.asked.indices.filter { !server.asked[it].gate.isCompleted }
                fun check() {
                    val shown = shown()
                    val text = "seed $seed: $log"
                    if (time() < quietUntil) assertEquals(text, lists, server.lists())
                    if (refused > landed) assertNull(text, shown)
                    assertTrue(text, shown.orEmpty().none { it in gone })
                    assertEquals(text, shown.orEmpty().distinct(), shown.orEmpty())
                }
                fun fail(random: Random) {
                    server.writes.clear()
                    when (random.nextInt(6)) {
                        0, 1 -> server.writes += IOException() to random.nextBoolean()
                        2 -> server.writes += limited(90_000) to false
                        3 -> server.writes += noChannel() to false
                    }
                }
                // A later wish takes the place of the one before.
                fun press(seq: Long, write: () -> Unit) {
                    val writes = server.writeNames().size
                    write()
                    if (server.writeNames().size > writes) lost -= seq
                }
                // Any refusal of the channel counts from when it is heard: only a list asked for after that shows anything.
                fun hearRefusal(index: Int) {
                    if (index < account || server.asked[index].channelId != CHANNEL) return
                    refused = server.asked.size - 1
                    landed = -1
                }
                fun receive(index: Int) {
                    val request = server.asked[index]
                    val code = (request.failure as? retrofit2.HttpException)?.code()
                    // One that was replaced by a later read, or is of an earlier visit, changes nothing: only the last counts.
                    val isLast = index == server.asked.indexOfLast { it.name == "list" }
                    if (code == 404) hearRefusal(index)
                    if (request.name == "list" && request.failure == null && index > refused) landed = maxOf(landed, index)
                    val asked = server.asked.size
                    val before = notices.size
                    val listsBefore = server.lists()
                    // Its own answer is the last word on what the reader wanted of the message.
                    val seq = request.name.substringAfter(' ').toLongOrNull()
                    val isLatest = index >= visit && index == server.asked.indexOfLast { it.name != "list" && it.name.endsWith(" $seq") }
                    answer(index)
                    if (code == 429 && index >= account) {
                        quietUntil = maxOf(quietUntil, time() + 90_000)
                        lists = listsBefore
                    }
                    if (seq != null && isLatest && request.failure is IOException && notices.size == before) lost[seq] = request.name.startsWith("pin") to asked
                    var told = before
                    if (request.name == "list" && isLast) {
                        val due = lost.filterValues { it.second <= index }
                        told += due.count { (lostSeq, wish) -> request.failure != null || (lostSeq in shown().orEmpty()) != wish.first }
                        lost -= due.keys
                    }
                    if (code == 404 && index >= account && request.channelId == CHANNEL && out().none { server.asked[it].name == "list" && it < asked }) {
                        // Nothing is asked for while the channel is closed.
                        told += lost.size
                        lost.clear()
                    }
                    if (code == 429 && index >= account) {
                        // Only a list that is out already can still tell.
                        val list = server.asked.indexOfLast { it.name == "list" }.takeIf { it in out() } ?: -1
                        val due = lost.filterValues { it.second > list }
                        told += due.size
                        lost -= due.keys
                    }
                    assertTrue("seed $seed: $log: $told of ${notices.size}", notices.size >= told)
                }
                repeat(25) {
                    val seq = random.nextLong(1, 5)
                    val isAlive = api.server.any { it.seq == "$seq" && it.deletedAt == null }
                    when (val step = random.nextInt(20)) {
                        0, 1 -> if (isAlive) { log += "pins $seq"; server.set(seq, true); events += "pin:added" to added(seq) }
                        2 -> if (isAlive) { log += "unpins $seq"; server.set(seq, false); events += "pin:removed" to removed(seq) }
                        3 -> if (isAlive) { log += "edits $seq"; somebodyEdits(seq, "v$it", heard = false); events += "message:updated" to message(api.server.first { row -> row.seq == "$seq" }) }
                        4 -> if (isAlive && random.nextInt(3) == 0) { log += "deletes $seq"; somebodyDeletes(seq, heard = false); events += "message:deleted" to message(api.server.first { row -> row.seq == "$seq" }) }
                        5, 6 -> if (isUp) events.removeFirstOrNull()?.let { (name, data) ->
                            log += "hears $name"
                            if (name == "message:deleted") gone += data.getValue("message").let { (it as JsonObject).getValue("seq").toString().trim('"').toLong() }
                            hear(name, data)
                        }
                        7, 8, 9 -> out().randomOrNull(random)?.let { index -> log += "answer $index ${server.asked[index].name}"; receive(index) }
                        10 -> { log += "fails"; server.failures += listOf(IOException(), noChannel(), limited(90_000)).random(random) }
                        11 -> if (isAlive) { log += "pin $seq"; fail(random); press(seq) { pin(seq) } }
                        12 -> if (isAlive) { log += "unpin $seq"; fail(random); press(seq) { unpin(seq) } }
                        13 -> { log += "drop"; disconnect(); isUp = false; events.clear() }
                        14 -> { log += "connect"; connect(); isUp = true }
                        15 -> if (random.nextInt(3) == 0) {
                            log += "leaves"
                            val other = "${idOf("channel:other")}"
                            open(other)
                            // There and back: the first one's feed may not have left.
                            if (random.nextBoolean()) { pins.close(other); now() } else { pins.close(channel); open(); pins.close(other) }
                            enter()
                        } else { log += "reload"; pins.close(channel); open() }
                        16 -> if (random.nextInt(3) == 0) {
                            log += "other workspace"
                            pins.close(channel)
                            pins.openWorkspace("other")
                            val other = "${idOf("channel:other")}"
                            open(other)
                            pins.recovered("team")
                            now()
                            pins.close(other)
                            pins.openWorkspace("team")
                            open()
                            enter()
                        } else { log += "recovered"; pins.recovered(if (random.nextBoolean()) "team" else "other"); now() }
                        17 -> if (random.nextInt(3) == 0) {
                            log += "other account"
                            disconnect()
                            signOut()
                            assertNull("seed $seed: $log", state)
                            tokens.signIns.change { tokens.save(app.mobile.auth.Tokens("next", "next")) }
                            events.clear()
                            quietUntil = 0
                            account = server.asked.size
                            enter()
                            connect()
                            isUp = true
                            open()
                        }
                        18 -> if (random.nextInt(3) == 0) {
                            log += "removed"
                            messages.removeChannels(listOf(channel))
                            // Before anybody was told of it.
                            when (random.nextInt(3)) {
                                0 -> pins.reload(channel)
                                1 -> { pins.close(channel); pins.open(channel) }
                                else -> {}
                            }
                            enter()
                            // Nothing shows until a list asked for from now on has come.
                            refused = visit - 1
                            now()
                            // Nothing is asked for before the channel is open again.
                            assertEquals("seed $seed: $log", visit, server.asked.size)
                            if (random.nextBoolean()) messages.refreshLatest(channel)
                            now()
                        }
                        19 -> { log += "waits"; later(random.nextLong(1, 60) * 1_000) }
                    }
                    check()
                }
                log += "end"
                server.failures.clear()
                server.writes.clear()
                later(100_000)
                disconnect()
                events.clear()
                connect()
                messages.refreshLatest(channel)
                now()
                while (out().isNotEmpty()) {
                    receive(out().random(random))
                    check()
                    later(100_000)
                }
                // Refused too often: the reader asks.
                pins.reload(channel)
                later(1_000)
                while (out().isNotEmpty()) receive(out().first())
                val text = "seed $seed: $log"
                assertEquals(text, onServer(), shown())
                assertEquals(text, server.list().map { it.message.body }, bodies())
                assertEquals(text, emptySet<String>(), state!!.changing)
                assertFalse(text, state!!.loading || state!!.failed)
                assertEquals(text, emptyMap<Long, Pair<Boolean, Int>>(), lost)
            }
        }
    }
}
