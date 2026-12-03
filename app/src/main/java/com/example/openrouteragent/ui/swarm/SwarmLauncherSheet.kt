package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.*
import com.example.openrouteragent.data.swarm.*

/** Propose, then approve: goal → planner proposes a team from the library → edit → launch. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SwarmLauncherSheet(agent: AgentViewModel, swarm: SwarmViewModel, onDismiss: () -> Unit, onLaunch: (SwarmLaunch) -> Unit) {
    val models = agent.availableModels.filterNot { isOpenAiModel(it.id) || isCustomModel(it.id) }
    val default = models.firstOrNull { it.id == agent.config.model && it.supportsTools }?.id
        ?: models.firstOrNull { it.supportsTools }?.id.orEmpty()
    val goals by swarm.goals.collectAsState()
    val library by swarm.library.collectAsState()
    val proposal by swarm.proposal.collectAsState()
    // Draft and form live in the view model, so closing the sheet (or rotating) never loses a typed goal or team edits.
    val draft by swarm.draft.collectAsState()
    val form by swarm.form.collectAsState()
    LaunchedEffect(Unit) { swarm.loadLibrary() }
    val planner = plannerFor(agent.config, default)
    var picking by remember { mutableStateOf<DraftAgent?>(null) }
    var pickingBackup by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        SwarmLauncherContent(goals, proposal, draft, swarm::setDraft, form, swarm::setForm, library, "planner: ${planner.model} (${planner.kind})", default,
            agent.config.apiKey.isNotBlank(), onPropose = { swarm.propose(it, planner, agent.config.apiKey, default) },
            onPickModel = { picking = it }, onPickBackup = { pickingBackup = true }, onSaveGoal = swarm::saveGoal, onDeleteGoal = swarm::deleteGoal,
            onLoadLibrary = swarm::loadLibrary, onLaunch = onLaunch)
    }
    if (pickingBackup) ModelPicker(models, models.find { it.id == (form.backupModel ?: default) }, true, agent.catalogLoading, null,
        { agent.refreshModels() }, { pickingBackup = false }, allowManual = true, title = "Backup model") { model ->
        swarm.setForm(form.copy(backupModel = model.id)); pickingBackup = false
    }
    picking?.let { target ->
        ModelPicker(models, models.find { it.id == target.model }, true, agent.catalogLoading, null, { agent.refreshModels() },
            { picking = null }, allowManual = true, title = "Model for ${target.name}") { model ->
            draft?.let { swarm.setDraft(it.setModel(target.catalogId, model.id)) }; picking = null
        }
    }
}

private val hiringOptions = listOf(Hiring.OFF to "Off", Hiring.CATALOG to "Library only", Hiring.INVENT to "Invent")
private fun hiringHelp(h: Hiring) = when (h) {
    Hiring.OFF -> "The team stays as launched."
    Hiring.CATALOG -> "Agents may hire more specialists from the library."
    Hiring.INVENT -> "Agents may hire from the library or write a new specialist."
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SwarmLauncherContent(goals: List<SwarmGoal>, proposal: Proposal, draft: TeamDraft?, onDraft: (TeamDraft) -> Unit,
    form: LauncherForm, onForm: (LauncherForm) -> Unit, library: SwarmLibrary?, plannerLabel: String, defaultModel: String, hasKey: Boolean, onPropose: (String) -> Unit,
    onPickModel: (DraftAgent) -> Unit, onPickBackup: () -> Unit = {}, onSaveGoal: (SwarmGoal) -> Unit, onDeleteGoal: (String) -> Unit, onLoadLibrary: () -> Unit,
    onLaunch: (SwarmLaunch) -> Unit) {
    val title = form.title; val goal = form.goal; val budget = form.budget; val turns = form.turns; val wait = form.wait; val hiring = form.hiring
    var menu by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    val amount = budget.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
    val limit = turns.toIntOrNull()?.takeIf { it > 0 }
    val minutes = wait.toIntOrNull()?.takeIf { it > 0 }
    val team = draft?.takeIf { it.lead != null && it.agents.all { a -> a.model.isNotBlank() } }
    val blocker = when {
        goal.isBlank() -> "Describe a goal to launch."
        team == null -> if (draft?.lead == null) "Propose or add a team with a lead." else "Choose a model for every agent."
        amount == null || limit == null || minutes == null -> "Budget, turns and wait must be positive numbers."
        !hasKey -> "Add an OpenRouter key to launch."
        else -> null
    }
    val user = goals.firstOrNull { it.title == title && !it.builtIn }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp)
        .navigationBarsPadding().imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("New swarm", style = MaterialTheme.typography.headlineSmall)
            Text("Describe the goal, review the proposed team, then launch.", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SwarmSectionHeader("Goal") {
            if (goal.isNotBlank()) IconButton(onClick = { naming = true }) { Icon(Icons.Outlined.Star, "Save goal") }
            if (user != null) IconButton(onClick = { onDeleteGoal(user.title); onForm(form.copy(title = null)) }) { Icon(Icons.Default.Delete, "Delete saved goal") }
            Box {
                TextButton(onClick = { menu = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(title ?: "Choose a goal"); Icon(Icons.Default.ArrowDropDown, null)
                }
                DropdownMenu(menu, { menu = false }) {
                    goals.forEach { g ->
                        DropdownMenuItem(text = { Text(g.title) },
                            leadingIcon = { Icon(if (g.builtIn) Icons.Default.Star else Icons.Default.Person, null) },
                            onClick = {
                                menu = false
                                onForm(form.copy(title = g.title, goal = g.goal, budget = "%.2f".format(java.util.Locale.US, g.budget),
                                    turns = g.turns.toString(), hiring = g.hiring, wait = g.questionWaitMinutes.toString()))
                            })
                    }
                }
            }
        }
        OutlinedTextField(goal, { onForm(form.copy(goal = it)) }, label = { Text("Goal") }, minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val loading = proposal == Proposal.Loading
            FilledTonalButton(onClick = { onPropose(goal.trim()) }, enabled = goal.isNotBlank() && !loading && hasKey,
                modifier = Modifier.heightIn(min = 48.dp)) {
                if (loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                else Icon(Icons.Default.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp)); Text(if (loading) "Proposing…" else "Propose team")
            }
            Telemetry(plannerLabel, Modifier.weight(1f))
        }
        SwarmTeamSection(proposal, draft, onDraft, library, defaultModel, onPickModel, onLoadLibrary)
        SwarmSectionHeader("Run settings")
        Text("Hiring during the run", style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            hiringOptions.forEachIndexed { i, (value, label) ->
                SegmentedButton(hiring == value, { onForm(form.copy(hiring = value)) }, SegmentedButtonDefaults.itemShape(i, hiringOptions.size)) { Text(label) }
            }
        }
        Text(hiringHelp(hiring), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val numbers = KeyboardOptions(keyboardType = KeyboardType.Decimal)
            OutlinedTextField(budget, { onForm(form.copy(budget = it)) }, label = { Text("Budget") }, prefix = { Text("$") }, singleLine = true,
                keyboardOptions = numbers, modifier = Modifier.weight(1f))
            OutlinedTextField(turns, { onForm(form.copy(turns = it)) }, label = { Text("Turns") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
            OutlinedTextField(wait, { onForm(form.copy(wait = it)) }, label = { Text("Wait") }, suffix = { Text("min") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
        }
        Text("Wait is how long an important question holds its agent before it goes ahead with its assumption.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val backup = form.backupModel ?: defaultModel
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Backup model", style = MaterialTheme.typography.labelLarge)
                Text("Answers when an agent's own model can't (rate limits, outages).", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AssistChip(onClick = onPickBackup, label = { Text(backup.ifBlank { "None" }, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }, modifier = Modifier.widthIn(max = 200.dp).heightIn(min = 40.dp))
            if (backup.isNotBlank()) IconButton(onClick = { onForm(form.copy(backupModel = "")) }) { Icon(Icons.Default.Close, "No backup model") }
        }
        Button(onClick = { onLaunch(team!!.toLaunch(goal, amount!!, limit!!, hiring, minutes!!, backup)) }, enabled = blocker == null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Icon(Icons.Default.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text("Launch swarm")
        }
        Text(blocker ?: "Your OpenRouter key goes to your swarm server for this run only.", style = MaterialTheme.typography.bodySmall,
            color = if (blocker != null) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (naming) {
        var name by remember { mutableStateOf(title?.takeIf { user != null } ?: goal.take(32).trim()) }
        AlertDialog(onDismissRequest = { naming = false }, title = { Text("Save goal") },
            text = { OutlinedTextField(name, { name = it }, label = { Text("Title") }, singleLine = true) },
            confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = {
                onSaveGoal(SwarmGoal(name.trim(), goal.trim(), amount ?: 2.0, limit ?: 40, hiring, minutes ?: 10)); onForm(form.copy(title = name.trim())); naming = false
            }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { naming = false }) { Text("Cancel") } })
    }
}
