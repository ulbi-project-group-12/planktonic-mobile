package app.mobile.files

import app.mobile.api.apis.FilesApi
import app.mobile.api.models.FilesCreateUploadUrl201ResponseFile
import app.mobile.api.models.FilesCreateUploadUrlRequest
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ChannelAsk
import app.mobile.chats.CHANNEL_NOT_FOUND
import app.mobile.chats.ChannelAccess
import app.mobile.chats.isChannelRefusal
import app.mobile.chats.isUnclear
import app.mobile.chats.DepartedChats
import app.mobile.data.Clock
import app.mobile.data.local.MessageAttachment
import app.mobile.di.ApplicationScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

sealed interface UploadState {
    /** Copied from where it was picked, and converted when needed. */
    data object Preparing : UploadState

    /** [percent] stops short of 100: the server still checks the file once it is there. */
    data class Uploading(val percent: Int) : UploadState

    /** The server has it: it can go out with a message. */
    data class Ready(val attachment: MessageAttachment) : UploadState

    data class Failed(val failure: UploadFailure) : UploadState
}

/** One file attached in a channel's composer. */
data class UploadItem(
    val id: String,
    /** Empty until the picker's answer has been read. */
    val name: String,
    /** Null until it has been copied. */
    val size: Long?,
    val state: UploadState,
    /** The local copy of an image, for its preview. */
    val previewPath: String? = null,
    /** On its way into the send queue with a message: neither another message nor Remove takes it. */
    val sending: Boolean = false,
)

/**
 * The files attached in the composers (UL-615), by channel and in memory only: uploads go on while another
 * channel is open and through a rotation, and end with the sign-in, with the channel
 * ([removeChannels]) and with the process. Each goes the web's way (file-uploads.ts):
 * `upload-url`, the PUT to the storage, `complete`. When the storage has the bytes, a retry asks only
 * `complete` again, unless the server has no use for that file any more.
 */
