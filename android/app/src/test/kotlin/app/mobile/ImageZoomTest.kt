package app.mobile

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import app.mobile.ui.feed.ImageZoom
import org.junit.Assert.assertEquals
import org.junit.Test

class ImageZoomTest {
    private val phone = IntSize(1000, 2000)
    private val centre = Offset(500f, 1000f)

    /** Where the viewer draws the point of the image that is at [point] at 1x. */
    private fun ImageZoom.shown(point: Offset) = centre + (point - centre) * scale + offset

    private fun assertNear(expected: Offset, actual: Offset) {
        assertEquals(expected.x, actual.x, 0.01f)
        assertEquals(expected.y, actual.y, 0.01f)
    }

    @Test
    fun theTouchedPointStaysUnderTheFinger() {
        val touched = Offset(300f, 1200f)
        val zoomed = ImageZoom().zoomedTo(2f, touched, Offset.Zero, phone, 0.5f)
        assertEquals(2f, zoomed.scale)
        assertNear(touched, zoomed.shown(touched))
    }

    @Test
    fun aSecondPinchKeepsItsOwnPointAndFollowsTheFingers() {
        val first = ImageZoom().zoomedTo(2f, Offset(300f, 1200f), Offset.Zero, phone, 0.5f)
        val fingers = Offset(600f, 900f)
        val pan = Offset(15f, -20f)
        val second = first.zoomedTo(3f, fingers, pan, phone, 0.5f)
        // What was under the fingers before, at 1x.
        val under = centre + (fingers - centre - first.offset) / first.scale
        assertNear(fingers + pan, second.shown(under))
    }

    @Test
    fun noEdgeOfTheImageComesIntoTheScreen() {
        val full = ImageZoom().zoomedTo(2f, centre, Offset.Zero, phone, 0.5f)
        assertNear(Offset(500f, 1000f), full.zoomedTo(2f, centre, Offset(9_000f, 9_000f), phone, 0.5f).offset)
        assertNear(Offset(-500f, -1000f), full.zoomedTo(2f, centre, Offset(-9_000f, -9_000f), phone, 0.5f).offset)
    }

    @Test
    fun aSideThatFitsTheScreenStaysInTheMiddle() {
        // Wide: 1000 x 250 at 1x, so at 2x it is still lower than the screen.
        assertNear(Offset(500f, 0f), ImageZoom().zoomedTo(2f, Offset(0f, 1100f), Offset.Zero, phone, 4f).offset)
        // Tall: 200 x 2000 at 1x, narrower than the screen at 2x.
        assertNear(Offset(0f, 1000f), ImageZoom().zoomedTo(2f, Offset(450f, 0f), Offset.Zero, phone, 0.1f).offset)
    }

    @Test
    fun theScaleHasLimitsAndOneIsCentred() {
        val most = ImageZoom().zoomedTo(50f, Offset(300f, 1200f), Offset.Zero, phone, 0.5f)
        assertEquals(5f, most.scale)
        val back = most.zoomedTo(0.1f, Offset(10f, 10f), Offset(40f, 40f), phone, 0.5f)
        assertEquals(1f, back.scale)
        assertNear(Offset.Zero, back.offset)
    }

    @Test
    fun aTurnedScreenPullsTheImageBackToItsEdges() {
        val corner = ImageZoom().zoomedTo(2f, Offset.Zero, Offset.Zero, phone, 0.5f)
        assertNear(Offset(500f, 1000f), corner.offset)
        // 500 x 1000 at 1x on the turned screen: exactly as high as it at 1x, narrower than it at 2x.
        assertNear(Offset(0f, 500f), corner.within(IntSize(2000, 1000), 0.5f).offset)
    }
}
