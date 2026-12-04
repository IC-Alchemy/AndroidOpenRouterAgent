package com.example.openrouteragent.data.swarm

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

internal object SwarmReducer {
    /**
     * The snapshot is the live state. The server usually sends no history with it, so the stream is read from the start:
     * events up to the snapshot's lastEventId are kept for replay only (never applied twice), and the replay baseline
     * becomes the run's empty start once the first of them arrives.
     * A snapshot that does carry the complete ordered history (it starts at the run's SPAWN and ends at lastEventId;
     * global event ids may have gaps, so contiguity is not required) seeds replay right away.
     */
    fun hydrate(snapshot: SwarmSnapshot): SwarmUiState {
        val live = settle(snapshot.copy(events = emptyList()))
        val history = snapshot.events.distinctBy { it.eventId }.sortedBy { it.eventId }
        if (history.firstOrNull()?.eventType != EventType.SPAWN || history.lastOrNull()?.eventId != snapshot.lastEventId) return SwarmUiState(live, live)
        val start = SwarmSnapshot(snapshot.run.copy(status = "RUNNING", spent = 0.0, totalTokens = 0, activeCoroutines = null))
        return SwarmUiState(live, start, history, history = true)
    }
    /**
     * A run that completed has no failed agents: an agent that answered and was then cut off (a server restart, the run
     * finishing around it) is shown as done. Hosted workers keep their own outcome, and a failed or stopped run is left as it is.
     */
    fun settle(s: SwarmSnapshot): SwarmSnapshot = if (s.run.status != "COMPLETED") s
        else s.copy(nodes = s.nodes.map { if (it.kind == NodeKind.LOCAL_AGENT && it.state == NodeState.ERROR) it.copy(state = NodeState.DONE) else it })
    fun accept(state: SwarmUiState, event: SwarmEvent): SwarmUiState {
        val current = state.snapshot ?: return state
        if (event.eventId <= state.cursor) return state
        if (event.eventId <= current.lastEventId) {
            val baseline = if (state.history) state.baseline else SwarmSnapshot(current.run.copy(status = "RUNNING", spent = 0.0,
                totalTokens = 0, activeCoroutines = null))
            return state.copy(baseline = baseline, events = (if (state.history) state.events else emptyList()) + event, history = true)
        }
        return state.copy(snapshot = apply(current, event), events = state.events + event)
    }
    fun apply(s: SwarmSnapshot, e: SwarmEvent): SwarmSnapshot {
        val p = e.payload
        val id = e.nodeId ?: p.str("nodeId") ?: p.str("id")
        var nodes = s.nodes
        var run = s.run
        var messages = s.messages
        var blackboard = s.blackboard
        var outputs = s.outputs
        var pending = s.pending
        fun change(transform: (SwarmNode) -> SwarmNode) {
            if (id == null) return
            val existing = nodes.find { it.id == id } ?: SwarmNode(id, p.str("name") ?: id,
                if (e.eventType in setOf(EventType.SUBAGENT_SUSPEND,EventType.SUBAGENT_RESUME)) NodeKind.OR_SUBAGENT else NodeKind.LOCAL_AGENT,
                p.str("parentId"), p.str("model").orEmpty())
            nodes = nodes.filterNot { it.id == id } + transform(existing)
        }
        when (e.eventType) {
            EventType.SPAWN -> {
                val node = p.read<SwarmNode>("node") ?: id?.let {
                    SwarmNode(it, p.str("name") ?: it, p.str("kind")?.let { k -> NodeKind.entries.firstOrNull { it.name == k } } ?: NodeKind.LOCAL_AGENT,
                        p.str("parentId"), p.str("model").orEmpty())
                }
                if (node != null) nodes = nodes.filterNot { it.id == node.id } + node
            }
            EventType.STATE_CHANGE -> {
                p.str("state")?.let { s -> NodeState.entries.firstOrNull { it.name == s } }?.let { state -> change { it.copy(state = state,
                    retry = if (state == NodeState.PAUSED || state == NodeState.DONE || state == NodeState.ERROR) null else it.retry,
                    contextUtilization = p.num("contextUtilization") ?: it.contextUtilization) } }
                p.str("model")?.let { model -> change { it.copy(model = model) } } // SWAP_MODEL takes effect on the server
                p.str("runStatus")?.let { run = run.copy(status = it) }
            }
            EventType.MSG_SENT -> {
                val message = p.read<AgentMessage>("message") ?: AgentMessage(p.str("from") ?: id.orEmpty(),
                    p.str("to").orEmpty(), p.str("subject").orEmpty(), p.str("text").orEmpty(), e.timestamp)
                messages = messages + message
            }
            // A model call starting ends any retry wait and clears the last turn's fallback mark.
            EventType.TOOL_START -> change { if (p.str("name") == "openrouter:responses") it.copy(state = NodeState.THINKING, retry = null, answeredBy = null)
                else it.copy(state = NodeState.TOOL_CALL) }
            EventType.RETRYING -> change { it.copy(retry = RetryInfo(p.long("attempt")?.toInt() ?: 1, p.long("waitMs") ?: 0,
                p.long("status")?.toInt(), e.timestamp + (p.long("waitMs") ?: 0))) }
            EventType.MODEL_FALLBACK -> p.str("used")?.let { used -> change { it.copy(answeredBy = used) } }
            EventType.RUN_RESUMED -> { run = run.copy(status = "RUNNING", reason = null, maxBudget = p.num("maxBudget") ?: run.maxBudget,
                maxTurns = p.long("maxTurns")?.toInt() ?: run.maxTurns, backupModel = if (p.containsKey("backupModel")) p.str("backupModel") else run.backupModel)
                nodes = nodes.map { it.copy(retry = null) } }
            // A result file changes nothing on screen here; the repository fetches the result when it sees one.
            EventType.FILE_WRITTEN, EventType.UNKNOWN -> Unit
            // A hosted worker reports how it ended; a local agent's own model call carries no such status and keeps thinking.
            EventType.TOOL_END -> change { it.copy(state = when (p.str("status")) {
                "DONE" -> NodeState.DONE
                "ERROR" -> NodeState.ERROR
                else -> NodeState.THINKING
            }) }
            EventType.SUBAGENT_SUSPEND -> change { it.copy(state = NodeState.SUSPENDED) }
            EventType.SUBAGENT_RESUME -> change { it.copy(state = NodeState.THINKING) }
            EventType.TOKEN_DELTA -> if (id != null) {
                outputs = outputs + (id to (outputs[id].orEmpty() + p.str("delta").orEmpty()))
            }
            EventType.COST_TICK -> {
                if (id != null) change { it.copy(costUsd = p.num("costUsd") ?: it.costUsd,
                    promptTokens = p.long("promptTokens") ?: it.promptTokens,
                    completionTokens = p.long("completionTokens") ?: it.completionTokens,
                    contextUtilization = p.num("contextUtilization") ?: it.contextUtilization) }
                run = run.copy(spent = p.num("spent") ?: run.spent, totalTokens = p.long("totalTokens") ?: run.totalTokens,
                    activeCoroutines = p.long("activeCoroutines")?.toInt() ?: run.activeCoroutines)
            }
            EventType.BLACKBOARD_UPDATE -> {
                val item = p.read<BlackboardItem>("item")
                if (item != null) blackboard = blackboard.filterNot { it.id == item.id } + item
            }
            // Questions are keyed by requestId: one node may have several (fyi ones don't block it).
            EventType.HUMAN_INPUT_REQUIRED -> if (id != null) {
                val urgency = p.str("urgency") ?: "important"
                val question = HumanInput(id, p.str("question").orEmpty(), p.read<List<String>>("options").orEmpty(),
                    p.str("requestId") ?: e.eventId.toString(), urgency, p.str("assumption"), p.long("expiresAt"))
                pending = pending.filterNot { it.requestId == question.requestId } + question
                if (urgency != "fyi") change { it.copy(state = NodeState.WAITING_HUMAN) }
            }
            EventType.HUMAN_INPUT_EXPIRED -> p.str("requestId")?.let { request ->
                pending = pending.map { if (it.requestId == request) it.copy(expired = true) else it }
            }
            EventType.HUMAN_INPUT_ANSWERED -> p.str("requestId")?.let { request -> pending = pending.filterNot { it.requestId == request } }
            EventType.RUN_COMPLETE -> { run = run.copy(status = if (p.str("status") == "STOPPED") "STOPPED" else "COMPLETED", reason = p.str("reason"))
                pending = emptyList(); nodes = nodes.map { it.copy(retry = null) } }
            EventType.RUN_ERROR -> { run = run.copy(status = "ERROR", reason = p.str("reason")); pending = emptyList(); nodes = nodes.map { it.copy(retry = null) } }
        }
        val next = s.copy(run = run, nodes = nodes, messages = messages, blackboard = blackboard,
            outputs = outputs, pending = pending, lastEventId = e.eventId)
        return if (e.eventType == EventType.RUN_COMPLETE) settle(next) else next
    }
}
internal class SwarmRepository(private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(SwarmUiState())
    val state = mutable.asStateFlow()
    private var stream: Job? = null
    private var api: SwarmApiClient? = null
    private var generation = 0L
    private val results = MutableStateFlow(SwarmResultState())
    /** The attached run's end result, fetched when the run ends and whenever an agent writes a result file. */
    val result = results.asStateFlow()
    private var resultWatch: Job? = null
    private var resultFetch: Job? = null
    fun attach(client: SwarmApiClient, id: String, preserve: Boolean = false) {
        val epoch = ++generation
        stream?.cancel()
        api = client
        if (!preserve || mutable.value.snapshot?.run?.id != id) mutable.value = SwarmUiState()
        if (!preserve || results.value.runId != id) { resultFetch?.cancel(); results.value = SwarmResultState(runId = id) }
        watchResult(client, id, epoch)
        stream = scope.launch {
            var backoff = 500L
            while (isActive && epoch == generation) {
                try {
                    if (mutable.value.snapshot == null) {
                        val fresh = client.snapshot(id)
                        ensureActive()
                        if (epoch != generation) break
                        mutable.value = SwarmReducer.hydrate(fresh)
                    }
                    val loaded = mutable.value
                    if (loaded.snapshot?.run?.status in setOf("COMPLETED","FAILED","ERROR","STOPPED","CANCELLED") &&
                        loaded.cursor >= (loaded.snapshot?.lastEventId ?: 0)) break
                    // From the last event received (0 at first), so replay gets the run's full history.
                    SwarmSseClient(client).stream(id, loaded.cursor).collect { update ->
                        ensureActive()
                        if (epoch != generation) throw CancellationException("Superseded stream")
                        when (update) {
                            SwarmStreamUpdate.Open -> mutable.update { it.copy(connected = true, error = null) }
                            is SwarmStreamUpdate.Event -> {
                                mutable.update { SwarmReducer.accept(it, update.value) }
                                backoff = 500L
                                // Close only on an ending that was applied live; a continued run replays its old failure as history.
                                if (update.value.eventType in setOf(EventType.RUN_COMPLETE, EventType.RUN_ERROR) && mutable.value.ended) throw Terminal()
                            }
                        }
                    }
                } catch (_: Terminal) { break }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { if (epoch == generation) mutable.update { it.copy(error = "Connection lost; retrying from last applied event.") } }
                finally { if (epoch == generation) mutable.update { it.copy(connected = false) } }
                delay(backoff); backoff = (backoff * 2).coerceAtMost(30_000)
            }
        }
    }
    fun disconnect() { generation++; stream?.cancel(); stream = null; api = null; mutable.value = SwarmUiState()
        resultWatch?.cancel(); resultFetch?.cancel(); results.value = SwarmResultState() }
    /** Fetches the result again, e.g. after a failed load. */
    fun refreshResult() { val client = api ?: return; val id = state.value.snapshot?.run?.id ?: return; fetchResult(client, id, generation) }

    /**
     * Asks for the result once the run has ended, and again after agents write files (a burst of writes, or the history
     * streaming in, is one fetch). A live run that has written nothing yet asks nothing.
     */
    @OptIn(FlowPreview::class)
    private fun watchResult(client: SwarmApiClient, id: String, epoch: Long) {
        resultWatch?.cancel()
        resultWatch = scope.launch {
            mutable.map { ui -> ui.snapshot?.takeIf { it.run.id == id }?.let { snap ->
                val written = ui.events.count { it.eventType == EventType.FILE_WRITTEN }
                if (ui.ended || written > 0) Triple(ui.ended, written, snap.run.status) else null
            } }.distinctUntilChanged().filterNotNull().debounce(700).collect { if (epoch == generation) fetchResult(client, id, epoch) }
        }
    }
    private fun fetchResult(client: SwarmApiClient, id: String, epoch: Long) {
        resultFetch?.cancel()
        resultFetch = scope.launch {
            results.update { it.copy(runId = id, loading = true, error = null) }
            try {
                val fetched = client.result(id)
                if (epoch == generation) results.value = SwarmResultState(runId = id, result = fetched)
            } catch (e: CancellationException) { throw e }
            catch (e: SwarmHttpException) {
                // Fastify answers an unknown route with 404 "Not Found"; this server's own 404 says run_not_found.
                if (epoch == generation) results.update { if (e.code == 404 && e.error != "run_not_found") it.copy(loading = false, unsupported = true)
                    else it.copy(loading = false, error = "Couldn't load the result (server HTTP ${e.code}).") }
            } catch (_: Exception) {
                if (epoch == generation) results.update { it.copy(loading = false, error = "Couldn't load the result. Check the connection and try again.") }
            }
        }
    }
    fun replay(index: Int?) { mutable.update { it.copy(replayIndex = index?.coerceIn(0, it.events.size)) } }
    suspend fun interject(action: SwarmInterject) { requireNotNull(api).interject(requireNotNull(state.value.snapshot).run.id, action) }
    suspend fun stop() { requireNotNull(api).stop(requireNotNull(state.value.snapshot).run.id) }
    private class Terminal : Exception()
}
