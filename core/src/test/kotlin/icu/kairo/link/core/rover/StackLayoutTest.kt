package icu.kairo.link.core.rover

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime

class StackLayoutTest {
    private fun assertRect(want: RectF, got: RectF, eps: Float = 1e-4f) {
        assertEquals(want.left, got.left, eps)
        assertEquals(want.top, got.top, eps)
        assertEquals(want.right, got.right, eps)
        assertEquals(want.bottom, got.bottom, eps)
    }

    @Test fun camera_crop_portrait_1080x1920() =
        assertRect(RectF(0f, 0.25f, 1f, 0.75f), StackLayout.cameraCrop(1080, 1920))

    @Test fun camera_crop_wide_frame() =
        assertRect(RectF(0.078125f, 0f, 0.921875f, 1f), StackLayout.cameraCrop(1440, 1080))

    @Test fun rover_fit_vga() = assertRect(RectF(0f, 1035f, 1080f, 1845f), StackLayout.roverFit(640, 480))

    @Test fun rover_fit_svga() = assertRect(RectF(0f, 1035f, 1080f, 1845f), StackLayout.roverFit(800, 600))

    @Test fun rover_fit_tall() = assertRect(RectF(180f, 960f, 900f, 1920f), StackLayout.roverFit(480, 640))

    @Test fun recording_name_format() {
        val t = ZonedDateTime.of(2026, 12, 7, 8, 30, 12, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals("kairo-rover-20261207-083012.mp4", recordingName(t, ZoneOffset.UTC))
    }

    @Test fun feed_is_stale_before_first_frame() = assertTrue(RoverFeedClock().isStale(0))

    @Test fun feed_fresh_after_frame() {
        val c = RoverFeedClock()
        c.frameArrived(1000)
        assertFalse(c.isStale(2999))
        assertTrue(c.isStale(3001))
    }

    @Test fun crop_to_fill_for_a_viewfinder() =
        assertRect(RectF(0f, 0.2f, 1f, 0.8f), StackLayout.cropToFill(1080, 1920, 1080, 1152))
}
