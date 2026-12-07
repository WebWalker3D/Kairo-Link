package icu.kairo.link.core.rover

import org.json.JSONObject
import java.security.SecureRandom

/**
 * Kairo's rover commands as the phone receives them (design 2026-12-07, Kairo explores
 * with the rover). The server already bounds every command; the phone checks again here
 * and in [admit] before anything reaches the rover.
 */
sealed interface PilotCommand {
    val requestId: String
    val grantId: String
    val ttlMs: Long

    data class Move(override val requestId: String, override val grantId: String, override val ttlMs: Long,
                    val left: Int, val right: Int, val durationMs: Int) : PilotCommand
    data class Look(override val requestId: String, override val grantId: String, override val ttlMs: Long,
                    val camera: String) : PilotCommand
    data class Light(override val requestId: String, override val grantId: String, override val ttlMs: Long,
                     val on: Boolean) : PilotCommand
    data class Stop(override val requestId: String, override val grantId: String, override val ttlMs: Long) : PilotCommand

    companion object {
        private val GRANT_ID = Regex("^[0-9a-f]{32}$")

        /** Null when malformed or out of bounds; such a command is never executed. */
        fun parse(o: JSONObject): PilotCommand? = runCatching {
            val requestId = o.get("request_id") as? String ?: return null
            val grantId = o.get("grant_id") as? String ?: return null
            val ttl = (o.get("ttl_ms") as? Number)?.takeIf { it is Int || it is Long }?.toLong() ?: return null
            if (requestId.isEmpty() || requestId.length > 64 || !GRANT_ID.matches(grantId) || ttl < 0) return null
            val args = o.getJSONObject("args")
            fun int(key: String, range: IntRange): Int? = (args.opt(key) as? Int)?.takeIf { it in range }
            when (o.get("kind")) {
                "move" -> {
                    if (args.length() != 3) return null
                    Move(requestId, grantId, ttl, int("left", -100..100) ?: return null,
                         int("right", -100..100) ?: return null, int("duration_ms", 100..2000) ?: return null)
                }
                "look" -> (args.opt("camera") as? String)?.takeIf { args.length() == 1 && it in setOf("rover", "phone") }
                    ?.let { Look(requestId, grantId, ttl, it) }
                "light" -> (args.opt("on") as? Boolean)?.takeIf { args.length() == 1 }?.let { Light(requestId, grantId, ttl, it) }
                "stop" -> if (args.length() == 0) Stop(requestId, grantId, ttl) else null
                else -> null
            }
        }.getOrNull()
    }
}

enum class GrantMode { SUPERVISED, WINDOW }

enum class GrantEnd { TOGGLE_OFF, LEFT_SCREEN, PAD_TOUCH, STOP_PRESSED, BLE_LOST, EXPIRED, END_NOW }

/**
 * Blaine's handover of the rover to Kairo; the phone is its source of truth. A: supervised
 * on the drive screen (any Bluetooth loss ends it). B: a 15/30/60-minute window that
 * survives Bluetooth gaps under 10 s. Ending is final; a new handover is a new grant id.
 */
class GrantState(private val now: () -> Long, private val newId: () -> String = ::randomGrantId) {
    var grantId: String? = null; private set
    var mode: GrantMode? = null; private set
    var endedBy: GrantEnd? = null; private set
    private var expiresAt = 0L
    private var bleLostAt: Long? = null

    fun startSupervised(): String = start(GrantMode.SUPERVISED, 0L)

    fun startWindow(minutes: Int): String {
        require(minutes in setOf(15, 30, 60)) { "a window is 15, 30 or 60 minutes" }
        return start(GrantMode.WINDOW, now() + minutes * 60_000L)
    }

    private fun start(m: GrantMode, expires: Long): String {
        val id = newId()
        grantId = id; mode = m; endedBy = null; expiresAt = expires; bleLostAt = null
        return id
    }

    fun end(reason: GrantEnd) {
        if (grantId != null && endedBy == null) endedBy = reason
    }

    fun bleLost() {
        if (mode == GrantMode.SUPERVISED) end(GrantEnd.BLE_LOST)
        else if (bleLostAt == null) bleLostAt = now()
    }

    fun bleBack() { bleLostAt = null }

    fun tick() {
        if (grantId == null || endedBy != null) return
        val t = now()
        if (mode == GrantMode.WINDOW && t >= expiresAt) end(GrantEnd.EXPIRED)
        bleLostAt?.let { if (t - it >= 10_000L) end(GrantEnd.BLE_LOST) }
    }

    val active: Boolean get() { tick(); return grantId != null && endedBy == null }

    val secondsLeft: Int? get() {
        if (!active || mode != GrantMode.WINDOW) return null
        return ((expiresAt - now() + 999) / 1000).toInt()
    }
}

/** Null when [cmd] may run now; otherwise the refusal reason the phone reports. */
fun admit(cmd: PilotCommand, receivedAtMs: Long, nowMs: Long, grant: GrantState): String? = when {
    !grant.active -> "grant_ended"
    cmd.grantId != grant.grantId -> "wrong_grant"
    cmd !is PilotCommand.Stop && nowMs - receivedAtMs >= cmd.ttlMs -> "expired"
    else -> null
}

private val random = SecureRandom()

fun randomGrantId(): String = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
