package app.mobile.files

import android.content.Context
import app.mobile.api.apis.FilesApi
import app.mobile.api.models.FileDownloadDisposition
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.di.ApplicationScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Where a file download stands for its card. [Ready] holds only the local path, never the signed URL. */
sealed interface AttachmentDownloadState {
    data object Idle : AttachmentDownloadState

    data object Loading : AttachmentDownloadState

    /** Each answer is its own, also for the same file: who asked again must not take the last one for it. */
    class Ready(val filePath: String, val fileName: String, val mime: String) : AttachmentDownloadState

    /** As with [Ready]. */
    class Failed : AttachmentDownloadState
}

/**
 * Downloads through `GET /files/:fileId/download`, then fetches the short-lived storage URL with a
 * bare OkHttp client: the session interceptor is not part of it and no authorization header can leak
 * to the storage host. Files live in the app's cache under a sanitised name, in a folder per sign-in, so
 * a late job of an ended one never touches the next one's; they are deleted when the session ends, and
 * old ones before that ([cleanUp]).
 */
@Singleton
class AttachmentDownloader @Inject constructor(
    private val filesApi: SessionApi<FilesApi>,
    private val signIns: SignIns,
    @ApplicationContext context: Context,
    @ApplicationScope private val applicationScope: CoroutineScope,
) : SignOutHook {
    private val directory = File(context.cacheDir, "attachments")
    private val storageClient = OkHttpClient()
    private val statesFlow = MutableStateFlow<Map<String, AttachmentDownloadState>>(emptyMap())
    private val activeLock = Any()

    /** The job at work on each file, by `<sign-in>:<id>`: it ends only its own entry. */
    private val activeJobs = mutableMapOf<String, Any>()
    private val activeCalls = mutableMapOf<String, Call>()

    val states: StateFlow<Map<String, AttachmentDownloadState>> = statesFlow.asStateFlow()

    /** Every ask that is not already under way ends in a new [AttachmentDownloadState.Ready] or Failed. */
    fun download(fileId: String, fileName: String, mime: String) {
        val id = try {
            UUID.fromString(fileId).toString()
        } catch (_: IllegalArgumentException) {
            updateState(fileId, AttachmentDownloadState.Failed())
            return
        }
        val signIn = signIns.current ?: return
        val jobKey = "$signIn:$id"
        val job = Any()
        if (synchronized(activeLock) { activeJobs.putIfAbsent(jobKey, job) } != null) return
        val folder = File(directory, signIn.toString())
        // Beside the file folders, whose names are bare ids: no attachment can have this path.
        val temporary = File(folder, "$id.download")
        applicationScope.launch {
            try {
                val known = states.value[id] as? AttachmentDownloadState.Ready
                if (known != null && markUsed(File(known.filePath))) {
                    finish(signIn, id) { AttachmentDownloadState.Ready(known.filePath, known.fileName, known.mime) }
                    return@launch
                }
                if (!writeStateIfCurrent(signIn, id, AttachmentDownloadState.Loading)) return@launch
                try {
                    val signed = signIns.bound(signIn) {
                        filesApi { filesDownload(UUID.fromString(id), FileDownloadDisposition.ATTACHMENT) }
                    }
                    val target = File(File(folder, id), sanitiseFileName(fileName))
                    val call = storageClient.newCall(Request.Builder().url(signed.url.toString()).get().build())
                    synchronized(activeLock) { activeCalls[jobKey] = call }
                    try {
                        withContext(Dispatchers.IO) {
                            call.execute().use { response ->
                                if (!response.isSuccessful) throw IOException("storage answered ${response.code}")
                                val body = response.body
                                folder.mkdirs()
                                temporary.outputStream().use { output -> body.byteStream().copyTo(output) }
                            }
                        }
                    } finally {
                        synchronized(activeLock) { activeCalls.remove(jobKey) }
                    }
                    val stored = withContext(Dispatchers.IO) {
                        // In turn with an account change: no whole file appears once its session has ended.
                        finish(signIn, id) {
                            target.parentFile?.mkdirs()
                            if (target.exists() && !target.delete()) throw IOException("download target is busy")
                            if (!temporary.renameTo(target)) throw IOException("download could not be stored")
                            AttachmentDownloadState.Ready(target.absolutePath, target.name, mime)
                        }
                    }
                    if (!stored) temporary.delete()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    temporary.delete()
                    finish(signIn, id) { AttachmentDownloadState.Failed() }
                }
            } finally {
                synchronized(activeLock) { activeJobs.remove(jobKey, job) }
            }
            cleanUp()
        }
    }

    /** Keeps the file from [cleanUp] while it is open somewhere; false when it is gone. */
    private suspend fun markUsed(file: File): Boolean =
        withContext(Dispatchers.IO) { file.setLastModified(System.currentTimeMillis()) }

    /**
     * Deletes old downloads, see [downloadsToDelete]. Runs when the app starts and after each download.
     * What cannot be read or deleted now is left for the next time.
     */
    suspend fun cleanUp() {
        val signIn = signIns.current?.toString() ?: return
        withContext(Dispatchers.IO) {
            val stored = directory.walkTopDown().filter { it.isFile }.map { file ->
                // Stored while the phone's clock was ahead: its age counts from now, or it would stay until then.
                val now = System.currentTimeMillis()
                if (file.lastModified() > now) file.setLastModified(now)
                // A session restored at launch is 0 whatever its number was before: all that is stored is its
                // own, since a sign-out and a sign-in delete everything.
                val own = signIn == "0" || file.signInFolder() == signIn
                val whole = file.parentFile?.parentFile?.parentFile == directory
                StoredDownload(file, file.length(), file.lastModified(), current = own && whole)
            }.toList()
            downloadsToDelete(stored, System.currentTimeMillis()).forEach(::deleteUnlessUsed)
            // Deleting a folder that is not empty does nothing.
            directory.walkBottomUp().filter { it.isDirectory && it != directory && it.name != signIn }
                .forEach { folder -> unlessActive(folder) { folder.delete() } }
        }
    }

    /** Asked for since it was listed, a file stays: the job marks it as used, or writes it anew. */
    internal fun deleteUnlessUsed(old: StoredDownload) =
        unlessActive(old.file) { if (old.file.lastModified() == old.usedAt) old.file.delete() }

    private fun File.signInFolder(): String = relativeTo(directory).invariantSeparatorsPath.substringBefore('/')

    /** Runs [action] unless a job works on [path], which is `<sign-in>/<id>.download` or in `<sign-in>/<id>/`. */
    private fun unlessActive(path: File, action: () -> Unit) {
        val id = path.relativeTo(directory).invariantSeparatorsPath.split('/').getOrNull(1)?.removeSuffix(".download")
        synchronized(activeLock) { if ("${path.signInFolder()}:$id" !in activeJobs) action() }
    }

    private fun updateState(id: String, state: AttachmentDownloadState) {
        statesFlow.update { it + (id to state) }
    }

    /** A local state write ordered with account cleanup: either the hook clears it, or it never lands. */
    private suspend fun writeStateIfCurrent(signIn: Int, id: String, state: AttachmentDownloadState): Boolean =
        signIns.boundOr(false, signIn) {
            write { updateState(id, state) }
            true
        }

    /**
     * The job's answer, unless the sign-in is over. The file is free again before anybody sees it, so an
     * ask that follows at once is a new one; a file just stored or used is safe from [cleanUp] by its time.
     */
    private suspend fun finish(signIn: Int, id: String, answer: () -> AttachmentDownloadState): Boolean =
        signIns.boundOr(false, signIn) {
            write {
                val state = answer()
                synchronized(activeLock) { activeJobs.remove("$signIn:$id") }
                updateState(id, state)
            }
            true
        }

    override suspend fun onSignOut() {
        synchronized(activeLock) { activeCalls.values.toList() }.forEach { it.cancel() }
        synchronized(activeLock) { activeCalls.clear() }
        statesFlow.value = emptyMap()
        withContext(Dispatchers.IO) { directory.deleteRecursively() }
    }

    companion object {
        private val UNSAFE_NAME_CHARS = Regex("[\\p{Cntrl}\\p{Cf}\\\\/]")
        private val EXTENSION = Regex("\\.\\w{1,10}$")
        private const val MAX_NAME_LENGTH = 80

        /**
         * A display name, never a path: separators, controls, bidi and other format characters,
         * leading dots and excess length go. A real extension survives the cut, so a long-named
         * image still opens as one.
         */
        fun sanitiseFileName(name: String): String {
            var clean = name.replace(UNSAFE_NAME_CHARS, "_").trim().trimStart('.').trim()
            if (clean.isEmpty()) return "attachment"
            if (clean.length <= MAX_NAME_LENGTH) return clean
            val extension = EXTENSION.find(clean)?.value.orEmpty()
            clean = clean.take(MAX_NAME_LENGTH - extension.length).trimEnd('.', ' ') + extension
            return clean.ifEmpty { "attachment" }
        }
    }
}
