package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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

/** The result stays compact above the tabs. Handover and file lists open in their own sheets. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SwarmResultCard(state: SwarmResultState, ended: Boolean, work: String?, notice: String?, actions: ResultActions,
    miniAppAdded: Boolean = false, canContinue: Boolean = true) {
    val result = state.result
    val files = result?.files.orEmpty()
    val primary = result?.primaryFile
    val handover = result?.takeIf { ended && it.ended }
    val miniApp = handover?.miniApp == true && files.isNotEmpty()
    val primaryWork = if (miniApp) MINI_APP_RESULT else primary?.path
    val opening = work != null && work == primaryWork
    val prominent = ended && files.isNotEmpty()
    var showFiles by remember(state.runId) { mutableStateOf(false) }
    var showHandover by remember(state.runId) { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.medium,
        color = if (prominent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = if (prominent) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(StudioHairlineWidth, if (prominent) MaterialTheme.colorScheme.primary.copy(alpha = .4f) else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("swarm-result-card")) {
        Column(Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(if (files.size > 1) StudioSymbols.Folder else StudioSymbols.File, null, Modifier.size(22.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (ended) "Result" else "Result so far", style = MaterialTheme.typography.labelMedium,
                        color = LocalContentColor.current.copy(alpha = .75f))
                    Text(headline(state, ended, primary), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    meta(result)?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = LocalContentColor.current.copy(alpha = .75f)) }
                }
                if ((state.loading && result != null) || (work != null && !opening)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                }
                if (result != null && files.isNotEmpty()) ResultFileMenu(result, miniApp, work, actions) { showFiles = true }
            }
            when {
                result == null && state.loading -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(end = 4.dp))
                result == null && state.unsupported -> ResultStatus("Update the swarm server to view results here.")
                result == null && state.error != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    ResultStatus(state.error, Modifier.weight(1f))
                    ResultRetryButton(actions.onRetry)
                }
                ended && result != null && !result.ended -> Row(verticalAlignment = Alignment.CenterVertically) {
                    ResultStatus(if (state.loading) "Getting the final result…" else state.error ?: "This is the result from before the run ended.",
                        Modifier.weight(1f))
                    if (!state.loading) ResultRetryButton(actions.onRetry)
                }
                result != null && files.isEmpty() -> ResultStatus(if (ended) "The run ended without a result. See Team or Timeline for its work."
                    else "Nothing written yet.")
            }
            if (!ended && result?.source == "files") result.summary?.trim()?.takeIf { it.isNotEmpty() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (files.isNotEmpty() || handover != null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (files.isNotEmpty()) {
                        Button(onClick = { if (miniApp) actions.onAddMiniApp() else actions.onOpen(primary?.path) },
                            enabled = work == null, modifier = Modifier.weight(1f, fill = false).heightIn(min = 48.dp)) {
                            if (opening) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                            else Text(if (miniApp) "Open mini app" else "Open", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (handover != null) TextButton(onClick = { showHandover = true },
                        modifier = Modifier.widthIn(max = 132.dp).heightIn(min = 48.dp)) {
                        Text("Handover", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            notice?.let {
                Row(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
                    ResultStatus(it, Modifier.weight(1f))
                    IconButton(onClick = actions.onDismissNotice, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Default.Close, "Dismiss", Modifier.size(16.dp))
                    }
                }
            }
        }
    }
    if (showFiles && result != null) ResultFilesSheet(result, work, actions) { showFiles = false }
    if (showHandover && handover != null) HandoverSheet(handover, miniAppAdded, canContinue) { showHandover = false }
}

@Composable private fun ResultStatus(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.bodySmall, modifier = modifier, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable private fun ResultRetryButton(onRetry: () -> Unit) {
    TextButton(onClick = onRetry) {
        Icon(Icons.Default.Refresh, null, Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text("Retry")
    }
}

@Composable private fun ResultFileMenu(result: SwarmResult, miniApp: Boolean, work: String?, actions: ResultActions, onFiles: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val download = result.download
    val count = result.files.size
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Default.MoreVert, "Result options")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (miniApp) DropdownMenuItem(text = { Text("Open HTML file") }, enabled = work == null, onClick = {
                expanded = false
                actions.onOpen(result.primaryFile?.path)
            })
            DropdownMenuItem(text = { Text(if (download?.kind == "zip") "Save zip" else "Save") },
                enabled = work == null && download != null, onClick = { expanded = false; actions.onSave() })
            DropdownMenuItem(text = { Text(if (count > 1) "Share all files" else "Share") },
                enabled = work == null && download != null, onClick = { expanded = false; actions.onShare(null) })
            if (count > 1) DropdownMenuItem(text = { Text("View $count files") }, onClick = { expanded = false; onFiles() })
        }
    }
}

/** A failed check's output, a few lines at most: the first line (what failed) and the last ones (where the output ended). */
internal fun checkDetailPreview(detail: String, lines: Int = 4): String {
    val all = detail.trim().lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
    return if (all.size <= lines) all.joinToString("\n") else (listOf(all.first(), "…") + all.takeLast(lines - 2)).joinToString("\n")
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
