package com.example.openrouteragent

import java.io.File
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatCompletionsStreamTest {
    private data class Event(val type: String, val data: JSONObject)

    private fun translator() = ChatStreamTranslator(model = "custom/model", responseId = "resp_test", clock = { 1700000000L })

    private fun chunk(delta: JSONObject? = null, finishReason: String? = null, usage: JSONObject? = null): String {
        val chunk = JSONObject().put("id", "chatcmpl-1").put("object", "chat.completion.chunk").put("model", "up")
        val choices = JSONArray()
        if (delta != null || finishReason != null) {
            choices.put(JSONObject().put("index", 0).put("delta", delta ?: JSONObject())
                .put("finish_reason", finishReason ?: JSONObject.NULL))
        }
        chunk.put("choices", choices)
        if (usage != null) chunk.put("usage", usage)
        return "data: $chunk\n\n"
    }

    private fun content(text: String) = chunk(JSONObject().put("content", text))

    private fun toolCall(index: Int, id: String? = null, name: String? = null, arguments: String? = null): JSONObject {
        val function = JSONObject()
        if (name != null) function.put("name", name)
        if (arguments != null) function.put("arguments", arguments)
        val call = JSONObject().put("index", index).put("function", function)
        if (id != null) call.put("id", id).put("type", "function")
        return call
    }

    private fun toolCalls(vararg calls: JSONObject) =
        chunk(JSONObject().put("tool_calls", JSONArray().apply { calls.forEach { put(it) } }))

    private fun decode(chunks: List<ByteArray>): String = chunks.joinToString("") { String(it, Charsets.UTF_8) }

    private fun parse(text: String): List<Event> = text.split("\n\n").filter { it.isNotBlank() }.mapNotNull { block ->
        val lines = block.lines()
        val data = lines.first { it.startsWith("data: ") }.removePrefix("data: ")
        if (data == "[DONE]") return@mapNotNull null
        val type = lines.first { it.startsWith("event: ") }.removePrefix("event: ")
        val json = JSONObject(data)
        assertEquals(type, json.getString("type"))
        Event(type, json)
    }

    /** Feeds each part as its own network read, then finishes the stream. */
    private fun run(translator: ChatStreamTranslator, vararg parts: String): List<Event> {
        val out = StringBuilder()
        for (part in parts) {
            val bytes = part.toByteArray(Charsets.UTF_8)
            out.append(decode(translator.feed(bytes, bytes.size)))
        }
        out.append(decode(translator.finish()))
        return parse(out.toString())
    }

    private fun run(vararg parts: String) = run(translator(), *parts)

    private fun List<Event>.ofType(type: String) = filter { it.type == type }

    private fun List<Event>.terminal() = last().also {
        assertTrue(it.type in setOf("response.completed", "response.incomplete", "response.failed"))
    }

    private fun JSONObject.items(): List<JSONObject> =
        getJSONArray("output").let { list -> (0 until list.length()).map { list.getJSONObject(it) } }

    @Test
    fun textDeltasBecomeOutputTextEvents() {
        val events = run(content("Hel"), content("lo"), chunk(finishReason = "stop"), "data: [DONE]\n\n")
        assertEquals(listOf("response.created", "response.in_progress", "response.output_item.added",
            "response.content_part.added", "response.output_text.delta", "response.output_text.delta",
            "response.output_text.done", "response.content_part.done", "response.output_item.done",
            "response.completed"), events.map { it.type })
        val deltas = events.ofType("response.output_text.delta")
        assertEquals(listOf("Hel", "lo"), deltas.map { it.data.getString("delta") })
        val itemId = events.ofType("response.output_item.added").single().data.getJSONObject("item").getString("id")
        deltas.forEach {
            assertEquals(itemId, it.data.getString("item_id"))
            assertEquals(0, it.data.getInt("output_index"))
            assertEquals(0, it.data.getInt("content_index"))
            assertEquals(0, it.data.getJSONArray("logprobs").length())
        }
        assertEquals("Hello", events.ofType("response.output_text.done").single().data.getString("text"))
        assertEquals((0 until events.size).toList(), events.map { it.data.getInt("sequence_number") })
        val response = events.terminal().data.getJSONObject("response")
        assertEquals("completed", response.getString("status"))
        assertEquals("custom/model", response.getString("model"))
        assertEquals("resp_test", response.getString("id"))
        assertEquals("response", response.getString("object"))
        val message = response.items().single()
        assertEquals("message", message.getString("type"))
        assertEquals("assistant", message.getString("role"))
        assertEquals("completed", message.getString("status"))
        assertEquals(itemId, message.getString("id"))
        assertEquals("Hello", message.getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals("output_text", message.getJSONArray("content").getJSONObject(0).getString("type"))
    }

    @Test
    fun toolCallArgumentsSplitAcrossChunksAreAssembled() {
        val events = run(
            toolCalls(toolCall(0, id = "call_a", name = "first", arguments = "{\"pa")),
            toolCalls(toolCall(1, id = "call_b", name = "second", arguments = "")),
            toolCalls(toolCall(0, arguments = "th\":")),
            toolCalls(toolCall(1, arguments = "{\"n\":2}")),
            toolCalls(toolCall(0, arguments = "\"a.txt\"}")),
            chunk(finishReason = "tool_calls"),
            "data: [DONE]\n\n",
        )
        val added = events.ofType("response.output_item.added").map { it.data.getJSONObject("item") }
        assertEquals(listOf("first", "second"), added.map { it.getString("name") })
        assertEquals(listOf("call_a", "call_b"), added.map { it.getString("call_id") })
        assertTrue(added.all { it.getString("type") == "function_call" && it.getString("arguments") == "" })
        val (first, second) = added.map { it.getString("id") }
        val deltas = events.ofType("response.function_call_arguments.delta")
        assertEquals("{\"path\":\"a.txt\"}",
            deltas.filter { it.data.getString("item_id") == first }.joinToString("") { it.data.getString("delta") })
        assertEquals("{\"n\":2}",
            deltas.filter { it.data.getString("item_id") == second }.joinToString("") { it.data.getString("delta") })
        val done = events.ofType("response.function_call_arguments.done").associateBy { it.data.getString("item_id") }
        assertEquals("{\"path\":\"a.txt\"}", done.getValue(first).data.getString("arguments"))
        assertEquals("first", done.getValue(first).data.getString("name"))
        assertEquals(0, done.getValue(first).data.getInt("output_index"))
        assertEquals(1, done.getValue(second).data.getInt("output_index"))
        val response = events.terminal().data.getJSONObject("response")
        assertEquals("completed", response.getString("status"))
        val output = response.items()
        assertEquals(listOf("call_a", "call_b"), output.map { it.getString("call_id") })
        assertEquals(listOf("{\"path\":\"a.txt\"}", "{\"n\":2}"), output.map { it.getString("arguments") })
        assertTrue(output.all { it.getString("status") == "completed" })
    }

    @Test
    fun callsThatReuseIndexZeroWithNewIdsStaySeparate() {
        val events = run(
            toolCalls(toolCall(0, id = "call_a", name = "first", arguments = "{}")),
            toolCalls(toolCall(0, id = "call_b", name = "second", arguments = "{\"x\":1}")),
            chunk(finishReason = "tool_calls"),
        )
        val output = events.terminal().data.getJSONObject("response").items()
        assertEquals(listOf("first", "second"), output.map { it.getString("name") })
        assertEquals(listOf("{}", "{\"x\":1}"), output.map { it.getString("arguments") })
    }

    @Test
    fun callNameArrivingAfterArgumentsIsAnnouncedOnceKnown() {
        val events = run(
            toolCalls(toolCall(0, arguments = "{\"q\":")),
            toolCalls(toolCall(0, name = "search", arguments = "1}")),
            chunk(finishReason = "tool_calls"),
        )
        val added = events.ofType("response.output_item.added").single().data.getJSONObject("item")
        assertEquals("search", added.getString("name"))
        assertTrue(added.getString("call_id").isNotEmpty())
        assertEquals("{\"q\":1}", events.ofType("response.function_call_arguments.delta")
            .joinToString("") { it.data.getString("delta") })
        val call = events.terminal().data.getJSONObject("response").items().single()
        assertEquals(added.getString("call_id"), call.getString("call_id"))
        assertEquals("{\"q\":1}", call.getString("arguments"))
    }

    @Test
    fun partialLineAcrossFeedsIsBuffered() {
        val whole = ": keepalive\r\n\r\n" + content("Grüße 👋").replace("\n", "\r\n") + "data: [DONE]\r\n\r\n"
        val bytes = whole.toByteArray(Charsets.UTF_8)
        val translator = translator()
        val out = StringBuilder()
        // One byte per read splits the UTF-8 sequences, the data prefix and every \r\n.
        for (byte in bytes) out.append(decode(translator.feed(byteArrayOf(byte, 'x'.code.toByte()), 1)))
        out.append(decode(translator.finish()))
        val events = parse(out.toString())
        assertEquals("Grüße 👋", events.ofType("response.output_text.delta").single().data.getString("delta"))
        assertEquals("response.completed", events.terminal().type)
    }

    @Test
    fun completedCarriesUsage() {
        val usage = JSONObject().put("prompt_tokens", 12).put("completion_tokens", 5).put("total_tokens", 17)
            .put("prompt_tokens_details", JSONObject().put("cached_tokens", 4))
            .put("completion_tokens_details", JSONObject().put("reasoning_tokens", 2)).put("cost", 0.0015)
        val translator = translator()
        val events = run(translator, content("Hi"), chunk(finishReason = "stop"), chunk(usage = usage), "data: [DONE]\n\n")
        val result = events.terminal().data.getJSONObject("response").getJSONObject("usage")
        assertEquals(12, result.getInt("input_tokens"))
        assertEquals(5, result.getInt("output_tokens"))
        assertEquals(17, result.getInt("total_tokens"))
        assertEquals(4, result.getJSONObject("input_tokens_details").getInt("cached_tokens"))
        assertEquals(2, result.getJSONObject("output_tokens_details").getInt("reasoning_tokens"))
        assertEquals(0.0015, result.getDouble("cost"), 1e-12)
        assertEquals(0.0015, translator.charge!!, 1e-12)
        assertEquals(1700000000L, events.terminal().data.getJSONObject("response").getLong("completed_at"))
    }

    @Test
    fun usageWithoutCostLeavesChargeUnset() {
        val translator = translator()
        val events = run(translator, content("Hi"), chunk(usage = JSONObject().put("prompt_tokens", 3)
            .put("completion_tokens", 1)))
        val usage = events.terminal().data.getJSONObject("response").getJSONObject("usage")
        assertEquals(4, usage.getInt("total_tokens"))
        assertEquals(0, usage.getJSONObject("input_tokens_details").getInt("cached_tokens"))
        assertFalse(usage.has("cost"))
        assertNull(translator.charge)
    }

    @Test
    fun streamEndingWithoutDoneStillCompletes() {
        val translator = translator()
        val partial = content("Bye")
        val bytes = partial.trimEnd('\n').toByteArray(Charsets.UTF_8)
        // No [DONE] and no trailing newline: finish() must flush the last line and complete.
        val events = parse(decode(translator.feed(bytes, bytes.size)) + decode(translator.finish()))
        assertEquals("Bye", events.ofType("response.output_text.delta").single().data.getString("delta"))
        val response = events.terminal().data.getJSONObject("response")
        assertEquals("response.completed", events.terminal().type)
        assertEquals("Bye", response.items().single().getJSONArray("content").getJSONObject(0).getString("text"))
        assertTrue(translator.finish().isEmpty())
        assertTrue(translator.feed(bytes, bytes.size).isEmpty())
    }

    @Test
    fun lengthFinishBecomesIncomplete() {
        val events = run(content("Cut"), chunk(finishReason = "length"), "data: [DONE]\n\n")
        val terminal = events.terminal()
        assertEquals("response.incomplete", terminal.type)
        val response = terminal.data.getJSONObject("response")
        assertEquals("incomplete", response.getString("status"))
        assertEquals("max_output_tokens", response.getJSONObject("incomplete_details").getString("reason"))
        assertEquals("incomplete", response.items().single().getString("status"))
    }

    @Test
    fun contentFilterFinishBecomesIncomplete() {
        val terminal = run(content("No"), chunk(finishReason = "content_filter")).terminal()
        assertEquals("response.incomplete", terminal.type)
        assertEquals("content_filter",
            terminal.data.getJSONObject("response").getJSONObject("incomplete_details").getString("reason"))
    }

    @Test
    fun reasoningContentBecomesReasoningText() {
        val events = run(
            chunk(JSONObject().put("role", "assistant").put("reasoning_content", "Think")),
            chunk(JSONObject().put("reasoning_content", "ing").put("content", JSONObject.NULL)),
            content("Answer"),
            chunk(finishReason = "stop"),
        )
        val deltas = events.ofType("response.reasoning_text.delta")
        assertEquals(listOf("Think", "ing"), deltas.map { it.data.getString("delta") })
        val reasoningId = deltas.first().data.getString("item_id")
        assertEquals(0, deltas.first().data.getInt("output_index"))
        assertEquals(0, deltas.first().data.getInt("content_index"))
        // The reasoning item closes before the answer starts.
        val doneIndex = events.indexOfFirst { it.type == "response.reasoning_text.done" }
        assertTrue(doneIndex < events.indexOfFirst { it.type == "response.output_text.delta" })
        assertEquals("Thinking", events[doneIndex].data.getString("text"))
        val output = events.terminal().data.getJSONObject("response").items()
        assertEquals(listOf("reasoning", "message"), output.map { it.getString("type") })
        assertEquals(reasoningId, output[0].getString("id"))
        assertEquals(0, output[0].getJSONArray("summary").length())
        assertEquals("Thinking", output[0].getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals("reasoning_text", output[0].getJSONArray("content").getJSONObject(0).getString("type"))
        assertEquals(1, events.ofType("response.output_text.delta").single().data.getInt("output_index"))
    }

    @Test
    fun openRouterStyleReasoningFieldIsRead() {
        val events = run(chunk(JSONObject().put("reasoning", "Hmm")), content("Ok"))
        assertEquals("Hmm", events.ofType("response.reasoning_text.delta").single().data.getString("delta"))
    }

    @Test
    fun providerErrorBecomesFailed() {
        val error = "data: " + JSONObject().put("error", JSONObject().put("message", "Upstream overloaded")
            .put("code", 502)) + "\n\n"
        val translator = translator()
        val events = run(translator, content("Par"), error, content("ignored"))
        val terminal = events.terminal()
        assertEquals("response.failed", terminal.type)
        val response = terminal.data.getJSONObject("response")
        assertEquals("failed", response.getString("status"))
        assertEquals("Upstream overloaded", response.getJSONObject("error").getString("message"))
        assertEquals("server_error", response.getJSONObject("error").getString("code"))
        assertTrue(events.ofType("response.output_text.delta").none { it.data.getString("delta") == "ignored" })
        assertEquals(1, events.count { it.type == "response.failed" })
    }

    @Test
    fun errorEventWithMessageBecomesFailed() {
        val terminal = run("event: error\ndata: {\"message\":\"Bad key\"}\n\n").terminal()
        assertEquals("response.failed", terminal.type)
        assertEquals("Bad key", terminal.data.getJSONObject("response").getJSONObject("error").getString("message"))
    }

    @Test
    fun malformedLinesAndCommentsAreSkipped() {
        val events = run(": OPENROUTER PROCESSING\n\n", "data: {not json\n\n", "data: \n\n", "id: 7\nretry: 10\n\n",
            content("Fine"), "data: [1,2]\n\n", chunk(finishReason = "stop"))
        assertEquals("Fine", events.ofType("response.output_text.delta").single().data.getString("delta"))
        assertEquals("response.completed", events.terminal().type)
    }

    @Test
    fun emptyStreamFails() {
        val terminal = run(": keepalive\n\n").terminal()
        assertEquals("response.failed", terminal.type)
        assertTrue(terminal.data.getJSONObject("response").getJSONObject("error").getString("message").isNotBlank())
    }

    @Test
    fun nonStreamingReplyIsTranslated() {
        val body = JSONObject().put("id", "chatcmpl-2").put("object", "chat.completion").put("model", "up")
            .put("choices", JSONArray().put(JSONObject().put("index", 0).put("finish_reason", "tool_calls")
                .put("message", JSONObject().put("role", "assistant").put("content", "Checking.")
                    .put("tool_calls", JSONArray().put(JSONObject().put("id", "call_z").put("type", "function")
                        .put("function", JSONObject().put("name", "lookup").put("arguments", "{\"k\":1}")))))))
            .put("usage", JSONObject().put("prompt_tokens", 2).put("completion_tokens", 3).put("total_tokens", 5))
        val events = run(body.toString(2))
        val response = events.terminal().data.getJSONObject("response")
        assertEquals("completed", response.getString("status"))
        val output = response.items()
        assertEquals(listOf("message", "function_call"), output.map { it.getString("type") })
        assertEquals("call_z", output[1].getString("call_id"))
        assertEquals("{\"k\":1}", output[1].getString("arguments"))
        assertEquals(5, response.getJSONObject("usage").getInt("total_tokens"))
    }

    @Test
    fun itemIdsComeFromTheResponseId() {
        val first = run(ChatStreamTranslator(responseId = "resp_one"), content("A")).terminal()
        val second = run(ChatStreamTranslator(responseId = "resp_two"), content("B")).terminal()
        val firstId = first.data.getJSONObject("response").items().single().getString("id")
        val secondId = second.data.getJSONObject("response").items().single().getString("id")
        assertTrue(firstId != secondId)
        // Without an explicit model the upstream model is reported.
        assertEquals("up", first.data.getJSONObject("response").getString("model"))
    }

    /**
     * The fixtures are also replayed through the bundled SDK by agent-runtime/test/chat-completions-stream.test.mjs,
     * so a change in the translator's output must keep passing the SDK's parser.
     */
    @Test
    fun outputMatchesTheFixturesTheSdkAccepts() {
        val directory = File("../agent-runtime/test/fixtures/chat-completions")
        for ((name, id) in listOf("tool-call" to "resp_tool", "answer" to "resp_answer", "length" to "resp_length",
            "error" to "resp_error")) {
            val input = File(directory, "$name.chat.sse").readBytes()
            val translator = ChatStreamTranslator(model = "mock/tool-capable", responseId = id, clock = { 1700000000L })
            val out = StringBuilder()
            var offset = 0
            while (offset < input.size) {
                val size = minOf(7, input.size - offset)
                out.append(decode(translator.feed(input.copyOfRange(offset, offset + size), size)))
                offset += size
            }
            out.append(decode(translator.finish()))
            // JSON key order is not part of the contract, so compare event by event.
            val expected = parse(File(directory, "$name.responses.sse").readText())
            val actual = parse(out.toString())
            assertEquals(name, expected.map { it.type }, actual.map { it.type })
            expected.zip(actual).forEach { (want, got) ->
                assertEquals("$name ${want.type}", Json.parseToJsonElement(want.data.toString()),
                    Json.parseToJsonElement(got.data.toString()))
            }
            assertTrue(name, out.endsWith("data: [DONE]\n\n"))
        }
    }
}
