package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.*
import com.example.openrouteragent.data.swarm.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun NodeInspectorSheet(snapshot: SwarmSnapshot, events: List<SwarmEvent>, nodeId: String?,
    edge: Pair<String,String>?, readOnly: Boolean, agent: AgentViewModel, onAction: (SwarmInterject) -> Unit, onDismiss: () -> Unit) {
    val node = snapshot.nodes.find { it.id == nodeId }
    val human = sortQuestions(snapshot.pending.filter { it.nodeId == nodeId }).firstOrNull()
    var tab by remember(nodeId,edge) { mutableIntStateOf(if (edge == null) 0 else 1) }
    var message by remember(nodeId) { mutableStateOf("") }
    var pickModel by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.85f).padding(16.dp).navigationBarsPadding().imePadding(),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(node?.name ?: edge?.let { "${it.first} → ${it.second}" }.orEmpty(),style = MaterialTheme.typography.titleLarge)
            node?.let { Text("${it.kind} · ${it.state} · ${usd(it.costUsd)}",color = nodeColor(it.state)) }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(tab == 0,{tab=0},label = { Text("Live output") })
                FilterChip(tab == 1,{tab=1},label = { Text("A2A thread") })
            }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (tab == 0) {
                    Text(snapshot.outputs[nodeId].orEmpty(),fontFamily = FontFamily.Monospace)
                    events.filter { it.nodeId == nodeId && it.eventType in setOf(EventType.TOOL_START,EventType.TOOL_END,EventType.SUBAGENT_SUSPEND,EventType.SUBAGENT_RESUME) }.takeLast(30).forEach {
                        Text("${it.eventType} · ${it.payload}",fontFamily = FontFamily.Monospace)
                    }
                } else snapshot.messages.filter { m ->
                    if (edge != null) (m.from == edge.first && m.to == edge.second) || (m.from == edge.second && m.to == edge.first)
                    else m.from == nodeId || m.to == nodeId
                }.forEach { m ->
                    Text("${m.from} → ${m.to} · ${m.subject}",style = MaterialTheme.typography.titleSmall)
                    Text(m.text)
                    HorizontalDivider()
                }
            }
            if (node != null && !readOnly) {
                if (human != null) {
                    SwarmPill(urgencyLabel(human), urgencyColor(human), dot = true)
                    Text(human.question,color = nodeColor(NodeState.WAITING_HUMAN))
                    human.assumption?.let { Text("If no answer: $it") }
                    rememberCountdown(human.expiresAt.takeIf { !human.expired })?.let { Text("Goes ahead in $it") }
                    Row(Modifier.fillMaxWidth()) {
                        human.options.take(3).forEach { option ->
                            TextButton(onClick = { onAction(SwarmInterject("ANSWER_HUMAN_INPUT",node.id,option,human.requestId)) },
                                modifier = Modifier.weight(1f)) { Text(option) }
                        }
                    }
                    human.options.drop(3).forEach { option -> TextButton(onClick = { onAction(SwarmInterject("ANSWER_HUMAN_INPUT",node.id,option,human.requestId)) }) { Text(option) } }
                }
                OutlinedTextField(message,{message=it},label = { Text(if (human != null) "Answer agent" else "Steer agent") },modifier = Modifier.fillMaxWidth())
                Button(enabled = message.isNotBlank(),onClick = {
                    onAction(SwarmInterject(if (human != null) "ANSWER_HUMAN_INPUT" else "MESSAGE",node.id,message.trim(),human?.requestId))
                    // Keep the draft until the user sees that the server accepted the action.
                }) { Text("Send") }
                if (human == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { onAction(SwarmInterject(if (node.state == NodeState.PAUSED) "RESUME_NODE" else "PAUSE_NODE",node.id)) }) {
                            Text(if (node.state == NodeState.PAUSED) "Resume" else "Pause")
                        }
                        TextButton(onClick = { pickModel = true }) { Text("Model") }
                        TextButton(onClick = { confirmStop = true }) { Text("Stop node") }
                    }
                }
            } else if (readOnly) Text("Read-only inspection")
        }
    }
    if (pickModel && node != null) {
        val models = agent.availableModels.filterNot { isOpenAiModel(it.id) || isCustomModel(it.id) }
        ModelPicker(models,models.find { it.id == node.model },true,agent.catalogLoading,null,
            { agent.refreshModels() },{pickModel=false},allowManual = true,title = "Swap agent model") {
            onAction(SwarmInterject("SWAP_MODEL",node.id,model = it.id)); pickModel=false
        }
    }
    if (confirmStop && node != null) AlertDialog(onDismissRequest = { confirmStop=false },title = { Text("Stop ${node.name}?") },
        confirmButton = { TextButton(onClick = { confirmStop=false; onAction(SwarmInterject("STOP_NODE",node.id)) }) { Text("Stop") } },
        dismissButton = { TextButton(onClick = { confirmStop=false }) { Text("Cancel") } })
}
