package com.example.openrouteragent

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class ToolOutputBudgetTest {
    private fun call(id: String) = JSONObject().put("type", "function_call")
        .put("call_id", id).put("name", "read").put("arguments", "{}")
    private fun result(id: String, text: String) = JSONObject().put("type", "function_call_output")
        .put("call_id", id).put("output", text)
    private fun user(text: String) = JSONObject().put("type", "message").put("role", "user").put("content", text)
    private fun body(items: JSONArray) = JSONObject().put("input", items).put("max_output_tokens", 8000).toString()

    @Test fun archiveBeforeReplacing400kTokens() = runBlocking {
        val text = "abc".repeat(400_000)
        val items = JSONArray().put(user("goal")).put(call("id")).put(result("id", text))
        val saved = mutableMapOf<String, String>()
        val prepared = ToolOutputBudget().prepare(body(items), 128_000, 8_000) { path, value -> saved[path] = value }
        val output = JSONObject(prepared.body).getJSONArray("input").getJSONObject(2).getString("output")
        assertEquals(text, saved.values.single())
        assertTrue(output.contains(saved.keys.single()))
        assertTrue(output.contains("output truncated"))
        assertTrue(estimateTextTokens(output) <= 8_000)
        assertEquals(items.getJSONObject(1).toString(), JSONObject(prepared.body).getJSONArray("input").getJSONObject(1).toString())
    }

    @Test fun failedArchiveDoesNotProduceLossyRequest() = runBlocking {
        val original = body(JSONArray().put(call("id")).put(result("id", "x".repeat(30_000))))
        try {
            ToolOutputBudget().prepare(original, 128_000, 8_000) { _, _ -> error("disk full") }
            fail("An unarchived result must not be sent as a stub")
        } catch (error: IllegalStateException) {
            assertEquals("disk full", error.message)
        }
    }

    @Test fun randomizedDistillationPreservesCallsAndGrace() = runBlocking {
        val random = Random(19)
        repeat(300) {
            val items = JSONArray().put(user("goal"))
            repeat(random.nextInt(5, 25)) { i ->
                items.put(call("c$i")).put(result("c$i", "abc".repeat(random.nextInt(350, 1800))))
            }
            items.put(call("pending")).put(call("last")).put(result("last", "z".repeat(4000)))
            val original = body(items)
            val prepared = ToolOutputBudget().prepare(original, 32_000, 8_000) { _, _ -> }
            val after = JSONObject(prepared.body).getJSONArray("input")
            assertEquals(items.length(), after.length())
            val calls = mutableSetOf<String>()
            for (i in 0 until items.length()) {
                val before = items.getJSONObject(i)
                val next = after.getJSONObject(i)
                if (before.optString("type") == "function_call") {
                    assertEquals(before.toString(), next.toString())
                    calls += next.getString("call_id")
                } else if (before.optString("type") == "function_call_output") {
                    assertTrue(next.getString("call_id") in calls)
                    assertTrue(next.getString("output").isNotEmpty())
                } else assertEquals(before.toString(), next.toString())
            }
            assertEquals(items.getJSONObject(items.length() - 1).toString(), after.getJSONObject(after.length() - 1).toString())
            assertTrue(estimateTextTokens(prepared.body) <= estimateTextTokens(original))
        }
    }

    @Test fun twoHundredStepsStayWithinBudgetForSyntheticToolHistory() = runBlocking {
        val guard = ToolOutputBudget()
        val items = JSONArray().put(user("goal"))
        val archive = mutableMapOf<String, String>()
        val large = "log line\n".repeat(5000)
        repeat(200) { i ->
            items.put(call("c$i")).put(result("c$i", large))
            val prepared = guard.prepare(body(items), 128_000, 8_000) { path, text -> archive[path] = text }
            val snapshot = measureContext(prepared.body, 128_000, 8_000)
            assertTrue("step $i stays within budget", snapshot.promptTokens <= snapshot.budget.usable)
        }
        assertEquals(200, archive.size)
        assertTrue(archive.values.all { it == large })
    }

    @Test fun chatCompletionsToolResultsUseTheSameArchive() = runBlocking {
        val call = JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(
            JSONObject().put("id", "c").put("type", "function").put("function", JSONObject().put("name", "mcp"))))
        val messages = JSONArray().put(call).put(JSONObject().put("role", "tool").put("tool_call_id", "c")
            .put("content", "x".repeat(60_000)))
        val original = JSONObject().put("messages", messages).toString()
        val prepared = ToolOutputBudget().prepare(original, 128_000, 8_000) { _, _ -> }
        val after = JSONObject(prepared.body).getJSONArray("messages")
        assertEquals(call.toString(), after.getJSONObject(0).toString())
        assertEquals("c", after.getJSONObject(1).getString("tool_call_id"))
        assertTrue(after.getJSONObject(1).getString("content").contains("output truncated"))
    }
}
