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
import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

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
        var now = 1_000_000L
        val clock = Clock { now }
        val api = FakeFilesApi(now = { now })
        val links = repository(api, clock, this)

        links.request(one.toString())
        advanceUntilIdle()
        now += 1_000L
        links.request(one.toString())
        advanceUntilIdle()
        assertEquals(1, api.signRequests.size)

        now += 500_000L
        links.request(one.toString())
        advanceUntilIdle()

        assertEquals(2, api.signRequests.size)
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

    private class FakeFilesApi(private val now: () -> Long) : FilesApi {
        val signRequests = mutableListOf<List<UUID>>()
        var signAnswer: suspend (List<UUID>) -> List<FilesSign200ResponseFilesInner> = { ids -> ids.map { signed(it) } }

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
