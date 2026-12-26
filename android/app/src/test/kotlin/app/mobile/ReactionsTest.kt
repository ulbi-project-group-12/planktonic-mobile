package app.mobile

import app.mobile.chats.REACTION_EMOJIS
import app.mobile.chats.toggleReaction
import app.mobile.data.local.Reaction
import app.mobile.data.local.encodeReactions
import app.mobile.data.local.reactions
import app.mobile.data.local.withExtrasOf
import org.junit.Assert.assertEquals
import org.junit.Test

/** The web's `toggle-reaction.test.ts`, and the columns of a row. */
class ReactionsTest {
    private val chips = listOf(Reaction("👍", 2, mine = false), Reaction("🎉", 1, mine = true))

    @Test
    fun aPutAddsToTheChipOrMakesOneAtTheEnd() {
        assertEquals(listOf(Reaction("👍", 3, mine = true), chips[1]), toggleReaction(chips, "👍", on = true))
        assertEquals(chips + Reaction("🚀", 1, mine = true), toggleReaction(chips, "🚀", on = true))
    }

    @Test
    fun takingBackLowersTheCountOrRemovesTheChip() {
        assertEquals(listOf(chips[0]), toggleReaction(chips, "🎉", on = false))
        val both = listOf(Reaction("👍", 2, mine = true))
        assertEquals(listOf(Reaction("👍", 1, mine = false)), toggleReaction(both, "👍", on = false))
    }

    @Test
    fun whatIsThereAlreadyChangesNothing() {
        assertEquals(chips, toggleReaction(chips, "🎉", on = true))
        assertEquals(chips, toggleReaction(chips, "👍", on = false))
        assertEquals(chips, toggleReaction(chips, "🚀", on = false))
    }

    @Test
    fun oneUndoesTheOther() {
        for (emoji in listOf("👍", "🚀")) assertEquals(chips, toggleReaction(toggleReaction(chips, emoji, on = true), emoji, on = false))
    }

    /** With and without a variation selector are two emoji for the server. */
    @Test
    fun theOfferedOnesAreTheWebs() {
        assertEquals(16, REACTION_EMOJIS.toSet().size)
        assertEquals("\u2764\uFE0F", REACTION_EMOJIS[2])
        assertEquals(listOf("👍", "💯"), listOf(REACTION_EMOJIS.first(), REACTION_EMOJIS.last()))
    }

    /** Whatever the other copy has. The replies of a deleted message stay. */
    @Test
    fun aDeletedCopyTakesNoChips() {
        val known = reactionRow().copy(reactionsJson = encodeReactions(chips), threadJson = "{}", threadReplyCount = 2)
        val deleted = reactionRow().copy(deleted = true).withExtrasOf(known)
        assertEquals(listOf(null, "{}", 2), listOf(deleted.reactionsJson, deleted.threadJson, deleted.threadReplyCount))
        assertEquals(chips, reactionRow().withExtrasOf(known).reactions())
    }

    @Test
    fun theColumnGivesBackWhatItGotAndADamagedOneHasNone() {
        val row = reactionRow()
        assertEquals(chips, row.copy(reactionsJson = encodeReactions(chips)).reactions())
        assertEquals("known, and none", "[]", encodeReactions(emptyList()))
        for (damaged in listOf(null, "", "{", "[{\"emoji\":1}]")) assertEquals(emptyList<Reaction>(), row.copy(reactionsJson = damaged).reactions())
    }
}
