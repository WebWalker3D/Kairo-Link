package icu.kairo.link.core.rover

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class RectF(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * The recorded frame: 1080×1920 portrait, phone camera on the top half,
 * the rover's live view on the bottom half.
 */
object StackLayout {
    const val WIDTH = 1080
    const val HEIGHT = 1920
    private const val HALF = HEIGHT / 2

    /** Normalised (0..1) crop of an upright camera frame that fills the top 1080×960 half. */
    fun cameraCrop(srcW: Int, srcH: Int): RectF = cropToFill(srcW, srcH, WIDTH, HALF)

    /** Normalised (0..1) centre crop of a srcW×srcH frame that fills a dstW×dstH area without stretching. */
    fun cropToFill(srcW: Int, srcH: Int, dstW: Int, dstH: Int): RectF {
        val target = dstW.toFloat() / dstH
        val src = srcW.toFloat() / srcH
        return if (src > target) {
            val keep = target / src
            RectF((1 - keep) / 2, 0f, (1 + keep) / 2, 1f)
        } else {
            val keep = src / target
            RectF(0f, (1 - keep) / 2, 1f, (1 + keep) / 2)
        }
    }

    /** Pixel rectangle (top-left origin) for the whole rover frame inside the bottom half. */
    fun roverFit(srcW: Int, srcH: Int): RectF {
        val scale = minOf(WIDTH.toFloat() / srcW, HALF.toFloat() / srcH)
        val w = srcW * scale
        val h = srcH * scale
        val left = (WIDTH - w) / 2
        val top = HALF + (HALF - h) / 2
        return RectF(left, top, left + w, top + h)
    }
}

private val NAME_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

fun recordingName(epochMs: Long, zone: ZoneId): String =
    "kairo-rover-" + NAME_TIME.format(Instant.ofEpochMilli(epochMs).atZone(zone)) + ".mp4"

/** Whether the rover view has gone quiet long enough to show "rover view unavailable". */
class RoverFeedClock(private val staleAfterMs: Long = 2000) {
    @Volatile private var lastFrameMs: Long? = null

    fun frameArrived(nowMs: Long) { lastFrameMs = nowMs }

    fun isStale(nowMs: Long): Boolean {
        val last = lastFrameMs ?: return true
        return nowMs - last > staleAfterMs
    }
}

/** When the recorder's MP4 muxer may start: video always; audio only if wanted and still working. */
object MuxerGate {
    fun ready(videoTrack: Int, audioTrack: Int, wantAudio: Boolean, audioFailed: Boolean): Boolean =
        videoTrack >= 0 && (!wantAudio || audioFailed || audioTrack >= 0)
}
