package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.*
import com.example.openrouteragent.data.swarm.*

/**
 * Starts a swarm. The goal and run settings come first; then the main path asks the server to rewrite the goal as a plan and
 * propose a team ([SwarmViewModel.propose]) and shows [SwarmPlanReviewContent] once so the user can approve or edit it.
 * Building the team by hand from the library stays reachable under its own heading, and opens by itself when the server
 * can't review plans.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SwarmLauncherSheet(agent: AgentViewModel, swarm: SwarmViewModel, onDismiss: () -> Unit,
    onLaunch: (SwarmLaunch, SwarmDraft?) -> Unit) {
    // The swarm runs on the selected model's provider, with the model IDs that provider knows.
    val provider = SwarmProvider.forConfig(agent.config)
    val models = provider.models(agent.availableModels)
    val default = provider.defaultModel(agent.config, models)
    val goals by swarm.goals.collectAsState()
    val library by swarm.library.collectAsState()
    val proposal by swarm.proposal.collectAsState()
    // The form, the by-hand team and the pending review live in the view model, so closing the sheet (or rotating) never
    // loses a typed goal, a team edit or a plan the user was still reading.
    val team by swarm.team.collectAsState()
    val draft by swarm.draft.collectAsState()
    val form by swarm.form.collectAsState()
    val review by swarm.review.collectAsState()
    val busy by swarm.busy.collectAsState()
    val notice by swarm.notice.collectAsState()
    LaunchedEffect(Unit) { swarm.loadLibrary() }
    val planner = plannerFor(agent.config, default)
    val agentModel = form.agentModel ?: default
    var picking by remember { mutableStateOf<DraftAgent?>(null) }
    var pickingReview by remember { mutableStateOf<Int?>(null) }
    var pickingBackup by remember { mutableStateOf(false) }
    var pickingAgent by remember { mutableStateOf(false) }
    val hasKey = provider.problem == null
    // A proposed agent's model has to be one the selected provider offers, unless that provider is OpenRouter.
    val providerModels = if (provider.isOpenRouter) null else models.map { it.id }.toSet()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val pending = draft
        if (pending != null) SwarmPlanReviewContent(pending, form, swarm::setForm, default, hasKey, busy, notice,
            providerName = provider.name, onDraft = swarm::editDraft, onPickModel = { pickingReview = it }, onPickAgentModel = { pickingAgent = true },
            onPickBackup = { pickingBackup = true }, onStartOver = { swarm.setForm(startOverForm(form, pending)); swarm.discardDraft() }, onApprove = onLaunch)
        else SwarmLauncherContent(goals, proposal, team, swarm::setTeam, form, swarm::setForm, library,
            "planner: ${planner.model} (${planner.kind})", default, hasKey, providerName = provider.name,
            onSuggest = { swarm.suggestTeam(it, planner, provider, agentModel) },
            onPickModel = { picking = it }, onPickBackup = { pickingBackup = true }, onPickAgentModel = { pickingAgent = true },
            onSaveGoal = swarm::saveGoal, onDeleteGoal = swarm::deleteGoal, onLoadLibrary = swarm::loadLibrary, onLaunch = { onLaunch(it, null) },
            review = review, notice = notice, onPlan = { swarm.propose(it, provider, providerModels) })
    }
    if (pickingAgent) ModelPicker(models, models.find { it.id == agentModel }, true, agent.catalogLoading, null,
        { agent.refreshModels() }, { pickingAgent = false }, allowManual = true, title = "Agent model") { model ->
        swarm.setForm(form.copy(agentModel = model.id)); pickingAgent = false
    }
    if (pickingBackup) ModelPicker(models, models.find { it.id == (form.backupModel ?: default) }, true, agent.catalogLoading, null,
        { agent.refreshModels() }, { pickingBackup = false }, allowManual = true, title = "Backup model") { model ->
        swarm.setForm(form.copy(backupModel = model.id)); pickingBackup = false
    }
    picking?.let { target ->
        ModelPicker(models, models.find { it.id == target.model }, true, agent.catalogLoading, null, { agent.refreshModels() },
            { picking = null }, allowManual = true, title = "Model for ${target.name}") { model ->
            team?.let { swarm.setTeam(it.setModel(target.catalogId, model.id)) }; picking = null
        }
    }
    pickingReview?.let { i ->
        val member = draft?.proposal?.agents?.getOrNull(i)
        if (member != null) ModelPicker(models, models.find { it.id == member.model.ifBlank { agentModel } }, true, agent.catalogLoading, null,
            { agent.refreshModels() }, { pickingReview = null }, allowManual = true, title = "Model for ${member.name.ifBlank { "this agent" }}") { model ->
            draft?.let { d -> swarm.editDraft(d.copy(proposal = d.proposal.copy(agents = d.proposal.agents.mapIndexed { j, a ->
                if (j == i) a.copy(model = model.id) else a }))) }
            pickingReview = null
        } else pickingReview = null
    }
}

/** The sheet's scrolling column; the launcher and the plan review share it so they look and scroll the same. */
@Composable internal fun LauncherColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp)
        .navigationBarsPadding().imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

