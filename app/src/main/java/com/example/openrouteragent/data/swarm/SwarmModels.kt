package com.example.openrouteragent.data.swarm

import kotlinx.serialization.Serializable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*

internal val swarmJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
/**
 * Decodes an enum by name and maps names this build doesn't know to [fallback], so a newer server can add event types,
 * states or kinds without breaking an older app.
 */
internal open class TolerantEnumSerializer<E : Enum<E>>(name: String, private val values: Array<E>, private val fallback: E) : KSerializer<E> {
    override val descriptor = PrimitiveSerialDescriptor(name, PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: E) = encoder.encodeString(value.name)
    override fun deserialize(decoder: Decoder): E { val raw = decoder.decodeString(); return values.firstOrNull { it.name == raw } ?: fallback }
}
internal object NodeKindSerializer : TolerantEnumSerializer<NodeKind>("NodeKind", NodeKind.entries.toTypedArray(), NodeKind.LOCAL_AGENT)
internal object NodeStateSerializer : TolerantEnumSerializer<NodeState>("NodeState", NodeState.entries.toTypedArray(), NodeState.IDLE)
internal object EventTypeSerializer : TolerantEnumSerializer<EventType>("EventType", EventType.entries.toTypedArray(), EventType.UNKNOWN)
@Serializable(NodeKindSerializer::class) enum class NodeKind { LOCAL_AGENT, OR_SUBAGENT, OR_ADVISOR }
@Serializable(NodeStateSerializer::class) enum class NodeState { IDLE, THINKING, TOOL_CALL, SUSPENDED, WAITING_PEER, WAITING_HUMAN, PAUSED, DONE, ERROR }
/** [UNKNOWN] stands for any event type a newer server sends; the reducer skips it. */
@Serializable(EventTypeSerializer::class) enum class EventType { SPAWN, STATE_CHANGE, MSG_SENT, TOOL_START, TOOL_END, SUBAGENT_SUSPEND, SUBAGENT_RESUME, TOKEN_DELTA, COST_TICK, BLACKBOARD_UPDATE, HUMAN_INPUT_REQUIRED, HUMAN_INPUT_EXPIRED, HUMAN_INPUT_ANSWERED, RETRYING, MODEL_FALLBACK, RUN_RESUMED, RUN_COMPLETE, RUN_ERROR, UNKNOWN }
/** A provider error the server is waiting out for this agent: the next attempt is at [retryAt] (server clock, epoch ms). */
@Serializable data class RetryInfo(val attempt: Int, val waitMs: Long, val status: Int? = null, val retryAt: Long = 0)
@Serializable data class SwarmNode(val id: String, val name: String = id, val kind: NodeKind = NodeKind.LOCAL_AGENT,
    val parentId: String? = null, val model: String = "", val state: NodeState = NodeState.IDLE,
    val contextUtilization: Double? = null, val costUsd: Double = 0.0, val promptTokens: Long = 0,
    val completionTokens: Long = 0, val unreadCount: Int = 0,
    /** Set while the server waits out a provider error for this agent. */
    val retry: RetryInfo? = null,
    /** The backup model that answered this agent's last turn, when it wasn't its own model. */
    val answeredBy: String? = null)
@Serializable data class AgentMessage(val from: String, val to: String, val subject: String = "", val text: String = "", val timestamp: Long = 0)
@Serializable data class BlackboardItem(val id: String, val kind: String = "TASK", val title: String = id, val content: String = "",
    val status: String? = null, val version: Int = 1, val ownerNodeId: String? = null, val updatedAt: Long = 0)
/** A question from an agent. [urgency] is "fyi", "important" or "critical"; [expiresAt] is epoch ms (important only). */
@Serializable data class HumanInput(val nodeId: String, val question: String, val options: List<String> = emptyList(), val requestId: String? = null,
    val urgency: String = "important", val assumption: String? = null, val expiresAt: Long? = null, val expired: Boolean = false)
@Serializable data class SwarmRun(val id: String, val status: String = "RUNNING", val goal: String = "", val maxBudget: Double = .5,
    val spent: Double = 0.0, val totalTokens: Long = 0, val activeCoroutines: Int? = null, val maxTurns: Int = 12,
    /** Why the run ended (server code, e.g. upstream_http_429); null while it runs. */
    val reason: String? = null,
    /** Whether the server saved enough to continue this run. */
    val resumable: Boolean = false,
    /** The run's backup model (null: none). */
    val backupModel: String? = null)
