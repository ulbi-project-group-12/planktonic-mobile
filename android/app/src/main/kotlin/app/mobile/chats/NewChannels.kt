package app.mobile.chats

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.ChannelCreateRequest
import app.mobile.auth.SINGLE_SHOT_TIMEOUT_MS
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignedIn
import app.mobile.di.SingleShot
import app.mobile.files.UploadApiException
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.isOfAccount
import app.mobile.tasks.isBareRefusal
import app.mobile.tasks.namesNoWorkspace
import app.mobile.tasks.neverLeft
import app.mobile.tasks.projectLossOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import retrofit2.HttpException
import java.io.IOException
import javax.inject.Inject

sealed interface CreateChannelResult {
    data class Created(val channelId: String, val name: String, val isPrivate: Boolean) : CreateChannelResult

    /** A name is one in the whole workspace, so the channel that has it may be one the user cannot see. */
    data object NameTaken : CreateChannelResult

    data object Forbidden : CreateChannelResult

    /** The project, or the workspace, is not there for this user. */
    data object Gone : CreateChannelResult

    data object NameRefused : CreateChannelResult

    data object DescriptionRefused : CreateChannelResult

    data object Refused : CreateChannelResult

    data class RateLimited(val waitMs: Long) : CreateChannelResult

    /** The request never left. */
    data object Offline : CreateChannelResult

    /** No clear answer: the channel may exist. */
    data object Unknown : CreateChannelResult

    data object SignInEnded : CreateChannelResult
}

/** A new channel of a project (UL-619). */
class NewChannels @Inject constructor(
    @param:SingleShot private val channelsApi: SessionApi<ChannelsApi>,
    private val signIns: SignIns,
    private val tasks: TaskRepository? = null,
) {
    /** One POST, never repeated: the route takes no idempotency key. */
    suspend fun create(
        signIn: Int,
        slug: String,
        projectKey: String,
        name: String,
        description: String,
        isPrivate: Boolean,
    ): CreateChannelResult = signIns.boundOr(CreateChannelResult.SignInEnded, signIn) {
        val type = if (isPrivate) ChannelCreateRequest.Type.PRIVATE else ChannelCreateRequest.Type.PUBLIC
        val request = ChannelCreateRequest(name = name, description = description, type = type)
        withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) { post(slug, projectKey, request) } ?: CreateChannelResult.Unknown
    }

    private suspend fun SignedIn.post(slug: String, projectKey: String, request: ChannelCreateRequest): CreateChannelResult {
        val askedAt = tasks?.asking() ?: 0
        return try {
            val answer = channelsApi { channelCreate(slug, projectKey, request) }
            CreateChannelResult.Created(answer.id.toString(), answer.name, answer.type == "PRIVATE")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: HttpException) {
            // Its members may create channels, so whoever may not is not in the project. The caller reads the lists.
            if (error.namesNoWorkspace()) write { tasks?.closeWorkspace(slug, askedAt) }
            else projectLossOf(error)?.let { loss -> write { tasks?.projectRefused(slug, projectKey, loss, askedAt, listsFollow = true) } }
            refusalOf(error)
        } catch (error: Exception) {
            if (error.neverLeft()) CreateChannelResult.Offline else CreateChannelResult.Unknown
        }
    }

    private fun refusalOf(error: HttpException): CreateChannelResult = when (val status = error.code()) {
        400 -> fieldRefusal(error)
        // Of a proxy, maybe after the api had the request.
        403 if isBareRefusal(status, error.peekCode()) -> CreateChannelResult.Unknown
        404 if isBareRefusal(status, error.peekCode()) -> CreateChannelResult.Unknown
        403 -> if (error.isOfAccount()) CreateChannelResult.Refused else CreateChannelResult.Forbidden
        404 -> CreateChannelResult.Gone
        409 -> CreateChannelResult.NameTaken
        // A 408 is a proxy giving up, maybe after the api had the request.
        408 -> CreateChannelResult.Unknown
        429 -> CreateChannelResult.RateLimited(UploadApiException.of(error).retryAfterMs ?: DEFAULT_WAIT_MS)
        else -> if (status in 400..499) CreateChannelResult.Refused else CreateChannelResult.Unknown
    }

    /** `issues[].path` of a `validation.failed` names the field. */
    private fun fieldRefusal(error: HttpException): CreateChannelResult {
        val paths = try {
            val body = error.response()?.errorBody()?.string().orEmpty()
            val issues = (Serializer.kotlinxSerializationJson.parseToJsonElement(body) as? JsonObject)?.get("issues") as? JsonArray
            issues.orEmpty().mapNotNull { ((it as? JsonObject)?.get("path") as? JsonPrimitive)?.contentOrNull }
        } catch (_: IllegalArgumentException) {
            emptyList()
        } catch (_: IOException) {
            emptyList()
        }
        return when {
            "name" in paths -> CreateChannelResult.NameRefused
            "description" in paths -> CreateChannelResult.DescriptionRefused
            else -> CreateChannelResult.Refused
        }
    }

    private companion object {
        const val DEFAULT_WAIT_MS = 10_000L
    }
}
