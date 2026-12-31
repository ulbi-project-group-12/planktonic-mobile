package app.mobile.data

import app.mobile.api.infrastructure.Serializer
import app.mobile.chats.Uuid7
import app.mobile.chats.peekCode
import app.mobile.tasks.isBareRefusal
import app.mobile.tasks.neverLeft
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import retrofit2.HttpException
import java.io.IOException
import java.util.UUID

/** Why a request that carries a `clientRequestId` made nothing the user was told of. */
sealed interface CreateFailure {
    /** Something was made earlier under this key, and not of this content. Its [id], null when the user cannot read it now. */
    data class KeyUsed(val id: String?) : CreateFailure

    /** This request made nothing. It says nothing about the earlier ones. */
    data object Refused : CreateFailure

    /** No clear answer: it may have been made. */
    data object Lost : CreateFailure

    companion object {
        /**
         * [keyUsed] is the api's code for a used key; the 409 names what was made in [naming].
         *
         * The refusals are the web's (`create-attempts.ts`): 4xx but for 408, which is a proxy giving up, and what never
         * left the device. A cancellation is lost too, and is for the caller to pass on.
         */
        fun of(error: Throwable, keyUsed: String, naming: String): CreateFailure {
            if (error !is HttpException) return if (error.neverLeft()) Refused else Lost
            if (error.code() == 409) {
                val body = error.body()
                if (body?.text("code") == keyUsed) return KeyUsed(body.text(naming))
            }
            return if (error.code() in 400..499 && error.code() != 408 && !isBareRefusal(error.code(), error.peekCode())) Refused else Lost
        }

        /** The body stays for whoever reads it next. */
        private fun HttpException.body(): JsonObject? = try {
            response()?.errorBody()?.source()?.peek()?.readUtf8()?.let { Serializer.kotlinxSerializationJson.parseToJsonElement(it) as? JsonObject }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        }

        private fun JsonObject.text(field: String): String? = (get(field) as? JsonPrimitive)?.contentOrNull
    }
}

/**
 * One thing being created until it is known what became of it, so that a repeat after a lost answer makes no second one
 * (UL-1061; `create-attempts.ts` on the web, `CreateAttempt` on iOS). For an api that takes a `clientRequestId`.
 *
 * One key serves until the fate of everything sent under it is known, also when the content has changed since: the server
 * then makes the new content, or says what is there already. A new key before that could make a second thing. Nothing is
 * sent from here, and never twice for one press.
 *
 * Its owner keeps one for each sign-in and place (a workspace, a form), longer than any form or view model, and [clear]s it
 * when the sign-in ends. In memory only: the next process does not know it.
 *
 * [now] is in monotonic milliseconds.
 */
