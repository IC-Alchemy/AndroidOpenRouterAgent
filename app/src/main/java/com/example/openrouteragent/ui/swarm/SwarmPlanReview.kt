package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
 * Each agent shows its skills as chips the owner can add and remove, and only one agent at a time can have the sandbox shell.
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
    // Every run states an output: the proposal's, else the one chosen on New swarm.
    val deliverable = proposal.deliverable ?: deliverableFor(draft.request.outputType)
    val launch: Result<SwarmLaunch> = if (limits != null) runCatching {
        proposal.copy(deliverable = deliverable).toLaunch(proposal.improvedPlan, team, limits.budget, limits.turns, agentModel, form.hiring, limits.waitMinutes,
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
                    ReviewRow(member, lead = i == team.leadIndex(), model = member.model.ifBlank { agentModel }, skills = proposal.skills,
                        shellAvailable = proposal.shellAvailable, onModel = { onPickModel(i) },
                        onEdit = { editing = i }, onLead = { edit(team.mapIndexed { j, a -> a.copy(entrypoint = j == i) }) },
                        onShell = { edit(team.withShell(i, !member.enableShell)) },
                        onSkills = { changed -> edit(team.mapIndexed { j, a -> if (j == i) changed else a }) },
                        onRemove = { edit(team.filterIndexed { j, _ -> j != i }) })
                }
            }
        }
        DeliverableSection(deliverable, draft.request.outputType, proposal.shellAvailable, resetKey = draft.request) {
            onDraft(draft.copy(proposal = proposal.copy(deliverable = it)))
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
        val shellHolder = team.withIndex().firstOrNull { (j, a) -> j != i && a.enableShell }?.value?.name
        AgentEditor(team.getOrNull(i), proposal.shellAvailable, shellHolder, onDismiss = { editing = null }) { edited ->
            val next = if (i in team.indices) team.mapIndexed { j, a -> if (j == i) edited else a } else team + edited
            // Saving with the shell on takes it from whoever had it: one agent per run may use the shell.
            edit(if (edited.enableShell) next.withShell(if (i in team.indices) i else next.lastIndex, true) else next)
            editing = null
        }
    }
}

internal val deliverableTypes = listOf("miniapp" to "Mini app", "website" to "Website", "document" to "Document", "code" to "Code", "data" to "Data")
/** An example main file for each type, shown while the field is empty. */
private val examplePrimary = mapOf("document" to "report.md", "website" to "index.html", "miniapp" to "index.html", "code" to "src/main.py",
    "data" to "data.csv")

/**
 * What the run must hand over: its type, the main file, the files, what done means and, when the server has a sandbox (or the
 * proposal already has some), commands that must succeed at the end. Every edit goes into the draft at once. Picking another
 * type starts that type's files afresh. Checks other than commands stay as the server proposed them. [plannedType] is what the
 * plan was written for; [resetKey] is the proposal, so a new one starts fresh.
 */
@Composable private fun DeliverableSection(deliverable: Deliverable, plannedType: String, shellAvailable: Boolean, resetKey: Any,
    onChange: (Deliverable) -> Unit) {
    SwarmSectionHeader("Deliverable")
    run {
        // The line lists keep their own text, so a blank line or a half-typed entry survives while typing.
        var files by remember(resetKey, deliverable.type) { mutableStateOf(deliverable.files.joinToString("\n")) }
        var commands by remember(resetKey, deliverable.type) { mutableStateOf(deliverable.commands.mapNotNull { it.command }.joinToString("\n")) }
        val mono = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            deliverableTypes.forEach { (type, label) ->
                FilterChip(deliverable.type == type, { if (type != deliverable.type) onChange(deliverableFor(type, deliverable)) }, label = { Text(label) })
            }
        }
        if (deliverable.type != plannedType) Text("The plan was written for a ${deliverableTypes.firstOrNull { it.first == plannedType }?.second ?: plannedType}. Start over to plan for this output.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
        OutlinedTextField(deliverable.primary.orEmpty(), { onChange(deliverable.copy(primary = it)) }, label = { Text("Main file") },
            placeholder = { Text(examplePrimary[deliverable.type] ?: "index.html") }, singleLine = true, textStyle = mono, modifier = Modifier.fillMaxWidth(),
            supportingText = if (deliverable.type == "miniapp") { { Text("manifest.json is added for you.") } } else null)
        OutlinedTextField(files, { files = it; onChange(deliverable.withFileLines(it)) }, label = { Text("Files, one per line") },
            minLines = 2, maxLines = 6, textStyle = mono, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(deliverable.acceptance.orEmpty(), { onChange(deliverable.copy(acceptance = it)) }, label = { Text("Done means") },
            minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth())
        if (shellAvailable || deliverable.commands.isNotEmpty())
            OutlinedTextField(commands, { commands = it; onChange(deliverable.withCommandLines(it)) }, label = { Text("Check commands, one per line") },
                minLines = 1, maxLines = 6, textStyle = mono, modifier = Modifier.fillMaxWidth(),
                supportingText = { Text(if (shellAvailable) "Each runs in the sandbox when the lead finishes and must exit with 0."
                    else "This server has no sandbox, so these will be skipped.") })
    }
}

/**
 * One proposed agent: whether it is an existing library agent or new for this prompt, what it does, its skills, its model, and its
 * controls. [skills] is the server's whole skill list (empty from a server from before skills).
 */
@Composable private fun ReviewRow(a: ProposedAgent, lead: Boolean, model: String, skills: List<SwarmSkill>, shellAvailable: Boolean,
    onModel: () -> Unit, onEdit: () -> Unit, onLead: () -> Unit, onShell: () -> Unit, onSkills: (ProposedAgent) -> Unit, onRemove: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val name = a.name.ifBlank { "Unnamed agent" }
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AgentMonogram(name, size = 36.dp, lead = lead)
        Column(Modifier.weight(1f)) {
            Box {
                Row(Modifier.heightIn(min = 32.dp).clickable(enabled = !lead || shellAvailable, role = Role.Button, onClickLabel = "Agent options") { menu = true },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (lead) SwarmPill("Lead", MaterialTheme.colorScheme.primary)
                    // The tag says what the server did: picked an existing agent, or made one for this prompt.
                    if (a.isNew) SwarmPill("New", MaterialTheme.colorScheme.tertiary) else SwarmPill("Existing", MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DropdownMenu(menu, { menu = false }) {
                    if (!lead) DropdownMenuItem(text = { Text("Make lead") }, leadingIcon = { Icon(Icons.Default.Star, null) }, onClick = { menu = false; onLead() })
                    if (shellAvailable) DropdownMenuItem(text = { Text(if (a.enableShell) "Disable sandbox shell" else "Enable sandbox shell") },
                        onClick = { menu = false; onShell() })
                }
            }
            val sub = listOf(a.role, a.description).filter { it.isNotBlank() }.joinToString(" · ")
            if (sub.isNotBlank()) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            SkillChips(a, skills, onAdd = { onSkills(a.withSkill(it)) }, onRemove = { onSkills(a.withoutSkill(it)) })
            AssistChip(onClick = onModel, label = { Text(model.ifBlank { "Choose model" }, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                trailingIcon = { Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp)) }, modifier = Modifier.heightIn(min = 40.dp))
        }
        IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, "Edit $name") }
        IconButton(onClick = onRemove) { Icon(Icons.Default.Close, "Remove $name") }
    }
}

