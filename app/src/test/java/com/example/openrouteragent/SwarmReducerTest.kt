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

    @Test fun globalEventIdsAndTerminalStatus() {
        val events = listOf(
            event(17, EventType.SPAWN, payload = buildJsonObject { put("name","Worker") }),
            event(23, EventType.TOKEN_DELTA, payload = buildJsonObject { put("delta","hello") }),
            event(35, EventType.RUN_COMPLETE, payload = buildJsonObject { put("status","STOPPED") })
        )
        val snap = SwarmSnapshot(SwarmRun("r", status = "STOPPED"), lastEventId = 35, events = events)
        val state = SwarmReducer.hydrate(snap)
        assertEquals(3, state.events.size)
        assertEquals("hello", state.copy(replayIndex = 2).visible!!.outputs["worker"])
        assertEquals("STOPPED", state.copy(replayIndex = 3).visible!!.run.status)
        assertEquals("FAILED", SwarmReducer.apply(snap, event(40, EventType.RUN_ERROR,
            payload = buildJsonObject { put("status","FAILED") })).run.status)
    }
    @Test fun hostedToolCompletionPreservesDoneState() {
        val snap = SwarmSnapshot(SwarmRun("r"), nodes = listOf(SwarmNode("worker", kind = NodeKind.OR_SUBAGENT)))
        val ended = SwarmReducer.apply(snap, event(1, EventType.TOOL_END,
            payload = buildJsonObject { put("status","DONE") }))
        assertEquals(NodeState.DONE, ended.nodes.single().state)
    }
}
