package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.*
import com.example.openrouteragent.data.swarm.*
import kotlinx.serialization.json.*

/**
 * Starts a swarm. The main path asks the server to improve the prompt into a plan and propose a team, then shows
 * [SwarmPlanReview] once so the user can approve or edit it. The fixed three-agent team is still available and
 * launches directly, as before.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SwarmLauncherSheet(agent: AgentViewModel, busy: Boolean, notice: String?, draft: SwarmDraft?,
    onDismiss: () -> Unit, onPropose: (SwarmProposalRequest) -> Unit, onDiscardDraft: () -> Unit,
    onLaunch: (SwarmLaunch, SwarmDraft?) -> Unit) {
    val models = agent.availableModels.filterNot { isOpenAiModel(it.id) || isCustomModel(it.id) }
    val default = models.firstOrNull { it.id == agent.config.model && it.supportsTools }?.id
        ?: models.firstOrNull { it.supportsTools }?.id.orEmpty()
    val roles = listOf("Lead","Coder","Reviewer","research_worker")
    var selected by remember { mutableStateOf(List(4) { default }) }
    var planModel by remember { mutableStateOf(default) }
    var goal by remember { mutableStateOf("") }
    var budget by remember { mutableStateOf("0.50") }
    var turns by remember { mutableStateOf("12") }
    var picker by remember { mutableStateOf<Int?>(null) }
    var showFixed by remember { mutableStateOf(false) }
    val amount = budget.toDoubleOrNull()
    val limit = turns.toIntOrNull()
    val settingsValid = goal.isNotBlank() && amount != null && amount.isFinite() && amount > 0 && limit != null && limit > 0 &&
        agent.config.apiKey.isNotBlank()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (draft != null) {
                SwarmPlanReview(agent, models, draft, busy, notice, onStartOver = {
                    goal = draft.proposal.originalPrompt; onDiscardDraft()
                }, onApprove = onLaunch)
            } else {
                Text("Launch cloud swarm", style = MaterialTheme.typography.titleLarge)
                OutlinedTextField(goal, { goal = it }, label = { Text("What should the swarm do?") }, minLines = 3, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(budget, { budget = it }, label = { Text("Max budget (USD)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(turns, { turns = it }, label = { Text("Max turns") }, modifier = Modifier.weight(1f), singleLine = true)
                }
                OutlinedButton(onClick = { picker = PLAN_MODEL }, modifier = Modifier.fillMaxWidth()) {
                    Text("Default agent model · ${planModel.ifBlank { "Choose model" }}")
                }
                Text("I'll turn your request into a clear plan and pick a team for it, making new agents where they help. You approve or edit both before anything runs.",
                    style = MaterialTheme.typography.bodySmall)
                notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Button(enabled = !busy && settingsValid && planModel.isNotBlank(), onClick = {
                    onPropose(SwarmProposalRequest(goal.trim(), requireNotNull(amount), requireNotNull(limit), planModel))
                }, modifier = Modifier.fillMaxWidth()) {
                    if (busy) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Planning…")
                    } else Text("Plan and review team")
                }
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Fixed team, no review", Modifier.weight(1f))
                    Switch(showFixed, { showFixed = it })
                }
                if (showFixed) {
                    OutlinedButton(onClick = {
                        goal = "Research a small Kotlin task, implement it, and have the reviewer audit the result."
                        budget = "0.50"; turns = "12"; selected = List(4) { default }
                    }) { Text("Research + Code + Review Team") }
                    roles.forEachIndexed { i, role ->
                        OutlinedButton(onClick = { picker = i }, modifier = Modifier.fillMaxWidth()) {
                            Text("$role · ${selected[i].ifBlank { "Choose model" }}")
                        }
                    }
                    Button(enabled = !busy && settingsValid && selected.all { it.isNotBlank() }, onClick = {
                        val worker = buildJsonObject {
                            put("type","openrouter:subagent"); put("name","research_worker"); put("model",selected[3]); put("inheritFunctions",true)
                            putJsonArray("tools") { add(buildJsonObject { put("type","openrouter:web_search") }) }
                        }
                        onLaunch(SwarmLaunch(goal.trim(), requireNotNull(amount), requireNotNull(limit), listOf(
                            SwarmAgentSpec("lead","Lead",selected[0], entrypoint = true, instructions = "Delegate research to research_worker. Publish tasks and coordinate peers.", tools = listOf(worker)),
                            SwarmAgentSpec("coder","Coder",selected[1], instructions = "Claim tasks from the blackboard, implement them, and message Reviewer."),
                            SwarmAgentSpec("reviewer","Reviewer",selected[2], instructions = "Audit outputs and reply via A2A messaging.", enableAdvisor = true))), null)
                    }) { Text("Launch fixed team") }
                }
                Text("Your OpenRouter key is sent to the configured VPS when planning and when launching, and planning uses a little OpenRouter credit. The server must enforce budget and cancellation.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    picker?.let { i ->
        val current = if (i == PLAN_MODEL) planModel else selected[i]
        ModelPicker(models, models.find { it.id == current }, true, agent.catalogLoading, null,
            { agent.refreshModels() }, { picker = null }, allowManual = true,
            title = if (i == PLAN_MODEL) "Default agent model" else "Model for ${roles[i]}") {
            if (i == PLAN_MODEL) planModel = it.id
            else selected = selected.mapIndexed { j, old -> if (i == j) it.id else old }
            picker = null
        }
    }
}

private const val PLAN_MODEL = -1
