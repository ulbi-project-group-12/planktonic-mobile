package app.mobile

import app.mobile.api.apis.FilesApi
import app.mobile.api.models.FileDownloadDisposition
import app.mobile.api.models.FilesCreateUploadUrlRequest
import app.mobile.api.models.FilesSign200Response
import app.mobile.api.models.FilesSign200ResponseFilesInner
import app.mobile.api.models.FilesSign200ResponseFilesInnerOneOf
import app.mobile.api.models.FilesSignRequest
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.data.Clock
import app.mobile.files.AttachmentLinkState
import app.mobile.files.FileLinkRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private class TestClock(var now: Long, var elapsed: Long) : Clock {
    override fun now(): Long = now
    override fun elapsedRealtime(): Long = elapsed
}

@OptIn(ExperimentalCoroutinesApi::class)
class FileLinkRepositoryTest {
    private val one = UUID.randomUUID()
    private val two = UUID.randomUUID()

    private fun repository(
        api: FakeFilesApi,
        clock: Clock,
        scope: kotlinx.coroutines.CoroutineScope,
        store: MemoryTokenStore = signedInStore(),
    ) = FileLinkRepository(
        filesApi = SessionApi(api),
        signIns = store.signIns,
        clock = clock,
        applicationScope = scope,
    )

