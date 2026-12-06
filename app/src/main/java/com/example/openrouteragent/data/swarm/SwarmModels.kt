package com.example.openrouteragent.data.swarm

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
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
@Serializable(EventTypeSerializer::class) enum class EventType { SPAWN, STATE_CHANGE, MSG_SENT, TOOL_START, TOOL_END, SUBAGENT_SUSPEND, SUBAGENT_RESUME, TOKEN_DELTA, COST_TICK, BLACKBOARD_UPDATE, HUMAN_INPUT_REQUIRED, HUMAN_INPUT_EXPIRED, HUMAN_INPUT_ANSWERED, RETRYING, MODEL_FALLBACK, RUN_RESUMED, RUN_COMPLETE, RUN_ERROR, FILE_WRITTEN, UNKNOWN }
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
// The plan-review fields (role, description, isNew, catalogId, and the launch's proposalId and originalPrompt) are left out
// of the JSON when unset, so a launch that didn't come from plan review carries none of them.
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class SwarmAgentSpec(val id: String, val name: String, val model: String,
    val kind: NodeKind = NodeKind.LOCAL_AGENT, val entrypoint: Boolean = false, val instructions: String = "",
    val tools: List<JsonObject> = emptyList(), val enableAdvisor: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val role: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val description: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val isNew: Boolean? = null,
    /** A library agent the server picked; the server uses its own prompt and adds [instructions] as extra direction. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val catalogId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val initialTask: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val enableShell: Boolean = false,
    /**
     * Skill ids that replace the agent's skills. Left out (null) keeps a library agent's defaults and gives a new agent none,
     * which is also what a server from before skills does with it.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val skills: List<String>? = null)
@Serializable enum class Hiring { OFF, CATALOG, INVENT }
/**
 * The run's goal, team and limits. [hiring], [questionWaitMinutes] and [backupModel] are run settings of this app.
 * [proposalId] and [originalPrompt] are only set by an approved plan review and are left out of the JSON otherwise.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class SwarmLaunch(val goal: String, val maxBudget: Double = .5, val maxTurns: Int = 12, val agents: List<SwarmAgentSpec>,
    val hiring: Hiring = Hiring.OFF, val questionWaitMinutes: Int = 10, val backupModel: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val proposalId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val originalPrompt: String? = null,
    /** What the run must hand over, as approved in plan review; left out when there is none. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val deliverable: Deliverable? = null)
/** What a swarm aims at unless the owner picks something else: something that opens on this phone. */
internal const val DEFAULT_OUTPUT = "miniapp"

private const val ANDROID_MINI_APP_TARGET = "Android mini app requirements: Android System WebView on phones is the only target. " +
    "Deliver a self-contained index.html and manifest.json that launch offline. Use a device-width viewport, " +
    "adapt to the available WebView size without horizontal scrolling, and keep controls reachable at 320–430 CSS px. " +
    "Use touch or pointer input and 48px controls. Provide touch equivalents for hover and keyboard actions. " +
    "Check portrait, landscape, and the Android soft keyboard where relevant."

internal fun withAndroidMiniAppTarget(text: String, outputType: String?): String =
    if (outputType == DEFAULT_OUTPUT && ANDROID_MINI_APP_TARGET !in text) "$text\n\n$ANDROID_MINI_APP_TARGET" else text
/** The deliverable types the server knows, in the order the launcher and the review offer them. */
internal val DELIVERABLE_TYPES = listOf("miniapp", "website", "document", "code", "data")
/**
 * One check the server runs on the deliverable when the lead finishes. [kind] is "command" ([command] runs in the sandbox and
 * passes on exit 0) or "exists", "json" or "miniapp" (on [path]). It stays text, so a kind a newer server adds still decodes and
 * is sent back unchanged. Unset fields are left out of the JSON.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class DeliverableCheck(val kind: String = "command",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val command: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val timeoutSeconds: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val label: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val path: String? = null) {
    val isCommand: Boolean get() = kind == "command"
}
/**
 * What a run promises to hand over (see docs/swarm-plan-review.md). [type] is one of [DELIVERABLE_TYPES]; [primary] is the file
 * to open first (the server picks index.html for a website or mini app when it is null); [files] are relative paths;
 * [acceptance] says what done means.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class Deliverable(val type: String = "document",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val primary: String? = null,
    val files: List<String> = emptyList(), val checks: List<DeliverableCheck> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val acceptance: String? = null) {
    val commands: List<DeliverableCheck> get() = checks.filter { it.isCommand }
}

/**
 * The deliverable for the chosen output [type]. [proposed] is kept only when it is that type: another type's files, checks and
 * "done means" don't carry over. A mini app is always the one page and its manifest, with no command checks.
 */
internal fun deliverableFor(type: String, proposed: Deliverable? = null): Deliverable {
    val same = proposed?.takeIf { it.type == type }
    return when (type) {
        "miniapp" -> Deliverable(type, "index.html", listOf("index.html", "manifest.json"), acceptance = same?.acceptance)
        "website" -> same ?: Deliverable(type, "index.html", listOf("index.html"))
        else -> same ?: Deliverable(type)
    }
}

/** The files as the review's text field holds them: one per line, blank lines dropped. */
internal fun Deliverable.withFileLines(text: String): Deliverable = copy(files = text.lines().map { it.trim() }.filter { it.isNotEmpty() })
/**
 * Replaces the command checks with one per non-blank line of [text]. Other checks stay as they were, and a command left unchanged
 * keeps its timeout and label.
 */
internal fun Deliverable.withCommandLines(text: String): Deliverable {
    val earlier = commands.toMutableList()
    val next = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
        earlier.firstOrNull { it.command?.trim() == line }?.also { earlier.remove(it) } ?: DeliverableCheck("command", command = line)
    }
    return copy(checks = checks.filterNot { it.isCommand } + next)
}

