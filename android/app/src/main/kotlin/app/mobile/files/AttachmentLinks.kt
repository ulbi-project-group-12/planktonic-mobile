package app.mobile.files

import app.mobile.api.apis.FilesApi
import app.mobile.api.models.FilesSign200ResponseFilesInner
import app.mobile.api.models.FilesSignRequest
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.data.Clock
import app.mobile.di.ApplicationScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import retrofit2.HttpException

/** A signed file link and the variants prepared for image rendering. */
data class SignedAttachmentLink(
    val url: String,
    val thumbUrl: String?,
    val previewUrl: String?,
    /** End of the web's fresh window on the local monotonic clock; server time is never compared with the device's. */
    val freshUntilElapsedRealtimeMs: Long,
    /** The session generation that signed it; image cache keys are scoped by it. */
    val signIn: Int,
)

/** What one attachment knows about its short-lived link. */
sealed interface AttachmentLinkState {
    data object Loading : AttachmentLinkState

    data class Signed(
        val link: SignedAttachmentLink,
        val refreshFailed: Boolean = false,
        /** Finished sign rounds for this file, failed ones included: the image rows key their retry budget on it. */
        val refreshes: Int = 0,
    ) : AttachmentLinkState

    /** PENDING while the worker prepares it, or unavailable after its retries. */
    data object Unavailable : AttachmentLinkState

    /** Signing failed; the next render asks again. */
    data object Failed : AttachmentLinkState
}

private sealed interface LinkFetch {
    data class Signed(val link: SignedAttachmentLink) : LinkFetch

    data object Unavailable : LinkFetch
}

/**
 * One-tick batching of `POST /files/sign`, as `createLinkBatcher` on the web: one request for all
 * ids asked together, split at the api's limit; an id missing from an answer is unavailable.
 */
private class AttachmentLinkBatcher(
    private val scope: CoroutineScope,
    private val batchWindowMs: Long = 25,
    private val maxIds: Int = FILE_SIGN_MAX_IDS,
    private val sign: suspend (Int, List<String>) -> Map<String, LinkFetch>,
) {
    private data class BatchKey(val signIn: Int, val id: String)

    private data class Waiting(val signIn: Int, val id: String, val result: CompletableDeferred<LinkFetch>)

    private val lock = Mutex()
    private val waiting = linkedMapOf<BatchKey, Waiting>()
    private var flushScheduled = false

    suspend fun load(id: String, signIn: Int): LinkFetch {
        val key = BatchKey(signIn, id)
        val waiter = Waiting(signIn, id, CompletableDeferred())
        val existing = lock.withLock {
            waiting[key]?.result ?: run {
                waiting[key] = waiter
                if (!flushScheduled) {
                    flushScheduled = true
                    scope.launch {
                        delay(batchWindowMs)
                        flush()
                    }
                }
                null
            }
        }
        return (existing ?: waiter.result).await()
    }

    private suspend fun flush() {
        val chunks = lock.withLock {
            flushScheduled = false
            val all = waiting.values.toList()
            waiting.clear()
            all.groupBy { it.signIn }.values.flatMap { group -> group.chunked(maxIds) }
        }
        for (chunk in chunks) {
            try {
                val answers = sign(chunk.first().signIn, chunk.map { it.id })
                for (one in chunk) one.result.complete(answers[one.id] ?: LinkFetch.Unavailable)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                for (one in chunk) one.result.completeExceptionally(failure)
            }
        }
    }

    companion object {
        const val FILE_SIGN_MAX_IDS = 100
    }
}

/**
 * Signed links by file id. They live in memory only, are refreshed before their expiry margin, are
 * never logged, and disappear with the account. Nothing here adds the app's session headers: only
 * `/files/sign` is an api call; the urls themselves are handed to the storage client or image loader.
 */
