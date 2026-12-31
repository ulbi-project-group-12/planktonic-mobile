package app.mobile.files

import app.mobile.auth.GitHubSignIn
import app.mobile.tasks.isBareRefusal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import retrofit2.HttpException
import java.io.IOException

/** `FILE_MAX_SIZE_BYTES` in packages/contracts/src/file.ts: 25 MiB. */
const val FILE_MAX_SIZE_BYTES = 25L * 1024 * 1024

/** `MESSAGE_ATTACHMENTS_MAX` in packages/contracts/src/message.ts. */
const val MESSAGE_ATTACHMENTS_MAX = 10

/** What a picked file must be before anything is asked of the server, which stays the judge. */
object UploadRules {
    /** `ALLOWED_FILE_TYPES` in packages/contracts/src/file.ts, with the extension each one usually has. */
    private val TYPE_BY_EXTENSION = mapOf(
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "pdf" to "application/pdf",
        "zip" to "application/zip",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "mp4" to "video/mp4",
        "mp3" to "audio/mpeg",
        "txt" to "text/plain",
        "md" to "text/markdown",
        "markdown" to "text/markdown",
        "csv" to "text/csv",
    )
    private val ALLOWED = TYPE_BY_EXTENSION.values.toSet()

    /** Other names Android and its apps have for the types above. */
    private val ALIASES = mapOf(
        "image/jpg" to "image/jpeg",
        "audio/mp3" to "audio/mpeg",
        "application/x-zip-compressed" to "application/zip",
        "application/x-zip" to "application/zip",
        "text/x-markdown" to "text/markdown",
        "text/comma-separated-values" to "text/csv",
    )

    /** Say nothing about the content, so the name decides. */
    private val VAGUE = setOf("", "*/*", "application/octet-stream")
    private val HEIF = setOf("image/heic", "image/heif", "image/heic-sequence", "image/heif-sequence")
    private val HEIF_EXTENSIONS = mapOf("heic" to "image/heic", "heif" to "image/heif")

    private const val UNKNOWN_TYPE = "application/octet-stream"
    private const val NAME_MAX_LENGTH = 255
    private val REFUSED_NAME_CHARS = Regex("[/\\\\\\u0000-\\u001f\\u007f]")

    /** The type to declare: the [reported] one under its usual name, or else what the [name] says. */
    fun typeOf(reported: String?, name: String): String {
        val type = reported.orEmpty().substringBefore(';').trim().lowercase()
        val extension = extensionOf(name).lowercase()
        // Spreadsheet apps claim .csv for themselves.
        if (type in VAGUE || (extension == "csv" && type == "application/vnd.ms-excel")) {
            return TYPE_BY_EXTENSION[extension] ?: HEIF_EXTENSIONS[extension] ?: UNKNOWN_TYPE
        }
        return ALIASES[type] ?: type
    }

    fun isAllowed(type: String): Boolean = type in ALLOWED

    /** Photos the server does not take as they are; they go out as JPEG. */
    fun isHeif(type: String): Boolean = type in HEIF

    /** A name the server takes (`FileName` in file.ts), cut before its extension when it is too long. */
    fun uploadName(name: String?, fallback: String = "file"): String {
        val clean = name.orEmpty().replace(REFUSED_NAME_CHARS, "_").trim { it.isWhitespace() || it == '\uFEFF' }
        if (clean.isEmpty()) return fallback
        if (clean.length <= NAME_MAX_LENGTH) return clean
        val extension = extensionOf(clean).let { if (it.length in 1..10) ".$it" else "" }
        val stem = clean.take(NAME_MAX_LENGTH - extension.length)
        return (if (stem.last().isHighSurrogate()) stem.dropLast(1) else stem) + extension
    }

    /** [name] once the photo is a JPEG. */
    fun jpegName(name: String): String {
        val extension = extensionOf(name)
        val stem = if (extension.lowercase() in HEIF_EXTENSIONS) name.dropLast(extension.length + 1) else name
        return uploadName("$stem.jpg")
    }

    private fun extensionOf(name: String): String = name.substringAfterLast('.', "")
}

/**
 * Why a file was not uploaded; [retry] is whether trying again can help (the web's `UPLOAD_FAILURES` in
 * upload-errors.ts). [EMPTY], [UNREADABLE] and [NO_SPACE] are this app's own: nothing was sent then.
 */
