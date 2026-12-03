package com.example.openrouteragent.ui.swarm

import com.example.openrouteragent.AgentProgress
import com.example.openrouteragent.LiveBlock
import com.example.openrouteragent.LiveTool
import com.example.openrouteragent.data.swarm.*

// Turns the swarm's raw event log into the same live-run model the chat screen draws, so an agent's activity reads
// like a chat reply (text, folded tool calls) instead of a dump of event payloads.

private val toolNames = mapOf(
    "send_agent_message" to "Message", "read_agent_inbox" to "Read inbox", "board_update_task" to "Update task",
    "board_write_artifact" to "Write artifact", "spawn_local_agent" to "Hire agent", "request_human_input" to "Ask you",
)
internal fun swarmToolName(name: String) = toolNames[name] ?: name.removePrefix("openrouter:").replace('_', ' ')

private val stringField = Regex(""""([a-z_]+)"\s*:\s*"((?:[^"\\]|\\.)*)""")

/** A one-line summary of a (possibly truncated) JSON argument preview: the fields a person cares about. */
internal fun swarmToolDetail(name: String, args: String?): String? {
    if (args.isNullOrBlank()) return null
    val fields = stringField.findAll(args).associate { it.groupValues[1] to it.groupValues[2].replace("\\n", " ").replace("\\\"", "\"") }
    val parts = when (name) {
        "send_agent_message" -> listOfNotNull(fields["to_agent"]?.let { "to $it" }, fields["subject"], fields["body"])
        "board_write_artifact" -> listOfNotNull(fields["key"], fields["title"])
        "board_update_task" -> listOfNotNull(fields["task_id"], fields["status"], fields["title"])
        "spawn_local_agent" -> listOfNotNull(fields["catalog_id"] ?: fields["name"], fields["initial_task"])
        "request_human_input" -> listOfNotNull(fields["urgency"], fields["question"])
        "read_agent_inbox" -> emptyList()
        else -> fields.values.toList()
    }
    return parts.filter { it.isNotBlank() }.joinToString(" · ").ifBlank { null }
}

/** The chat-style progress for one agent, built from its events. */
internal fun nodeProgress(node: SwarmNode, events: List<SwarmEvent>): AgentProgress {
    val mine = events.filter { it.nodeId == node.id }
    val blocks = mutableListOf<LiveBlock>()
    val tools = linkedMapOf<String, LiveTool>()
    var turnOpen = false
    for (e in mine) {
        val p = e.payload
        when (e.eventType) {
            EventType.TOKEN_DELTA -> {
                val delta = p.str("delta").orEmpty()
                val last = blocks.lastOrNull()
                if (last is LiveBlock.Answer && !turnOpen) blocks[blocks.lastIndex] = LiveBlock.Answer(last.text + delta)
                else blocks += LiveBlock.Answer(delta)
                turnOpen = false
            }
            EventType.TOOL_START -> {
                val name = p.str("name").orEmpty()
                val call = p.str("callId")
                if (name == "openrouter:responses" || call == null) { turnOpen = true; continue }
                tools[call] = LiveTool(call, swarmToolName(name), "in_progress", swarmToolDetail(name, p.str("args")))
                blocks += LiveBlock.ToolCall(call)
            }
            EventType.TOOL_END -> {
                val call = p.str("callId") ?: continue
                val tool = tools[call] ?: continue
                val ok = p["success"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content == "true" } ?: true
                val error = p.str("error")
                tools[call] = tool.copy(status = if (ok) "completed" else "failed",
                    detail = listOfNotNull(tool.detail, error?.replace('_', ' ')).joinToString(" · ").ifBlank { null })
            }
            else -> Unit
        }
    }
    // A tool whose agent has ended will never report back: show it as stopped, not as still running.
    if (node.state == NodeState.DONE || node.state == NodeState.ERROR)
        tools.replaceAll { _, t -> if (t.status == "in_progress") t.copy(status = "stopped") else t }
    val started = mine.firstOrNull()?.timestamp ?: 0L
    val thinking = node.state == NodeState.THINKING && blocks.lastOrNull() !is LiveBlock.Answer
    return AgentProgress(started = started, lastEvent = mine.lastOrNull()?.timestamp ?: started,
        phase = if (thinking) "reasoning" else "streaming", answer = blocks.filterIsInstance<LiveBlock.Answer>().joinToString("\n\n") { it.text },
        tools = tools.values.toList(), timeline = blocks.takeLast(80), timelineOffset = (blocks.size - 80).coerceAtLeast(0))
}
