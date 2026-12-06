package com.example.openrouteragent

import org.junit.Assert.assertEquals
import org.junit.Test

class ReplyHeaderTest {
    private fun entry(
        model: String? = null,
        usage: TokenUsage? = null,
        tokensPerSecond: Double? = null,
        toolActivity: List<ToolActivity> = emptyList(),
        shellSteps: List<ShellExecutionStep> = emptyList(),
        citations: List<WebCitation> = emptyList(),
        durationMillis: Long? = null,
        contextPercent: Int? = null,
        step: Int? = null,
    ) = ChatEntry(id = "r1", isUser = false, text = "Answer", modelUsed = model, usage = usage,
        tokensPerSecond = tokensPerSecond, toolActivity = toolActivity, shellSteps = shellSteps,
        citations = citations, durationMillis = durationMillis, contextPercent = contextPercent, step = step)

    private fun List<ReplyHeaderFact>.texts() = map { it.text }

    @Test
    fun durationsReadAsSecondsThenMinutesAndSeconds() {
        assertEquals("0s", formatDuration(-5))
        assertEquals("41s", formatDuration(41_400))
        assertEquals("1m 12s", formatDuration(72_000))
    }

    @Test
    fun modelNamesLoseTheirProviderPrefix() {
        assertEquals("claude-3.7-sonnet", modelShortName("anthropic/claude-3.7-sonnet"))
        assertEquals("local", modelShortName("local"))
    }

    @Test
    fun aReplyWithNothingToReportHasNoFacts() {
        assertEquals(emptyList<ReplyHeaderFact>(), replyHeaderFacts(entry()))
    }

    @Test
    fun factsComeInDrawingOrderWhateverTheUserPicked() {
        val facts = replyHeaderFacts(
            entry(
                model = "anthropic/claude-3.7-sonnet",
                usage = TokenUsage(inputTokens = 400, outputTokens = 1000, totalTokens = 1400, cost = 0.0042,
                    cachedTokens = 120, reasoningTokens = 80),
                tokensPerSecond = 42.0,
                durationMillis = 41_000,
                contextPercent = 42,
                step = 3,
            )
        )
        assertEquals(
            listOf("claude-3.7-sonnet", "42 tok/s", "$0.0042", "1400 tok", "400 in / 1000 out", "120 cached",
                "80 reasoning", "41s", "ctx 42%", "step 3"),
            facts.texts(),
        )
        // The user picked them in another order; the line is still drawn in reading order.
        val reversed = ReplyHeaderField.entries.map { it.key }.reversed()
        assertEquals(facts.texts(), facts.selectedFields(reversed).texts())
    }

    @Test
    fun fieldsWithNothingToShowAreLeftOut() {
        val facts = replyHeaderFacts(
            entry(
                model = "  ",
                usage = TokenUsage(inputTokens = 10, outputTokens = 20, totalTokens = 30),
                durationMillis = 0,
                step = 1,
            )
        )
        assertEquals(listOf("30 tok", "10 in / 20 out"), facts.texts())
    }

    @Test
    fun countsAreSingularOrPlural() {
        val tool = ToolActivity(name = "shell", status = "completed", detail = null)
        val step = ShellExecutionStep(containerId = "c", commands = listOf("ls"), results = emptyList(), files = emptyList())
        val facts = replyHeaderFacts(
            entry(toolActivity = listOf(tool), shellSteps = listOf(step),
                citations = listOf(WebCitation("One", "https://example.com")))
        )
        assertEquals(listOf("1 tool call", "1 sandbox run", "1 source"), facts.texts())

        val many = replyHeaderFacts(
            entry(toolActivity = listOf(tool, tool), shellSteps = listOf(step, step),
                citations = listOf(WebCitation("One", "https://example.com"), WebCitation("Two", "https://example.org")))
        )
        assertEquals(listOf("2 tool calls", "2 sandbox runs", "2 sources"), many.texts())
    }

    @Test
    fun onlyTheChosenFieldsAreDrawnAndUnknownKeysAreIgnored() {
        val facts = replyHeaderFacts(entry(model = "openai/gpt-5", tokensPerSecond = 9.5,
            usage = TokenUsage(inputTokens = 1, outputTokens = 2, totalTokens = 3, cost = 0.5)))
        assertEquals(listOf("gpt-5", "9.5 tok/s", "$0.50"), facts.selectedFields(DEFAULT_REPLY_HEADER_FIELDS).texts())
        assertEquals(listOf("3 tok"), facts.selectedFields(listOf("totalTokens", "removedField")).texts())
        assertEquals(emptyList<ReplyHeaderFact>(), facts.selectedFields(emptyList()))
    }

    @Test
    fun aScreenReaderHearsTheWholeLineAsOneSentence() {
        val facts = replyHeaderFacts(entry(model = "openai/gpt-5", tokensPerSecond = 42.0,
            usage = TokenUsage(inputTokens = 1, outputTokens = 2, totalTokens = 3, cost = 0.5)))
        assertEquals(
            "Model openai/gpt-5, Speed 42 tok/s, Cost \$0.50, 3 tokens total, 1 tokens in, 2 tokens out",
            facts.spokenSummary(),
        )
    }

    @Test
    fun theLiveLineReadsTheStreamingRateAndMarksAnEstimatedTotal() {
        val progress = AgentProgress(started = 1_000L, model = "openai/gpt-5", step = 2,
            rate = TokenRate(lastRate = 42.0, total = 1_300, unreported = 100))
        val facts = liveReplyHeaderFacts(progress, now = 42_000L)
        assertEquals(listOf("gpt-5", "42 tok/s", "~1.4k tok", "41s", "step 2"), facts.texts())
    }
}
