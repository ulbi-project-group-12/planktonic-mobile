package app.mobile.ui.feed

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import app.mobile.R
import app.mobile.data.local.MessageAttachment
import app.mobile.data.local.decodeAttachments
import app.mobile.data.local.encodeAttachments
import app.mobile.files.AttachmentDownloadState
import app.mobile.files.AttachmentDownloader
import app.mobile.files.AttachmentLinkState
import app.mobile.files.SignedAttachmentLink
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import java.io.File
import kotlin.math.roundToInt

/** What attachment rows ask of the feed's attachment view model. */
data class AttachmentActions(
    val requestLink: (String) -> Unit = {},
    val refreshLink: (String) -> Unit = {},
    val download: (MessageAttachment) -> Unit = {},
)

/**
 * The load-failure budget of one image, shared by the feed row and the viewer page so both tell the
 * same story. The first load failure may ask for one re-sign. A new URL starts a load by itself and is
 * judged by that load's own result; when the URL stayed the same nothing loads again by itself, so the
 * end of the asked round (the link state counts finished ones) is what shows the failure. Only a success or
 * the user's tap opens a new round, so a broken image can never loop `POST /files/sign`: a link
 * re-signed on reconnect is tried once, and its failure asks nothing.
 */
private class ImageLoadState {
    private var refreshAskedAt by mutableIntStateOf(NOT_ASKED)
    private var failedUrl by mutableStateOf<String?>(null)

    /** Counts the user's retries. The image is keyed by it: Coil loads an equal request only once. */
    var retries by mutableIntStateOf(0)
        private set

    /** Coil could not load [url]. [refreshes] is the link state's count of finished sign rounds. */
    fun onError(url: String, refreshes: Int, refreshFailed: Boolean, refresh: () -> Unit) {
        failedUrl = url
        if (refreshAskedAt == NOT_ASKED && !refreshFailed) {
            refreshAskedAt = refreshes
            refresh()
        }
    }

    fun onSuccess() {
        refreshAskedAt = NOT_ASKED
        failedUrl = null
    }

    /**
     * The user's tap is itself the refresh ask, and loads the link at hand again, which may be all the
     * server has: the failure shows once more when that load fails too and the round is over.
     */
    fun onRetry(refreshes: Int, refresh: () -> Unit) {
        refreshAskedAt = refreshes
        failedUrl = null
        retries += 1
        refresh()
    }

    /** [url] itself failed, and no asked round is still out that could bring another one. */
    fun showsFailure(url: String?, refreshes: Int): Boolean =
        url != null && url == failedUrl && (refreshAskedAt == NOT_ASKED || refreshes > refreshAskedAt)

    private companion object {
        const val NOT_ASKED = -1
    }
}

@Composable
private fun rememberImageLoadState(fileId: String): ImageLoadState = remember(fileId) { ImageLoadState() }

/** The reserved image box, from the web's 360×320 maximum and 4:3 unknown size. */
internal data class AttachmentImageBox(val widthDp: Int, val heightDp: Int, val ratio: Float)

internal fun attachmentImageBox(width: Int?, height: Int?): AttachmentImageBox {
    val known = width != null && height != null && width > 0 && height > 0
    val w = if (known) width.toFloat() else 240f
    val h = if (known) height.toFloat() else 180f
    val scale = minOf(1f, 360f / w, 320f / h)
    // Ratio first, then both sides independently: a one-pixel-wide panoramic scan must not ask
    // Compose for a hundred-thousand-density-independent-pixel row, nor collapse below one.
    val boxWidth = (w * scale).roundToInt().coerceIn(1, 360)
    val boxHeight = (h * scale).roundToInt().coerceIn(1, 320)
    return AttachmentImageBox(boxWidth, boxHeight, boxWidth.toFloat() / boxHeight.toFloat())
}

private data class FeedImageSource(val url: String, val variant: String)

/** The web's srcset choice: the 320px thumb only while it covers this box's physical pixels. */
private fun feedImageSource(link: SignedAttachmentLink, box: AttachmentImageBox, density: Float): FeedImageSource {
    val thumb = link.thumbUrl
    val preview = link.previewUrl
    return when {
        thumb != null && preview != null && box.widthDp * density > 320f -> FeedImageSource(preview, "preview")
        thumb != null -> FeedImageSource(thumb, "thumb")
        else -> FeedImageSource(link.url, "original")
    }
}

