package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.*
import com.example.openrouteragent.data.swarm.*
import java.text.SimpleDateFormat
import java.util.*

/** One agent (or one conversation between two agents): what it did, what it said, what it made, and how to steer it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun NodeInspectorSheet(snapshot: SwarmSnapshot, events: List<SwarmEvent>, nodeId: String?, edge: Pair<String, String>?,
    readOnly: Boolean, busy: Boolean, notice: String?, agent: AgentViewModel, onAction: (SwarmInterject) -> Unit, onDismiss: () -> Unit,
    connected: Boolean = true) {
    val node = snapshot.nodes.find { it.id == nodeId }
    val names = snapshot.nodes.associate { it.id to it.name }
    var pickModel by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf<BlackboardItem?>(null) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Box(Modifier.fillMaxWidth().fillMaxHeight(.92f).navigationBarsPadding().imePadding()) {
            InspectorBody(snapshot, events, nodeId, edge, readOnly, busy, notice, onAction, onPickModel = { pickModel = true },
                onStop = { confirmStop = true }, onOpenItem = { open = it }, connected = connected)
        }
    }
    open?.let { BoardItemSheet(it, names[it.ownerNodeId]) { open = null } }
    if (pickModel && node != null) {
        val models = agent.availableModels.filterNot { isOpenAiModel(it.id) || isCustomModel(it.id) }
        ModelPicker(models, models.find { it.id == node.model }, true, agent.catalogLoading, null, { agent.refreshModels() },
            { pickModel = false }, allowManual = true, title = "Model for ${node.name}") {
            onAction(SwarmInterject("SWAP_MODEL", node.id, model = it.id)); pickModel = false
        }
    }
    if (confirmStop && node != null) AlertDialog(onDismissRequest = { confirmStop = false }, title = { Text("Stop ${node.name}?") },
        text = { Text("It stops for the rest of the run. Peers waiting on it are told it stopped.") },
        confirmButton = { TextButton(onClick = { confirmStop = false; onAction(SwarmInterject("STOP_NODE", node.id)) }) {
            Text("Stop agent", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Cancel") } })
}

/** The inspector's content. Controls stay available while a question is open: an fyi question must never block Stop. */
@Composable internal fun InspectorBody(snapshot: SwarmSnapshot, events: List<SwarmEvent>, nodeId: String?, edge: Pair<String, String>?,
    readOnly: Boolean, busy: Boolean, notice: String?, onAction: (SwarmInterject) -> Unit, onPickModel: () -> Unit, onStop: () -> Unit,
    onOpenItem: (BlackboardItem) -> Unit, connected: Boolean = true) {
    val node = snapshot.nodes.find { it.id == nodeId }
    val names = snapshot.nodes.associate { it.id to it.name }
    val human = sortQuestions(snapshot.pending.filter { it.nodeId == nodeId }).firstOrNull()
    val messages = snapshot.messages.filter { m ->
        if (edge != null) (m.from == edge.first && m.to == edge.second) || (m.from == edge.second && m.to == edge.first)
        else m.from == nodeId || m.to == nodeId || (m.to == "*" && m.from != nodeId)
    }
    val work = snapshot.blackboard.filter { it.ownerNodeId == nodeId }
    var tab by remember(nodeId, edge) { mutableIntStateOf(if (edge == null) 0 else 1) }
    Column(Modifier.fillMaxSize()) {
        InspectorHeader(node, edge, names, messages.size, live = !readOnly && connected)
        val tabs = listOf("Activity", "Messages · ${messages.size}", "Work · ${work.size}")
        if (edge == null) SecondaryTabRow(selectedTabIndex = tab, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
            tabs.forEachIndexed { i, label -> Tab(tab == i, { tab = i }, text = { Text(label, maxLines = 1) }) }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                edge != null || tab == 1 -> MessageThread(messages, names, nodeId)
                tab == 0 && node != null -> ActivityTab(node, events, snapshot.outputs[node.id])
                tab == 2 -> if (work.isEmpty()) SwarmEmptyState("Nothing on the board yet", "Tasks and artifacts this agent writes appear here.")
                    else Column(Modifier.verticalScroll(rememberScrollState())) {
                        work.forEach { item -> key(item.id) { BoardItemRow(item, null) { onOpenItem(item) } } }
                    }
            }
        }
        if (node != null) {
            human?.let { QuestionCard(it, node, readOnly, busy, onAction) }
            if (!readOnly && node.kind == NodeKind.LOCAL_AGENT) Composer(node, busy, notice, showMessage = human == null, onAction,
                onModel = onPickModel, onStop = onStop)
            if (readOnly || node.kind != NodeKind.LOCAL_AGENT) Text(
                when { node.kind != NodeKind.LOCAL_AGENT -> "Hosted worker · its parent agent manages it."
                    else -> "Read-only · replaying or the run has ended." },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
        }
    }
}

@Composable private fun InspectorHeader(node: SwarmNode?, edge: Pair<String, String>?, names: Map<String, String>, count: Int, live: Boolean) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (node != null) {
            AgentMonogram(node.name, size = 44.dp, ring = stateColor(node.state))
            Column(Modifier.weight(1f)) {
                Text(node.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() })
                Telemetry(listOfNotNull(node.model.ifBlank { "—" }, node.answeredBy?.let { "last turn answered by $it" }, usd(node.costUsd),
                    "${compactTokens(node.promptTokens + node.completionTokens)} tok").joinToString(" · "))
            }
            val retry = retryLabel(node.retry)
            if (retry != null) SwarmPill(retry, MaterialTheme.colorScheme.tertiary, dot = true)
            else SwarmPill(stateLabel(node.state), stateColor(node.state), dot = true, pulse = live && node.state.active)
        } else if (edge != null) {
            Column(Modifier.weight(1f)) {
                Text("${names[edge.first] ?: edge.first} ⇄ ${names[edge.second] ?: edge.second}", style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.semantics { heading() })
                Telemetry("$count messages")
            }
        }
    }
}

