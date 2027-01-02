package app.mobile.ui.projects

import androidx.lifecycle.SavedStateHandle
import app.mobile.projects.NewProjectField
import app.mobile.projects.NewProjectForm
import app.mobile.projects.ProjectDoubt
import app.mobile.projects.ProjectDraft
import app.mobile.projects.ProjectEdit
import app.mobile.projects.ProjectField
import app.mobile.tasks.Place
import app.mobile.tasks.trimmedByApi
import app.mobile.ui.feed.SavedTexts
import app.mobile.ui.tasks.NewTaskDrafts
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
internal data class SavedText(val text: String, val known: List<String>, val isCut: Boolean = false)

/** One form: of the project [projectKey], or a new one with null. [owner] is the id of the sign-in, which outlives the process. */
@Serializable
internal data class SavedProject(
    val owner: String,
    val slug: String,
    val projectKey: String? = null,
    val name: SavedText? = null,
    val description: SavedText? = null,
    val key: String = "",
    val isKeyTouched: Boolean = false,
    val doubt: ProjectDoubt? = null,
) {
    val length: Int
        get() = owner.length + slug.length + key.length + doubt?.names.orEmpty().sumOf { it.length } +
            listOfNotNull(name, description).sumOf { text -> text.text.length + text.known.sumOf { it.length } }
}

/**
 * The typed texts of projects (UL-631) in the saved state, for a process that the system ends. All of a text that the server would take is saved, and only
 * the beginning of a longer one; the [MAX_FORMS] forms changed last, which count in the room of [SavedTexts]. Of the texts that a save may have stored the
 * last few are saved: one that is missing makes the app ask once more, never overwrite. On the main thread only.
 */
internal class ProjectDrafts(private val savedState: SavedStateHandle, private val texts: SavedTexts) {
    /** All of them, the oldest change first: one that is not saved keeps its turn too. */
    private var forms = read()
    private var saved = forms

    fun of(owner: String): List<SavedProject> = forms.filter { it.owner == owner }

    /** All forms of [owner] as they are now, and no others: another account never sees a text. */
    fun put(owner: String?, edits: Map<Place, Map<String, ProjectEdit>>, new: Map<Place, NewProjectForm>) {
        val now = if (owner == null) emptyList() else {
            edits.flatMap { (place, all) -> all.map { (key, edit) -> savedOf(owner, place.slug, key, edit) } } + new.map { (place, form) -> savedOf(owner, place.slug, form) }
        }
        val former = forms
        // One that did not change keeps its place.
        forms = former.filter { it in now } + now.filter { it !in former }
        val last = forms.takeLast(MAX_FORMS)
        if (last == saved) return
        saved = last
        val length = last.sumOf { it.length }
        if (length == 0) texts.remove(this) else texts.put(this, last, length, least = length) {}
        if (last.isEmpty()) savedState.remove<String>(SAVED) else savedState[SAVED] = Json.encodeToString(ListSerializer(SavedProject.serializer()), last)
    }

    /** The screens are gone: their texts take no room any more, and what is saved stays. */
    fun release() = texts.remove(this)

    private fun savedOf(owner: String, slug: String, key: String, edit: ProjectEdit): SavedProject {
        fun of(field: ProjectField) = edit.drafts[field]?.let { draft ->
            // The process may end before the answer.
            val last = edit.sending[field]?.let(draft::withKnown) ?: draft
            SavedText(kept(field, draft.text), last.known.take(1) + last.known.drop(1).takeLast(KNOWN_KEPT), draft.isCut || isLong(field, draft.text))
        }
        return SavedProject(owner, slug, key, name = of(ProjectField.NAME), description = of(ProjectField.DESCRIPTION))
    }

    private fun savedOf(owner: String, slug: String, form: NewProjectForm): SavedProject {
        fun of(text: String, field: ProjectField) = SavedText(kept(field, text), emptyList(), fieldOf(field) in form.cut || isLong(field, text))
        return SavedProject(
            owner, slug, name = of(form.name, ProjectField.NAME), description = of(form.description, ProjectField.DESCRIPTION),
            key = form.key.take(KEY_KEPT), isKeyTouched = form.isKeyTouched, doubt = form.doubt,
        )
    }

    private fun read(): List<SavedProject> = savedState.get<String>(SAVED)?.let {
        try {
            json.decodeFromString(ListSerializer(SavedProject.serializer()), it)
        } catch (_: IllegalArgumentException) {
            null
        }
    }.orEmpty()

    companion object {
        const val SAVED = "projects.texts"
        const val MAX_FORMS = 5
        const val KNOWN_KEPT = 3
        private const val KEY_KEPT = 100

        /** Not all of the text is saved. The spaces around it are not sent, and do not count. */
        fun isLong(field: ProjectField, text: String): Boolean = text.trimmedByApi().length > room(field)

        private fun kept(field: ProjectField, text: String): String = if (text.length <= room(field)) text else NewTaskDrafts.beginning(text.trimmedByApi(), room(field))

        private fun fieldOf(field: ProjectField) = if (field == ProjectField.NAME) NewProjectField.NAME else NewProjectField.DESCRIPTION

        /** What is saved of a text in any case. */
        fun room(field: ProjectField): Int = if (field == ProjectField.NAME) NewTaskDrafts.TITLE_BEGINNING else NewTaskDrafts.DETAILS_BEGINNING

        fun draftsOf(saved: SavedProject): Map<ProjectField, ProjectDraft> = buildMap {
            saved.name?.let { put(ProjectField.NAME, ProjectDraft(it.text, it.known, it.isCut)) }
            saved.description?.let { put(ProjectField.DESCRIPTION, ProjectDraft(it.text, it.known, it.isCut)) }
        }.filterValues { it.known.isNotEmpty() }

        fun formOf(saved: SavedProject) = NewProjectForm(
            saved.name?.text.orEmpty(), saved.key, saved.isKeyTouched, saved.description?.text.orEmpty(), saved.doubt,
            cut = setOfNotNull(NewProjectField.NAME.takeIf { saved.name?.isCut == true }, NewProjectField.DESCRIPTION.takeIf { saved.description?.isCut == true }),
        )

        /** A later version may have written more. */
        private val json = Json { ignoreUnknownKeys = true }
    }
}
