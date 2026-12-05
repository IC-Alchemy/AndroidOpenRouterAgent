package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.data.swarm.*

/**
 * The one-time review of a proposal (docs/swarm-plan-review.md): the improved plan and the proposed team, both editable.
 * Approving launches a run with exactly what is on screen; nothing reaches the server as a run before that.
 * Every edit goes through [onDraft] into the view model, so the review survives closing the sheet or a failed launch.
 * Budget, turns, hiring and the models are the launcher's own run settings ([form]), not part of the proposal.
 */
@Composable internal fun SwarmPlanReviewContent(draft: SwarmDraft, form: LauncherForm, onForm: (LauncherForm) -> Unit,
    defaultModel: String, hasKey: Boolean, busy: Boolean, notice: String?, providerName: String = "OpenRouter", onDraft: (SwarmDraft) -> Unit, onPickModel: (Int) -> Unit,
    onPickAgentModel: () -> Unit = {}, onPickBackup: () -> Unit = {}, onStartOver: () -> Unit, onApprove: (SwarmLaunch, SwarmDraft) -> Unit) {
    val proposal = draft.proposal
    val team = proposal.agents
    val agentModel = form.agentModel ?: defaultModel
    var editing by remember { mutableStateOf<Int?>(null) }
    var showOriginal by remember(draft.request) { mutableStateOf(false) }
    val limits = form.limits()
    val launch: Result<SwarmLaunch> = if (limits != null) runCatching {
        proposal.toLaunch(proposal.improvedPlan, team, limits.budget, limits.turns, agentModel, form.hiring, limits.waitMinutes,
            form.backupModel ?: defaultModel)
    } else Result.failure(IllegalArgumentException("Budget, turns and wait must be positive numbers."))
    val blocker = launch.exceptionOrNull()?.message ?: if (!hasKey) "Add ${swarmKeyPhrase(providerName)} to launch." else null
    fun edit(agents: List<ProposedAgent>) = onDraft(draft.copy(proposal = proposal.copy(agents = agents)))

    LauncherColumn {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Review the plan", style = MaterialTheme.typography.headlineSmall)
            Text("Your request is rewritten as a plan, with a team picked for it. Change anything, then approve. Nothing runs until you do.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SwarmSectionHeader("Plan") {
            TextButton(onClick = { showOriginal = !showOriginal }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (showOriginal) "Hide what you asked" else "Show what you asked")
            }
        }
        if (showOriginal) Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
            Text(proposal.originalPrompt, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(12.dp))
        }
        OutlinedTextField(proposal.improvedPlan, { onDraft(draft.copy(proposal = proposal.copy(improvedPlan = it))) }, label = { Text("Plan") },
            minLines = 4, maxLines = 14, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium)

        SwarmSectionHeader(if (team.isNotEmpty()) "Team · ${team.size}" else "Team") {
            TextButton(onClick = { editing = -1 }, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Add agent")
            }
        }
        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.outlineVariant), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.animateContentSize()) {
                if (team.isEmpty()) SwarmEmptyState("No agents", "Add at least one agent to approve this plan.")
                team.forEachIndexed { i, member ->
                    if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = StudioHairlineWidth)
                    ReviewRow(member, lead = i == team.leadIndex(), model = member.model.ifBlank { agentModel }, onModel = { onPickModel(i) },
                        onEdit = { editing = i }, onLead = { edit(team.mapIndexed { j, a -> a.copy(entrypoint = j == i) }) },
                        onRemove = { edit(team.filterIndexed { j, _ -> j != i }) })
                }
            }
        }
        SwarmRunSettings(form, onForm, defaultModel, onPickAgentModel, onPickBackup)

        Button(onClick = { launch.getOrNull()?.let { onApprove(it, draft.copy(request = draft.request.copy(maxBudget = it.maxBudget, maxTurns = it.maxTurns))) } },
            enabled = !busy && blocker == null, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Icon(Icons.Default.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text("Approve and launch")
        }
        Text(blocker ?: "Starts a run with exactly this plan and team. Your $providerName key goes to your swarm server for this run only.",
            style = MaterialTheme.typography.bodySmall, color = if (blocker != null) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
        notice?.let { LauncherNotice(it, error = true) }
        TextButton(enabled = !busy, onClick = onStartOver, modifier = Modifier.heightIn(min = 48.dp)) { Text("Start over from your request") }
    }

    editing?.let { i ->
        AgentEditor(team.getOrNull(i), proposal.shellAvailable, onDismiss = { editing = null }) { edited ->
            edit(if (i in team.indices) team.mapIndexed { j, a -> if (j == i) edited else a } else team + edited)
            editing = null
        }
    }
}

