package icu.kairo.link.core.rover

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoveRunnerTest {
    private var now = 5_000L
    private val runner = MoveRunner { now }

    @Test fun releases_after_duration() {
        assertEquals(MoveRunner.Action.Hold(40, -40), runner.start(40, -40, 500))
        assertTrue(runner.running)
        repeat(4) { now += 100; assertEquals(MoveRunner.Action.Hold(40, -40), runner.tick()) }
        now += 100
        val release = runner.tick() as MoveRunner.Action.Release
        assertTrue(release.ranMs in 500..600)
        assertFalse(runner.running)
    }

    @Test fun interrupt_releases_once_with_elapsed() {
        runner.start(10, 10, 2000)
        now += 250
        assertEquals(MoveRunner.Action.Release(250), runner.interrupt())
        assertNull(runner.interrupt())
    }

    @Test fun zero_ticks_after_release() {
        runner.start(10, 10, 100)
        now += 100
        assertTrue(runner.tick() is MoveRunner.Action.Release)
        now += 100
        assertNull(runner.tick())
        assertNull(runner.tick())
    }

    @Test fun late_tick_never_extends_a_move() {
        runner.start(60, 60, 300)
        now += 5_000 // the main thread stalled; the move must end now, not run on
        assertEquals(MoveRunner.Action.Release(5_000), runner.tick())
    }

    @Test fun blaine_input_mid_move_releases_and_ends_supervised_grant() {
        val grant = GrantState(now = { now })
        grant.startSupervised()
        val arbiter = PilotArbiter(grant, runner)
        runner.start(40, 40, 2000)
        now += 300
        val cut = arbiter.onBlaineInput(GrantEnd.PAD_TOUCH)!!
        assertEquals(MoveRunner.Action.Release(300), cut.release)
        assertEquals("stopped_by_blaine", cut.status)
        assertEquals(GrantEnd.PAD_TOUCH, grant.endedBy)
        assertFalse(grant.active)
        assertNull(runner.tick())
    }

    @Test fun blaine_input_takes_back_a_window_too() {
        val grant = GrantState(now = { now })
        grant.startWindow(15)
        val arbiter = PilotArbiter(grant, runner)
        assertNull(arbiter.onBlaineInput(GrantEnd.STOP_PRESSED)) // nothing was moving
        assertEquals(GrantEnd.STOP_PRESSED, grant.endedBy)
    }

    @Test fun grant_end_and_link_loss_cut_a_move_with_their_status() {
        val grant = GrantState(now = { now })
        grant.startWindow(15)
        val arbiter = PilotArbiter(grant, runner)
        runner.start(40, 40, 2000)
        now += 100
        assertEquals("link_lost", arbiter.onLinkLost()!!.status)
        assertTrue(grant.active) // a window survives a short gap
        runner.start(40, 40, 2000)
        grant.end(GrantEnd.END_NOW)
        assertEquals("grant_ended", arbiter.onGrantEnded()!!.status)
    }
}
