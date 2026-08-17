package app.fusemind.wearos.ancs

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Classifier.kt — assigns H/M/L priority to a notification (P2-003).
 *
 * Follows golden rule #4 (LLM-first with a deterministic fallback): try the
 * FuseMind agent's `/classify`, and on **any** failure — offline watch, agent
 * down, timeout, malformed reply — fall back to a local heuristic.
 *
 * Two design rules that matter more than the classification itself:
 *
 * 1. **Never block rendering.** The notification is stored and shown at the
 *    heuristic priority immediately; if the agent answers, the priority is
 *    upgraded in place. A watch that waits on a network call before showing a
 *    text message is a worse product than one that guesses.
 * 2. **Send the minimum.** Only the app identifier and title go to the agent —
 *    never the message body. Bodies carry OTPs and bank details; see the hard
 *    rule in docs/issues/phase-2-notifications.md.
 *
 * Apache-2.0 © FuseMind contributors
 */
object Classifier {

    private const val tag = "FuseMindAncs"

    /**
     * Agent endpoint. Empty by default: with no agent configured the heuristic
     * is used and nothing leaves the watch. Set at runtime via [configure].
     */
    @Volatile private var agentUrl: String = ""

    private const val CONNECT_TIMEOUT_MS = 2_000
    private const val READ_TIMEOUT_MS = 3_000

    /** Single background thread — classification is never on a GATT or UI thread. */
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ancs-classifier").apply { isDaemon = true }
    }

    fun configure(baseUrl: String) {
        agentUrl = baseUrl.trimEnd('/')
        Log.i(tag, "classifier agent ${if (agentUrl.isEmpty()) "disabled" else "configured"}")
    }

    /**
     * Classify [item], updating the store when a verdict is available.
     *
     * Returns immediately. The heuristic result is applied synchronously so the
     * UI always has something sensible; the agent result, if any, overwrites it.
     */
    fun classify(item: NotificationStore.Item) {
        val heuristic = heuristicPriority(item)
        NotificationStore.setPriority(item.uid, heuristic)

        val url = agentUrl
        if (url.isEmpty()) return

        executor.execute {
            val remote = runCatching { askAgent(url, item) }.getOrNull()
            if (remote != null && remote != heuristic) {
                Log.i(tag, "agent reclassified uid=${item.uid} $heuristic -> $remote")
                NotificationStore.setPriority(item.uid, remote)
            }
        }
    }

    // ---- Deterministic fallback --------------------------------------------

    /**
     * Local heuristic. Deliberately simple and explainable — it is the path that
     * runs whenever the watch is offline, which on a watch is often.
     */
    fun heuristicPriority(item: NotificationStore.Item): NotificationStore.Priority {
        val category = item.category
        val app = item.appIdentifier.orEmpty().lowercase()
        val title = item.title.orEmpty().lowercase()

        // People and time-critical events beat everything.
        if (category == "IncomingCall" || category == "MissedCall") {
            return NotificationStore.Priority.HIGH
        }
        if (category == "Social" || category == "Schedule" || category == "Voicemail") {
            return NotificationStore.Priority.HIGH
        }
        // Security codes matter even though they look like marketing spam.
        if (SECURITY_HINTS.any { it in title }) return NotificationStore.Priority.HIGH

        // Bulk senders and promotional noise sink.
        if (PROMO_HINTS.any { it in title }) return NotificationStore.Priority.LOW
        if (category == "News" || category == "Entertainment") {
            return NotificationStore.Priority.LOW
        }
        if (app.contains("amazon") || app.contains("footlocker") || app.contains("lenskart")) {
            return NotificationStore.Priority.LOW
        }

        return NotificationStore.Priority.MEDIUM
    }

    private val SECURITY_HINTS = listOf("code", "otp", "verification", "sign-in", "2fa")
    private val PROMO_HINTS = listOf("sale", "deal", "% off", "offer", "shop", "save big")

    // ---- Agent path ---------------------------------------------------------

    /**
     * POST {app, title, category} to the agent and read back a priority.
     * Body is never sent. Any failure returns null so the caller keeps the
     * heuristic verdict.
     */
    private fun askAgent(baseUrl: String, item: NotificationStore.Item): NotificationStore.Priority? {
        val payload = JSONObject().apply {
            put("appName", item.displayApp)
            put("title", item.title.orEmpty())
            put("category", item.category)
            // Intentionally NO "body"/"message" field.
        }.toString()

        val connection = (URL("$baseUrl/classify").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }

        return try {
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (connection.responseCode !in 200..299) {
                Log.w(tag, "agent returned HTTP ${connection.responseCode}; keeping heuristic")
                return null
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            parsePriority(body)
        } catch (e: Exception) {
            // Offline is the normal case on a watch, not an exception worth noise.
            Log.d(tag, "agent unreachable (${e.javaClass.simpleName}); keeping heuristic")
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun parsePriority(body: String): NotificationStore.Priority? = try {
        when (JSONObject(body).optString("aiPriority").uppercase()) {
            "H", "HIGH" -> NotificationStore.Priority.HIGH
            "M", "MEDIUM" -> NotificationStore.Priority.MEDIUM
            "L", "LOW" -> NotificationStore.Priority.LOW
            else -> null
        }
    } catch (e: Exception) {
        Log.w(tag, "malformed agent reply; keeping heuristic")
        null
    }
}
