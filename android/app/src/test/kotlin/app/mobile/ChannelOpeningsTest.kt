package app.mobile

import app.mobile.chats.ChannelOpening
import app.mobile.chats.ChannelOpenings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one hand-over of a conversation to the shell (UL-619): order, place and one answer to each. */
class ChannelOpeningsTest {
    private val openings = ChannelOpenings()
    private val answers = mutableListOf<Pair<String, Boolean>>()

    private fun opening(id: String, asked: Int = openings.ask(), yields: Boolean = false, name: String = id, isWanted: () -> Boolean = { true }) =
        ChannelOpening(id, 1, "team", asked, yields, isWanted) { answers += name to it }

    private fun take(opening: ChannelOpening) = openings.take(opening, 1, "team")

    @Test
    fun theLastWishWinsWhicheverIsReadyFirst() {
        val older = opening("a")
        val newer = opening("b")
        openings.offer(newer)
        openings.offer(older)

        assertEquals(listOf("a" to false), answers)
        assertTrue(take(newer))
        assertEquals(listOf("a" to false, "b" to true), answers)
        assertNull(openings.waiting.value)
    }

    @Test
    fun oneThatIsReplacedIsAnsweredAndNotTaken() {
        val older = opening("a").also(openings::offer)
        val newer = opening("b").also(openings::offer)

        assertFalse(take(older))
        assertTrue(take(newer))
        assertFalse("once", take(newer))
        assertEquals(listOf("a" to false, "b" to true), answers)
    }

    @Test
    fun oneThatYieldsGivesWayToAWishThatIsNotReadyYet() {
        val before = opening("before", yields = true)
        openings.ask()
        openings.offer(before)
        val between = opening("between", yields = true).also(openings::offer)
        openings.ask()

        assertFalse(take(between))
        val direct = opening("direct").also(openings::offer)
        openings.ask()
        assertTrue("a direct wish stays", take(direct))
        assertEquals(listOf("before" to false, "between" to false, "direct" to true), answers)
    }

    /** UL-608: an answer that comes after another wish, taken or not, is late. */
    @Test
    fun onlyTheLastWishIsTheNewest() {
        val first = openings.ask()
        assertTrue(openings.isNewest(first))
        val second = openings.ask()
        assertFalse(openings.isNewest(first))
        assertTrue(openings.isNewest(second))
    }

    /** A saved message (UL-606): it is on screen without an opening. */
    @Test
    fun whereTheUserWentByHandCountsAsReached() {
        val slow = opening("slow")
        val waiting = opening("waiting").also(openings::offer)
        openings.go("other")
        openings.show("there")
        assertTrue(openings.isAdopted("other", slow.asked))

        assertFalse(take(waiting))
        assertTrue(openings.isOvertaken(slow.asked))
        openings.offer(slow)
        val next = opening("next").also(openings::offer)
        assertTrue(take(next))
        assertFalse(openings.isAdopted("other", slow.asked))
        assertTrue(openings.isAdopted("team", slow.asked))
        assertEquals(listOf("waiting" to false, "slow" to false, "next" to true), answers)
    }

    /** And it is the newer wish: a notification tapped before it does not open over it. */
    @Test
    fun aConversationOfTheListMakesTheWorkspaceTheUsersOwn() {
        val older = opening("older")
        openings.go("other")
        openings.go("team")
        val newer = opening("newer")
        assertTrue(openings.isAdopted("team", older.asked))
        assertFalse(openings.isAdopted("other", older.asked))
        assertFalse(openings.isAdopted("team", newer.asked))
        openings.offer(newer)
        openings.go("team")
        assertTrue(openings.isOvertaken(newer.asked))
        assertTrue(openings.isAdopted("team", newer.asked))
        assertFalse(take(newer))
    }

    @Test
    fun wishesForTheSameConversationShareItsAnswer() {
        opening("a", name = "first").also(openings::offer)
        val second = opening("A", name = "second").also(openings::offer)
        assertEquals("nobody is answered yet", emptyList<Any>(), answers)
        assertTrue(take(second))
        assertEquals(listOf("second" to true, "first" to true), answers)

        answers.clear()
        val late = openings.ask()
        val newer = opening("b", name = "newer").also(openings::offer)
        openings.offer(opening("b", late, name = "late"))
        assertTrue(take(newer))
        assertEquals(listOf("newer" to true, "late" to true), answers)

        answers.clear()
        val behind = openings.ask()
        take(opening("c").also(openings::offer))
        openings.offer(opening("c", behind, name = "behind"))
        assertEquals("the user is there", listOf("c" to true, "behind" to true), answers)

        answers.clear()
        openings.show(null)
        openings.offer(opening("c", behind, name = "after they left"))
        openings.show("C")
        openings.offer(opening("c", behind, name = "back by hand"))
        assertEquals(listOf("after they left" to false, "back by hand" to true), answers)
    }

    @Test
    fun placeAndWorthAreCheckedWhenItIsTaken() {
        val foreign = opening("a").also(openings::offer)
        assertFalse(openings.take(foreign, 2, "team"))
        val elsewhere = opening("b").also(openings::offer)
        assertFalse(openings.take(elsewhere, 1, "other"))
        val lost = opening("c", isWanted = { false }).also(openings::offer)
        assertFalse(take(lost))
        assertEquals(listOf("a" to false, "b" to false, "c" to false), answers)
        assertNull(openings.waiting.value)
        assertNull(openings.shown.value)
    }

    @Test
    fun whatIsTakenBackOrClearedDoesNotOpen() {
        val back = opening("a").also(openings::offer)
        openings.withdraw(back)
        openings.withdraw(back)
        val cleared = opening("b").also(openings::offer)
        openings.clear()

        assertFalse(take(back))
        assertFalse(take(cleared))
        assertEquals(listOf("a" to false, "b" to false), answers)
    }
}
