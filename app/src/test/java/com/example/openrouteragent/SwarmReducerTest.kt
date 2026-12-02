package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SwarmReducerTest {
    private fun event(id: Long, type: EventType, node: String = "worker", payload: JsonObject = buildJsonObject {}) =
        SwarmEvent(id, type, nodeId = node, payload = payload)
    @Test fun hydrateAndDeduplicate() {
        val start = SwarmSnapshot(SwarmRun("r"), nodes = listOf(SwarmNode("lead")), lastEventId = 5)
        val state = SwarmReducer.hydrate(start)
        assertEquals(start, state.snapshot)
        assertEquals(state, SwarmReducer.accept(state, event(5, EventType.SPAWN)))
    }
    @Test fun suspendResumeAndReplay() {
        var state = SwarmReducer.hydrate(SwarmSnapshot(SwarmRun("r")))
        state = SwarmReducer.accept(state, event(1, EventType.SUBAGENT_SUSPEND, payload = buildJsonObject { put("parentId","lead") }))
        assertEquals(NodeKind.OR_SUBAGENT, state.snapshot!!.nodes.single().kind)
        state = SwarmReducer.accept(state, event(2, EventType.SUBAGENT_RESUME))
        assertEquals(NodeState.THINKING, state.snapshot!!.nodes.single().state)
        assertEquals(NodeState.SUSPENDED, state.copy(replayIndex = 1).visible!!.nodes.single().state)
        assertTrue(state.copy(replayIndex = 0).visible!!.nodes.isEmpty())
    }
    @Test fun modelSwapUpdatesNodeModelOnly() {
        val lead = SwarmNode("lead", "Lead", model = "old/model", state = NodeState.WAITING_PEER, costUsd = .25, promptTokens = 10)
        var state = SwarmReducer.hydrate(SwarmSnapshot(SwarmRun("r"), nodes = listOf(lead), lastEventId = 1))
        state = SwarmReducer.accept(state, event(2, EventType.STATE_CHANGE, node = "lead",
            payload = buildJsonObject { put("nodeId","lead"); put("model","new/model"); put("previousModel","old/model") }))
        assertEquals(lead.copy(model = "new/model"), state.snapshot!!.nodes.single())
        assertEquals("old/model", state.copy(replayIndex = 0).visible!!.nodes.single().model)
    }
}