/** Relative, like "index.html" or "src/app.py": no leading slash, no drive and no ".." anywhere. */
internal fun isRelativeResultPath(path: String): Boolean {
    val p = path.trim().replace('\\', '/')
    return p.isNotEmpty() && !p.startsWith("/") && ':' !in p && p.split('/').none { it.trim() == ".." }
}

/**
 * The deliverable as the launch sends it: trimmed, blank lines and empty commands dropped, duplicate files (ignoring case) removed.
 * Refuses what the server would reject, with a message the review shows in place of Approve.
 */
internal fun Deliverable.forLaunch(): Deliverable {
    require(type in DELIVERABLE_TYPES) { "Choose what the deliverable is." }
    val main = primary?.trim()?.ifEmpty { null }
    val list = files.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
    (listOfNotNull(main) + list).firstOrNull { !isRelativeResultPath(it) }?.let {
        throw IllegalArgumentException("\"${it.take(60)}\" isn't a relative file path. Use one like index.html or src/app.py.")
    }
    require(list.size <= 40) { "A deliverable can list at most 40 files." }
    val kept = checks.mapNotNull { c ->
        if (!c.isCommand) c else c.command?.trim()?.ifEmpty { null }?.let { c.copy(command = it) }
    }
    require(kept.size <= 12) { "A deliverable can have at most 12 checks." }
    require(kept.none { (it.command?.length ?: 0) > 2000 }) { "Keep each check command under 2000 characters." }
    val done = acceptance?.trim()?.ifEmpty { null }
    require((done?.length ?: 0) <= 1000) { "Keep \"Done means\" under 1000 characters." }
    return Deliverable(type, main, list, kept, done)
}

/** Continue an ended run: raise limits, change the backup model, or leave the lead a note. Null fields keep the run's values. */
@Serializable data class ContinueRequest(val maxBudget: Double? = null, val maxTurns: Int? = null, val backupModel: String? = null, val message: String? = null)
/**
 * A skill from the server's list (GET /v1/catalog and every proposal): a short block of instructions added to an agent's prompt.
 * [auto] marks the built-in shell skill, which nobody assigns: it goes by itself to the one agent with the sandbox shell.
 */
