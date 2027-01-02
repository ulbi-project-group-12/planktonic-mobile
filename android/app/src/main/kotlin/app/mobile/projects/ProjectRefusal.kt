package app.mobile.projects

import app.mobile.api.infrastructure.Serializer
import app.mobile.auth.NotSentException
import app.mobile.files.UploadApiException
import app.mobile.tasks.isBareRefusal
import app.mobile.tasks.isRefusal
import app.mobile.tasks.neverLeft
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import retrofit2.HttpException

/** What a failed request of a project says. The body of an answer can be read once, so all of it is read here. */
internal class ProjectRefusal(error: Throwable) {
    /** Before the body is read: it looks into it as well. */
    private val retryAfterMs: Long? = (error as? HttpException)?.takeIf { it.code() == 429 }?.let { UploadApiException.of(it).retryAfterMs }
    val status: Int? = (error as? HttpException)?.code()
    private val body: JsonObject? = (error as? HttpException)?.response()?.errorBody()?.source()?.let { source ->
        try {
            if (source.request(MAX_BODY + 1)) null else Serializer.kotlinxSerializationJson.parseToJsonElement(source.readUtf8()) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.io.IOException) {
            null
        }
    }
    val code: String? = text(body?.get("code"))

    /** The app itself held it back: what it was for was refused meanwhile. The connection may be fine. */
    val wasHeld: Boolean = error is NotSentException

    val neverLeft: Boolean = status == null && error.neverLeft()

    /** Whether the server may have done what it was asked all the same. */
    val mayHaveLanded: Boolean = if (status == null) !neverLeft else status == 408 || status >= 500 || isBareRefusal(status, code)

    /** The reader is not in the workspace. */
    val isWorkspaceGone: Boolean = status == 404 && code == "workspace.not_found"

    /** The place that was asked for is not there for the reader, or the right is not. Not a word of a proxy, nor one about the account. */
    val isOfPlace: Boolean = isRefusal(status, code)

    val isKeyTaken: Boolean = status == 409 && code == "project.key_taken"

    /** How long to ask nothing, after a 429. */
    val waitMs: Long? = if (status == 429) retryAfterMs ?: DEFAULT_WAIT_MS else null

    /** The fields that a 400 names. */
    val paths: Set<String> = if (status != 400) emptySet() else (body?.get("issues") as? JsonArray).orEmpty().mapNotNullTo(mutableSetOf()) { issue ->
        ((issue as? JsonObject)?.get("path")).let { path -> text(path) ?: text((path as? JsonArray)?.firstOrNull()) }
    }

    /**
     * The stored texts, which `project.version_conflict` carries: nothing of the save was done. Read by hand, since the generated model needs all of a
     * project, which another 409 has not. Null for any other answer: that is a failure like others.
     */
    val stored: ProjectTexts? = (body?.get("project") as? JsonObject)?.takeIf { status == 409 && code == "project.version_conflict" }?.let { project ->
        val name = text(project["name"])
        val description = text(project["description"])
        if (name == null || description == null) null else ProjectTexts(name, description)
    }

    private companion object {
        const val MAX_BODY = 512L * 1024
        const val DEFAULT_WAIT_MS = 10_000L

        fun text(element: JsonElement?): String? = (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    }
}