class CreateAttempt<Content : Any>(
    private val now: () -> Long,
    private val newKey: () -> UUID = { Uuid7.generate(System.currentTimeMillis()) },
) {
    /** A request on its way. */
    class Sending<Content : Any> internal constructor(val key: UUID, val content: Content, internal val number: Int)

    /** Something that exists already. The key is free again: another press makes a separate thing. */
    data class Earlier<Content : Any> internal constructor(
        /** Null when the user cannot read it now. */
        val id: String?,
        /** What it was made of, as far as that is known. */
        val content: Content?,
        /** Made just now by a press, rather than found under a used key. */
        val isJustMade: Boolean,
        /** The form it was made from, when that one stays: its content had changed since the press. */
        internal val keeper: Int?,
        /** The forms opened by then: they were on screen when it came up. A later one is not told of it again. */
        internal val openings: Int,
        internal val at: Long,
    )

    data class State<Content : Any> internal constructor(
        val isSending: Boolean = false,
        /** Everything sent under the key without a clear answer, what was sent last at the end: any one of it may have been made. */
        val unanswered: List<Content> = emptyList(),
        internal val earlier: Earlier<Content>? = null,
    ) {
        /** What exists already, for the form [opening] that now holds [content]. */
        fun earlier(opening: Int, content: Content): Earlier<Content>? = earlier?.takeIf {
            // Another form's success matters only to one that would make the same.
            opening <= it.openings && (!it.isJustMade || it.keeper == opening || it.content == content)
        }
    }

    private val mutableState = MutableStateFlow(State<Content>())
    val state: StateFlow<State<Content>> = mutableState.asStateFlow()
    private var key: UUID? = null
    private var openings = 0
    private var sends = 0

    /** A form came on screen. The number stands for this stay of it. */
    @Synchronized
    fun open(): Int = ++openings

    /** The user was told of [id], but it cannot be read any more. */
    @Synchronized
    fun earlierIsGone(id: String) {
        val state = mutableState.value
        if (state.earlier?.id == id) mutableState.value = state.copy(earlier = state.earlier.copy(id = null))
    }

    /** False while a request is on its way, or when the button of the form [opening] has only just changed its meaning. */
    @Synchronized
    fun mayBegin(content: Content, opening: Int): Boolean {
        val state = mutableState.value
        val earlier = state.earlier(opening, content)
        return !state.isSending && (earlier == null || now() - earlier.at >= PRESS_GUARD_MS)
    }

    /** A press in the form [opening]. Null when nothing may be sent for it, see [mayBegin]. */
    @Synchronized
    fun begin(content: Content, opening: Int): Sending<Content>? {
        if (!mayBegin(content, opening)) return null
        val state = mutableState.value
        val key = key.takeIf { state.unanswered.isNotEmpty() } ?: newKey()
        this.key = key
        mutableState.value = State(isSending = true, unanswered = state.unanswered)
        return Sending(key, content, ++sends)
    }

    /**
     * [id] was made. Without a form to tell the user ([isShown]) it counts as unanswered: the next press then finds it
     * rather than make another. [keeper]: the form that sent it and stays, with other content by now.
     */
    @Synchronized
    fun made(id: String, sending: Sending<Content>, isShown: Boolean, keeper: Int? = null) {
        if (!isShown) return failed(CreateFailure.Lost, sending)
        if (!isOut(sending)) return
        mutableState.value = State(earlier = Earlier(id, sending.content, isJustMade = true, keeper, openings, now()))
    }

    /**
     * The user sees what [sending] made. For a form that goes with the 201: its answer counts as lost ([made] without isShown)
     * until the thing is on screen, which may never come. Nothing changes when a newer request is out, or the key has a word of its own since.
     */
    @Synchronized
    fun shown(id: String, sending: Sending<Content>) {
        val state = mutableState.value
        if (state.isSending || state.unanswered.isEmpty() || key != sending.key) return
        mutableState.value = State(earlier = Earlier(id, sending.content, isJustMade = true, keeper = null, openings, now()))
    }

    /** [failure] is told in a form on screen. With none there it is [CreateFailure.Lost], whatever the answer: the next press asks again. */
    @Synchronized
    fun failed(failure: CreateFailure, sending: Sending<Content>) {
        if (!isOut(sending)) return
        val unanswered = mutableState.value.unanswered
        mutableState.value = when (failure) {
            // The earlier ones may still have been made.
            CreateFailure.Refused -> State(unanswered = unanswered)
            CreateFailure.Lost -> State(unanswered = unanswered - sending.content + sending.content)
            is CreateFailure.KeyUsed -> {
                val content = unanswered.filter { it != sending.content }.singleOrNull()
                State(earlier = Earlier(failure.id, content, isJustMade = false, keeper = null, openings, now()))
            }
        }
    }

    /** False for an answer that was given up, or from before [clear]. */
    private fun isOut(sending: Sending<Content>) = mutableState.value.isSending && sending.number == sends

    /** The sign-in is over: nothing of it is kept, and an answer still on its way changes nothing. */
    @Synchronized
    fun clear() {
        key = null
        mutableState.value = State()
    }

    companion object {
        /**
         * How long the button of a form means nothing after an [Earlier] came up in it: the second press of a double tap
         * must not make a separate thing. `MOVED_PRESS_GUARD_MS` on the web.
         */
        const val PRESS_GUARD_MS = 500L
    }
}

/** The [CreateAttempt]s of one kind of thing by [Place], which has the sign-in in it. Its owner ends it with the sign-in. */
open class CreateAttempts<Place : Any, Content : Any>(private val now: () -> Long) {
    private val attempts = mutableMapOf<Place, CreateAttempt<Content>>()

    @Synchronized
    fun of(place: Place): CreateAttempt<Content> = attempts.getOrPut(place) { CreateAttempt(now) }

    @Synchronized
    fun clear() {
        attempts.values.forEach { it.clear() }
        attempts.clear()
    }

    companion object {
        /** Monotonic, also in plain JVM tests. */
        fun monotonicMs(): Long = System.nanoTime() / 1_000_000
    }
}
