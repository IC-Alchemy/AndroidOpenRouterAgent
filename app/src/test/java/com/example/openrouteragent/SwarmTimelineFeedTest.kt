package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import com.example.openrouteragent.ui.swarm.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SwarmTimelineFeedTest {
    private var id = 0L
    private fun e(type: EventType, node: String? = "lead", body: JsonObjectBuilder.() -> Unit = {}) =
        SwarmEvent(++id, type, 1_000 * id, node, buildJsonObject(body))

    @Test fun eventsReadAsSentences() {
        val events = listOf(
            e(EventType.SPAWN) { putJsonObject("node") { put("id", "lead"); put("name", "Producer"); put("model", "m/x") } },
            e(EventType.SPAWN, "sk") { putJsonObject("node") { put("id", "sk"); put("name", "Skeptic"); put("parentId", "lead") } },
            e(EventType.TOKEN_DELTA) { put("delta", "hi") },
            e(EventType.MSG_SENT) { putJsonObject("message") { put("from", "lead"); put("to", "sk"); put("subject", "Poke"); put("text", "find holes") } },
            e(EventType.BLACKBOARD_UPDATE) { putJsonObject("item") { put("id", "b"); put("kind", "ARTIFACT"); put("title", "plan"); put("ownerNodeId", "lead"); put("version", 2) } },
            e(EventType.HUMAN_INPUT_REQUIRED) { put("nodeId", "lead"); put("question", "Q?"); put("urgency", "critical") },
            e(EventType.HUMAN_INPUT_ANSWERED) { put("requestId", "6"); put("late", true) },
            e(EventType.TOOL_END, "sk") { put("name", "send_agent_message"); put("success", false); put("error", "invalid_recipient") },
            e(EventType.STATE_CHANGE, null) { put("runStatus", "PAUSED") },
            e(EventType.RUN_COMPLETE, null) { put("status", "COMPLETED"); put("reason", "quiescent"); put("spentUsd", .012) },
        )
        val feed = feedItems(events, emptyMap())
        assertEquals(listOf("Producer joined", "Producer hired Skeptic", "Producer → Skeptic · Poke", "Producer wrote plan",
            "Producer asked you · critical", "You answered Producer · late", "Skeptic · Message failed", "Swarm paused", "Run completed"),
            feed.map { it.title })
        assertEquals(listOf(0, 1, 3, 4, 5, 6, 7, 8, 9), feed.map { it.index })
        assertEquals("Every agent finished. · $0.012", feed.last().detail)
        assertTrue(feed.first { it.title.endsWith("failed") }.failed)
        assertEquals("version 2", feed[3].detail)
        assertEquals("2:05", elapsed(125_000))
    }
}
