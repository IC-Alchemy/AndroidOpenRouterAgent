package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.*
import com.example.openrouteragent.data.swarm.*
import kotlinx.serialization.json.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SwarmLauncherSheet(agent: AgentViewModel, onDismiss: () -> Unit, onLaunch: (SwarmLaunch) -> Unit) {
    val models = agent.availableModels.filterNot { isOpenAiModel(it.id) || isCustomModel(it.id) }
    val default = models.firstOrNull { it.id == agent.config.model && it.supportsTools }?.id
        ?: models.firstOrNull { it.supportsTools }?.id.orEmpty()
    val roles = listOf("Lead","Coder","Reviewer","research_worker")
    var selected by remember { mutableStateOf(List(4) { default }) }
    var goal by remember { mutableStateOf("") }
    var budget by remember { mutableStateOf("0.50") }
    var turns by remember { mutableStateOf("12") }
    var picker by remember { mutableStateOf<Int?>(null) }
    val amount = budget.toDoubleOrNull()
    val limit = turns.toIntOrNull()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Launch cloud swarm", style = MaterialTheme.typography.titleLarge)
            OutlinedButton(onClick = {
                goal = "Research a small Kotlin task, implement it, and have the reviewer audit the result."
                budget = "0.50"; turns = "12"; selected = List(4) { default }
            }) { Text("Research + Code + Review Team") }
            OutlinedTextField(goal, { goal = it }, label = { Text("Goal") }, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(budget, { budget = it }, label = { Text("Max budget (USD)") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(turns, { turns = it }, label = { Text("Max turns") }, modifier = Modifier.weight(1f), singleLine = true)
            }
            roles.forEachIndexed { i, role ->
                OutlinedButton(onClick = { picker = i }, modifier = Modifier.fillMaxWidth()) {
                    Text("$role · ${selected[i].ifBlank { "Choose model" }}")
                }
            }
            Text("Your OpenRouter key is sent to the configured VPS only when launching. The server must enforce budget and cancellation.")
            Button(enabled = goal.isNotBlank() && amount != null && amount.isFinite() && amount > 0 && limit != null && limit > 0 &&
                selected.all { it.isNotBlank() } && agent.config.apiKey.isNotBlank(), onClick = {
                val worker = buildJsonObject {
                    put("type","openrouter:subagent"); put("name","research_worker"); put("model",selected[3]); put("inheritFunctions",true)
                    putJsonArray("tools") { add(buildJsonObject { put("type","openrouter:web_search") }) }
                }
                onLaunch(SwarmLaunch(goal.trim(), requireNotNull(amount), requireNotNull(limit), listOf(
                    SwarmAgentSpec("lead","Lead",selected[0], entrypoint = true, instructions = "Delegate research to research_worker. Publish tasks and coordinate peers.", tools = listOf(worker)),
                    SwarmAgentSpec("coder","Coder",selected[1], instructions = "Claim tasks from the blackboard, implement them, and message Reviewer."),
                    SwarmAgentSpec("reviewer","Reviewer",selected[2], instructions = "Audit outputs and reply via A2A messaging.", enableAdvisor = true))))
            }) { Text("Launch swarm") }
        }
    }
    picker?.let { i ->
        ModelPicker(models, models.find { it.id == selected[i] }, true, agent.catalogLoading, null,
            { agent.refreshModels() }, { picker = null }, allowManual = true, title = "Model for ${roles[i]}") {
            selected = selected.mapIndexed { j, old -> if (i == j) it.id else old }; picker = null
        }
    }
}