@Serializable data class SwarmSkill(val id: String, val name: String = id, val summary: String = "", val auto: Boolean = false)
/** The id of the built-in shell skill, in case a server leaves out [SwarmSkill.auto]. */
internal const val SHELL_SKILL_ID = "shell"
/** The most skills the server lets one agent have. */
internal const val MAX_AGENT_SKILLS = 6
/** The skills an owner can give an agent: every one except the automatic shell skill. */
internal fun List<SwarmSkill>.assignable(): List<SwarmSkill> = filterNot { it.auto || it.id == SHELL_SKILL_ID }

/**
 * The server's agent library (prompts stay on the server). [kind] is "local" or "worker". [skills] are the agent's default skill
 * ids; a server from before skills sends none.
 */
@Serializable data class LibraryAgent(val id: String, val name: String, val group: String, val kind: String, val summary: String, val suggestedRole: String,
    val shellRecommended: Boolean = false, val skills: List<String> = emptyList())
@Serializable data class SwarmLibrary(val version: String, val agents: List<LibraryAgent>, val shellAvailable: Boolean = false,
    val skills: List<SwarmSkill> = emptyList())
/** [kind] is "decision" (OpenRouter Decisions model) or "chat". */
@Serializable data class PlannerChoice(val kind: String, val model: String)
@Serializable data class PlanRequest(val goal: String, val planner: PlannerChoice)
@Serializable data class PlanPick(val id: String, val why: String = "", val attachTo: String? = null)
@Serializable data class TeamPlan(val lead: PlanPick, val members: List<PlanPick> = emptyList(), val workers: List<PlanPick> = emptyList(),
    val costUsd: Double = 0.0, val requestedAgentCount: Int? = null)

/** Body of POST /v1/swarms/proposals. See docs/swarm-plan-review.md. */
@Serializable data class SwarmProposalRequest(val prompt: String, val maxBudget: Double = .5, val maxTurns: Int = 12,
    val defaultModel: String = "",
    /** What the owner chose the run should hand over; the server plans for it. */
    val outputType: String = DEFAULT_OUTPUT)
/** One agent the server suggests: an existing agent it picked (isNew = false) or one it made for this prompt. */
@Serializable data class ProposedAgent(val id: String = "", val name: String = id, val role: String = "",
    val description: String = "", val isNew: Boolean = false, val model: String = "", val instructions: String = "",
    val entrypoint: Boolean = false, val tools: List<JsonObject> = emptyList(), val enableAdvisor: Boolean = false,
    val catalogId: String? = null, val initialTask: String = "", val enableShell: Boolean = false,
    /** Skill ids: a library agent's defaults plus the planner's picks. Null when the server sent none (a server from before skills). */
    val skills: List<String>? = null)
/** Response of POST /v1/swarms/proposals: the improved plan and the proposed team, shown to the user once. */
@Serializable data class SwarmProposal(val proposalId: String? = null, val originalPrompt: String = "",
    val improvedPlan: String = "", val agents: List<ProposedAgent> = emptyList(), val shellAvailable: Boolean = false,
    /** The end product the server proposes; the review edits it here, and null means the run states none. */
    val deliverable: Deliverable? = null,
    /** Every skill the server has, the automatic shell skill included. Empty from a server from before skills. */
    val skills: List<SwarmSkill> = emptyList())
/** The proposal with its deliverable set to the output the owner chose, whatever the server answered (an older one ignores the choice). */
internal fun SwarmProposal.withOutput(type: String): SwarmProposal = copy(deliverable = deliverableFor(type, deliverable))
/** A proposal plus the request that produced it, kept so the review survives the sheet being closed. */
data class SwarmDraft(val request: SwarmProposalRequest, val proposal: SwarmProposal)

