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
        assertEquals(0L, state.cursor)
        // Event 5 is already in the snapshot: it is kept as history for replay, never applied twice.
        val history = SwarmReducer.accept(state, event(5, EventType.SPAWN))
        assertEquals(start, history.snapshot)
        assertEquals(listOf(5L), history.events.map { it.eventId })
        assertEquals(5L, history.cursor)
        assertEquals(history, SwarmReducer.accept(history, event(5, EventType.SPAWN)))
    }
    @Test fun historyBeforeSnapshotRebuildsReplayFromTheStart() {
        val lead = SwarmNode("lead", "Lead", state = NodeState.DONE, costUsd = .5)
        var state = SwarmReducer.hydrate(SwarmSnapshot(SwarmRun("r", spent = .5), nodes = listOf(lead), lastEventId = 30))
        state = SwarmReducer.accept(state, event(12, EventType.SPAWN, "lead", buildJsonObject { put("name", "Lead") }))
        state = SwarmReducer.accept(state, event(17, EventType.STATE_CHANGE, "lead", buildJsonObject { put("nodeId", "lead"); put("state", "THINKING") }))
        assertEquals(listOf(lead), state.snapshot!!.nodes)
        state = SwarmReducer.accept(state, event(31, EventType.TOKEN_DELTA, "lead", buildJsonObject { put("delta", "hi") }))
        assertEquals("hi", state.snapshot!!.outputs["lead"])
        assertEquals(listOf(12L, 17L, 31L), state.events.map { it.eventId })
        assertTrue(state.copy(replayIndex = 0).visible!!.nodes.isEmpty())
        assertEquals(0.0, state.copy(replayIndex = 0).visible!!.run.spent, 0.0)
        assertEquals(NodeState.THINKING, state.copy(replayIndex = 2).visible!!.nodes.single().state)
        assertEquals(31L, state.cursor)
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
    private fun ask(id: Long, node: String, request: String, urgency: String = "important") = event(id, EventType.HUMAN_INPUT_REQUIRED, node,
        buildJsonObject { put("nodeId", node); put("question", "Q$request?"); putJsonArray("options") { add("a") }; put("urgency", urgency)
            put("assumption", "assume $request"); put("expiresAt", if (urgency == "important") JsonPrimitive(99L) else JsonNull); put("requestId", request) })
    private fun reply(id: Long, type: EventType, node: String, request: String) = event(id, type, node,
        buildJsonObject { put("requestId", request); put("nodeId", node) })
    private fun start(vararg nodes: String) = SwarmReducer.hydrate(SwarmSnapshot(SwarmRun("r"), nodes = nodes.map { SwarmNode(it, state = NodeState.THINKING) }, lastEventId = 1))
    @Test fun fyiQuestionDoesNotBlockNode() {
        val state = SwarmReducer.accept(start("lead"), ask(2, "lead", "2", "fyi"))
        assertEquals(NodeState.THINKING, state.snapshot!!.nodes.single().state)
        val q = state.snapshot!!.pending.single()
        assertEquals(HumanInput("lead", "Q2?", listOf("a"), "2", "fyi", "assume 2", null, false), q)
    }
    @Test fun importantQuestionBlocksNodeWithExpiry() {
        val state = SwarmReducer.accept(start("lead"), ask(2, "lead", "2"))
        assertEquals(NodeState.WAITING_HUMAN, state.snapshot!!.nodes.single().state)
        assertEquals(99L, state.snapshot!!.pending.single().expiresAt)
    }
    @Test fun twoQuestionsFromOneNodeBothPending() {
        var state = SwarmReducer.accept(start("lead"), ask(2, "lead", "2", "fyi"))
        state = SwarmReducer.accept(state, ask(3, "lead", "3"))
        assertEquals(listOf("2", "3"), state.snapshot!!.pending.map { it.requestId })
    }
    @Test fun expiredMarksNotRemoves() {
        var state = SwarmReducer.accept(start("lead"), ask(2, "lead", "2"))
        state = SwarmReducer.accept(state, reply(3, EventType.HUMAN_INPUT_EXPIRED, "lead", "2"))
        assertTrue(state.snapshot!!.pending.single().expired)
    }
    @Test fun answeredRemovesOnlyThatRequest() {
        var state = SwarmReducer.accept(start("lead", "peer"), ask(2, "lead", "2", "fyi"))
        state = SwarmReducer.accept(state, ask(3, "peer", "3", "critical"))
        state = SwarmReducer.accept(state, reply(4, EventType.HUMAN_INPUT_ANSWERED, "lead", "2"))
        assertEquals(listOf("3"), state.snapshot!!.pending.map { it.requestId })
    }
    @Test fun runEndClearsPending() {
        for (end in listOf(EventType.RUN_COMPLETE, EventType.RUN_ERROR)) {
            var state = SwarmReducer.accept(start("lead"), ask(2, "lead", "2", "fyi"))
            state = SwarmReducer.accept(state, reply(3, EventType.HUMAN_INPUT_EXPIRED, "lead", "2"))
            state = SwarmReducer.accept(state, event(4, end, "lead"))
            assertTrue(state.snapshot!!.pending.isEmpty())
        }
    }
    @Test fun stateChangeKeepsPending() {
        var state = SwarmReducer.accept(start("lead"), ask(2, "lead", "2"))
        state = SwarmReducer.accept(state, event(3, EventType.STATE_CHANGE, "lead", buildJsonObject { put("nodeId", "lead"); put("state", "THINKING") }))
        assertEquals(1, state.snapshot!!.pending.size)
        assertEquals(NodeState.THINKING, state.snapshot!!.nodes.single().state)
    }
}
