package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.StudioHairlineWidth
import com.example.openrouteragent.StudioSymbols
import com.example.openrouteragent.data.swarm.*

/**
 * What the result card can do; each opens, shares or saves through the screen, which owns the intents. [onAddMiniApp] installs the
 * result as a mini app and opens it.
 */
internal class ResultActions(val onOpen: (String?) -> Unit, val onShare: (String?) -> Unit, val onSave: () -> Unit,
    val onRetry: () -> Unit, val onDismissNotice: () -> Unit, val onAddMiniApp: () -> Unit = {})

/** Whether the card has anything to show: files as they are written, or, once the run has ended, its result or why there is none. */
internal fun showResultCard(state: SwarmResultState, ended: Boolean): Boolean =
    state.result?.files?.isNotEmpty() == true || (ended && (state.result != null || state.loading || state.error != null || state.unsupported))

/**
 * The run's end result, above the tabs so it is the first thing seen when a run ends: the file to open first, how many files
 * there are, the lead's summary, and Open, Share and Save. Several files save and share as one zip; one file as itself.
 * While the run is live it shows the files written so far, quietly; once it ends it is the screen's main card.
 * An ended run shows its handover ([HandoverSection]); when it stated a deliverable, a line says what was checked; an ended mini app
 * result can be added to the mini apps ([miniAppAdded]: it already was, so the button opens it).
 */