private val unsafeId = Regex("[^a-z0-9_-]+")
internal fun agentIdFor(name: String): String = name.trim().lowercase().replace(unsafeId, "_").trim('_').take(40).ifBlank { "agent" }
/** The swarm server's rule for agent names. */
private val agentName = Regex("[A-Za-z0-9_ -]+")
internal fun isValidAgentName(name: String) = agentName.matches(name.trim())

/** The lead is the first agent flagged as entrypoint, else the first agent; the same rule [toLaunch] applies. */
internal fun List<ProposedAgent>.leadIndex() = indexOfFirst { it.entrypoint }.coerceAtLeast(0)
/** Leaves at most one agent flagged, so the "Lead" label and the launch agree. */
internal fun List<ProposedAgent>.withOneLead(): List<ProposedAgent> {
    val lead = leadIndex()
    return mapIndexed { i, a -> a.copy(entrypoint = i == lead) }
}
/** Only one agent per run may use the sandbox shell: the first one flagged keeps it and the others lose it. */
internal fun List<ProposedAgent>.withOneShell(): List<ProposedAgent> {
    val shell = indexOfFirst { it.enableShell }
    return if (shell < 0) this else mapIndexed { i, a -> if (i == shell || !a.enableShell) a else a.copy(enableShell = false) }
}
/** Turns the shell on for agent [index], which turns it off for every other agent, or off for that agent alone. */
internal fun List<ProposedAgent>.withShell(index: Int, on: Boolean): List<ProposedAgent> = mapIndexed { i, a ->
    when {
        i == index -> a.copy(enableShell = on)
        on && a.enableShell -> a.copy(enableShell = false)
        else -> a
    }
}
/** Adds skill [id] after the agent's others; nothing changes when it is already there or the agent has [MAX_AGENT_SKILLS]. */
internal fun ProposedAgent.withSkill(id: String): ProposedAgent {
    val now = skills.orEmpty()
    return if (id in now || now.size >= MAX_AGENT_SKILLS) this else copy(skills = now + id)
}
internal fun ProposedAgent.withoutSkill(id: String): ProposedAgent = copy(skills = skills.orEmpty() - id)
/** The skills from [all] that this agent could still get: assignable, not on it yet, and none once it has [MAX_AGENT_SKILLS]. */
internal fun ProposedAgent.skillsToAdd(all: List<SwarmSkill>): List<SwarmSkill> {
    val now = skills.orEmpty()
    return if (now.size >= MAX_AGENT_SKILLS) emptyList() else all.assignable().filterNot { it.id in now }
}

/**
 * Turns what the user approved into the launch request. The approved plan becomes the run's goal and the
 * approved agents become the team, in order. Exactly one agent is the entrypoint (the first flagged one,
 * else the first agent), ids are unique, and a blank model falls back to [defaultModel]. Names follow the server's
 * rule (letters, digits, spaces, _ and -) and are unique ignoring case. A library agent ([ProposedAgent.catalogId])
 * keeps its server-side prompt, so only the user's own instructions are sent and blank means none.
 * [hiring], [questionWaitMinutes] and [backupModel] are the run settings from the launcher; they aren't part of the review.
 * The proposal's [SwarmProposal.deliverable], as the user left it, goes along cleaned by [forLaunch]; none is sent when it is null.
 * Only the first agent with the shell keeps it, and only when the server has a sandbox. Each agent's skills go as the user left
 * them, without the automatic shell skill, but only when the server sent a skill list, so a server from before skills gets none.
 * An agent with no skill list at all (one the user added and gave none) sends none, which gives it no skills.
 */
