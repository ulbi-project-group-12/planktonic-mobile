package app.mobile.ui.feed

import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.mobile.R
import app.mobile.files.AttachmentDownloader
import app.mobile.files.MESSAGE_ATTACHMENTS_MAX
import app.mobile.files.UploadFailure
import app.mobile.files.UploadFailureReason
import app.mobile.files.UploadItem
import app.mobile.files.UploadState
import app.mobile.files.secondsUntil
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private const val REMOVE_PAUSE_MS = 400L

/** What the composer asks for its files (UL-615). */
data class UploadActions(
    /** The camera or a picker is about to open: the user is about to attach something. */
    val opening: () -> Unit = {},
    val attach: (List<Uri>) -> Unit = {},
    /** Where the camera is to write a photo; null when there is no place for it. */
    val newPhoto: () -> File? = { null },
    /** The camera is done with that file. */
    val attachPhoto: (path: String, taken: Boolean) -> Unit = { _, _ -> },
    /** "Attach" was pressed while the message holds all it can. */
    val full: () -> Unit = {},
    val retry: (String) -> Unit = {},
    val remove: (String) -> Unit = {},
)

/** The attach button and its menu: the system's photo picker, the camera, the system's file picker. */
@Composable
internal fun AttachButton(attached: Int, actions: UploadActions, enabled: Boolean = true) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Int?>(null) }
    // Saved: the system may stop the app while the camera is open, and the photo comes to the next process.
    var photoPath by rememberSaveable { mutableStateOf<String?>(null) }
    val free = MESSAGE_ATTACHMENTS_MAX - attached
    val pickOne = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { actions.attach(listOfNotNull(it)) }
    val several = remember { ActivityResultContracts.PickMultipleVisualMedia(MESSAGE_ATTACHMENTS_MAX) }
    val pickSeveral = rememberLauncherForActivityResult(several) { actions.attach(it) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { actions.attach(it) }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        photoPath?.let { actions.attachPhoto(it, taken) }
        photoPath = null
    }

    fun open(launch: () -> Unit) {
        menu = false
        actions.opening()
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            problem = R.string.upload_no_app
        }
    }

    fun openCamera() {
        val file = actions.newPhoto()
        if (file == null) {
            problem = R.string.upload_no_space
            return
        }
        photoPath = file.path
        try {
            takePhoto.launch(FileProvider.getUriForFile(context, context.packageName + ".attachments", file))
        } catch (missing: ActivityNotFoundException) {
            photoPath = null
            actions.attachPhoto(file.path, false)
            throw missing
        }
    }

    Box {
        IconButton(onClick = { if (free > 0) menu = true else actions.full() }, enabled = enabled) {
            Icon(painterResource(R.drawable.ic_attach), contentDescription = stringResource(R.string.upload_attach))
        }
        DropdownMenu(expanded = menu && enabled, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.upload_from_gallery)) }, onClick = {
                open {
                    val kinds = ActivityResultContracts.PickVisualMedia.ImageAndVideo
                    // The picker for several takes no limit of one.
                    if (free > 1) {
                        pickSeveral.launch(PickVisualMediaRequest(kinds, maxItems = free, isOrderedSelection = true))
                    } else {
                        pickOne.launch(PickVisualMediaRequest(kinds))
                    }
                }
            })
            if (remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.upload_take_photo)) }, onClick = { open(::openCamera) })
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.upload_choose_files)) },
                onClick = { open { pickFiles.launch(arrayOf("*/*")) } },
            )
        }
    }
    problem?.let { text ->
        AlertDialog(
            onDismissRequest = { problem = null },
            text = { Text(stringResource(text)) },
            confirmButton = { TextButton(onClick = { problem = null }) { Text(stringResource(R.string.action_close)) } },
        )
    }
}

/**
 * The attached files over the message field, and over them why Send waits: a failed file may be out of sight
 * in the strip, so the line names it. All chips have one size in every state, and the texts stand above, so
 * nothing moves a chip under a finger. Retry stands at a chip's start and Remove at its end: a second tap on
 * Retry finds nothing to remove (the web's UL-863).
 */
