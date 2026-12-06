package com.example.openrouteragent

import org.json.JSONObject
import java.io.File

/**
 * A short local record of webhook calls: when, which tool, which host, the names of the parameters (never their
 * values), the status, bytes and latency. Only those fields are kept, whatever the runtime sends, and the file keeps
 * the most recent [MAX_LINES] calls. It never leaves the device.
 */
internal class WebhookAuditLog(private val file: File) {
    @Synchronized
    fun append(record: JSONObject) {
        val clean = JSONObject()
        clean.put("at", record.optString("at").take(40))
        clean.put("tool", record.optString("tool").take(64))
        clean.put("host", record.optString("host").take(255))
        val names = record.optJSONArray("params")
        clean.put("params", org.json.JSONArray((0 until (names?.length() ?: 0)).take(24)
            .map { names!!.optString(it).take(64) }))
        clean.put("status", record.optInt("status", 0))
        clean.put("bytes", record.optLong("bytes", 0))
        clean.put("latencyMs", record.optLong("latencyMs", 0))
        record.optString("failure").takeIf { it.isNotEmpty() }?.let { clean.put("failure", it.take(24)) }
        runCatching {
            file.parentFile?.mkdirs()
            val lines = (if (file.exists()) file.readLines() else emptyList()) + clean.toString()
            file.writeText(lines.takeLast(MAX_LINES).joinToString("\n") + "\n")
        }
    }

    /** The most recent calls, newest first, optionally only those of one tool. */
    @Synchronized
    fun recent(tool: String? = null, limit: Int = 5): List<JSONObject> = runCatching {
        file.readLines().asReversed().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .filter { tool == null || it.optString("tool") == tool }.take(limit)
    }.getOrDefault(emptyList())

    companion object {
        const val MAX_LINES = 500
    }
}

/** One line for the editor: "12:04 · 200 · 1.2 KB · 340 ms", or the failure kind. */
internal fun WebhookAuditLog.describe(record: JSONObject): String {
    val outcome = record.optString("failure").ifEmpty { record.optInt("status").toString() }
    return listOf(record.optString("at").substringAfter('T').take(5), outcome,
        "${record.optLong("bytes") / 1000.0} KB".replace(".0 KB", " KB"), "${record.optLong("latencyMs")} ms")
        .joinToString(" · ")
}
