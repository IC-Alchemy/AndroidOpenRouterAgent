package com.example.openrouteragent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Adapter between the SDK's OpenResponses traffic and OpenAI-compatible Chat Completions endpoints (custom providers).
 *
 * - [chatCompletionsRequestBody] rewrites the SDK's Responses request into a streaming Chat Completions request.
 * - The reverse direction (Chat Completions stream chunks into Responses stream events) is added below it.
 *
 * Everything here is defensive: unknown or malformed items are dropped rather than thrown on.
 */

/** A string field, or "" when it is missing or JSON null (optString would return "null"). */
private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key)

private val chatRoles = setOf("user", "assistant", "system", "developer")

/**
 * Rewrites a Responses API request (the shape the SDK sends) into a Chat Completions request.
 *
 * Kept: instructions (as the first system message), input, function tools, tool_choice, temperature, top_p and
 * max_output_tokens (as max_tokens). Dropped: reasoning, include, store, metadata, hosted tools and everything else.
 * The result always streams and always asks for usage.
 */
internal fun chatCompletionsRequestBody(raw: String, upstreamModel: String): String {
    val source = runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
    val body = JSONObject()
    body.put("model", upstreamModel)
    body.put("messages", chatMessages(source))

    val tools = chatTools(source.opt("tools"))
    if (tools.length() > 0) {
        body.put("tools", tools)
        chatToolChoice(source.opt("tool_choice"), tools)?.let { body.put("tool_choice", it) }
    }
    (source.opt("temperature") as? Number)?.let { body.put("temperature", it) }
    (source.opt("top_p") as? Number)?.let { body.put("top_p", it) }
    (source.opt("max_output_tokens") as? Number)?.let { body.put("max_tokens", it) }

    body.put("stream", true)
    body.put("stream_options", JSONObject().put("include_usage", true))
    return body.toString()
}

private fun chatMessages(source: JSONObject): JSONArray {
    val messages = JSONArray()
    source.str("instructions").takeIf(String::isNotBlank)?.let {
        messages.put(JSONObject().put("role", "system").put("content", it))
    }
    when (val input = source.opt("input")) {
        is String -> if (input.isNotBlank()) messages.put(JSONObject().put("role", "user").put("content", input))
        is JSONArray -> {
            // Consecutive function_call items become the tool_calls of a single assistant message.
            var pendingCalls = JSONArray()
            fun flushCalls() {
                if (pendingCalls.length() > 0) {
                    val last = messages.optJSONObject(messages.length() - 1)
                    if (last != null && last.str("role") == "assistant" && !last.has("tool_calls")) {
                        last.put("tool_calls", pendingCalls)
                    } else {
                        messages.put(JSONObject().put("role", "assistant").put("tool_calls", pendingCalls))
                    }
                    pendingCalls = JSONArray()
                }
            }
            for (index in 0 until input.length()) {
                val item = input.opt(index) as? JSONObject ?: continue
                val type = item.str("type").ifEmpty { if (item.has("role")) "message" else "" }
                when (type) {
                    "function_call" -> {
                        val callId = item.str("call_id").ifEmpty { item.str("callId") }
                        val name = item.str("name")
                        if (callId.isNotEmpty() && name.isNotEmpty()) {
                            pendingCalls.put(JSONObject().put("id", callId).put("type", "function")
                                .put("function", JSONObject().put("name", name)
                                    .put("arguments", item.str("arguments").ifEmpty { "{}" })))
                        }
                    }
                    "function_call_output" -> {
                        flushCalls()
                        val callId = item.str("call_id").ifEmpty { item.str("callId") }
                        if (callId.isNotEmpty()) {
                            val output = when (val value = item.opt("output")) {
                                is String -> value
                                null, JSONObject.NULL -> ""
                                else -> value.toString()
                            }
                            messages.put(JSONObject().put("role", "tool").put("tool_call_id", callId)
                                .put("content", output))
                        }
                    }
                    "message" -> {
                        flushCalls()
                        chatMessage(item)?.let(messages::put)
                    }
                    // Reasoning, hosted tool calls and other items have no Chat Completions equivalent.
                    else -> Unit
                }
            }
            flushCalls()
        }
        else -> Unit
    }
    return withoutOrphanedToolMessages(messages)
}