internal fun SwarmProposal.toLaunch(plan: String, team: List<ProposedAgent>, maxBudget: Double, maxTurns: Int,
    defaultModel: String, hiring: Hiring = Hiring.OFF, questionWaitMinutes: Int = 10, backupModel: String? = null): SwarmLaunch {
    require(plan.isNotBlank()) { "The plan is empty." }
    require(team.isNotEmpty()) { "Add at least one agent." }
    require(maxBudget.isFinite() && maxBudget > 0 && maxTurns > 0) { "Set a budget and turn limit." }
    require(questionWaitMinutes > 0) { "Set how long a question may wait." }
    val entry = team.leadIndex()
    val shellAt = if (shellAvailable) team.indexOfFirst { it.enableShell } else -1
    val automatic = skills.filter { it.auto }.map { it.id }.toSet() + SHELL_SKILL_ID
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
        require(isValidAgentName(name)) { "\"$name\" can only use letters, numbers, spaces, _ and -." }
        require(names.add(name.lowercase())) { "Two agents are named $name. Rename one." }
        val role = agent.role.trim()
        val description = agent.description.trim()
        val catalogId = agent.catalogId?.trim()?.takeIf { it.isNotEmpty() }
        val instructions = if (catalogId != null) agent.instructions.trim() else agent.instructions.trim().ifBlank {
            listOf(if (role.isNotEmpty()) "You are $name, the $role." else "You are $name.", description)
                .filter { it.isNotEmpty() }.joinToString(" ")
        }
        val agentSkills = if (skills.isEmpty()) null else agent.skills?.map { it.trim() }?.filter { it.isNotEmpty() && it !in automatic }?.distinct()
        require((agentSkills?.size ?: 0) <= MAX_AGENT_SKILLS) { "$name can have at most $MAX_AGENT_SKILLS skills. Remove one." }
        SwarmAgentSpec(id, name, model, entrypoint = i == entry, instructions = instructions, tools = agent.tools,
            enableAdvisor = agent.enableAdvisor, role = role.ifEmpty { null }, description = description.ifEmpty { null },
            isNew = agent.isNew, catalogId = catalogId,
            initialTask = if (i == entry) null else agent.initialTask.trim().ifBlank { description }
                .ifBlank { "Begin the work assigned to $name and report your result to the lead." }.take(2000),
            enableShell = i == shellAt, skills = agentSkills)
    }
    return SwarmLaunch(plan.trim(), maxBudget, maxTurns, specs, hiring, questionWaitMinutes, backupModel?.takeIf { it.isNotBlank() },
        proposalId = proposalId?.takeIf { it.isNotBlank() }, originalPrompt = originalPrompt.trim().ifEmpty { null },
        deliverable = deliverable?.forLaunch())
}
private val agentIssue = Regex("^agents\\.(\\d+)\\.([A-Za-z0-9_.]+):\\s*(.*)$")
private val skillField = Regex("^skills\\.(\\d+)$")
/**
 * A launch's 400 detail ("path: message", see [SwarmHttpException.detail]) in the owner's words when it is about one agent of
 * [spec]: an unknown skill names the skill and the agent, and a second shell agent names the agent. Anything else about an agent
 * comes back with its name in place of its index, and any other detail unchanged.
 */
internal fun launchRefusal(detail: String, spec: SwarmLaunch): String {
    val match = agentIssue.find(detail.trim()) ?: return detail
    val (index, field, message) = match.destructured
    val agent = spec.agents.getOrNull(index.toIntOrNull() ?: -1) ?: return detail
    val skill = skillField.find(field)?.groupValues?.get(1)?.toIntOrNull()
    return when {
        skill != null && message.trim() == "unknown skill" ->
            "this server has no skill ${agent.skills?.getOrNull(skill)?.let { "\"$it\"" } ?: "number ${skill + 1}"} for ${agent.name}; remove it"
        field == "enableShell" -> "only one agent can use the sandbox shell; turn it off for ${agent.name}"
        else -> "${agent.name}, $field: $message"
    }
}
@Serializable data class SwarmInterject(val action: String, val nodeId: String? = null, val text: String? = null,
    val requestId: String? = null, val model: String? = null)
/**
 * One run in the server's library (GET /v1/swarms, newest first) or saved on the phone. [reason] is the server's end code
 * (null while a run is live or if it ended cleanly); [agents] counts the team's local agents.
 */
@Serializable data class RunListItem(val id: String, val goal: String, val status: String, val reason: String? = null,
    val spent: Double = 0.0, val createdAt: Long = 0, val updatedAt: Long = 0, val agents: Int = 0)
