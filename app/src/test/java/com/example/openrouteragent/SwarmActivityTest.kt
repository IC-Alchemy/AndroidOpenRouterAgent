package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import com.example.openrouteragent.ui.swarm.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SwarmActivityTest {
    private var id = 0L
    private fun e(type: EventType, node: String = "lead", ts: Long = 1000 + id * 10, body: JsonObjectBuilder.() -> Unit = {}) =
        SwarmEvent(++id, type, ts, node, buildJsonObject(body))

    @Test fun nodeEventsBecomeAChatStyleTimeline() {
        val events = listOf(
            e(EventType.TOOL_START) { put("name", "openrouter:responses"); put("turn", 1) },
            e(EventType.TOKEN_DELTA) { put("delta", "Hello ") },
            e(EventType.TOKEN_DELTA, node = "peer") { put("delta", "not mine") },
            e(EventType.TOKEN_DELTA) { put("delta", "world") },
            e(EventType.TOOL_START) { put("name", "board_write_artifact"); put("callId", "c1")
                put("args", """{"key":"code/svf.h","title":"SVF header","content":"#pragma once\n// lots of co""") },
            e(EventType.TOOL_END) { put("name", "board_write_artifact"); put("callId", "c1"); put("success", true) },
            e(EventType.TOOL_START) { put("name", "send_agent_message"); put("callId", "c2")
                put("args", """{"to_agent":"Reviewer","subject":"Please review","body":"see code/svf.h","expect_reply":true}""") },
            e(EventType.TOOL_END) { put("name", "send_agent_message"); put("callId", "c2"); put("success", false); put("error", "invalid_recipient") },
            e(EventType.TOOL_START) { put("name", "openrouter:responses"); put("turn", 2) },
            e(EventType.TOKEN_DELTA) { put("delta", "Done.") },
        )
        val progress = nodeProgress(SwarmNode("lead", "Lead", state = NodeState.DONE), events)
        assertEquals(listOf(LiveBlock.Answer("Hello world"), LiveBlock.ToolCall("c1"), LiveBlock.ToolCall("c2"), LiveBlock.Answer("Done.")),
            progress.timeline)
        assertEquals(LiveTool("c1", "Write artifact", "completed", "code/svf.h · SVF header"), progress.tool("c1"))
        assertEquals(LiveTool("c2", "Message", "failed", "to Reviewer · Please review · see code/svf.h · invalid recipient"), progress.tool("c2"))
        assertEquals("2 tool calls · Write artifact, Message · 1 failed", toolGroupSummary(progress.tools))
        assertEquals(1000L, progress.started)
    }

    @Test fun thinkingNodeShowsThinkingAfterItsLastTool() {
        val events = listOf(
            e(EventType.TOOL_START) { put("name", "read_agent_inbox"); put("callId", "c1"); put("args", """{"unread_only":true}""") },
            e(EventType.TOOL_START) { put("name", "openrouter:responses"); put("turn", 2) },
        )
        val progress = nodeProgress(SwarmNode("lead", "Lead", state = NodeState.THINKING), events)
        assertEquals("reasoning", progress.phase)
        assertEquals("in_progress", progress.tool("c1")!!.status)
        assertNull(progress.tool("c1")!!.detail)
    }

    @Test fun oldEventsWithoutArgsStillRead() {
        assertNull(swarmToolDetail("board_write_artifact", null))
        assertEquals("Ask you", swarmToolName("request_human_input"))
        assertEquals("web search", swarmToolName("openrouter:web_search"))
        assertEquals("skeptic · find the hole", swarmToolDetail("spawn_local_agent", """{"catalog_id":"skeptic","initial_task":"find the hole"}"""))
    }

    @Test fun toolsCutOffByAnEndedAgentShowAsStoppedNotSpinning() {
        val events = listOf(e(EventType.TOOL_START) { put("name", "request_human_input"); put("callId", "q1") })
        assertEquals("stopped", nodeProgress(SwarmNode("lead", "Lead", state = NodeState.ERROR), events).tool("q1")!!.status)
        assertEquals("in_progress", nodeProgress(SwarmNode("lead", "Lead", state = NodeState.WAITING_HUMAN), events).tool("q1")!!.status)
    }
}
