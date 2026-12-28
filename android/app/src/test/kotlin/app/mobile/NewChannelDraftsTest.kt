package app.mobile

import androidx.lifecycle.SavedStateHandle
import app.mobile.chats.Conversation
import app.mobile.data.local.ConversationKind
import app.mobile.ui.chats.ChannelDoubt
import app.mobile.ui.chats.ChannelForm
import app.mobile.ui.chats.NewChannelDrafts
import app.mobile.ui.chats.NewChannelKey
import app.mobile.ui.feed.SavedTexts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is kept of "New channel" sheets (UL-619), and that all of it has a bound. */
class NewChannelDraftsTest {
    private val saved = SavedStateHandle()
    private val texts = SavedTexts()
    private val drafts = NewChannelDrafts(saved, texts) { _, _ -> }

    private fun key(n: Int) = NewChannelKey("owner", "team", "P$n")

    private fun channels(count: Int, prefix: String = "c") = (0 until count).map { Conversation(idOf("$prefix$it").toString(), ConversationKind.CHANNEL, "$prefix$it") }

    private fun size() = saved.get<String>(NewChannelDrafts.SAVED).orEmpty().length

    private fun reborn() = NewChannelDrafts(SavedStateHandle(mapOf(NewChannelDrafts.SAVED to saved.get<String>(NewChannelDrafts.SAVED))), SavedTexts()) { _, _ -> }

    @Test
    fun theTextChangedLongestAgoGivesWay() {
        for (n in 0..9) drafts.put(key(n), ChannelForm("name $n"), open = false)
        drafts.put(key(0), ChannelForm("edited"), open = false)
        drafts.put(key(1), ChannelForm("name 1", isPrivate = true), open = true)
        drafts.put(key(10), ChannelForm("name 10"), open = false)

        assertEquals("edited", drafts.find(key(0))?.name)
        assertNull("looking at it is no change", drafts.find(key(1)))
        assertEquals("edited", reborn().find(key(0))?.name)
    }

    @Test
    fun lostAnswersDoNotGrowWhatIsSaved() {
        var form = ChannelForm("design")
        repeat(300) { form = form.copy(doubt = ChannelDoubt.after(form.doubt, "name $it ".padEnd(80, 'x'), channels(100))) }
        drafts.put(key(0), form, open = true)
        val one = size()

        assertTrue("$one", one < 6_000)
        assertNotNull(reborn().find(key(0))?.doubt?.before)
        for (n in 1..9) drafts.put(key(n), form.copy(name = "n$n"), open = false)
        assertTrue("${size()}", size() < 10 * 1_500 + NewChannelDrafts.BASELINES_MAX)
        assertEquals("the newest keeps its list", form.doubt, reborn().find(key(9))?.doubt)
        assertEquals("of the others it stays true that one may exist", form.doubt?.copy(before = null), reborn().find(key(0))?.doubt)
    }

    @Test
    fun aListTooLongToSaveLeavesTheDoubt() {
        drafts.put(key(0), ChannelForm("design", sending = ChannelDoubt.after(null, "design", channels(5_000))), open = true)

        assertTrue("${size()}", size() < 1_000)
        assertEquals(ChannelDoubt(listOf("design"), null), reborn().find(key(0))?.doubt)
        assertEquals("in memory it is whole", 5_000, drafts.find(key(0))?.sending?.before?.size)
    }

    /** Restored, saved again because a message took the room, and restored again: the list is still there to name the channel by. */
    @Test
    fun theListOutlivesTwoProcesses() {
        val doubt = ChannelDoubt.after(null, "design", channels(3))
        drafts.put(key(0), ChannelForm("design", "x".repeat(5_000), sending = doubt), open = true)
        var state = saved
        repeat(2) { n ->
            state = SavedStateHandle(mapOf(NewChannelDrafts.SAVED to state.get<String>(NewChannelDrafts.SAVED)))
            val room = SavedTexts()
            val next = NewChannelDrafts(state, room) { _, _ -> }
            assertEquals("process $n", doubt, next.find(key(0))?.doubt)
            room.put("feed", "x", SavedTexts.MAX_LENGTH - 3_000, least = SavedTexts.MAX_LENGTH - 3_000) {}
        }
        assertEquals(doubt, NewChannelDrafts(state, SavedTexts()) { _, _ -> }.find(key(0))?.doubt)
    }

    /** The room is shared: what the lists take is not promised to a message as well. */
    @Test
    fun theListsAreCountedInTheSharedRoom() {
        var fits = true
        val doubt = ChannelDoubt.after(null, "design", channels(150))
        drafts.put(key(0), ChannelForm("design", doubt = doubt), open = true)
        texts.put("feed", "x", SavedTexts.MAX_LENGTH - 3_000) { fits = it }
        assertEquals(false, fits)
        drafts.remove(key(0))
        assertEquals(true, fits)
        drafts.put(key(0), ChannelForm("design", doubt = doubt), open = true)
        assertEquals(false, fits)
        drafts.release()
        assertEquals(true, fits)
    }

    @Test
    fun oneListServesEveryNameThatWasSent() {
        val old = channels(2)
        val first = ChannelDoubt.after(null, "design", old)
        val mine = Conversation("mine", ConversationKind.CHANNEL, "Design")
        val others = Conversation("others", ConversationKind.CHANNEL, "plans")

        assertEquals("the same name again: it may be of the first press", first, ChannelDoubt.after(first, "DESIGN", old + mine))
        val second = ChannelDoubt.after(first, "Plans", old + mine + others)
        assertEquals(listOf("design", "Plans"), second.names)
        assertEquals("somebody else had that name before", old.map { it.id } + "others", second.before)
        val unknown = ChannelDoubt.after(first.copy(before = null), "Plans", old + others)
        assertEquals(old.map { it.id } + "others", unknown.before)
    }
}
