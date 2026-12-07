package icu.kairo.link

import icu.kairo.link.core.rover.PilotWire
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/** The phone's side of the memory service's rover-pilot routes. Blocking; call off the main thread. */
class PilotClient(private val base: String, private val token: String) {
    class HttpError(val code: Int) : IOException("HTTP $code")

    private val bootId = UUID.randomUUID().toString()
    var sessionId: String? = null; private set

    fun openSession(): String {
        val body = request("POST", "/session", PilotWire.session(bootId), idempotent = true, timeoutMs = 10_000)
        return org.json.JSONObject(body).getString("session_id").also { sessionId = it }
    }

    fun reportGrant(body: String) { request("POST", "/rover-pilot/grant", body, timeoutMs = 10_000) }

    /** Long-poll (up to 20 s on the server); returns the raw body for [PilotWire.parseCommands]. */
    fun poll(grantId: String): String {
        val sid = sessionId ?: throw IOException("no session")
        val q = "session_id=${enc(sid)}&grant_id=${enc(grantId)}&wait_seconds=20"
        return request("GET", "/rover-pilot/commands?$q", null, timeoutMs = 30_000)
    }

    fun settle(body: String) { request("POST", "/rover-pilot/result", body, timeoutMs = 20_000) }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun request(method: String, path: String, body: String?, idempotent: Boolean = false, timeoutMs: Int): String {
        val conn = URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 8_000; conn.readTimeout = timeoutMs
            conn.setRequestProperty("Authorization", "Bearer $token")
            if (idempotent) conn.setRequestProperty("Idempotency-Key", UUID.randomUUID().toString())
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            if (code !in 200..299) throw HttpError(code)
            return conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }
}
