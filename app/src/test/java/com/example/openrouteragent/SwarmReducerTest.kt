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

    @Test fun unknownEventsAndStatesFromANewerServerAreSkipped() {
        val e = swarmJson.decodeFromString<SwarmEvent>("""{"eventId":9,"eventType":"SOMETHING_NEW","nodeId":"lead","payload":{"x":1}}""")
        assertEquals(EventType.UNKNOWN, e.eventType)
        val start = start("lead")
        val after = SwarmReducer.accept(start, e)
        assertEquals(start.snapshot!!.nodes, after.snapshot!!.nodes)
        assertEquals(9L, after.snapshot!!.lastEventId)
        val node = swarmJson.decodeFromString<SwarmNode>("""{"id":"n","state":"HIBERNATING","kind":"QUANTUM"}""")
        assertEquals(NodeState.IDLE, node.state)
        assertEquals(NodeKind.LOCAL_AGENT, node.kind)
        val change = SwarmReducer.accept(start, event(3, EventType.STATE_CHANGE, "lead", buildJsonObject { put("nodeId", "lead"); put("state", "HIBERNATING") }))
        assertEquals(NodeState.THINKING, change.snapshot!!.nodes.single().state)
    }
    @Test fun retryingMarksTheAgentUntilItsNextTurnStarts() {
        var state = SwarmReducer.accept(start("lead"), SwarmEvent(2, EventType.RETRYING, 1_000, "lead",
            buildJsonObject { put("nodeId", "lead"); put("attempt", 2); put("waitMs", 30_000); put("status", 429); put("reason", "upstream_http_429") }))
        assertEquals(RetryInfo(2, 30_000, 429, 31_000), state.snapshot!!.nodes.single().retry)
        state = SwarmReducer.accept(state, event(3, EventType.TOOL_START, "lead", buildJsonObject { put("name", "openrouter:responses"); put("turn", 4) }))
        assertNull(state.snapshot!!.nodes.single().retry)
    }
    @Test fun fallbackMarksWhichModelAnsweredThatTurn() {
        var state = SwarmReducer.accept(start("lead"), event(2, EventType.MODEL_FALLBACK, "lead",
            buildJsonObject { put("nodeId", "lead"); put("requested", "a/primary"); put("used", "b/backup"); put("turn", 3) }))
        assertEquals("b/backup", state.snapshot!!.nodes.single().answeredBy)
        state = SwarmReducer.accept(state, event(3, EventType.TOOL_START, "lead", buildJsonObject { put("name", "openrouter:responses"); put("turn", 4) }))
        assertNull(state.snapshot!!.nodes.single().answeredBy)
    }
    @Test fun runEndRecordsReasonAndResumeReopens() {
        var state = SwarmReducer.accept(start("lead"), event(2, EventType.RUN_ERROR, "lead", buildJsonObject { put("status", "FAILED"); put("reason", "upstream_http_429") }))
        assertEquals("ERROR", state.snapshot!!.run.status)
        assertEquals("upstream_http_429", state.snapshot!!.run.reason)
        state = SwarmReducer.accept(state, event(3, EventType.RUN_RESUMED, "lead", buildJsonObject { put("reason", "upstream_http_429"); put("maxBudget", 2.0); put("maxTurns", 30) }))
        val run = state.snapshot!!.run
        assertEquals(listOf("RUNNING", null), listOf(run.status, run.reason))
        assertEquals(2.0, run.maxBudget, 0.0)
        assertEquals(30, run.maxTurns)
    }

    @Test fun onlyALiveEndingEndsTheStream() {
        var state = SwarmReducer.hydrate(SwarmSnapshot(SwarmRun("r", "RUNNING"), nodes = listOf(SwarmNode("lead")), lastEventId = 10))
        state = SwarmReducer.accept(state, event(5, EventType.RUN_ERROR, "lead", buildJsonObject { put("status", "FAILED"); put("reason", "upstream_http_429") }))
        assertFalse("a continued run's old failure is history, not the end", state.ended)
        state = SwarmReducer.accept(state, event(11, EventType.RUN_COMPLETE, "lead", buildJsonObject { put("status", "COMPLETED") }))
        assertTrue(state.ended)
    }
    @Test fun retryClearsWhenTheAgentStopsOrTheRunResumes() {
        val retrying = buildJsonObject { put("nodeId", "lead"); put("attempt", 1); put("waitMs", 60_000); put("status", 429) }
        var state = SwarmReducer.accept(start("lead"), SwarmEvent(2, EventType.RETRYING, 1_000, "lead", retrying))
        state = SwarmReducer.accept(state, event(3, EventType.STATE_CHANGE, "lead", buildJsonObject { put("nodeId", "lead"); put("state", "DONE") }))
        assertNull(state.snapshot!!.nodes.single().retry)
        state = SwarmReducer.accept(state, SwarmEvent(4, EventType.RETRYING, 1_000, "lead", retrying))
        state = SwarmReducer.accept(state, event(5, EventType.RUN_RESUMED, "lead", buildJsonObject { put("reason", "x"); put("backupModel", "b/backup") }))
        assertNull(state.snapshot!!.nodes.single().retry)
        assertEquals("b/backup", state.snapshot!!.run.backupModel)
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
        // The server ends a failed run with RUN_ERROR {status: FAILED}; the app's own status for it is ERROR, the same
        // word the snapshot uses, so a live failure and a reloaded one read alike.
        assertEquals("ERROR", SwarmReducer.apply(snap, event(40, EventType.RUN_ERROR,
            payload = buildJsonObject { put("status","FAILED") })).run.status)
    }
    // An agent that answered and was cut off later must not read as failed once the run completed.
    @Test fun completedRunShowsNoLocalAgentInError() {
        val nodes = listOf(SwarmNode("lead", state = NodeState.ERROR), SwarmNode("w", kind = NodeKind.OR_SUBAGENT, state = NodeState.ERROR),
            SwarmNode("b", state = NodeState.DONE))
        val loaded = SwarmReducer.hydrate(SwarmSnapshot(SwarmRun("r", status = "COMPLETED"), nodes = nodes)).snapshot!!
        assertEquals(listOf(NodeState.DONE, NodeState.ERROR, NodeState.DONE), loaded.nodes.map { it.state })
        val live = SwarmReducer.apply(SwarmSnapshot(SwarmRun("r"), nodes = nodes), event(9, EventType.RUN_COMPLETE, "lead",
            buildJsonObject { put("status", "COMPLETED") }))
        assertEquals(NodeState.DONE, live.nodes.first { it.id == "lead" }.state)
        // A failed or stopped run keeps its errors.
        assertEquals(NodeState.ERROR, SwarmReducer.hydrate(SwarmSnapshot(SwarmRun("r", status = "ERROR"), nodes = nodes)).snapshot!!.nodes.first().state)
        assertEquals(NodeState.ERROR, SwarmReducer.apply(SwarmSnapshot(SwarmRun("r"), nodes = nodes), event(9, EventType.RUN_COMPLETE, "lead",
            buildJsonObject { put("status", "STOPPED") })).nodes.first { it.id == "lead" }.state)
    }
    @Test fun resultFileEventIsKnownAndChangesNothing() {
        val e = swarmJson.decodeFromString<SwarmEvent>("""{"eventId":3,"eventType":"FILE_WRITTEN","nodeId":"lead","payload":{"path":"a.md","size":2,"version":1}}""")
        assertEquals(EventType.FILE_WRITTEN, e.eventType)
        val snap = SwarmSnapshot(SwarmRun("r"), nodes = listOf(SwarmNode("lead", state = NodeState.THINKING)))
        assertEquals(snap.copy(lastEventId = 3), SwarmReducer.apply(snap, e))
    }
    @Test fun hostedToolCompletionPreservesDoneState() {
        val snap = SwarmSnapshot(SwarmRun("r"), nodes = listOf(SwarmNode("worker", kind = NodeKind.OR_SUBAGENT)))
        val ended = SwarmReducer.apply(snap, event(1, EventType.TOOL_END,
            payload = buildJsonObject { put("status","DONE") }))
        assertEquals(NodeState.DONE, ended.nodes.single().state)
    }
}
