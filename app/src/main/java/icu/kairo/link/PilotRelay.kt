package icu.kairo.link

import android.os.SystemClock
import android.util.Log
import icu.kairo.link.core.rover.GrantEnd
import icu.kairo.link.core.rover.GrantMode
import icu.kairo.link.core.rover.MoveRunner
import icu.kairo.link.core.rover.PilotArbiter
import icu.kairo.link.core.rover.PilotCommand
import icu.kairo.link.core.rover.PilotWire
import icu.kairo.link.core.rover.admit
import java.util.concurrent.Executors

/**
 * Relays Kairo's commands from the memory service to the rover while Blaine's grant is
 * active (design 2026-12-07). Polling runs on its own thread, so a STOP arriving mid-move is
 * handled at once; every command runs on the main thread through the same engine and drive
 * loop as Blaine's thumb, after [admit] re-checks its grant and age. Nothing is driven
 * without a fresh admitted command, and a move ends on the phone's own clock.
 */
class PilotRelay(private val svc: RoverLinkService, private val prefs: Prefs) {
    private data class Report(val grantId: String, val mode: GrantMode, val active: Boolean, val secondsLeft: Int?,
                              val lightOn: Boolean, val wifi: Boolean, val stopReason: String, val ip: String?)

    private val main = svc.main
    private val io = Executors.newSingleThreadExecutor() // reports and results, in order
    @Volatile private var running = false
    @Volatile private var report: Report? = null
    private var poller: Thread? = null
    private var client: PilotClient? = null
    private var current: PilotCommand.Move? = null
    private var lastSent: Report? = null
    private var lastSentAt = 0L

    /** Set by the drive screen while its camera is live: captures one JPEG, or returns false. */
    var phoneCamera: ((cb: (ByteArray?) -> Unit) -> Boolean)? = null

    /** What Kairo is doing right now, for the drive screen. */
    var onActivity: (String?) -> Unit = {}

    /** Kairo's current hold (left, right wheel %), or null when Kairo isn't moving; for the pad. */
    var onHold: (Pair<Int, Int>?) -> Unit = {}

    fun onGrantChanged() = if (svc.grant.active) start() else stop()

    fun onMoveCut(cut: PilotArbiter.Cut) = finishMove(cut.status, cut.release?.ranMs ?: 0, null)

    private fun start() {
        val token = prefs.pilotToken ?: run { Log.w(TAG, "no pilot credential: Kairo can't reach the rover"); return }
        val grantId = svc.grant.grantId ?: return
        stopPolling()
        val c = PilotClient(prefs.pilotUrl, token).also { client = it }
        running = true
        refreshReport()
        main.post(reporter)
        poller = Thread({ pollLoop(c, grantId) }, "pilot-poll").apply { isDaemon = true; start() }
    }

    private fun stop() {
        if (!running) return
        refreshReport() // now active=false: the server drops anything still queued
        val ended = report
        stopPolling()
        main.removeCallbacks(reporter)
        client?.let { c -> ended?.let { r -> submit { send(c, r) } } }
        if (ended?.mode == GrantMode.WINDOW) svc.engine?.setLight(false) // a window ends dark
        onActivity(null)
    }

    private fun stopPolling() {
        running = false
        poller?.interrupt(); poller = null
    }

    @Volatile private var closed = false

    fun close() { closed = true; stop(); io.shutdown() }

    /** Reports and results go through here: once the relay is closed they quietly do nothing. */
    private fun submit(job: Runnable) { if (!closed) runCatching { io.execute(job) } }

    private fun pollLoop(c: PilotClient, grantId: String) {
        var backoff = 1_000L
        while (running && svc.grant.grantId == grantId) {
            try {
                if (c.sessionId == null) { c.openSession(); report?.let { send(c, it) } }
                val body = c.poll(grantId)
                val at = SystemClock.elapsedRealtime()
                val cmds = PilotWire.parseCommands(body, at)
                if (cmds.isNotEmpty() && running) main.post {
                    if (running && !closed) cmds.forEach { (cmd, received) -> execute(c, cmd, received) }
                }
                backoff = 1_000L
            } catch (e: PilotClient.HttpError) {
                if (e.code == 409) runCatching { c.openSession(); report?.let { send(c, it) } } // our session was replaced: open a new one
                if (e.code == 401 || e.code == 403) Log.w(TAG, "pilot credential refused (${e.code})")
                if (!pause(backoff)) return
                backoff = minOf(backoff * 2, 5_000L)
            } catch (e: Exception) {
                if (!pause(backoff)) return
                backoff = minOf(backoff * 2, 5_000L)
            }
        }
    }

    private fun pause(ms: Long): Boolean = runCatching { Thread.sleep(ms) }.isSuccess && running

    // -- grant reports: every second we refresh, and send on change or every 10 s --

