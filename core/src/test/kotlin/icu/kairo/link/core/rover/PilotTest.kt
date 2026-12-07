package icu.kairo.link.core.rover

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PilotTest {
    private val gid = "0123456789abcdef0123456789abcdef"
    private var now = 1_000_000L
    private fun grant() = GrantState(now = { now })

    private fun cmd(kind: String, args: String, grantId: String = gid, ttl: Long = 3000) = JSONObject(
        """{"request_id":"r1","grant_id":"$grantId","kind":"$kind","args":$args,"ttl_ms":$ttl}""")

    @Test fun parse_accepts_bounds() {
        val m = PilotCommand.parse(cmd("move", """{"left":-100,"right":100,"duration_ms":2000}""")) as PilotCommand.Move
        assertEquals(-100, m.left); assertEquals(100, m.right); assertEquals(2000, m.durationMs)
        assertEquals("r1", m.requestId); assertEquals(gid, m.grantId); assertEquals(3000L, m.ttlMs)
        assertEquals(100, (PilotCommand.parse(cmd("move", """{"left":0,"right":0,"duration_ms":100}""")) as PilotCommand.Move).durationMs)
        assertEquals("phone", (PilotCommand.parse(cmd("look", """{"camera":"phone"}""")) as PilotCommand.Look).camera)
        assertTrue((PilotCommand.parse(cmd("light", """{"on":true}""")) as PilotCommand.Light).on)
        assertTrue(PilotCommand.parse(cmd("stop", "{}", ttl = 0)) is PilotCommand.Stop)
    }

    @Test fun parse_rejects_out_of_bounds_move() {
        for (args in listOf("""{"left":101,"right":0,"duration_ms":500}""", """{"left":0,"right":-101,"duration_ms":500}""",
                            """{"left":0,"right":0,"duration_ms":99}""", """{"left":0,"right":0,"duration_ms":2001}""",
                            """{"left":1.5,"right":0,"duration_ms":500}""", """{"left":true,"right":0,"duration_ms":500}""",
                            """{"left":0,"right":0}"""))
            assertNull(args, PilotCommand.parse(cmd("move", args)))
    }

    @Test fun parse_rejects_malformed() {
        assertNull(PilotCommand.parse(cmd("drive", "{}")))
        assertNull(PilotCommand.parse(cmd("look", """{"camera":"front"}""")))
        assertNull(PilotCommand.parse(cmd("light", """{"on":1}""")))
        assertNull(PilotCommand.parse(cmd("stop", "{}", grantId = "nothex")))
        assertNull(PilotCommand.parse(cmd("move", """{"left":0,"right":0,"duration_ms":500}""", ttl = -1)))
        assertNull(PilotCommand.parse(JSONObject("""{"grant_id":"$gid","kind":"stop","args":{},"ttl_ms":0}""")))
    }

    @Test fun new_grant_has_new_id() {
        val g = grant()
        val a = g.startSupervised()
        assertTrue(Regex("^[0-9a-f]{32}$").matches(a))
        val b = g.startSupervised()
        assertNotEquals(a, b); assertEquals(b, g.grantId); assertTrue(g.active)
    }

    @Test fun command_for_other_grant_is_refused() {
        val g = grant(); g.startSupervised()
        val c = PilotCommand.parse(cmd("move", """{"left":1,"right":1,"duration_ms":100}"""))!!
        assertEquals("wrong_grant", admit(c, now, now, g))
    }

    @Test fun late_command_is_refused_by_receipt_clock() {
        val g = grant(); val id = g.startSupervised()
        val c = PilotCommand.parse(cmd("move", """{"left":1,"right":1,"duration_ms":100}""", grantId = id))!!
        assertNull(admit(c, now, now + 2999, g))
        assertEquals("expired", admit(c, now, now + 3001, g))
    }

    @Test fun stop_ignores_ttl_but_not_grant() {
        val g = grant(); val id = g.startSupervised()
        val stop = PilotCommand.parse(cmd("stop", "{}", grantId = id, ttl = 0))!!
        assertNull(admit(stop, now, now + 60_000, g))
        g.end(GrantEnd.TOGGLE_OFF)
        assertEquals("grant_ended", admit(stop, now, now, g))
    }

    @Test fun supervised_grant_ends_on_ble_loss_immediately() {
        val g = grant(); g.startSupervised()
        g.bleLost()
        assertFalse(g.active); assertEquals(GrantEnd.BLE_LOST, g.endedBy)
    }

    @Test fun window_grant_survives_ble_loss_under_10s_and_ends_after() {
        val g = grant(); g.startWindow(15)
        g.bleLost(); now += 9_000
        assertTrue(g.active)
        g.bleBack(); now += 9_000
        assertTrue(g.active)
        g.bleLost(); now += 10_001
        assertFalse(g.active); assertEquals(GrantEnd.BLE_LOST, g.endedBy)
    }

    @Test fun window_expires_at_minutes() {
        val g = grant(); g.startWindow(30)
        assertEquals(1800, g.secondsLeft)
        now += 29 * 60_000L + 59_500
        assertTrue(g.active); assertEquals(1, g.secondsLeft)
        now += 600
        assertFalse(g.active); assertEquals(GrantEnd.EXPIRED, g.endedBy); assertNull(g.secondsLeft)
    }

    @Test(expected = IllegalArgumentException::class) fun window_minutes_must_be_15_30_60() { grant().startWindow(45) }

    @Test fun end_is_recorded_once_and_supervised_has_no_seconds_left() {
        val g = grant(); g.startSupervised()
        assertNull(g.secondsLeft); assertEquals(GrantMode.SUPERVISED, g.mode)
        g.end(GrantEnd.PAD_TOUCH); g.end(GrantEnd.STOP_PRESSED)
        assertEquals(GrantEnd.PAD_TOUCH, g.endedBy); assertFalse(g.active)
    }
}