    @Test
    fun idsAskedTogetherAreSignedInOneBatch() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now })
        val links = repository(api, clock, this)

        links.request(one.toString())
        links.request(two.toString())
        advanceUntilIdle()

        assertEquals(listOf(listOf(one, two)), api.signRequests)
        val state = links.states.value[one.toString()]
        assertTrue(state is AttachmentLinkState.Signed)
        assertEquals("https://objects.example/$one/thumb", (state as AttachmentLinkState.Signed).link.thumbUrl)
    }

    @Test
    fun aBatchNeverExceedsTheApiLimit() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now })
        val links = repository(api, clock, this)
        val ids = (1..101).map { UUID.randomUUID() }

        ids.forEach { links.request(it.toString()) }
        advanceUntilIdle()

        assertEquals(listOf(100, 1), api.signRequests.map { it.size })
    }

    @Test
    fun aStillFreshLinkIsNotSignedAgainAndAnExpiringOneIs() = runTest {
        val clock = TestClock(now = 1_000_000L, elapsed = 10_000L)
        val api = FakeFilesApi(now = { clock.now })
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()
        clock.elapsed += 1_000L
        links.request(one.toString())
        advanceUntilIdle()
        assertEquals(1, api.signRequests.size)

        clock.elapsed += 480_000L
        links.request(one.toString())
        advanceUntilIdle()

        assertEquals(2, api.signRequests.size)
    }

    @Test
    fun freshnessFollowsElapsedRealtimeNotTheWallClock() = runTest {
        val clock = TestClock(now = 1_000_000L, elapsed = 10_000L)
        val api = FakeFilesApi(now = { clock.now })
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()
        clock.now -= 365L * 24L * 60L * 60L * 1000L
        clock.elapsed += 481_000L
        links.request(one.toString())
        advanceUntilIdle()

        assertEquals(2, api.signRequests.size)
    }

    @Test
    fun aFailedSignRetriesAfterBackoffAndThenSucceeds() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now }, time = { testScheduler.currentTime }).apply { failures = 1 }
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()

        assertEquals(listOf(25L, 1_050L), api.signTimes)
        assertTrue(links.states.value[one.toString()] is AttachmentLinkState.Signed)
    }

    @Test
    fun signRetriesObserveRetryAfter() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now }, time = { testScheduler.currentTime }).apply {
            failures = 1
            failure = rateLimited(retryAfterSeconds = 2)
        }
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()

        assertEquals(listOf(25L, 2_050L), api.signTimes)
    }

    @Test
    fun aRetryAfterBeyondTheCapFailsAtOnce() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now }, time = { testScheduler.currentTime }).apply {
            failures = 1
            failure = rateLimited(retryAfterSeconds = 3_600)
        }
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()

        // An hour is no automatic retry: the user sees the failure and can tap instead.
        assertEquals(1, api.signRequests.size)
        assertEquals(AttachmentLinkState.Failed, links.states.value[one.toString()])
    }

    @Test
    fun anOverflowingRetryAfterFailsAtOnce() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now }, time = { testScheduler.currentTime }).apply {
            failures = 1
            failure = rateLimited(retryAfterSeconds = 9_999_999_999_999)
        }
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()

        assertEquals(1, api.signRequests.size)
        assertEquals(AttachmentLinkState.Failed, links.states.value[one.toString()])
    }

    @Test
    fun signingRetriesAreBoundedAndEndInFailed() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now }).apply { failForever = true }
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()

        assertEquals(3, api.signRequests.size)
        assertEquals(AttachmentLinkState.Failed, links.states.value[one.toString()])
    }

    @Test
    fun aFailedRefreshKeepsTheOldSignedLink() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now })
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()
        val old = (links.states.value[one.toString()] as AttachmentLinkState.Signed).link
        api.failForever = true
        links.request(one.toString(), force = true)
        advanceUntilIdle()

        val state = links.states.value[one.toString()]
        assertTrue(state is AttachmentLinkState.Signed)
        assertEquals(old.url, (state as AttachmentLinkState.Signed).link.url)
    }

    @Test
    fun failedLinksRetryWhenReconnectAsks() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now }).apply { failForever = true }
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()
        assertEquals(AttachmentLinkState.Failed, links.states.value[one.toString()])
        assertEquals(3, api.signRequests.size)

        api.failForever = false
        links.retryFailed()
        advanceUntilIdle()

        assertEquals(4, api.signRequests.size)
        assertTrue(links.states.value[one.toString()] is AttachmentLinkState.Signed)
    }

    @Test
    fun anUnavailableAnswerRetriesTwiceThenStops() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now }).apply { signAnswer = { emptyList() } }
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()

        assertEquals(3, api.signRequests.size)
        assertEquals(AttachmentLinkState.Unavailable, links.states.value[one.toString()])
    }

    @Test
    fun signOutClearsEveryLinkStateAndStopsTheRetries() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now })
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()
        assertTrue(links.states.value[one.toString()] is AttachmentLinkState.Signed)

        // An unavailable answer has a retry scheduled; it must not fire after the account ends.
        api.signAnswer = { emptyList() }
        links.request(two.toString())
        advanceUntilIdle()
        assertEquals(AttachmentLinkState.Unavailable, links.states.value[two.toString()])
        val requestsSoFar = api.signRequests.size

        links.onSignOut()
        assertTrue(links.states.value.isEmpty())
        advanceUntilIdle()

        assertEquals(requestsSoFar, api.signRequests.size)
    }

    @Test
    fun aQueuedSignDoesNotGoOutUnderANewAccount() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now })
        val store = signedInStore()
        val links = repository(api, clock, this, store)

        links.request(one.toString())
        store.save(Tokens("next-access", "next-refresh"))
        advanceUntilIdle()

        assertTrue(api.signRequests.isEmpty())
    }

    @Test
    fun anIdMissingFromTheAnswerResolvesUnavailable() = runTest {
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now }).apply {
            signAnswer = { ids -> ids.filter { it == one }.map { signed(it) } }
        }
        val links = repository(api, clock, this)

        links.request(one.toString())
        links.request(two.toString())
        advanceUntilIdle()

        assertEquals(AttachmentLinkState.Unavailable, links.states.value[two.toString()])
    }

    private fun rateLimited(retryAfterSeconds: Number): retrofit2.HttpException {
        val request = okhttp3.Request.Builder().url("https://api.example/api/files/sign").build()
        val raw = okhttp3.Response.Builder()
            .request(request)
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(429)
            .message("rate limited")
            .header("Retry-After", retryAfterSeconds.toString())
            .build()
        val body = "{}".toResponseBody("application/json".toMediaType())
        return retrofit2.HttpException(retrofit2.Response.error<Any>(body, raw))
    }

    private class FakeFilesApi(
        private val now: () -> Long,
        private val time: () -> Long = { 0L },
    ) : FilesApi {
        val signRequests = mutableListOf<List<UUID>>()
        val signTimes = mutableListOf<Long>()
        var signAnswer: suspend (List<UUID>) -> List<FilesSign200ResponseFilesInner> = { ids -> ids.map { signed(it) } }
        var failures = 0
        var failForever = false
        var failure: Exception = IOException("offline")

        fun signed(id: UUID) = FilesSign200ResponseFilesInner.FilesSign200ResponseFilesInnerOneOfValue(
            FilesSign200ResponseFilesInnerOneOf(
                id = id,
                previewUrl = URI("https://objects.example/$id/preview"),
                status = FilesSign200ResponseFilesInnerOneOf.Status.SIGNED,
                thumbUrl = URI("https://objects.example/$id/thumb"),
                url = URI("https://objects.example/$id/original"),
            ),
        )

        override suspend fun filesSign(filesSignRequest: FilesSignRequest): FilesSign200Response {
            signRequests += filesSignRequest.ids
            signTimes += time()
            if (failForever || failures > 0) {
                if (failures > 0) failures -= 1
                throw failure
            }
            return FilesSign200Response(
                expiresAt = OffsetDateTime.ofInstant(Instant.ofEpochMilli(now() + 600_000L), ZoneOffset.UTC),
                files = signAnswer(filesSignRequest.ids),
            )
        }

        override suspend fun filesComplete(fileId: UUID) = unused()

        override suspend fun filesCreateUploadUrl(filesCreateUploadUrlRequest: FilesCreateUploadUrlRequest) = unused()

        override suspend fun filesDownload(fileId: UUID, `as`: FileDownloadDisposition?) = unused()
    }
}
