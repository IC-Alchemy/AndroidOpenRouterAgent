package com.example.openrouteragent.data.swarm

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal val swarmJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
@Serializable enum class NodeKind { LOCAL_AGENT, OR_SUBAGENT, OR_ADVISOR }
@Serializable enum class NodeState { IDLE, THINKING, TOOL_CALL, SUSPENDED, WAITING_PEER, WAITING_HUMAN, PAUSED, DONE, ERROR }
@Serializable enum class EventType { SPAWN, STATE_CHANGE, MSG_SENT, TOOL_START, TOOL_END, SUBAGENT_SUSPEND, SUBAGENT_RESUME, TOKEN_DELTA, COST_TICK, BLACKBOARD_UPDATE, HUMAN_INPUT_REQUIRED, RUN_COMPLETE, RUN_ERROR }
@Serializable data class SwarmNode(val id: String, val name: String = id, val kind: NodeKind = NodeKind.LOCAL_AGENT,
    val parentId: String? = null, val model: String = "", val state: NodeState = NodeState.IDLE,
    val contextUtilization: Double? = null, val costUsd: Double = 0.0, val promptTokens: Long = 0,
    val completionTokens: Long = 0, val unreadCount: Int = 0)
@Serializable data class AgentMessage(val from: String, val to: String, val subject: String = "", val text: String = "", val timestamp: Long = 0)
@Serializable data class BlackboardItem(val id: String, val kind: String = "TASK", val title: String = id, val content: String = "")
@Serializable data class HumanInput(val nodeId: String, val question: String, val options: List<String> = emptyList(), val requestId: String? = null)
@Serializable data class SwarmRun(val id: String, val status: String = "RUNNING", val goal: String = "", val maxBudget: Double = .5,
    val spent: Double = 0.0, val totalTokens: Long = 0, val activeCoroutines: Int? = null)
@Serializable data class SwarmEvent(val eventId: Long, val eventType: EventType, val timestamp: Long = 0,
    val nodeId: String? = null, val payload: JsonObject = buildJsonObject {})
@Serializable data class SwarmSnapshot(val run: SwarmRun, val nodes: List<SwarmNode> = emptyList(),
    val messages: List<AgentMessage> = emptyList(), val blackboard: List<BlackboardItem> = emptyList(),
    val outputs: Map<String, String> = emptyMap(), val pending: List<HumanInput> = emptyList(),
    val lastEventId: Long = 0, val events: List<SwarmEvent> = emptyList())