@Composable
internal fun UploadStrip(uploads: List<UploadItem>, skipped: SkippedUploads?, actions: UploadActions, archived: Boolean = false) {
    if (skipped != null) {
        val text = if (skipped.count > 0) {
            stringResource(R.string.upload_too_many, MESSAGE_ATTACHMENTS_MAX, skipped.count)
        } else {
            stringResource(R.string.upload_full, MESSAGE_ATTACHMENTS_MAX)
        }
        // Anew for every pick, so that the same count is heard again.
        key(skipped.token) {
            Text(
                text,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
    if (uploads.isEmpty()) return
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.upload_attached_files)
    // After a removal the next chip slides under the finger: a double tap must not take it along.
    val lastRemoval = remember { mutableStateOf<Long?>(null) }
    val remove = { id: String ->
        val now = SystemClock.uptimeMillis()
        if (lastRemoval.value.let { it == null || now - it >= REMOVE_PAUSE_MS }) {
            lastRemoval.value = now
            actions.remove(id)
        }
    }
    SendWaitsLine(uploads) { index -> scope.launch { list.animateScrollToItem(index) } }
    LazyRow(
        state = list,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
    ) {
        items(uploads, key = { it.id }) { UploadChip(it, actions, onRemove = remove, archived = archived) }
    }
}

@Composable
private fun UploadChip(item: UploadItem, actions: UploadActions, onRemove: (String) -> Unit, archived: Boolean) {
    val failure = (item.state as? UploadState.Failed)?.failure
    val seconds = rememberSecondsUntil(failure?.retryAt)
    val canRetry = !archived && failure != null && failure.reason.retry && seconds == 0
    val name = if (item.name.isEmpty()) stringResource(R.string.upload_unnamed) else AttachmentDownloader.sanitiseFileName(item.name)
    val size = item.size?.let { Formatter.formatShortFileSize(LocalContext.current, it) }
    val status = when (val state = item.state) {
        UploadState.Preparing -> stringResource(R.string.upload_preparing)
        is UploadState.Uploading -> stringResource(R.string.upload_progress, state.percent)
        is UploadState.Ready -> listOfNotNull(size, stringResource(R.string.upload_done)).joinToString(" · ")
        is UploadState.Failed -> failureText(state.failure, seconds)
    }
    val retryLabel = stringResource(R.string.upload_retry, name)
    val removeLabel = stringResource(R.string.upload_remove, name)
    val shape = RoundedCornerShape(8.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .width(264.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(1.dp, if (failure != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant, shape)
            .semantics(mergeDescendants = true) {
                customActions = buildList {
                    if (canRetry) add(CustomAccessibilityAction(retryLabel) { actions.retry(item.id); true })
                    if (!item.sending) add(CustomAccessibilityAction(removeLabel) { actions.remove(item.id); true })
                }
            },
    ) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            if (failure?.reason?.retry == true) {
                IconButton(onClick = { actions.retry(item.id) }, enabled = canRetry) {
                    Icon(painterResource(R.drawable.ic_refresh), contentDescription = retryLabel)
                }
            } else {
                Icon(painterResource(R.drawable.ic_file), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                item.previewPath?.let { path ->
                    AsyncImage(
                        model = File(path),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().padding(4.dp).clip(RoundedCornerShape(4.dp)),
                    )
                }
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 4.dp, vertical = 6.dp)) {
            Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                status,
                style = MaterialTheme.typography.labelSmall,
                color = if (failure != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // The bar's place is kept in every state: the chip never changes its height.
            Box(Modifier.fillMaxWidth().padding(top = 2.dp).height(4.dp)) {
                (item.state as? UploadState.Uploading)?.let { uploading ->
                    // The percent is in the text already.
                    LinearProgressIndicator(
                        progress = { uploading.percent / 100f },
                        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
                    )
                }
            }
        }
        IconButton(onClick = { onRemove(item.id) }, enabled = !item.sending) {
            Icon(painterResource(R.drawable.ic_close), contentDescription = removeLabel)
        }
    }
}

/** Always there while files are attached, so that the feed does not jump with every change. */
@Composable
private fun SendWaitsLine(uploads: List<UploadItem>, onShow: (Int) -> Unit) {
    val failed = uploads.filter { it.state is UploadState.Failed }
    val waiting = uploads.any { it.state is UploadState.Preparing || it.state is UploadState.Uploading }
    val place = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
    if (failed.isEmpty()) {
        Text(
            if (waiting) stringResource(R.string.upload_send_waits) else "",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = place.semantics { liveRegion = LiveRegionMode.Polite },
        )
        return
    }
    val unnamed = stringResource(R.string.upload_unnamed)
    val names = stringResource(
        R.string.upload_files_failed,
        failed.size,
        uploads.size,
        failed.joinToString(", ") { if (it.name.isEmpty()) unnamed else AttachmentDownloader.sanitiseFileName(it.name) },
    )
    // The longest wait first: the end of the line may be cut. Each reason once.
    val failures = failed.mapNotNull { (it.state as? UploadState.Failed)?.failure }
        .sortedByDescending { it.retryAt ?: 0 }
        .distinctBy { it.code to it.reason }
    val shown = mutableListOf<String>()
    val spoken = mutableListOf(names)
    failures.forEach { failure ->
        val seconds = rememberSecondsUntil(failure.retryAt)
        // Said once and when the wait is over, not again with every second.
        val first = remember(failure) { seconds }
        shown += failureText(failure, seconds)
        spoken += failureText(failure, if (seconds == 0) 0 else first)
    }
    Column(
        Modifier
            .clickable(onClickLabel = stringResource(R.string.upload_show_failed)) {
                onShow(uploads.indexOfFirst { it.state is UploadState.Failed })
            }
            .then(place)
            .semantics {
                liveRegion = LiveRegionMode.Polite
                contentDescription = spoken.joinToString(". ") { it.trimEnd('.') }
            },
    ) {
        @Composable
        fun Line(text: String, lines: Int) = Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
            maxLines = lines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clearAndSetSemantics {},
        )
        Line(names, 1)
        Line(shown.joinToString(" "), 2)
    }
}

/** Why Send waits for the files, for the button's own description; null when it does not. */
@Composable
internal fun sendWaitsText(uploads: List<UploadItem>): String? {
    val failed = uploads.count { it.state is UploadState.Failed }
    return when {
        failed > 0 -> stringResource(R.string.upload_send_waits_failed, failed)
        uploads.any { it.state !is UploadState.Ready } -> stringResource(R.string.upload_send_waits)
        else -> null
    }
}

/** Seconds until [at] on the clock [now], by default the monotonic one, counting down; every ten of them while only minutes show. */
@Composable
internal fun rememberSecondsUntil(at: Long?, now: () -> Long = SystemClock::elapsedRealtime): Int {
    var left by remember(at) { mutableIntStateOf(secondsUntil(at, now())) }
    LaunchedEffect(at) {
        while (left > 0) {
            delay(if (left > 60) minOf(10, left - 60) * 1_000L else 1_000L)
            left = secondsUntil(at, now())
        }
    }
    return left
}

/** The wait stands first in the text of a rate limit, since the end may be cut (planktonic#455). */
@Composable
private fun failureText(failure: UploadFailure, seconds: Int): String = when (failure.reason) {
    UploadFailureReason.RATE_LIMITED -> when {
        seconds <= 0 -> stringResource(R.string.upload_error_rate_over)
        seconds > 60 -> stringResource(R.string.upload_error_rate_minutes, (seconds + 59) / 60)
        else -> stringResource(R.string.upload_error_rate_seconds, seconds)
    }
    UploadFailureReason.TOO_LARGE -> stringResource(R.string.upload_error_too_large)
    UploadFailureReason.TYPE ->
        stringResource(if (failure.code == "file.type_mismatch") R.string.upload_error_type_mismatch else R.string.upload_error_type)
    UploadFailureReason.EMPTY -> stringResource(R.string.upload_error_empty)
    UploadFailureReason.UNREADABLE -> stringResource(R.string.upload_error_unreadable)
    UploadFailureReason.NO_SPACE -> stringResource(R.string.upload_error_no_space)
    UploadFailureReason.FORBIDDEN -> stringResource(R.string.upload_error_forbidden)
    UploadFailureReason.EXPIRED -> stringResource(R.string.upload_error_expired)
    UploadFailureReason.NETWORK -> stringResource(R.string.upload_error_network)
    UploadFailureReason.FAILED -> stringResource(
        when (failure.code) {
            "file.not_uploaded" -> R.string.upload_error_not_uploaded
            "file.size_mismatch" -> R.string.upload_error_size_mismatch
            "file.rejected" -> R.string.upload_error_rejected
            "file.completing" -> R.string.upload_error_completing
            else -> R.string.upload_error_failed
        },
    )
}