internal fun compactTokens(n: Long) = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1e6)
    n >= 1_000 -> String.format(Locale.US, "%.1fk", n / 1e3)
    else -> n.toString()
}

@Composable private fun ActivityTab(node: SwarmNode, events: List<SwarmEvent>, output: String?) {
    val progress = remember(node, events.size) { nodeProgress(node, events) }
    val scroll = rememberScrollState()
    // Follow the newest output while the agent works, like the chat screen does.
    LaunchedEffect(progress.timeline.size, progress.answer.length) { if (node.state.active) scroll.animateScrollTo(scroll.maxValue) }
    if (progress.timeline.isEmpty() && progress.phase != "reasoning") {
        if (!output.isNullOrBlank()) Column(Modifier.verticalScroll(scroll).padding(16.dp)) { MarkdownText(output) }
        else SwarmEmptyState(if (node.state == NodeState.IDLE) "Waiting for work" else "No activity yet",
            "${node.name}'s replies and tool calls appear here as it works.")
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp)) {
        LiveAgentReply(progress, interrupted = false)
    }
}

private val clock = SimpleDateFormat("HH:mm", Locale.getDefault())

@Composable private fun MessageThread(messages: List<AgentMessage>, names: Map<String, String>, me: String?) {
    if (messages.isEmpty()) { SwarmEmptyState("No messages", "Messages between agents, and yours, appear here."); return }
    val scroll = rememberScrollState()
    LaunchedEffect(messages.size) { scroll.animateScrollTo(scroll.maxValue) }
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        messages.forEach { m ->
            val mine = m.from == me
            val fromHuman = m.from == "HUMAN"
            Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                Telemetry("${if (fromHuman) "You" else names[m.from] ?: m.from} → ${if (m.to == "*") "everyone" else names[m.to] ?: m.to}" +
                    (if (m.timestamp > 0) " · ${clock.format(Date(m.timestamp))}" else ""))
                Surface(shape = MaterialTheme.shapes.medium, color = when {
                    fromHuman -> MaterialTheme.colorScheme.tertiaryContainer
                    mine -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.surfaceContainerHigh
                }, modifier = Modifier.padding(top = 4.dp).widthIn(max = 320.dp)) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (m.subject.isNotBlank()) Text(m.subject, style = MaterialTheme.typography.labelLarge)
                        Text(m.text, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun QuestionCard(q: HumanInput, node: SwarmNode, readOnly: Boolean, busy: Boolean, onAction: (SwarmInterject) -> Unit) {
    var answer by remember(q.requestId) { mutableStateOf("") }
    val accent = urgencyColor(q)
    val countdown = if (q.urgency == "important" && !q.expired) rememberCountdown(q.expiresAt) else null
    fun send(text: String) = onAction(SwarmInterject("ANSWER_HUMAN_INPUT", node.id, text.trim(), q.requestId))
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), shape = MaterialTheme.shapes.large,
        color = if (q.urgency == "critical") MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(com.example.openrouteragent.StudioHairlineWidth, accent.copy(alpha = .5f))) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SwarmPill(urgencyLabel(q), accent, dot = true)
                Text("${node.name} asks", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                countdown?.let { Telemetry("goes ahead in $it", color = accent) }
            }
            Text(q.question, style = MaterialTheme.typography.titleSmall)
            q.assumption?.let {
                Text("${if (q.expired) "Went with" else "If you don't answer"}: $it", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!readOnly) {
                if (q.options.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    q.options.forEach { option ->
                        SuggestionChip(onClick = { send(option) }, enabled = !busy, label = { Text(option) }, modifier = Modifier.heightIn(min = 48.dp))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(answer, { answer = it }, placeholder = { Text("Your answer") }, modifier = Modifier.weight(1f), maxLines = 4)
                    FilledIconButton(onClick = { send(answer) }, enabled = answer.isNotBlank() && !busy, modifier = Modifier.size(52.dp)) {
                        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Default.Send, "Send answer")
                    }
                }
            }
        }
    }
}

@Composable private fun Composer(node: SwarmNode, busy: Boolean, notice: String?, showMessage: Boolean, onAction: (SwarmInterject) -> Unit,
    onModel: () -> Unit, onStop: () -> Unit) {
    var message by remember(node.id) { mutableStateOf("") }
    var sent by remember(node.id) { mutableStateOf(false) }
    // Clear the draft only once the server took it; a failure keeps the text so nothing typed is lost.
    LaunchedEffect(busy) { if (!busy && sent) { if (notice == null) message = ""; sent = false } }
    val paused = node.state == NodeState.PAUSED
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 0.dp) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (showMessage) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(message, { message = it }, placeholder = { Text("Message ${node.name}") }, modifier = Modifier.weight(1f),
                    maxLines = 4, shape = MaterialTheme.shapes.large)
                FilledIconButton(onClick = { sent = true; onAction(SwarmInterject("MESSAGE", node.id, message.trim())) },
                    enabled = message.isNotBlank() && !busy, modifier = Modifier.size(52.dp)) {
                    if (busy && sent) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Default.Send, "Send message")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onAction(SwarmInterject(if (paused) "RESUME_NODE" else "PAUSE_NODE", node.id)) }, enabled = !busy) {
                    Icon(if (paused) Icons.Default.PlayArrow else PauseIcon, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                    Text(if (paused) "Resume" else "Pause")
                }
                TextButton(onClick = onModel, enabled = !busy) {
                    Icon(Icons.Default.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Swap model")
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onStop, enabled = !busy, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text("Stop")
                }
            }
        }
    }
}