@Serializable data class SwarmEvent(val eventId: Long, val eventType: EventType, val timestamp: Long = 0,
    val nodeId: String? = null, val payload: JsonObject = buildJsonObject {})
@Serializable data class SwarmSnapshot(val run: SwarmRun, val nodes: List<SwarmNode> = emptyList(),
    val messages: List<AgentMessage> = emptyList(), val blackboard: List<BlackboardItem> = emptyList(),
    val outputs: Map<String, String> = emptyMap(), val pending: List<HumanInput> = emptyList(),
    val lastEventId: Long = 0, val events: List<SwarmEvent> = emptyList())
@Serializable data class SwarmAgentSpec(val id: String, val name: String, val model: String,
    val kind: NodeKind = NodeKind.LOCAL_AGENT, val entrypoint: Boolean = false, val instructions: String = "",
    val tools: List<JsonObject> = emptyList(), val enableAdvisor: Boolean = false, val catalogId: String? = null)
@Serializable enum class Hiring { OFF, CATALOG, INVENT }
@Serializable data class SwarmLaunch(val goal: String, val maxBudget: Double = .5, val maxTurns: Int = 12, val agents: List<SwarmAgentSpec>,
    val hiring: Hiring = Hiring.OFF, val questionWaitMinutes: Int = 10, val backupModel: String? = null)
/** Continue an ended run: raise limits, change the backup model, or leave the lead a note. Null fields keep the run's values. */
@Serializable data class ContinueRequest(val maxBudget: Double? = null, val maxTurns: Int? = null, val backupModel: String? = null, val message: String? = null)
/** The server's agent library (prompts stay on the server). [kind] is "local" or "worker". */
@Serializable data class LibraryAgent(val id: String, val name: String, val group: String, val kind: String, val summary: String, val suggestedRole: String)
@Serializable data class SwarmLibrary(val version: String, val agents: List<LibraryAgent>)
/** [kind] is "decision" (OpenRouter Decisions model) or "chat". */
@Serializable data class PlannerChoice(val kind: String, val model: String)
@Serializable data class PlanRequest(val goal: String, val planner: PlannerChoice)
@Serializable data class PlanPick(val id: String, val why: String = "", val attachTo: String? = null)
@Serializable data class TeamPlan(val lead: PlanPick, val members: List<PlanPick> = emptyList(), val workers: List<PlanPick> = emptyList(), val costUsd: Double = 0.0)
@Serializable data class SwarmInterject(val action: String, val nodeId: String? = null, val text: String? = null,
    val requestId: String? = null, val model: String? = null)
@Serializable data class SwarmHealth(val status: String = "ok", val activeRuns: Int = 0)
data class SwarmServer(val baseUrl: String = "", val secret: String = "") {
    override fun toString() = "SwarmServer(redacted)"
}
data class SwarmUiState(val snapshot: SwarmSnapshot? = null, val baseline: SwarmSnapshot? = null,
    val events: List<SwarmEvent> = emptyList(), val connected: Boolean = false, val busy: Boolean = false,
    val error: String? = null, val replayIndex: Int? = null,
    /** True once events from before the snapshot arrived, so [baseline] is the run's empty start. */
    val history: Boolean = false) {
    /** The run's ending was applied live: the stream can close. An old ending replayed as history doesn't count. */
    val ended: Boolean get() = snapshot?.run?.status in setOf("COMPLETED", "ERROR", "STOPPED", "CANCELLED")
    /** The stream resumes after the last event received, history included. */
    val cursor: Long get() = events.lastOrNull()?.eventId ?: 0L
    val visible: SwarmSnapshot? get() = replayIndex?.let { index ->
        baseline?.let { start -> events.take(index).fold(start, SwarmReducer::apply) }
    } ?: snapshot
    val replayEvents: List<SwarmEvent> get() = replayIndex?.let { events.take(it) } ?: events
}
internal fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.num(key: String): Double? = (get(key) as? JsonPrimitive)?.doubleOrNull
internal fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull
internal inline fun <reified T> JsonObject.read(key: String): T? = get(key)?.let { swarmJson.decodeFromJsonElement<T>(it) }