/** The run limits typed in the launcher, or null while any of them isn't a positive number. */
internal data class RunLimits(val budget: Double, val turns: Int, val waitMinutes: Int)
internal fun LauncherForm.amountOrNull() = budget.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
internal fun LauncherForm.turnsOrNull() = turns.toIntOrNull()?.takeIf { it > 0 }
internal fun LauncherForm.waitOrNull() = wait.toIntOrNull()?.takeIf { it > 0 }
internal fun LauncherForm.limits(): RunLimits? {
    val amount = amountOrNull(); val limit = turnsOrNull(); val minutes = waitOrNull()
    return if (amount != null && limit != null && minutes != null) RunLimits(amount, limit, minutes) else null
}

/** What the owner will end up holding for each output, said before anything runs. */
private fun outputHelp(type: String) = when (type) {
    "miniapp" -> "One app you can add to Mini apps and open on this phone."
    "website" -> "Web files. Several files arrive as a zip you unpack on a computer."
    "document" -> "A document to read. Several files arrive as a zip."
    "code" -> "Code files. Usually a zip you unpack on a computer."
    else -> "Data files. Several files arrive as a zip."
}

private val hiringOptions = listOf(Hiring.OFF to "Off", Hiring.CATALOG to "Library only", Hiring.INVENT to "Invent")
private fun hiringHelp(h: Hiring) = when (h) {
    Hiring.OFF -> "The team stays as launched."
    Hiring.CATALOG -> "Agents may hire more specialists from the library."
    Hiring.INVENT -> "Agents may hire from the library or write a new specialist."
}

