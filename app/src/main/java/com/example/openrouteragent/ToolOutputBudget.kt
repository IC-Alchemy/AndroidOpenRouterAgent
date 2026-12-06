package com.example.openrouteragent

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Request-side protection for replayable client tool results. Never rewrites calls,
 * user/assistant text, signed hosted items or images. Archive before replacing. */
internal class ToolOutputBudget(
    private val ingestCap: Int = 8_000,
    private val graceTokens: Int = 12_000,
    private val clearAbove: Int = 300,
) {
    init { require(ingestCap >= 512 && graceTokens >= 0 && clearAbove >= 0) }
    data class Prepared(val body: String, val capped: Int, val cleared: Int)
    private data class Result(val index: Int, val field: String, val id: String, val tool: String, val text: String)
    private data class Pairing(val results: List<Result>, val pendingFrom: Int)
    private val archived = mutableSetOf<String>()
    private val ingestedEnvelopes = mutableMapOf<String, String>()

    private fun id(item: JSONObject, vararg fields: String): String =
        fields.asSequence().map { item.optString(it) }.firstOrNull { it.isNotBlank() }.orEmpty()

    private fun pairing(items: JSONArray): Pairing {
        val calls = mutableMapOf<String, String>()
        val pending = mutableMapOf<String, Int>()
        val results = mutableListOf<Result>()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            fun call(callId: String, name: String) {
                if (callId.isNotBlank()) {
                    calls[callId] = name
                    pending[callId] = index
                }
            }
            when {
                item.optString("type") == "function_call" ->
                    call(id(item, "call_id", "callId"), item.optString("name"))
                item.optString("role") == "assistant" -> {
                    val group = item.optJSONArray("tool_calls") ?: continue
                    for (n in 0 until group.length()) {
                        val entry = group.optJSONObject(n) ?: continue
                        call(entry.optString("id"), entry.optJSONObject("function")?.optString("name").orEmpty())
                    }
                }
                item.optString("type") == "function_call_output" || item.optString("role") == "tool" -> {
                    val response = item.optString("type") == "function_call_output"
                    val callId = id(item, "call_id", "callId", "tool_call_id")
                    val tool = calls[callId] ?: continue
                    pending.remove(callId)
                    val field = if (response) "output" else "content"
                    val text = item.opt(field) as? String ?: continue
                    results += Result(index, field, callId, tool, text)
                }
            }
        }
        return Pairing(results, pending.values.minOrNull() ?: items.length())
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private suspend fun archive(result: Result, save: suspend (String, String) -> Unit): String {
        val tool = result.tool.replace(Regex("[^A-Za-z0-9_-]"), "_").take(40).ifBlank { "tool" }
        val path = ".tool-output/$tool-" + digest(result.id).take(24) + "-" + digest(result.text) + ".txt"
        if (path !in archived) {
            save(path, result.text)
            archived.add(path)
        }
        return path
    }

    private fun fit(text: String, tokens: Int, tail: Boolean): String {
        if (estimateTextTokens(text) <= tokens) return text
        var low = 0
        var high = text.length
        while (low < high) {
            val mid = low + (high - low + 1) / 2
            val candidate = if (tail) text.takeLast(mid) else text.take(mid)
            if (estimateTextTokens(candidate) <= tokens) low = mid else high = mid - 1
        }
        return if (tail) text.takeLast(low) else text.take(low)
    }

    private fun preview(text: String, path: String, budget: Int = ingestCap): String {
        val lines = text.split('\n')
        val head = fit(lines.take(20).joinToString("\n"), (budget - 256).coerceAtLeast(0) / 2, false)
        val tail = fit(lines.takeLast(20).joinToString("\n"), (budget - 256).coerceAtLeast(0) / 2, true)
        val omitted = (estimateTextTokens(text) - estimateTextTokens(head) - estimateTextTokens(tail)).coerceAtLeast(0)
        return "$head\n...\n$tail\n[output truncated: approximately $omitted tokens omitted. " +
            "Full output saved to $path. Use read_project_file with offset=1, limit=2000 for character pages; " +
            "follow nextOffset to recover more.]"
    }

    /**
     * Bound Android read-only tool replies before they enter the SDK. Keep the
     * reply an object. Mutation receipts are excluded: a storage failure must not
     * turn a successful mutation into a tool error that could cause a retry.
     */
    suspend fun ingestAppResult(
        tool: String,
        requestId: String,
        value: JSONObject,
        save: suspend (String, String) -> Unit,
    ): JSONObject {
        if (tool !in readOnlyAppTools) return value
        val text = value.toString()
        if (estimateTextTokens(JSONObject.quote(text)) <= ingestCap) return value
        val path = archive(Result(0, "output", requestId, tool, text), save)
        // Account for JSON escaping in both the tool result and its serialized
        // request representation. The pointer stays outside the shortened preview.
        var previewBudget = ingestCap
        var sample = preview(text, path)
        val envelope = JSONObject().put("contextArchive", path).put("truncated", true)
            .put("originalEstimatedTokens", estimateTextTokens(text))
            .put("notice", "Full output archived. Read with read_project_file, offset=1, limit=2000; follow nextOffset.")
            .put("preview", sample)
        while (estimateTextTokens(JSONObject.quote(envelope.toString())) > ingestCap && previewBudget > 256) {
            previewBudget = (previewBudget * 0.75).toInt().coerceAtLeast(256)
            sample = preview(text, path, previewBudget)
            envelope.put("preview", sample)
        }
        check(estimateTextTokens(JSONObject.quote(envelope.toString())) <= ingestCap)
        ingestedEnvelopes[path] = digest(envelope.toString())
        return envelope
    }

    private val readOnlyAppTools = setOf("list_project_files", "read_project_file",
        "github_list_files", "github_read_files", "read_document", "memory_search")

    // Only recognize archive pointers written by this guard in this run.
    // An arbitrary tool result can contain misleading JSON and must be archived normally.
    private fun existingArchive(text: String): String? =
        runCatching { JSONObject(text).optString("contextArchive") }.getOrNull()?.takeIf { ingestedEnvelopes[it] == digest(text) }

    /** Keeps item positions and identifiers. Distillation protects the newest grace
     * zone and unfinished parallel tool groups. Archive failure aborts preparation. */
    suspend fun prepare(
        body: String,
        window: Int?,
        output: Int?,
        save: suspend (String, String) -> Unit,
    ): Prepared {
        val root = JSONObject(body)
        var capped = 0
        var cleared = 0
        val histories = listOfNotNull(root.optJSONArray("input"), root.optJSONArray("messages"))
        for (items in histories) {
            val pairs = pairing(items)
            val paths = mutableMapOf<Int, String>()
            for (result in pairs.results) {
                if (estimateTextTokens(JSONObject.quote(result.text)) <= ingestCap) continue
                val path = archive(result, save)
                paths[result.index] = path
                var budget = ingestCap
                var sample = preview(result.text, path, budget)
                while (estimateTextTokens(JSONObject.quote(sample)) > ingestCap && budget > 256) {
                    budget = (budget * 0.75).toInt().coerceAtLeast(256)
                    sample = preview(result.text, path, budget)
                }
                check(estimateTextTokens(JSONObject.quote(sample)) <= ingestCap)
                items.getJSONObject(result.index).put(result.field, sample)
                capped++
            }
            val snapshot = measureContext(root.toString(), window, output)
            if (snapshot.promptTokens < snapshot.budget.warnAt) continue
            var kept = 0L
            var graceStart = items.length()
            for (index in items.length() - 1 downTo 0) {
                if (kept >= graceTokens) break
                kept += estimateTextTokens(items.get(index).toString())
                graceStart = index
            }
            val protectedFrom = minOf(graceStart, pairs.pendingFrom)
            for (result in pairs.results) {
                if (result.index >= protectedFrom) continue
                val item = items.getJSONObject(result.index)
                val live = item.getString(result.field)
                if (estimateTextTokens(live) <= clearAbove) continue
                val path = paths[result.index] ?: existingArchive(result.text) ?: archive(result, save)
                val stub = "[tool result cleared to free context: " + result.tool.take(80).ifBlank { "tool" } +
                    ", approximately " + estimateTextTokens(result.text) + " tokens. Original result saved to $path. " +
                    "Use read_project_file with offset=1, limit=2000; follow nextOffset.]"
                if (estimateTextTokens(stub) >= estimateTextTokens(live)) continue
                item.put(result.field, stub)
                cleared++
            }
        }
        return Prepared(if (capped + cleared == 0) body else root.toString(), capped, cleared)
    }
}