/** One proposed agent: whether it is an existing library agent or new for this prompt, what it does, its model, and its controls. */
@Composable private fun ReviewRow(a: ProposedAgent, lead: Boolean, model: String, onModel: () -> Unit, onEdit: () -> Unit, onLead: () -> Unit,
    onRemove: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val name = a.name.ifBlank { "Unnamed agent" }
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AgentMonogram(name, size = 36.dp, lead = lead)
        Column(Modifier.weight(1f)) {
            Box {
                Row(Modifier.heightIn(min = 32.dp).clickable(enabled = !lead, role = Role.Button, onClickLabel = "Agent options") { menu = true },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (lead) SwarmPill("Lead", MaterialTheme.colorScheme.primary)
                    // The tag says what the server did: picked an existing agent, or made one for this prompt.
                    if (a.isNew) SwarmPill("New", MaterialTheme.colorScheme.tertiary) else SwarmPill("Existing", MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("Make lead") }, leadingIcon = { Icon(Icons.Default.Star, null) }, onClick = { menu = false; onLead() })
                }
            }
            val sub = listOf(a.role, a.description).filter { it.isNotBlank() }.joinToString(" · ")
            if (a.enableShell) SwarmPill("Sandbox shell", MaterialTheme.colorScheme.secondary)
            if (sub.isNotBlank()) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            AssistChip(onClick = onModel, label = { Text(model.ifBlank { "Choose model" }, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                trailingIcon = { Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp)) }, modifier = Modifier.heightIn(min = 40.dp))
        }
        IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, "Edit $name") }
        IconButton(onClick = onRemove) { Icon(Icons.Default.Close, "Remove $name") }
    }
}

/** Edits one agent, or adds one when [start] is null. An agent the user adds counts as new. */
@Composable private fun AgentEditor(start: ProposedAgent?, shellAvailable: Boolean, onDismiss: () -> Unit, onSave: (ProposedAgent) -> Unit) {
    var name by remember(start) { mutableStateOf(start?.name.orEmpty()) }
    var role by remember(start) { mutableStateOf(start?.role.orEmpty()) }
    var description by remember(start) { mutableStateOf(start?.description.orEmpty()) }
    var instructions by remember(start) { mutableStateOf(start?.instructions.orEmpty()) }
    var task by remember(start) { mutableStateOf(start?.initialTask.orEmpty()) }
    var enableShell by remember(start) { mutableStateOf(start?.enableShell == true) }
    val library = start?.catalogId != null
    val nameOk = isValidAgentName(name)
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(if (start == null) "Add agent" else "Edit ${start.name.ifBlank { "agent" }}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    isError = name.isNotBlank() && !nameOk, supportingText = { Text("Letters, numbers, spaces, _ and -.") })
                OutlinedTextField(role, { role = it }, label = { Text("Role") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(description, { description = it }, label = { Text("What it does") }, minLines = 2, modifier = Modifier.fillMaxWidth())
                if (start?.entrypoint != true) OutlinedTextField(task, { task = it }, label = { Text("Initial assignment") },
                    minLines = 2, modifier = Modifier.fillMaxWidth())
                if (shellAvailable) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Sandbox shell")
                        Text("Persistent server workspace with Bash, Python, pip and npm.", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = enableShell, onCheckedChange = { enableShell = it })
                }
                OutlinedTextField(instructions, { instructions = it }, label = { Text(if (library) "Extra instructions (optional)" else "Instructions (optional)") },
                    minLines = 3, modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text(if (library) "This agent keeps its own library prompt. Anything you write here is added to it."
                        else "Leave empty to build them from the role and description.") })
            }
        },
        confirmButton = {
            TextButton(enabled = nameOk, onClick = {
                val base = start ?: ProposedAgent(isNew = true)
                onSave(base.copy(name = name.trim(), role = role.trim(), description = description.trim(), instructions = instructions.trim(),
                    initialTask = task.trim().take(2000), enableShell = shellAvailable && enableShell))
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
