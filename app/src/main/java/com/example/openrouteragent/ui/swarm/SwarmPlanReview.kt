package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.*
import com.example.openrouteragent.data.swarm.*

/**
 * The one-time review of a proposal: the improved plan and the proposed team, both editable. Approving launches
 * a run with exactly what is on screen; nothing reaches the server as a run before that.
 */
@Composable internal fun SwarmPlanReview(agent: AgentViewModel, models: List<CatalogModel>, draft: SwarmDraft,
    busy: Boolean, notice: String?, onStartOver: () -> Unit, onApprove: (SwarmLaunch, SwarmDraft) -> Unit) {
    var plan by remember(draft) { mutableStateOf(draft.proposal.improvedPlan) }
    var team by remember(draft) { mutableStateOf(draft.proposal.agents.leadFirstFlagged()) }
    var budget by remember(draft) { mutableStateOf(draft.request.maxBudget.toString()) }
    var turns by remember(draft) { mutableStateOf(draft.request.maxTurns.toString()) }
    var editing by remember(draft) { mutableStateOf<Int?>(null) }
    var picker by remember(draft) { mutableStateOf<Int?>(null) }
    var showOriginal by remember(draft) { mutableStateOf(false) }
    val defaultModel = draft.request.defaultModel
    val amount = budget.toDoubleOrNull()
    val limit = turns.toIntOrNull()
    val launch: Result<SwarmLaunch> = if (amount != null && limit != null) runCatching {
        draft.proposal.toLaunch(plan, team, amount, limit, defaultModel)
    } else Result.failure(IllegalArgumentException("Set a budget and turn limit."))

    Text("Review the plan", style = MaterialTheme.typography.titleLarge)
    Text("I rewrote your request as a plan and picked a team for it. Change anything you like, then approve. Nothing runs until you do.",
        style = MaterialTheme.typography.bodyMedium)
    TextButton(onClick = { showOriginal = !showOriginal }) { Text(if (showOriginal) "Hide what you asked" else "Show what you asked") }
    if (showOriginal) Text(draft.proposal.originalPrompt, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    OutlinedTextField(plan, { plan = it }, label = { Text("Plan") }, minLines = 4, modifier = Modifier.fillMaxWidth())

    Text("Team (${team.size})", style = MaterialTheme.typography.titleMedium)
    if (team.isEmpty()) Text("No agents yet. Add one to approve.", color = MaterialTheme.colorScheme.error)
    team.forEachIndexed { i, member ->
        AgentCard(member, lead = i == team.leadIndex(), model = member.model.ifBlank { defaultModel },
            onModel = { picker = i }, onEdit = { editing = i },
            onLead = { team = team.mapIndexed { j, a -> a.copy(entrypoint = j == i) } },
            onRemove = { team = team.filterIndexed { j, _ -> j != i } })
    }
    OutlinedButton(onClick = { editing = -1 }, modifier = Modifier.fillMaxWidth()) { Text("Add agent") }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(budget, { budget = it }, label = { Text("Max budget (USD)") }, modifier = Modifier.weight(1f), singleLine = true)
        OutlinedTextField(turns, { turns = it }, label = { Text("Max turns") }, modifier = Modifier.weight(1f), singleLine = true)
    }
    launch.exceptionOrNull()?.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = !busy, onClick = onStartOver) { Text("Start over") }
        Button(enabled = !busy && launch.isSuccess && agent.config.apiKey.isNotBlank(), onClick = {
            val spec = launch.getOrNull() ?: return@Button
            onApprove(spec, draft.copy(
                request = draft.request.copy(maxBudget = spec.maxBudget, maxTurns = spec.maxTurns),
                proposal = draft.proposal.copy(improvedPlan = plan, agents = team)))
        }) { Text("Approve and launch") }
    }

    editing?.let { i ->
        AgentEditor(team.getOrNull(i), onDismiss = { editing = null }) { edited ->
            team = if (i in team.indices) team.mapIndexed { j, a -> if (j == i) edited else a } else team + edited
            editing = null
        }
    }
    picker?.let { i ->
        team.getOrNull(i)?.let { member -> ModelPicker(models, models.find { it.id == member.model.ifBlank { defaultModel } }, true, agent.catalogLoading, null,
            { agent.refreshModels() }, { picker = null }, allowManual = true, title = "Model for ${member.name}") { chosen ->
            team = team.mapIndexed { j, a -> if (j == i) a.copy(model = chosen.id) else a }
            picker = null
        } }
    }
}

/** The lead is the first agent flagged as entrypoint, else the first agent; same rule as [toLaunch]. */
private fun List<ProposedAgent>.leadIndex() = indexOfFirst { it.entrypoint }.coerceAtLeast(0)
/** Leaves at most one agent flagged, so the "Lead" label and the launch agree. */
private fun List<ProposedAgent>.leadFirstFlagged(): List<ProposedAgent> {
    val lead = leadIndex()
    return mapIndexed { i, a -> a.copy(entrypoint = i == lead) }
}

@Composable private fun AgentCard(member: ProposedAgent, lead: Boolean, model: String, onModel: () -> Unit,
    onEdit: () -> Unit, onLead: () -> Unit, onRemove: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(member.name.ifBlank { "Unnamed agent" }, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f, fill = false))
                if (lead) TeamTag("Lead")
                TeamTag(if (member.isNew) "New" else "Existing")
            }
            if (member.role.isNotBlank()) Text(member.role, style = MaterialTheme.typography.bodyMedium)
            if (member.description.isNotBlank()) Text(member.description, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onModel, contentPadding = PaddingValues(0.dp)) {
                Text("Model · ${model.ifBlank { "Choose model" }}")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onEdit) { Text("Edit") }
                if (!lead) TextButton(onClick = onLead) { Text("Make lead") }
                TextButton(onClick = onRemove) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@Composable private fun TeamTag(label: String) {
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
    }
}

/** Edits one agent, or adds one when [start] is null. An agent the user adds counts as new. */
@Composable private fun AgentEditor(start: ProposedAgent?, onDismiss: () -> Unit, onSave: (ProposedAgent) -> Unit) {
    var name by remember(start) { mutableStateOf(start?.name.orEmpty()) }
    var role by remember(start) { mutableStateOf(start?.role.orEmpty()) }
    var description by remember(start) { mutableStateOf(start?.description.orEmpty()) }
    var instructions by remember(start) { mutableStateOf(start?.instructions.orEmpty()) }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(if (start == null) "Add agent" else "Edit ${start.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(role, { role = it }, label = { Text("Role") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(description, { description = it }, label = { Text("What it does") }, minLines = 2, modifier = Modifier.fillMaxWidth())
                val library = start?.catalogId != null
                OutlinedTextField(instructions, { instructions = it }, label = { Text(if (library) "Extra instructions (optional)" else "Instructions (optional)") },
                    minLines = 3, modifier = Modifier.fillMaxWidth())
                Text(if (library) "This agent keeps its own library prompt. Anything you write here is added to it."
                    else "Leave instructions empty to build them from the role and description.", style = MaterialTheme.typography.bodySmall)
                Text("Names can use letters, numbers, spaces, _ and -.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                val base = start ?: ProposedAgent(isNew = true)
                onSave(base.copy(name = name.trim(), role = role.trim(), description = description.trim(), instructions = instructions.trim()))
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