/**
 * Images as previews and everything else as download cards; the viewer pages this message's images. The
 * files of an [unsent] message are only named: the server signs a link only for a file in a message.
 */
@Composable
fun MessageAttachments(
    attachments: List<MessageAttachment>,
    linkStates: Map<String, AttachmentLinkState>,
    downloadStates: Map<String, AttachmentDownloadState>,
    actions: AttachmentActions,
    unsent: Boolean = false,
    onOpenImage: (String) -> Unit = {},
    onLongPress: (() -> Unit)? = null,
) {
    if (attachments.isEmpty()) return
    val filesLabel = stringResource(R.string.feed_attachments)
    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.padding(top = 4.dp).semantics { contentDescription = filesLabel },
    ) {
        attachments.forEach { attachment ->
            if (unsent) {
                UnsentFileCard(attachment)
            } else if (attachment.isImagePreview) {
                ImagePreview(
                    attachment,
                    linkStates[attachment.fileId.lowercase()],
                    actions,
                    onOpen = { onOpenImage(attachment.fileId) },
                    onLongPress = onLongPress,
                )
            } else {
                FileCard(attachment, downloadStates[attachment.fileId.lowercase()], actions, onLongPress)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ImagePreview(
    attachment: MessageAttachment,
    linkState: AttachmentLinkState?,
    actions: AttachmentActions,
    onOpen: () -> Unit,
    onLongPress: (() -> Unit)?,
) {
    val ready = attachment.status == "READY"
    val unavailable = attachment.status == "REJECTED" || linkState == AttachmentLinkState.Unavailable
    LaunchedEffect(attachment.fileId, ready) {
        if (ready) actions.requestLink(attachment.fileId)
    }
    val box = attachmentImageBox(attachment.width, attachment.height)
    val displayName = AttachmentDownloader.sanitiseFileName(attachment.name)
    val openLabel = stringResource(R.string.feed_open_image, displayName)
    val refreshes = (linkState as? AttachmentLinkState.Signed)?.refreshes ?: 0
    val refreshFailed = (linkState as? AttachmentLinkState.Signed)?.refreshFailed == true
    val loadState = rememberImageLoadState(attachment.fileId)
    val source = (linkState as? AttachmentLinkState.Signed)?.let { feedImageSource(it.link, box, LocalDensity.current.density) }
    val failureShown = loadState.showsFailure(source?.url, refreshes)
    val menuLabel = stringResource(R.string.feed_message_actions)
    Box(
        Modifier
            .widthIn(max = box.widthDp.dp)
            .fillMaxWidth()
            .aspectRatio(box.ratio)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(
                enabled = ready && !unavailable,
                role = Role.Button,
                onClickLabel = openLabel,
                onLongClickLabel = if (onLongPress != null) menuLabel else null,
                onLongClick = onLongPress,
            ) {
                when {
                    linkState == AttachmentLinkState.Failed -> actions.refreshLink(attachment.fileId)
                    failureShown -> loadState.onRetry(refreshes) { actions.refreshLink(attachment.fileId) }
                    else -> onOpen()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        when {
            unavailable -> Text(
                stringResource(R.string.feed_image_unavailable, displayName),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(12.dp),
            )
            else -> {
                when {
                    linkState is AttachmentLinkState.Signed && source != null -> {
                        key(loadState.retries) {
                            AsyncImage(
                                model = attachmentImageRequest(LocalContext.current, attachment, linkState.link, source.url, source.variant),
                                contentDescription = displayName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                                onSuccess = { loadState.onSuccess() },
                                onError = {
                                    loadState.onError(source.url, refreshes, refreshFailed) { actions.refreshLink(attachment.fileId) }
                                },
                            )
                        }
                        if (failureShown) ImageLoadFailedText()
                    }
                    linkState == AttachmentLinkState.Failed -> ImageLoadFailedText()
                    else -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        if (!ready) {
                            Text(
                                stringResource(R.string.feed_image_processing),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageLoadFailedText() {
    Text(
        stringResource(R.string.feed_image_load_failed_retry),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(12.dp),
    )
}

/**
 * One immutable file is one cache entry, whichever short-lived URL signed it. The sign-in keeps
 * another account from ever seeing it, and sign-out clears both caches.
 */
internal fun attachmentImageRequest(
    context: Context,
    attachment: MessageAttachment,
    link: SignedAttachmentLink,
    url: String,
    variant: String,
): ImageRequest {
    val key = "${link.signIn}:${attachment.fileId.lowercase()}:$variant"
    return ImageRequest.Builder(context)
        .data(url)
        .memoryCacheKey(key)
        .diskCacheKey(key)
        .placeholderMemoryCacheKey(key)
        .build()
}

@Composable
private fun UnsentFileCard(attachment: MessageAttachment) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.widthIn(max = 360.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp)) {
            Text(
                AttachmentDownloader.sanitiseFileName(attachment.name),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                Formatter.formatShortFileSize(LocalContext.current, attachment.size.toLong()),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileCard(
    attachment: MessageAttachment,
    downloadState: AttachmentDownloadState?,
    actions: AttachmentActions,
    onLongPress: (() -> Unit)?,
) {
    val context = LocalContext.current
    val displayName = AttachmentDownloader.sanitiseFileName(attachment.name)
    val loading = downloadState == AttachmentDownloadState.Loading
    val failed = downloadState is AttachmentDownloadState.Failed
    var waitingToOpen by remember(attachment.fileId) { mutableStateOf(false) }
    var openFailed by remember(attachment.fileId) { mutableStateOf(false) }
    // The state on record when the file was asked for: it is no answer to this ask.
    var earlier by remember(attachment.fileId) { mutableStateOf<AttachmentDownloadState?>(null) }
    LaunchedEffect(downloadState, waitingToOpen) {
        val file = downloadState as? AttachmentDownloadState.Ready
        if (waitingToOpen && file != null && file !== earlier) {
            if (!file.exists()) {
                // Cache eviction is normal: the card downloads the file again instead of opening a hole.
                earlier = file
                actions.download(attachment)
            } else {
                waitingToOpen = false
                openFailed = !openAttachment(context, file)
            }
        }
    }
    val downloadLabel = stringResource(R.string.feed_download_file, displayName)
    val enabled = attachment.status == "READY" && !loading
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.widthIn(max = 360.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClickLabel = downloadLabel,
                    onLongClickLabel = if (onLongPress != null) stringResource(R.string.feed_message_actions) else null,
                    onLongClick = onLongPress,
                ) {
                    openFailed = false
                    earlier = downloadState
                    waitingToOpen = true
                    actions.download(attachment)
                }
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        failed -> stringResource(R.string.feed_download_failed)
                        openFailed -> stringResource(R.string.feed_open_failed)
                        loading -> stringResource(R.string.feed_downloading)
                        else -> Formatter.formatShortFileSize(context, attachment.size.toLong())
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (failed || openFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (loading) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    painterResource(R.drawable.ic_download),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

private fun AttachmentDownloadState.Ready.exists() = File(filePath).exists()

/** Opens the cached original in a system viewer, falling back to the share sheet. */
private fun openAttachment(context: Context, file: AttachmentDownloadState.Ready): Boolean {
    val uri = try {
        FileProvider.getUriForFile(context, context.packageName + ".attachments", File(file.filePath))
    } catch (_: IllegalArgumentException) {
        return false
    }
    val view = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, file.mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return try {
        // Package visibility makes resolveActivity lie even when a viewer is installed; trying the
        // viewer is the only reliable answer, and the share sheet is the fallback.
        context.startActivity(view)
        true
    } catch (_: ActivityNotFoundException) {
        val share = Intent(Intent.ACTION_SEND)
            .setType(file.mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            context.startActivity(Intent.createChooser(share, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}

private enum class ViewerFileError { DOWNLOAD, OPEN }

private val pageSetSaver = Saver<List<MessageAttachment>, String>(
    save = { encodeAttachments(it) },
    restore = { decodeAttachments(it) },
)

@Composable
internal fun ImageViewerDialog(
    images: List<MessageAttachment>,
    initialPage: Int,
    linkStates: Map<String, AttachmentLinkState>,
    downloadStates: Map<String, AttachmentDownloadState>,
    actions: AttachmentActions,
    onClose: () -> Unit,
) {
    // The page set is the one the viewer opened with: a later `file:ready` must not move pages. Saved
    // together with the pager's index, which means nothing in another set.
    val pages = rememberSaveable(saver = pageSetSaver) { images }
    val pagerState = rememberPagerState(initialPage = initialPage) { pages.size }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val context = LocalContext.current
        var zoomed by remember { mutableStateOf(false) }
        var waitingDownload by remember { mutableStateOf<String?>(null) }
        var fileError by remember { mutableStateOf<ViewerFileError?>(null) }
        // The state on record when the file was asked for: it is no answer to this ask.
        var earlier by remember { mutableStateOf<AttachmentDownloadState?>(null) }

        fun openOrDownload(attachment: MessageAttachment) {
            fileError = null
            earlier = downloadStates[attachment.fileId.lowercase()]
            waitingDownload = attachment.fileId
            actions.download(attachment)
        }

        LaunchedEffect(pagerState.currentPage) { zoomed = false }
        LaunchedEffect(downloadStates, waitingDownload) {
            val waiting = waitingDownload ?: return@LaunchedEffect
            val attachment = pages.firstOrNull { it.fileId.equals(waiting, ignoreCase = true) } ?: return@LaunchedEffect
            val state = downloadStates[waiting.lowercase()]
            if (state === earlier) return@LaunchedEffect
            when (state) {
                is AttachmentDownloadState.Ready -> {
                    if (state.exists()) {
                        waitingDownload = null
                        fileError = if (openAttachment(context, state)) null else ViewerFileError.OPEN
                    } else {
                        earlier = state
                        actions.download(attachment)
                    }
                }
                is AttachmentDownloadState.Failed -> {
                    waitingDownload = null
                    fileError = ViewerFileError.DOWNLOAD
                }
                else -> Unit
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
            HorizontalPager(state = pagerState, userScrollEnabled = !zoomed, modifier = Modifier.fillMaxSize()) { page ->
                val attachment = pages[page]
                ZoomableImage(
                    attachment = attachment,
                    linkState = linkStates[attachment.fileId.lowercase()],
                    actions = actions,
                    onZoomed = { if (page == pagerState.currentPage) zoomed = it },
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
                IconButton(onClick = onClose) {
                    Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.feed_close_image), tint = Color.White)
                }
                val current = pages.getOrNull(pagerState.currentPage)
                Text(
                    current?.let { AttachmentDownloader.sanitiseFileName(it.name) }.orEmpty(),
                    color = Color.White,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (pages.size > 1) {
                    Text(
                        stringResource(R.string.feed_image_counter, pagerState.currentPage + 1, pages.size),
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                }
                current?.let { attachment ->
                    val downloadState = downloadStates[attachment.fileId.lowercase()]
                    val downloading = downloadState == AttachmentDownloadState.Loading
                    IconButton(
                        onClick = { openOrDownload(attachment) },
                        enabled = !downloading,
                    ) {
                        if (downloading) {
                            CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                        } else {
                            Icon(
                                painterResource(R.drawable.ic_download),
                                contentDescription = stringResource(R.string.feed_download_original),
                                tint = Color.White,
                            )
                        }
                    }
                }
            }
            fileError?.let { error ->
                Text(
                    stringResource(if (error == ViewerFileError.DOWNLOAD) R.string.feed_download_failed else R.string.feed_open_failed),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelLarge,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 54.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun ZoomableImage(
    attachment: MessageAttachment,
    linkState: AttachmentLinkState?,
    actions: AttachmentActions,
    onZoomed: (Boolean) -> Unit,
) {
    LaunchedEffect(attachment.fileId) { actions.requestLink(attachment.fileId) }
    var zoom by remember(attachment.fileId) { mutableStateOf(ImageZoom()) }
    val scale = zoom.scale
    var layoutSize by remember(attachment.fileId) { mutableStateOf(IntSize.Zero) }
    val refreshes = (linkState as? AttachmentLinkState.Signed)?.refreshes ?: 0
    val refreshFailed = (linkState as? AttachmentLinkState.Signed)?.refreshFailed == true
    val loadState = rememberImageLoadState(attachment.fileId)
    val url = (linkState as? AttachmentLinkState.Signed)?.link?.let { it.previewUrl ?: it.url }
    val failureShown = loadState.showsFailure(url, refreshes)

    var loadedRatio by remember(attachment.fileId) { mutableStateOf<Float?>(null) }

    /** A function: the gesture handlers keep what they saw first, and the ratio may come with the image. */
    fun imageRatio(): Float? =
        if (attachment.width != null && attachment.height != null && attachment.width > 0 && attachment.height > 0) {
            attachment.width.toFloat() / attachment.height.toFloat()
        } else {
            loadedRatio
        }

    /** Without a point of its own, around the middle of the screen. */
    fun zoomTo(target: Float, focus: Offset = Offset(layoutSize.width / 2f, layoutSize.height / 2f), pan: Offset = Offset.Zero) {
        zoom = zoom.zoomedTo(target, focus, pan, layoutSize, imageRatio())
    }

    LaunchedEffect(scale) { onZoomed(scale > 1.01f) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .fillMaxSize()
                .onSizeChanged {
                    layoutSize = it
                    zoom = zoom.within(it, imageRatio())
                }
                .pointerInput(attachment.fileId) {
                    detectTapGestures(
                        onDoubleTap = { tapped -> zoomTo(if (zoom.scale > 1f) 1f else 2f, tapped) },
                    )
                }
                .pointerInput(attachment.fileId) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var consumed = false
                        var pressed: Boolean
                        do {
                            val event = awaitPointerEvent()
                            consumed = event.changes.any { it.isConsumed }
                            if (!consumed) {
                                val zoomChange = event.calculateZoom()
                                // Where the fingers were before this event; none once the last one is up.
                                val centroid = event.calculateCentroid(useCurrent = false)
                                // At 1x a one-finger horizontal drag belongs to the pager. A pinch,
                                // or any pan once zoomed, is the image's gesture instead.
                                if (centroid.isSpecified && (zoomChange != 1f || zoom.scale > 1f)) {
                                    zoomTo(zoom.scale * zoomChange, centroid, event.calculatePan())
                                    event.changes.forEach { change ->
                                        if (change.positionChanged()) change.consume()
                                    }
                                }
                            }
                            pressed = event.changes.any { it.pressed }
                        } while (!consumed && pressed)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            when {
                attachment.status == "REJECTED" || linkState == AttachmentLinkState.Unavailable -> ViewerLoadFailed()
                linkState is AttachmentLinkState.Signed && url != null -> {
                    key(loadState.retries) {
                        AsyncImage(
                            model = attachmentImageRequest(LocalContext.current, attachment, linkState.link, url, "preview"),
                            contentDescription = AttachmentDownloader.sanitiseFileName(attachment.name),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer(
                                    scaleX = scale,
                                    scaleY = scale,
                                    translationX = zoom.offset.x,
                                    translationY = zoom.offset.y,
                                ),
                            onSuccess = { loaded ->
                                loadState.onSuccess()
                                val drawn = loaded.result.image
                                if (drawn.width > 0 && drawn.height > 0) loadedRatio = drawn.width.toFloat() / drawn.height
                                zoom = zoom.within(layoutSize, imageRatio())
                            },
                            onError = {
                                loadState.onError(url, refreshes, refreshFailed) { actions.refreshLink(attachment.fileId) }
                            },
                        )
                    }
                    if (failureShown) {
                        ViewerLoadFailed(
                            onRetry = { loadState.onRetry(refreshes) { actions.refreshLink(attachment.fileId) } },
                        )
                    }
                }
                linkState == AttachmentLinkState.Failed -> ViewerLoadFailed(
                    onRetry = { actions.refreshLink(attachment.fileId) },
                )
                else -> CircularProgressIndicator(color = Color.White)
            }
        }
        val zoomOutLabel = stringResource(R.string.feed_zoom_out)
        val zoomInLabel = stringResource(R.string.feed_zoom_in)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 14.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Color.Black.copy(alpha = 0.62f)),
        ) {
            TextButton(onClick = { zoomTo(scale / 1.35f) }, enabled = scale > 1f, modifier = Modifier.semantics { contentDescription = zoomOutLabel }) {
                Text("−", color = Color.White, style = MaterialTheme.typography.titleLarge)
            }
            Text(
                "${(scale * 100).roundToInt()}%",
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.semantics { contentDescription = "${(scale * 100).roundToInt()}%" },
            )
            TextButton(onClick = { zoomTo(scale * 1.35f) }, enabled = scale < MAX_IMAGE_SCALE, modifier = Modifier.semantics { contentDescription = zoomInLabel }) {
                Text("+", color = Color.White, style = MaterialTheme.typography.titleLarge)
            }
        }
    }
}

@Composable
private fun ViewerLoadFailed(onRetry: (() -> Unit)? = null) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.padding(32.dp),
    ) {
        Text(
            stringResource(R.string.feed_image_load_failed),
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        if (onRetry != null) {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
        }
    }
}
