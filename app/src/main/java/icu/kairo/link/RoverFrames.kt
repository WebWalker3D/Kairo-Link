package icu.kairo.link

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import icu.kairo.link.core.rover.MjpegReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * The only connection to the rover's camera stream (its server serves one client at a
 * time). The drive screen subscribes for its live view; Kairo's moves ask for the first
 * frame after a moment. The stream is open while either needs it, and closes 5 s after.
 */
class RoverFrames {
    private class Request(val after: Long, val deadline: Long, val cb: (ByteArray?) -> Unit) { var done = false }

    private val lock = Object()
    private val subscribers = LinkedHashSet<(Bitmap) -> Unit>()
    private val requests = ArrayList<Request>()
    private val timers = HandlerThread("rover-frames-timeouts").apply { start() }
    private val timeoutHandler = Handler(timers.looper)
    @Volatile private var url: String? = null
    @Volatile private var closed = false
    private var idleSince = SystemClock.elapsedRealtime()
    private val reader = Thread(::run, "rover-frames").apply { isDaemon = true; start() }

    fun setUrl(value: String?) = synchronized(lock) { url = value; lock.notifyAll() }

    fun subscribe(cb: (Bitmap) -> Unit) = synchronized(lock) { subscribers.add(cb); lock.notifyAll() }

    fun unsubscribe(cb: (Bitmap) -> Unit) = synchronized(lock) { subscribers.remove(cb) }

    /** The raw JPEG of the first frame received at or after [elapsedMs]; null on timeout. */
    fun nextFrameAfter(elapsedMs: Long, timeoutMs: Long, cb: (ByteArray?) -> Unit) {
        val r = Request(elapsedMs, SystemClock.elapsedRealtime() + timeoutMs, cb)
        synchronized(lock) { requests.add(r); lock.notifyAll() }
        timeoutHandler.postDelayed({ complete(r, null) }, timeoutMs)
    }

    fun close() {
        synchronized(lock) { closed = true; lock.notifyAll() }
        reader.interrupt()
        synchronized(lock) { requests.toList() }.forEach { complete(it, null) }
        timers.quitSafely()
    }

    private fun complete(r: Request, jpeg: ByteArray?) {
        synchronized(lock) {
            if (r.done) return
            r.done = true
            requests.remove(r)
        }
        r.cb(jpeg)
    }

    private fun wanted(): Boolean = subscribers.isNotEmpty() || requests.isNotEmpty()

    private fun run() {
        while (!closed) {
            val target = synchronized(lock) {
                while (!closed && (url == null || !wanted())) runCatching { lock.wait() }
                url
            } ?: continue
            if (closed) return
            runCatching { stream(target) }
            if (!closed) runCatching { Thread.sleep(500) } // back off before reconnecting
        }
    }

    private fun stream(target: String) {
        val conn = URL(target).openConnection() as HttpURLConnection
        conn.connectTimeout = 3_000; conn.readTimeout = 5_000
        try {
            conn.inputStream.use { input ->
                val mjpeg = MjpegReader(input)
                idleSince = SystemClock.elapsedRealtime()
                while (!closed && url == target) {
                    val jpeg = mjpeg.next() ?: return
                    val at = SystemClock.elapsedRealtime()
                    val (due, subs) = synchronized(lock) {
                        if (wanted()) idleSince = at
                        requests.filter { it.after <= at } to subscribers.toList()
                    }
                    due.forEach { complete(it, jpeg) }
                    if (subs.isNotEmpty()) {
                        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.let { bmp -> subs.forEach { it(bmp) } }
                    }
                    if (at - idleSince > 5_000) return // nobody needs it: let the rover's camera rest
                }
            }
        } finally {
            conn.disconnect()
        }
    }
}