    private val reporter = object : Runnable {
        override fun run() {
            refreshReport()
            val r = report
            val now = SystemClock.elapsedRealtime()
            val c = client
            if (r != null && c != null && c.sessionId != null && (r?.copy(secondsLeft = null) != lastSent?.copy(secondsLeft = null) || now - lastSentAt >= 10_000)) {
                lastSent = r; lastSentAt = now
                submit { send(c, r) }
            }
            if (running) main.postDelayed(this, 1_000)
        }
    }

    private fun refreshReport() {
        val g = svc.grant
        val id = g.grantId ?: return
        val s = svc.lastStatus
        report = Report(id, g.mode ?: GrantMode.SUPERVISED, g.active, g.secondsLeft, s?.lightOn == true, s?.wifi == true,
            s?.stopReason?.name?.lowercase() ?: "none", s?.ipv4?.takeIf { it.isNotEmpty() && it != "0.0.0.0" })
    }

    private fun send(c: PilotClient, r: Report) {
        val sid = c.sessionId ?: return
        try {
            c.reportGrant(PilotWire.grantReport(sid, r.grantId, r.mode, r.active, r.secondsLeft,
                r.lightOn, r.wifi, r.stopReason, r.ip))
        } catch (e: PilotClient.HttpError) {
            // The server says this grant is over (a window it timed out): end it here too.
            if (e.code == 409 && r.active) main.post { if (svc.grant.grantId == r.grantId) svc.endGrant(GrantEnd.EXPIRED) }
        } catch (_: Exception) {
        }
    }

    // -- commands --

    private fun execute(c: PilotClient, cmd: PilotCommand, receivedAt: Long) {
        val refusal = admit(cmd, receivedAt, SystemClock.elapsedRealtime(), svc.grant)
        if (refusal != null) return settle(c, cmd, if (refusal == "grant_ended") "grant_ended" else "refused", 0, refusal, null)
        if (!svc.linked) return settle(c, cmd, "link_lost", 0, null, null)
        when (cmd) {
            is PilotCommand.Move -> {
                if (svc.runner.running) return settle(c, cmd, "refused", 0, "busy", null)
                val hold = svc.runner.start(cmd.left, cmd.right, cmd.durationMs)
                current = cmd
                svc.engine?.hold(hold.left, hold.right)
                onActivity("Kairo: ${describe(cmd)}")
                onHold(hold.left to hold.right)
                main.postDelayed(moveTicker, 100)
            }
            is PilotCommand.Look -> {
                val deliver: (ByteArray?) -> Unit = { jpeg -> settle(c, cmd, if (jpeg != null) "done" else "failed", 0, if (jpeg == null) "no_frame" else null, jpeg) }
                if (cmd.camera == "rover") svc.frames.nextFrameAfter(SystemClock.elapsedRealtime(), 2_500, deliver)
                else if (phoneCamera?.invoke(deliver) != true) settle(c, cmd, "refused", 0, "phone_camera_unavailable", null)
            }
            is PilotCommand.Light -> { svc.engine?.setLight(cmd.on); settle(c, cmd, "done", 0, null, null) }
            is PilotCommand.Stop -> {
                svc.runner.interrupt()?.let { svc.engine?.release(); finishMove("done", it.ranMs, "stopped") }
                svc.engine?.stop()
                settle(c, cmd, "done", 0, null, null)
            }
        }
    }

    private val moveTicker = object : Runnable {
        override fun run() {
            when (val a = svc.runner.tick()) {
                is MoveRunner.Action.Hold -> { svc.engine?.hold(a.left, a.right); main.postDelayed(this, 100) }
                is MoveRunner.Action.Release -> { svc.engine?.release(); finishMove("done", a.ranMs, null) }
                null -> {}
            }
        }
    }

    /** Settle Kairo's move with the first rover frame after it has settled (≥ 300 ms after the stop). */
    private fun finishMove(status: String, ranMs: Int, reason: String?) {
        val cmd = current ?: return
        current = null
        main.removeCallbacks(moveTicker)
        onHold(null)
        onActivity(if (svc.grant.active) "Kairo is driving" else null)
        val c = client ?: return
        svc.frames.nextFrameAfter(SystemClock.elapsedRealtime() + 300, 2_500) { jpeg -> settle(c, cmd, status, ranMs, reason, jpeg) }
    }

    private fun settle(c: PilotClient, cmd: PilotCommand, status: String, ranMs: Int, reason: String?, frame: ByteArray?) {
        submit {
            val sid = c.sessionId ?: return@submit
            runCatching { c.settle(PilotWire.result(sid, cmd.requestId, status, ranMs, reason, frame)) }
                .onFailure { Log.w(TAG, "result not delivered: ${it.message}") }
        }
    }

    private fun describe(m: PilotCommand.Move): String = when {
        m.left == m.right && m.left > 0 -> "forward"
        m.left == m.right && m.left < 0 -> "back"
        m.left > m.right -> "turning right"
        m.left < m.right -> "turning left"
        else -> "still"
    } + " ${m.durationMs} ms"

    companion object { private const val TAG = "PilotRelay" }
}
