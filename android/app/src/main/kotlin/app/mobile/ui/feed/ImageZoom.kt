package app.mobile.ui.feed

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import kotlin.math.max

internal const val MAX_IMAGE_SCALE = 5f

/** How far the viewer's image is zoomed around the viewport's centre, and moved from it, in pixels. */
internal data class ImageZoom(val scale: Float = 1f, val offset: Offset = Offset.Zero) {
    /**
     * Zooms to [target]: the point of the image under [focus] (in the viewport) ends up at [focus] + [pan],
     * unless that would pull an edge of the image into the viewport.
     */
    fun zoomedTo(target: Float, focus: Offset, pan: Offset, viewport: IntSize, imageRatio: Float?): ImageZoom {
        val next = target.coerceIn(1f, MAX_IMAGE_SCALE)
        val fromCentre = focus - Offset(viewport.width / 2f, viewport.height / 2f)
        return ImageZoom(next, fromCentre + pan - (fromCentre - offset) * (next / scale)).within(viewport, imageRatio)
    }

    /**
     * The nearest place without a gap beside the image; a side that fits the viewport is centred.
     * [imageRatio] is width to height, null while unknown: then the image is taken to fill the viewport.
     */
    fun within(viewport: IntSize, imageRatio: Float?): ImageZoom {
        if (viewport.width <= 0 || viewport.height <= 0) return copy(offset = Offset.Zero)
        val width = viewport.width.toFloat()
        val height = viewport.height.toFloat()
        val ratio = imageRatio ?: (width / height)
        // ContentScale.Fit, which is what the image is drawn with at 1x.
        val fittedWidth = minOf(width, height * ratio)
        val fittedHeight = minOf(height, width / ratio)
        val maxX = max(0f, (fittedWidth * scale - width) / 2f)
        val maxY = max(0f, (fittedHeight * scale - height) / 2f)
        return copy(offset = Offset(offset.x.coerceIn(-maxX, maxX), offset.y.coerceIn(-maxY, maxY)))
    }
}
