package app.mobile

import app.mobile.api.models.FilesCreateUploadUrlRequest
import app.mobile.di.apiJson
import app.mobile.files.UploadApiException
import app.mobile.files.UploadFailureReason
import app.mobile.files.UploadRules
import app.mobile.files.sampleSizeOf
import app.mobile.files.secondsUntil
import app.mobile.files.uploadFailureOf
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/** The local rules of an upload, and what each refusal means (UL-615). */
class UploadRulesTest {
    @Test
    fun theTypeIsTheReportedOneUnderItsUsualName() {
        assertEquals("image/jpeg", UploadRules.typeOf("image/jpg", "a.jpg"))
        assertEquals("audio/mpeg", UploadRules.typeOf("audio/mp3", "a.mp3"))
        assertEquals("application/zip", UploadRules.typeOf("application/x-zip-compressed", "a.zip"))
        assertEquals("text/csv", UploadRules.typeOf("text/comma-separated-values", "a.csv"))
        assertEquals("text/plain", UploadRules.typeOf("Text/Plain; charset=utf-8", "a.txt"))
    }

    @Test
    fun theNameDecidesWhenTheReportedTypeSaysNothing() {
        assertEquals("text/markdown", UploadRules.typeOf(null, "README.MD"))
        assertEquals("application/pdf", UploadRules.typeOf("application/octet-stream", "a.pdf"))
        assertEquals("text/csv", UploadRules.typeOf("application/vnd.ms-excel", "a.csv"))
        assertEquals("image/heic", UploadRules.typeOf("", "a.heic"))
        assertFalse(UploadRules.isAllowed(UploadRules.typeOf(null, "a.exe")))
        assertFalse(UploadRules.isAllowed(UploadRules.typeOf(null, "noextension")))
    }

    @Test
    fun whatTheServerRefusesIsRefusedHere() {
        for (type in listOf("video/3gpp", "video/webm", "video/x-matroska", "video/quicktime", "audio/mp4", "image/svg+xml", "image/heic")) {
            assertFalse(type, UploadRules.isAllowed(type))
        }
        for (type in listOf("video/mp4", "image/webp", "text/plain", "audio/mpeg")) assertTrue(type, UploadRules.isAllowed(type))
        assertTrue(UploadRules.isHeif("image/heif"))
        assertFalse(UploadRules.isHeif("image/jpeg"))
    }

    @Test
    fun aNameIsOneTheServerTakes() {
        assertEquals("a_b_c.txt", UploadRules.uploadName(" a/b\\c.txt "))
        assertEquals("a_b.txt", UploadRules.uploadName("a\u0000b.txt"))
        assertEquals("file", UploadRules.uploadName("  "))
        assertEquals("file", UploadRules.uploadName(null))
        val long = UploadRules.uploadName("x".repeat(300) + ".pdf")
        assertEquals(255, long.length)
        assertTrue(long.endsWith("x.pdf"))
        // Never half of a character.
        val emoji = UploadRules.uploadName("x".repeat(250) + "\uD83D\uDE00" + "x".repeat(20) + ".pdf")
        assertEquals("x".repeat(250) + ".pdf", emoji)
    }

    @Test
    fun aConvertedPhotoIsNamedAsAJpeg() {
        assertEquals("IMG_1.jpg", UploadRules.jpegName("IMG_1.HEIC"))
        assertEquals("photo.jpg", UploadRules.jpegName("photo"))
    }

    @Test
    fun theUploadRequestNamesTheChannelOnly() {
        val json = apiJson.encodeToString(
            FilesCreateUploadUrlRequest.serializer(),
            FilesCreateUploadUrlRequest(mime = "text/plain", name = "a.txt", propertySize = 1, channelId = CHANNEL),
        )
        assertEquals(setOf("mime", "name", "size", "channelId"), apiJson.parseToJsonElement(json).jsonObject.keys)
    }

    private fun reason(status: Int, code: String? = null) = uploadFailureOf(UploadApiException(status, code, null), 0).reason

    @Test
    fun onlyWhatARetryCanFixOffersOne() {
        assertEquals(UploadFailureReason.TOO_LARGE, reason(413))
        assertEquals(UploadFailureReason.TYPE, reason(415))
        assertEquals(UploadFailureReason.FORBIDDEN, reason(403, "access.forbidden"))
        assertEquals("of a proxy", UploadFailureReason.FAILED, reason(403))
        assertEquals(UploadFailureReason.FORBIDDEN, reason(404, "channel.not_found"))
        assertEquals(UploadFailureReason.FAILED, reason(404, "file.not_found"))
        assertEquals(UploadFailureReason.FAILED, reason(500))
        assertEquals("unknown code", UploadFailureReason.FAILED, reason(418, "file.something_new"))
        assertEquals(UploadFailureReason.NETWORK, uploadFailureOf(IOException(), 0).reason)
        assertEquals(
            setOf("NO_SPACE", "FORBIDDEN", "RATE_LIMITED", "EXPIRED", "NETWORK", "FAILED"),
            UploadFailureReason.entries.filter { it.retry }.map { it.name }.toSet(),
        )
    }

    private fun limited(body: String, header: String? = null): Long? {
        val raw = okhttp3.Response.Builder().code(429).message("").protocol(okhttp3.Protocol.HTTP_1_1)
            .request(okhttp3.Request.Builder().url("http://localhost/").build())
            .apply { if (header != null) header("Retry-After", header) }.build()
        val error = HttpException(Response.error<Any>(body.toResponseBody("application/json".toMediaType()), raw))
        return uploadFailureOf(UploadApiException.of(error), 1_000).retryAt
    }

    @Test
    fun aRateLimitWaitsAsLongAsTheServerSays() {
        assertEquals(1_000L + 90_000, limited("""{"code":"request.rate_limited","retryAfterMs":90000}"""))
        assertEquals(1_000L + 5_000, limited("""{"retryAfterSeconds":5}"""))
        assertEquals(1_000L + 7_000, limited("{}", header = "7"))
        assertEquals(1_000L + 1_000, limited("not json"))
        assertEquals("a day at most", 1_000L + 86_400_000, limited("""{"retryAfterMs":1e300}"""))
    }

    @Test
    fun aVeryLargePhotoIsDecodedSmaller() {
        assertEquals(1, sampleSizeOf(4_000, 3_000))
        assertEquals(1, sampleSizeOf(10_000, 5_000))
        assertEquals("100 MP", 2, sampleSizeOf(12_000, 9_000))
        assertEquals("no overflow", 7, sampleSizeOf(50_000, 45_000))
    }

    @Test
    fun secondsAreRoundedUp() {
        assertEquals(0, secondsUntil(null, 5))
        assertEquals(0, secondsUntil(5, 5))
        assertEquals(1, secondsUntil(6, 5))
        assertEquals(2, secondsUntil(1_006, 5))
    }
}