/**
 * The agent's skills as compact chips. Tapping a skill removes it; Add skill offers the server's other skills, up to
 * [MAX_AGENT_SKILLS]. The shell agent also shows the automatic sandbox shell skill, which can't be removed here: it follows the
 * shell switch. A server from before skills ([all] empty) shows only that one.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun SkillChips(a: ProposedAgent, all: List<SwarmSkill>, onAdd: (String) -> Unit, onRemove: (String) -> Unit) {
    var adding by remember { mutableStateOf(false) }
    val automatic = all.filter { it.auto }.map { it.id }.toSet() + SHELL_SKILL_ID
    val shown = a.skills.orEmpty().filterNot { it in automatic }
    val choices = if (all.isEmpty()) emptyList() else a.skillsToAdd(all)
    if (!a.enableShell && shown.isEmpty() && choices.isEmpty()) return
    val names = all.associate { it.id to it.name }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (a.enableShell) AutoSkillChip(all.firstOrNull { it.id in automatic }?.name ?: "Sandbox shell")
        shown.forEach { id ->
            val name = names[id] ?: id
            InputChip(selected = false, onClick = { onRemove(id) },
                label = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                trailingIcon = { Icon(Icons.Default.Close, "Remove skill $name", Modifier.size(14.dp)) })
        }
        if (choices.isNotEmpty()) Box {
            AssistChip(onClick = { adding = true }, label = { Text("Add skill") },
                leadingIcon = { Icon(Icons.Default.Add, null, Modifier.size(16.dp)) })
            DropdownMenu(adding, { adding = false }) {
                choices.forEach { skill ->
                    DropdownMenuItem(onClick = { adding = false; onAdd(skill.id) }, text = {
                        Column {
                            Text(skill.name)
                            if (skill.summary.isNotBlank()) Text(skill.summary, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    })
                }
            }
        }
    }
}

/** A skill chip that can't be removed because the server gives it by itself, shaped like the others so the row lines up. */
@Composable private fun AutoSkillChip(name: String) {
    val color = MaterialTheme.colorScheme.secondary
    Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        Surface(shape = MaterialTheme.shapes.small, color = color.copy(alpha = .12f), contentColor = color,
            border = BorderStroke(StudioHairlineWidth, color.copy(alpha = .35f)),
            modifier = Modifier.height(32.dp).semantics(mergeDescendants = true) { contentDescription = "$name, added automatically" }) {
            Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Default.Lock, null, Modifier.size(14.dp))
                Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                Text("auto", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * Edits one agent, or adds one when [start] is null. An agent the user adds counts as new. [shellHolder] is the other agent that
 * has the sandbox shell, if any: saving with the shell on takes it from that agent.
 */
@Composable private fun AgentEditor(start: ProposedAgent?, shellAvailable: Boolean, shellHolder: String?, onDismiss: () -> Unit,
    onSave: (ProposedAgent) -> Unit) {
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
                        Text(if (enableShell && shellHolder != null) "Only one agent can use the shell. Saving turns it off for $shellHolder."
                            else "Persistent server workspace with Bash, Python, pip and npm. Only one agent can use it.",
                            style = MaterialTheme.typography.bodySmall)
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
