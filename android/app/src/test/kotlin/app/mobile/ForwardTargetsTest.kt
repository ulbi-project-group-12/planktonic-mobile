package app.mobile

import app.mobile.chats.Conversation
import app.mobile.chats.ForwardKeys
import app.mobile.chats.ForwardPair
import app.mobile.chats.ForwardTarget
import app.mobile.chats.ForwardTargets
import app.mobile.chats.ForwardUnavailable
import app.mobile.chats.forwardTargets
import app.mobile.chats.forwardUnavailable
import app.mobile.data.local.ConversationKind
import app.mobile.tasks.Project
import app.mobile.ui.feed.ForwardState
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where a message can go (UL-608), and which presses are the same forward to the server. */
class ForwardTargetsTest {
    private fun channel(id: String, project: String = "WEB", isPrivate: Boolean = false, archived: Boolean = false, projectName: String = project) =
        Conversation(id, ConversationKind.CHANNEL, id, isPrivate = isPrivate, projectKey = project, projectName = projectName, archived = archived)

    private fun direct(id: String, active: Boolean = true) = Conversation(id, ConversationKind.DIRECT, id, active = active)

    private val group = Conversation("group", ConversationKind.GROUP, "Ada, Grace")
    private val projects = listOf(Project("WEB", "Web", true), Project("API", "Api", true), Project("OPEN", "Open", false))

    private fun ids(targets: ForwardTargets) = targets.rows.map { it.id }

    @Test
    fun theRuleAboutPublicChannelsIsTheWebs() {
        val public = channel("a")
        val private = channel("b", isPrivate = true)
        val cases = listOf(
            Triple(public, channel("c"), null),
            Triple(public, channel("c", project = "API"), ForwardUnavailable.OTHER_PROJECT),
            Triple(public, channel("c", project = "API", isPrivate = true), null),
            Triple(public, direct("d"), null),
            Triple(public, group, null),
            Triple(private, public, ForwardUnavailable.CLOSED_TO_PUBLIC),
            Triple(private, channel("c", isPrivate = true), null),
            Triple(direct("d"), public, ForwardUnavailable.CLOSED_TO_PUBLIC),
            Triple(group, public, ForwardUnavailable.CLOSED_TO_PUBLIC),
            Triple(group, direct("d"), null),
        )
        for ((from, to, expected) in cases) assertEquals("${from.id} to ${to.id}", expected, forwardUnavailable(from, to))
    }

    @Test
    fun whatTheReaderCanPostToIsOffered() {
        val rows = listOf(
            channel("source"), channel("sibling"), channel("old", archived = true), channel("other", project = "API"),
            channel("locked", project = "API", isPrivate = true), channel("notMine", project = "OPEN", isPrivate = true), channel("refused"),
            direct("ada"), direct("left", active = false), group,
        )
        val offered = forwardTargets(rows, projects, "SOURCE", closed = setOf("refused"))
        assertEquals(listOf("sibling", "locked", "ada", "group"), ids(offered))
        assertFalse("another project's public channels are left out without a word", offered.hidesPublic)
        assertEquals(ForwardTargets(), forwardTargets(rows, projects, "unknown"))
    }

    @Test
    fun aMessageThatIsNotFromAPublicChannelHidesThoseAndSaysSo() {
        val rows = listOf(channel("source", isPrivate = true), channel("sibling"), direct("ada"))
        assertEquals(listOf("ada") to true, forwardTargets(rows, projects, "source").let { ids(it) to it.hidesPublic })
        assertEquals("nothing was left out for that", false, forwardTargets(rows.filter { it.id != "sibling" }, projects, "source").hidesPublic)
        assertEquals("an archived one is no reason", false, forwardTargets(listOf(rows[0], channel("old", archived = true)), projects, "source").hidesPublic)
        // From an archived channel too.
        assertEquals(listOf("sibling"), ids(forwardTargets(listOf(channel("source", archived = true), channel("sibling")), projects, "source")))
    }

    @Test
    fun projectsAreToldApartByTheirKeys() {
        fun row(id: String, key: String, name: String) = ForwardTarget(id, ConversationKind.CHANNEL, false, key, name, id)
        val state = ForwardState(targets = ForwardTargets(listOf(row("a", "WEB", "Site"), row("b", "NEW", "Site"), row("c", "API", "Api"), row("ab", "WEB", "Site"))))
        assertEquals(listOf(Triple("WEB", true, 2), Triple("NEW", true, 1), Triple("API", false, 1)), state.projects.map { Triple(it.key, it.sharesName, it.targets.size) })
        // The search leaves one of the two: its name is still shared.
        assertEquals(listOf("NEW" to true), state.copy(query = " B ").projects.filter { it.key == "NEW" }.map { it.key to it.sharesName })
        assertEquals(listOf("ab", "b"), state.copy(query = "B").shown.map { it.id }.sorted())
    }

    @Test
    fun aNoteIsTheSameWhenTheServerKeepsTheSame() {
        fun same(a: String, b: String) = ForwardPair.of("t", a) == ForwardPair.of("t", b)
        for (blank in listOf(" ", "\t", "\n", "\u000B", "\u00A0", "\u2003", "\u2028", "\u2029", "\u3000", "\uFEFF")) {
            assertTrue(blank.codePointAt(0).toString(16), same("$blank note$blank", "note") && same(blank, ""))
        }
        for (kept in listOf("\u0085", "\u200B", "\u001C")) assertFalse(kept.codePointAt(0).toString(16), same("note$kept", "note"))
        assertTrue("another normal form", same("caf\u00E9", "cafe\u0301"))
        assertFalse(same("Note", "note"))
        assertFalse(same("a  b", "a b"))
        assertEquals(ForwardPair.of("ABC", ""), ForwardPair.of("abc", " "))
        assertNotEquals(ForwardPair.of("a", ""), ForwardPair.of("b", ""))
    }

    @Test
    fun aPairKeepsItsKeyUntilTheServerSaysThatItIsTaken() {
        val keys = ForwardKeys()
        val a = ForwardPair.of("a", "")
        val b = ForwardPair.of("b", "")
        val key = keys.keyFor(a, UUID::randomUUID)
        keys.doubt(a)
        assertNotEquals(key, keys.keyFor(b, UUID::randomUUID))
        assertEquals(key, keys.keyFor(a, UUID::randomUUID))
        assertTrue(keys.isDoubtful(a) && !keys.isDoubtful(b))
        assertTrue(keys.hasOther(b) && keys.hasOther(null) && !keys.hasOther(a))
        // The next process has those that may exist, the one on its way too.
        val next = ForwardKeys(keys.saved(sending = b))
        assertTrue(next.isDoubtful(a) && next.isDoubtful(b))
        assertEquals(key, next.keyFor(a, UUID::randomUUID))
        keys.settle(a)
        assertFalse(keys.isDoubtful(a))
        assertEquals(emptyList<Any>(), keys.saved(sending = null))
        keys.renew(a)
        assertNotEquals(key, keys.keyFor(a, UUID::randomUUID))
    }
}
