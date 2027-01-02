package app.mobile

import app.mobile.projects.ProjectConflict
import app.mobile.projects.ProjectDraft
import app.mobile.projects.ProjectField
import app.mobile.projects.ProjectKeys
import app.mobile.projects.ProjectRefusal
import app.mobile.projects.ProjectTextProblem
import app.mobile.projects.ProjectTexts
import app.mobile.projects.conflictsOf
import app.mobile.projects.problemOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

/** The rules of a project's texts and key (UL-631), the same as the web's. */
class ProjectTextsTest {
    /** Code points, so this source has no Cyrillic (UL-457). */
    private fun ru(vararg codes: Int) = codes.joinToString("") { it.toChar().toString() }

    @Test
    fun theKeyComesFromTheNameAsOnTheWeb() {
        val veb = ru(0x412, 0x435, 0x431)
        val app = ru(0x43F, 0x440, 0x438, 0x43B, 0x43E, 0x436, 0x435, 0x43D, 0x438, 0x435)
        val a = ru(0x410)
        val b = ru(0x411)
        val cases = mapOf(
            "$veb $app" to "VP",
            "  $veb-$app!  " to "VP",
            "$veb 2.0 $app" to "VP",
            "Mobile App 2026" to "MA",
            "ios app" to "IA",
            "Backend" to "BACKEND",
            ru(0x41C, 0x43E, 0x43D, 0x43E, 0x43B, 0x438, 0x442) to "MONOLIT",
            ru(0x416, 0x443, 0x440, 0x43D, 0x430, 0x43B) to "ZHURNAL",
            ru(0x401, 0x43B, 0x43A, 0x430) + " project" to "YP",
            "42 backend" to "BACKEND",
            "Superprojectmega" to "SUPERPROJE",
            "$a$b" to "AB",
            "$a $b" to "AB",
            a to "", "x" to "", "1C $b" to "", "" to "", "!!!" to "", "123" to "",
        )
        for ((name, key) in cases) assertEquals(name, key, ProjectKeys.suggest(name))
    }

    @Test
    fun aKeyIsCheckedAsTheApiDoes() {
        for (key in listOf("AB", "A1", "ABCDEFGHIJ")) assertTrue(key, ProjectKeys.isValid(key))
        for (key in listOf("", "A", "1A", "ABCDEFGHIJK", "ab", "A B", "A-B", "AB\n")) assertFalse(key, ProjectKeys.isValid(key))
    }

    @Test
    fun textsAreCheckedAsTheyWouldBeSent() {
        assertEquals(ProjectTextProblem.REQUIRED, problemOf(ProjectField.NAME, " \uFEFF "))
        assertNull(problemOf(ProjectField.NAME, " " + "a".repeat(80) + " "))
        assertEquals(ProjectTextProblem.TOO_LONG, problemOf(ProjectField.NAME, "a".repeat(81)))
        assertNull(problemOf(ProjectField.DESCRIPTION, ""))
        assertNull(problemOf(ProjectField.DESCRIPTION, "a".repeat(1000)))
        assertEquals(ProjectTextProblem.TOO_LONG, problemOf(ProjectField.DESCRIPTION, "a".repeat(1001)))
        assertEquals(ProjectTextProblem.NULL_CHARACTER, problemOf(ProjectField.DESCRIPTION, "a\u0000b"))
    }

    @Test
    fun aTextIsChangedOnceItDiffersOrMayHaveBeenSaved() {
        assertFalse(ProjectDraft(" Core ", listOf("Core")).isChanged)
        assertTrue(ProjectDraft("Core 2", listOf("Core")).isChanged)
        assertTrue(ProjectDraft("Core", listOf("Core", "Core 2")).isChanged)
    }

    @Test
    fun theFirstSeenTextStaysKnownAndTheOldestLaterOneGoes() {
        val draft = (1..12).fold(ProjectDraft("x", listOf("first"))) { now, n -> now.withKnown("sent $n") }
        assertEquals(listOf("first") + (4..12).map { "sent $it" }, draft.known)
        assertEquals("one that is known goes to the end, once", draft.known - "sent 5" + "sent 5", draft.withKnown("sent 5").known)
        assertEquals(draft, draft.withKnown("first"))
    }

    @Test
    fun onlyAnUnseenTextOfSomebodyElseIsAConflict() {
        val drafts = mapOf(ProjectField.NAME to ProjectDraft("Mine ", listOf("Core", "Sent")), ProjectField.DESCRIPTION to ProjectDraft("about", listOf("about")))
        assertEquals(listOf(ProjectConflict(ProjectField.NAME, "Mine", "Theirs")), conflictsOf(drafts, ProjectTexts("Theirs", "new")))
        for (stored in listOf("Core", "Sent", "Mine")) assertEquals(stored, emptyList<ProjectConflict>(), conflictsOf(drafts, ProjectTexts(stored, "new")))
    }

    @Test
    fun onlyTheVersionConflictWithItsTextsIsReadAsOne() {
        fun stored(status: Int, body: String) = ProjectRefusal(httpError(status, body)).stored
        val project = """"project":{"name":"N","description":"D"}"""
        assertEquals(ProjectTexts("N", "D"), stored(409, """{"code":"project.version_conflict",$project}"""))
        assertNull(stored(409, """{"code":"project.key_taken",$project}"""))
        assertNull(stored(409, """{"code":"project.version_conflict"}"""))
        assertNull(stored(409, """{"code":"project.version_conflict","project":{"name":"N"}}"""))
        assertNull(stored(409, "<html>"))
        assertNull(stored(400, """{"code":"project.version_conflict",$project}"""))
    }

    @Test
    fun whatMayHaveBeenDoneIsToldFromWhatWasRefused() {
        for (unclear in listOf(IOException(), httpError(500), httpError(503), httpError(408), refusal(403, null), refusal(404, null))) assertTrue("$unclear", ProjectRefusal(unclear).mayHaveLanded)
        for (clear in listOf(UnknownHostException(), refusal(403, "project.update_forbidden"), refusal(404, "project.not_found"), httpError(400), httpError(409), httpError(429))) {
            assertFalse("$clear", ProjectRefusal(clear).mayHaveLanded)
        }
        assertFalse("a refusal of a proxy", ProjectRefusal(refusal(404, null)).isOfPlace)
        assertFalse("of the account", ProjectRefusal(refusal(403, "auth.account_blocked")).isOfPlace)
        assertEquals(setOf("name"), ProjectRefusal(httpError(400, """{"issues":[{"path":"name"},{"code":"x"}]}""")).paths)
        assertEquals(10_000L, ProjectRefusal(httpError(429)).waitMs)
        assertEquals(3_000L, ProjectRefusal(httpError(429, """{"retryAfterSeconds":3}""")).waitMs)
    }
}
