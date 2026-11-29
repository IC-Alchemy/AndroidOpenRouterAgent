package com.example.openrouteragent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatCompletionsRequestTest {
    private fun convert(request: JSONObject): JSONObject =
        JSONObject(chatCompletionsRequestBody(request.toString(), "upstream-model"))

    private fun messages(body: JSONObject): List<JSONObject> =
        body.getJSONArray("messages").let { list -> (0 until list.length()).map { list.getJSONObject(it) } }

    private fun userMessage(text: String) = JSONObject().put("type", "message").put("role", "user")
        .put("content", JSONArray().put(JSONObject().put("type", "input_text").put("text", text)))

    @Test
    fun instructionsBecomeSystemMessage() {
        val body = convert(JSONObject().put("model", "x").put("instructions", "Be brief.")
            .put("input", JSONArray().put(userMessage("hi"))))
        val list = messages(body)
        assertEquals(2, list.size)
        assertEquals("system", list[0].getString("role"))
        assertEquals("Be brief.", list[0].getString("content"))
        assertEquals("user", list[1].getString("role"))
        assertEquals("hi", list[1].getString("content"))
        assertEquals("upstream-model", body.getString("model"))
    }

    @Test
    fun stringInputBecomesUserMessage() {
        val list = messages(convert(JSONObject().put("input", "hello")))
        assertEquals(1, list.size)
        assertEquals("user", list[0].getString("role"))
        assertEquals("hello", list[0].getString("content"))
    }

    @Test
    fun functionCallAndOutputBecomeToolMessages() {
        val input = JSONArray()
            .put(userMessage("go"))
            .put(JSONObject().put("type", "function_call").put("call_id", "call_1").put("name", "a")
                .put("arguments", "{\"x\":1}"))
            .put(JSONObject().put("type", "function_call").put("call_id", "call_2").put("name", "b")
                .put("arguments", ""))
            .put(JSONObject().put("type", "function_call_output").put("call_id", "call_1").put("output", "one"))
            .put(JSONObject().put("type", "function_call_output").put("call_id", "call_2")
                .put("output", JSONObject().put("ok", true)))
        val list = messages(convert(JSONObject().put("input", input)))
        assertEquals(4, list.size)
        val assistant = list[1]
        assertEquals("assistant", assistant.getString("role"))
        assertFalse(assistant.has("content") && !assistant.isNull("content"))
        val calls = assistant.getJSONArray("tool_calls")
        assertEquals(2, calls.length())
        assertEquals("call_1", calls.getJSONObject(0).getString("id"))
        assertEquals("function", calls.getJSONObject(0).getString("type"))
        assertEquals("a", calls.getJSONObject(0).getJSONObject("function").getString("name"))
        assertEquals("{\"x\":1}", calls.getJSONObject(0).getJSONObject("function").getString("arguments"))
        assertEquals("call_2", calls.getJSONObject(1).getString("id"))
        assertEquals("{}", calls.getJSONObject(1).getJSONObject("function").getString("arguments"))
        assertEquals("tool", list[2].getString("role"))
        assertEquals("call_1", list[2].getString("tool_call_id"))
        assertEquals("one", list[2].getString("content"))
        assertEquals("call_2", list[3].getString("tool_call_id"))
        assertEquals("{\"ok\":true}", list[3].getString("content"))
    }

    @Test
    fun hostedAndReasoningItemsAreDropped() {
        val input = JSONArray()
            .put(JSONObject().put("type", "reasoning").put("id", "r1").put("encrypted_content", "zzz"))
            .put(JSONObject().put("type", "web_search_call").put("id", "w1"))
            .put(JSONObject().put("type", "image_generation_call").put("id", "i1"))
            .put("garbage")
            .put(JSONObject().put("type", "message").put("role", "robot").put("content", "x"))
            .put(JSONObject().put("type", "function_call").put("name", "no_id"))
            .put(userMessage("hi"))
        val tools = JSONArray()
            .put(JSONObject().put("type", "web_search"))
            .put(JSONObject().put("type", "openrouter:datetime"))
        val body = convert(JSONObject().put("input", input).put("tools", tools).put("tool_choice", "auto")
            .put("reasoning", JSONObject().put("effort", "high")).put("include", JSONArray().put("x"))
            .put("store", true).put("metadata", JSONObject()))
        assertEquals(1, messages(body).size)
        assertFalse(body.has("tools"))
        assertFalse(body.has("tool_choice"))
        assertFalse(body.has("reasoning"))
        assertFalse(body.has("include"))
        assertFalse(body.has("store"))
        assertFalse(body.has("metadata"))
    }

    @Test
    fun maxOutputTokensBecomesMaxTokens() {
        val body = convert(JSONObject().put("input", "hi").put("max_output_tokens", 512)
            .put("temperature", 0.5).put("top_p", 0.9))
        assertEquals(512, body.getInt("max_tokens"))
        assertFalse(body.has("max_output_tokens"))
        assertEquals(0.5, body.getDouble("temperature"), 0.0001)
        assertEquals(0.9, body.getDouble("top_p"), 0.0001)
    }

    @Test
    fun streamAndUsageOptionsAreAlwaysSet() {
        val body = JSONObject(chatCompletionsRequestBody("not json", "m"))
        assertTrue(body.getBoolean("stream"))
        assertTrue(body.getJSONObject("stream_options").getBoolean("include_usage"))
        assertEquals("m", body.getString("model"))
        assertEquals(0, body.getJSONArray("messages").length())
        val other = convert(JSONObject().put("input", "hi").put("stream", false))
        assertTrue(other.getBoolean("stream"))
        assertTrue(other.getJSONObject("stream_options").getBoolean("include_usage"))
    }

    @Test
    fun imagesBecomeImageUrlParts() {
        val content = JSONArray()
            .put(JSONObject().put("type", "input_text").put("text", "look"))
            .put(JSONObject().put("type", "input_image").put("image_url", "data:image/png;base64,AAA"))
            .put(JSONObject().put("type", "input_file").put("file_data", "abc"))
        val assistantImage = JSONArray()
            .put(JSONObject().put("type", "output_text").put("text", "ok"))
            .put(JSONObject().put("type", "input_image").put("image_url", "http://x/y.png"))
        val input = JSONArray()
            .put(JSONObject().put("type", "message").put("role", "user").put("content", content))
            .put(JSONObject().put("type", "message").put("role", "assistant").put("content", assistantImage))
        val list = messages(convert(JSONObject().put("input", input)))
        val parts = list[0].getJSONArray("content")
        assertEquals(2, parts.length())
        assertEquals("text", parts.getJSONObject(0).getString("type"))
        assertEquals("look", parts.getJSONObject(0).getString("text"))
        assertEquals("image_url", parts.getJSONObject(1).getString("type"))
        assertEquals("data:image/png;base64,AAA", parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
        assertEquals("ok", list[1].getString("content"))
    }

    @Test
    fun functionToolsAreConvertedAndToolChoiceKept() {
        val tools = JSONArray()
            .put(JSONObject().put("type", "function").put("name", "lookup").put("description", "Find it")
                .put("parameters", JSONObject().put("type", "object")))
            .put(JSONObject().put("type", "function").put("name", "bare"))
        val body = convert(JSONObject().put("input", "hi").put("tools", tools)
            .put("tool_choice", JSONObject().put("type", "function").put("name", "lookup")))
        val out = body.getJSONArray("tools")
        assertEquals(2, out.length())
        val function = out.getJSONObject(0).getJSONObject("function")
        assertEquals("function", out.getJSONObject(0).getString("type"))
        assertEquals("lookup", function.getString("name"))
        assertEquals("Find it", function.getString("description"))
        assertEquals("object", out.getJSONObject(1).getJSONObject("function").getJSONObject("parameters")
            .getString("type"))
        assertEquals("lookup", body.getJSONObject("tool_choice").getJSONObject("function").getString("name"))
        assertEquals("required", convert(JSONObject().put("input", "hi").put("tools", tools)
            .put("tool_choice", "required")).getString("tool_choice"))
    }

    @Test
    fun noToolsMeansNoToolChoice() {
        val body = convert(JSONObject().put("input", "hi").put("tool_choice", "required"))
        assertFalse(body.has("tools"))
        assertFalse(body.has("tool_choice"))
    }

    private fun call(id: String, name: String) = JSONObject().put("type", "function_call").put("call_id", id)
        .put("name", name).put("arguments", "{}")

    private fun output(id: String) = JSONObject().put("type", "function_call_output").put("call_id", id)
        .put("output", "r")

    @Test
    fun orphanedToolOutputAndCallsAreDropped() {
        val input = JSONArray().put(userMessage("hi"))
            .put(call("c1", "")).put(output("c1"))
            .put(call("c2", "unanswered"))
            .put(output("never_called"))
        val list = messages(convert(JSONObject().put("input", input)))
        assertEquals(1, list.size)
        assertEquals("user", list[0].getString("role"))
    }

    @Test
    fun unansweredCallIsDroppedButAnsweredSiblingStays() {
        val input = JSONArray().put(call("a", "x")).put(call("b", "y")).put(output("b"))
        val list = messages(convert(JSONObject().put("input", input)))
        assertEquals(2, list.size)
        val calls = list[0].getJSONArray("tool_calls")
        assertEquals(1, calls.length())
        assertEquals("b", calls.getJSONObject(0).getString("id"))
        assertTrue(list[0].isNull("content"))
    }

    @Test
    fun assistantTextAndFollowingCallsShareOneMessage() {
        val input = JSONArray().put(userMessage("hi"))
            .put(JSONObject().put("type", "message").put("role", "assistant").put("content", JSONArray()
                .put(JSONObject().put("type", "output_text").put("text", "Checking."))
                .put(JSONObject().put("type", "output_text").put("text", ""))))
            .put(call("c1", "f")).put(output("c1"))
        val list = messages(convert(JSONObject().put("input", input)))
        assertEquals(3, list.size)
        assertEquals("assistant", list[1].getString("role"))
        assertEquals("Checking.", list[1].getString("content"))
        assertEquals("c1", list[1].getJSONArray("tool_calls").getJSONObject(0).getString("id"))
        assertEquals("tool", list[2].getString("role"))
    }
}