// The plan-review fields (role, description, isNew, proposalId, originalPrompt) are left out of the JSON
// when unset, so a direct launch sends exactly the same body as before plan review existed.
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class SwarmAgentSpec(val id: String, val name: String, val model: String,
    val kind: NodeKind = NodeKind.LOCAL_AGENT, val entrypoint: Boolean = false, val instructions: String = "",
    val tools: List<JsonObject> = emptyList(), val enableAdvisor: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val role: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val description: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val isNew: Boolean? = null,
    /** A library agent the server picked; the server uses its own prompt and adds [instructions] as extra direction. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val catalogId: String? = null)
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class SwarmLaunch(val goal: String, val maxBudget: Double = .5, val maxTurns: Int = 12, val agents: List<SwarmAgentSpec>,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val proposalId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val originalPrompt: String? = null)

/** Body of POST /v1/swarms/proposals. See docs/swarm-plan-review.md. */
@Serializable data class SwarmProposalRequest(val prompt: String, val maxBudget: Double = .5, val maxTurns: Int = 12,
    val defaultModel: String = "")
/** One agent the server suggests: an existing agent it picked (isNew = false) or one it made for this prompt. */
@Serializable data class ProposedAgent(val id: String = "", val name: String = id, val role: String = "",
    val description: String = "", val isNew: Boolean = false, val model: String = "", val instructions: String = "",
    val entrypoint: Boolean = false, val tools: List<JsonObject> = emptyList(), val enableAdvisor: Boolean = false,
    val catalogId: String? = null)
/** Response of POST /v1/swarms/proposals: the improved plan and the proposed team, shown to the user once. */
@Serializable data class SwarmProposal(val proposalId: String? = null, val originalPrompt: String = "",
    val improvedPlan: String = "", val agents: List<ProposedAgent> = emptyList())
/** A proposal plus the request that produced it, kept so the review survives the sheet being closed. */
data class SwarmDraft(val request: SwarmProposalRequest, val proposal: SwarmProposal)

private val unsafeId = Regex("[^a-z0-9_-]+")
internal fun agentIdFor(name: String): String = name.trim().lowercase().replace(unsafeId, "_").trim('_').take(40).ifBlank { "agent" }
/** The swarm server's rule for agent names. */
private val agentName = Regex("[A-Za-z0-9_ -]+")

/**
 * Turns what the user approved into the launch request. The approved plan becomes the run's goal and the
 * approved agents become the team, in order. Exactly one agent is the entrypoint (the first flagged one,
 * else the first agent), ids are unique, and a blank model falls back to [defaultModel]. Names follow the server's
 * rule (letters, digits, spaces, _ and -) and are unique ignoring case. A library agent ([ProposedAgent.catalogId])
 * keeps its server-side prompt, so only the user's own instructions are sent and blank means none.
 */
internal fun SwarmProposal.toLaunch(plan: String, team: List<ProposedAgent>, maxBudget: Double, maxTurns: Int,
    defaultModel: String): SwarmLaunch {
    require(plan.isNotBlank()) { "The plan is empty." }
    require(team.isNotEmpty()) { "Add at least one agent." }
    require(maxBudget.isFinite() && maxBudget > 0 && maxTurns > 0) { "Set a budget and turn limit." }
    val entry = team.indexOfFirst { it.entrypoint }.coerceAtLeast(0)
    val used = mutableSetOf<String>()
    val names = mutableSetOf<String>()
    val specs = team.mapIndexed { i, agent ->
        val model = agent.model.trim().ifBlank { defaultModel.trim() }
        require(model.isNotBlank()) { "Choose a model for ${agent.name.ifBlank { "every agent" }}." }
        val base = agent.id.trim().ifBlank { agentIdFor(agent.name) }
        var id = base
        var n = 2
        while (!used.add(id)) id = "$base-${n++}"
        val name = agent.name.trim().ifBlank { id }
        require(agentName.matches(name)) { "\"$name\" can only use letters, numbers, spaces, _ and -." }
        require(names.add(name.lowercase())) { "Two agents are named $name. Rename one." }
        val role = agent.role.trim()
        val description = agent.description.trim()
        val catalogId = agent.catalogId?.trim()?.takeIf { it.isNotEmpty() }
        val instructions = if (catalogId != null) agent.instructions.trim() else agent.instructions.trim().ifBlank {
            listOf(if (role.isNotEmpty()) "You are $name, the $role." else "You are $name.", description)
                .filter { it.isNotEmpty() }.joinToString(" ")
        }
        SwarmAgentSpec(id, name, model, entrypoint = i == entry, instructions = instructions, tools = agent.tools,
            enableAdvisor = agent.enableAdvisor, role = role.ifEmpty { null }, description = description.ifEmpty { null },
            isNew = agent.isNew, catalogId = catalogId)
    }
    return SwarmLaunch(plan.trim(), maxBudget, maxTurns, specs, proposalId = proposalId?.takeIf { it.isNotBlank() },
        originalPrompt = originalPrompt.trim().ifEmpty { null })
}
@Serializable data class SwarmInterject(val action: String, val nodeId: String? = null, val text: String? = null,
    val requestId: String? = null, val model: String? = null)
@Serializable data class SwarmHealth(val status: String = "ok", val activeRuns: Int = 0)
data class SwarmServer(val baseUrl: String = "", val secret: String = "") {
    override fun toString() = "SwarmServer(redacted)"
}
data class SwarmUiState(val snapshot: SwarmSnapshot? = null, val baseline: SwarmSnapshot? = null,
    val events: List<SwarmEvent> = emptyList(), val connected: Boolean = false, val busy: Boolean = false,
    val error: String? = null, val replayIndex: Int? = null) {
    val visible: SwarmSnapshot? get() = replayIndex?.let { index ->
        baseline?.let { start -> events.take(index).fold(start, SwarmReducer::apply) }
    } ?: snapshot
    val replayEvents: List<SwarmEvent> get() = replayIndex?.let { events.take(it) } ?: events
}
internal fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.num(key: String): Double? = (get(key) as? JsonPrimitive)?.doubleOrNull
internal fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull
internal inline fun <reified T> JsonObject.read(key: String): T? = get(key)?.let { swarmJson.decodeFromJsonElement<T>(it) }
