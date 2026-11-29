package com.example.openrouteragent

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Adapter between the SDK's OpenResponses traffic and OpenAI-compatible Chat Completions endpoints (custom providers).
 *
 * - [chatCompletionsRequestBody] rewrites the SDK's Responses request into a streaming Chat Completions request.
 * - [ChatStreamTranslator] turns the provider's Chat Completions stream back into Responses stream events.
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
internal fun chatCompletionsRequestBody(raw: String, upstreamModel: String): String =
    chatCompletionsRequestBody(runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject(), upstreamModel)

internal fun customProviderRequestBody(raw: String, providerId: String): String {
    val source = runCatching { JSONObject(raw) }.getOrNull() ?: throw IOException("The model request is invalid.")
    val (requestedProvider, model) = customModelParts(source.str("model"))
        ?: throw IOException("Choose a model from the selected provider.")
    if (requestedProvider != providerId) throw IOException("Choose a model from the selected provider.")
    return chatCompletionsRequestBody(source, model)
}

private fun chatCompletionsRequestBody(source: JSONObject, upstreamModel: String): String {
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

/** A string field, or "" when it is missing or not a string. */
private fun JSONObject.text(key: String): String = opt(key) as? String ?: ""

/**
 * Turns a Chat Completions SSE stream (`data: {chunk}` lines) into the OpenResponses stream events the SDK parses
 * (`event: <type>\ndata: {json}\n\n`).
 *
 * The SDK drops any event that does not match its schema, so every response snapshot carries the full set of
 * required response fields and every text event carries `logprobs`. Item IDs come from [responseId], so they stay
 * unique across the turns of a run.
 *
 * - Partial lines are buffered across [feed] calls (also split UTF-8 and `\r\n`); comments and malformed lines are
 *   skipped. Nothing here throws.
 * - `delta.content` becomes a message item, `delta.reasoning_content` (or `delta.reasoning`) a reasoning item, and
 *   each `delta.tool_calls[index]` a function_call item. A call is announced once its name is known.
 * - `data: [DONE]` or [finish] ends the response: `finish_reason` `length` or `content_filter` gives
 *   `response.incomplete`, anything else `response.completed`. An `error` object gives `response.failed`.
 * - A reply that is a single Chat Completions JSON body instead of a stream is translated at [finish].
 */
internal class ChatStreamTranslator(
    private val model: String = "",
    private val responseId: String = "resp_" + java.util.UUID.randomUUID().toString().replace("-", ""),
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
    private val redactError: (String) -> String = { it },
) {
    /** The provider's own cost for this reply (`usage.cost`), when it sends one. */
    var charge: Double? = null
        private set
    var isFinished: Boolean = false
        private set

    private enum class Kind { Reasoning, Message, Call }

    private class Item(val kind: Kind, val id: String) {
        val text = StringBuilder()
        var outputIndex = -1
        var providerId = ""
        var callId = ""
        var name = ""
        var done = false
        var status = "in_progress"
    }

    private val tag = responseId.removePrefix("resp_")
    private val line = java.io.ByteArrayOutputStream()
    private var lineTooLong = false
    private var skipLf = false
    /** The raw body until the first `data:` line, for providers that ignore `stream: true`. */
    private var rawBody: java.io.ByteArrayOutputStream? = java.io.ByteArrayOutputStream()
    private var sawData = false
    private var eventName = ""
    private var started = false
    private var sequence = 0
    private var nextId = 0
    private var createdAt = 0L
    private var upstreamModel = ""
    private var finishReason = ""
    private var usage: JSONObject? = null
    private val items = ArrayList<Item>()
    private var reasoning: Item? = null
    private var message: Item? = null
    private val calls = LinkedHashMap<Int, Item>()
    private var out = ArrayList<ByteArray>()

    fun feed(bytes: ByteArray, count: Int): List<ByteArray> {
        out = ArrayList()
        if (isFinished) return out
        val end = count.coerceIn(0, bytes.size)
        rawBody?.let { raw ->
            if (raw.size() + end <= MAX_RAW_BODY) raw.write(bytes, 0, end) else rawBody = null
        }
        for (index in 0 until end) {
            if (isFinished) break
            val byte = bytes[index]
            if (skipLf) {
                skipLf = false
                if (byte == LF) continue
            }
            when (byte) {
                LF -> endLine()
                CR -> {
                    endLine()
                    skipLf = true
                }
                else -> if (!lineTooLong) {
                    if (line.size() >= MAX_LINE) {
                        lineTooLong = true
                        line.reset()
                    } else {
                        line.write(byte.toInt())
                    }
                }
            }
        }
        return out
    }

    fun finish(): List<ByteArray> {
        out = ArrayList()
        if (isFinished) return out
        if (line.size() > 0 || lineTooLong) endLine()
        if (!isFinished && !sawData) {
            val body = rawBody?.toByteArray()?.let { String(it, Charsets.UTF_8).trim() }.orEmpty()
            rawBody = null
            if (body.startsWith("{")) runCatching { JSONObject(body) }.getOrNull()?.let { safely { chunk(it, false) } }
        }
        if (!isFinished) {
            if (started) safely { complete() } else fail("The provider ended the stream without a reply.")
        }
        return out
    }

    private fun endLine() {
        val text = String(line.toByteArray(), Charsets.UTF_8)
        line.reset()
        if (lineTooLong) {
            lineTooLong = false
            return
        }
        if (text.isEmpty()) {
            eventName = ""
            return
        }
        if (text.startsWith(":")) return
        val colon = text.indexOf(':')
        val field = if (colon < 0) text else text.substring(0, colon)
        val value = if (colon < 0) "" else text.substring(colon + 1).removePrefix(" ")
        when (field) {
            "event" -> eventName = value.trim()
            "data" -> {
                sawData = true
                rawBody = null
                safely { data(value.trim()) }
            }
        }
    }

    /** Skips a line whose content could not be translated instead of failing the stream. */
    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (ignored: RuntimeException) {
            // A malformed or unexpected chunk is dropped.
        }
    }

    private fun data(value: String) {
        if (value.isEmpty()) return
        if (value == "[DONE]") {
            complete()
            return
        }
        val chunk = runCatching { JSONObject(value) }.getOrNull() ?: return
        chunk(chunk, eventName == "error")
    }

    private fun chunk(chunk: JSONObject, errorEvent: Boolean) {
        if (upstreamModel.isEmpty()) upstreamModel = chunk.text("model")
        start()
        errorMessage(chunk, errorEvent)?.let {
            fail(it)
            return
        }
        chunk.optJSONObject("usage")?.let(::readUsage)
        val choices = chunk.optJSONArray("choices") ?: return
        val choice = (0 until choices.length()).mapNotNull { choices.optJSONObject(it) }
            .let { list -> list.firstOrNull { (it.opt("index") as? Number)?.toInt() == 0 } ?: list.firstOrNull() }
            ?: return
        (choice.optJSONObject("delta") ?: choice.optJSONObject("message"))?.let(::delta)
        val reason = choice.text("finish_reason")
        if (reason.isNotEmpty()) finishReason = reason
        if (reason == "error") fail("The provider stopped with an error.")
    }

    private fun errorMessage(chunk: JSONObject, errorEvent: Boolean): String? = when (val error = chunk.opt("error")) {
        is JSONObject -> error.text("message").ifBlank { "The provider reported an error." }
        is String -> error.ifBlank { "The provider reported an error." }
        else -> if (errorEvent) chunk.text("message").ifBlank { "The provider reported an error." } else null
    }

    private fun readUsage(value: JSONObject) {
        usage = value
        (value.opt("cost") as? Number)?.toDouble()?.takeIf { it.isFinite() }?.let { charge = it }
    }

    private fun delta(delta: JSONObject) {
        val thinking = delta.text("reasoning_content").ifEmpty { delta.text("reasoning") }
        if (thinking.isNotEmpty()) reasoningDelta(thinking)
        val content = delta.text("content") + delta.text("refusal")
        if (content.isNotEmpty()) textDelta(content)
        val toolCalls = delta.optJSONArray("tool_calls") ?: return
        for (position in 0 until toolCalls.length()) toolCalls.optJSONObject(position)?.let { toolCallDelta(it, position) }
    }

    private fun reasoningDelta(value: String) {
        val item = reasoning ?: Item(Kind.Reasoning, "rs_${tag}_${nextId++}").also {
            add(it)
            reasoning = it
        }
        item.text.append(value)
        emit("response.reasoning_text.delta", JSONObject().put("item_id", item.id)
            .put("output_index", item.outputIndex).put("content_index", 0).put("delta", value))
    }

    private fun textDelta(value: String) {
        closeReasoning()
        val item = message ?: Item(Kind.Message, "msg_${tag}_${nextId++}").also {
            add(it)
            message = it
        }
        item.text.append(value)
        emit("response.output_text.delta", JSONObject().put("item_id", item.id)
            .put("output_index", item.outputIndex).put("content_index", 0).put("delta", value)
            .put("logprobs", JSONArray()))
    }

    private fun toolCallDelta(call: JSONObject, position: Int) {
        closeReasoning()
        val index = (call.opt("index") as? Number)?.toInt() ?: position
        val providerId = call.text("id")
        val function = call.optJSONObject("function")
        val name = function?.text("name").orEmpty()
        val arguments = when (val value = function?.opt("arguments")) {
            is String -> value
            is JSONObject, is JSONArray -> value.toString()
            else -> ""
        }
        var item = calls[index]
        // Some providers reuse index 0 for every call; a new call ID means a new call.
        if (item != null && providerId.isNotEmpty() && item.providerId.isNotEmpty() && providerId != item.providerId) {
            if (item.outputIndex >= 0) close(item, "completed")
            calls.remove(index)
            item = null
        }
        if (item == null) {
            item = Item(Kind.Call, "fc_${tag}_${nextId++}")
            calls[index] = item
        }
        if (item.providerId.isEmpty()) item.providerId = providerId
        if (item.name.isEmpty()) item.name = name
        if (item.outputIndex < 0 && item.name.isNotEmpty()) {
            item.callId = item.providerId.ifEmpty { "call_${tag}_${nextId++}" }
            add(item)
            if (item.text.isNotEmpty()) argumentsDelta(item, item.text.toString())
        }
        if (arguments.isNotEmpty()) {
            item.text.append(arguments)
            if (item.outputIndex >= 0) argumentsDelta(item, arguments)
        }
    }

    private fun argumentsDelta(item: Item, value: String) {
        emit("response.function_call_arguments.delta", JSONObject().put("item_id", item.id)
            .put("output_index", item.outputIndex).put("delta", value))
    }

    private fun add(item: Item) {
        item.outputIndex = items.size
        items.add(item)
        emit("response.output_item.added", JSONObject().put("output_index", item.outputIndex)
            .put("item", json(item, announce = true)))
        if (item.kind == Kind.Message) {
            emit("response.content_part.added", JSONObject().put("item_id", item.id)
                .put("output_index", item.outputIndex).put("content_index", 0).put("part", textPart("")))
        }
    }

    private fun closeReasoning() {
        reasoning?.let { close(it, "completed") }
        reasoning = null
    }

    private fun close(item: Item, status: String) {
        if (item.done) return
        item.done = true
        item.status = status
        val text = item.text.toString()
        when (item.kind) {
            Kind.Reasoning -> emit("response.reasoning_text.done", JSONObject().put("item_id", item.id)
                .put("output_index", item.outputIndex).put("content_index", 0).put("text", text))
            Kind.Message -> {
                emit("response.output_text.done", JSONObject().put("item_id", item.id)
                    .put("output_index", item.outputIndex).put("content_index", 0).put("text", text)
                    .put("logprobs", JSONArray()))
                emit("response.content_part.done", JSONObject().put("item_id", item.id)
                    .put("output_index", item.outputIndex).put("content_index", 0).put("part", textPart(text)))
            }
            Kind.Call -> emit("response.function_call_arguments.done", JSONObject().put("item_id", item.id)
                .put("output_index", item.outputIndex).put("name", item.name).put("arguments", arguments(item)))
        }
        emit("response.output_item.done", JSONObject().put("output_index", item.outputIndex).put("item", json(item)))
    }

    private fun arguments(item: Item): String = item.text.toString().ifBlank { "{}" }

    private fun textPart(text: String) =
        JSONObject().put("type", "output_text").put("text", text).put("annotations", JSONArray())

    /** An output item; [announce] gives the empty form sent with `response.output_item.added`. */
    private fun json(item: Item, announce: Boolean = false, openStatus: String = "in_progress"): JSONObject {
        val status = if (announce) "in_progress" else if (item.done) item.status else openStatus
        return when (item.kind) {
            Kind.Reasoning -> JSONObject().put("type", "reasoning").put("id", item.id).put("summary", JSONArray())
                .put("content", if (announce) JSONArray() else JSONArray().put(
                    JSONObject().put("type", "reasoning_text").put("text", item.text.toString())))
                .put("status", status)
            Kind.Message -> JSONObject().put("type", "message").put("id", item.id).put("role", "assistant")
                .put("status", status)
                .put("content", if (announce) JSONArray() else JSONArray().put(textPart(item.text.toString())))
            Kind.Call -> JSONObject().put("type", "function_call").put("id", item.id).put("call_id", item.callId)
                .put("name", item.name).put("arguments", if (announce) "" else arguments(item)).put("status", status)
        }
    }

    private fun start() {
        if (started) return
        started = true
        createdAt = clock()
        emit("response.created", JSONObject().put("response", response("in_progress", "in_progress")))
        emit("response.in_progress", JSONObject().put("response", response("in_progress", "in_progress")))
    }

    private fun response(status: String, itemStatus: String): JSONObject {
        val output = JSONArray()
        for (item in items) output.put(json(item, openStatus = itemStatus))
        return JSONObject()
            .put("id", responseId)
            .put("object", "response")
            .put("created_at", createdAt)
            .put("completed_at", JSONObject.NULL)
            .put("status", status)
            .put("model", model.ifEmpty { upstreamModel }.ifEmpty { "unknown" })
            .put("output", output)
            .put("error", JSONObject.NULL)
            .put("incomplete_details", JSONObject.NULL)
            .put("instructions", JSONObject.NULL)
            .put("metadata", JSONObject.NULL)
            .put("frequency_penalty", JSONObject.NULL)
            .put("presence_penalty", JSONObject.NULL)
            .put("temperature", JSONObject.NULL)
            .put("top_p", JSONObject.NULL)
            .put("parallel_tool_calls", true)
            .put("tool_choice", "auto")
            .put("tools", JSONArray())
    }

    private fun responsesUsage(): JSONObject? {
        val value = usage ?: return null
        fun count(source: JSONObject?, vararg keys: String): Int =
            keys.firstNotNullOfOrNull { (source?.opt(it) as? Number)?.toInt() } ?: 0
        val input = count(value, "prompt_tokens", "input_tokens")
        val output = count(value, "completion_tokens", "output_tokens")
        val total = (value.opt("total_tokens") as? Number)?.toInt() ?: (input + output)
        val cached = count(value.optJSONObject("prompt_tokens_details"), "cached_tokens")
        val reasoningTokens = count(value.optJSONObject("completion_tokens_details"), "reasoning_tokens")
        val result = JSONObject()
            .put("input_tokens", input)
            .put("input_tokens_details", JSONObject().put("cached_tokens", cached))
            .put("output_tokens", output)
            .put("output_tokens_details", JSONObject().put("reasoning_tokens", reasoningTokens))
            .put("total_tokens", total)
        charge?.let { result.put("cost", it) }
        return result
    }

    private fun complete() {
        if (isFinished) return
        start()
        val incompleteReason = when (finishReason) {
            "length" -> "max_output_tokens"
            "content_filter" -> "content_filter"
            else -> null
        }
        val itemStatus = if (incompleteReason == null) "completed" else "incomplete"
        reasoning = null
        for (item in items.toList()) close(item, itemStatus)
        val response = response(if (incompleteReason == null) "completed" else "incomplete", itemStatus)
        if (incompleteReason == null) {
            response.put("completed_at", clock())
        } else {
            response.put("incomplete_details", JSONObject().put("reason", incompleteReason))
        }
        response.put("output_text", items.filter { it.kind == Kind.Message }.joinToString("") { it.text })
        responsesUsage()?.let { response.put("usage", it) }
        emit(if (incompleteReason == null) "response.completed" else "response.incomplete",
            JSONObject().put("response", response))
        end()
    }

    private fun fail(message: String) {
        if (isFinished) return
        start()
        val response = response("failed", "incomplete")
            .put("error", JSONObject().put("code", "server_error").put("message", redactError(message)))
        responsesUsage()?.let { response.put("usage", it) }
        emit("response.failed", JSONObject().put("response", response))
        end()
    }

    private fun end() {
        isFinished = true
        out.add("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
        rawBody = null
        line.reset()
        calls.clear()
    }

    private fun emit(type: String, payload: JSONObject) {
        payload.put("type", type).put("sequence_number", sequence++)
        out.add("event: $type\ndata: $payload\n\n".toByteArray(Charsets.UTF_8))
    }

    private companion object {
        const val LF: Byte = 10
        const val CR: Byte = 13
        const val MAX_LINE = 16 * 1024 * 1024
        const val MAX_RAW_BODY = 16 * 1024 * 1024
    }
}