/** One file of a run's end result (GET /v1/swarms/{id}/result). [ownerName] is the agent that last wrote it. */
@Serializable data class SwarmResultFile(val path: String, val size: Long = 0, val mime: String = "text/plain", val version: Int = 1,
    val ownerNodeId: String? = null, val ownerName: String? = null, val updatedAt: Long = 0) {
    /** The name without its folders, e.g. "index.html" for "site/index.html". */
    val name: String get() = path.substringAfterLast('/')
}
/** What GET .../result/download returns: [kind] "file" is the one file itself, "zip" is every file plus `_swarm/manifest.json`. */
@Serializable data class SwarmResultDownload(val filename: String, val mime: String = "application/octet-stream", val kind: String = "file")
/**
 * A run's end result. [source] is "files" (written by the agents), "answer" (no files, so the lead's final answer as answer.md)
 * or "none" (nothing yet). [primary] is the file to open first; [summary] is the lead's final answer, shortened.
 */
@Serializable data class SwarmResult(val runId: String, val goal: String = "", val status: String = "", val ended: Boolean = false,
    val source: String = "none", val primary: String? = null, val files: List<SwarmResultFile> = emptyList(), val totalBytes: Long = 0,
    val download: SwarmResultDownload? = null, val summary: String? = null,
    /** What the run was meant to hand over, when it stated it. */
    val deliverable: Deliverable? = null,
    /** How the deliverable fared against its checks; null without a deliverable or files. */
    val checks: DeliverableCheckReport? = null,
    /** True when GET .../result/miniapp can hand the result over as a .miniapp. */
    val miniApp: Boolean = false,
    /** The lead's report to the owner, in full; null from a run that left none (or an older server). */
    val report: String? = null) {
    val primaryFile: SwarmResultFile? get() = files.firstOrNull { it.path == primary } ?: files.firstOrNull()
}
/** One check's outcome. [status] is "passed", "failed" or "skipped"; [detail] says why it failed or was skipped. */
@Serializable data class DeliverableCheckResult(val kind: String = "", val label: String = "", val path: String? = null,
    val command: String? = null, val status: String = "", val detail: String? = null)
/**
 * The server's check of the deliverable. [ranAtFinish] false means the run ended some other way and the file checks were worked
 * out afterwards, with command checks skipped.
 */
@Serializable data class DeliverableCheckReport(val checkedAt: Long = 0, val attempt: Int = 0, val passed: Int = 0, val failed: Int = 0,
    val skipped: Int = 0, val results: List<DeliverableCheckResult> = emptyList(), val ranAtFinish: Boolean = true) {
    val total: Int get() = passed + failed + skipped
}
/** Where the result card stands. [unsupported]: the server has no result endpoint yet (an older server). */
data class SwarmResultState(val runId: String? = null, val result: SwarmResult? = null, val loading: Boolean = false,
    val error: String? = null, val unsupported: Boolean = false)
@Serializable data class SwarmHealth(val status: String = "ok", val activeRuns: Int = 0)
/** The swarm service every run goes to. Never shown to the user, and never chosen by them. */
internal const val SWARM_BASE_URL = "https://swarm.azula.tech"

data class SwarmServer(val baseUrl: String = SWARM_BASE_URL, val secret: String = "") {
    override fun toString() = "SwarmServer(redacted)"
}
data class SwarmUiState(val snapshot: SwarmSnapshot? = null, val baseline: SwarmSnapshot? = null,
    val events: List<SwarmEvent> = emptyList(), val connected: Boolean = false, val busy: Boolean = false,
    val error: String? = null, val replayIndex: Int? = null,
    /** True once events from before the snapshot arrived, so [baseline] is the run's empty start. */
    val history: Boolean = false) {
    /** The run's ending was applied live: the stream can close. An old ending replayed as history doesn't count. */
    val ended: Boolean get() = snapshot?.run?.status in setOf("COMPLETED", "FAILED", "ERROR", "STOPPED", "CANCELLED")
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
