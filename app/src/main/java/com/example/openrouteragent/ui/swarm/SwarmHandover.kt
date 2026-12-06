package com.example.openrouteragent.ui.swarm

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.openrouteragent.data.swarm.*

/**
 * What the owner should do now, worked out from the result itself and never from the model's words.
 * [canContinue]: this run has a Continue button.
 */
internal fun nextStep(result: SwarmResult, miniAppAdded: Boolean, canContinue: Boolean = true): String {
    val type = result.deliverable?.type
    val zip = result.download?.kind == "zip"
    val again = "Start a new swarm to try again."
    return when {
        result.files.isEmpty() -> "There is nothing to open. " + if (canContinue) "Tap Continue to try again." else again
        result.miniApp && miniAppAdded -> "Tap Open mini app."
        result.miniApp -> "Tap Open mini app to add it and launch it offline."
        type == "miniapp" -> "This run didn't produce a working mini app page. " +
            if (canContinue) "Tap Continue and ask the team to fix it." else again
        // The only "file" is then the lead's final answer: no page or code to talk about.
        result.source == "answer" -> "The team wrote no result files. Tap Open to read its final answer."
        type == "website" && zip -> "These are website files. Save zip and unpack it on a computer."
        type == "website" -> "Tap Open to view the page."
        type == "code" -> "These are code files. Save them and use them on a computer."
        zip -> "Tap Open for the main file, or Save zip for all of them."
        else -> "Tap Open to read it."
    }
}

/** What the server's checks covered, by kind. They confirm files and rules; only a command check runs anything. */
internal fun checkedLine(report: DeliverableCheckReport?): String {
    if (report == null || report.total == 0) return "Nothing was checked"
    fun of(kind: String) = report.results.filter { it.kind == kind }
    fun passed(list: List<DeliverableCheckResult>) = list.count { it.status == "passed" }
    val parts = mutableListOf<String>()
    of("exists").takeIf { it.isNotEmpty() }?.let { l ->
        parts += if (passed(l) == l.size) "${l.size} ${if (l.size == 1) "file exists" else "files exist"}" else "${passed(l)} of ${l.size} files exist"
    }
    of("miniapp").takeIf { it.isNotEmpty() }?.let { l ->
        if (l.any { it.status == "failed" }) parts += "page fails mini app rules"
        else if (passed(l) == l.size) parts += "page follows mini app rules"
    }
    of("json").takeIf { it.isNotEmpty() }?.let { l ->
        parts += if (passed(l) == l.size) "${l.size} ${if (l.size == 1) "JSON file parses" else "JSON files parse"}"
            else "${passed(l)} of ${l.size} JSON files parse"
    }
    val commands = of("command")
    if (commands.any { it.status == "passed" || it.status == "failed" }) parts += "${passed(commands)} of ${commands.size} commands passed"
    else parts += "nothing was run"
    return parts.joinToString(" · ")
}

/** The report and deliverable checks scroll in a sheet above the Swarm screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun HandoverSheet(result: SwarmResult, miniAppAdded: Boolean, canContinue: Boolean, onDismiss: () -> Unit) {
    val small = MaterialTheme.typography.bodySmall
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val report = result.report?.trim()?.takeIf { it.isNotEmpty() }
    val preview = result.summary?.trim()?.takeIf { result.report == null && result.status == "COMPLETED" && it.isNotEmpty() }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().testTag("swarm-handover")) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Handover", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "Close handover") }
            }
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Next step: ${nextStep(result, miniAppAdded, canContinue)}", style = MaterialTheme.typography.bodyMedium)
                if (preview != null) Text("Preview (update the server for the full report)", style = small, color = faint)
                Text(report ?: preview ?: "The team left no report.", style = small)
                result.deliverable?.acceptance?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    Text("Done meant: $it (not tested automatically)", style = small, color = faint)
                }
                HorizontalDivider(Modifier.padding(top = 4.dp))
                Text("Checked: ${checkedLine(result.checks)}", style = MaterialTheme.typography.bodyMedium)
                result.checks?.takeIf { it.total > 0 }?.let { checks ->
                    if (!checks.ranAtFinish) Text("The server checked files after the run ended and skipped command checks.",
                        style = small, color = faint)
                    checks.results.forEach { CheckRow(it) }
                }
            }
        }
    }
}

@Composable private fun CheckRow(check: DeliverableCheckResult) {
    val (word, color) = when (check.status) {
        "passed" -> "Passed" to LocalContentColor.current
        "failed" -> "Failed" to MaterialTheme.colorScheme.error
        "skipped" -> "Skipped" to MaterialTheme.colorScheme.onSurfaceVariant
        else -> check.status.replaceFirstChar { it.uppercase() } to LocalContentColor.current
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(word, style = MaterialTheme.typography.labelMedium, color = color, modifier = Modifier.widthIn(min = 56.dp, max = 88.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(check.label.ifBlank { check.command ?: check.path ?: check.kind }, style = MaterialTheme.typography.bodySmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (check.status == "failed") check.detail?.takeIf { it.isNotBlank() }?.let { detail ->
                Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
                    Text(checkDetailPreview(detail), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp))
                }
            }
        }
    }
}