/**
 * Chat Completions rejects a tool message without a preceding tool_calls entry, and a tool_calls entry without a
 * tool reply. Drops both kinds, and any assistant message left with neither content nor tool_calls.
 */
private fun withoutOrphanedToolMessages(messages: JSONArray): JSONArray {
    val emitted = HashSet<String>()
    val replied = HashSet<String>()
    val firstPass = ArrayList<JSONObject>()
    for (index in 0 until messages.length()) {
        val message = messages.optJSONObject(index) ?: continue
        if (message.str("role") == "tool") {
            val id = message.str("tool_call_id")
            if (id !in emitted) continue
            replied.add(id)
        } else {
            val calls = message.optJSONArray("tool_calls")
            if (calls != null) {
                for (c in 0 until calls.length()) calls.optJSONObject(c)?.str("id")?.let { emitted.add(it) }
            }
        }
        firstPass.add(message)
    }
    val out = JSONArray()
    for (message in firstPass) {
        val calls = message.optJSONArray("tool_calls")
        if (message.str("role") == "assistant" && calls != null) {
            val kept = JSONArray()
            for (c in 0 until calls.length()) {
                val call = calls.optJSONObject(c) ?: continue
                if (call.str("id") in replied) kept.put(call)
            }
            message.remove("tool_calls")
            if (kept.length() > 0) {
                message.put("tool_calls", kept)
                if (!message.has("content")) message.put("content", JSONObject.NULL)
            } else if (message.str("content").isEmpty()) {
                continue
            }
        }
        out.put(message)
    }
    return out
}

private fun chatMessage(item: JSONObject): JSONObject? {
    val role = item.str("role").takeIf { it in chatRoles } ?: return null
    val chatRole = if (role == "developer") "system" else role
    val content: Any = when (val raw = item.opt("content")) {
        is String -> raw.takeIf(String::isNotEmpty) ?: return null
        is JSONArray -> {
            val parts = JSONArray()
            var onlyText = true
            for (index in 0 until raw.length()) {
                val part = raw.opt(index) as? JSONObject ?: continue
                when (part.str("type")) {
                    "input_text", "output_text" -> part.str("text").takeIf(String::isNotEmpty)?.let {
                        parts.put(JSONObject().put("type", "text").put("text", it))
                    }
                    "input_image" -> if (chatRole == "user") {
                        val url = part.str("image_url").ifEmpty { part.str("imageUrl") }
                        if (url.isNotEmpty()) {
                            onlyText = false
                            parts.put(JSONObject().put("type", "image_url")
                                .put("image_url", JSONObject().put("url", url)))
                        }
                    }
                    // input_file, refusal and unknown parts are dropped.
                    else -> Unit
                }
            }
            if (parts.length() == 0) return null
            if (onlyText) {
                (0 until parts.length()).joinToString("") { parts.getJSONObject(it).getString("text") }
            } else {
                parts
            }
        }
        else -> return null
    }
    return JSONObject().put("role", chatRole).put("content", content)
}

private fun chatTools(value: Any?): JSONArray {
    val out = JSONArray()
    val list = value as? JSONArray ?: return out
    for (index in 0 until list.length()) {
        val tool = list.opt(index) as? JSONObject ?: continue
        if (tool.str("type") != "function") continue
        val name = tool.str("name")
        if (name.isEmpty()) continue
        val function = JSONObject().put("name", name)
        tool.str("description").takeIf(String::isNotEmpty)?.let { function.put("description", it) }
        function.put("parameters", tool.optJSONObject("parameters")
            ?: JSONObject().put("type", "object").put("properties", JSONObject()))
        out.put(JSONObject().put("type", "function").put("function", function))
    }
    return out
}

private fun chatToolChoice(choice: Any?, tools: JSONArray): Any? = when (choice) {
    is String -> choice.takeIf { it in setOf("auto", "none", "required") }
    is JSONObject -> {
        val name = choice.str("name")
        val known = (0 until tools.length()).any {
            tools.optJSONObject(it)?.optJSONObject("function")?.str("name") == name
        }
        if (choice.str("type") == "function" && known) {
            JSONObject().put("type", "function").put("function", JSONObject().put("name", name))
        } else null
    }
    else -> null
}
