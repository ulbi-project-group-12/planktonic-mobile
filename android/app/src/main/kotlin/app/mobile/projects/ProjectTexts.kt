package app.mobile.projects

import app.mobile.tasks.trimmedByApi
import app.mobile.workspace.WorkspaceSlug

/** What a person types of a project. [max] is of packages/contracts, in UTF-16 units. */
enum class ProjectField(val max: Int) {
    NAME(80),
    DESCRIPTION(1000),
}

data class ProjectTexts(val name: String, val description: String) {
    operator fun get(field: ProjectField): String = if (field == ProjectField.NAME) name else description
}

/** Why a text is not taken. The first five are found before anything is sent. */
enum class ProjectTextProblem { REQUIRED, TOO_LONG, KEY_PATTERN, NULL_CHARACTER, KEY_TAKEN, REFUSED }

internal fun problemOf(field: ProjectField, text: String): ProjectTextProblem? {
    val sent = text.trimmedByApi()
    return when {
        field == ProjectField.NAME && sent.isEmpty() -> ProjectTextProblem.REQUIRED
        sent.length > field.max -> ProjectTextProblem.TOO_LONG
        '\u0000' in sent -> ProjectTextProblem.NULL_CHARACTER
        else -> null
    }
}

/**
 * A field that the person typed in (UL-631), the rule of `project-editor.tsx` of the web. [known] is the stored text they began to change, as it was,
 * then those they have sent or agreed to replace: a save whose answer was lost may have been stored, and is not a colleague's.
 */
data class ProjectDraft(
    val text: String,
    val known: List<String>,
    /** The end of the text was lost with the last process. */
    val isCut: Boolean = false,
) {
    val sent: String get() = text.trimmedByApi()

    /** After a save that may have been stored the text goes out again, whatever it is. */
    val isChanged: Boolean get() = known.size > 1 || sent != known.first()

    /**
     * As many as the api takes. The first says whether the text is changed at all, so the one sent or agreed to longest ago goes: if that is what is
     * stored, the person is asked.
     */
    fun withKnown(added: String): ProjectDraft {
        val later = known.drop(1)
        if (known.first() == added) return this
        return copy(known = listOf(known.first()) + (later - added + added).takeLast(EXPECTED_MAX - 1))
    }

    companion object {
        /** `PROJECT_EXPECTED_VALUES_MAX` of packages/contracts. */
        const val EXPECTED_MAX = 10
    }
}

/** A text that somebody else has changed too. */
data class ProjectConflict(val field: ProjectField, val mine: String, val theirs: String)

/** What both have changed, and not to the same text: the api had [stored] when it refused the save of [drafts]. */
internal fun conflictsOf(drafts: Map<ProjectField, ProjectDraft>, stored: ProjectTexts): List<ProjectConflict> =
    drafts.filterValues { it.isChanged }.mapNotNull { (field, draft) ->
        val theirs = stored[field]
        if (theirs == draft.sent || theirs in draft.known) null else ProjectConflict(field, draft.sent, theirs)
    }

/** PROJECT_KEY_PATTERN of packages/contracts and `keyify` of the web. */
object ProjectKeys {
    private val PATTERN = Regex("^[A-Z][A-Z0-9]{1,9}$")
    private const val MAX = 10

    fun isValid(key: String): Boolean = PATTERN.matches(key)

    /** A key for the [name]: its first ten letters, or the first letters of its words. Empty when that makes none. */
    fun suggest(name: String): String {
        val words = WorkspaceSlug.transliterate(name.lowercase()).uppercase().split(Regex("[^A-Z0-9]+")).filter { it.isNotEmpty() && it[0] in 'A'..'Z' }
        val key = if (words.size == 1) words.single().take(MAX) else words.joinToString("") { it.take(1) }.take(MAX)
        return key.takeIf(::isValid).orEmpty()
    }
}
