package app.mobile.data.local

import app.mobile.api.models.MessagesList200ResponseMessagesInnerAttachmentsInner
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** An attachment as the messages API describes it; signed links are never stored in it. */
@Serializable
data class MessageAttachment(
    val fileId: String,
    val mime: String,
    val name: String,
    val size: Int,
    val status: String,
    val width: Int? = null,
    val height: Int? = null,
) {
    /** Raster images are previewed inline; SVG deliberately stays a file card, as on the web. */
    val isImagePreview: Boolean
        get() = mime in INLINE_IMAGE_MIMES

    companion object {
        private val INLINE_IMAGE_MIMES = setOf("image/png", "image/jpeg", "image/gif", "image/webp")
    }
}

fun MessagesList200ResponseMessagesInnerAttachmentsInner.toLocal() = MessageAttachment(
    fileId = fileId.toString(),
    mime = mime,
    name = name,
    size = propertySize,
    status = status,
    width = width,
    height = height,
)

private val attachmentListSerializer = ListSerializer(MessageAttachment.serializer())
private val attachmentsJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

fun encodeAttachments(attachments: List<MessageAttachment>): String? =
    attachments.takeIf { it.isNotEmpty() }?.let { attachmentsJson.encodeToString(attachmentListSerializer, it) }

fun decodeAttachments(encoded: String?): List<MessageAttachment> {
    if (encoded.isNullOrBlank()) return emptyList()
    return try {
        attachmentsJson.decodeFromString(attachmentListSerializer, encoded)
    } catch (_: SerializationException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }
}

/** Attachments serialized on the row; an absent or older malformed value is simply none. */
fun MessageEntity.attachments(): List<MessageAttachment> = decodeAttachments(attachmentsJson)