/** Hiring, budget, turns, wait, and the two models. Shared by the launcher and the plan review, so both edit the same form. */
@Composable internal fun SwarmRunSettings(form: LauncherForm, onForm: (LauncherForm) -> Unit, defaultModel: String,
    onPickAgentModel: () -> Unit, onPickBackup: () -> Unit) {
    SwarmSectionHeader("Run settings")
    Text("Hiring during the run", style = MaterialTheme.typography.labelLarge)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        hiringOptions.forEachIndexed { i, (value, label) ->
            SegmentedButton(form.hiring == value, { onForm(form.copy(hiring = value)) }, SegmentedButtonDefaults.itemShape(i, hiringOptions.size)) { Text(label) }
        }
    }
    Text(hiringHelp(form.hiring), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(form.budget, { onForm(form.copy(budget = it)) }, label = { Text("Budget") }, prefix = { Text("$") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
        OutlinedTextField(form.turns, { onForm(form.copy(turns = it)) }, label = { Text("Turns") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
        OutlinedTextField(form.wait, { onForm(form.copy(wait = it)) }, label = { Text("Wait") }, suffix = { Text("min") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
    }
    Text("Wait is how long an important question holds its agent before it goes ahead with its assumption.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    ModelSetting("Agent model", "Used by agents that don't have a model of their own.", form.agentModel ?: defaultModel, onPickAgentModel)
    val backup = form.backupModel ?: defaultModel
    ModelSetting("Backup model", "Answers when an agent's own model can't (rate limits, outages).", backup, onPickBackup,
        onClear = if (backup.isNotBlank()) ({ onForm(form.copy(backupModel = "")) }) else null, clearLabel = "No backup model")
}

@Composable private fun ModelSetting(title: String, help: String, model: String, onPick: () -> Unit, onClear: (() -> Unit)? = null,
    clearLabel: String = "") {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelLarge)
            Text(help, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        AssistChip(onClick = onPick, label = { Text(model.ifBlank { "None" }, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }, modifier = Modifier.widthIn(max = 200.dp).heightIn(min = 40.dp))
        if (onClear != null) IconButton(onClick = onClear) { Icon(Icons.Default.Close, clearLabel) }
    }
}

/** A message the launcher owes the user: an error (what failed, what to do next) or a plain note. */
@Composable internal fun LauncherNotice(text: String, error: Boolean) {
    val c = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.small, color = if (error) c.errorContainer else c.tertiaryContainer,
        contentColor = if (error) c.onErrorContainer else c.onTertiaryContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(if (error) Icons.Default.Warning else Icons.Default.Info, null, Modifier.size(18.dp)); Text(text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SwarmLauncherContent(goals: List<SwarmGoal>, proposal: Proposal, draft: TeamDraft?, onDraft: (TeamDraft) -> Unit,
    form: LauncherForm, onForm: (LauncherForm) -> Unit, library: SwarmLibrary?, plannerLabel: String, defaultModel: String, hasKey: Boolean,
    providerName: String = "OpenRouter",
    onSuggest: (String) -> Unit, onPickModel: (DraftAgent) -> Unit, onPickBackup: () -> Unit = {}, onPickAgentModel: () -> Unit = {},
    onSaveGoal: (SwarmGoal) -> Unit, onDeleteGoal: (String) -> Unit, onLoadLibrary: () -> Unit, onLaunch: (SwarmLaunch) -> Unit,
    review: PlanReview = PlanReview.Idle, notice: String? = null, onPlan: (SwarmProposalRequest) -> Unit = {}) {
    val title = form.title; val goal = form.goal
    var menu by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    val limits = form.limits()
    val agentModel = form.agentModel ?: defaultModel
    val planning = review == PlanReview.Planning
    // The by-hand team stays visible whenever it holds something, and opens by itself when the server can't review plans.
    val showManual = manual || draft != null || review == PlanReview.Unsupported
    val planBlocker = when {
        goal.isBlank() -> "Describe a goal to plan."
        limits == null -> "Budget, turns and wait must be positive numbers."
        agentModel.isBlank() -> "Choose an agent model."
        !hasKey -> "Add ${swarmKeyPhrase(providerName)} to plan the team."
        else -> null
    }
    val team = draft?.takeIf { it.lead != null && it.agents.all { a -> a.model.isNotBlank() } }
    val blocker = when {
        goal.isBlank() -> "Describe a goal to launch."
        team == null -> if (draft?.lead == null) "Propose or add a team with a lead." else "Choose a model for every agent."
        limits == null -> "Budget, turns and wait must be positive numbers."
        !hasKey -> "Add ${swarmKeyPhrase(providerName)} to launch."
        else -> null
    }
    val user = goals.firstOrNull { it.title == title && !it.builtIn }
    LauncherColumn {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("New swarm", style = MaterialTheme.typography.headlineSmall)
            Text("Describe the goal. You get a plan and a team to review, and nothing runs until you approve.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                    turns = g.turns.toString(), hiring = g.hiring, wait = g.questionWaitMinutes.toString(), output = g.output))
                            })
                    }
                }
            }
        }
        OutlinedTextField(goal, { onForm(form.copy(goal = it)) }, label = { Text("Goal") }, minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium)
        SwarmSectionHeader("Output")
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            deliverableTypes.forEach { (type, label) -> FilterChip(form.output == type, { onForm(form.copy(output = type)) }, label = { Text(label) }) }
        }
        Text(outputHelp(form.output), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SwarmRunSettings(form, onForm, defaultModel, onPickAgentModel, onPickBackup)

        // The main path: the server rewrites the goal as a plan and proposes a team, which the user reviews once.
        Button(onClick = { limits?.let { onPlan(SwarmProposalRequest(goal.trim(), it.budget, it.turns, agentModel, form.output)) } },
            enabled = planBlocker == null && !planning, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            if (planning) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                Spacer(Modifier.width(8.dp))
            }
            Text(if (planning) "Planning…" else "Plan and review team")
        }
        when {
            // Shown only while the request is truly in flight, and it says what is happening.
            planning -> Text("The swarm server is writing a plan and choosing a team. This can take up to two minutes. Nothing runs yet.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            review.message != null -> LauncherNotice(requireNotNull(review.message), error = review is PlanReview.Failed)
            planBlocker != null -> Text(planBlocker, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            else -> Text("The planner uses a little of your $providerName credit. Your key goes to your swarm server, not anywhere else.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        notice?.takeIf { it != review.message }?.let { LauncherNotice(it, error = true) }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Column(Modifier.animateContentSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button,
                onClickLabel = if (showManual) "Hide the by-hand team" else "Show the by-hand team") { manual = !manual },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Build the team yourself", style = MaterialTheme.typography.titleSmall)
                    Text("Skip the plan: pick agents from the library, or ask for a suggestion, then launch.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(if (showManual) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null)
            }
            if (showManual) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val loading = proposal == Proposal.Loading
                    FilledTonalButton(onClick = { onSuggest(goal.trim()) }, enabled = goal.isNotBlank() && !loading && hasKey,
                        modifier = Modifier.heightIn(min = 48.dp)) {
                        if (loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        else Icon(Icons.Default.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp)); Text(if (loading) "Suggesting…" else "Suggest from library")
                    }
                    Telemetry(plannerLabel, Modifier.weight(1f))
                }
                SwarmTeamSection(proposal, draft, onDraft, library, agentModel, onPickModel, onLoadLibrary)
                Button(onClick = { limits?.let { onLaunch(requireNotNull(team).toLaunch(goal, it.budget, it.turns, form.hiring, it.waitMinutes,
                    form.backupModel ?: defaultModel, form.output)) } }, enabled = blocker == null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Icon(Icons.Default.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text("Launch swarm")
                }
                Text(blocker ?: "Launches exactly this team, with no plan review.", style = MaterialTheme.typography.bodySmall,
                    color = if (blocker != null) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (naming) {
        var name by remember { mutableStateOf(title?.takeIf { user != null } ?: goal.take(32).trim()) }
        AlertDialog(onDismissRequest = { naming = false }, title = { Text("Save goal") },
            text = { OutlinedTextField(name, { name = it }, label = { Text("Title") }, singleLine = true) },
            confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = {
                onSaveGoal(SwarmGoal(name.trim(), goal.trim(), form.amountOrNull() ?: 2.0, form.turnsOrNull() ?: 40, form.hiring, form.waitOrNull() ?: 10, output = form.output))
                onForm(form.copy(title = name.trim())); naming = false
            }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { naming = false }) { Text("Cancel") } })
    }
}

/** The launcher form after Start over in plan review: the planned goal comes back to be edited, with the output chosen there. */
internal fun startOverForm(form: LauncherForm, draft: SwarmDraft): LauncherForm =
    form.copy(goal = draft.request.prompt.ifBlank { form.goal }, output = draft.proposal.deliverable?.type ?: form.output)
