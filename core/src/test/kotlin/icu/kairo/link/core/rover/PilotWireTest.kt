package icu.kairo.link.core.rover

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PilotWireTest {
    private val gid = "0123456789abcdef0123456789abcdef"

    @Test fun parses_wire_commands_and_skips_malformed() {
        val body = """{"commands":[
            {"request_id":"a","grant_id":"$gid","kind":"move","args":{"left":40,"right":40,"duration_ms":800},"ttl_ms":2900},
            {"request_id":"b","grant_id":"$gid","kind":"move","args":{"left":400,"right":40,"duration_ms":800},"ttl_ms":2900},
            "junk",
            {"request_id":"c","grant_id":"$gid","kind":"light","args":{"on":false},"ttl_ms":2500}]}"""
        val cmds = PilotWire.parseCommands(body, receivedAt = 42L)
        assertEquals(listOf("a", "c"), cmds.map { it.first.requestId })
        assertTrue(cmds.all { it.second == 42L })
    }

    @Test fun stop_sorted_first() {
        val body = """{"commands":[
            {"request_id":"m","grant_id":"$gid","kind":"move","args":{"left":1,"right":1,"duration_ms":100},"ttl_ms":3000},
            {"request_id":"s","grant_id":"$gid","kind":"stop","args":{},"ttl_ms":0}]}"""
        assertEquals(listOf("s", "m"), PilotWire.parseCommands(body, 0L).map { it.first.requestId })
    }

    @Test fun malformed_body_is_empty() {
        assertEquals(emptyList<Any>(), PilotWire.parseCommands("not json", 0L))
        assertEquals(emptyList<Any>(), PilotWire.parseCommands("""{"commands":7}""", 0L))
    }

    @Test fun grant_report_and_result_bodies() {
        val g = JSONObject(PilotWire.grantReport("s1", gid, GrantMode.WINDOW, true, 1800,
            lightOn = true, wifi = true, stopReason = "deadman", ip = "10.0.0.133"))
        assertEquals("window", g.getString("mode")); assertEquals(1800, g.getInt("seconds_left"))
        assertEquals("deadman", g.getJSONObject("rover").getString("stop_reason"))
        val sup = JSONObject(PilotWire.grantReport("s1", gid, GrantMode.SUPERVISED, false, null, false, false, "none", null))
        assertTrue(sup.isNull("seconds_left")); assertTrue(sup.getJSONObject("rover").isNull("ip"))
        val r = JSONObject(PilotWire.result("s1", "r1", "done", 812, null, byteArrayOf(-1, -40, 1)))
        assertEquals("/9gB", r.getString("frame_b64")); assertTrue(r.isNull("reason"))
        assertTrue(JSONObject(PilotWire.result("s1", "r1", "refused", 0, "expired", null)).isNull("frame_b64"))
    }

    @Test fun pilot_url_must_be_https_or_a_private_lan_address() {
        assertTrue(PilotWire.safePilotUrl("https://connect.kairo.icu/memory/v1/sensory"))
        assertTrue(PilotWire.safePilotUrl("http://10.0.0.132:8765/v1/sensory"))
        assertTrue(PilotWire.safePilotUrl("http://192.168.1.5:8765/x"))
        assertTrue(PilotWire.safePilotUrl("http://172.20.0.2/x"))
        for (bad in listOf("http://evil.example/x", "http://8.8.8.8/x", "http://172.40.0.2/x", "ftp://10.0.0.1/x",
                "http://10.0.0.1.evil.example/x", "http://user@evil.example/x", "not a url", "")) {
            assertEquals(bad, false, PilotWire.safePilotUrl(bad))
        }
    }
}