@Singleton
class AttachmentUploads @Inject constructor(
    private val filesApi: SessionApi<FilesApi>,
    private val signIns: SignIns,
    private val files: UploadFiles,
    private val storage: UploadStorage,
    private val clock: Clock,
    @ApplicationScope private val scope: CoroutineScope,
    private val departed: DepartedChats = DepartedChats(),
    private val access: ChannelAccess = ChannelAccess(),
    private val closed: ClosedChannels = ClosedChannels(),
) : SignOutHook {
    private class Entry(val id: String, val channelId: String, val signIn: Int, val source: UploadSource, val folder: File) {
        /** Under [lock]. */
        var job: Job? = null

        // Only one job at a time works on an entry.
        @Volatile
        var prepared: PreparedUpload? = null

        /** The server's file whose bytes the storage took: only `complete` is left. */
        @Volatile
        var uploadedId: UUID? = null
    }

    /** Guards [entries] and every change of [itemsFlow]; nothing under it suspends. */
    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()
    private val itemsFlow = MutableStateFlow<Map<String, List<UploadItem>>>(emptyMap())

    /** So that the last of ten large files does not outlive its link while it waits for the network. */
    private val slots = Semaphore(PARALLEL_UPLOADS)

    /** By lowercase channel id, in the order picked. */
    val items: StateFlow<Map<String, List<UploadItem>>> = itemsFlow.asStateFlow()

    fun of(channelId: String): List<UploadItem> = itemsFlow.value[channelId.lowercase()].orEmpty()

    /**
     * Starts uploading [sources]; those past [MESSAGE_ATTACHMENTS_MAX] are left out, and it returns how many.
     * None in a chat that is closing since the user left it.
     */
    fun attach(channelId: String, sources: List<UploadSource>): Int {
        val signIn = signIns.current ?: return 0
        val key = channelId.lowercase()
        val added = synchronized(lock) {
            if (channelId in departed) {
                sources.filterIsInstance<UploadSource.Captured>().forEach(::discard)
                return 0
            }
            val free = (MESSAGE_ATTACHMENTS_MAX - of(key).size).coerceAtLeast(0)
            sources.take(free).map { source ->
                Entry(
                    id = UUID.randomUUID().toString(),
                    channelId = key,
                    signIn = signIn,
                    source = source,
                    folder = (source as? UploadSource.Captured)?.file?.parentFile ?: files.newFolder(),
                )
            }.onEach { entries[it.id] = it }.also { new ->
                change(key) { items -> items + new.map { UploadItem(it.id, name = "", size = null, UploadState.Preparing) } }
            }
        }
        added.forEach(::start)
        val left = sources.drop(added.size)
        left.filterIsInstance<UploadSource.Captured>().forEach(::discard)
        return left.size
    }

    /** Where the camera is to write a photo; [attachPhoto] follows, perhaps in another process. */
    fun newPhoto(): File? = files.newCapture()

    /** The photo at [path], from [newPhoto], unless the camera was closed without one. As [attach]. */
    fun attachPhoto(channelId: String, path: String, taken: Boolean): Int {
        val capture = files.capture(path) ?: return 0
        if (taken) return attach(channelId, listOf(capture))
        discard(capture)
        return 0
    }

    private fun discard(capture: UploadSource.Captured) {
        capture.file.parentFile?.let { folder -> scope.launch { files.delete(folder) } }
    }

    fun remove(channelId: String, id: String) {
        val entry = synchronized(lock) {
            if (of(channelId).none { it.id == id && !it.sending }) return
            forget(channelId) { it.id == id }
        }
        entry.forEach(::end)
    }

    /** Tries a failed file again, where that can help and the server's wait is over. */
    fun retry(channelId: String, id: String) {
        val entry = synchronized(lock) {
            val failed = of(channelId).firstOrNull { it.id == id }?.state as? UploadState.Failed ?: return
            if (!failed.failure.reason.retry || secondsUntil(failed.failure.retryAt, clock.elapsedRealtime()) > 0) return
            val entry = entries[id] ?: return
            update(entry) { it.copy(state = UploadState.Uploading(0)) }
            entry
        }
        start(entry)
    }

    /**
     * The files for a message, which no second tap can take as well; null while one of them is uploading
     * or has failed. [sent] or [giveBack] follows.
     */
    fun take(channelId: String): List<UploadItem>? = synchronized(lock) {
        val items = of(channelId)
        if (items.any { it.state !is UploadState.Ready || it.sending }) return null
        change(channelId.lowercase()) { all -> all.map { it.copy(sending = true) } }
        items
    }

    /** The message with [taken] is in the send queue, which needs only the server's ids. */
    fun sent(channelId: String, taken: List<UploadItem>) {
        val ids = taken.mapTo(mutableSetOf()) { it.id }
        synchronized(lock) { forget(channelId) { it.id in ids } }.forEach(::end)
    }

    /** The message with [taken] was not stored: its files are the composer's again. */
    fun giveBack(channelId: String, taken: List<UploadItem>) {
        val ids = taken.mapTo(mutableSetOf()) { it.id }
        synchronized(lock) { change(channelId.lowercase()) { all -> all.map { if (it.id in ids) it.copy(sending = false) else it } } }
    }

    /** `channel:removed`: nothing can be sent there any more. */
    fun removeChannels(ids: List<String>) {
        synchronized(lock) { ids.flatMap { id -> forget(id) { true } } }.forEach(::end)
    }

    /** The user is out of the channel: the files [ids] go, and one that was attached since stays. */
    fun removeAll(channelId: String, ids: Set<String>) {
        synchronized(lock) { forget(channelId) { it.id in ids } }.forEach(::end)
    }

    /** Closes the chat, and nothing is attached to it any more; false when it has a file. */
    fun closeIfEmpty(channelId: String): Boolean = synchronized(lock) {
        of(channelId).isEmpty().also { if (it) departed.add(channelId) }
    }

    /** Deletes what an ended process left. */
    suspend fun cleanUp() = files.deleteLeftovers { folder, takeAway ->
        // Together: a photo attached in between would lose its file.
        synchronized(lock) { if (entries.values.none { it.folder == folder }) takeAway() }
    }

    override suspend fun onSignOut() {
        val ended = synchronized(lock) {
            entries.values.toList().also {
                entries.clear()
                itemsFlow.value = emptyMap()
            }
        }
        ended.forEach { it.job?.cancel() }
        files.deleteAll()
    }

    private fun start(entry: Entry) {
        val job = scope.launch(start = CoroutineStart.LAZY) { run(entry) }
        val known = synchronized(lock) { isKnown(entry).also { if (it) entry.job = job } }
        if (known) job.start() else job.cancel()
    }

    private suspend fun run(entry: Entry) {
        try {
            signIns.bound(entry.signIn) {
                val state = try {
                    UploadState.Ready(upload(entry))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (changed: SignInChangedException) {
                    throw changed
                } catch (error: Exception) {
                    UploadState.Failed(uploadFailureOf(error, clock.elapsedRealtime()))
                }
                write { synchronized(lock) { update(entry) { it.copy(state = state) } } }
            }
        } catch (_: SignInChangedException) {
            // Picked in the moment of the change, after the sign-out hook: not the next user's.
            synchronized(lock) { forget(entry.channelId) { it.id == entry.id } }
        } finally {
            // Deleted already, but a copy that was being written then may have come after.
            if (!synchronized(lock) { isKnown(entry) }) withContext(NonCancellable) { files.delete(entry.folder) }
        }
    }

    private suspend fun SignedIn.upload(entry: Entry): MessageAttachment {
        val file = entry.prepared ?: files.prepare(entry.source, entry.folder) { name ->
            synchronized(lock) { update(entry) { it.copy(name = name) } }
        }.also { ready ->
            entry.prepared = ready
            val preview = ready.file.path.takeIf { ready.mime.startsWith("image/") }
            synchronized(lock) {
                update(entry) { it.copy(name = ready.name, size = ready.size, previewPath = preview, state = UploadState.Uploading(0)) }
            }
        }
        return slots.withPermit {
            entry.uploadedId?.let { id ->
                progress(entry, STORED_PERCENT)
                try {
                    return@withPermit complete(id)
                } catch (error: UploadApiException) {
                    if (!needsNewUpload(error)) throw error
                }
                entry.uploadedId = null
            }
            val id = store(entry, file)
            entry.uploadedId = id
            complete(id)
        }
    }

    /** The bytes into the storage; the id of the server's file. A link that ran out is replaced once. */
    private suspend fun SignedIn.store(entry: Entry, file: PreparedUpload): UUID {
        var renewed = false
        while (true) {
            // The system may empty the cache at any time; the server was told this size.
            if (file.file.length() != file.size) throw UploadRefusedException(UploadFailureReason.UNREADABLE)
            progress(entry, 0)
            val issued = askedFor(entry.channelId) {
                filesApi {
                    filesCreateUploadUrl(
                        FilesCreateUploadUrlRequest(
                            mime = file.mime,
                            name = file.name,
                            propertySize = file.size.toInt(),
                            channelId = UUID.fromString(entry.channelId),
                        ),
                    )
                }
            }
            // The route names no channel in its path, and only a member gets a link.
            access.note(entry.channelId)
            try {
                storage.put(issued.uploadUrl.toString(), issued.uploadHeaders.contentType, file.file) { sent ->
                    progress(entry, (sent * STORED_PERCENT / file.size).toInt())
                }
                return issued.file.id
            } catch (refused: StorageRefusedException) {
                if (refused.status != 403 || renewed) throw refused
                renewed = true
            }
        }
    }

    /** An image is still PENDING then, for its previews, and can be sent. */
    private suspend fun SignedIn.complete(id: UUID): MessageAttachment {
        var asks = 0
        while (true) {
            try {
                val file = asked { filesApi { filesComplete(id) } }
                if (file.status == "REJECTED") throw UploadApiException(409, "file.rejected", null)
                return file.toAttachment()
            } catch (error: UploadApiException) {
                // Another call holds the file: an earlier one of ours, whose answer was lost.
                asks += 1
                if (error.code != "file.completing" || asks > COMPLETING_PAUSES_MS.size) throw error
                delay(COMPLETING_PAUSES_MS[asks - 1])
            }
        }
    }

    private suspend fun <T> asked(request: suspend () -> T): T = try {
        request()
    } catch (error: HttpException) {
        throw UploadApiException.of(error)
    }

    /** The route names no channel in its path: a refusal is noted here. It may be about the right to upload: only "no such channel" closes it. */
    private suspend fun <T> SignedIn.askedFor(channelId: String, request: suspend () -> T): T = try {
        asked(request)
    } catch (error: UploadApiException) {
        if (error.isChannelRefusal) access.noteRefused(channelId)
        if (error.status == 404 && error.code == CHANNEL_NOT_FOUND) closed.refuse(channelId, ChannelAsk.Press, signIn)
        throw error
    }

    /** `complete` says that the file is gone, never arrived or was refused for good. */
    private fun needsNewUpload(error: UploadApiException): Boolean =
        error.status == 404 && !error.isUnclear || error.code == "file.not_uploaded" || error.code == "file.rejected"

    private fun progress(entry: Entry, percent: Int) {
        val state = UploadState.Uploading(percent)
        synchronized(lock) { update(entry) { if (it.state is UploadState.Uploading && it.state != state) it.copy(state = state) else it } }
    }

    /** Under [lock]. */
    private fun isKnown(entry: Entry): Boolean = entries[entry.id] === entry

    /** Under [lock]: nothing for a file that is not in the list any more. */
    private fun update(entry: Entry, next: (UploadItem) -> UploadItem) {
        if (isKnown(entry)) change(entry.channelId) { items -> items.map { if (it.id == entry.id) next(it) else it } }
    }

    /** Under [lock]. */
    private fun change(key: String, next: (List<UploadItem>) -> List<UploadItem>) {
        val items = next(of(key))
        itemsFlow.value = if (items.isEmpty()) itemsFlow.value - key else itemsFlow.value + (key to items)
    }

    /** Under [lock]: takes the files out of the list; [end] is left to do for each. */
    private fun forget(channelId: String, which: (UploadItem) -> Boolean): List<Entry> {
        val gone = of(channelId).filter(which)
        change(channelId.lowercase()) { it - gone.toSet() }
        return gone.mapNotNull { entries.remove(it.id) }
    }

    private fun end(entry: Entry) {
        entry.job?.cancel()
        scope.launch { files.delete(entry.folder) }
    }

    private fun FilesCreateUploadUrl201ResponseFile.toAttachment() =
        MessageAttachment(fileId = id.toString(), mime = mime, name = name, size = propertySize, status = status)

    private companion object {
        const val PARALLEL_UPLOADS = 3

        /** The bar's end while `complete` is out. */
        const val STORED_PERCENT = 95
        val COMPLETING_PAUSES_MS = listOf(1_000L, 2_000L, 4_000L)
    }
}