enum class UploadFailureReason(val retry: Boolean) {
    TOO_LARGE(false),
    TYPE(false),
    EMPTY(false),
    UNREADABLE(false),

    /** The copy could not be written: the device is full. */
    NO_SPACE(true),

    /**
     * The channel does not take files from this user (403, 404). A retry, unlike on the web: an archived
     * channel says so too (UL-834), and the file, maybe a photo's only copy, is wanted after the restore.
     */
    FORBIDDEN(true),
    RATE_LIMITED(true),

    /** The storage refused the link, a fresh one too. */
    EXPIRED(true),
    NETWORK(true),
    FAILED(true),
}

/** [retryAt] is when a retry may start, on [app.mobile.data.Clock.elapsedRealtime]; [code] is the api's own. */
data class UploadFailure(val reason: UploadFailureReason, val code: String? = null, val retryAt: Long? = null)

/** The file was refused on the device: no request was made for it. */
class UploadRefusedException(val failure: UploadFailure) : IOException("The file was refused") {
    constructor(reason: UploadFailureReason) : this(UploadFailure(reason))
}

/** The storage answered the PUT with [status]. Its body is XML and is never read. */
class StorageRefusedException(val status: Int) : IOException("The storage answered $status")

/** The api's answer to one of the two upload requests. Its body can be read only once, so it is kept here. */
class UploadApiException(val status: Int, val code: String?, val retryAfterMs: Long?) : IOException("The api answered $status") {
    companion object {
        /** `retryAfterMs` or `retryAfterSeconds` of the body, else the `Retry-After` header. */
        fun of(error: HttpException, longestWaitMs: Double = LONGEST_WAIT_MS): UploadApiException {
            val body = try {
                error.response()?.errorBody()?.string()
            } catch (_: IOException) {
                null
            }
            val header = error.response()?.headers()?.get("Retry-After")?.trim()?.toDoubleOrNull()?.times(1_000)
            val wait = body?.let(::waitOf) ?: header?.takeIf { it > 0 }
            return UploadApiException(error.code(), GitHubSignIn.errorCode(body), wait?.coerceAtMost(longestWaitMs)?.toLong())
        }

        private fun waitOf(body: String): Double? {
            val json = try {
                Json.parseToJsonElement(body) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            }
            fun number(key: String) = (json?.get(key) as? JsonPrimitive)?.doubleOrNull?.takeIf { it > 0 }
            return number("retryAfterMs") ?: number("retryAfterSeconds")?.times(1_000)
        }

        /** The longest window of the api's limits; a longer wait is a mistake. */
        private const val LONGEST_WAIT_MS = 24 * 60 * 60 * 1_000.0
    }
}

/** What to tell about [error], at [now] on the monotonic clock. */
fun uploadFailureOf(error: Exception, now: Long): UploadFailure = when (error) {
    is UploadRefusedException -> error.failure
    is StorageRefusedException -> UploadFailure(if (error.status == 403) UploadFailureReason.EXPIRED else UploadFailureReason.FAILED)
    is UploadApiException -> when {
        error.status == 429 -> UploadFailure(UploadFailureReason.RATE_LIMITED, error.code, now + (error.retryAfterMs ?: DEFAULT_WAIT_MS))
        // The file, not the channel: a new upload helps.
        error.code == "file.not_found" -> UploadFailure(UploadFailureReason.FAILED, error.code)
        (error.status == 403 || error.status == 404) && !isBareRefusal(error.status, error.code) -> UploadFailure(UploadFailureReason.FORBIDDEN, error.code)
        error.status == 413 -> UploadFailure(UploadFailureReason.TOO_LARGE, error.code)
        error.status == 415 -> UploadFailure(UploadFailureReason.TYPE, error.code)
        else -> UploadFailure(UploadFailureReason.FAILED, error.code)
    }
    is IOException -> UploadFailure(UploadFailureReason.NETWORK)
    else -> UploadFailure(UploadFailureReason.FAILED)
}

private const val DEFAULT_WAIT_MS = 1_000L

/** Whole seconds from [now] until [at]; 0 when that is past or there is no wait. */
fun secondsUntil(at: Long?, now: Long): Int = if (at == null || at <= now) 0 else ((at - now + 999) / 1_000).toInt()
