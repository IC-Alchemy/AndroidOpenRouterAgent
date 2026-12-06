package com.example.openrouteragent.ui.swarm

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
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
        result.miniApp -> "Tap Add to mini apps. It runs offline on this phone."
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

/**
 * The end of a run, said plainly: the lead's report in full, what "done" was meant to be, what to do next and what was checked.
 * The report and "Done meant" scroll in a short region that folds away, so the card stays small; the next step stays. Failed or skipped checks are listed by the card's check rows under this.
 */
@Composable internal fun HandoverSection(result: SwarmResult, miniAppAdded: Boolean, canContinue: Boolean = true) {
    var open by remember(result.runId, result.report) { mutableStateOf(true) }
    val faint = LocalContentColor.current.copy(alpha = .75f)
    val small = MaterialTheme.typography.bodySmall
    // An older server sends no report, only a shortened preview of a completed run's answer.
    val preview = result.summary?.takeIf { result.report == null && result.status == "COMPLETED" && it.isNotBlank() }
    Column(Modifier.fillMaxWidth().padding(end = 4.dp).animateContentSize().testTag("swarm-handover"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = if (open) "Hide the report" else "Show the report") { open = !open },
            verticalAlignment = Alignment.CenterVertically) {
            Text("Handover", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Icon(if (open) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null, Modifier.size(20.dp))
        }
        if (open) Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (preview != null) Text("Preview (update the server for the full report)", style = small, color = faint)
            Text(result.report?.takeIf { it.isNotBlank() }?.trim() ?: preview?.trim() ?: "The team left no report.", style = small)
            result.deliverable?.acceptance?.takeIf { it.isNotBlank() }?.let {
                Text("Done meant: ${it.trim()} (not tested automatically)", style = small, color = faint)
            }
        }
        Text("Next step: ${nextStep(result, miniAppAdded, canContinue)}", style = MaterialTheme.typography.bodyMedium)
        if (result.deliverable?.type == "miniapp" && !result.miniApp) {
            val rules = result.checks?.results.orEmpty().filter { it.kind == "miniapp" && it.status == "failed" }.mapNotNull { it.detail }
            if (rules.isNotEmpty()) Text("Failed rules: ${checkDetailPreview(rules.joinToString("\n"))}", style = small, color = MaterialTheme.colorScheme.error)
        }
        // With checks, the card's expandable row carries this line.
        if ((result.checks?.total ?: 0) == 0) Text("Checked: ${checkedLine(result.checks)}", style = small, color = faint)
    }
}
