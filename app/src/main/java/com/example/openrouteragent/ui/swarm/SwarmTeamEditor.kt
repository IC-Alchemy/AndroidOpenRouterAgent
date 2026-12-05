package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.data.swarm.*

/** The proposed team: loading skeleton, empty state, failure note, and one editable row per agent. */
@Composable internal fun SwarmTeamSection(proposal: Proposal, draft: TeamDraft?, onDraft: (TeamDraft) -> Unit, library: SwarmLibrary?,
    defaultModel: String, onPickModel: (DraftAgent) -> Unit, onLoadLibrary: () -> Unit) {
    var adding by remember { mutableStateOf(false) }
    val count = draft?.agents?.size ?: 0
    SwarmSectionHeader(if (count > 0) "Team · $count" else "Team") {
        TextButton(onClick = { onLoadLibrary(); adding = true }, modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Add from library")
        }
    }
    val note = draft?.note
    if (note != null && proposal !is Proposal.Loading) Surface(shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer) {
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Default.Info, null, Modifier.size(18.dp)); Text(note, style = MaterialTheme.typography.bodySmall)
        }
    }
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(StudioHairlineWidth, MaterialTheme.colorScheme.outlineVariant), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.animateContentSize()) {
            when {
                proposal is Proposal.Loading -> repeat(3) { TeamRowSkeleton() }
                draft == null || draft.agents.isEmpty() -> SwarmEmptyState("No team yet",
                    "Propose a team for your goal, or add agents from the library.")
                else -> {
                    val cost = (proposal as? Proposal.Ready)?.costUsd?.takeIf { it > 0 }
                    draft.locals.forEachIndexed { i, a ->
                        if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = StudioHairlineWidth)
                        key(a.catalogId) {
                            TeamRow(a, draft, onDraft, onPickModel, library?.shellAvailable == true)
                            draft.workersOf(a.catalogId).forEach { w -> key(w.catalogId) { TeamRow(w, draft, onDraft, onPickModel, false) } }
                        }
                    }
                    cost?.let { Telemetry("planned for ${usd(it)}", Modifier.padding(start = 16.dp, bottom = 10.dp)) }
                }
            }
        }
    }
    if (adding) LibrarySheet(library, draft, onDismiss = { adding = false }, onRetry = onLoadLibrary) { entry ->
        onDraft((draft ?: TeamDraft(emptyList())).add(entry, defaultModel, library?.shellAvailable == true)); adding = false
    }
}

@Composable private fun TeamRow(a: DraftAgent, draft: TeamDraft, onDraft: (TeamDraft) -> Unit, onPickModel: (DraftAgent) -> Unit,
    shellAvailable: Boolean) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = if (a.isWorker) 40.dp else 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AgentMonogram(a.name, size = if (a.isWorker) 28.dp else 36.dp, lead = a.lead)
        Column(Modifier.weight(1f)) {
            Box {
                Row(Modifier.heightIn(min = 32.dp).clickable(enabled = !a.isWorker && (!a.lead || shellAvailable), role = Role.Button,
                    onClickLabel = "Agent options") { menu = true }, verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(a.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (a.lead) SwarmPill("Lead", MaterialTheme.colorScheme.primary)
                    if (a.isWorker) SwarmPill("Worker", MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DropdownMenu(menu, { menu = false }) {
                    if (!a.lead) DropdownMenuItem(text = { Text("Make lead") }, leadingIcon = { Icon(Icons.Default.Star, null) },
                        onClick = { menu = false; onDraft(draft.makeLead(a.catalogId)) })
                    if (shellAvailable) DropdownMenuItem(
                        text = { Text(if (a.enableShell) "Disable sandbox shell" else "Enable sandbox shell") },
                        onClick = { menu = false; onDraft(draft.setShell(a.catalogId, !a.enableShell)) })
                }
            }
            if (a.enableShell) SwarmPill("Sandbox shell", MaterialTheme.colorScheme.secondary)
            val sub = listOfNotNull(a.why.takeIf { it.isNotBlank() }, a.attachTo?.let { host ->
                "on ${draft.agents.firstOrNull { it.catalogId == host }?.name ?: host}" }).joinToString(" · ")
            if (sub.isNotBlank()) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            AssistChip(onClick = { onPickModel(a) }, label = {
                Text(a.model.ifBlank { "Choose model" }, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }, trailingIcon = { Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp)) }, modifier = Modifier.heightIn(min = 40.dp))
        }
        IconButton(onClick = { onDraft(draft.remove(a.catalogId)) }) { Icon(Icons.Default.Close, "Remove ${a.name}") }
    }
}

@Composable private fun TeamRowSkeleton() {
    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        SkeletonBlock(Modifier.size(36.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SkeletonBlock(Modifier.fillMaxWidth(.45f).height(14.dp)); SkeletonBlock(Modifier.fillMaxWidth(.7f).height(10.dp))
            SkeletonBlock(Modifier.width(140.dp).height(24.dp))
        }
    }
}

/** The library grouped by field, each entry with its summary. Agents already on the team are marked. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun LibrarySheet(library: SwarmLibrary?, draft: TeamDraft?, onDismiss: () -> Unit, onRetry: () -> Unit,
    onPick: (LibraryAgent) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Text("Agent library", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 20.dp).semantics { heading() })
        if (library == null) {
            SwarmEmptyState("Library not loaded", "Check the swarm server connection, then try again.") {
                OutlinedButton(onClick = onRetry) { Text("Try again") }
            }
            return@ModalBottomSheet
        }
        val hasLead = draft?.lead != null
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
            library.agents.groupBy { it.group }.forEach { (group, agents) ->
                item(key = "g-$group") {
                    Text(group, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 4.dp).semantics { heading() })
                }
                items(agents, key = { it.id }) { entry ->
                    val added = draft?.agents?.any { it.catalogId == entry.id } == true
                    val blocked = entry.kind == "worker" && !hasLead
                    ListItem(headlineContent = { Text(entry.name) },
                        supportingContent = { Text(if (blocked) "Add a lead first; workers attach to it." else entry.summary, maxLines = 2) },
                        leadingContent = { AgentMonogram(entry.name, lead = entry.suggestedRole == "lead") },
                        trailingContent = { if (added) Icon(Icons.Default.Check, "On the team", tint = MaterialTheme.colorScheme.secondary)
                            else if (entry.kind == "worker") SwarmPill("Worker", MaterialTheme.colorScheme.onSurfaceVariant) },
                        modifier = Modifier.clickable(enabled = !added && !blocked, role = Role.Button) { onPick(entry) })
                }
            }
        }
    }
}
