package com.example.openrouteragent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ContextBudgetTest {
    @Test fun reserveAndBufferAreIndependent() {
        val budget = ContextBudget(200_000, 64_000)
        assertEquals(167_000, budget.usable)
        assertEquals(133_600, budget.warnAt)
        assertEquals(150_300, budget.compactAt)
        assertEquals(8_000, ContextBudget(64_000, 8_000).reserve)
        assertEquals(967_000, ContextBudget(1_000_000, 128_000).usable)
        assertEquals(128_000, ContextBudget.forModel(null, null).modelWindow)
    }
    @Test fun separateStopReasons() {
        val reasoning = TokenUsage(4000, 4096, 8096, reasoningTokens = 4000)
        assertEquals(StopClass.OUTPUT_CAP_REASONING, classifyStop(reasoning, "max_output_tokens", null, 20))
        assertEquals(StopClass.OUTPUT_CAP_CUT, classifyStop(reasoning.copy(reasoningTokens = 100), "length", null, 500))
        assertEquals(StopClass.CONTEXT_OVERFLOW, classifyStop(null, null, "context_length_exceeded"))
        assertEquals(StopClass.CONTEXT_OVERFLOW, classifyStop(null, null, null, promptTokens = 65_000, modelWindow = 64_000))
        assertEquals(StopClass.OTHER, classifyStop(reasoning, "content_filter", null, 20))
        assertEquals(StopClass.OTHER, classifyStop(null, null, "HTTP 429"))
    }
    @Test fun nestedUsageAndCumulativeDelta() {
        val first = readStopUsage(JSONObject("""{"input_tokens":2000,"output_tokens":100,"output_tokens_details":{"reasoning_tokens":10}}"""))!!
        val total = TokenUsage(5000, 1100, 6100, reasoningTokens = 990)
        val last = responseUsageDelta(first, total)
        assertEquals(3000, last.inputTokens)
        assertEquals(1000, last.outputTokens)
        assertEquals(980, last.reasoningTokens)
        assertEquals(StopClass.OUTPUT_CAP_REASONING, classifyStop(last, "length", null, 20))
        assertEquals(99, readStopUsage(JSONObject("""{"prompt_tokens":50,"completion_tokens":100,"completion_tokens_details":{"reasoning_tokens":99}}"""))!!.reasoningTokens)
    }
    @Test fun measureBothWireFormats() {
        val responses = measureContext("""{"input":[{"role":"user","content":"hello"}],"max_output_tokens":8000,"tools":[{"name":"read"}]}""", 64_000, null)
        assertEquals(8000, responses.budget.reserve)
        assertTrue(responses.historyTokens > 0)
        assertTrue(responses.toolTokens > 0)
        assertTrue(responses.estimated)
        val chat = measureContext("""{"messages":[{"role":"user","content":"hello"}],"max_completion_tokens":4096}""", null, null)
        assertEquals(4096, chat.budget.reserve)
        assertEquals(128_000, chat.budget.modelWindow)
    }
    @Test fun reasoningRetryStepsDown() {
        assertEquals("medium", lowerReasoningEffort("high"))
        assertEquals("low", lowerReasoningEffort("medium"))
        assertNull(lowerReasoningEffort("off"))
    }
}
