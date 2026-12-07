package icu.kairo.link.core.rover

/**
 * Times one of Kairo's moves on the phone's monotonic clock. The relay calls [tick] every
 * 100 ms and forwards each Hold to the drive loop; the first tick at or past the end
 * releases (one STOP), however late it runs, so a stalled thread can't stretch a move.
 */
class MoveRunner(private val now: () -> Long) {
    sealed interface Action {
        data class Hold(val left: Int, val right: Int) : Action
        data class Release(val ranMs: Int) : Action
    }

    private var startedAt = 0L
    private var durationMs = 0
    private var hold: Action.Hold? = null

    val running: Boolean get() = hold != null

    fun start(left: Int, right: Int, durationMs: Int): Action.Hold {
        require(left in -100..100 && right in -100..100 && durationMs in 100..2000)
        startedAt = now(); this.durationMs = durationMs
        return Action.Hold(left, right).also { hold = it }
    }

    fun tick(): Action? {
        val h = hold ?: return null
        return if (now() - startedAt >= durationMs) finish() else h
    }

    fun interrupt(): Action.Release? = if (hold == null) null else finish()

    private fun finish(): Action.Release {
        hold = null
        return Action.Release((now() - startedAt).toInt())
    }
}

/**
 * Who has the rover. Blaine's input (pad, STOP) always wins and takes the rover back;
 * a grant ending or the Bluetooth link dropping cuts any move Kairo has in progress.
 * Each returns the release to send (if a move was running) and the status to report.
 */
class PilotArbiter(private val grant: GrantState, private val runner: MoveRunner) {
    data class Cut(val release: MoveRunner.Action.Release?, val status: String)

    fun onBlaineInput(reason: GrantEnd): Cut? {
        grant.end(reason)
        return runner.interrupt()?.let { Cut(it, "stopped_by_blaine") }
    }

    fun onGrantEnded(): Cut? = runner.interrupt()?.let { Cut(it, "grant_ended") }

    fun onLinkLost(): Cut? {
        grant.bleLost()
        return runner.interrupt()?.let { Cut(it, "link_lost") }
    }
}