@Composable internal fun SwarmResultCard(state: SwarmResultState, ended: Boolean, work: String?, notice: String?, actions: ResultActions,
    miniAppAdded: Boolean = false, canContinue: Boolean = true) {
    val result = state.result
    val files = result?.files.orEmpty()
    val primary = result?.primaryFile
    val prominent = ended && files.isNotEmpty()
    var showFiles by remember { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.medium,
        color = if (prominent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = if (prominent) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(StudioHairlineWidth, if (prominent) MaterialTheme.colorScheme.primary.copy(alpha = .4f) else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("swarm-result-card")) {
        Column(Modifier.padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(if (files.size > 1) StudioSymbols.Folder else StudioSymbols.File, null, Modifier.size(22.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (ended) "Result" else "Result so far", style = MaterialTheme.typography.labelMedium,
                        color = LocalContentColor.current.copy(alpha = .75f))
                    Text(headline(state, ended, primary), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    meta(result)?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = LocalContentColor.current.copy(alpha = .75f)) }
                }
                if (state.loading && result != null) CircularProgressIndicator(Modifier.size(16.dp).padding(end = 4.dp), strokeWidth = 2.dp)
            }
            when {
                result == null && state.loading -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(end = 4.dp))
                result == null && state.unsupported -> Text("This swarm server can't hand over results yet. Update the server to get the run's files here.",
                    style = MaterialTheme.typography.bodySmall)
                result == null && state.error != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(state.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = actions.onRetry) { Icon(Icons.Default.Refresh, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Retry") }
                }
                result != null && files.isEmpty() -> Text(if (ended) "The run ended without writing a result or a final answer. The board and timeline still have its work."
                    else "Nothing written yet.", style = MaterialTheme.typography.bodySmall)
            }
            // While the run is live, the lead's own words on what it made so far; once it ends, the whole handover.
            if (!ended && result?.source == "files") result.summary?.takeIf { it.isNotBlank() }?.let {
                Text(it.trim(), style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            if (files.isNotEmpty()) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val busyOpen = work == primary?.path
                val busyWhole = work == WHOLE_RESULT
                Button(onClick = { actions.onOpen(primary?.path) }, enabled = work == null, modifier = Modifier.heightIn(min = 48.dp)) {
                    if (busyOpen) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                    else Text("Open")
                }
                FilledTonalButton(onClick = actions.onSave, enabled = work == null && result?.download != null, modifier = Modifier.heightIn(min = 48.dp)) {
                    if (busyWhole) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                    else { Icon(StudioSymbols.Import, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (result?.download?.kind == "zip") "Save zip" else "Save") }
                }
                IconButton(onClick = { actions.onShare(null) }, enabled = work == null && result?.download != null, modifier = Modifier.size(48.dp)) {
                    Icon(StudioSymbols.Export, if (files.size > 1) "Share all files as a zip" else "Share")
                }
                Spacer(Modifier.weight(1f))
                if (files.size > 1) TextButton(onClick = { showFiles = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text("${files.size} files") }
            }
            if (ended && result?.miniApp == true && files.isNotEmpty())
                FilledTonalButton(onClick = actions.onAddMiniApp, enabled = work == null, modifier = Modifier.heightIn(min = 48.dp)) {
                    if (work == MINI_APP_RESULT) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                    else { Icon(StudioSymbols.MiniApps, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (miniAppAdded) "Open mini app" else "Add to mini apps") }
                }
            // Only a result the server marks ended is handed over: one fetched mid-run would report things that aren't so.
            if (ended && result != null) {
                if (result.ended) HandoverSection(result, miniAppAdded, canContinue)
                else Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (state.loading) "Getting the final result…" else state.error ?: "This is the result from before the run ended.",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    if (!state.loading) TextButton(onClick = actions.onRetry) { Icon(Icons.Default.Refresh, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Retry") }
                }
            }
            result?.checks?.takeIf { it.total > 0 }?.let { ChecksSummary(it) }
            notice?.let {
                Row(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
                    Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    IconButton(onClick = actions.onDismissNotice, modifier = Modifier.size(40.dp)) { Icon(Icons.Default.Close, "Dismiss", Modifier.size(16.dp)) }
                }
            }
        }
    }
    if (showFiles && result != null) ResultFilesSheet(result, work, actions) { showFiles = false }
}

/** A failed check's output, a few lines at most: the first line (what failed) and the last ones (where the output ended). */
internal fun checkDetailPreview(detail: String, lines: Int = 4): String {
    val all = detail.trim().lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
    return if (all.size <= lines) all.joinToString("\n") else (listOf(all.first(), "…") + all.takeLast(lines - 2)).joinToString("\n")
}

/** The deliverable's checks in one line; tapping it lists each check with its status and, for a failed one, what went wrong. */
@Composable private fun ChecksSummary(report: DeliverableCheckReport) {
    var open by remember(report.checkedAt) { mutableStateOf(false) }
    val failed = report.failed > 0
    val faint = LocalContentColor.current.copy(alpha = .75f)
    Column(Modifier.fillMaxWidth().padding(end = 4.dp).animateContentSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = if (open) "Hide checks" else "Show checks") { open = !open },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(if (failed) Icons.Default.Warning else Icons.Default.CheckCircle, null, Modifier.size(18.dp),
                tint = if (failed) MaterialTheme.colorScheme.error else LocalContentColor.current)
            Column(Modifier.weight(1f)) {
                Text("Checked: ${checkedLine(report)}", style = MaterialTheme.typography.bodyMedium)
                if (!report.ranAtFinish) Text("Worked out after the run ended", style = MaterialTheme.typography.bodySmall, color = faint)
            }
            Icon(if (open) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null, Modifier.size(20.dp))
        }
        if (open) Column(Modifier.padding(start = 26.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!report.ranAtFinish) Text("The run ended before the lead finished, so the server checked the files afterwards and skipped the command checks.",
                style = MaterialTheme.typography.bodySmall, color = faint)
            report.results.forEach { CheckRow(it) }
        }
    }
}

@Composable private fun CheckRow(check: DeliverableCheckResult) {
    val (word, color) = when (check.status) {
        "passed" -> "Passed" to LocalContentColor.current
        "failed" -> "Failed" to MaterialTheme.colorScheme.error
        "skipped" -> "Skipped" to LocalContentColor.current.copy(alpha = .75f)
        else -> check.status.replaceFirstChar { it.uppercase() } to LocalContentColor.current
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(word, style = MaterialTheme.typography.labelMedium, color = color, modifier = Modifier.width(56.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(check.label.ifBlank { check.command ?: check.path ?: check.kind }, style = MaterialTheme.typography.bodySmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (check.status == "failed") check.detail?.takeIf { it.isNotBlank() }?.let { detail ->
                Surface(shape = MaterialTheme.shapes.small, color = LocalContentColor.current.copy(alpha = .08f), modifier = Modifier.fillMaxWidth()) {
                    Text(checkDetailPreview(detail), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                        maxLines = 6, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp))
                }
            }
        }
    }
}

private fun headline(state: SwarmResultState, ended: Boolean, primary: SwarmResultFile?): String = when {
    primary != null && state.result?.source == "answer" -> "The lead's final answer"
    primary != null -> primary.path
    state.result == null && state.loading -> "Collecting the result…"
    state.unsupported || state.error != null -> "Couldn't get the result"
    ended -> "No result"
    else -> "Nothing yet"
}

private fun meta(result: SwarmResult?): String? {
    if (result == null || result.files.isEmpty()) return null
    val owner = result.primaryFile?.ownerName?.let { "by $it" }
    return listOfNotNull(if (result.files.size == 1) null else "${result.files.size} files", byteSize(result.totalBytes), owner).joinToString(" · ")
}

/** Every file of the result, in folder order: tap one to open it, or share just that file. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun ResultFilesSheet(result: SwarmResult, work: String?, actions: ResultActions, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            SwarmSectionHeader("${result.files.size} files · ${byteSize(result.totalBytes)}")
            Text("Save zip on the card saves them all, in their folders, with a manifest.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(result.files, key = { it.path }) { file ->
                ListItem(modifier = Modifier.clickable(enabled = work == null) { actions.onOpen(file.path) },
                    leadingContent = { Icon(StudioSymbols.File, null) },
                    headlineContent = { Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        Text(listOfNotNull(file.path.substringBeforeLast('/', "").ifEmpty { null }, byteSize(file.size), file.ownerName,
                            if (file.path == result.primary) "opens first" else null).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    trailingContent = {
                        if (work == file.path) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        else IconButton(onClick = { actions.onShare(file.path) }, enabled = work == null) { Icon(StudioSymbols.Export, "Share ${file.name}") }
                    })
            }
        }
    }
}