@Singleton
class FileLinkRepository @Inject constructor(
    private val filesApi: SessionApi<FilesApi>,
    private val signIns: SignIns,
    private val clock: Clock,
    @ApplicationScope private val applicationScope: CoroutineScope,
) : SignOutHook {
    private val statesFlow = MutableStateFlow<Map<String, AttachmentLinkState>>(emptyMap())

    /** The immutable snapshot composes observe. Keys are lowercase UUID strings. */
    val states: StateFlow<Map<String, AttachmentLinkState>> = statesFlow.asStateFlow()

    private val stateLock = Any()
    private val inflight = mutableSetOf<String>()
    private val unavailableAnswers = mutableMapOf<String, Int>()

    /** Finished rounds by id; kept through [AttachmentLinkState.Unavailable] and Failed, so the count never goes back. */
    private val finishedRounds = mutableMapOf<String, Int>()
    private val retries = ConcurrentHashMap<String, Job>()

    private val batcher = AttachmentLinkBatcher(applicationScope) { signIn, ids ->
        signIns.bound(signIn) {
            val answer = filesApi {
                filesSign(FilesSignRequest(ids.map(UUID::fromString)))
            }
            val freshUntil = clock.elapsedRealtime() + FILE_SIGN_URL_TTL_MS - LINK_EXPIRY_MARGIN_MS
            val decoded = answer.files.mapNotNull { file ->
                when (file) {
                    is FilesSign200ResponseFilesInner.FilesSign200ResponseFilesInnerOneOfValue -> file.value.let { signed ->
                        signed.id.toString() to LinkFetch.Signed(
                            SignedAttachmentLink(
                                url = signed.url.toString(),
                                thumbUrl = signed.thumbUrl?.toString(),
                                previewUrl = signed.previewUrl?.toString(),
                                freshUntilElapsedRealtimeMs = freshUntil,
                                signIn = signIn,
                            ),
                        )
                    }
                    is FilesSign200ResponseFilesInner.FilesSign200ResponseFilesInnerOneOf1Value ->
                        file.value.id.toString() to LinkFetch.Unavailable
                    is FilesSign200ResponseFilesInner.Unknown -> null
                }
            }.toMap()
            ids.associateWith { decoded[it] ?: LinkFetch.Unavailable }
        }
    }

    /** Starts signing unless a fresh link or an in-flight request already covers [fileId]. */
    fun request(fileId: String, force: Boolean = false) {
        val id = try {
            UUID.fromString(fileId).toString()
        } catch (_: IllegalArgumentException) {
            updateState(fileId, AttachmentLinkState.Unavailable)
            return
        }
        if (!force && fresh(states.value[id])) return
        val signIn = signIns.current ?: return
        val inflightKey = "$signIn:$id"
        synchronized(stateLock) {
            if (!inflight.add(inflightKey)) return
        }
        applicationScope.launch {
            if (!force && states.value[id] !is AttachmentLinkState.Signed) {
                signIns.boundOr(Unit, signIn) { write { updateState(id, AttachmentLinkState.Loading) } }
            }
            val result = try {
                when (val fetched = loadWithRetries(id, signIn)) {
                    is LinkFetch.Signed -> AttachmentLinkState.Signed(fetched.link)
                    LinkFetch.Unavailable -> AttachmentLinkState.Unavailable
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SignInChangedException) {
                null
            } catch (_: Exception) {
                AttachmentLinkState.Failed
            }
            if (result != null) {
                signIns.boundOr(Unit, signIn) {
                    write {
                        val current = states.value[id]
                        val rounds = synchronized(stateLock) { finishedRounds.merge(id, 1, Int::plus) ?: 1 }
                        val outcome =
                            if (result == AttachmentLinkState.Failed && current is AttachmentLinkState.Signed) {
                                // A refresh failure must not blank an image whose old bytes or link can still be shown;
                                // the round still counts, so the rows learn that the asked refresh is over.
                                current.copy(refreshFailed = true, refreshes = rounds)
                            } else if (result is AttachmentLinkState.Signed) {
                                result.copy(refreshes = rounds)
                            } else {
                                result
                            }
                        updateState(id, outcome)
                        when (outcome) {
                            is AttachmentLinkState.Signed -> {
                                retries.remove(id)?.cancel()
                                synchronized(stateLock) { unavailableAnswers.remove(id) }
                            }
                            AttachmentLinkState.Unavailable -> scheduleUnavailableRetry(id)
                            else -> Unit
                        }
                    }
                }
            }
            synchronized(stateLock) { inflight.remove(inflightKey) }
        }
    }

    /** Signs with two bounded retries; concurrent retries batch again through the same one-tick queue. */
    private suspend fun loadWithRetries(id: String, signIn: Int): LinkFetch {
        var failures = 0
        while (true) {
            try {
                return batcher.load(id, signIn)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (changed: SignInChangedException) {
                throw changed
            } catch (failure: Exception) {
                failures += 1
                // A server that asks for a long wait gets no automatic retry at all: the user sees
                // the failure and taps instead. Shorter answers still pace the automatic retries.
                if (failures >= MAX_SIGN_ATTEMPTS || (retryAfterMs(failure) ?: 0L) > MAX_RETRY_AFTER_MS) throw failure
                delay(retryDelayMs(failure, failures))
            }
        }
    }

    private fun retryDelayMs(failure: Exception, failures: Int): Long {
        val backoff = minOf(MAX_SIGN_BACKOFF_MS, SIGN_BACKOFF_MS * (1L shl (failures - 1)))
        return maxOf(backoff, retryAfterMs(failure) ?: 0L)
    }

    /** `Retry-After`, as seconds or an HTTP date. A date is necessarily wall-clock; seconds are the normal api answer. */
    private fun retryAfterMs(failure: Exception): Long? {
        val raw = (failure as? HttpException)?.response()?.headers()?.get("Retry-After")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        // More digits than a Long holds are still a wait, only an absurd one.
        if (raw.all { it in '0'..'9' } && raw.toLongOrNull() == null) return Long.MAX_VALUE
        raw.toLongOrNull()?.let { return (it.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L).coerceAtLeast(0L) }
        return try {
            (ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - clock.now()).coerceAtLeast(0L)
        } catch (_: Exception) {
            null
        }
    }

    /** Retries links whose bounded retries ended in failure; reconnects call this once, never on a timer. */
    fun retryFailed() {
        val failed = states.value.filterValues { state ->
            state == AttachmentLinkState.Failed || (state as? AttachmentLinkState.Signed)?.refreshFailed == true
        }.keys
        failed.forEach { request(it, force = true) }
    }

    private fun scheduleUnavailableRetry(id: String) {
        val answers = synchronized(stateLock) {
            val count = (unavailableAnswers[id] ?: 0) + 1
            unavailableAnswers[id] = count
            count
        }
        if (answers > UNAVAILABLE_RETRIES) return
        retries[id] = applicationScope.launch {
            delay(UNAVAILABLE_RETRY_MS)
            request(id, force = true)
        }
    }

    private fun fresh(state: AttachmentLinkState?): Boolean =
        (state as? AttachmentLinkState.Signed)?.link?.freshUntilElapsedRealtimeMs?.let { it - clock.elapsedRealtime() > 0L } == true

    private fun updateState(id: String, state: AttachmentLinkState) {
        statesFlow.update { it + (id to state) }
    }

    override suspend fun onSignOut() {
        synchronized(stateLock) {
            inflight.clear()
            unavailableAnswers.clear()
            finishedRounds.clear()
        }
        retries.values.forEach { it.cancel() }
        retries.clear()
        statesFlow.value = emptyMap()
    }

    companion object {
        /** Web: links are used no longer than their TTL minus two minutes. */
        private const val FILE_SIGN_URL_TTL_MS = 600_000L
        private const val LINK_EXPIRY_MARGIN_MS = 120_000L
        private const val MAX_SIGN_ATTEMPTS = 3
        private const val SIGN_BACKOFF_MS = 1_000L
        private const val MAX_SIGN_BACKOFF_MS = 10_000L
        private const val MAX_RETRY_AFTER_MS = 30_000L
        private const val UNAVAILABLE_RETRIES = 2
        private const val UNAVAILABLE_RETRY_MS = 5_000L
    }
}
