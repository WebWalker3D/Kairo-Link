package icu.kairo.link.core.rover

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** JSON bodies for the memory service's rover-pilot routes (design 2026-12-07). */
object PilotWire {
    /** Valid commands from one poll, stops first, each stamped with when the poll answered. */
    fun parseCommands(body: String, receivedAt: Long): List<Pair<PilotCommand, Long>> {
        val array = runCatching { JSONObject(body).getJSONArray("commands") }.getOrNull() ?: return emptyList()
        return (0 until array.length())
            .mapNotNull { (array.opt(it) as? JSONObject)?.let(PilotCommand::parse) }
            .sortedBy { if (it is PilotCommand.Stop) 0 else 1 }
            .map { it to receivedAt }
    }

    fun grantReport(sessionId: String, grantId: String, mode: GrantMode, active: Boolean, secondsLeft: Int?,
                    lightOn: Boolean, wifi: Boolean, stopReason: String, ip: String?): String = JSONObject()
        .put("session_id", sessionId).put("grant_id", grantId)
        .put("mode", if (mode == GrantMode.WINDOW) "window" else "supervised")
        .put("active", active).put("seconds_left", secondsLeft ?: JSONObject.NULL)
        .put("rover", JSONObject().put("light_on", lightOn).put("wifi", wifi)
            .put("stop_reason", stopReason).put("ip", ip ?: JSONObject.NULL))
        .toString()

    fun result(sessionId: String, requestId: String, status: String, ranMs: Int, reason: String?, frame: ByteArray?): String =
        JSONObject().put("session_id", sessionId).put("request_id", requestId).put("status", status)
            .put("ran_ms", ranMs).put("reason", reason ?: JSONObject.NULL)
            .put("frame_b64", frame?.let { Base64.getEncoder().encodeToString(it) } ?: JSONObject.NULL)
            .toString()

    fun session(bootId: String): String =
        JSONObject().put("boot_id", bootId).put("capabilities", JSONArray().put("rover_pilot")).toString()
}
